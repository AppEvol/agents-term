pub(crate) mod shell;

use std::collections::{HashMap, HashSet, VecDeque};
use std::fs::OpenOptions;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::os::unix::fs::OpenOptionsExt;
use std::os::unix::process::ExitStatusExt;
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::unix::AsyncFd;
use tokio::io::Interest;
use tokio::process::Command;
use tokio::sync::{mpsc, watch};
use tokio::task::JoinHandle;

use crate::sys::config::{enriched_path, resolve_binary};
use crate::sys::trace;
use crate::sys::util::{rand_hex, MutexExt};

pub const PTY_PROTOCOL_VERSION: u32 = 1;
pub const PTY_DEFAULT_COLS: u16 = 80;
pub const PTY_DEFAULT_ROWS: u16 = 24;
pub const PTY_MIN_COLS: u16 = 10;
pub const PTY_MAX_COLS: u16 = 512;
pub const PTY_MIN_ROWS: u16 = 4;
pub const PTY_MAX_ROWS: u16 = 256;
pub const PTY_BUFFER_BYTES: usize = 2 * 1024 * 1024;
pub const PTY_REPLAY_CHUNK_BYTES: usize = 64 * 1024;

const PTY_READ_CHUNK_BYTES: usize = 16 * 1024;
/// Bounded per-subscriber output queue (256 * 16 KiB <= 4 MiB worst-case).
/// Lagging subscribers are disconnected so clients reconnect and replay from the ring buffer.
const PTY_SUBSCRIBER_QUEUE_CAPACITY: usize = 256;
/// Bounded client-to-PTY input queue so a stalled child cannot OOM the daemon.
const PTY_INPUT_QUEUE_CAPACITY: usize = 256;
/// Hard ceiling on total queued (not yet written to the PTY) input bytes per session.
pub const PTY_INPUT_MAX_PENDING_BYTES: usize = 1024 * 1024;
/// Bounded drain wait after child exit so trailing output arrives before `Exit`
/// without hanging indefinitely if a background job still holds the slave fd open.
const PTY_EXIT_DRAIN_TIMEOUT: Duration = Duration::from_millis(200);
/// Bounded grace period between SIGHUP+SIGCONT and SIGKILL escalation on `terminate()`.
const PTY_TERMINATE_GRACE: Duration = Duration::from_millis(100);
const PTY_TERMINATE_POLL: Duration = Duration::from_millis(5);

pub fn clamp_cols(cols: u16) -> u16 {
    cols.clamp(PTY_MIN_COLS, PTY_MAX_COLS)
}

pub fn clamp_rows(rows: u16) -> u16 {
    rows.clamp(PTY_MIN_ROWS, PTY_MAX_ROWS)
}

#[derive(Debug, Clone)]
pub enum PtyServerEvent {
    Output {
        start_seq: u64,
        data: Vec<u8>,
    },
    Exit {
        exit_code: Option<i32>,
        signal: Option<i32>,
    },
}

pub struct PtyAttachSnapshot {
    pub session_id: String,
    pub cols: u16,
    pub rows: u16,
    pub base_seq: u64,
    pub next_seq: u64,
    pub replay_from: u64,
    pub truncated: bool,
    pub running: bool,
    pub exit_code: Option<i32>,
    pub exit_signal: Option<i32>,
    pub replay_chunks: Vec<(u64, Vec<u8>)>,
    pub subscriber_id: u64,
    pub rx: mpsc::Receiver<PtyServerEvent>,
}

pub(crate) struct PtyRingBuffer {
    buffer: VecDeque<u8>,
    capacity: usize,
    base_seq: u64,
    next_seq: u64,
}

impl PtyRingBuffer {
    pub(crate) fn new(capacity: usize) -> Self {
        Self {
            buffer: VecDeque::with_capacity(capacity.min(64 * 1024)),
            capacity,
            base_seq: 0,
            next_seq: 0,
        }
    }

    pub(crate) fn base_seq(&self) -> u64 {
        self.base_seq
    }

    pub(crate) fn next_seq(&self) -> u64 {
        self.next_seq
    }

    pub(crate) fn len(&self) -> usize {
        self.buffer.len()
    }

    pub(crate) fn append(&mut self, chunk: &[u8]) -> u64 {
        let start_seq = self.next_seq;
        if self.capacity == 0 {
            self.buffer.clear();
            self.base_seq = start_seq.saturating_add(chunk.len() as u64);
            self.next_seq = self.base_seq;
            return start_seq;
        }
        if chunk.len() >= self.capacity {
            let keep_from = chunk.len() - self.capacity;
            self.buffer.clear();
            self.buffer.extend(&chunk[keep_from..]);
            self.base_seq = start_seq.saturating_add(keep_from as u64);
        } else {
            let total = self.buffer.len() + chunk.len();
            if total > self.capacity {
                let drop_n = total - self.capacity;
                self.buffer.drain(..drop_n);
                self.base_seq = self.base_seq.saturating_add(drop_n as u64);
            }
            self.buffer.extend(chunk);
        }
        self.next_seq = start_seq.saturating_add(chunk.len() as u64);
        start_seq
    }

    pub(crate) fn replay(
        &self,
        session_mismatch: bool,
        after_seq: u64,
        chunk_bytes: usize,
    ) -> (u64, bool, Vec<(u64, Vec<u8>)>) {
        let chunk_bytes = chunk_bytes.max(1);
        let out_of_range = after_seq < self.base_seq || after_seq > self.next_seq;
        let truncated = session_mismatch || out_of_range;
        let replay_from = if truncated { self.base_seq } else { after_seq };

        let start_idx = (replay_from - self.base_seq) as usize;
        let total_replay = self.buffer.len().saturating_sub(start_idx);
        let mut replay_chunks = Vec::new();
        if total_replay > 0 {
            let mut cursor = start_idx;
            let mut chunk_seq = replay_from;
            let (head, tail) = self.buffer.as_slices();
            while cursor < self.buffer.len() {
                let end = (cursor + chunk_bytes).min(self.buffer.len());
                let mut data = Vec::with_capacity(end - cursor);
                if cursor < head.len() {
                    let h_end = end.min(head.len());
                    data.extend_from_slice(&head[cursor..h_end]);
                    if end > head.len() {
                        data.extend_from_slice(&tail[..(end - head.len())]);
                    }
                } else {
                    let t_start = cursor - head.len();
                    let t_end = end - head.len();
                    data.extend_from_slice(&tail[t_start..t_end]);
                }
                let len = data.len() as u64;
                replay_chunks.push((chunk_seq, data));
                chunk_seq += len;
                cursor = end;
            }
        }
        (replay_from, truncated, replay_chunks)
    }
}

struct PtyStreamState {
    ring: PtyRingBuffer,
    cols: u16,
    rows: u16,
    running: bool,
    exit_code: Option<i32>,
    exit_signal: Option<i32>,
    subscribers: HashMap<u64, mpsc::Sender<PtyServerEvent>>,
}

struct TerminatePending {
    is_reaped: bool,
    tracked_pids: Vec<libc::pid_t>,
}

struct PendingInput {
    data: Vec<u8>,
    pending_bytes: Arc<AtomicUsize>,
}

impl Drop for PendingInput {
    fn drop(&mut self) {
        self.pending_bytes
            .fetch_sub(self.data.len(), Ordering::AcqRel);
    }
}

pub struct PtySession {
    session_id: String,
    pid: u32,
    slave_tty_nr: i32,
    pidfd: Option<OwnedFd>,
    reaped: Arc<Mutex<bool>>,
    terminated: AtomicBool,
    master_ctrl: Mutex<Option<Arc<AsyncFd<OwnedFd>>>>,
    input_tx: Mutex<Option<mpsc::Sender<PendingInput>>>,
    pending_input_bytes: Arc<AtomicUsize>,
    shutdown_tx: watch::Sender<bool>,
    #[cfg(test)]
    reader_done_rx: watch::Receiver<bool>,
    reader_handle: Mutex<Option<JoinHandle<()>>>,
    writer_handle: Mutex<Option<JoinHandle<()>>>,
    state: Arc<Mutex<PtyStreamState>>,
    next_sub_id: AtomicU64,
}

fn ensure_fd_ge_3(fd: OwnedFd) -> io::Result<OwnedFd> {
    if fd.as_raw_fd() >= 3 {
        return Ok(fd);
    }
    let duped = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 3) };
    if duped < 0 {
        return Err(io::Error::last_os_error());
    }
    drop(fd);
    Ok(unsafe { OwnedFd::from_raw_fd(duped) })
}

fn dup_cloexec(fd: &OwnedFd) -> io::Result<OwnedFd> {
    let duped = unsafe { libc::fcntl(fd.as_raw_fd(), libc::F_DUPFD_CLOEXEC, 0) };
    if duped < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(unsafe { OwnedFd::from_raw_fd(duped) })
}

fn set_nonblocking(raw_fd: libc::c_int) -> io::Result<()> {
    let flags = unsafe { libc::fcntl(raw_fd, libc::F_GETFL) };
    if flags < 0 {
        return Err(io::Error::last_os_error());
    }
    if unsafe { libc::fcntl(raw_fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn encode_linux_tty_nr(rdev: libc::dev_t) -> i32 {
    let maj = libc::major(rdev);
    let min = libc::minor(rdev);
    ((min & 0xff) | ((maj & 0xfff) << 8) | ((min & !0xff) << 12)) as i32
}

fn fstat_tty_nr(raw_fd: libc::c_int) -> io::Result<i32> {
    let mut st: libc::stat = unsafe { std::mem::zeroed() };
    if unsafe { libc::fstat(raw_fd, &mut st) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(encode_linux_tty_nr(st.st_rdev))
}

fn open_pty_pair(cols: u16, rows: u16) -> io::Result<(OwnedFd, OwnedFd, i32)> {
    let master_raw = unsafe { libc::posix_openpt(libc::O_RDWR | libc::O_NOCTTY | libc::O_CLOEXEC) };
    if master_raw < 0 {
        return Err(io::Error::last_os_error());
    }
    let master = unsafe { OwnedFd::from_raw_fd(master_raw) };

    if unsafe { libc::grantpt(master.as_raw_fd()) } != 0 {
        return Err(io::Error::last_os_error());
    }
    if unsafe { libc::unlockpt(master.as_raw_fd()) } != 0 {
        return Err(io::Error::last_os_error());
    }

    let mut pty_num: libc::c_uint = 0;
    if unsafe { libc::ioctl(master.as_raw_fd(), libc::TIOCGPTN as _, &mut pty_num) } != 0 {
        return Err(io::Error::last_os_error());
    }
    let slave_path = format!("/dev/pts/{pty_num}");
    let slave_file = OpenOptions::new()
        .read(true)
        .write(true)
        .custom_flags(libc::O_NOCTTY | libc::O_CLOEXEC)
        .open(&slave_path)?;
    let slave = ensure_fd_ge_3(slave_file.into())?;
    let slave_tty_nr = fstat_tty_nr(slave.as_raw_fd())?;

    set_winsize_fd(master.as_raw_fd(), cols, rows)?;
    set_nonblocking(master.as_raw_fd())?;
    Ok((master, slave, slave_tty_nr))
}

fn set_winsize_fd(raw_fd: libc::c_int, cols: u16, rows: u16) -> io::Result<()> {
    let ws = libc::winsize {
        ws_row: rows,
        ws_col: cols,
        ws_xpixel: 0,
        ws_ypixel: 0,
    };
    let rc = unsafe { libc::ioctl(raw_fd, libc::TIOCSWINSZ as _, &ws) };
    if rc != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn open_pidfd(pid: u32) -> Option<OwnedFd> {
    let fd = unsafe { libc::syscall(libc::SYS_pidfd_open, pid as libc::pid_t, 0 as libc::c_uint) };
    if fd >= 0 {
        Some(unsafe { OwnedFd::from_raw_fd(fd as libc::c_int) })
    } else {
        None
    }
}

fn pidfd_send_signal(pidfd: &OwnedFd, sig: libc::c_int) -> bool {
    let rc = unsafe {
        libc::syscall(
            libc::SYS_pidfd_send_signal,
            pidfd.as_raw_fd(),
            sig,
            std::ptr::null::<libc::siginfo_t>(),
            0 as libc::c_uint,
        )
    };
    rc == 0
}

#[derive(Debug, Clone, Copy)]
pub(crate) struct ProcStat {
    pub(crate) pid: libc::pid_t,
    pub(crate) pgrp: libc::pid_t,
    pub(crate) sid: libc::pid_t,
    pub(crate) tty_nr: i32,
    pub(crate) is_zombie: bool,
}

pub(crate) fn parse_proc_stat(pid: libc::pid_t, raw: &str) -> Option<ProcStat> {
    let rparen = raw.rfind(')')?;
    let rest = raw.get(rparen + 1..)?.trim_start();
    let mut fields = rest.split_ascii_whitespace();
    let state = fields.next()?; // field 3: state
    let _ppid = fields.next()?; // field 4: ppid
    let pgrp: libc::pid_t = fields.next()?.parse().ok()?; // field 5: pgrp
    let sid: libc::pid_t = fields.next()?.parse().ok()?; // field 6: session
    let tty_nr: i32 = fields.next()?.parse().ok()?; // field 7: tty_nr
    Some(ProcStat {
        pid,
        pgrp,
        sid,
        tty_nr,
        is_zombie: matches!(state, "Z" | "X" | "x"),
    })
}

fn read_proc_stat(pid: libc::pid_t) -> Option<ProcStat> {
    let raw = std::fs::read_to_string(format!("/proc/{pid}/stat")).ok()?;
    parse_proc_stat(pid, &raw)
}

fn find_session_procs(target_sid: libc::pid_t, required_tty_nr: Option<i32>) -> Vec<ProcStat> {
    let self_pid = std::process::id() as libc::pid_t;
    let Ok(entries) = std::fs::read_dir("/proc") else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in entries.flatten() {
        let Ok(name) = entry.file_name().into_string() else {
            continue;
        };
        let Ok(pid) = name.parse::<libc::pid_t>() else {
            continue;
        };
        if pid <= 1 || pid == self_pid {
            continue;
        }
        if let Some(stat) = read_proc_stat(pid) {
            if stat.is_zombie || stat.sid != target_sid {
                continue;
            }
            if let Some(tty_nr) = required_tty_nr {
                if stat.tty_nr != tty_nr {
                    continue;
                }
            }
            out.push(stat);
        }
    }
    out
}

fn safe_kill_pgrp(pgrp: libc::pid_t, sig: libc::c_int, daemon_pgid: libc::pid_t) {
    if pgrp > 1 && pgrp != daemon_pgid {
        unsafe {
            let _ = libc::kill(-pgrp, sig);
        }
    }
}

fn safe_kill_pid(pid: libc::pid_t, sig: libc::c_int, daemon_pid: libc::pid_t) {
    if pid > 1 && pid != daemon_pid {
        unsafe {
            let _ = libc::kill(pid, sig);
        }
    }
}

fn default_shell_command() -> (String, Vec<&'static str>) {
    if let Some(bash) = resolve_binary("bash") {
        (bash, vec!["-i"])
    } else if let Some(sh) = resolve_binary("sh") {
        (sh, vec!["-i"])
    } else {
        ("/bin/sh".to_string(), vec!["-i"])
    }
}

fn append_pty_chunk(state: &Mutex<PtyStreamState>, chunk: Vec<u8>) {
    let mut span = trace::span("pty.output");
    span.arg_int("bytes", chunk.len() as i64);
    let mut st = state.lock_recovered();
    let start_seq = st.ring.append(&chunk);
    let ev = PtyServerEvent::Output {
        start_seq,
        data: chunk,
    };
    st.subscribers
        .retain(|_, tx| tx.try_send(ev.clone()).is_ok());
}

impl PtySession {
    /// Async wrapper that offloads PTY creation, PATH binary resolution, and shell spawn onto
    /// Tokio's blocking pool so Tokio worker threads never stall on sync I/O.
    pub async fn spawn_async(
        cwd: String,
        cols: u16,
        rows: u16,
        startup_command: Option<String>,
    ) -> Result<Arc<Self>, String> {
        tokio::task::spawn_blocking(move || {
            Self::spawn(&cwd, cols, rows, startup_command.as_deref())
        })
        .await
        .map_err(|e| format!("Failed to spawn interactive shell task: {e}"))?
    }

    /// Starts an interactive shell. With `startup_command`, the shell runs that command first
    /// and then replaces itself with a plain interactive shell when the command exits.
    pub fn spawn(
        cwd: &str,
        cols: u16,
        rows: u16,
        startup_command: Option<&str>,
    ) -> Result<Arc<Self>, String> {
        let cols = clamp_cols(cols);
        let rows = clamp_rows(rows);
        let (master, slave, slave_tty_nr) =
            open_pty_pair(cols, rows).map_err(|e| format!("Failed to open Linux PTY: {e}"))?;
        // SAFETY: `master` is an `OwnedFd` whose file descriptor stays open for the lifetime of `AsyncFd`.
        let master_async = Arc::new(
            unsafe { AsyncFd::register(master) }
                .map_err(|e| format!("Failed to register PTY master fd: {e}"))?,
        );

        let (shell_bin, shell_args) = default_shell_command();
        let mut cmd = Command::new(&shell_bin);
        cmd.args(&shell_args);
        if let Some(startup) = startup_command {
            // `sh -i -c '<cmd>; exec "$0" -i' <shell>`: `$0` is the shell's own path, so the
            // follow-up shell needs no quoting.
            cmd.arg("-c")
                .arg(format!("{startup}; exec \"$0\" -i"))
                .arg(&shell_bin);
        }
        cmd.current_dir(cwd)
            .env("PATH", enriched_path())
            .env("TERM", "xterm-256color")
            .env("COLORTERM", "truecolor")
            .env_remove("NO_COLOR")
            .env_remove("FORCE_COLOR")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());

        if std::env::var_os("SHELL")
            .filter(|v| !v.is_empty())
            .is_none()
        {
            cmd.env("SHELL", &shell_bin);
        }
        if std::env::var_os("LANG").filter(|v| !v.is_empty()).is_none() {
            cmd.env("LANG", "C.UTF-8");
        }

        let slave_raw = slave.as_raw_fd();
        unsafe {
            cmd.pre_exec(move || {
                let mut empty_set: libc::sigset_t = std::mem::zeroed();
                libc::sigemptyset(&mut empty_set);
                libc::sigprocmask(libc::SIG_SETMASK, &empty_set, std::ptr::null_mut());
                for sig in [
                    libc::SIGHUP,
                    libc::SIGTERM,
                    libc::SIGPIPE,
                    libc::SIGINT,
                    libc::SIGQUIT,
                    libc::SIGTSTP,
                    libc::SIGTTIN,
                    libc::SIGTTOU,
                    libc::SIGCHLD,
                ] {
                    libc::signal(sig, libc::SIG_DFL);
                }
                if libc::setsid() == -1 {
                    return Err(io::Error::last_os_error());
                }
                if libc::ioctl(slave_raw, libc::TIOCSCTTY as _, 0) == -1 {
                    return Err(io::Error::last_os_error());
                }
                if libc::dup2(slave_raw, 0) == -1
                    || libc::dup2(slave_raw, 1) == -1
                    || libc::dup2(slave_raw, 2) == -1
                {
                    return Err(io::Error::last_os_error());
                }
                if slave_raw > 2 {
                    libc::close(slave_raw);
                }
                Ok(())
            });
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("Failed to start interactive shell ({shell_bin}): {e}"))?;

        // Close slave fd in parent immediately so EOF/EIO propagates cleanly on child exit.
        drop(slave);

        let Some(pid) = child.id() else {
            let _ = child.start_kill();
            let _ = child.try_wait();
            return Err("Interactive shell exited immediately after spawn".to_string());
        };

        let pidfd = open_pidfd(pid);
        // SAFETY: `fd` is a freshly dup'd `OwnedFd` kept alive by the `AsyncFd` until dropped.
        let pidfd_wait = pidfd
            .as_ref()
            .and_then(|fd| dup_cloexec(fd).ok())
            .and_then(|fd| unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE) }.ok());

        let state = Arc::new(Mutex::new(PtyStreamState {
            ring: PtyRingBuffer::new(PTY_BUFFER_BYTES),
            cols,
            rows,
            running: true,
            exit_code: None,
            exit_signal: None,
            subscribers: HashMap::new(),
        }));

        let reaped = Arc::new(Mutex::new(false));
        let (input_tx, mut input_rx) = mpsc::channel::<PendingInput>(PTY_INPUT_QUEUE_CAPACITY);
        let pending_input_bytes = Arc::new(AtomicUsize::new(0));
        let (shutdown_tx, mut shutdown_write) = watch::channel(false);
        let mut shutdown_read = shutdown_tx.subscribe();
        let (reader_done_tx, reader_done_rx) = watch::channel(false);

        // Async writer task preserves strict byte ordering and cancels cleanly on terminate().
        let master_write = master_async.clone();
        let writer_handle = tokio::spawn(async move {
            loop {
                let item = tokio::select! {
                    biased;
                    res = shutdown_write.changed() => {
                        if res.is_err() || *shutdown_write.borrow() {
                            break;
                        }
                        continue;
                    }
                    msg = input_rx.recv() => match msg {
                        Some(b) => b,
                        None => break,
                    },
                };
                let bytes = item.data.as_slice();
                if bytes.is_empty() {
                    continue;
                }
                let mut offset = 0;
                while offset < bytes.len() {
                    let mut guard = tokio::select! {
                        biased;
                        res = shutdown_write.changed() => {
                            if res.is_err() || *shutdown_write.borrow() {
                                return;
                            }
                            continue;
                        }
                        res = master_write.writable() => match res {
                            Ok(g) => g,
                            Err(_) => return,
                        },
                    };
                    loop {
                        let n = unsafe {
                            libc::write(
                                master_write.as_raw_fd(),
                                bytes[offset..].as_ptr() as *const libc::c_void,
                                bytes.len() - offset,
                            )
                        };
                        if n > 0 {
                            offset += n as usize;
                            if offset >= bytes.len() {
                                break;
                            }
                        } else if n == 0 {
                            return;
                        } else {
                            let err = io::Error::last_os_error();
                            match err.kind() {
                                io::ErrorKind::WouldBlock => {
                                    guard.clear_ready();
                                    break;
                                }
                                io::ErrorKind::Interrupted => continue,
                                _ => return,
                            }
                        }
                    }
                }
            }
        });

        // Async reader task pumps non-blocking PTY master bytes into the sequenced ring buffer.
        let master_read = master_async.clone();
        let read_state = state.clone();
        let reader_handle = tokio::spawn(async move {
            let mut buf = [0u8; PTY_READ_CHUNK_BYTES];
            loop {
                if *shutdown_read.borrow() {
                    break;
                }
                let mut guard = tokio::select! {
                    biased;
                    res = shutdown_read.changed() => {
                        if res.is_err() || *shutdown_read.borrow() {
                            break;
                        }
                        continue;
                    }
                    res = master_read.readable() => match res {
                        Ok(g) => g,
                        Err(_) => break,
                    },
                };
                let mut eof = false;
                let mut drained = false;
                for _ in 0..4 {
                    let n = unsafe {
                        libc::read(
                            master_read.as_raw_fd(),
                            buf.as_mut_ptr() as *mut libc::c_void,
                            buf.len(),
                        )
                    };
                    if n > 0 {
                        append_pty_chunk(&read_state, buf[..n as usize].to_vec());
                        if *shutdown_read.borrow() {
                            eof = true;
                            break;
                        }
                    } else if n == 0 {
                        eof = true;
                        break;
                    } else {
                        let err = io::Error::last_os_error();
                        match err.kind() {
                            io::ErrorKind::WouldBlock => {
                                guard.clear_ready();
                                drained = true;
                                break;
                            }
                            io::ErrorKind::Interrupted => continue,
                            // Linux PTY master returns EIO once the last slave fd closes.
                            _ => {
                                eof = true;
                                break;
                            }
                        }
                    }
                }
                if eof {
                    break;
                }
                if !drained {
                    drop(guard);
                    tokio::task::yield_now().await;
                }
            }
            let _ = reader_done_tx.send(true);
        });

        let session = Arc::new(Self {
            session_id: rand_hex(8),
            pid,
            slave_tty_nr,
            pidfd,
            reaped: reaped.clone(),
            terminated: AtomicBool::new(false),
            master_ctrl: Mutex::new(Some(master_async)),
            input_tx: Mutex::new(Some(input_tx)),
            pending_input_bytes,
            shutdown_tx,
            #[cfg(test)]
            reader_done_rx: reader_done_rx.clone(),
            reader_handle: Mutex::new(Some(reader_handle)),
            writer_handle: Mutex::new(Some(writer_handle)),
            state: state.clone(),
            next_sub_id: AtomicU64::new(1),
        });

        // Reap the child process, drain trailing PTY output, and broadcast the terminal exit event.
        let wait_session = Arc::downgrade(&session);
        let wait_state = state;
        let mut wait_reader_done = reader_done_rx;
        tokio::spawn(async move {
            let status = if let Some(pidfd_async) = pidfd_wait {
                // Wait for child exit without reaping yet so `reaped` is set BEFORE the PID can be reused.
                let _ = pidfd_async.readable().await;
                let _ = tokio::time::timeout(
                    PTY_EXIT_DRAIN_TIMEOUT,
                    wait_reader_done.wait_for(|done| *done),
                )
                .await;
                {
                    let mut guard = reaped.lock_recovered();
                    *guard = true;
                }
                child.wait().await.ok()
            } else {
                let st = child.wait().await.ok();
                {
                    let mut guard = reaped.lock_recovered();
                    *guard = true;
                }
                let _ = tokio::time::timeout(
                    PTY_EXIT_DRAIN_TIMEOUT,
                    wait_reader_done.wait_for(|done| *done),
                )
                .await;
                st
            };

            let exit_code = status.and_then(|s| s.code());
            let exit_signal = status.and_then(|s| s.signal());
            if let Some(sess) = wait_session.upgrade() {
                sess.input_tx.lock_recovered().take();
            }
            let mut st = wait_state.lock_recovered();
            let was_running = st.running;
            st.running = false;
            st.exit_code = exit_code;
            st.exit_signal = exit_signal;
            if was_running {
                let ev = PtyServerEvent::Exit {
                    exit_code,
                    signal: exit_signal,
                };
                st.subscribers
                    .retain(|_, tx| tx.try_send(ev.clone()).is_ok());
            }
        });

        Ok(session)
    }

    #[cfg(test)]
    pub fn session_id(&self) -> &str {
        &self.session_id
    }

    #[cfg(test)]
    pub fn pid(&self) -> u32 {
        self.pid
    }

    #[cfg(test)]
    pub fn is_reader_finished(&self) -> bool {
        *self.reader_done_rx.borrow() || self.reader_done_rx.has_changed().is_err()
    }

    pub fn dimensions(&self) -> (u16, u16) {
        let st = self.state.lock_recovered();
        (st.cols, st.rows)
    }

    pub fn attach(&self, client_session_id: Option<&str>, after_seq: u64) -> PtyAttachSnapshot {
        let sub_id = self.next_sub_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = mpsc::channel(PTY_SUBSCRIBER_QUEUE_CAPACITY);

        let mut st = self.state.lock_recovered();
        let session_mismatch = client_session_id
            .filter(|s| !s.is_empty())
            .is_some_and(|s| s != self.session_id);
        let (replay_from, truncated, replay_chunks) =
            st.ring
                .replay(session_mismatch, after_seq, PTY_REPLAY_CHUNK_BYTES);

        st.subscribers.insert(sub_id, tx);

        PtyAttachSnapshot {
            session_id: self.session_id.clone(),
            cols: st.cols,
            rows: st.rows,
            base_seq: st.ring.base_seq(),
            next_seq: st.ring.next_seq(),
            replay_from,
            truncated,
            running: st.running,
            exit_code: st.exit_code,
            exit_signal: st.exit_signal,
            replay_chunks,
            subscriber_id: sub_id,
            rx,
        }
    }

    pub fn detach(&self, subscriber_id: u64) {
        self.state
            .lock_recovered()
            .subscribers
            .remove(&subscriber_id);
    }

    pub fn write_input(&self, data: Vec<u8>) -> bool {
        if data.is_empty() {
            return true;
        }
        let len = data.len();
        let mut span = trace::span("pty.input");
        span.arg_int("bytes", len as i64);
        let mut cur = self.pending_input_bytes.load(Ordering::Relaxed);
        loop {
            let Some(next) = cur
                .checked_add(len)
                .filter(|&n| n <= PTY_INPUT_MAX_PENDING_BYTES)
            else {
                return false;
            };
            match self.pending_input_bytes.compare_exchange_weak(
                cur,
                next,
                Ordering::AcqRel,
                Ordering::Relaxed,
            ) {
                Ok(_) => break,
                Err(actual) => cur = actual,
            }
        }
        let item = PendingInput {
            data,
            pending_bytes: Arc::clone(&self.pending_input_bytes),
        };
        let guard = self.input_tx.lock_recovered();
        match guard.as_ref() {
            Some(tx) => tx.try_send(item).is_ok(),
            None => false,
        }
    }

    pub fn resize(&self, cols: u16, rows: u16) -> Result<(u16, u16), String> {
        let cols = clamp_cols(cols);
        let rows = clamp_rows(rows);
        let fd_guard = self.master_ctrl.lock_recovered();
        let Some(ref fd) = *fd_guard else {
            return Err("PTY session is closed".to_string());
        };
        set_winsize_fd(fd.as_raw_fd(), cols, rows)
            .map_err(|e| format!("Failed to resize PTY: {e}"))?;
        let mut st = self.state.lock_recovered();
        st.cols = cols;
        st.rows = rows;
        Ok((cols, rows))
    }

    /// Phase 1 of shutdown: idempotently signal the PTY session (`SIGHUP` + `SIGCONT`),
    /// stop reader/writer tasks, close the master fd, and detach subscribers.
    fn begin_terminate(&self) -> Option<TerminatePending> {
        if self.terminated.swap(true, Ordering::AcqRel) {
            return None;
        }
        self.input_tx.lock_recovered().take();

        let daemon_pgid = unsafe { libc::getpgrp() };
        let mut master_guard = self.master_ctrl.lock_recovered();
        let fg_pgrp = master_guard.as_ref().and_then(|m| {
            let p = unsafe { libc::tcgetpgrp(m.as_raw_fd()) };
            (p > 1 && p != daemon_pgid).then_some(p)
        });

        let pending = signal_session_hup(
            self.pid,
            self.slave_tty_nr,
            self.pidfd.as_ref(),
            &self.reaped,
            fg_pgrp,
        );

        // Cancel reader & writer tasks and drop the master fd so the kernel closes the PTY.
        let _ = self.shutdown_tx.send(true);
        if let Some(h) = self.reader_handle.lock_recovered().take() {
            h.abort();
        }
        if let Some(h) = self.writer_handle.lock_recovered().take() {
            h.abort();
        }
        master_guard.take();
        drop(master_guard);

        let mut st = self.state.lock_recovered();
        st.running = false;
        st.subscribers.clear();
        drop(st);

        pending
    }

    fn has_living_session_procs(&self, pending: &TerminatePending) -> bool {
        has_living_session_procs_for(self.pid, self.slave_tty_nr, pending)
    }

    fn escalate_sigkill(&self, pending: &TerminatePending) {
        escalate_sigkill_for(
            self.pid,
            self.slave_tty_nr,
            self.pidfd.as_ref(),
            &self.reaped,
            pending,
        );
    }

    pub fn terminate(&self) {
        let Some(pending) = self.begin_terminate() else {
            return;
        };
        wait_and_escalate_blocking(
            self.pid,
            self.slave_tty_nr,
            self.pidfd.as_ref(),
            &self.reaped,
            &pending,
        );
    }

    /// Terminates this PTY session on Tokio's blocking pool so async worker threads never
    /// block on `/proc` scans or the `PTY_TERMINATE_GRACE` sleep loop.
    pub async fn terminate_async(self: &Arc<Self>) {
        if self.terminated.load(Ordering::Acquire) {
            return;
        }
        let session = Arc::clone(self);
        let _ = tokio::task::spawn_blocking(move || session.terminate()).await;
    }
}

fn signal_session_hup(
    pid: u32,
    slave_tty_nr: i32,
    pidfd: Option<&OwnedFd>,
    reaped: &Mutex<bool>,
    fg_pgrp: Option<libc::pid_t>,
) -> Option<TerminatePending> {
    let daemon_pid = std::process::id() as libc::pid_t;
    let daemon_pgid = unsafe { libc::getpgrp() };
    let shell_pid = pid as libc::pid_t;

    let (is_reaped, tracked_pids) = {
        let reaped_guard = reaped.lock_recovered();
        let is_reaped = *reaped_guard;
        let required_tty = is_reaped.then_some(slave_tty_nr);
        let session_procs = find_session_procs(shell_pid, required_tty);

        let mut pgrps = HashSet::new();
        if let Some(fg) = fg_pgrp {
            pgrps.insert(fg);
        }
        if !is_reaped {
            pgrps.insert(shell_pid);
        }
        let mut pids = Vec::with_capacity(session_procs.len());
        for proc_stat in &session_procs {
            if proc_stat.pgrp > 1 && proc_stat.pgrp != daemon_pgid {
                pgrps.insert(proc_stat.pgrp);
            }
            pids.push(proc_stat.pid);
        }

        for sig in [libc::SIGHUP, libc::SIGCONT] {
            for &pgrp in &pgrps {
                safe_kill_pgrp(pgrp, sig, daemon_pgid);
            }
            for &p in &pids {
                if p != shell_pid {
                    safe_kill_pid(p, sig, daemon_pid);
                }
            }
            if !is_reaped {
                if let Some(pidfd) = pidfd {
                    pidfd_send_signal(pidfd, sig);
                } else {
                    safe_kill_pid(shell_pid, sig, daemon_pid);
                }
            }
        }
        (is_reaped, pids)
    };

    if is_reaped && tracked_pids.is_empty() && fg_pgrp.is_none() {
        None
    } else {
        Some(TerminatePending {
            is_reaped,
            tracked_pids,
        })
    }
}

fn has_living_session_procs_for(pid: u32, slave_tty_nr: i32, pending: &TerminatePending) -> bool {
    let shell_pid = pid as libc::pid_t;
    let required_tty = pending.is_reaped.then_some(slave_tty_nr);

    if !pending.is_reaped {
        if let Some(stat) = read_proc_stat(shell_pid) {
            if !stat.is_zombie && stat.sid == shell_pid {
                return true;
            }
        }
    }
    for &p in &pending.tracked_pids {
        if let Some(stat) = read_proc_stat(p) {
            if !stat.is_zombie
                && stat.sid == shell_pid
                && required_tty.is_none_or(|t| stat.tty_nr == t)
            {
                return true;
            }
        }
    }
    !find_session_procs(shell_pid, required_tty).is_empty()
}

fn escalate_sigkill_for(
    pid: u32,
    slave_tty_nr: i32,
    pidfd: Option<&OwnedFd>,
    reaped: &Mutex<bool>,
    pending: &TerminatePending,
) {
    let daemon_pid = std::process::id() as libc::pid_t;
    let daemon_pgid = unsafe { libc::getpgrp() };
    let shell_pid = pid as libc::pid_t;
    let required_tty = pending.is_reaped.then_some(slave_tty_nr);

    let survivors = find_session_procs(shell_pid, required_tty);
    let mut pgrps = HashSet::new();
    let mut pids = HashSet::new();
    for proc_stat in survivors {
        if proc_stat.pgrp > 1 && proc_stat.pgrp != daemon_pgid {
            pgrps.insert(proc_stat.pgrp);
        }
        pids.insert(proc_stat.pid);
    }
    for &p in &pending.tracked_pids {
        if let Some(stat) = read_proc_stat(p) {
            if !stat.is_zombie
                && stat.sid == shell_pid
                && required_tty.is_none_or(|t| stat.tty_nr == t)
            {
                if stat.pgrp > 1 && stat.pgrp != daemon_pgid {
                    pgrps.insert(stat.pgrp);
                }
                pids.insert(stat.pid);
            }
        }
    }

    for pgrp in pgrps {
        safe_kill_pgrp(pgrp, libc::SIGKILL, daemon_pgid);
    }
    for p in pids {
        if p != shell_pid {
            safe_kill_pid(p, libc::SIGKILL, daemon_pid);
        }
    }

    // For the shell leader itself, use pidfd when available (immune to PID reuse);
    // otherwise gate on `!reaped` under the reaped lock.
    if let Some(pidfd) = pidfd {
        pidfd_send_signal(pidfd, libc::SIGKILL);
    } else {
        let reaped_guard = reaped.lock_recovered();
        if !*reaped_guard {
            safe_kill_pgrp(shell_pid, libc::SIGKILL, daemon_pgid);
            safe_kill_pid(shell_pid, libc::SIGKILL, daemon_pid);
        }
    }
}

fn wait_and_escalate_blocking(
    pid: u32,
    slave_tty_nr: i32,
    pidfd: Option<&OwnedFd>,
    reaped: &Mutex<bool>,
    pending: &TerminatePending,
) {
    let deadline = Instant::now() + PTY_TERMINATE_GRACE;
    while Instant::now() < deadline {
        if !has_living_session_procs_for(pid, slave_tty_nr, pending) {
            return;
        }
        std::thread::sleep(PTY_TERMINATE_POLL);
    }
    if has_living_session_procs_for(pid, slave_tty_nr, pending) {
        escalate_sigkill_for(pid, slave_tty_nr, pidfd, reaped, pending);
    }
}

fn terminate_detached_blocking(
    pid: u32,
    slave_tty_nr: i32,
    pidfd: Option<&OwnedFd>,
    reaped: &Mutex<bool>,
    master: Option<Arc<AsyncFd<OwnedFd>>>,
) {
    let daemon_pgid = unsafe { libc::getpgrp() };
    let fg_pgrp = master.as_ref().and_then(|m| {
        let p = unsafe { libc::tcgetpgrp(m.as_raw_fd()) };
        (p > 1 && p != daemon_pgid).then_some(p)
    });
    let pending = signal_session_hup(pid, slave_tty_nr, pidfd, reaped, fg_pgrp);
    drop(master);
    if let Some(pending) = pending {
        wait_and_escalate_blocking(pid, slave_tty_nr, pidfd, reaped, &pending);
    }
}

impl Drop for PtySession {
    fn drop(&mut self) {
        if self.terminated.load(Ordering::Acquire) {
            return;
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            if self.terminated.swap(true, Ordering::AcqRel) {
                return;
            }
            self.input_tx.lock_recovered().take();
            let _ = self.shutdown_tx.send(true);
            if let Some(h) = self.reader_handle.lock_recovered().take() {
                h.abort();
            }
            if let Some(h) = self.writer_handle.lock_recovered().take() {
                h.abort();
            }
            {
                let mut st = self.state.lock_recovered();
                st.running = false;
                st.subscribers.clear();
            }
            let pid = self.pid;
            let slave_tty_nr = self.slave_tty_nr;
            let pidfd = self.pidfd.take();
            let reaped = Arc::clone(&self.reaped);
            let master = self.master_ctrl.lock_recovered().take();
            handle.spawn_blocking(move || {
                terminate_detached_blocking(pid, slave_tty_nr, pidfd.as_ref(), &reaped, master);
            });
            return;
        }
        self.terminate();
    }
}

#[derive(Clone, Default)]
pub struct PtyManager {
    sessions: Arc<Mutex<HashMap<String, Arc<PtySession>>>>,
    /// Commands to run when a tab's first PTY session starts, such as an agent's sign-in.
    startup_commands: Arc<Mutex<HashMap<String, String>>>,
    shutting_down: Arc<AtomicBool>,
}

impl PtyManager {
    pub fn new() -> Self {
        Self::default()
    }

    /// Runs `command` in the shell of `tab_id`'s first PTY session, which starts when the app
    /// attaches. Restarting the terminal later opens a plain shell.
    pub fn set_startup_command(&self, tab_id: &str, command: &str) {
        self.startup_commands
            .lock_recovered()
            .insert(tab_id.to_string(), command.to_string());
    }

    fn take_startup_command(&self, tab_id: &str) -> Option<String> {
        self.startup_commands.lock_recovered().remove(tab_id)
    }

    pub async fn get_or_spawn(
        &self,
        tab_id: &str,
        cwd: &str,
        cols: u16,
        rows: u16,
    ) -> Result<Arc<PtySession>, String> {
        {
            let map = self.sessions.lock_recovered();
            if self.shutting_down.load(Ordering::Acquire) {
                return Err("Daemon is shutting down".to_string());
            }
            if let Some(existing) = map.get(tab_id).cloned() {
                return Ok(existing);
            }
        }
        let startup = self.take_startup_command(tab_id);
        let spawned = PtySession::spawn_async(cwd.to_string(), cols, rows, startup).await?;
        enum InsertOutcome {
            Inserted(Option<Arc<PtySession>>),
            Existing(Arc<PtySession>),
            ShuttingDown,
        }
        let outcome = {
            let mut map = self.sessions.lock_recovered();
            if self.shutting_down.load(Ordering::Acquire) {
                InsertOutcome::ShuttingDown
            } else if let Some(existing) = map.get(tab_id).cloned() {
                InsertOutcome::Existing(existing)
            } else {
                InsertOutcome::Inserted(map.insert(tab_id.to_string(), spawned.clone()))
            }
        };
        match outcome {
            InsertOutcome::ShuttingDown => {
                spawned.terminate_async().await;
                Err("Daemon is shutting down".to_string())
            }
            InsertOutcome::Existing(existing) => {
                spawned.terminate_async().await;
                Ok(existing)
            }
            InsertOutcome::Inserted(displaced) => {
                if let Some(prev) = displaced {
                    prev.terminate_async().await;
                }
                Ok(spawned)
            }
        }
    }

    pub async fn restart(
        &self,
        tab_id: &str,
        cwd: &str,
        cols: u16,
        rows: u16,
    ) -> Result<Arc<PtySession>, String> {
        let old = {
            let mut map = self.sessions.lock_recovered();
            if self.shutting_down.load(Ordering::Acquire) {
                return Err("Daemon is shutting down".to_string());
            }
            map.remove(tab_id)
        };
        if let Some(prev) = old {
            prev.terminate_async().await;
        }
        let startup = self.take_startup_command(tab_id);
        let spawned = PtySession::spawn_async(cwd.to_string(), cols, rows, startup).await?;
        enum InsertOutcome {
            Inserted(Option<Arc<PtySession>>),
            ShuttingDown,
        }
        let outcome = {
            let mut map = self.sessions.lock_recovered();
            if self.shutting_down.load(Ordering::Acquire) {
                InsertOutcome::ShuttingDown
            } else {
                InsertOutcome::Inserted(map.insert(tab_id.to_string(), spawned.clone()))
            }
        };
        match outcome {
            InsertOutcome::ShuttingDown => {
                spawned.terminate_async().await;
                Err("Daemon is shutting down".to_string())
            }
            InsertOutcome::Inserted(displaced) => {
                if let Some(prev) = displaced {
                    prev.terminate_async().await;
                }
                Ok(spawned)
            }
        }
    }

    pub async fn kill_and_remove(&self, tab_id: &str) {
        self.startup_commands.lock_recovered().remove(tab_id);
        let session = self.sessions.lock_recovered().remove(tab_id);
        if let Some(session) = session {
            session.terminate_async().await;
        }
    }

    pub async fn shutdown_all(&self) {
        let all: Vec<Arc<PtySession>> = {
            let mut map = self.sessions.lock_recovered();
            self.shutting_down.store(true, Ordering::Release);
            map.drain().map(|(_, s)| s).collect()
        };
        if all.is_empty() {
            return;
        }
        let _ = tokio::task::spawn_blocking(move || {
            let mut pending: Vec<(Arc<PtySession>, TerminatePending)> = Vec::new();
            for session in all {
                if let Some(p) = session.begin_terminate() {
                    pending.push((session, p));
                }
            }
            if pending.is_empty() {
                return;
            }
            let deadline = Instant::now() + PTY_TERMINATE_GRACE;
            while Instant::now() < deadline {
                pending.retain(|(sess, p)| sess.has_living_session_procs(p));
                if pending.is_empty() {
                    return;
                }
                std::thread::sleep(PTY_TERMINATE_POLL);
            }
            for (sess, p) in pending {
                if sess.has_living_session_procs(&p) {
                    sess.escalate_sigkill(&p);
                }
            }
        })
        .await;
    }
}

pub fn encode_output_frame(start_seq: u64, data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + data.len());
    out.extend_from_slice(&start_seq.to_be_bytes());
    out.extend_from_slice(data);
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    async fn read_until(snap: &mut PtyAttachSnapshot, collected: &mut Vec<u8>, marker: &str) {
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline
            && !String::from_utf8_lossy(collected).contains(marker)
        {
            if let Ok(Some(PtyServerEvent::Output { data, .. })) =
                tokio::time::timeout(Duration::from_millis(200), snap.rx.recv()).await
            {
                collected.extend_from_slice(&data);
            }
        }
    }

    #[tokio::test]
    async fn startup_command_runs_once_then_leaves_an_interactive_shell() {
        let cwd = std::env::temp_dir().to_string_lossy().to_string();
        let manager = PtyManager::new();
        manager.set_startup_command("t1", "echo STARTUP_$((40 + 2))");
        let session = manager
            .get_or_spawn("t1", &cwd, 80, 24)
            .await
            .expect("spawn PTY");
        let mut snap = session.attach(None, 0);
        let mut collected = Vec::new();
        for (_, chunk) in std::mem::take(&mut snap.replay_chunks) {
            collected.extend_from_slice(&chunk);
        }
        read_until(&mut snap, &mut collected, "STARTUP_42").await;
        assert!(
            String::from_utf8_lossy(&collected).contains("STARTUP_42"),
            "startup command did not run: {}",
            String::from_utf8_lossy(&collected)
        );

        // The shell outlives the command and still takes input.
        session.write_input(b"echo AFTER_$((1 + 1))\n".to_vec());
        read_until(&mut snap, &mut collected, "AFTER_2").await;
        assert!(String::from_utf8_lossy(&collected).contains("AFTER_2"));
        session.detach(snap.subscriber_id);

        // A restarted terminal is a plain shell: the command was used up.
        assert!(manager.take_startup_command("t1").is_none());
        manager.shutdown_all().await;
    }

    #[tokio::test]
    async fn pty_session_echo_resize_and_reconnect_replay() {
        let tmp = std::env::temp_dir();
        let cwd = tmp.to_string_lossy().to_string();
        let session = PtySession::spawn(&cwd, 80, 24, None).expect("spawn PTY");

        let mut snap = session.attach(None, 0);
        assert!(snap.running);
        assert_eq!(snap.cols, 80);
        assert_eq!(snap.rows, 24);
        assert!(!snap.truncated);

        session.write_input(b"echo PTY_HELLO_141\n".to_vec());

        let mut collected = Vec::new();
        let mut last_seq = snap.next_seq;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            match tokio::time::timeout(Duration::from_millis(200), snap.rx.recv()).await {
                Ok(Some(PtyServerEvent::Output { start_seq, data })) => {
                    assert_eq!(start_seq, last_seq);
                    last_seq += data.len() as u64;
                    collected.extend_from_slice(&data);
                    if String::from_utf8_lossy(&collected).contains("PTY_HELLO_141") {
                        break;
                    }
                }
                Ok(Some(PtyServerEvent::Exit { .. })) => break,
                _ => {}
            }
        }
        assert!(
            String::from_utf8_lossy(&collected).contains("PTY_HELLO_141"),
            "expected echoed marker in PTY output, got: {}",
            String::from_utf8_lossy(&collected)
        );
        session.detach(snap.subscriber_id);

        // Resize PTY and verify stty reports new dimensions.
        let (c, r) = session.resize(100, 32).expect("resize PTY");
        assert_eq!((c, r), (100, 32));
        assert_eq!(session.dimensions(), (100, 32));
        session.write_input(b"stty size\n".to_vec());

        // Reconnect from last_seq: should NOT be truncated and should get the stty size output.
        let mut snap2 = session.attach(Some(session.session_id()), last_seq);
        assert!(!snap2.truncated);
        assert_eq!(snap2.replay_from, last_seq);
        let mut after_bytes = Vec::new();
        for (_, chunk) in snap2.replay_chunks {
            after_bytes.extend_from_slice(&chunk);
        }
        let deadline2 = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline2
            && !String::from_utf8_lossy(&after_bytes).contains("32 100")
        {
            if let Ok(Some(PtyServerEvent::Output { data, .. })) =
                tokio::time::timeout(Duration::from_millis(200), snap2.rx.recv()).await
            {
                after_bytes.extend_from_slice(&data);
            }
        }
        assert!(
            String::from_utf8_lossy(&after_bytes).contains("32 100"),
            "expected stty size '32 100', got: {}",
            String::from_utf8_lossy(&after_bytes)
        );
        session.detach(snap2.subscriber_id);

        // Cold reattach from seq=0 with no session_id replays from base_seq (0) and contains both outputs.
        let snap_cold = session.attach(None, 0);
        assert!(!snap_cold.truncated);
        let mut cold_bytes = Vec::new();
        for (_, chunk) in snap_cold.replay_chunks {
            cold_bytes.extend_from_slice(&chunk);
        }
        let cold_str = String::from_utf8_lossy(&cold_bytes);
        assert!(cold_str.contains("PTY_HELLO_141"));
        assert!(cold_str.contains("32 100"));
        session.detach(snap_cold.subscriber_id);

        session.terminate();
    }

    #[tokio::test]
    async fn terminate_kills_foreground_and_background_jobs_and_exits_reader() {
        let tmp = std::env::temp_dir();
        let cwd = tmp.to_string_lossy().to_string();
        let session = PtySession::spawn(&cwd, 80, 24, None).expect("spawn PTY");
        let mut snap = session.attach(None, 0);

        // Start a background sleep (ignoring SIGHUP to test SIGKILL escalation) and a foreground sleep.
        session.write_input(
            b"(trap '' HUP; sleep 60) & BGPID=$!; echo BG_PID=$BGPID; sleep 60\n".to_vec(),
        );

        let mut out = String::new();
        let mut bg_pid: Option<libc::pid_t> = None;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            if let Ok(Some(PtyServerEvent::Output { data, .. })) =
                tokio::time::timeout(Duration::from_millis(200), snap.rx.recv()).await
            {
                out.push_str(&String::from_utf8_lossy(&data));
                for line in out.lines() {
                    if let Some(rest) = line.trim().strip_prefix("BG_PID=") {
                        if let Ok(p) = rest.trim().parse::<libc::pid_t>() {
                            bg_pid = Some(p);
                        }
                    }
                }
                if bg_pid.is_some() {
                    break;
                }
            }
        }
        let bg_pid = bg_pid.unwrap_or_else(|| panic!("BG_PID never appeared in output: {out:?}"));
        // Give the foreground `sleep 60` a moment to spawn in its own job-control pgrp.
        tokio::time::sleep(Duration::from_millis(150)).await;
        let session_procs_before = find_session_procs(session.pid() as libc::pid_t, None);
        assert!(
            session_procs_before.len() >= 2,
            "expected bash + job children in session, got: {session_procs_before:?}"
        );

        session.terminate();
        // Calling terminate() a second time must be an idempotent no-op.
        session.terminate();

        // Allow Tokio to poll the cancelled reader/writer tasks.
        let reader_deadline = tokio::time::Instant::now() + Duration::from_secs(2);
        while !session.is_reader_finished() && tokio::time::Instant::now() < reader_deadline {
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        assert!(
            session.is_reader_finished(),
            "PTY reader task did not exit promptly after terminate()"
        );

        // Verify background SIGHUP-ignoring job and all foreground jobs in the session are dead.
        let dead_deadline = tokio::time::Instant::now() + Duration::from_secs(2);
        loop {
            let bg_alive = read_proc_stat(bg_pid)
                .is_some_and(|st| !st.is_zombie && st.sid == session.pid() as libc::pid_t);
            let remaining = find_session_procs(session.pid() as libc::pid_t, None);
            if !bg_alive && remaining.is_empty() {
                break;
            }
            assert!(
                tokio::time::Instant::now() < dead_deadline,
                "Orphaned PTY jobs survived terminate(): bg_alive={bg_alive} remaining={remaining:?}"
            );
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    }

    #[tokio::test]
    async fn trailing_output_is_delivered_before_exit_event() {
        let tmp = std::env::temp_dir();
        let cwd = tmp.to_string_lossy().to_string();
        let session = PtySession::spawn(&cwd, 80, 24, None).expect("spawn PTY");
        let mut snap = session.attach(None, 0);

        session.write_input(b"echo TRAILING_BYE_141; exit 0\n".to_vec());

        let mut collected = String::new();
        let mut saw_exit_code = None;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
        while tokio::time::Instant::now() < deadline {
            match tokio::time::timeout(Duration::from_millis(200), snap.rx.recv()).await {
                Ok(Some(PtyServerEvent::Output { data, .. })) => {
                    collected.push_str(&String::from_utf8_lossy(&data));
                }
                Ok(Some(PtyServerEvent::Exit { exit_code, .. })) => {
                    saw_exit_code = Some(exit_code);
                    break;
                }
                Ok(None) => break,
                Err(_) => {}
            }
        }
        assert_eq!(saw_exit_code, Some(Some(0)), "expected Exit(0)");
        assert!(
            collected.contains("TRAILING_BYE_141"),
            "trailing output must arrive BEFORE Exit event; got: {collected:?}"
        );
    }

    #[tokio::test]
    async fn pty_manager_rejects_spawns_after_shutdown_all() {
        let mgr = PtyManager::new();
        let cwd = std::env::temp_dir().to_string_lossy().to_string();
        let _sess = mgr
            .get_or_spawn("tab-shut", &cwd, 80, 24)
            .await
            .expect("initial spawn");
        mgr.shutdown_all().await;
        assert!(mgr.get_or_spawn("tab-shut", &cwd, 80, 24).await.is_err());
        assert!(mgr.restart("tab-shut", &cwd, 80, 24).await.is_err());
    }

    #[tokio::test]
    async fn lagging_subscriber_is_disconnected_when_bounded_queue_fills() {
        let state = Mutex::new(PtyStreamState {
            ring: PtyRingBuffer::new(PTY_BUFFER_BYTES),
            cols: 80,
            rows: 24,
            running: true,
            exit_code: None,
            exit_signal: None,
            subscribers: HashMap::new(),
        });
        let (tx, mut rx) = mpsc::channel(PTY_SUBSCRIBER_QUEUE_CAPACITY);
        state.lock_recovered().subscribers.insert(1, tx);

        for _ in 0..=PTY_SUBSCRIBER_QUEUE_CAPACITY {
            append_pty_chunk(&state, vec![b'x'; 64]);
        }

        // The stalled subscriber should have been evicted once the bounded channel filled.
        assert!(state.lock_recovered().subscribers.is_empty());
        // Draining the buffered items reaches None (channel closed).
        let mut count = 0;
        while rx.try_recv().is_ok() {
            count += 1;
        }
        assert_eq!(count, PTY_SUBSCRIBER_QUEUE_CAPACITY);
        assert!(matches!(
            rx.try_recv(),
            Err(mpsc::error::TryRecvError::Disconnected)
        ));
    }

    #[tokio::test]
    async fn pending_input_byte_cap_enforces_limit_and_releases_on_drop() {
        let pending = Arc::new(AtomicUsize::new(0));
        let reserve = |len: usize| -> Option<PendingInput> {
            let mut cur = pending.load(Ordering::Relaxed);
            loop {
                let next = cur
                    .checked_add(len)
                    .filter(|&n| n <= PTY_INPUT_MAX_PENDING_BYTES)?;
                match pending.compare_exchange_weak(cur, next, Ordering::AcqRel, Ordering::Relaxed)
                {
                    Ok(_) => {
                        return Some(PendingInput {
                            data: vec![b'a'; len],
                            pending_bytes: Arc::clone(&pending),
                        });
                    }
                    Err(actual) => cur = actual,
                }
            }
        };

        let chunk_a = reserve(PTY_INPUT_MAX_PENDING_BYTES / 2).expect("half fits");
        let chunk_b = reserve(PTY_INPUT_MAX_PENDING_BYTES / 2).expect("second half fits");
        assert!(reserve(1).is_none(), "exceeding byte cap must be rejected");
        assert_eq!(pending.load(Ordering::Acquire), PTY_INPUT_MAX_PENDING_BYTES);

        drop(chunk_a);
        assert_eq!(
            pending.load(Ordering::Acquire),
            PTY_INPUT_MAX_PENDING_BYTES / 2
        );
        let chunk_c = reserve(1024).expect("space available after drop");
        drop(chunk_b);
        drop(chunk_c);
        assert_eq!(pending.load(Ordering::Acquire), 0);
    }

    async fn arm_sighup_ignoring_child(session: &Arc<PtySession>) -> libc::pid_t {
        let mut snap = session.attach(None, 0);
        session.write_input(
            b"(trap '' HUP; sleep 60) & BGPID=$!; echo BG_PID=$BGPID; echo READY_$((40 + 2))\n"
                .to_vec(),
        );
        let mut collected = Vec::new();
        for (_, chunk) in std::mem::take(&mut snap.replay_chunks) {
            collected.extend_from_slice(&chunk);
        }
        read_until(&mut snap, &mut collected, "READY_42").await;
        let out = String::from_utf8_lossy(&collected);
        let bg_pid = out
            .lines()
            .filter_map(|line| line.trim().strip_prefix("BG_PID="))
            .filter_map(|rest| rest.trim().parse::<libc::pid_t>().ok())
            .next_back()
            .unwrap_or_else(|| panic!("BG_PID missing from PTY output: {out:?}"));
        session.detach(snap.subscriber_id);
        // Allow the subshell to install the HUP trap and start sleep 60.
        tokio::time::sleep(Duration::from_millis(80)).await;
        bg_pid
    }

    /// Runs `op` as a spawned task on a 1-worker Tokio runtime alongside a 5ms ticker on the
    /// same worker thread, returning how many ticks completed *during* `op`.
    async fn run_op_counting_worker_ticks<F, Fut>(op: F) -> usize
    where
        F: FnOnce() -> Fut + Send + 'static,
        Fut: std::future::Future<Output = ()> + Send + 'static,
    {
        let stop = Arc::new(AtomicBool::new(false));
        let ticks = Arc::new(AtomicUsize::new(0));
        let stop_t = Arc::clone(&stop);
        let ticks_t = Arc::clone(&ticks);
        let ticker = tokio::spawn(async move {
            while !stop_t.load(Ordering::Relaxed) {
                tokio::time::sleep(Duration::from_millis(5)).await;
                ticks_t.fetch_add(1, Ordering::Relaxed);
            }
        });
        tokio::time::sleep(Duration::from_millis(10)).await;
        ticks.store(0, Ordering::Relaxed);

        tokio::spawn(op()).await.expect("op task panicked");
        let during = ticks.load(Ordering::Relaxed);
        stop.store(true, Ordering::Relaxed);
        let _ = ticker.await;
        during
    }

    #[test]
    fn pty_terminate_restart_and_shutdown_do_not_block_single_tokio_worker() {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("build 1-worker tokio runtime");

        rt.block_on(async {
            let cwd = std::env::temp_dir().to_string_lossy().to_string();
            let mgr = PtyManager::new();

            // 1. kill_and_remove with a SIGHUP-ignoring child (full 100ms grace window).
            let s1 = mgr.get_or_spawn("t1", &cwd, 80, 24).await.unwrap();
            let _bg1 = arm_sighup_ignoring_child(&s1).await;
            drop(s1);
            let mgr_kill = mgr.clone();
            let kill_ticks = run_op_counting_worker_ticks(move || async move {
                mgr_kill.kill_and_remove("t1").await;
            })
            .await;
            assert!(
                kill_ticks >= 5,
                "kill_and_remove blocked the sole Tokio worker (ticks={kill_ticks}, expected >= 5)"
            );

            // 2. restart with a SIGHUP-ignoring child.
            let s2 = mgr.get_or_spawn("t2", &cwd, 80, 24).await.unwrap();
            let _bg2 = arm_sighup_ignoring_child(&s2).await;
            drop(s2);
            let mgr_restart = mgr.clone();
            let cwd_restart = cwd.clone();
            let restart_ticks = run_op_counting_worker_ticks(move || async move {
                let _ = mgr_restart
                    .restart("t2", &cwd_restart, 80, 24)
                    .await
                    .unwrap();
            })
            .await;
            assert!(
                restart_ticks >= 5,
                "restart blocked the sole Tokio worker (ticks={restart_ticks}, expected >= 5)"
            );

            // 3. shutdown_all with a SIGHUP-ignoring child.
            let s3 = mgr.get_or_spawn("t2", &cwd, 80, 24).await.unwrap();
            let _bg3 = arm_sighup_ignoring_child(&s3).await;
            drop(s3);
            let mgr_shut = mgr.clone();
            let shut_ticks = run_op_counting_worker_ticks(move || async move {
                mgr_shut.shutdown_all().await;
            })
            .await;
            assert!(
                shut_ticks >= 5,
                "shutdown_all blocked the sole Tokio worker (ticks={shut_ticks}, expected >= 5)"
            );
        });
    }

    #[test]
    fn pty_drop_offloads_unterminated_session_without_blocking_worker_and_kills_children() {
        let rt = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(1)
            .enable_all()
            .build()
            .expect("build 1-worker tokio runtime");

        rt.block_on(async {
            let cwd = std::env::temp_dir().to_string_lossy().to_string();
            let session = PtySession::spawn_async(cwd, 80, 24, None)
                .await
                .expect("spawn PTY");
            let sid = session.pid() as libc::pid_t;
            let bg_pid = arm_sighup_ignoring_child(&session).await;

            // Drop directly on the sole Tokio worker without calling terminate_async() first.
            let drop_elapsed = tokio::spawn(async move {
                let start = Instant::now();
                drop(session);
                start.elapsed()
            })
            .await
            .expect("drop task");
            assert!(
                drop_elapsed < PTY_TERMINATE_GRACE / 2,
                "Drop blocked Tokio worker for {drop_elapsed:?} (grace={PTY_TERMINATE_GRACE:?})"
            );

            // Offloaded cleanup must still escalate to SIGKILL and eliminate the HUP-ignoring job.
            let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
            loop {
                let bg_alive = read_proc_stat(bg_pid)
                    .is_some_and(|st| !st.is_zombie && st.sid == sid);
                let remaining = find_session_procs(sid, None);
                if !bg_alive && remaining.is_empty() {
                    break;
                }
                assert!(
                    tokio::time::Instant::now() < deadline,
                    "Orphaned PTY jobs survived offloaded Drop: bg_alive={bg_alive} remaining={remaining:?}"
                );
                tokio::time::sleep(Duration::from_millis(20)).await;
            }
        });
    }
}
