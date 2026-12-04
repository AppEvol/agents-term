//! Recognizes a signed-out Antigravity CLI.
//!
//! `agy` has no login subcommand: it signs in when started interactively in a terminal. In
//! print mode it prints the Google sign-in URL on stderr and waits 60 seconds for a code it
//! cannot read, then reports `authentication failed or timed out` in its `result` event.

use serde_json::Value;

use crate::harnesses::OutputStream;

pub(super) const COMMAND: &str = "agy";

pub(super) fn is_signed_out(stream: OutputStream, line: &str) -> bool {
    match stream {
        // "Authentication required. Please visit the URL to log in:" (no TTY) or
        // "Error: authentication required. Run 'agy' to log in, then retry." (piped stdin).
        OutputStream::Stderr => line
            .to_ascii_lowercase()
            .contains("authentication required"),
        OutputStream::Stdout => {
            let Ok(v) = serde_json::from_str::<Value>(line) else {
                return false;
            };
            if v.get("event").and_then(Value::as_str) != Some("result") {
                return false;
            }
            v.pointer("/result/error")
                .and_then(Value::as_str)
                .map(str::to_ascii_lowercase)
                .is_some_and(|e| {
                    e.contains("authentication failed") || e.contains("authentication required")
                })
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn recognizes_the_sign_in_prompt_on_stderr() {
        assert!(is_signed_out(
            OutputStream::Stderr,
            "Authentication required. Please visit the URL to log in:"
        ));
        assert!(is_signed_out(
            OutputStream::Stderr,
            "Error: authentication required. Run 'agy' to log in, then retry."
        ));
        assert!(!is_signed_out(
            OutputStream::Stderr,
            "Fetching available models..."
        ));
    }

    #[test]
    fn recognizes_only_a_failed_result_event_on_stdout() {
        let failed = r#"{"event":"result","result":{"status":"ERROR","error":"authentication failed or timed out"}}"#;
        assert!(is_signed_out(OutputStream::Stdout, failed));
        // Tool output that merely mentions authentication is not a sign-in failure.
        let tool = r#"{"event":"step","step":{"output":"authentication required"}}"#;
        assert!(!is_signed_out(OutputStream::Stdout, tool));
        assert!(!is_signed_out(
            OutputStream::Stdout,
            "authentication required"
        ));
    }
}
