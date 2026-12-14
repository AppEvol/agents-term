//! In-process async TCP fault-injection proxy for daemon network chaos tests.

use std::collections::HashMap;
use std::os::unix::io::{AsRawFd, RawFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, Notify};

#[derive(Clone, Debug, Default)]
pub struct DirectionFault {
    pub blackhole: bool,
    pub bytes_per_sec: Option<u64>,
    pub reset_after_bytes: Option<u64>,
    pub reset_client_only: bool,
    pub one_shot_reset: bool,
    pub max_chunk_bytes: Option<usize>,
    pub jitter_ms: Option<(u64, u64)>,
}

#[derive(Clone, Debug)]
pub struct ChaosProfile {
    pub client_to_server: DirectionFault,
    pub server_to_client: DirectionFault,
    pub seed: u64,
}

impl Default for ChaosProfile {
    fn default() -> Self {
        Self {
            client_to_server: DirectionFault::default(),
            server_to_client: DirectionFault::default(),
            seed: 0x5EED_CAFE_1234_5678,
        }
    }
}

#[derive(Clone, Copy, Debug, Default)]
pub struct ProxyStats {
    pub accepted: u64,
    pub active: u64,
    pub upstream_eof: u64,
    pub client_eof: u64,
    pub resets_injected: u64,
    pub bytes_c2s: u64,
    pub bytes_s2c: u64,
}

#[derive(Clone, Copy)]
enum Direction {
    ClientToServer,
    ServerToClient,
}

struct ActiveConn {
    client_fd: RawFd,
    upstream_fd: RawFd,
    abort_tx: watch::Sender<bool>,
}

struct SharedState {
    profile: Mutex<ChaosProfile>,
    notify: Notify,
    shutdown_tx: watch::Sender<bool>,
    rng_state: AtomicU64,
    next_conn_id: AtomicU64,
    active_conns: Mutex<HashMap<u64, ActiveConn>>,
    accepted: AtomicU64,
    active: AtomicU64,
    upstream_eof: AtomicU64,
    client_eof: AtomicU64,
    resets_injected: AtomicU64,
    bytes_c2s: AtomicU64,
    bytes_s2c: AtomicU64,
}

impl SharedState {
    fn new(seed: u64) -> Self {
        let (shutdown_tx, _) = watch::channel(false);
        Self {
            profile: Mutex::new(ChaosProfile {
                seed,
                ..ChaosProfile::default()
            }),
            notify: Notify::new(),
            shutdown_tx,
            rng_state: AtomicU64::new(if seed == 0 { 1 } else { seed }),
            next_conn_id: AtomicU64::new(1),
            active_conns: Mutex::new(HashMap::new()),
            accepted: AtomicU64::new(0),
            active: AtomicU64::new(0),
            upstream_eof: AtomicU64::new(0),
            client_eof: AtomicU64::new(0),
            resets_injected: AtomicU64::new(0),
            bytes_c2s: AtomicU64::new(0),
            bytes_s2c: AtomicU64::new(0),
        }
    }

    fn fault(&self, dir: Direction) -> DirectionFault {
        let guard = self.profile.lock().unwrap();
        match dir {
            Direction::ClientToServer => guard.client_to_server.clone(),
            Direction::ServerToClient => guard.server_to_client.clone(),
        }
    }

    fn consume_one_shot_reset(&self, dir: Direction) {
        let mut guard = self.profile.lock().unwrap();
        let target = match dir {
            Direction::ClientToServer => &mut guard.client_to_server,
            Direction::ServerToClient => &mut guard.server_to_client,
        };
        if target.one_shot_reset {
            target.reset_after_bytes = None;
            target.one_shot_reset = false;
        }
        self.notify.notify_waiters();
    }

    fn next_jitter(&self, min_ms: u64, max_ms: u64) -> Duration {
        if max_ms <= min_ms {
            return Duration::from_millis(min_ms);
        }
        let mut cur = self.rng_state.load(Ordering::Relaxed);
        loop {
            let mut x = if cur == 0 { 0x9E37_79B9_7F4A_7C15 } else { cur };
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            match self
                .rng_state
                .compare_exchange_weak(cur, x, Ordering::Relaxed, Ordering::Relaxed)
            {
                Ok(_) => {
                    let span = max_ms - min_ms + 1;
                    return Duration::from_millis(min_ms + (x % span));
                }
                Err(actual) => cur = actual,
            }
        }
    }
}

pub struct TcpChaosProxy {
    port: u16,
    shared: Arc<SharedState>,
    thread: Option<JoinHandle<()>>,
}

impl TcpChaosProxy {
    pub fn start(upstream_port: u16) -> Self {
        let (std_listener, port) = super::bind_unique_listener();
        std_listener.set_nonblocking(true).unwrap();
        let shared = Arc::new(SharedState::new(0x5EED_CAFE_1234_5678));
        let thread_shared = Arc::clone(&shared);
        let (ready_tx, ready_rx) = std::sync::mpsc::channel();

        let thread = thread::spawn(move || {
            let rt = tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .expect("build chaos proxy runtime");
            rt.block_on(async move {
                let listener = TcpListener::from_std(std_listener).expect("tokio TcpListener");
                let mut shutdown_rx = thread_shared.shutdown_tx.subscribe();
                let _ = ready_tx.send(());
                loop {
                    if *shutdown_rx.borrow() {
                        break;
                    }
                    tokio::select! {
                        res = listener.accept() => {
                            let Ok((client, _)) = res else { break; };
                            let s = Arc::clone(&thread_shared);
                            tokio::spawn(async move {
                                handle_connection(s, client, upstream_port).await;
                            });
                        }
                        _ = shutdown_rx.changed() => {
                            if *shutdown_rx.borrow() {
                                break;
                            }
                        }
                    }
                }
            });
        });

        ready_rx.recv().expect("chaos proxy ready");
        Self {
            port,
            shared,
            thread: Some(thread),
        }
    }

    pub fn port(&self) -> u16 {
        self.port
    }

    pub fn set_profile(&self, profile: ChaosProfile) {
        self.shared.rng_state.store(
            if profile.seed == 0 { 1 } else { profile.seed },
            Ordering::Relaxed,
        );
        *self.shared.profile.lock().unwrap() = profile;
        self.shared.notify.notify_waiters();
    }

    pub fn clear_faults(&self) {
        self.set_profile(ChaosProfile::default());
    }

    pub fn set_blackhole(&self, enabled: bool) {
        {
            let mut p = self.shared.profile.lock().unwrap();
            p.client_to_server.blackhole = enabled;
            p.server_to_client.blackhole = enabled;
        }
        self.shared.notify.notify_waiters();
    }

    pub fn reset_all_active(&self) {
        let guard = self.shared.active_conns.lock().unwrap();
        let mut count = 0u64;
        for conn in guard.values() {
            set_linger_zero_fd(conn.client_fd);
            set_linger_zero_fd(conn.upstream_fd);
            let _ = conn.abort_tx.send(true);
            count += 1;
        }
        self.shared
            .resets_injected
            .fetch_add(count, Ordering::Relaxed);
    }

    pub fn stats(&self) -> ProxyStats {
        ProxyStats {
            accepted: self.shared.accepted.load(Ordering::Relaxed),
            active: self.shared.active.load(Ordering::Relaxed),
            upstream_eof: self.shared.upstream_eof.load(Ordering::Relaxed),
            client_eof: self.shared.client_eof.load(Ordering::Relaxed),
            resets_injected: self.shared.resets_injected.load(Ordering::Relaxed),
            bytes_c2s: self.shared.bytes_c2s.load(Ordering::Relaxed),
            bytes_s2c: self.shared.bytes_s2c.load(Ordering::Relaxed),
        }
    }
}

impl Drop for TcpChaosProxy {
    fn drop(&mut self) {
        let _ = self.shared.shutdown_tx.send(true);
        {
            let guard = self.shared.active_conns.lock().unwrap();
            for conn in guard.values() {
                let _ = conn.abort_tx.send(true);
            }
        }
        self.shared.notify.notify_waiters();
        if let Some(handle) = self.thread.take() {
            let _ = handle.join();
        }
    }
}

fn set_linger_zero_fd(fd: RawFd) {
    let linger = libc::linger {
        l_onoff: 1,
        l_linger: 0,
    };
    // SAFETY: `fd` belongs to a live `TcpStream` whose halves are only dropped after
    // `active_conns` removes the entry in `handle_connection`.
    unsafe {
        let _ = libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_LINGER,
            (&raw const linger).cast::<libc::c_void>(),
            std::mem::size_of::<libc::linger>() as libc::socklen_t,
        );
    }
}

async fn handle_connection(shared: Arc<SharedState>, client: TcpStream, upstream_port: u16) {
    let _ = client.set_nodelay(true);
    let Ok(upstream) = TcpStream::connect(("127.0.0.1", upstream_port)).await else {
        return;
    };
    let _ = upstream.set_nodelay(true);

    let conn_id = shared.next_conn_id.fetch_add(1, Ordering::Relaxed);
    let (abort_tx, abort_rx1) = watch::channel(false);
    let abort_rx2 = abort_tx.subscribe();
    let client_fd = client.as_raw_fd();
    let upstream_fd = upstream.as_raw_fd();

    shared.accepted.fetch_add(1, Ordering::Relaxed);
    shared.active.fetch_add(1, Ordering::Relaxed);
    shared.active_conns.lock().unwrap().insert(
        conn_id,
        ActiveConn {
            client_fd,
            upstream_fd,
            abort_tx: abort_tx.clone(),
        },
    );

    let (client_read, client_write) = client.into_split();
    let (upstream_read, upstream_write) = upstream.into_split();

    let s1 = Arc::clone(&shared);
    let atx1 = abort_tx.clone();
    let t1 = tokio::spawn(async move {
        pump_direction(
            s1,
            Direction::ClientToServer,
            client_read,
            upstream_write,
            client_fd,
            upstream_fd,
            atx1,
            abort_rx1,
        )
        .await
    });

    let s2 = Arc::clone(&shared);
    let atx2 = abort_tx;
    let t2 = tokio::spawn(async move {
        pump_direction(
            s2,
            Direction::ServerToClient,
            upstream_read,
            client_write,
            client_fd,
            upstream_fd,
            atx2,
            abort_rx2,
        )
        .await
    });

    let (halves_1, halves_2) = tokio::join!(t1, t2);
    shared.active_conns.lock().unwrap().remove(&conn_id);
    drop(halves_1);
    drop(halves_2);
    shared.active.fetch_sub(1, Ordering::Relaxed);
}

#[allow(clippy::too_many_arguments)]
async fn pump_direction(
    shared: Arc<SharedState>,
    dir: Direction,
    mut reader: tokio::net::tcp::OwnedReadHalf,
    mut writer: tokio::net::tcp::OwnedWriteHalf,
    client_fd: RawFd,
    upstream_fd: RawFd,
    abort_tx: watch::Sender<bool>,
    mut abort_rx: watch::Receiver<bool>,
) -> (
    tokio::net::tcp::OwnedReadHalf,
    tokio::net::tcp::OwnedWriteHalf,
) {
    let mut buf = [0u8; 8192];
    let mut forwarded = 0u64;
    let start = Instant::now();
    let mut shutdown_rx = shared.shutdown_tx.subscribe();

    loop {
        if *shutdown_rx.borrow() || *abort_rx.borrow() {
            break;
        }
        let n = tokio::select! {
            res = reader.read(&mut buf) => match res {
                Ok(0) => {
                    handle_eof(&shared, dir, &mut writer, &mut abort_rx, &mut shutdown_rx).await;
                    break;
                }
                Ok(n) => n,
                Err(_) => break,
            },
            _ = abort_rx.changed() => break,
            _ = shutdown_rx.changed() => break,
        };
        if shared.fault(dir).blackhole {
            continue;
        }
        if !forward_slice(
            &shared,
            dir,
            &mut writer,
            &buf[..n],
            &mut forwarded,
            start,
            client_fd,
            upstream_fd,
            &abort_tx,
            &mut abort_rx,
            &shutdown_rx,
        )
        .await
        {
            break;
        }
    }
    (reader, writer)
}

async fn handle_eof(
    shared: &Arc<SharedState>,
    dir: Direction,
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    abort_rx: &mut watch::Receiver<bool>,
    shutdown_rx: &mut watch::Receiver<bool>,
) {
    match dir {
        Direction::ClientToServer => {
            shared.client_eof.fetch_add(1, Ordering::Relaxed);
        }
        Direction::ServerToClient => {
            shared.upstream_eof.fetch_add(1, Ordering::Relaxed);
        }
    }
    if shared.fault(dir).blackhole {
        // Keep the peer socket open during a silent blackhole (no FIN/RST).
        while shared.fault(dir).blackhole && !*abort_rx.borrow() && !*shutdown_rx.borrow() {
            tokio::select! {
                _ = shared.notify.notified() => {}
                _ = abort_rx.changed() => break,
                _ = shutdown_rx.changed() => break,
            }
        }
    } else {
        let _ = writer.shutdown().await;
    }
}

#[allow(clippy::too_many_arguments)]
async fn forward_slice(
    shared: &Arc<SharedState>,
    dir: Direction,
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    slice: &[u8],
    forwarded: &mut u64,
    start: Instant,
    client_fd: RawFd,
    upstream_fd: RawFd,
    abort_tx: &watch::Sender<bool>,
    abort_rx: &mut watch::Receiver<bool>,
    shutdown_rx: &watch::Receiver<bool>,
) -> bool {
    let mut offset = 0usize;
    while offset < slice.len() {
        if *shutdown_rx.borrow() || *abort_rx.borrow() {
            return false;
        }
        let fault = shared.fault(dir);
        if fault.blackhole {
            return true;
        }
        if let Some(limit) = fault.reset_after_bytes {
            if *forwarded < limit {
                let remaining = (limit - *forwarded) as usize;
                let to_send = (slice.len() - offset).min(remaining);
                if to_send > 0
                    && !write_paced(
                        shared,
                        dir,
                        &fault,
                        writer,
                        &slice[offset..offset + to_send],
                        forwarded,
                        start,
                        abort_rx,
                    )
                    .await
                {
                    return false;
                }
            }
            trigger_reset(shared, dir, &fault, client_fd, upstream_fd, abort_tx);
            return false;
        }

        let default_chunk = if fault.bytes_per_sec.is_some() {
            512
        } else {
            8192
        };
        let step = fault
            .max_chunk_bytes
            .unwrap_or(default_chunk)
            .max(1)
            .min(slice.len() - offset);
        if !write_paced(
            shared,
            dir,
            &fault,
            writer,
            &slice[offset..offset + step],
            forwarded,
            start,
            abort_rx,
        )
        .await
        {
            return false;
        }
        offset += step;
    }
    true
}

fn trigger_reset(
    shared: &Arc<SharedState>,
    dir: Direction,
    fault: &DirectionFault,
    client_fd: RawFd,
    upstream_fd: RawFd,
    abort_tx: &watch::Sender<bool>,
) {
    set_linger_zero_fd(client_fd);
    if !fault.reset_client_only {
        set_linger_zero_fd(upstream_fd);
    }
    shared.resets_injected.fetch_add(1, Ordering::Relaxed);
    if fault.one_shot_reset {
        shared.consume_one_shot_reset(dir);
    }
    let _ = abort_tx.send(true);
}

#[allow(clippy::too_many_arguments)]
async fn write_paced(
    shared: &Arc<SharedState>,
    dir: Direction,
    fault: &DirectionFault,
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    chunk: &[u8],
    forwarded: &mut u64,
    start: Instant,
    abort_rx: &mut watch::Receiver<bool>,
) -> bool {
    if *abort_rx.borrow() {
        return false;
    }
    if let Some((min_ms, max_ms)) = fault.jitter_ms {
        let d = shared.next_jitter(min_ms, max_ms);
        if !d.is_zero() {
            tokio::select! {
                _ = tokio::time::sleep(d) => {}
                _ = abort_rx.changed() => return false,
            }
        }
    }
    if let Some(bps) = fault.bytes_per_sec.filter(|&b| b > 0) {
        let projected = *forwarded + chunk.len() as u64;
        let expected_ms = projected.saturating_mul(1_000) / bps;
        let elapsed_ms = start.elapsed().as_millis() as u64;
        if expected_ms > elapsed_ms {
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_millis(expected_ms - elapsed_ms)) => {}
                _ = abort_rx.changed() => return false,
            }
        }
    }
    tokio::select! {
        res = writer.write_all(chunk) => {
            if res.is_err() {
                return false;
            }
        }
        _ = abort_rx.changed() => return false,
    }
    let len = chunk.len() as u64;
    *forwarded += len;
    match dir {
        Direction::ClientToServer => {
            shared.bytes_c2s.fetch_add(len, Ordering::Relaxed);
        }
        Direction::ServerToClient => {
            shared.bytes_s2c.fetch_add(len, Ordering::Relaxed);
        }
    }
    true
}
