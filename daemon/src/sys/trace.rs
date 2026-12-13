//! In-process tracing that produces a Perfetto trace (`.pftrace`, open it at
//! <https://ui.perfetto.dev>).
//!
//! Tracing is off until a recording starts: at startup with `serve --trace-dir <dir>`, or on a
//! running daemon with `agentsterm-daemon trace start`. While it is off, every probe costs one
//! atomic load. While it is on, probes append to a bounded in-memory buffer, and a writer
//! thread appends the buffer to the trace file as Perfetto `TrackEvent` protobuf about once a
//! second, so a daemon that is killed leaves a usable trace behind. Timestamps use
//! `CLOCK_BOOTTIME`, Perfetto's default trace clock, so a daemon trace lines up with a system
//! trace recorded on the same machine.
//!
//! Probes:
//! - [`span`]: work that starts and ends on one thread without an `.await` in between. Drawn on
//!   that thread's track.
//! - [`async_span`]: work that crosses `.await` points or overlaps other work of the same kind
//!   (an HTTP request, an agent turn). Drawn on a track named after its category.
//! - [`counter`]: a sampled number.
//!
//! Never put message text, prompts, tokens or file contents in a name or an argument: a trace
//! is meant to be shared.

use std::borrow::Cow;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{self, File, OpenOptions};
use std::io::Write;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use serde_json::json;

use crate::sys::config::{is_wildcard_host, load_config_if_exists};
use crate::sys::http_client::http_request;
use crate::sys::log::log_warn;
use crate::sys::util::lock_or_recover;

pub const TRACE_ROUTE: &str = "/api/debug/trace";

/// Events held in memory between two writes. Further events are counted as dropped.
const MAX_PENDING_EVENTS: usize = 250_000;
/// The recording keeps running past this size, but stops adding events to the file.
const MAX_FILE_BYTES: u64 = 256 * 1024 * 1024;
/// How often the writer thread appends pending events to the file.
const WRITE_INTERVAL: Duration = Duration::from_secs(1);

static ENABLED: AtomicBool = AtomicBool::new(false);
static NEXT_SPAN_ID: AtomicU64 = AtomicU64::new(1);
static STATE: Mutex<State> = Mutex::new(State::new());

/// Serializes tests that record: there is one global recording per process.
#[cfg(test)]
pub(crate) static TEST_RECORDING_LOCK: Mutex<()> = Mutex::new(());

enum ArgValue {
    Int(i64),
    Str(String),
}

type Args = Vec<(&'static str, ArgValue)>;

enum Payload {
    Begin {
        name: &'static str,
    },
    End {
        args: Args,
    },
    AsyncBegin {
        id: u64,
        category: &'static str,
        name: Cow<'static, str>,
        args: Args,
    },
    AsyncEnd {
        id: u64,
        args: Args,
    },
    Counter {
        name: &'static str,
        value: i64,
    },
}

struct Event {
    ts_ns: u64,
    tid: i32,
    payload: Payload,
}

struct Recording {
    path: PathBuf,
    /// Dropping the sender tells the writer thread to write what is left and finish.
    stop: mpsc::Sender<()>,
    writer: JoinHandle<WriterTotals>,
}

struct State {
    /// Bumped by every recording, so a span from an earlier one cannot end in a later one.
    generation: u64,
    recording: Option<Recording>,
    pending: Vec<Event>,
    /// Names of the threads seen by this recording.
    threads: BTreeMap<i32, String>,
    dropped: u64,
    /// The file reached [`MAX_FILE_BYTES`]; events are dropped from here on.
    file_full: bool,
}

impl State {
    const fn new() -> Self {
        Self {
            generation: 0,
            recording: None,
            pending: Vec::new(),
            threads: BTreeMap::new(),
            dropped: 0,
            file_full: false,
        }
    }
}

fn boottime_ns() -> u64 {
    let mut ts = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    // SAFETY: `ts` is a valid, writable timespec.
    unsafe {
        libc::clock_gettime(libc::CLOCK_BOOTTIME, &mut ts);
    }
    (ts.tv_sec as u64) * 1_000_000_000 + ts.tv_nsec as u64
}

fn current_tid() -> i32 {
    thread_local! {
        // SAFETY: gettid has no preconditions.
        static TID: i32 = unsafe { libc::syscall(libc::SYS_gettid) } as i32;
    }
    TID.with(|tid| *tid)
}

/// Appends an event if a recording is running. `generation` limits the event to the recording
/// its span began in. Returns that recording's generation when the event was accepted.
fn record(generation: Option<u64>, payload: Payload) -> Option<u64> {
    let ts_ns = boottime_ns();
    let tid = current_tid();
    let mut state = lock_or_recover(&STATE);
    if state.recording.is_none() || generation.is_some_and(|g| g != state.generation) {
        return None;
    }
    if state.file_full || state.pending.len() >= MAX_PENDING_EVENTS {
        state.dropped += 1;
        return None;
    }
    state.threads.entry(tid).or_insert_with(|| {
        std::thread::current()
            .name()
            .unwrap_or("thread")
            .to_string()
    });
    state.pending.push(Event {
        ts_ns,
        tid,
        payload,
    });
    Some(state.generation)
}

enum SpanKind {
    Thread,
    Async(u64),
}

struct LiveSpan {
    generation: u64,
    kind: SpanKind,
    args: Args,
}

/// A running span. It ends when dropped. Inert when nothing was recording at its start.
#[must_use = "a span ends when it is dropped"]
pub struct Span(Option<LiveSpan>);

impl Span {
    /// Attaches a number, shown in the Perfetto UI when the slice is selected.
    pub fn arg_int(&mut self, key: &'static str, value: i64) {
        if let Some(live) = &mut self.0 {
            live.args.push((key, ArgValue::Int(value)));
        }
    }

    /// Attaches a short text value. Do not pass user content.
    pub fn arg_str(&mut self, key: &'static str, value: &str) {
        if let Some(live) = &mut self.0 {
            live.args.push((key, ArgValue::Str(value.to_string())));
        }
    }
}

impl Drop for Span {
    fn drop(&mut self) {
        let Some(live) = self.0.take() else {
            return;
        };
        let payload = match live.kind {
            SpanKind::Thread => Payload::End { args: live.args },
            SpanKind::Async(id) => Payload::AsyncEnd {
                id,
                args: live.args,
            },
        };
        record(Some(live.generation), payload);
    }
}

fn live_span(generation: Option<u64>, kind: SpanKind) -> Span {
    Span(generation.map(|generation| LiveSpan {
        generation,
        kind,
        args: Vec::new(),
    }))
}

/// Whether a recording is running. Check it before building a costly span name.
pub fn enabled() -> bool {
    ENABLED.load(Ordering::Relaxed)
}

/// Starts a span on the current thread's track. Do not hold it across an `.await`: the task may
/// resume on another thread and the slice would end on the wrong track.
pub fn span(name: &'static str) -> Span {
    if !enabled() {
        return Span(None);
    }
    live_span(record(None, Payload::Begin { name }), SpanKind::Thread)
}

/// Starts a span that may cross `.await` points and overlap others of its `category`.
pub fn async_span(category: &'static str, name: impl Into<Cow<'static, str>>) -> Span {
    async_span_with_str_args(category, name, &[])
}

/// Starts an async span with initial string debug annotations attached on `TYPE_SLICE_BEGIN`,
/// so correlation IDs are present in Perfetto even if the recording stops while the span is open.
/// Do not pass user content.
pub fn async_span_with_str_args(
    category: &'static str,
    name: impl Into<Cow<'static, str>>,
    initial_args: &[(&'static str, &str)],
) -> Span {
    if !enabled() {
        return Span(None);
    }
    let id = NEXT_SPAN_ID.fetch_add(1, Ordering::Relaxed);
    let args = initial_args
        .iter()
        .map(|(k, v)| (*k, ArgValue::Str((*v).to_string())))
        .collect();
    let payload = Payload::AsyncBegin {
        id,
        category,
        name: name.into(),
        args,
    };
    live_span(record(None, payload), SpanKind::Async(id))
}

/// Records the current value of a named counter.
pub fn counter(name: &'static str, value: i64) {
    if enabled() {
        record(None, Payload::Counter { name, value });
    }
}

// --- Recording to a file ----------------------------------------------------------------------

/// Why a recording could not start.
#[derive(Debug)]
pub enum StartError {
    /// A recording is already running and writes to this file.
    AlreadyRecording(PathBuf),
    Io(String),
}

/// A finished recording.
#[derive(Debug)]
pub struct Summary {
    pub path: PathBuf,
    /// Events written to the file.
    pub events: u64,
    /// Events left out because the buffer or the file was full.
    pub dropped: u64,
    /// Size of the file.
    pub bytes: u64,
}

#[derive(Default)]
struct WriterTotals {
    events: u64,
    bytes: u64,
}

/// Starts recording into a new file in `dir` (created if missing) and returns the file's path.
pub fn start(dir: &Path) -> Result<PathBuf, StartError> {
    let mut state = lock_or_recover(&STATE);
    if let Some(recording) = &state.recording {
        return Err(StartError::AlreadyRecording(recording.path.clone()));
    }
    let io_error = |what: &str, target: &Path, err: std::io::Error| {
        StartError::Io(format!("Cannot {what} {}: {err}", target.display()))
    };
    fs::create_dir_all(dir).map_err(|e| io_error("create", dir, e))?;
    let pid = std::process::id();
    let stamp = jiff::Timestamp::now()
        .strftime("%Y%m%dT%H%M%S%3fZ")
        .to_string();
    // Two recordings can start within the same millisecond; the second gets a numbered name.
    let mut attempt = 1;
    let (path, file) = loop {
        let suffix = if attempt == 1 {
            String::new()
        } else {
            format!("-{attempt}")
        };
        let path = dir.join(format!("agentsterm-daemon-{stamp}-{pid}{suffix}.pftrace"));
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)
        {
            Ok(file) => break (path, file),
            Err(err) if err.kind() == std::io::ErrorKind::AlreadyExists && attempt < 100 => {
                attempt += 1;
            }
            Err(err) => return Err(io_error("create", &path, err)),
        }
    };

    state.generation += 1;
    state.pending.clear();
    state.threads.clear();
    state.dropped = 0;
    state.file_full = false;
    let generation = state.generation;
    let (stop, stopped) = mpsc::channel::<()>();
    let encoder = Encoder::new(pid as i32, crate::sys::util::random_u64() as u32);
    let writer = std::thread::Builder::new()
        .name("trace-writer".to_string())
        .spawn(move || run_writer(file, encoder, generation, &stopped))
        .map_err(|e| StartError::Io(format!("Cannot start the trace writer thread: {e}")))?;
    state.recording = Some(Recording {
        path: path.clone(),
        stop,
        writer,
    });
    ENABLED.store(true, Ordering::Relaxed);
    Ok(path)
}

/// Stops the recording, writes what is left, and reports what was recorded. `None` when
/// nothing was recording.
pub fn stop() -> Option<Summary> {
    let (recording, dropped) = {
        let mut state = lock_or_recover(&STATE);
        let recording = state.recording.take()?;
        ENABLED.store(false, Ordering::Relaxed);
        (recording, state.dropped)
    };
    drop(recording.stop);
    let totals = recording.writer.join().unwrap_or_default();
    Some(Summary {
        path: recording.path,
        events: totals.events,
        dropped,
        bytes: totals.bytes,
    })
}

/// Identifies the running recording, so a helper task can end when its recording does.
pub fn recording_id() -> Option<u64> {
    let state = lock_or_recover(&STATE);
    state.recording.as_ref().map(|_| state.generation)
}

fn run_writer(
    mut file: File,
    mut encoder: Encoder,
    generation: u64,
    stopped: &mpsc::Receiver<()>,
) -> WriterTotals {
    let mut totals = WriterTotals::default();
    let mut out = Vec::new();
    // The first write happens at once, so that even a daemon killed right after startup
    // leaves a valid trace.
    let mut wait = Duration::ZERO;
    loop {
        // A timeout is the regular tick; anything else means the recording was stopped.
        let last = !matches!(
            stopped.recv_timeout(wait),
            Err(mpsc::RecvTimeoutError::Timeout)
        );
        wait = WRITE_INTERVAL;
        let (events, threads) = {
            let mut state = lock_or_recover(&STATE);
            if state.generation != generation {
                return totals;
            }
            (std::mem::take(&mut state.pending), state.threads.clone())
        };
        out.clear();
        encoder.encode(&events, &threads, &mut out);
        if let Err(err) = file.write_all(&out).and_then(|()| file.flush()) {
            log_warn(&format!("Trace recording stopped writing: {err}"));
            mark_file_full(generation);
            return totals;
        }
        totals.events += events.len() as u64;
        totals.bytes += out.len() as u64;
        if totals.bytes >= MAX_FILE_BYTES {
            mark_file_full(generation);
        }
        if last {
            return totals;
        }
    }
}

fn mark_file_full(generation: u64) {
    let mut state = lock_or_recover(&STATE);
    if state.generation == generation {
        state.file_full = true;
    }
}

// --- `agentsterm-daemon trace` ----------------------------------------------------------------

const TRACE_CLI_USAGE: &str =
    "usage: agentsterm-daemon trace start [--dir DIR] [--host HOST] [--port PORT]\n\
       agentsterm-daemon trace stop [--host HOST] [--port PORT]\n\
\n\
Records a Perfetto trace of the running daemon. Open the file at https://ui.perfetto.dev.\n\
To trace a daemon from its startup, run it with 'serve --trace-dir DIR' instead.\n\
\n\
  start        start recording; prints the path of the trace file\n\
  stop         stop recording; prints the path of the finished trace file\n\
  --dir DIR    folder for the trace file (default: ~/.agents-term/traces)\n\
  --host HOST  daemon address (default: the configured host)\n\
  --port PORT  daemon port (default: the configured port)\n";

#[derive(Debug, PartialEq)]
enum TraceAction {
    Start,
    Stop,
}

#[derive(Debug, PartialEq)]
struct TraceCliArgs {
    action: TraceAction,
    dir: Option<PathBuf>,
    host: Option<String>,
    port: Option<u16>,
}

/// Parses the `trace` arguments. `Ok(None)` means help was asked for.
fn parse_trace_cli_args(args: &[String]) -> Result<Option<TraceCliArgs>, String> {
    if args.iter().any(|a| a == "-h" || a == "--help") {
        return Ok(None);
    }
    let action = match args.first().map(String::as_str) {
        Some("start") => TraceAction::Start,
        Some("stop") => TraceAction::Stop,
        Some(other) => return Err(format!("Unknown trace command: {other}")),
        None => return Err("trace needs a command: start or stop".to_string()),
    };
    let mut parsed = TraceCliArgs {
        action,
        dir: None,
        host: None,
        port: None,
    };
    let mut iter = args[1..].iter();
    while let Some(arg) = iter.next() {
        let (flag, inline) = match arg.split_once('=') {
            Some((flag, value)) if flag.starts_with("--") => (flag, Some(value.to_string())),
            _ => (arg.as_str(), None),
        };
        let known = match flag {
            "--host" | "--port" => true,
            "--dir" => parsed.action == TraceAction::Start,
            _ => false,
        };
        if !known {
            return Err(format!("Unknown argument for trace: {arg}"));
        }
        let value = inline
            .or_else(|| iter.next().cloned())
            .filter(|v| !v.is_empty())
            .ok_or_else(|| format!("{flag} requires a value"))?;
        match flag {
            "--port" => {
                parsed.port = Some(
                    value
                        .parse::<u16>()
                        .ok()
                        .filter(|p| *p >= 1)
                        .ok_or_else(|| format!("Invalid --port value '{value}'"))?,
                );
            }
            "--host" => parsed.host = Some(value),
            _ => parsed.dir = Some(PathBuf::from(value)),
        }
    }
    Ok(Some(parsed))
}

/// CLI entrypoint for `agentsterm-daemon trace`. Returns the process exit code.
pub fn run_trace_cli(args: &[String], default_port: u16) -> i32 {
    let parsed = match parse_trace_cli_args(args) {
        Ok(Some(parsed)) => parsed,
        Ok(None) => {
            print!("{TRACE_CLI_USAGE}");
            return 0;
        }
        Err(err) => {
            eprintln!("ERROR: {err}\n\n{TRACE_CLI_USAGE}");
            return 2;
        }
    };
    let Some(cfg) = load_config_if_exists() else {
        eprintln!("ERROR: No daemon config found; is the daemon installed for this user?");
        return 1;
    };
    let host = parsed
        .host
        .or(cfg.host)
        .filter(|h| !is_wildcard_host(h))
        .unwrap_or_else(|| "127.0.0.1".to_string());
    let port = parsed.port.or(cfg.port).unwrap_or(default_port);

    // The daemon writes the file, so it needs a path that does not depend on this
    // command's working directory.
    let dir = match parsed.dir.as_deref().map(std::path::absolute) {
        None => None,
        Some(Ok(dir)) => Some(dir),
        Some(Err(err)) => {
            eprintln!("ERROR: Invalid --dir: {err}");
            return 2;
        }
    };
    let (method, body) = match parsed.action {
        TraceAction::Start => ("POST", Some(json!({ "dir": dir }).to_string())),
        TraceAction::Stop => ("DELETE", None),
    };
    let response = match http_request(
        method,
        &host,
        port,
        TRACE_ROUTE,
        Some(&cfg.token),
        body.as_deref().map(str::as_bytes),
        Duration::from_secs(30),
    ) {
        Ok(response) => response,
        Err(err) => {
            eprintln!("ERROR: Cannot reach the daemon at {host}:{port}: {err}");
            return 1;
        }
    };
    let reply = response.json().unwrap_or_default();
    let text = |key: &str| reply.get(key).and_then(|v| v.as_str()).unwrap_or_default();
    if response.status != 200 {
        eprintln!(
            "ERROR: The daemon answered {}: {}",
            response.status,
            text("error")
        );
        return 1;
    }
    let number = |key: &str| reply.get(key).and_then(|v| v.as_u64()).unwrap_or(0);
    match parsed.action {
        TraceAction::Start => {
            eprintln!("Recording. Run 'agentsterm-daemon trace stop' to finish.");
        }
        TraceAction::Stop => {
            eprintln!(
                "Saved {} events ({} bytes). Open the file at https://ui.perfetto.dev",
                number("events"),
                number("bytes")
            );
            let dropped = number("dropped");
            if dropped > 0 {
                eprintln!(
                    "WARNING: {dropped} events were left out because the trace buffer or file filled up."
                );
            }
        }
    }
    println!("{}", text("path"));
    0
}

// --- Perfetto protobuf encoding -------------------------------------------------------------
// Field numbers come from `protos/perfetto/trace/trace_packet.proto` and
// `protos/perfetto/trace/track_event/*.proto` in https://github.com/google/perfetto.

const TRACE_PACKET: u32 = 1;
const PACKET_TIMESTAMP: u32 = 8;
const PACKET_SEQUENCE_ID: u32 = 10;
const PACKET_TRACK_EVENT: u32 = 11;
const PACKET_TRACK_DESCRIPTOR: u32 = 60;

const EVENT_DEBUG_ANNOTATIONS: u32 = 4;
const EVENT_TYPE: u32 = 9;
const EVENT_TRACK_UUID: u32 = 11;
const EVENT_CATEGORIES: u32 = 22;
const EVENT_NAME: u32 = 23;
const EVENT_COUNTER_VALUE: u32 = 30;

const TYPE_SLICE_BEGIN: u64 = 1;
const TYPE_SLICE_END: u64 = 2;
const TYPE_COUNTER: u64 = 4;

const ANNOTATION_INT_VALUE: u32 = 4;
const ANNOTATION_STRING_VALUE: u32 = 6;
const ANNOTATION_NAME: u32 = 10;

const DESCRIPTOR_UUID: u32 = 1;
const DESCRIPTOR_NAME: u32 = 2;
const DESCRIPTOR_PROCESS: u32 = 3;
const DESCRIPTOR_THREAD: u32 = 4;
const DESCRIPTOR_PARENT_UUID: u32 = 5;
const DESCRIPTOR_COUNTER: u32 = 8;

const PROCESS_PID: u32 = 1;
const PROCESS_NAME: u32 = 6;
const THREAD_PID: u32 = 1;
const THREAD_TID: u32 = 2;
const THREAD_NAME: u32 = 5;

const WIRE_VARINT: u32 = 0;
const WIRE_BYTES: u32 = 2;

const PROCESS_NAME_VALUE: &str = "agentsterm-daemon";

fn put_varint(out: &mut Vec<u8>, mut value: u64) {
    while value >= 0x80 {
        out.push((value as u8) | 0x80);
        value >>= 7;
    }
    out.push(value as u8);
}

fn put_uint(out: &mut Vec<u8>, field: u32, value: u64) {
    put_varint(out, u64::from((field << 3) | WIRE_VARINT));
    put_varint(out, value);
}

fn put_bytes(out: &mut Vec<u8>, field: u32, bytes: &[u8]) {
    put_varint(out, u64::from((field << 3) | WIRE_BYTES));
    put_varint(out, bytes.len() as u64);
    out.extend_from_slice(bytes);
}

/// Track identifiers only have to be unique inside the trace; hashing the process ID in keeps
/// them apart from the tracks of a system trace opened together with this one.
fn track_uuid(pid: i32, kind: &str, key: &str) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in format!("agentsterm:{pid}:{kind}:{key}").bytes() {
        hash ^= u64::from(byte);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Encodes events as they arrive. It remembers which tracks it has described and which async
/// lanes are busy, so each call appends to the same trace.
struct Encoder {
    pid: i32,
    sequence_id: u32,
    process_track: u64,
    /// Tracks whose descriptor has been written.
    described: HashSet<u64>,
    /// Per category, whether each lane holds a running span. Spans sharing a lane never
    /// overlap. Perfetto draws one track per lane and shows tracks of one name together.
    lanes: HashMap<&'static str, Vec<bool>>,
    /// Running async spans: ID -> (category, lane, track).
    open_async: HashMap<u64, (&'static str, usize, u64)>,
}

impl Encoder {
    fn new(pid: i32, sequence_seed: u32) -> Self {
        Self {
            pid,
            // Zero is not a valid sequence ID.
            sequence_id: sequence_seed | 1,
            process_track: track_uuid(pid, "process", ""),
            described: HashSet::new(),
            lanes: HashMap::new(),
            open_async: HashMap::new(),
        }
    }

    fn packet(&self, out: &mut Vec<u8>, timestamp: Option<u64>, field: u32, message: &[u8]) {
        let mut packet = Vec::with_capacity(message.len() + 24);
        if let Some(ts) = timestamp {
            put_uint(&mut packet, PACKET_TIMESTAMP, ts);
        }
        put_uint(&mut packet, PACKET_SEQUENCE_ID, u64::from(self.sequence_id));
        put_bytes(&mut packet, field, message);
        put_bytes(out, TRACE_PACKET, &packet);
    }

    /// Writes the descriptor of `track` the first time the track is used.
    fn describe(&mut self, out: &mut Vec<u8>, track: u64, fill: impl FnOnce(&mut Vec<u8>)) {
        if self.described.insert(track) {
            let mut descriptor = Vec::new();
            put_uint(&mut descriptor, DESCRIPTOR_UUID, track);
            fill(&mut descriptor);
            self.packet(out, None, PACKET_TRACK_DESCRIPTOR, &descriptor);
        }
    }

    fn describe_child(&mut self, out: &mut Vec<u8>, track: u64, name: &str, counter: bool) {
        let parent = self.process_track;
        self.describe(out, track, |descriptor| {
            put_uint(descriptor, DESCRIPTOR_PARENT_UUID, parent);
            put_bytes(descriptor, DESCRIPTOR_NAME, name.as_bytes());
            if counter {
                put_bytes(descriptor, DESCRIPTOR_COUNTER, &[]);
            }
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn event(
        &self,
        out: &mut Vec<u8>,
        ts_ns: u64,
        kind: u64,
        track: u64,
        category: Option<&str>,
        name: Option<&str>,
        counter_value: Option<i64>,
        args: &[(&'static str, ArgValue)],
    ) {
        let mut event = Vec::new();
        put_uint(&mut event, EVENT_TYPE, kind);
        put_uint(&mut event, EVENT_TRACK_UUID, track);
        if let Some(category) = category {
            put_bytes(&mut event, EVENT_CATEGORIES, category.as_bytes());
        }
        if let Some(name) = name {
            put_bytes(&mut event, EVENT_NAME, name.as_bytes());
        }
        if let Some(value) = counter_value {
            put_uint(&mut event, EVENT_COUNTER_VALUE, value as u64);
        }
        for (key, value) in args {
            let mut annotation = Vec::new();
            put_bytes(&mut annotation, ANNOTATION_NAME, key.as_bytes());
            match value {
                ArgValue::Int(v) => put_uint(&mut annotation, ANNOTATION_INT_VALUE, *v as u64),
                ArgValue::Str(v) => {
                    put_bytes(&mut annotation, ANNOTATION_STRING_VALUE, v.as_bytes());
                }
            }
            put_bytes(&mut event, EVENT_DEBUG_ANNOTATIONS, &annotation);
        }
        self.packet(out, Some(ts_ns), PACKET_TRACK_EVENT, &event);
    }

    fn thread_track(
        &mut self,
        out: &mut Vec<u8>,
        tid: i32,
        threads: &BTreeMap<i32, String>,
    ) -> u64 {
        let pid = self.pid;
        let track = track_uuid(pid, "thread", &tid.to_string());
        self.describe(out, track, |descriptor| {
            let mut thread = Vec::new();
            put_uint(&mut thread, THREAD_PID, pid as u64);
            put_uint(&mut thread, THREAD_TID, tid as u64);
            let name = threads.get(&tid).map_or("thread", String::as_str);
            put_bytes(&mut thread, THREAD_NAME, name.as_bytes());
            put_bytes(descriptor, DESCRIPTOR_THREAD, &thread);
        });
        track
    }

    /// Appends `events` to `out`. `threads` names the threads the events ran on.
    fn encode(&mut self, events: &[Event], threads: &BTreeMap<i32, String>, out: &mut Vec<u8>) {
        let (pid, process_track) = (self.pid, self.process_track);
        self.describe(out, process_track, |descriptor| {
            let mut process = Vec::new();
            put_uint(&mut process, PROCESS_PID, pid as u64);
            put_bytes(&mut process, PROCESS_NAME, PROCESS_NAME_VALUE.as_bytes());
            put_bytes(descriptor, DESCRIPTOR_PROCESS, &process);
        });

        for event in events {
            let ts = event.ts_ns;
            match &event.payload {
                Payload::Begin { name } => {
                    let track = self.thread_track(out, event.tid, threads);
                    self.event(
                        out,
                        ts,
                        TYPE_SLICE_BEGIN,
                        track,
                        None,
                        Some(name),
                        None,
                        &[],
                    );
                }
                Payload::End { args } => {
                    let track = self.thread_track(out, event.tid, threads);
                    self.event(out, ts, TYPE_SLICE_END, track, None, None, None, args);
                }
                Payload::AsyncBegin {
                    id,
                    category,
                    name,
                    args,
                } => {
                    let lanes = self.lanes.entry(category).or_default();
                    let lane = lanes.iter().position(|busy| !busy).unwrap_or_else(|| {
                        lanes.push(false);
                        lanes.len() - 1
                    });
                    lanes[lane] = true;
                    let track = track_uuid(pid, "async", &format!("{category}:{lane}"));
                    self.open_async.insert(*id, (category, lane, track));
                    self.describe_child(out, track, category, false);
                    self.event(
                        out,
                        ts,
                        TYPE_SLICE_BEGIN,
                        track,
                        Some(category),
                        Some(name),
                        None,
                        args,
                    );
                }
                Payload::AsyncEnd { id, args } => {
                    // The end of a span that began before the recording has no begin to match.
                    if let Some((category, lane, track)) = self.open_async.remove(id) {
                        if let Some(lanes) = self.lanes.get_mut(category) {
                            lanes[lane] = false;
                        }
                        self.event(out, ts, TYPE_SLICE_END, track, None, None, None, args);
                    }
                }
                Payload::Counter { name, value } => {
                    let track = track_uuid(pid, "counter", name);
                    self.describe_child(out, track, name, true);
                    self.event(out, ts, TYPE_COUNTER, track, None, None, Some(*value), &[]);
                }
            }
        }
    }
}

/// A minimal protobuf reader for asserting on encoded traces in tests.
#[cfg(test)]
pub(crate) mod testing {
    #[derive(Debug, Clone, PartialEq)]
    pub(crate) enum Field {
        Varint(u64),
        Bytes(Vec<u8>),
    }

    fn read_varint(data: &[u8], pos: &mut usize) -> u64 {
        let mut value = 0u64;
        let mut shift = 0;
        loop {
            let byte = data[*pos];
            *pos += 1;
            value |= u64::from(byte & 0x7f) << shift;
            if byte & 0x80 == 0 {
                return value;
            }
            shift += 7;
        }
    }

    /// Splits a message into `(field number, value)` pairs. Panics on a malformed message or a
    /// wire type the tracer never writes.
    pub(crate) fn fields(data: &[u8]) -> Vec<(u32, Field)> {
        let mut out = Vec::new();
        let mut pos = 0;
        while pos < data.len() {
            let key = read_varint(data, &mut pos);
            let field = (key >> 3) as u32;
            match key & 7 {
                0 => out.push((field, Field::Varint(read_varint(data, &mut pos)))),
                2 => {
                    let len = read_varint(data, &mut pos) as usize;
                    out.push((field, Field::Bytes(data[pos..pos + len].to_vec())));
                    pos += len;
                }
                other => panic!("unexpected wire type {other}"),
            }
        }
        out
    }

    pub(crate) fn varint(fields: &[(u32, Field)], number: u32) -> Option<u64> {
        fields.iter().find_map(|(n, f)| match f {
            Field::Varint(v) if *n == number => Some(*v),
            _ => None,
        })
    }

    pub(crate) fn bytes(fields: &[(u32, Field)], number: u32) -> Option<Vec<u8>> {
        fields.iter().find_map(|(n, f)| match f {
            Field::Bytes(b) if *n == number => Some(b.clone()),
            _ => None,
        })
    }

    pub(crate) fn text(fields: &[(u32, Field)], number: u32) -> Option<String> {
        bytes(fields, number).map(|b| String::from_utf8(b).unwrap())
    }

    /// One decoded `TrackEvent`.
    #[derive(Debug)]
    pub(crate) struct Slice {
        pub(crate) ts: u64,
        pub(crate) kind: u64,
        pub(crate) track: u64,
        pub(crate) name: Option<String>,
        pub(crate) counter: Option<i64>,
        /// Debug annotations as `(name, int value, string value)`.
        pub(crate) args: Vec<(String, Option<i64>, Option<String>)>,
    }

    /// A decoded trace: track descriptors as `(uuid, name, parent uuid)` plus the events.
    pub(crate) struct Decoded {
        pub(crate) tracks: Vec<(u64, String, Option<u64>)>,
        pub(crate) events: Vec<Slice>,
    }

    pub(crate) fn decode(trace: &[u8]) -> Decoded {
        let mut decoded = Decoded {
            tracks: Vec::new(),
            events: Vec::new(),
        };
        for (number, packet) in fields(trace) {
            assert_eq!(number, 1, "a trace holds only packets");
            let Field::Bytes(packet) = packet else {
                panic!("a packet is a message");
            };
            let packet = fields(&packet);
            assert!(varint(&packet, 10).is_some_and(|id| id != 0));
            if let Some(descriptor) = bytes(&packet, 60) {
                let descriptor = fields(&descriptor);
                let name = text(&descriptor, 2)
                    .or_else(|| bytes(&descriptor, 3).and_then(|p| text(&fields(&p), 6)))
                    .or_else(|| bytes(&descriptor, 4).and_then(|t| text(&fields(&t), 5)))
                    .unwrap_or_default();
                decoded.tracks.push((
                    varint(&descriptor, 1).unwrap(),
                    name,
                    varint(&descriptor, 5),
                ));
            }
            if let Some(event) = bytes(&packet, 11) {
                let event = fields(&event);
                let args = event
                    .iter()
                    .filter_map(|(n, f)| match f {
                        Field::Bytes(b) if *n == 4 => Some(fields(b)),
                        _ => None,
                    })
                    .map(|a| {
                        (
                            text(&a, 10).unwrap(),
                            varint(&a, 4).map(|v| v as i64),
                            text(&a, 6),
                        )
                    })
                    .collect();
                decoded.events.push(Slice {
                    ts: varint(&packet, 8).unwrap(),
                    kind: varint(&event, 9).unwrap(),
                    track: varint(&event, 11).unwrap(),
                    name: text(&event, 23),
                    counter: varint(&event, 30).map(|v| v as i64),
                    args,
                });
            }
        }
        decoded
    }
}

#[cfg(test)]
mod tests {
    use super::testing::{decode, Decoded};
    use super::*;

    fn event(ts_ns: u64, tid: i32, payload: Payload) -> Event {
        Event {
            ts_ns,
            tid,
            payload,
        }
    }

    fn async_begin(ts_ns: u64, id: u64, name: &'static str) -> Event {
        event(
            ts_ns,
            1,
            Payload::AsyncBegin {
                id,
                category: "http",
                name: Cow::Borrowed(name),
                args: Vec::new(),
            },
        )
    }

    fn async_end(ts_ns: u64, id: u64) -> Event {
        event(
            ts_ns,
            1,
            Payload::AsyncEnd {
                id,
                args: Vec::new(),
            },
        )
    }

    fn encode_batches(batches: &[&[Event]], threads: &BTreeMap<i32, String>) -> Decoded {
        let mut encoder = Encoder::new(42, 0);
        let mut out = Vec::new();
        for batch in batches {
            encoder.encode(batch, threads, &mut out);
        }
        decode(&out)
    }

    fn temp_dir(name: &str) -> crate::sys::util::TempDirGuard {
        crate::sys::util::TempDirGuard::uncreated(&format!("agentsterm-trace-{name}"))
    }

    #[test]
    fn encodes_thread_slices_counters_and_arguments() {
        let events = vec![
            event(100, 7, Payload::Begin { name: "store.save" }),
            event(
                250,
                7,
                Payload::End {
                    args: vec![
                        ("bytes", ArgValue::Int(4096)),
                        ("agent", ArgValue::Str("shell".to_string())),
                    ],
                },
            ),
            event(
                300,
                7,
                Payload::Counter {
                    name: "ws_clients",
                    value: -2,
                },
            ),
        ];
        let threads = BTreeMap::from([(7, "tokio-runtime-worker".to_string())]);
        let decoded = encode_batches(&[&events], &threads);

        let track_named = |name: &str| {
            decoded
                .tracks
                .iter()
                .find(|(_, n, _)| n == name)
                .unwrap_or_else(|| panic!("no track named {name}"))
        };
        let process = track_named("agentsterm-daemon").0;
        let thread = track_named("tokio-runtime-worker").0;
        let counter = track_named("ws_clients");
        assert_eq!(counter.2, Some(process));

        assert_eq!(decoded.events.len(), 3);
        let begin = &decoded.events[0];
        assert_eq!((begin.ts, begin.kind, begin.track), (100, 1, thread));
        assert_eq!(begin.name.as_deref(), Some("store.save"));
        let end = &decoded.events[1];
        assert_eq!((end.ts, end.kind, end.track), (250, 2, thread));
        assert_eq!(
            end.args,
            vec![
                ("bytes".to_string(), Some(4096), None),
                ("agent".to_string(), None, Some("shell".to_string())),
            ]
        );
        let sample = &decoded.events[2];
        assert_eq!((sample.kind, sample.track), (4, counter.0));
        assert_eq!(sample.counter, Some(-2));
    }

    #[test]
    fn async_lanes_and_track_descriptors_carry_over_between_writes() {
        // 1 and 2 overlap; 3 starts after 1 ended, so it reuses the first lane. The events
        // arrive in three writes, as they do when a recording runs for several seconds.
        let first = [async_begin(10, 1, "GET /a"), async_begin(20, 2, "GET /b")];
        let second = [async_end(30, 1), async_begin(35, 3, "GET /c")];
        let third = [
            async_end(40, 2),
            async_end(50, 3),
            // Both lanes are free again, so 4 takes the first one. It never ends.
            async_begin(60, 4, "GET /d"),
            // The end of a span that began before the recording is left out.
            async_end(70, 99),
        ];
        let decoded = encode_batches(&[&first, &second, &third], &BTreeMap::new());

        let http_tracks = decoded
            .tracks
            .iter()
            .filter(|(_, name, _)| name == "http")
            .count();
        assert_eq!(http_tracks, 2, "two lanes, each described once");
        let processes = decoded
            .tracks
            .iter()
            .filter(|(_, name, _)| name == "agentsterm-daemon")
            .count();
        assert_eq!(processes, 1, "the process is described once");

        let track_of = |name: &str| {
            decoded
                .events
                .iter()
                .find(|e| e.name.as_deref() == Some(name))
                .unwrap()
                .track
        };
        assert_ne!(track_of("GET /a"), track_of("GET /b"));
        assert_eq!(track_of("GET /a"), track_of("GET /c"));
        assert_eq!(track_of("GET /a"), track_of("GET /d"));

        let ends: Vec<(u64, u64)> = decoded
            .events
            .iter()
            .filter(|e| e.kind == 2)
            .map(|e| (e.ts, e.track))
            .collect();
        assert_eq!(
            ends,
            vec![
                (30, track_of("GET /a")),
                (40, track_of("GET /b")),
                (50, track_of("GET /c")),
            ]
        );
    }

    #[test]
    fn recording_writes_a_file_while_running_and_only_one_runs_at_a_time() {
        let _guard = lock_or_recover(&TEST_RECORDING_LOCK);
        let dir = temp_dir("recording");

        // Other tests in this process may trace too, so look only at this test's names.
        let stale = span("trace_test.before_recording");
        assert!(recording_id().is_none());
        let path = start(&dir).expect("nothing is recording");
        assert_eq!(path.parent(), Some(dir.as_path()));
        assert!(matches!(
            start(&dir),
            Err(StartError::AlreadyRecording(running)) if running == path
        ));
        assert!(recording_id().is_some());
        drop(stale);
        {
            let mut s = span("trace_test.sync");
            s.arg_int("answer", 42);
            let mut a = async_span("trace_test", "trace_test.async");
            a.arg_str("status", "ok");
            counter("trace_test.counter", 7);
        }

        // The file fills up while the recording runs, so a killed daemon leaves a trace.
        let deadline = std::time::Instant::now() + Duration::from_secs(10);
        loop {
            let so_far = decode(&fs::read(&path).unwrap());
            if so_far
                .events
                .iter()
                .any(|e| e.name.as_deref() == Some("trace_test.sync"))
            {
                break;
            }
            assert!(
                std::time::Instant::now() < deadline,
                "nothing was written while recording"
            );
            std::thread::sleep(Duration::from_millis(50));
        }

        let unfinished = span("trace_test.unfinished");
        let summary = stop().expect("a recording was running");
        assert!(stop().is_none());
        drop(unfinished);
        counter("trace_test.after_recording", 1);

        assert_eq!(summary.path, path);
        assert_eq!(summary.dropped, 0);
        assert!(summary.events >= 6);
        let bytes = fs::read(&path).unwrap();
        assert_eq!(summary.bytes, bytes.len() as u64);
        let decoded = decode(&bytes);
        let named = |name: &str| {
            decoded
                .events
                .iter()
                .filter(|e| e.name.as_deref() == Some(name))
                .count()
        };
        assert_eq!(named("trace_test.before_recording"), 0);
        assert_eq!(named("trace_test.sync"), 1);
        assert_eq!(named("trace_test.async"), 1);
        assert_eq!(named("trace_test.unfinished"), 1);
        assert!(decoded
            .events
            .iter()
            .any(|e| e.args == vec![("answer".to_string(), Some(42), None)]));
        assert!(decoded
            .events
            .iter()
            .any(|e| e.args == vec![("status".to_string(), None, Some("ok".to_string()))]));
        assert!(decoded
            .tracks
            .iter()
            .any(|(_, n, _)| n == "trace_test.counter"));
        assert!(!decoded
            .tracks
            .iter()
            .any(|(_, n, _)| n == "trace_test.after_recording"));

        // A span that began in an earlier recording must not end inside a later one.
        start(&dir).expect("the previous recording ended");
        let leftover = span("trace_test.leftover");
        stop();
        let second = start(&dir).expect("the previous recording ended");
        assert_ne!(second, path, "every recording gets its own file");
        drop(leftover);
        stop();
        let decoded = decode(&fs::read(&second).unwrap());
        let this_thread = track_uuid(
            std::process::id() as i32,
            "thread",
            &current_tid().to_string(),
        );
        assert!(!decoded.events.iter().any(|e| e.track == this_thread));

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn parses_trace_cli_arguments() {
        let parse = |args: &[&str]| {
            parse_trace_cli_args(&args.iter().map(|a| a.to_string()).collect::<Vec<_>>())
        };
        assert_eq!(
            parse(&["start", "--dir", "/tmp/t", "--port=7599"]),
            Ok(Some(TraceCliArgs {
                action: TraceAction::Start,
                dir: Some(PathBuf::from("/tmp/t")),
                host: None,
                port: Some(7599),
            }))
        );
        assert_eq!(
            parse(&["stop", "--host", "127.0.0.1"]),
            Ok(Some(TraceCliArgs {
                action: TraceAction::Stop,
                dir: None,
                host: Some("127.0.0.1".to_string()),
                port: None,
            }))
        );
        assert_eq!(parse(&["start", "--help"]), Ok(None));
        for bad in [
            &[][..],
            &["record"],
            &["stop", "--dir", "/tmp/t"],
            &["start", "--dir"],
            &["start", "--port", "0"],
            &["start", "--duration", "5"],
        ] {
            assert!(parse(bad).is_err(), "{bad:?}");
        }
    }
}
