//! Property tests that adversarial models, sessions and paths cannot inject CLI arguments through
//! any harness's `prepare_turn`. Tests of other security boundaries are in
//! `daemon/src/security_pbt_tests.rs`.

use std::sync::{Arc, Mutex};

use proptest::prelude::*;

use super::*;
use crate::fuzz_targets::assert_prepare_turn_security_invariants;
use crate::harnesses;
use crate::protocol::{
    AgentKind, AgentSessionRef, ChatMessage, MessageRole, MessageStatus, PermissionMode,
};

fn pbt_config(cases: u32) -> ProptestConfig {
    ProptestConfig {
        cases,
        failure_persistence: None,
        ..ProptestConfig::default()
    }
}

fn arb_adversarial_string() -> impl Strategy<Value = String> {
    let nasty_literals = vec![
        "",
        "-",
        "--",
        "-p",
        "-s",
        "-c",
        "-m",
        "-C",
        "--last",
        "--continue",
        "--resume",
        "--model",
        "--print=hi",
        "--mode",
        "--permission-mode",
        "--dangerously-skip-permissions",
        "--dangerously-bypass-approvals-and-sandbox",
        "- fix bug",
        "--dangerously-skip-permissions\nnext",
        "opus --dangerously-skip-permissions",
        "\" sandbox_mode = \"danger-full-access\" \"",
        "\\\"\\\n\r\t\0\x1b[31m\x7f",
        ".",
        "..",
        " ",
        "   ",
        "\t\r\n",
        "\0",
        "normal prompt with 日本語 and 🚀",
    ];
    prop_oneof![
        3 => prop::sample::select(nasty_literals).prop_map(str::to_string),
        2 => "[ -~\\x00-\\x1f\\x7f]{0,64}",
        1 => prop::collection::vec(any::<char>(), 0..48).prop_map(|v| v.into_iter().collect()),
        1 => prop::string::string_regex("[-]{1,3}[a-z0-9-]{0,30}([ =][a-zA-Z0-9._:/@+-]{0,20})?").unwrap(),
    ]
}

fn arb_model_input() -> impl Strategy<Value = Option<String>> {
    let valid_models = vec![
        "opus",
        "sonnet",
        "claude-opus-5-5",
        "claude-sonnet-4-6[1m]",
        "gpt-5.3-codex",
        "gemini-4-neon-xhigh",
        "us.anthropic.claude-sonnet-4-6-v1:0",
        "openrouter/anthropic/claude-3.5-sonnet",
        "model_v2+exp@2026",
    ];
    prop_oneof![
        2 => Just(None),
        3 => prop::sample::select(valid_models).prop_map(|s| Some(s.to_string())),
        3 => arb_adversarial_string().prop_map(Some),
        1 => "[a-zA-Z0-9._:/@+\\-\\[\\]]{257,280}".prop_map(Some),
    ]
}

fn arb_session_ref() -> impl Strategy<Value = Option<AgentSessionRef>> {
    let kinds = vec!["claude", "codex", "agy", "shell", "other", ""];
    let valid_ids = vec![
        "57cbe781-50fa-43e6-980c-38d4abce8f56",
        "sess-1",
        "thread_42",
        "conv.1:a/b@c+d",
    ];
    let id_strat = prop_oneof![
        3 => prop::sample::select(valid_ids).prop_map(str::to_string),
        3 => arb_adversarial_string(),
        1 => "[a-zA-Z0-9._:/@+\\-]{257,280}",
    ];
    prop_oneof![
        2 => Just(None),
        5 => (prop::sample::select(kinds), id_strat).prop_map(|(k, v)| {
            Some(AgentSessionRef {
                kind: k.to_string(),
                value: v,
            })
        }),
    ]
}

fn arb_permission_mode() -> impl Strategy<Value = PermissionMode> {
    prop::sample::select(vec![
        PermissionMode::FullAccess,
        PermissionMode::AcceptEdits,
        PermissionMode::Plan,
        PermissionMode::Default,
    ])
}

fn arb_attachments_dir() -> impl Strategy<Value = Option<String>> {
    prop_oneof![
        3 => Just(None),
        2 => Just(Some("/tmp/agentsterm-attachments/tab_1".to_string())),
        1 => Just(Some("/tmp/dir with spaces/-weird".to_string())),
    ]
}

proptest! {
    #![proptest_config(pbt_config(256))]

    #[test]
    fn harness_prepare_turn_preserves_security_invariants_across_all_harnesses(
        prompt in arb_adversarial_string(),
        model in arb_model_input(),
        session_ref in arb_session_ref(),
        permission_mode in arb_permission_mode(),
        system_prompt in arb_adversarial_string(),
        system_prompt_dirty in any::<bool>(),
        attachments_dir in arb_attachments_dir(),
    ) {
        for &harness in harnesses::all() {
            let mut tab = test_tab(model.as_deref(), None);
            tab.agent = AgentKind::from(harness.kind());
            tab.permission_mode = permission_mode;
            tab.session_ref = session_ref.clone();

            let req = TurnRequest {
                tab,
                fallback_model: None,
                prompt: prompt.clone(),
                cwd: "/work".to_string(),
                permission_mode,
                system_prompt: system_prompt.clone(),
                system_prompt_dirty,
                attachments_dir: attachments_dir.clone(),
                prior_session_usage: None,
            };

            let prepared = harness.prepare_turn(req.clone());
            assert_prepare_turn_security_invariants(harness.kind(), &req, &prepared.args);
        }
    }

    #[test]
    fn permission_mode_wire_deserialization_rejects_adversarial_strings(raw in arb_adversarial_string()) {
        let is_known = matches!(
            raw.as_str(),
            "full-access" | "accept-edits" | "plan" | "default"
        );
        let parsed = serde_json::from_value::<PermissionMode>(serde_json::Value::String(raw.clone()));
        prop_assert_eq!(
            parsed.is_ok(),
            is_known,
            "unexpected PermissionMode parse for {:?}",
            raw
        );
    }

    #[test]
    fn model_and_session_validators_enforce_cli_safety_bounds(raw in arb_adversarial_string()) {
        let has_leading_dash = raw.starts_with('-');
        let has_control = raw.bytes().any(|b| b.is_ascii_control());
        let has_whitespace = raw.chars().any(char::is_whitespace);
        let too_long = raw.len() > MAX_CLI_IDENTIFIER_LEN;
        let is_dot = raw.is_empty() || raw == "." || raw == "..";

        let model_res = validate_model_name(&raw);
        let session_res = validate_session_id(&raw);

        if has_leading_dash || has_control || has_whitespace || too_long || is_dot {
            prop_assert!(model_res.is_err(), "model validator accepted unsafe input: {raw:?}");
            prop_assert!(session_res.is_err(), "session validator accepted unsafe input: {raw:?}");
        }

        if model_res.is_ok() {
            prop_assert!(!raw.is_empty() && raw.len() <= MAX_CLI_IDENTIFIER_LEN);
            prop_assert!(!raw.starts_with('-'));
            prop_assert!(raw.is_ascii());
            prop_assert!(!raw.bytes().any(|b| b.is_ascii_control() || b.is_ascii_whitespace()));
        }

        if session_res.is_ok() {
            prop_assert!(!raw.is_empty() && raw.len() <= MAX_CLI_IDENTIFIER_LEN);
            prop_assert!(!raw.starts_with('-'));
            prop_assert!(!raw.contains('[') && !raw.contains(']'));
            prop_assert!(raw.is_ascii());
            prop_assert!(!raw.bytes().any(|b| b.is_ascii_control() || b.is_ascii_whitespace()));
            // Every valid session ID is also a valid model name (strict subset).
            prop_assert!(model_res.is_ok());
        }

        let opt_res = parse_optional_model_name(&raw);
        if has_control {
            prop_assert!(opt_res.is_err(), "parse_optional_model_name accepted control char: {raw:?}");
        }
        match opt_res {
            Ok(None) => {
                prop_assert!(raw.trim().is_empty());
                prop_assert!(!has_control);
            }
            Ok(Some(cleaned)) => {
                prop_assert_eq!(&cleaned, raw.trim());
                prop_assert!(validate_model_name(&cleaned).is_ok());
            }
            Err(_) => {}
        }
    }

    #[test]
    fn toml_basic_string_roundtrips_without_unescaped_control_or_breakout(raw in arb_adversarial_string()) {
        let encoded = toml_basic_string(&raw);
        prop_assert!(encoded.starts_with('"') && encoded.ends_with('"'));
        prop_assert!(
            !encoded.bytes().any(|b| b <= 0x1f || b == 0x7f),
            "TOML basic string contained unescaped control byte: {encoded:?}"
        );
        let decoded: String = serde_json::from_str(&encoded).expect("valid JSON/TOML basic string");
        prop_assert_eq!(decoded, raw);
    }

    #[test]
    fn persist_session_ref_drops_untrusted_invalid_session_ids(
        kind in prop::sample::select(vec!["claude", "codex", "agy"]),
        raw_sid in arb_adversarial_string(),
    ) {
        let msg = Arc::new(Mutex::new(ChatMessage {
            id: "msg_pbt".to_string(),
            tab_id: "tab_pbt".to_string(),
            role: MessageRole::Assistant,
            text: String::new(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status: MessageStatus::Streaming,
            error: None,
            usage: None,
            created_at: 1,
            updated_at: 1,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
            client_mutation_id: None,
            merged_client_mutation_ids: Vec::new(),
            pinned: false,
            pinned_at: None,
            reply_to: None,
        }));
        let sink = TurnSink::in_memory(msg);
        let mut current: Option<AgentSessionRef> = None;
        sink.persist_session_ref(&mut current, kind, &raw_sid);

        if validate_session_id(&raw_sid).is_ok() {
            prop_assert_eq!(
                current,
                Some(AgentSessionRef {
                    kind: kind.to_string(),
                    value: raw_sid,
                })
            );
        } else {
            prop_assert_eq!(current, None);
        }
    }
}
