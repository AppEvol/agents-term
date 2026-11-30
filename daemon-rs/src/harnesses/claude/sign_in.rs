//! Recognizes a signed-out Claude Code CLI.
//!
//! Signed out, `claude -p` answers with a synthetic assistant message whose `error` is
//! `authentication_failed` ("Not logged in · Please run /login"). `claude auth login` prints
//! a sign-in URL and asks for the code in the terminal.

use serde_json::Value;

use crate::harnesses::OutputStream;

pub(super) const COMMAND: &str = "claude auth login";

pub(super) fn is_signed_out(stream: OutputStream, line: &str) -> bool {
    if stream != OutputStream::Stdout {
        return false;
    }
    let Ok(v) = serde_json::from_str::<Value>(line) else {
        return false;
    };
    v.get("type").and_then(Value::as_str) == Some("assistant")
        && v.get("error").and_then(Value::as_str) == Some("authentication_failed")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognizes_the_authentication_failed_assistant_event() {
        let line = r#"{"type":"assistant","error":"authentication_failed","message":{"content":[{"type":"text","text":"Not logged in · Please run /login"}]}}"#;
        assert!(is_signed_out(OutputStream::Stdout, line));
    }

    #[test]
    fn ignores_other_events_and_stderr() {
        let tool = r#"{"type":"user","message":{"content":[{"type":"tool_result","content":"authentication_failed"}]}}"#;
        assert!(!is_signed_out(OutputStream::Stdout, tool));
        assert!(!is_signed_out(
            OutputStream::Stderr,
            "authentication_failed"
        ));
    }
}
