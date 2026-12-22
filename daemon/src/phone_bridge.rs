//! Request/response bridge from the daemon to the connected Android app: tracks each phone's
//! `app_hello`, forwards inspection and control commands over `/ws`, and matches the replies.
//! The server's own shared state is `AppState` in `server/mod.rs`; the CLI that sends these
//! commands is in `cli/app/`.

use regex::Regex;
use serde_json::Value;
use std::collections::HashMap;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::sync::{mpsc, oneshot, Notify};

use crate::protocol::{
    AppClientSummary, AppCommandSuccessResponse, AppHelloReporter, AppStatusResponse, ReminderNote,
    WsClientMessage, WsServerEvent,
};
use crate::sys::util::{compile_static_regex, lock_or_recover, now_ms, rand_hex};

pub const DEFAULT_COMMAND_TIMEOUT_MS: u64 = 15_000;
pub const MAX_COMMAND_TIMEOUT_MS: u64 = 120_000;
/// How long after a socket connects it may still send its first `app_hello`.
/// The app sends it right after connecting; until this has passed, a socket
/// without one is still connecting rather than an app too old to report.
const HELLO_GRACE_MS: u64 = 2_000;

fn command_name_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| compile_static_regex(r"^[a-z][a-z0-9_.-]{0,63}$"))
}

#[derive(Clone, Debug, thiserror::Error)]
#[error("{message}")]
pub struct PhoneBridgeError {
    pub code: &'static str,
    pub message: String,
    pub http_status: u16,
}

impl PhoneBridgeError {
    pub fn new(code: &'static str, message: impl Into<String>) -> Self {
        let http_status = match code {
            "no_app_connected" | "app_disconnected" => 503,
            "unsupported_app" => 501,
            "inspection_disabled" | "control_disabled" | "recording_disabled" => 403,
            "timeout" => 504,
            "app_error" => 502,
            _ => 400,
        };
        Self {
            code,
            message: message.into(),
            http_status,
        }
    }
}

#[derive(Clone, Debug)]
struct HelloInfo {
    enabled: bool,
    app_version: Option<String>,
    device: Option<String>,
    commands: Vec<String>,
    control_enabled: bool,
    control_commands: Vec<String>,
    recording_enabled: bool,
}

fn non_empty_trimmed(raw: Option<String>) -> Option<String> {
    raw.and_then(|s| {
        let trimmed = s.trim();
        (!trimmed.is_empty()).then(|| trimmed.to_string())
    })
}

fn parse_hello(raw: Option<AppHelloReporter>) -> HelloInfo {
    let r = raw.unwrap_or_default();
    HelloInfo {
        enabled: r.enabled,
        app_version: non_empty_trimmed(r.app_version),
        device: non_empty_trimmed(r.device),
        commands: r.commands,
        control_enabled: r.control_enabled,
        control_commands: r.control_commands,
        recording_enabled: r.recording_enabled,
    }
}

struct ClientEntry {
    seq: u64,
    client_id: String,
    tx: mpsc::Sender<String>,
    connected_at: i64,
    hello: Option<HelloInfo>,
    hello_at: Option<i64>,
}

impl ClientEntry {
    fn summary(&self) -> AppClientSummary {
        let hello = self.hello.as_ref();
        let enabled = hello.map(|h| h.enabled).unwrap_or(false);
        let control_enabled = enabled && hello.map(|h| h.control_enabled).unwrap_or(false);
        let supports_control = hello
            .map(|h| !h.control_commands.is_empty())
            .unwrap_or(false);
        AppClientSummary {
            client_id: self.client_id.clone(),
            connected_at: self.connected_at,
            hello_at: self.hello_at,
            enabled,
            supports_reporter: self.hello.is_some(),
            app_version: hello.and_then(|h| h.app_version.clone()),
            device: hello.and_then(|h| h.device.clone()),
            commands: hello.map(|h| h.commands.clone()).unwrap_or_default(),
            supports_control,
            control_enabled,
            recording_enabled: enabled && hello.map(|h| h.recording_enabled).unwrap_or(false),
        }
    }
}

struct PendingRequest {
    client_id: String,
    command: String,
    started_at: i64,
    tx: oneshot::Sender<Result<AppCommandSuccessResponse, PhoneBridgeError>>,
}

type RegisteredAppRequest = (
    String,
    oneshot::Receiver<Result<AppCommandSuccessResponse, PhoneBridgeError>>,
    mpsc::Sender<String>,
);

struct PendingPhoneNotesRequest {
    client_id: String,
    tx: oneshot::Sender<Result<Vec<ReminderNote>, PhoneBridgeError>>,
}

struct BridgeInner {
    next_seq: u64,
    clients: HashMap<u64, ClientEntry>,
    pending: HashMap<String, PendingRequest>,
    pending_phone_notes: HashMap<String, PendingPhoneNotesRequest>,
}

#[derive(Clone)]
pub struct PhoneBridge {
    inner: Arc<Mutex<BridgeInner>>,
    /// Signalled when a client says hello or disconnects.
    clients_changed: Arc<Notify>,
    hello_grace_ms: u64,
}

impl PhoneBridge {
    pub fn new() -> Self {
        Self::with_hello_grace(HELLO_GRACE_MS)
    }

    fn with_hello_grace(hello_grace_ms: u64) -> Self {
        Self {
            clients_changed: Arc::new(Notify::new()),
            hello_grace_ms,
            inner: Arc::new(Mutex::new(BridgeInner {
                next_seq: 1,
                clients: HashMap::new(),
                pending: HashMap::new(),
                pending_phone_notes: HashMap::new(),
            })),
        }
    }

    pub fn add_socket(&self, tx: mpsc::Sender<String>) -> u64 {
        let mut inner = lock_or_recover(&self.inner);
        let seq = inner.next_seq;
        inner.next_seq += 1;
        inner.clients.insert(
            seq,
            ClientEntry {
                seq,
                client_id: format!("c{seq}"),
                tx,
                connected_at: now_ms(),
                hello: None,
                hello_at: None,
            },
        );
        seq
    }

    pub fn remove_socket(&self, id: u64) {
        let mut to_fail = Vec::new();
        let mut notes_to_fail = Vec::new();
        {
            let mut inner = lock_or_recover(&self.inner);
            let Some(client) = inner.clients.remove(&id) else {
                return;
            };
            self.clients_changed.notify_waiters();
            let keys: Vec<String> = inner
                .pending
                .iter()
                .filter(|(_, p)| p.client_id == client.client_id)
                .map(|(k, _)| k.clone())
                .collect();
            for k in keys {
                if let Some(req) = inner.pending.remove(&k) {
                    to_fail.push(req);
                }
            }
            let note_keys: Vec<String> = inner
                .pending_phone_notes
                .iter()
                .filter(|(_, p)| p.client_id == client.client_id)
                .map(|(k, _)| k.clone())
                .collect();
            for k in note_keys {
                if let Some(req) = inner.pending_phone_notes.remove(&k) {
                    notes_to_fail.push(req);
                }
            }
        }
        for req in to_fail {
            let _ = req.tx.send(Err(PhoneBridgeError::new(
                "app_disconnected",
                format!("App disconnected before answering '{}'", req.command),
            )));
        }
        for req in notes_to_fail {
            let _ = req.tx.send(Err(PhoneBridgeError::new(
                "app_disconnected",
                "App disconnected before returning notes snapshot",
            )));
        }
    }

    #[cfg(test)]
    pub fn handle_message(&self, id: u64, raw: &str) -> bool {
        let Ok(msg) = serde_json::from_str::<WsClientMessage>(raw) else {
            return false;
        };
        self.handle_parsed_message(id, msg).is_none()
    }

    /// Handles an already-parsed WebSocket client message if it belongs to the phone bridge.
    /// Returns `None` when consumed, or `Some(msg)` so the caller can dispatch other message types
    /// without parsing the JSON frame a second time.
    pub fn handle_parsed_message(&self, id: u64, msg: WsClientMessage) -> Option<WsClientMessage> {
        match msg {
            WsClientMessage::AppHello { reporter } => {
                let mut inner = lock_or_recover(&self.inner);
                if let Some(client) = inner.clients.get_mut(&id) {
                    client.hello = Some(parse_hello(reporter));
                    client.hello_at = Some(now_ms());
                    self.clients_changed.notify_waiters();
                }
                None
            }
            WsClientMessage::AppStateResponse {
                request_id,
                ok,
                result,
                error,
                code,
            } => {
                let pending = {
                    let mut inner = lock_or_recover(&self.inner);
                    let cid = inner.clients.get(&id).map(|c| c.client_id.clone())?;
                    if inner
                        .pending
                        .get(&request_id)
                        .map(|p| p.client_id == cid)
                        .unwrap_or(false)
                    {
                        inner.pending.remove(&request_id)
                    } else {
                        return None;
                    }
                };
                if let Some(req) = pending {
                    let elapsed_ms = (now_ms() - req.started_at).max(0);
                    if ok {
                        let _ = req.tx.send(Ok(AppCommandSuccessResponse {
                            ok: true,
                            client_id: req.client_id,
                            command: req.command,
                            elapsed_ms,
                            result: result.unwrap_or(Value::Null),
                        }));
                    } else {
                        let err_msg = non_empty_trimmed(error)
                            .unwrap_or_else(|| format!("App rejected '{}'", req.command));
                        let code_static: &'static str = match code.as_deref().unwrap_or("app_error")
                        {
                            "inspection_disabled" => "inspection_disabled",
                            "control_disabled" => "control_disabled",
                            "recording_disabled" => "recording_disabled",
                            "bad_request" => "bad_request",
                            "timeout" => "timeout",
                            _ => "app_error",
                        };
                        let _ = req
                            .tx
                            .send(Err(PhoneBridgeError::new(code_static, err_msg)));
                    }
                }
                None
            }
            WsClientMessage::PhoneNotesResponse {
                request_id,
                reminders,
            } => {
                let pending = {
                    let mut inner = lock_or_recover(&self.inner);
                    let cid = inner.clients.get(&id).map(|c| c.client_id.clone())?;
                    if inner
                        .pending_phone_notes
                        .get(&request_id)
                        .map(|p| p.client_id == cid)
                        .unwrap_or(false)
                    {
                        inner.pending_phone_notes.remove(&request_id)
                    } else {
                        return None;
                    }
                };
                if let Some(req) = pending {
                    let _ = req.tx.send(Ok(reminders));
                }
                None
            }
            other => Some(other),
        }
    }

    /// Waits while the only connected clients are ones that connected moments
    /// ago and have not said hello yet, so that an app that is still
    /// connecting is not reported as `unsupported_app`. Returns at once in
    /// every other case, and after `hello_grace_ms` at the latest.
    pub async fn wait_for_hello(&self) {
        loop {
            let changed = self.clients_changed.notified();
            tokio::pin!(changed);
            // Register before looking, so a hello that lands in between is not missed.
            changed.as_mut().enable();
            let remaining_ms = {
                let inner = lock_or_recover(&self.inner);
                if inner.clients.values().any(|c| c.hello.is_some()) {
                    return;
                }
                let now = now_ms();
                let grace = self.hello_grace_ms as i64;
                inner
                    .clients
                    .values()
                    .map(|c| c.connected_at + grace - now)
                    .max()
                    .unwrap_or(0)
            };
            if remaining_ms <= 0 {
                return;
            }
            let _ = tokio::time::timeout(Duration::from_millis(remaining_ms as u64), changed).await;
        }
    }

    pub fn status(&self) -> AppStatusResponse {
        let inner = lock_or_recover(&self.inner);
        let mut clients: Vec<&ClientEntry> = inner.clients.values().collect();
        clients.sort_by_key(|c| c.seq);

        let summaries: Vec<AppClientSummary> = clients.iter().map(|c| c.summary()).collect();
        let ready_client = clients
            .iter()
            .rev()
            .find(|c| c.hello.as_ref().map(|h| h.enabled).unwrap_or(false))
            .copied();
        let control_client =
            ready_client.filter(|c| c.hello.as_ref().map(|h| h.control_enabled).unwrap_or(false));
        let reason = if ready_client.is_some() {
            None
        } else if clients.is_empty() {
            Some("no_app_connected")
        } else if clients.iter().any(|c| c.hello.is_some()) {
            Some("inspection_disabled")
        } else {
            Some("unsupported_app")
        };
        let control_reason = if control_client.is_some() {
            None
        } else if let Some(r) = reason {
            Some(r)
        } else if ready_client
            .and_then(|c| c.hello.as_ref())
            .is_some_and(|h| !h.control_commands.is_empty())
        {
            Some("control_disabled")
        } else {
            Some("unsupported_app")
        };

        AppStatusResponse {
            connected_clients: clients.len(),
            ready: ready_client.is_some(),
            reason: reason.map(str::to_string),
            active_client: ready_client.map(|c| c.summary()),
            control_ready: control_client.is_some(),
            control_reason: control_reason.map(str::to_string),
            clients: summaries,
        }
    }

    #[cfg(test)]
    pub async fn request(
        &self,
        command: &str,
        args: Value,
        timeout_ms: u64,
    ) -> Result<AppCommandSuccessResponse, PhoneBridgeError> {
        self.request_with_id(command, args, timeout_ms, None).await
    }

    fn register_pending_request(
        &self,
        command: &str,
        preferred_request_id: Option<&str>,
    ) -> Result<RegisteredAppRequest, PhoneBridgeError> {
        let candidate_id = preferred_request_id
            .filter(|id| crate::sys::log::is_valid_request_id(id))
            .map(ToOwned::to_owned);
        let mut inner = lock_or_recover(&self.inner);
        let request_id = match candidate_id {
            Some(id) if !inner.pending.contains_key(&id) => id,
            _ => format!("req_{}", rand_hex(8)),
        };
        let mut clients: Vec<&ClientEntry> = inner.clients.values().collect();
        clients.sort_by_key(|c| c.seq);

        if clients.is_empty() {
            return Err(PhoneBridgeError::new(
                "no_app_connected",
                "No AgentsTerm app is connected to this daemon",
            ));
        }
        let with_hello: Vec<&ClientEntry> = clients
            .iter()
            .copied()
            .filter(|c| c.hello.is_some())
            .collect();
        if with_hello.is_empty() {
            return Err(PhoneBridgeError::new(
                "unsupported_app",
                "Connected app build does not support remote state reporting; update the app",
            ));
        }
        let enabled: Vec<&ClientEntry> = with_hello
            .iter()
            .copied()
            .filter(|c| c.hello.as_ref().map(|h| h.enabled).unwrap_or(false))
            .collect();
        let Some((target, hello)) = enabled
            .last()
            .copied()
            .and_then(|c| c.hello.as_ref().map(|h| (c, h)))
        else {
            return Err(PhoneBridgeError::new(
                "inspection_disabled",
                "Remote inspection is turned off in the app (Settings > Debug sharing > Allow VM agents to inspect the app)",
            ));
        };
        let is_control_cmd = hello.control_commands.iter().any(|c| c == command);
        if is_control_cmd && !hello.control_enabled {
            return Err(PhoneBridgeError::new(
                "control_disabled",
                "Remote UI control is turned off in the app (Settings > Debug sharing > Allow VM agents to control the app)",
            ));
        }

        let client_id = target.client_id.clone();
        let ws_tx = target.tx.clone();
        let (otx, orx) = oneshot::channel();
        inner.pending.insert(
            request_id.clone(),
            PendingRequest {
                client_id,
                command: command.to_string(),
                started_at: now_ms(),
                tx: otx,
            },
        );
        Ok((request_id, orx, ws_tx))
    }

    pub async fn request_with_id(
        &self,
        command: &str,
        args: Value,
        timeout_ms: u64,
        preferred_request_id: Option<&str>,
    ) -> Result<AppCommandSuccessResponse, PhoneBridgeError> {
        if !command_name_re().is_match(command) {
            return Err(PhoneBridgeError::new(
                "bad_request",
                "command must be a lowercase identifier (e.g. 'state', 'logs', 'screenshot')",
            ));
        }
        let clamped_ms = timeout_ms.clamp(1_000, MAX_COMMAND_TIMEOUT_MS);
        self.wait_for_hello().await;
        let (request_id, rx, tx_ws) =
            self.register_pending_request(command, preferred_request_id)?;

        let frame = WsServerEvent::AppStateRequest {
            request_id: request_id.clone(),
            command: command.to_string(),
            args,
        };
        let frame_text = serde_json::to_string(&frame).unwrap_or_default();
        if tx_ws.try_send(frame_text).is_err() {
            let mut inner = lock_or_recover(&self.inner);
            inner.pending.remove(&request_id);
            return Err(PhoneBridgeError::new(
                "app_disconnected",
                format!("App disconnected before receiving '{command}'"),
            ));
        }

        match tokio::time::timeout(Duration::from_millis(clamped_ms), rx).await {
            Ok(Ok(res)) => res,
            Ok(Err(_)) => Err(PhoneBridgeError::new(
                "app_disconnected",
                format!("App disconnected before answering '{command}'"),
            )),
            Err(_) => {
                let mut inner = lock_or_recover(&self.inner);
                inner.pending.remove(&request_id);
                Err(PhoneBridgeError::new(
                    "timeout",
                    format!(
                        "Timed out after {clamped_ms}ms waiting for app response to '{command}'"
                    ),
                ))
            }
        }
    }

    /// Requests the connected phone's permanent notes snapshot over WebSocket.
    /// Does not require debug-sharing inspection to be enabled.
    pub async fn request_phone_notes(
        &self,
        timeout_ms: u64,
    ) -> Result<Vec<ReminderNote>, PhoneBridgeError> {
        let clamped_ms = timeout_ms.clamp(500, 15_000);
        let (request_id, rx, tx_ws) = {
            let mut inner = lock_or_recover(&self.inner);
            let target = inner
                .clients
                .values()
                .filter(|c| c.hello.is_some())
                .max_by_key(|c| c.seq);
            let Some(target) = target else {
                return Err(PhoneBridgeError::new(
                    "no_app_connected",
                    "No AgentsTerm app is connected to this daemon",
                ));
            };
            let request_id = format!("nreq_{}", rand_hex(8));
            let client_id = target.client_id.clone();
            let ws_tx = target.tx.clone();
            let (otx, orx) = oneshot::channel();
            inner.pending_phone_notes.insert(
                request_id.clone(),
                PendingPhoneNotesRequest { client_id, tx: otx },
            );
            (request_id, orx, ws_tx)
        };

        let frame = WsServerEvent::PhoneNotesRequest {
            request_id: request_id.clone(),
        };
        let frame_text = serde_json::to_string(&frame).unwrap_or_default();
        if tx_ws.try_send(frame_text).is_err() {
            let mut inner = lock_or_recover(&self.inner);
            inner.pending_phone_notes.remove(&request_id);
            return Err(PhoneBridgeError::new(
                "app_disconnected",
                "App disconnected before receiving notes request",
            ));
        }

        match tokio::time::timeout(Duration::from_millis(clamped_ms), rx).await {
            Ok(Ok(res)) => res,
            Ok(Err(_)) => Err(PhoneBridgeError::new(
                "app_disconnected",
                "App disconnected before returning notes snapshot",
            )),
            Err(_) => {
                let mut inner = lock_or_recover(&self.inner);
                inner.pending_phone_notes.remove(&request_id);
                Err(PhoneBridgeError::new(
                    "timeout",
                    format!("Timed out after {clamped_ms}ms waiting for phone notes snapshot"),
                ))
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::time::Instant;

    const HELLO: &str = r#"{"type":"app_hello","reporter":{"enabled":true,"commands":["state"]}}"#;

    /// Answers the next request the daemon sends down `rx`, as the app would.
    async fn answer_next(bridge: &PhoneBridge, id: u64, rx: &mut mpsc::Receiver<String>) {
        let frame: Value = serde_json::from_str(&rx.recv().await.unwrap()).unwrap();
        let reply = json!({
            "type": "app_state_response",
            "requestId": frame["requestId"],
            "ok": true,
            "result": {"screen": "chat"},
        });
        assert!(bridge.handle_message(id, &reply.to_string()));
    }

    #[tokio::test]
    async fn request_waits_for_the_hello_of_a_client_that_just_connected() {
        let bridge = PhoneBridge::with_hello_grace(5_000);
        let (tx, mut rx) = mpsc::channel(32);
        let id = bridge.add_socket(tx);

        let app = bridge.clone();
        let app_task = tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(50)).await;
            assert!(app.handle_message(id, HELLO));
            answer_next(&app, id, &mut rx).await;
        });

        let started = Instant::now();
        let res = bridge.request("state", json!({}), 5_000).await.unwrap();
        assert_eq!(res.result["screen"], json!("chat"));
        // It went on as soon as the hello arrived, not at the end of the grace period.
        assert!(started.elapsed() < Duration::from_millis(4_000));
        app_task.await.unwrap();
    }

    #[tokio::test]
    async fn the_app_can_refuse_a_command_because_recording_is_off() {
        let bridge = PhoneBridge::with_hello_grace(5_000);
        let (tx, mut rx) = mpsc::channel(32);
        let id = bridge.add_socket(tx);
        assert!(bridge.handle_message(id, HELLO));
        assert!(
            !bridge
                .status()
                .active_client
                .as_ref()
                .unwrap()
                .recording_enabled
        );

        let app = bridge.clone();
        let app_task = tokio::spawn(async move {
            let frame: Value = serde_json::from_str(&rx.recv().await.unwrap()).unwrap();
            let reply = json!({
                "type": "app_state_response",
                "requestId": frame["requestId"],
                "ok": false,
                "code": "recording_disabled",
                "error": "Screen recording is disabled in the app",
            });
            assert!(app.handle_message(id, &reply.to_string()));
        });
        let err = bridge
            .request("record_start", json!({}), 5_000)
            .await
            .unwrap_err();
        assert_eq!(err.code, "recording_disabled");
        assert_eq!(err.http_status, 403);
        app_task.await.unwrap();

        let hello = r#"{"type":"app_hello","reporter":{"enabled":true,"recordingEnabled":true}}"#;
        assert!(bridge.handle_message(id, hello));
        assert!(
            bridge
                .status()
                .active_client
                .as_ref()
                .unwrap()
                .recording_enabled
        );
    }

    #[tokio::test]
    async fn status_is_ready_after_waiting_for_the_hello() {
        let bridge = PhoneBridge::with_hello_grace(5_000);
        let (tx, _rx) = mpsc::channel(32);
        let id = bridge.add_socket(tx);
        // Before the hello the client is indistinguishable from an old app.
        assert_eq!(bridge.status().reason.as_deref(), Some("unsupported_app"));

        let app = bridge.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(50)).await;
            app.handle_message(id, HELLO);
        });
        bridge.wait_for_hello().await;
        let status = bridge.status();
        assert!(status.ready);
        assert_eq!(status.reason, None);
    }

    #[tokio::test]
    async fn a_client_that_never_says_hello_is_unsupported_once_the_grace_period_ends() {
        let bridge = PhoneBridge::with_hello_grace(150);
        let (tx, _rx) = mpsc::channel(32);
        bridge.add_socket(tx);

        let started = Instant::now();
        let err = bridge.request("state", json!({}), 5_000).await.unwrap_err();
        assert_eq!(err.code, "unsupported_app");
        assert!(started.elapsed() >= Duration::from_millis(100));

        // The grace period is over: later calls do not wait again.
        let started = Instant::now();
        bridge.wait_for_hello().await;
        let err = bridge.request("state", json!({}), 5_000).await.unwrap_err();
        assert_eq!(err.code, "unsupported_app");
        assert!(started.elapsed() < Duration::from_millis(100));
        assert_eq!(bridge.status().reason.as_deref(), Some("unsupported_app"));
    }

    #[tokio::test]
    async fn waiting_ends_when_the_connecting_client_disconnects() {
        let bridge = PhoneBridge::with_hello_grace(5_000);
        let (tx, _rx) = mpsc::channel(32);
        let id = bridge.add_socket(tx);

        let app = bridge.clone();
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(50)).await;
            app.remove_socket(id);
        });
        let started = Instant::now();
        let err = bridge.request("state", json!({}), 5_000).await.unwrap_err();
        assert_eq!(err.code, "no_app_connected");
        assert!(started.elapsed() < Duration::from_millis(4_000));
    }

    #[tokio::test]
    async fn nothing_waits_without_clients_or_once_a_client_has_said_hello() {
        let bridge = PhoneBridge::with_hello_grace(5_000);
        let started = Instant::now();
        let err = bridge.request("state", json!({}), 5_000).await.unwrap_err();
        assert_eq!(err.code, "no_app_connected");

        // A client with inspection off has said hello; a second one still connecting
        // does not hold the answer back.
        let (tx, _rx) = mpsc::channel(32);
        let id = bridge.add_socket(tx);
        bridge.handle_message(id, r#"{"type":"app_hello","reporter":{"enabled":false}}"#);
        let (tx2, _rx2) = mpsc::channel(32);
        bridge.add_socket(tx2);
        let err = bridge.request("state", json!({}), 5_000).await.unwrap_err();
        assert_eq!(err.code, "inspection_disabled");
        assert!(started.elapsed() < Duration::from_millis(4_000));
    }

    #[tokio::test]
    async fn status_control_ready_tracks_active_ready_client() {
        let bridge = PhoneBridge::with_hello_grace(0);
        let (tx1, _rx1) = mpsc::channel(32);
        let id1 = bridge.add_socket(tx1);
        bridge.handle_message(
            id1,
            r#"{"type":"app_hello","reporter":{"enabled":true,"controlEnabled":true,"controlCommands":["tap"]}}"#,
        );
        let (tx2, _rx2) = mpsc::channel(32);
        let id2 = bridge.add_socket(tx2);
        bridge.handle_message(
            id2,
            r#"{"type":"app_hello","reporter":{"enabled":true,"controlEnabled":false,"controlCommands":["tap"]}}"#,
        );

        let status = bridge.status();
        assert!(status.ready);
        assert!(!status.control_ready);
        assert_eq!(status.control_reason.as_deref(), Some("control_disabled"));
        let err = bridge.request("tap", json!({}), 1_000).await.unwrap_err();
        assert_eq!(err.code, "control_disabled");
    }
}
