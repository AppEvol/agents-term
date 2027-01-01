//! Finding, starting and stopping the external programs of the virtual desktop.

use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::io::{AsyncBufReadExt, AsyncReadExt, BufReader};
use tokio::net::TcpStream;
use tokio::process::{Child, Command};

use crate::sys::config::{enriched_path, resolve_binary};
use crate::sys::util::lock_or_recover;

/// TigerVNC's X server. Debian and Ubuntu install it as `Xtigervnc` and add `Xvnc` through
/// the alternatives system, which a minimal image may not have set up.
const DISPLAY_SERVER_NAMES: [&str; 2] = ["Xvnc", "Xtigervnc"];
const BROWSER_NAMES: [&str; 4] = [
    "google-chrome",
    "google-chrome-stable",
    "chromium",
    "chromium-browser",
];
/// Agents and DevTools clients look here first.
const PREFERRED_DEBUG_PORT: u16 = 9222;
const DISPLAY_START_TIMEOUT: Duration = Duration::from_secs(15);
const BROWSER_START_TIMEOUT: Duration = Duration::from_secs(20);
const TERMINATE_GRACE: Duration = Duration::from_secs(3);
const STDERR_DRAIN_TIMEOUT: Duration = Duration::from_secs(2);
const LEFTOVER_EXIT_TIMEOUT: Duration = Duration::from_secs(2);
/// How much of the display server's error output is kept for failure messages.
const STDERR_TAIL_BYTES: usize = 2048;

pub(super) fn find_display_server() -> Option<String> {
    DISPLAY_SERVER_NAMES
        .iter()
        .find_map(|name| resolve_binary(name))
}

fn find_browser() -> Option<String> {
    BROWSER_NAMES.iter().find_map(|name| resolve_binary(name))
}

pub(super) struct DisplayLaunch {
    pub binary: String,
    pub width: u16,
    pub height: u16,
    pub xauthority: PathBuf,
    pub rfb_socket: PathBuf,
}

pub(super) struct StartedDisplay {
    pub child: Child,
    /// The X display, for example `:1`.
    pub name: String,
    stderr_tail: Arc<Mutex<Vec<u8>>>,
}

impl StartedDisplay {
    /// `summary` followed by the last thing the display server wrote before it failed.
    pub(super) fn failure(&self, summary: &str) -> String {
        failure_message(summary, &lock_or_recover(&self.stderr_tail))
    }
}

fn failure_message(summary: &str, stderr_tail: &[u8]) -> String {
    let output = String::from_utf8_lossy(stderr_tail);
    match output.lines().rev().find(|line| !line.trim().is_empty()) {
        Some(last_line) => format!("{summary}: {}", last_line.trim()),
        None => format!("{summary}."),
    }
}

fn display_args(launch: &DisplayLaunch) -> Vec<String> {
    let path = |p: &Path| p.to_string_lossy().into_owned();
    vec![
        // The server picks a free display number and writes it to stdout once it accepts
        // connections.
        "-displayfd".into(),
        "1".into(),
        "-geometry".into(),
        format!("{}x{}", launch.width, launch.height),
        "-depth".into(),
        "24".into(),
        // X clients must present the cookie; without it every local user could use the display.
        "-auth".into(),
        path(&launch.xauthority),
        "-nolisten".into(),
        "tcp".into(),
        // Viewers reach the screen through this socket only. It carries no password because
        // the file mode already limits it to this user.
        "-rfbunixpath".into(),
        path(&launch.rfb_socket),
        "-rfbunixmode".into(),
        "0600".into(),
        "-rfbport".into(),
        "-1".into(),
        "-SecurityTypes".into(),
        "None".into(),
        // Each viewer is its own connection, so one must not disconnect another.
        "-AlwaysShared".into(),
        "-AcceptSetDesktopSize=0".into(),
        "-AcceptCutText=0".into(),
        "-SendCutText=0".into(),
        "-desktop".into(),
        "AgentsTerm".into(),
    ]
}

/// Starts the display server and waits until it accepts connections.
pub(super) async fn start_display(launch: &DisplayLaunch) -> Result<StartedDisplay, String> {
    let mut child = Command::new(&launch.binary)
        .args(display_args(launch))
        .env("PATH", enriched_path())
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .process_group(0)
        .spawn()
        .map_err(|e| format!("Cannot start {}: {e}", launch.binary))?;

    let stderr_tail = Arc::new(Mutex::new(Vec::new()));
    let stderr_task = child.stderr.take().map(|mut stderr| {
        let tail = Arc::clone(&stderr_tail);
        // Runs for the life of the display so that the pipe never fills up.
        tokio::spawn(async move {
            let mut chunk = [0u8; 1024];
            while let Ok(n) = stderr.read(&mut chunk).await {
                if n == 0 {
                    break;
                }
                let mut tail = lock_or_recover(&tail);
                tail.extend_from_slice(&chunk[..n]);
                let excess = tail.len().saturating_sub(STDERR_TAIL_BYTES);
                tail.drain(..excess);
            }
        })
    });

    let Some(stdout) = child.stdout.take() else {
        terminate(&mut child).await;
        return Err(format!("{} stdout pipe unavailable", launch.binary));
    };
    let mut line = String::new();
    let read = tokio::time::timeout(
        DISPLAY_START_TIMEOUT,
        BufReader::new(stdout).read_line(&mut line),
    )
    .await;
    let mut started = StartedDisplay {
        child,
        name: String::new(),
        stderr_tail,
    };
    let number = line.trim();
    if matches!(read, Ok(Ok(_))) && !number.is_empty() && number.bytes().all(|b| b.is_ascii_digit())
    {
        started.name = format!(":{number}");
        return Ok(started);
    }
    terminate(&mut started.child).await;
    // Wait for the stderr reader to reach EOF so diagnostics written right before exit are kept.
    if let Some(task) = stderr_task {
        let _ = tokio::time::timeout(STDERR_DRAIN_TIMEOUT, task).await;
    }
    Err(started.failure(if read.is_err() {
        "The display server did not start in time"
    } else {
        "The display server failed to start"
    }))
}

pub(super) struct BrowserLaunch {
    pub display: String,
    pub xauthority: PathBuf,
    pub profile_dir: PathBuf,
    pub width: u16,
    pub height: u16,
}

pub(super) struct StartedBrowser {
    pub child: Child,
    pub debug_url: Option<String>,
    pub detail: Option<String>,
}

fn browser_args(launch: &BrowserLaunch, debug_port: u16) -> Vec<String> {
    let mut args = vec![
        format!("--user-data-dir={}", launch.profile_dir.display()),
        format!("--remote-debugging-port={debug_port}"),
        // Without a desktop keyring Chrome otherwise waits for one before any network request.
        // Saved passwords are then protected by the profile directory's permissions only.
        "--password-store=basic".into(),
        "--no-first-run".into(),
        "--no-default-browser-check".into(),
        // The browser is stopped with a signal, which Chrome would otherwise report on the
        // next start as a crash to recover from.
        "--hide-crash-restore-bubble".into(),
        // There is no window manager to maximize the window.
        "--window-position=0,0".into(),
        format!("--window-size={},{}", launch.width, launch.height),
    ];
    // SAFETY: geteuid has no preconditions.
    if unsafe { libc::geteuid() } == 0 {
        // Chrome refuses to run its sandbox as root, which is how containers usually run.
        args.push("--no-sandbox".into());
    }
    args
}

fn parse_preferred_debug_port(raw: Option<&str>) -> u16 {
    raw.and_then(|s| s.trim().parse::<u16>().ok())
        .unwrap_or(PREFERRED_DEBUG_PORT)
}

fn preferred_debug_port() -> u16 {
    parse_preferred_debug_port(
        std::env::var("AGENTSTERM_DESKTOP_DEBUG_PORT")
            .ok()
            .as_deref(),
    )
}

/// A local port for DevTools: the preferred one when it is free (or `0` to pick any free port
/// directly, avoiding contention between parallel daemons), otherwise any free port.
async fn pick_debug_port() -> Option<u16> {
    let preferred = preferred_debug_port();
    let candidates: &[u16] = if preferred == 0 {
        &[0]
    } else {
        &[preferred, 0]
    };
    for &port in candidates {
        if let Ok(listener) = tokio::net::TcpListener::bind(("127.0.0.1", port)).await {
            return listener.local_addr().ok().map(|addr| addr.port());
        }
    }
    None
}

/// Starts the browser on the display and waits for its DevTools port. `Ok(None)` means no
/// browser is installed.
pub(super) async fn start_browser(
    launch: &BrowserLaunch,
) -> Result<Option<StartedBrowser>, String> {
    let Some(binary) = tokio::task::spawn_blocking(find_browser)
        .await
        .ok()
        .flatten()
    else {
        return Ok(None);
    };
    let debug_port = pick_debug_port()
        .await
        .ok_or("No free local port for the browser's DevTools endpoint.")?;
    let mut child = Command::new(&binary)
        .args(browser_args(launch, debug_port))
        .env("PATH", enriched_path())
        .env("DISPLAY", &launch.display)
        .env("XAUTHORITY", &launch.xauthority)
        .env_remove("WAYLAND_DISPLAY")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .process_group(0)
        .spawn()
        .map_err(|e| format!("Cannot start {binary}: {e}"))?;

    let deadline = tokio::time::Instant::now() + BROWSER_START_TIMEOUT;
    loop {
        // Check exit before probing TCP so a browser that failed to bind is not masked by another
        // process listening on the same port.
        if let Ok(Some(status)) = child.try_wait() {
            return Err(format!("The browser exited while starting ({status})."));
        }
        if TcpStream::connect(("127.0.0.1", debug_port)).await.is_ok() {
            return Ok(Some(StartedBrowser {
                child,
                debug_url: Some(format!("http://127.0.0.1:{debug_port}")),
                detail: None,
            }));
        }
        if tokio::time::Instant::now() >= deadline {
            return Ok(Some(StartedBrowser {
                child,
                debug_url: None,
                detail: Some("The browser did not open its DevTools port.".to_string()),
            }));
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
}

fn signal_group(pid: u32, signal: libc::c_int) {
    let Ok(pid) = libc::pid_t::try_from(pid) else {
        return;
    };
    if pid > 1 {
        // SAFETY: kill has no memory-safety preconditions. The children are started as leaders
        // of their own process groups, so the negative id addresses that group only.
        unsafe {
            libc::kill(-pid, signal);
        }
    }
}

/// Stops a child started by this module together with its process group: first politely, so
/// that the browser saves its profile, then by force.
pub(super) async fn terminate(child: &mut Child) {
    let Some(pid) = child.id() else {
        return;
    };
    signal_group(pid, libc::SIGTERM);
    let _ = tokio::time::timeout(TERMINATE_GRACE, child.wait()).await;
    // Also reaches helper processes that outlived the leader.
    signal_group(pid, libc::SIGKILL);
    let _ = child.wait().await;
}

/// Kills this user's processes that still use the desktop's socket or browser profile. They
/// belong to a daemon that died without stopping its desktop.
pub(super) fn kill_leftovers(rfb_socket: &Path, profile_dir: &Path) {
    let socket_arg = rfb_socket.to_string_lossy().into_owned();
    let profile_arg = format!("--user-data-dir={}", profile_dir.display());
    // SAFETY: geteuid has no preconditions.
    let uid = unsafe { libc::geteuid() };
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return;
    };
    let mut killed = Vec::new();
    for entry in entries.flatten() {
        let Some(pid) = entry
            .file_name()
            .to_str()
            .and_then(|s| s.parse::<i32>().ok())
        else {
            continue;
        };
        if pid <= 1 || pid == std::process::id() as i32 {
            continue;
        }
        let owned = std::os::unix::fs::MetadataExt::uid;
        if entry.metadata().map(|m| owned(&m)).ok() != Some(uid) {
            continue;
        }
        let Ok(cmdline) = std::fs::read(entry.path().join("cmdline")) else {
            continue;
        };
        if is_leftover(&cmdline, &socket_arg, &profile_arg) {
            // SAFETY: kill has no memory-safety preconditions.
            if unsafe { libc::kill(pid, libc::SIGKILL) } == 0 {
                killed.push(pid);
            }
        }
    }
    if !killed.is_empty() {
        let deadline = std::time::Instant::now() + LEFTOVER_EXIT_TIMEOUT;
        while std::time::Instant::now() < deadline {
            killed.retain(|&pid| is_alive_non_zombie(pid));
            if killed.is_empty() {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }
}

fn is_alive_non_zombie_stat(stat: &str) -> bool {
    stat.rsplit_once(") ")
        .is_some_and(|(_, rest)| !rest.starts_with("Z ") && !rest.starts_with("X "))
}

fn is_alive_non_zombie(pid: i32) -> bool {
    std::fs::read_to_string(format!("/proc/{pid}/stat"))
        .is_ok_and(|stat| is_alive_non_zombie_stat(&stat))
}

/// Whether a `/proc/<pid>/cmdline` names the desktop's socket or browser profile as a whole
/// argument.
fn is_leftover(cmdline: &[u8], socket_arg: &str, profile_arg: &str) -> bool {
    cmdline
        .split(|&b| b == 0)
        .any(|arg| arg == socket_arg.as_bytes() || arg == profile_arg.as_bytes())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn failure_message_ends_with_the_last_line_the_server_wrote() {
        let tail =
            b"vncext: created VNC server\n\nFatal server error:\n(EE) Cannot bind socket\n\n";
        assert_eq!(
            failure_message("The display server failed to start", tail),
            "The display server failed to start: (EE) Cannot bind socket"
        );
        assert_eq!(failure_message("It stopped", b""), "It stopped.");
    }

    #[test]
    fn leftovers_are_matched_by_whole_arguments_only() {
        let socket = "/home/u/.agents-term/desktop/rfb.sock";
        let profile = "--user-data-dir=/home/u/.agents-term/desktop/chrome-profile";
        let xvnc = b"Xvnc\0-rfbunixpath\0/home/u/.agents-term/desktop/rfb.sock\0-rfbport\0-1\0";
        let renderer =
            b"chrome\0--type=renderer\0--user-data-dir=/home/u/.agents-term/desktop/chrome-profile\0";
        assert!(is_leftover(xvnc, socket, profile));
        assert!(is_leftover(renderer, socket, profile));
        // Another profile whose path merely starts the same way, and a command that only
        // mentions the socket inside a longer argument, belong to someone else.
        let other = b"chrome\0--user-data-dir=/home/u/.agents-term/desktop/chrome-profile-2\0";
        let grep = b"sh\0-c\0ls /home/u/.agents-term/desktop/rfb.sock\0";
        assert!(!is_leftover(other, socket, profile));
        assert!(!is_leftover(grep, socket, profile));
    }

    #[test]
    fn preferred_debug_port_parses_override_and_falls_back() {
        assert_eq!(parse_preferred_debug_port(None), PREFERRED_DEBUG_PORT);
        assert_eq!(parse_preferred_debug_port(Some("")), PREFERRED_DEBUG_PORT);
        assert_eq!(
            parse_preferred_debug_port(Some("bad")),
            PREFERRED_DEBUG_PORT
        );
        assert_eq!(parse_preferred_debug_port(Some("0")), 0);
        assert_eq!(parse_preferred_debug_port(Some(" 9333 ")), 9333);
    }

    #[test]
    fn alive_non_zombie_parses_proc_stat_after_comm() {
        assert!(is_alive_non_zombie_stat("123 (chrome) S 1 2 3"));
        assert!(is_alive_non_zombie_stat("123 (we) Z name) R 1 2 3"));
        assert!(!is_alive_non_zombie_stat("123 (chrome) Z 1 2 3"));
        assert!(!is_alive_non_zombie_stat("123 (chrome) X 1 2 3"));
    }
}
