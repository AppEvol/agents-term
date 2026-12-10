//! The virtual desktop: a display the daemon runs so that people can watch agents use a browser
//! or other GUI programs on a VM that has no screen.
//!
//! The daemon supervises two external programs and links no desktop library itself:
//! - `Xvnc` (TigerVNC), an X server that renders into memory. It listens for viewers on a Unix
//!   socket only, and X clients need the cookie in the daemon's `Xauthority` file.
//! - Chrome or Chromium with its own profile and a DevTools port on localhost, so that agents
//!   attach to one browser that keeps its sign-ins.
//!
//! Each viewer gets its own connection to `Xvnc` ([`Viewer`]). `Xvnc` tracks what each
//! connection has not seen yet, so a slow viewer never holds back another and the daemon keeps
//! no shared frame state.

pub(crate) mod cli;
mod frame;
mod process;
mod rfb;

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use tokio::io::{AsyncWrite, AsyncWriteExt, ReadHalf};
use tokio::net::UnixStream;
use tokio::process::Child;
use tokio::sync::{mpsc, oneshot};

use crate::protocol::{DesktopState, DesktopStatus};
use crate::sys::config::{desktop_dir, ensure_dir_0700, write_atomic_file};
use crate::sys::log::{log_info, log_warn};
use crate::sys::trace;
use crate::sys::util::{fill_random_bytes, lock_or_recover};

use process::{BrowserLaunch, DisplayLaunch};
use rfb::{Framebuffer, RfbClient};

pub(crate) use frame::{parse_viewer_message, ViewerMessage};
pub(crate) use rfb::InputEvent;

pub(crate) const DEFAULT_WIDTH: u16 = 1280;
pub(crate) const DEFAULT_HEIGHT: u16 = 720;
/// Smaller than this and Chrome's own window does not fit.
const MIN_EDGE: u16 = 320;
const MAX_EDGE: u16 = rfb::MAX_SCREEN_EDGE;
const VIEWER_CONNECT_TIMEOUT: Duration = Duration::from_secs(5);
/// Messages for the display that may wait for it to read them. Typed text arrives as two
/// messages per character, all at once, so this is several times the longest text the app
/// sends. A display that falls this far behind a viewer's input is stuck.
const DISPLAY_QUEUE_MESSAGES: usize = 4096;

const UNAVAILABLE_DETAIL: &str = "The desktop needs TigerVNC on the VM. Install it (for example \
`sudo apt install tigervnc-standalone-server`) and try again.";
const NO_BROWSER_DETAIL: &str =
    "No Chrome or Chromium was found on the VM, so the desktop started without a browser.";

/// Called with the new status after every change.
pub(crate) type StatusListener = Arc<dyn Fn(DesktopStatus) + Send + Sync>;

#[derive(Debug, PartialEq, Eq, thiserror::Error)]
pub(crate) enum DesktopError {
    #[error("{UNAVAILABLE_DETAIL}")]
    Unavailable,
    #[error("The desktop size must be between {MIN_EDGE} and {MAX_EDGE} pixels on each side")]
    InvalidSize,
    #[error("The desktop is not running")]
    NotRunning,
    #[error("The daemon is shutting down")]
    ShuttingDown,
    #[error("{0}")]
    StartFailed(String),
}

impl DesktopError {
    /// Stable identifier for API clients.
    pub(crate) fn code(&self) -> &'static str {
        match self {
            Self::Unavailable => "desktop_unavailable",
            Self::InvalidSize => "desktop_invalid_size",
            Self::NotRunning => "desktop_not_running",
            Self::ShuttingDown => "daemon_shutting_down",
            Self::StartFailed(_) => "desktop_start_failed",
        }
    }
}

enum Control {
    Stop(oneshot::Sender<()>),
    EnsureBrowser(oneshot::Sender<()>),
}

struct RunningDesktop {
    width: u16,
    height: u16,
    display: String,
    browser_debug_url: Option<String>,
    detail: Option<String>,
    control: mpsc::Sender<Control>,
}

enum Phase {
    Stopped { detail: Option<String> },
    Starting,
    Running(RunningDesktop),
}

struct State {
    /// Whether a display server was found the last time anything looked.
    available: bool,
    phase: Phase,
}

struct Inner {
    listener: StatusListener,
    /// Serializes start and stop.
    operation: tokio::sync::Mutex<()>,
    state: Mutex<State>,
    shutting_down: AtomicBool,
    viewers: AtomicUsize,
    /// Counts the times a running desktop has stopped. Viewers watch it to learn that their
    /// display is gone while they are not reading from it.
    stops: tokio::sync::watch::Sender<u64>,
}

impl Inner {
    fn status(&self) -> DesktopStatus {
        let state = lock_or_recover(&self.state);
        match &state.phase {
            Phase::Stopped { detail } if state.available => DesktopStatus {
                state: DesktopState::Stopped,
                detail: detail.clone(),
                ..DesktopStatus::default()
            },
            Phase::Stopped { .. } => DesktopStatus {
                state: DesktopState::Unavailable,
                detail: Some(UNAVAILABLE_DETAIL.to_string()),
                ..DesktopStatus::default()
            },
            Phase::Starting => DesktopStatus {
                state: DesktopState::Starting,
                ..DesktopStatus::default()
            },
            Phase::Running(running) => DesktopStatus {
                state: DesktopState::Running,
                detail: running.detail.clone(),
                width: running.width,
                height: running.height,
                display: Some(running.display.clone()),
                xauthority: Some(xauthority_path().to_string_lossy().into_owned()),
                browser_debug_url: running.browser_debug_url.clone(),
            },
        }
    }

    /// Applies `change` and tells the listener when the visible status changed.
    fn update(&self, change: impl FnOnce(&mut State)) -> DesktopStatus {
        let before = self.status();
        change(&mut lock_or_recover(&self.state));
        let after = self.status();
        if after != before {
            (self.listener)(after.clone());
        }
        after
    }
}

/// Owns the virtual desktop of this daemon. Cheap to clone.
#[derive(Clone)]
pub(crate) struct DesktopManager {
    inner: Arc<Inner>,
}

fn xauthority_path() -> PathBuf {
    desktop_dir().join("Xauthority")
}

fn rfb_socket_path() -> PathBuf {
    desktop_dir().join("rfb.sock")
}

fn browser_profile_dir() -> PathBuf {
    desktop_dir().join("chrome-profile")
}

/// The contents of an `Xauthority` file holding one `MIT-MAGIC-COOKIE-1` entry that applies to
/// every display (family `FamilyWild`). See `Xau(3)` for the format.
fn xauthority_entry(cookie: &[u8; 16]) -> Vec<u8> {
    const FAMILY_WILD: u16 = 0xFFFF;
    let mut entry = FAMILY_WILD.to_be_bytes().to_vec();
    for field in [&b""[..], b"", b"MIT-MAGIC-COOKIE-1", cookie] {
        entry.extend_from_slice(&(field.len() as u16).to_be_bytes());
        entry.extend_from_slice(field);
    }
    entry
}

fn validate_size(size: Option<(u16, u16)>) -> Result<(u16, u16), DesktopError> {
    let (width, height) = size.unwrap_or((DEFAULT_WIDTH, DEFAULT_HEIGHT));
    let valid = |edge: u16| (MIN_EDGE..=MAX_EDGE).contains(&edge);
    if valid(width) && valid(height) {
        Ok((width, height))
    } else {
        Err(DesktopError::InvalidSize)
    }
}

impl DesktopManager {
    pub(crate) fn new(listener: StatusListener) -> Self {
        Self {
            inner: Arc::new(Inner {
                listener,
                operation: tokio::sync::Mutex::new(()),
                state: Mutex::new(State {
                    available: false,
                    phase: Phase::Stopped { detail: None },
                }),
                shutting_down: AtomicBool::new(false),
                viewers: AtomicUsize::new(0),
                stops: tokio::sync::watch::channel(0).0,
            }),
        }
    }

    /// The status as of the last change. Never blocks.
    pub(crate) fn status(&self) -> DesktopStatus {
        self.inner.status()
    }

    /// The status after looking again for a display server, so that installing one shows up
    /// without restarting the daemon.
    pub(crate) async fn refreshed_status(&self) -> DesktopStatus {
        let available = tokio::task::spawn_blocking(|| process::find_display_server().is_some())
            .await
            .unwrap_or(false);
        self.inner.update(|state| state.available = available)
    }

    pub(crate) fn viewer_count(&self) -> usize {
        self.inner.viewers.load(Ordering::Relaxed)
    }

    /// Starts the desktop, or makes sure the browser of a running desktop is open. `size` only
    /// applies when the desktop is not running yet.
    pub(crate) async fn start(
        &self,
        size: Option<(u16, u16)>,
    ) -> Result<DesktopStatus, DesktopError> {
        let size = validate_size(size)?;
        // Runs to the end even when the caller goes away: a request that is dropped halfway
        // (a client that hung up) would leave processes running that nothing supervises.
        let manager = self.clone();
        tokio::spawn(async move { manager.start_now(size).await })
            .await
            .unwrap_or_else(|err| Err(DesktopError::StartFailed(format!("Start failed: {err}"))))
    }

    async fn start_now(&self, (width, height): (u16, u16)) -> Result<DesktopStatus, DesktopError> {
        let _operation = self.inner.operation.lock().await;
        if self.inner.shutting_down.load(Ordering::Acquire) {
            return Err(DesktopError::ShuttingDown);
        }
        let running_control = match &lock_or_recover(&self.inner.state).phase {
            Phase::Running(running) => Some(running.control.clone()),
            _ => None,
        };
        if let Some(control) = running_control {
            let (done_tx, done_rx) = oneshot::channel();
            if control.send(Control::EnsureBrowser(done_tx)).await.is_ok() {
                let _ = done_rx.await;
            }
            return Ok(self.inner.status());
        }

        let _span = trace::async_span("desktop", "desktop.start");
        let Some(display_server) = tokio::task::spawn_blocking(process::find_display_server)
            .await
            .ok()
            .flatten()
        else {
            self.inner.update(|state| state.available = false);
            return Err(DesktopError::Unavailable);
        };
        self.inner.update(|state| {
            state.available = true;
            state.phase = Phase::Starting;
        });
        match self.launch(display_server, width, height).await {
            Ok((running, supervised, control)) => {
                log_info(&format!(
                    "Virtual desktop started on display {} ({width}x{height})",
                    running.display
                ));
                let status = self
                    .inner
                    .update(|state| state.phase = Phase::Running(running));
                // Only now, so that a display that dies right away is reported after
                // "running" and not overwritten by it.
                tokio::spawn(supervise(Arc::clone(&self.inner), supervised, control));
                Ok(status)
            }
            Err(message) => {
                log_warn(&format!("Virtual desktop failed to start: {message}"));
                self.inner.update(|state| {
                    state.phase = Phase::Stopped {
                        detail: Some(message.clone()),
                    };
                });
                Err(DesktopError::StartFailed(message))
            }
        }
    }

    async fn launch(
        &self,
        display_server: String,
        width: u16,
        height: u16,
    ) -> Result<(RunningDesktop, Supervised, mpsc::Receiver<Control>), String> {
        let dir = desktop_dir();
        let rfb_socket = rfb_socket_path();
        let profile_dir = browser_profile_dir();
        let xauthority = xauthority_path();
        if !fits_socket_address(&rfb_socket) {
            return Err(format!(
                "{} is too long for a socket path",
                rfb_socket.display()
            ));
        }
        let mut cookie = [0u8; 16];
        fill_random_bytes(&mut cookie);
        {
            let (dir, rfb_socket, profile_dir, xauthority) = (
                dir.clone(),
                rfb_socket.clone(),
                profile_dir.clone(),
                xauthority.clone(),
            );
            tokio::task::spawn_blocking(move || -> Result<(), String> {
                ensure_dir_0700(&dir)
                    .map_err(|e| format!("Cannot create {}: {e}", dir.display()))?;
                // A daemon that was killed leaves its display and browser running. The browser
                // would capture the next launch of the same profile, so they have to go first.
                process::kill_leftovers(&rfb_socket, &profile_dir);
                let _ = std::fs::remove_file(&rfb_socket);
                write_atomic_file(&xauthority, &xauthority_entry(&cookie), 0o600)
                    .map_err(|e| format!("Cannot write {}: {e}", xauthority.display()))
            })
            .await
            .map_err(|e| format!("Desktop setup failed: {e}"))??;
        }

        let mut display = process::start_display(&DisplayLaunch {
            binary: display_server,
            width,
            height,
            xauthority: xauthority.clone(),
            rfb_socket,
        })
        .await?;
        let browser_launch = BrowserLaunch {
            display: display.name.clone(),
            xauthority,
            profile_dir,
            width,
            height,
        };
        let (browser, browser_debug_url, detail) =
            match process::start_browser(&browser_launch).await {
                Ok(Some(started)) => (Some(started.child), started.debug_url, started.detail),
                Ok(None) => (None, None, Some(NO_BROWSER_DETAIL.to_string())),
                Err(message) => (None, None, Some(message)),
            };
        // The display could have died while the browser was starting.
        if let Ok(Some(_)) = display.child.try_wait() {
            if let Some(mut browser) = browser {
                process::terminate(&mut browser).await;
            }
            return Err(display.failure("The display server exited while starting"));
        }

        let (control_tx, control_rx) = mpsc::channel(4);
        let running = RunningDesktop {
            width,
            height,
            display: display.name,
            browser_debug_url,
            detail,
            control: control_tx,
        };
        let supervised = Supervised {
            display: display.child,
            browser,
            browser_launch,
        };
        Ok((running, supervised, control_rx))
    }

    /// Stops the browser and the display. Does nothing when the desktop is not running.
    pub(crate) async fn stop(&self) -> DesktopStatus {
        let _operation = self.inner.operation.lock().await;
        let control = match &lock_or_recover(&self.inner.state).phase {
            Phase::Running(running) => Some(running.control.clone()),
            _ => None,
        };
        if let Some(control) = control {
            let (done_tx, done_rx) = oneshot::channel();
            if control.send(Control::Stop(done_tx)).await.is_ok() {
                let _ = done_rx.await;
            }
        }
        // Stopping by hand also clears the reason an earlier run ended with. A supervisor that
        // is gone has stopped everything on its way out, whatever the phase still says.
        self.inner
            .update(|state| state.phase = Phase::Stopped { detail: None })
    }

    /// Stops the desktop for good. Later calls to [`Self::start`] fail.
    pub(crate) async fn shutdown(&self) {
        self.inner.shutting_down.store(true, Ordering::Release);
        self.stop().await;
    }

    /// Connects a new viewer to the running display.
    pub(crate) async fn open_viewer(&self) -> Result<Viewer, DesktopError> {
        // Subscribed before the check, so a stop right after it is not missed.
        let stopped = self.inner.stops.subscribe();
        if !matches!(lock_or_recover(&self.inner.state).phase, Phase::Running(_)) {
            return Err(DesktopError::NotRunning);
        }
        let connect = async {
            let stream = UnixStream::connect(rfb_socket_path()).await?;
            RfbClient::connect(stream).await
        };
        let (client, framebuffer) = tokio::time::timeout(VIEWER_CONNECT_TIMEOUT, connect)
            .await
            .map_err(|_| DesktopError::NotRunning)?
            .map_err(|err| {
                log_warn(&format!("Desktop viewer could not connect: {err}"));
                DesktopError::NotRunning
            })?;
        let (client, writer) = client.into_split();
        let (to_display, messages) = mpsc::channel(DISPLAY_QUEUE_MESSAGES);
        tokio::spawn(write_to_display(writer, messages));
        self.inner.viewers.fetch_add(1, Ordering::Relaxed);
        Ok(Viewer {
            client,
            to_display,
            framebuffer,
            needs_full_update: true,
            stopped,
            inner: Arc::clone(&self.inner),
        })
    }
}

struct Supervised {
    display: Child,
    browser: Option<Child>,
    browser_launch: BrowserLaunch,
}

async fn wait_for_exit(child: &mut Option<Child>) {
    match child {
        Some(child) => {
            let _ = child.wait().await;
        }
        None => std::future::pending().await,
    }
}

/// Watches the display and the browser until the desktop stops, then cleans up.
async fn supervise(
    inner: Arc<Inner>,
    mut supervised: Supervised,
    mut control: mpsc::Receiver<Control>,
) {
    let mut stop_reply = None;
    let detail = loop {
        tokio::select! {
            _ = supervised.display.wait() => {
                log_warn("Virtual desktop display server exited unexpectedly");
                break Some("The display server stopped unexpectedly.".to_string());
            }
            () = wait_for_exit(&mut supervised.browser) => {
                supervised.browser = None;
                inner.update(|state| {
                    if let Phase::Running(running) = &mut state.phase {
                        running.browser_debug_url = None;
                        running.detail = Some(
                            "The browser was closed. Start the desktop again to reopen it."
                                .to_string(),
                        );
                    }
                });
            }
            command = control.recv() => match command {
                Some(Control::EnsureBrowser(done)) => {
                    if supervised.browser.is_none() {
                        reopen_browser(&inner, &mut supervised).await;
                    }
                    let _ = done.send(());
                }
                Some(Control::Stop(done)) => {
                    stop_reply = Some(done);
                    break None;
                }
                None => break None,
            },
        }
    };
    if let Some(mut browser) = supervised.browser.take() {
        process::terminate(&mut browser).await;
    }
    process::terminate(&mut supervised.display).await;
    let _ = tokio::fs::remove_file(rfb_socket_path()).await;
    let _ = tokio::fs::remove_file(xauthority_path()).await;
    log_info("Virtual desktop stopped");
    inner.update(|state| state.phase = Phase::Stopped { detail });
    inner.stops.send_modify(|stops| *stops += 1);
    if let Some(done) = stop_reply {
        let _ = done.send(());
    }
}

async fn reopen_browser(inner: &Inner, supervised: &mut Supervised) {
    let (browser, debug_url, detail) =
        match process::start_browser(&supervised.browser_launch).await {
            Ok(Some(started)) => (Some(started.child), started.debug_url, started.detail),
            Ok(None) => (None, None, Some(NO_BROWSER_DETAIL.to_string())),
            Err(message) => (None, None, Some(message)),
        };
    supervised.browser = browser;
    inner.update(|state| {
        if let Phase::Running(running) = &mut state.phase {
            running.browser_debug_url = debug_url;
            running.detail = detail;
        }
    });
}

/// Writes a viewer's messages to the display in the order they were queued, until the viewer
/// is gone or the display stops taking them.
///
/// Update requests and input share the connection, and an update that is being read cannot be
/// interrupted to write. With one writer, input reaches the display at once and no message is
/// ever cut in half.
async fn write_to_display(
    mut writer: impl AsyncWrite + Unpin,
    mut messages: mpsc::Receiver<Vec<u8>>,
) {
    while let Some(message) = messages.recv().await {
        if writer.write_all(&message).await.is_err() {
            break;
        }
    }
}

/// The display no longer takes this viewer's messages.
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct DisplayGone;

/// Passes one viewer's taps and keys on to the display.
#[derive(Clone)]
pub(crate) struct ViewerInput {
    to_display: mpsc::Sender<Vec<u8>>,
}

impl ViewerInput {
    /// Queues `event` for the display. Never waits: a display that has stopped reading must
    /// not hold up the viewer's stream.
    pub(crate) fn send(&self, event: InputEvent) -> Result<(), DisplayGone> {
        self.to_display
            .try_send(event.encode())
            .map_err(|_| DisplayGone)
    }
}

/// One viewer's connection to the display.
pub(crate) struct Viewer {
    client: RfbClient<ReadHalf<UnixStream>>,
    to_display: mpsc::Sender<Vec<u8>>,
    framebuffer: Framebuffer,
    needs_full_update: bool,
    stopped: tokio::sync::watch::Receiver<u64>,
    inner: Arc<Inner>,
}

impl Viewer {
    /// Resolves once the desktop this viewer is connected to has stopped.
    pub(crate) async fn desktop_stopped(&mut self) {
        let _ = self.stopped.changed().await;
    }

    /// The way for this viewer's input to reach the display.
    pub(crate) fn input(&self) -> ViewerInput {
        ViewerInput {
            to_display: self.to_display.clone(),
        }
    }

    /// Waits until the screen has changed and returns the stream messages that bring the
    /// viewer up to date. The first call returns the whole screen.
    ///
    /// Not cancel-safe: a caller that drops the future must drop the viewer too.
    pub(crate) async fn next_update(&mut self) -> Result<Vec<Vec<u8>>, String> {
        loop {
            let request = rfb::update_request(&self.framebuffer, !self.needs_full_update);
            self.to_display
                .send(request.to_vec())
                .await
                .map_err(|_| "The display stopped taking requests".to_string())?;
            let update = self
                .client
                .read_update(&mut self.framebuffer)
                .await
                .map_err(|e| e.to_string())?;
            self.needs_full_update = update.resized;
            if update.dirty.is_empty() {
                continue;
            }
            // Encoding a full screen takes milliseconds of CPU, too long for an async worker.
            let framebuffer = std::mem::take(&mut self.framebuffer);
            let (framebuffer, messages) = tokio::task::spawn_blocking(move || {
                let mut span = trace::span("desktop.encode");
                let messages = frame::encode_update(&framebuffer, &update.dirty);
                if let Ok(messages) = &messages {
                    span.arg_int("tiles", messages.len() as i64);
                    span.arg_int("bytes", messages.iter().map(Vec::len).sum::<usize>() as i64);
                }
                (framebuffer, messages)
            })
            .await
            .map_err(|e| format!("Encoding failed: {e}"))?;
            self.framebuffer = framebuffer;
            return messages;
        }
    }
}

impl Drop for Viewer {
    fn drop(&mut self) {
        self.inner.viewers.fetch_sub(1, Ordering::Relaxed);
    }
}

/// Whether `path` is short enough for a Unix socket address.
fn fits_socket_address(path: &Path) -> bool {
    // `sun_path` holds 108 bytes including the terminating zero.
    path.as_os_str().len() < 108
}

#[cfg(test)]
mod tests {
    use super::*;

    fn manager() -> (DesktopManager, Arc<Mutex<Vec<DesktopStatus>>>) {
        let seen = Arc::new(Mutex::new(Vec::new()));
        let sink = Arc::clone(&seen);
        let manager = DesktopManager::new(Arc::new(move |status| {
            sink.lock().unwrap().push(status);
        }));
        (manager, seen)
    }

    #[test]
    fn xauthority_entry_is_a_wildcard_magic_cookie() {
        let entry = xauthority_entry(&[7u8; 16]);
        let mut expected = vec![0xFF, 0xFF, 0, 0, 0, 0, 0, 18];
        expected.extend_from_slice(b"MIT-MAGIC-COOKIE-1");
        expected.extend_from_slice(&[0, 16]);
        expected.extend_from_slice(&[7u8; 16]);
        assert_eq!(entry, expected);
    }

    #[test]
    fn size_defaults_and_bounds() {
        assert_eq!(validate_size(None), Ok((DEFAULT_WIDTH, DEFAULT_HEIGHT)));
        assert_eq!(validate_size(Some((1920, 1080))), Ok((1920, 1080)));
        assert_eq!(
            validate_size(Some((100, 720))),
            Err(DesktopError::InvalidSize)
        );
        assert_eq!(
            validate_size(Some((1280, 9000))),
            Err(DesktopError::InvalidSize)
        );
    }

    #[tokio::test]
    async fn status_reports_what_is_missing_and_only_announces_changes() {
        let (manager, seen) = manager();
        assert_eq!(manager.status().state, DesktopState::Unavailable);
        assert!(manager.status().detail.unwrap().contains("TigerVNC"));

        manager.inner.update(|state| state.available = true);
        manager.inner.update(|state| state.available = true);
        let seen = seen.lock().unwrap();
        assert_eq!(seen.len(), 1, "an unchanged status must not be broadcast");
        assert_eq!(seen[0].state, DesktopState::Stopped);
        assert_eq!(seen[0].detail, None);
    }

    #[tokio::test]
    async fn stopped_desktop_refuses_viewers_and_shutdown_refuses_starts() {
        let (manager, _) = manager();
        assert_eq!(
            manager.open_viewer().await.err(),
            Some(DesktopError::NotRunning)
        );
        assert_eq!(manager.stop().await.state, DesktopState::Unavailable);
        manager.shutdown().await;
        assert_eq!(manager.start(None).await, Err(DesktopError::ShuttingDown));
        assert_eq!(manager.viewer_count(), 0);
    }
}
