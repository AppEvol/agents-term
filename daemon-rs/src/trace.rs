//! In-process tracing that produces a Perfetto trace (`.pftrace`, open it at
//! <https://ui.perfetto.dev>).
//!
//! Tracing is off until a session starts (`POST /api/debug/trace`, or
//! `agentsterm-daemon trace`). While it is off, every probe costs one atomic load. While it is
//! on, probes append to a bounded in-memory buffer, and [`Session::finish`] encodes the buffer
//! as Perfetto `TrackEvent` protobuf. Timestamps use `CLOCK_BOOTTIME`, Perfetto's default trace
//! clock, so a daemon trace lines up with a system trace recorded on the same machine.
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
use std::collections::{BTreeMap, HashMap};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Duration;

use crate::config::{is_wildcard_host, load_config_if_exists};
use crate::http_client::http_request;
use crate::server::{
    TRACE_DROPPED_HEADER, TRACE_EVENTS_HEADER, TRACE_MAX_DURATION_MS, TRACE_ROUTE,
};
use crate::util::lock_or_recover;

/// Events kept per session. New events are counted as dropped once the buffer is full.
const MAX_EVENTS: usize = 250_000;

static ENABLED: AtomicBool = AtomicBool::new(false);
static NEXT_SPAN_ID: AtomicU64 = AtomicU64::new(1);
static BUFFER: Mutex<Buffer> = Mutex::new(Buffer::new());

/// Serializes tests that start a session: there is one global buffer per process.
#[cfg(test)]
pub(crate) static TEST_SESSION_LOCK: Mutex<()> = Mutex::new(());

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

struct Buffer {
    /// Bumped by every session, so a span from an earlier session cannot end in a later one.
    generation: u64,
    active: bool,
    events: Vec<Event>,
    threads: BTreeMap<i32, String>,
    dropped: u64,
}

impl Buffer {
    const fn new() -> Self {
        Self {
            generation: 0,
            active: false,
            events: Vec::new(),
            threads: BTreeMap::new(),
            dropped: 0,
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

/// Appends an event if a session is recording. `generation` limits the event to the session
/// its span began in. Returns that session's generation when the event was accepted.
fn record(generation: Option<u64>, payload: Payload) -> Option<u64> {
    let ts_ns = boottime_ns();
    let tid = current_tid();
    let mut buf = lock_or_recover(&BUFFER);
    if !buf.active || generation.is_some_and(|g| g != buf.generation) {
        return None;
    }
    if buf.events.len() >= MAX_EVENTS {
        buf.dropped += 1;
        return None;
    }
    buf.threads.entry(tid).or_insert_with(|| {
        std::thread::current()
            .name()
            .unwrap_or("thread")
            .to_string()
    });
    buf.events.push(Event {
        ts_ns,
        tid,
        payload,
    });
    Some(buf.generation)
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

/// A running span. It ends when dropped. Inert when no session was recording at its start.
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

/// Whether a session is recording. Check it before building a costly span name.
pub fn enabled() -> bool {
    ENABLED.load(Ordering::Relaxed)
}

/// Starts a span on the current thread's track. Do not hold it across an `.await`: the task may
/// resume on another thread and the slice would end on the wrong track.
pub fn span(name: &'static str) -> Span {
    if !ENABLED.load(Ordering::Relaxed) {
        return Span(None);
    }
    live_span(record(None, Payload::Begin { name }), SpanKind::Thread)
}

/// Starts a span that may cross `.await` points and overlap others of its `category`.
pub fn async_span(category: &'static str, name: impl Into<Cow<'static, str>>) -> Span {
    if !ENABLED.load(Ordering::Relaxed) {
        return Span(None);
    }
    let id = NEXT_SPAN_ID.fetch_add(1, Ordering::Relaxed);
    let payload = Payload::AsyncBegin {
        id,
        category,
        name: name.into(),
    };
    live_span(record(None, payload), SpanKind::Async(id))
}

/// Records the current value of a named counter.
pub fn counter(name: &'static str, value: i64) {
    if ENABLED.load(Ordering::Relaxed) {
        record(None, Payload::Counter { name, value });
    }
}

/// A finished trace.
pub struct Capture {
    /// The serialized Perfetto trace.
    pub bytes: Vec<u8>,
    /// Events in the trace.
    pub events: usize,
    /// Events left out because the buffer was full.
    pub dropped: u64,
}

/// A recording session. Recording stops when it is finished or dropped.
pub struct Session {
    generation: u64,
}

impl Session {
    /// Starts recording, or returns `None` when a session is already recording.
    pub fn start() -> Option<Self> {
        let mut buf = lock_or_recover(&BUFFER);
        if buf.active {
            return None;
        }
        buf.generation += 1;
        buf.active = true;
        buf.events.clear();
        buf.threads.clear();
        buf.dropped = 0;
        ENABLED.store(true, Ordering::Relaxed);
        Some(Self {
            generation: buf.generation,
        })
    }

    /// Stops recording and encodes what was recorded.
    pub fn finish(self) -> Capture {
        let (events, threads, dropped) = self.stop();
        Capture {
            bytes: encode(&events, &threads, std::process::id() as i32, rand::random()),
            events: events.len(),
            dropped,
        }
    }

    fn stop(&self) -> (Vec<Event>, BTreeMap<i32, String>, u64) {
        let mut buf = lock_or_recover(&BUFFER);
        if !buf.active || buf.generation != self.generation {
            return (Vec::new(), BTreeMap::new(), 0);
        }
        ENABLED.store(false, Ordering::Relaxed);
        buf.active = false;
        (
            std::mem::take(&mut buf.events),
            std::mem::take(&mut buf.threads),
            buf.dropped,
        )
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.stop();
    }
}

// --- `agentsterm-daemon trace` ----------------------------------------------------------------

const TRACE_CLI_USAGE: &str =
    "usage: agentsterm-daemon trace [--duration SECONDS] [-o FILE] [--host HOST] [--port PORT]\n\
\n\
Records a Perfetto trace of the running daemon and saves it to FILE.\n\
Open the file at https://ui.perfetto.dev.\n\
\n\
  --duration SECONDS  how long to record (default 10, at most 300)\n\
  -o, --output FILE   where to save the trace (default ./agentsterm-daemon-<time>.pftrace)\n\
  --host HOST         daemon address (default: the configured host)\n\
  --port PORT         daemon port (default: the configured port)\n";

/// Extra time allowed for the daemon to encode and send the trace after recording ends.
const TRACE_CLI_GRACE: Duration = Duration::from_secs(30);

struct TraceCliArgs {
    duration_s: u64,
    output: Option<PathBuf>,
    host: Option<String>,
    port: Option<u16>,
}

/// Parses the `trace` arguments. `Ok(None)` means help was asked for.
fn parse_trace_cli_args(args: &[String]) -> Result<Option<TraceCliArgs>, String> {
    let max_s = TRACE_MAX_DURATION_MS / 1000;
    let mut parsed = TraceCliArgs {
        duration_s: 10,
        output: None,
        host: None,
        port: None,
    };
    let mut iter = args.iter();
    while let Some(arg) = iter.next() {
        let (flag, inline) = match arg.split_once('=') {
            Some((flag, value)) if flag.starts_with("--") => (flag, Some(value.to_string())),
            _ => (arg.as_str(), None),
        };
        if flag == "-h" || flag == "--help" {
            return Ok(None);
        }
        if !matches!(flag, "--duration" | "-o" | "--output" | "--host" | "--port") {
            return Err(format!("Unknown argument for trace: {arg}"));
        }
        let value = inline
            .or_else(|| iter.next().cloned())
            .filter(|v| !v.is_empty())
            .ok_or_else(|| format!("{flag} requires a value"))?;
        match flag {
            "--duration" => {
                parsed.duration_s = value
                    .parse::<u64>()
                    .ok()
                    .filter(|s| (1..=max_s).contains(s))
                    .ok_or_else(|| {
                        format!("--duration must be a whole number of seconds from 1 to {max_s}")
                    })?;
            }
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
            _ => parsed.output = Some(PathBuf::from(value)),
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
    let output = parsed.output.unwrap_or_else(|| {
        PathBuf::from(format!(
            "agentsterm-daemon-{}.pftrace",
            chrono::Utc::now().format("%Y%m%dT%H%M%SZ")
        ))
    });

    eprintln!(
        "Recording the daemon at {host}:{port} for {} s...",
        parsed.duration_s
    );
    let response = match http_request(
        "POST",
        &host,
        port,
        &format!("{TRACE_ROUTE}?durationMs={}", parsed.duration_s * 1000),
        Some(&cfg.token),
        None,
        Duration::from_secs(parsed.duration_s) + TRACE_CLI_GRACE,
    ) {
        Ok(response) => response,
        Err(err) => {
            eprintln!("ERROR: Cannot reach the daemon at {host}:{port}: {err}");
            return 1;
        }
    };
    if response.status != 200 {
        let message = response
            .json()
            .ok()
            .and_then(|v| v.get("error").and_then(|e| e.as_str()).map(str::to_string))
            .unwrap_or_else(|| "unexpected response".to_string());
        eprintln!("ERROR: The daemon answered {}: {message}", response.status);
        return 1;
    }
    if let Err(err) = std::fs::write(&output, &response.body) {
        eprintln!("ERROR: Cannot write {}: {err}", output.display());
        return 1;
    }
    let header = |name: &str| {
        response
            .headers
            .get(name)
            .and_then(|v| v.parse::<u64>().ok())
            .unwrap_or(0)
    };
    eprintln!(
        "Saved {} events ({} bytes). Open the file at https://ui.perfetto.dev",
        header(TRACE_EVENTS_HEADER),
        response.body.len()
    );
    let dropped = header(TRACE_DROPPED_HEADER);
    if dropped > 0 {
        eprintln!(
            "WARNING: {dropped} events were left out because the trace buffer filled up; record a shorter trace."
        );
    }
    println!("{}", output.display());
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

struct Encoder {
    out: Vec<u8>,
    sequence_id: u32,
}

impl Encoder {
    fn packet(&mut self, timestamp: Option<u64>, field: u32, message: &[u8]) {
        let mut packet = Vec::with_capacity(message.len() + 24);
        if let Some(ts) = timestamp {
            put_uint(&mut packet, PACKET_TIMESTAMP, ts);
        }
        put_uint(&mut packet, PACKET_SEQUENCE_ID, u64::from(self.sequence_id));
        put_bytes(&mut packet, field, message);
        put_bytes(&mut self.out, TRACE_PACKET, &packet);
    }

    fn descriptor(&mut self, message: &[u8]) {
        self.packet(None, PACKET_TRACK_DESCRIPTOR, message);
    }

    #[allow(clippy::too_many_arguments)]
    fn event(
        &mut self,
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
                    put_bytes(&mut annotation, ANNOTATION_STRING_VALUE, v.as_bytes())
                }
            }
            put_bytes(&mut event, EVENT_DEBUG_ANNOTATIONS, &annotation);
        }
        self.packet(Some(ts_ns), PACKET_TRACK_EVENT, &event);
    }
}

/// Gives every async span of a category a lane, so that spans sharing a lane never overlap.
/// Perfetto draws one track per lane, and tracks of one name are shown together.
fn assign_lanes(events: &[Event]) -> HashMap<u64, usize> {
    let mut ends: HashMap<u64, u64> = HashMap::new();
    for event in events {
        if let Payload::AsyncEnd { id, .. } = &event.payload {
            ends.insert(*id, event.ts_ns);
        }
    }
    let mut by_category: BTreeMap<&str, Vec<(u64, u64, u64)>> = BTreeMap::new();
    for event in events {
        if let Payload::AsyncBegin { id, category, .. } = &event.payload {
            // A span still running when the session stopped never frees its lane.
            let end = ends.get(id).copied().unwrap_or(u64::MAX);
            by_category
                .entry(category)
                .or_default()
                .push((event.ts_ns, end, *id));
        }
    }
    let mut lanes = HashMap::new();
    for spans in by_category.values_mut() {
        spans.sort_unstable();
        let mut lane_free_at: Vec<u64> = Vec::new();
        for &(begin, end, id) in spans.iter() {
            let lane = match lane_free_at.iter().position(|&free_at| free_at <= begin) {
                Some(lane) => lane,
                None => {
                    lane_free_at.push(0);
                    lane_free_at.len() - 1
                }
            };
            lane_free_at[lane] = end;
            lanes.insert(id, lane);
        }
    }
    lanes
}

fn encode(
    events: &[Event],
    threads: &BTreeMap<i32, String>,
    pid: i32,
    sequence_seed: u32,
) -> Vec<u8> {
    let mut enc = Encoder {
        out: Vec::with_capacity(events.len() * 48 + 1024),
        // Zero is not a valid sequence ID.
        sequence_id: sequence_seed | 1,
    };

    let process_track = track_uuid(pid, "process", "");
    let mut process = Vec::new();
    put_uint(&mut process, PROCESS_PID, pid as u64);
    put_bytes(&mut process, PROCESS_NAME, PROCESS_NAME_VALUE.as_bytes());
    let mut descriptor = Vec::new();
    put_uint(&mut descriptor, DESCRIPTOR_UUID, process_track);
    put_bytes(&mut descriptor, DESCRIPTOR_PROCESS, &process);
    enc.descriptor(&descriptor);

    for (tid, name) in threads {
        let mut thread = Vec::new();
        put_uint(&mut thread, THREAD_PID, pid as u64);
        put_uint(&mut thread, THREAD_TID, *tid as u64);
        put_bytes(&mut thread, THREAD_NAME, name.as_bytes());
        let mut descriptor = Vec::new();
        put_uint(
            &mut descriptor,
            DESCRIPTOR_UUID,
            track_uuid(pid, "thread", &tid.to_string()),
        );
        put_bytes(&mut descriptor, DESCRIPTOR_THREAD, &thread);
        enc.descriptor(&descriptor);
    }

    let lanes = assign_lanes(events);
    // Async span ID -> the track its begin event went to, for the matching end event.
    let mut async_tracks: HashMap<u64, u64> = HashMap::new();
    let mut described: std::collections::HashSet<u64> = std::collections::HashSet::new();

    for event in events {
        let thread_track = track_uuid(pid, "thread", &event.tid.to_string());
        match &event.payload {
            Payload::Begin { name } => {
                enc.event(
                    event.ts_ns,
                    TYPE_SLICE_BEGIN,
                    thread_track,
                    None,
                    Some(name),
                    None,
                    &[],
                );
            }
            Payload::End { args } => {
                enc.event(
                    event.ts_ns,
                    TYPE_SLICE_END,
                    thread_track,
                    None,
                    None,
                    None,
                    args,
                );
            }
            Payload::AsyncBegin { id, category, name } => {
                let lane = lanes.get(id).copied().unwrap_or(0);
                let track = track_uuid(pid, "async", &format!("{category}:{lane}"));
                if described.insert(track) {
                    let mut descriptor = Vec::new();
                    put_uint(&mut descriptor, DESCRIPTOR_UUID, track);
                    put_uint(&mut descriptor, DESCRIPTOR_PARENT_UUID, process_track);
                    put_bytes(&mut descriptor, DESCRIPTOR_NAME, category.as_bytes());
                    enc.descriptor(&descriptor);
                }
                async_tracks.insert(*id, track);
                enc.event(
                    event.ts_ns,
                    TYPE_SLICE_BEGIN,
                    track,
                    Some(category),
                    Some(name),
                    None,
                    &[],
                );
            }
            Payload::AsyncEnd { id, args } => {
                if let Some(track) = async_tracks.get(id) {
                    enc.event(event.ts_ns, TYPE_SLICE_END, *track, None, None, None, args);
                }
            }
            Payload::Counter { name, value } => {
                let track = track_uuid(pid, "counter", name);
                if described.insert(track) {
                    let mut descriptor = Vec::new();
                    put_uint(&mut descriptor, DESCRIPTOR_UUID, track);
                    put_uint(&mut descriptor, DESCRIPTOR_PARENT_UUID, process_track);
                    put_bytes(&mut descriptor, DESCRIPTOR_NAME, name.as_bytes());
                    put_bytes(&mut descriptor, DESCRIPTOR_COUNTER, &[]);
                    enc.descriptor(&descriptor);
                }
                enc.event(
                    event.ts_ns,
                    TYPE_COUNTER,
                    track,
                    None,
                    None,
                    Some(*value),
                    &[],
                );
            }
        }
    }
    enc.out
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
    use super::testing::decode;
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
        let decoded = decode(&encode(&events, &threads, 42, 0));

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
    fn overlapping_async_spans_get_separate_lanes_and_reuse_free_ones() {
        // 1 and 2 overlap; 3 starts after 1 ended, so it reuses the first lane; 4 never ends.
        let events = vec![
            async_begin(10, 1, "GET /a"),
            async_begin(20, 2, "GET /b"),
            async_end(30, 1),
            async_begin(35, 3, "GET /c"),
            async_end(40, 2),
            async_end(50, 3),
            async_begin(60, 4, "GET /d"),
            // The end of a span that began before the session started is left out.
            async_end(70, 99),
        ];
        let decoded = decode(&encode(&events, &BTreeMap::new(), 42, 0));

        let http_tracks: Vec<u64> = decoded
            .tracks
            .iter()
            .filter(|(_, name, _)| name == "http")
            .map(|(uuid, _, _)| *uuid)
            .collect();
        assert_eq!(http_tracks.len(), 2, "two lanes cover the overlap");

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
        // Both lanes are free again when 4 starts, so it takes the first one.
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
    fn session_records_only_while_active_and_one_at_a_time() {
        let _guard = lock_or_recover(&TEST_SESSION_LOCK);

        // Other tests in this process may trace too, so look only at this test's names.
        let stale = span("trace_test.before_session");
        let session = Session::start().expect("no session is running");
        assert!(Session::start().is_none(), "a second session is refused");
        drop(stale);
        {
            let mut s = span("trace_test.sync");
            s.arg_int("answer", 42);
            let mut a = async_span("trace_test", "trace_test.async");
            a.arg_str("status", "ok");
            counter("trace_test.counter", 7);
        }
        let unfinished = span("trace_test.unfinished");
        let capture = session.finish();
        drop(unfinished);
        counter("trace_test.after_session", 1);

        assert_eq!(capture.dropped, 0);
        assert!(capture.events >= 6);
        let decoded = decode(&capture.bytes);
        let named = |name: &str| {
            decoded
                .events
                .iter()
                .filter(|e| e.name.as_deref() == Some(name))
                .count()
        };
        assert_eq!(named("trace_test.before_session"), 0);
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
            .any(|(_, n, _)| n == "trace_test.after_session"));

        // A span that began in an earlier session must not end inside a later one.
        let first = Session::start().expect("the previous session ended");
        let leftover = span("trace_test.leftover");
        drop(first);
        let second = Session::start().expect("the previous session ended");
        drop(leftover);
        let decoded = decode(&second.finish().bytes);
        let this_thread = track_uuid(
            std::process::id() as i32,
            "thread",
            &current_tid().to_string(),
        );
        assert!(!decoded.events.iter().any(|e| e.track == this_thread));
    }
}
