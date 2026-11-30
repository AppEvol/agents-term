//! Recognizes a signed-out Codex CLI.
//!
//! Signed out, `codex exec --json` retries the model request five times, reporting each
//! `401 Unauthorized` as an `error` event, then ends with `turn.failed`. The default
//! `codex login` waits for a browser redirect to `localhost` on the VM, which a phone cannot
//! reach, so the app signs in with the device-code flow instead.

use serde_json::Value;

use crate::harnesses::OutputStream;

pub(super) const COMMAND: &str = "codex login --device-auth";

pub(super) fn is_signed_out(stream: OutputStream, line: &str) -> bool {
    if stream != OutputStream::Stdout {
        return false;
    }
    let Ok(v) = serde_json::from_str::<Value>(line) else {
        return false;
    };
    let message = match v.get("type").and_then(Value::as_str) {
        Some("error") => v.get("message"),
        Some("turn.failed") => v.pointer("/error/message"),
        _ => None,
    };
    message
        .and_then(Value::as_str)
        .map(str::to_ascii_lowercase)
        .is_some_and(|m| {
            m.contains("401 unauthorized")
                || m.contains("log in again")
                || m.contains("sign in again")
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognizes_unauthorized_errors_and_failed_turns() {
        let retry = r#"{"type":"error","message":"Reconnecting... 2/5 (unexpected status 401 Unauthorized: Missing bearer or basic authentication in header)"}"#;
        assert!(is_signed_out(OutputStream::Stdout, retry));
        let failed = r#"{"type":"turn.failed","error":{"message":"unexpected status 401 Unauthorized: Missing bearer"}}"#;
        assert!(is_signed_out(OutputStream::Stdout, failed));
    }

    #[test]
    fn ignores_command_output_and_other_errors() {
        let cmd = r#"{"type":"item.completed","item":{"type":"command_execution","aggregated_output":"HTTP/1.1 401 Unauthorized"}}"#;
        assert!(!is_signed_out(OutputStream::Stdout, cmd));
        let other = r#"{"type":"error","message":"stream disconnected before completion"}"#;
        assert!(!is_signed_out(OutputStream::Stdout, other));
        assert!(!is_signed_out(OutputStream::Stderr, "401 Unauthorized"));
    }
}
