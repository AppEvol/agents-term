//! Checks the wire types against the JSON fixtures in `contracts/wire-v1/`. Set
//! `UPDATE_CONTRACT_FIXTURES=1` to regenerate them; the Kotlin models come from
//! `kotlin_codegen.rs`.

use super::*;
use serde::de::DeserializeOwned;
use serde::Serialize;
use serde_json::{json, Map, Value};
use std::fs;
use std::path::PathBuf;

fn fixtures_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("contracts")
        .join("wire-v1")
}

fn verify_or_update_fixture<T>(filename: &str, sample: &T)
where
    T: Serialize + DeserializeOwned + PartialEq + std::fmt::Debug,
{
    let dir = fixtures_dir();
    let path = dir.join(filename);
    let actual_value = serde_json::to_value(sample).expect("serialize sample");

    if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
        fs::create_dir_all(&dir).expect("create contracts/wire-v1 dir");
        let pretty = format!(
            "{}\n",
            serde_json::to_string_pretty(&actual_value).expect("pretty json")
        );
        fs::write(&path, pretty).expect("write contract fixture");
    }

    let raw = fs::read_to_string(&path).unwrap_or_else(|e| {
        panic!(
            "missing contract fixture {}: {e} (run with UPDATE_CONTRACT_FIXTURES=1 to generate)",
            path.display()
        )
    });
    let expected_value: Value = serde_json::from_str(&raw)
        .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
    assert_eq!(
        actual_value,
        expected_value,
        "Rust wire serialization drifted from {}",
        path.display()
    );

    let round_tripped: T = serde_json::from_value(expected_value)
        .unwrap_or_else(|e| panic!("Rust failed to deserialize {}: {e}", path.display()));
    assert_eq!(
        &round_tripped,
        sample,
        "Rust round-trip mismatch for {}",
        path.display()
    );
}

fn verify_or_update_value_fixture(filename: &str, actual_value: &Value) {
    let dir = fixtures_dir();
    let path = dir.join(filename);
    if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
        fs::create_dir_all(&dir).expect("create contracts/wire-v1 dir");
        let pretty = format!(
            "{}\n",
            serde_json::to_string_pretty(actual_value).expect("pretty json")
        );
        fs::write(&path, pretty).expect("write contract fixture");
    }
    let raw = fs::read_to_string(&path).unwrap_or_else(|e| {
        panic!(
            "missing contract fixture {}: {e} (run with UPDATE_CONTRACT_FIXTURES=1 to generate)",
            path.display()
        )
    });
    let expected_value: Value = serde_json::from_str(&raw)
        .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
    assert_eq!(
        actual_value,
        &expected_value,
        "Rust wire serialization drifted from {}",
        path.display()
    );
}

fn sample_model_option() -> AgentModelOption {
    AgentModelOption {
        id: "sonnet".to_string(),
        name: "Sonnet".to_string(),
        description: Some("Balanced Claude model alias".to_string()),
        is_default: true,
    }
}

fn sample_server_info() -> ServerInfo {
    ServerInfo {
        version: "0.3.0".to_string(),
        protocol_version: 2,
        commit: "abcdef123456".to_string(),
        build_hash: "0123456789abcdef0123456789abcdef01234567".to_string(),
        runtime: "rust".to_string(),
        hostname: "dev-vm".to_string(),
        tailscale_ip: Some("100.64.0.10".to_string()),
        default_cwd: "/home/dev".to_string(),
        default_system_prompt: "Mobile-friendly prompt".to_string(),
        default_system_prompt_full_access: "Mobile-friendly prompt\n\nFull access addendum"
            .to_string(),
        agents: vec![
            AvailableAgentInfo {
                agent_type: AgentKind::claude(),
                name: "Claude Code".to_string(),
                label: "Claude".to_string(),
                description: "Claude Code CLI".to_string(),
                binary: "claude".to_string(),
                available: true,
                binary_path: Some("/usr/local/bin/claude".to_string()),
                install_command: Some("curl -fsSL https://claude.ai/install.sh | bash".to_string()),
                default_model: Some("sonnet".to_string()),
                models: vec![sample_model_option()],
            },
            AvailableAgentInfo {
                agent_type: AgentKind::shell(),
                name: "Shell".to_string(),
                label: "Shell".to_string(),
                description: "Persistent bash shell".to_string(),
                binary: "bash".to_string(),
                available: true,
                binary_path: Some("/bin/bash".to_string()),
                install_command: None,
                default_model: None,
                models: Vec::new(),
            },
        ],
        attachments: AttachmentLimits {
            max_bytes: 500 * 1024 * 1024,
            max_per_message: 8,
            mime_types: vec![
                "image/png".to_string(),
                "image/jpeg".to_string(),
                "image/gif".to_string(),
                "image/webp".to_string(),
                "image/bmp".to_string(),
            ],
            allow_any_file: true,
        },
        artifacts: ArtifactCapabilities {
            max_bytes: 2 * 1024 * 1024,
            max_per_tab: 50,
            mime_types: vec!["text/html".to_string()],
            gist_publish_available: true,
        },
        skills: SkillsCapabilities {
            max_per_message: 5,
            max_instruction_bytes: 16 * 1024,
        },
        pty: PtyCapabilities {
            version: 1,
            max_cols: 512,
            max_rows: 256,
            buffer_bytes: 2 * 1024 * 1024,
        },
        reminders: RemindersCapabilities {
            max_notes: 1000,
            max_media_per_note: 16,
            max_image_bytes: 8 * 1024 * 1024,
            max_html_bytes: 2 * 1024 * 1024,
        },
        self_update: DaemonSelfUpdateInfo {
            supported: true,
            rollback_available: true,
            previous_build_hash: Some("fedcba9876543210fedcba9876543210fedcba98".to_string()),
            last_error: None,
        },
    }
}

fn sample_attachment() -> MessageAttachment {
    MessageAttachment {
        id: "att_0123456789abcdef".to_string(),
        name: "att_0123456789abcdef.png".to_string(),
        mime_type: "image/png".to_string(),
        bytes: 4096,
        path: Some(
            "/home/dev/.agents-term/agents_tabs/tab_abc123/attachments/att_0123456789abcdef.png"
                .to_string(),
        ),
    }
}

fn sample_skill() -> MessageSkill {
    MessageSkill {
        id: "html-artifacts".to_string(),
        name: "HTML Artifacts".to_string(),
    }
}

fn sample_reply_ref() -> MessageReplyRef {
    MessageReplyRef {
        message_id: "msg_a0".to_string(),
        role: MessageRole::Assistant,
        preview: "Earlier summary to follow up on.".to_string(),
    }
}

fn sample_pinned_summary() -> PinnedMessageSummary {
    PinnedMessageSummary {
        id: "msg_a1".to_string(),
        role: MessageRole::Assistant,
        preview: "Ran the suite. All checks passed.".to_string(),
        created_at: 1_700_000_003_100,
        pinned_at: 1_700_000_007_000,
    }
}

fn sample_queued_message() -> QueuedMessage {
    QueuedMessage {
        id: "q_001".to_string(),
        text: "Follow up after tests".to_string(),
        override_permission_mode: Some(PermissionMode::Plan),
        created_at: 1_700_000_005_000,
        attachments: vec![sample_attachment()],
        skills: vec![sample_skill()],
        reply_to: Some(sample_reply_ref()),
        client_mutation_id: Some("550e8400-e29b-41d4-a716-446655440002".to_string()),
    }
}

fn sample_open_tab() -> TabRecord {
    TabRecord {
        id: "tab_abc123".to_string(),
        title: "Claude · repo".to_string(),
        agent: AgentKind::claude(),
        cwd: "/home/dev/repo".to_string(),
        permission_mode: PermissionMode::FullAccess,
        model: Some("sonnet".to_string()),
        system_prompt: Some("Keep replies concise".to_string()),
        shell_mode: None,
        status: TabStatus::Idle,
        status_detail: None,
        session_ref: Some(AgentSessionRef {
            kind: "claude".to_string(),
            value: "sess-claude-42".to_string(),
        }),
        unread: true,
        pinned: true,
        interrupted_by_restart: false,
        last_message_preview: Some("All checks passed.".to_string()),
        task_summary: Some("Add typed wire models".to_string()),
        queued_messages: vec![sample_queued_message()],
        created_at: 1_700_000_000_000,
        updated_at: 1_700_000_010_000,
        closed_at: None,
        session_usage: None,
        message_count: 2,
        last_message_id: Some("msg_a1".to_string()),
        seq: 5,
        attached_note_ids: vec!["note_0123456789abcdef".to_string()],
    }
}

fn sample_pty_tab() -> TabRecord {
    TabRecord {
        id: "tab_pty999".to_string(),
        title: "Terminal · repo".to_string(),
        agent: AgentKind::shell(),
        cwd: "/home/dev/repo".to_string(),
        permission_mode: PermissionMode::FullAccess,
        model: None,
        system_prompt: None,
        shell_mode: Some(ShellMode::Pty),
        status: TabStatus::Idle,
        status_detail: None,
        session_ref: None,
        unread: false,
        pinned: false,
        interrupted_by_restart: false,
        last_message_preview: None,
        task_summary: None,
        queued_messages: Vec::new(),
        created_at: 1_700_000_002_000,
        updated_at: 1_700_000_002_000,
        closed_at: None,
        session_usage: None,
        message_count: 0,
        last_message_id: None,
        seq: 0,
        attached_note_ids: Vec::new(),
    }
}

fn sample_closed_tab() -> ClosedTabSummary {
    ClosedTabSummary::from(&TabRecord {
        id: "tab_closed1".to_string(),
        title: "Codex · old".to_string(),
        agent: AgentKind::codex(),
        cwd: "/home/dev/old".to_string(),
        permission_mode: PermissionMode::Plan,
        model: Some("gpt-6.2-sol".to_string()),
        system_prompt: None,
        shell_mode: None,
        status: TabStatus::Done,
        status_detail: Some("Task finished".to_string()),
        session_ref: Some(AgentSessionRef {
            kind: "codex".to_string(),
            value: "thread-99".to_string(),
        }),
        unread: false,
        pinned: false,
        interrupted_by_restart: false,
        last_message_preview: Some("Done".to_string()),
        task_summary: Some("Clean up build scripts".to_string()),
        queued_messages: Vec::new(),
        created_at: 1_699_999_000_000,
        updated_at: 1_699_999_500_000,
        closed_at: Some(1_699_999_600_000),
        session_usage: None,
        message_count: 0,
        last_message_id: None,
        seq: 0,
        attached_note_ids: Vec::new(),
    })
}

fn sample_tool_call() -> ToolCallItem {
    ToolCallItem {
        id: "tool_1".to_string(),
        name: "Bash".to_string(),
        input_summary: "cargo test".to_string(),
        input_json: Some(r#"{"command":"cargo test"}"#.to_string()),
        output: Some("test result: ok".to_string()),
        status: ToolCallStatus::Done,
        duration_ms: Some(1420),
        has_details: true,
    }
}

fn sample_artifact() -> HtmlArtifact {
    HtmlArtifact {
        id: "art_0123456789abcdef".to_string(),
        tab_id: "tab_abc123".to_string(),
        message_id: Some("msg_a1".to_string()),
        title: "Build Metrics Dashboard".to_string(),
        mime_type: "text/html".to_string(),
        bytes: 12_345,
        sha256: Some(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string(),
        ),
        created_at: 1_700_000_004_000,
        updated_at: Some(1_700_000_009_000),
        gist_id: Some("a1b2c3d4e5f60718".to_string()),
        gist_url: Some("https://gist.github.com/octocat/a1b2c3d4e5f60718".to_string()),
    }
}

fn sample_user_message() -> ChatMessage {
    ChatMessage {
        id: "msg_u1".to_string(),
        tab_id: "tab_abc123".to_string(),
        role: MessageRole::User,
        text: "Please check this screenshot".to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: Vec::new(),
        denied_actions: Vec::new(),
        permission_mode: Some(PermissionMode::FullAccess),
        status: MessageStatus::Complete,
        error: None,
        usage: None,
        created_at: 1_700_000_003_000,
        updated_at: 1_700_000_003_000,
        attachments: vec![sample_attachment()],
        skills: vec![sample_skill()],
        artifacts: Vec::new(),
        exit_code: None,
        model: None,
        sign_in_command: None,
        client_mutation_id: Some("550e8400-e29b-41d4-a716-446655440000".to_string()),
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: Some(sample_reply_ref()),
    }
}

fn sample_assistant_message() -> ChatMessage {
    ChatMessage {
        id: "msg_a1".to_string(),
        tab_id: "tab_abc123".to_string(),
        role: MessageRole::Assistant,
        text: "Ran the suite. All checks passed.".to_string(),
        thinking: Some("Let me run cargo test first.".to_string()),
        tool_calls: vec![sample_tool_call()],
        segments: vec![
            MessageSegment::text("Ran the suite. "),
            MessageSegment::tool("tool_1"),
            MessageSegment::text("All checks passed."),
        ],
        denied_actions: vec![DeniedAction {
            action: "Write".to_string(),
            display_name: "Write file".to_string(),
            detail: Some("/etc/hosts".to_string()),
        }],
        permission_mode: Some(PermissionMode::FullAccess),
        status: MessageStatus::Complete,
        error: None,
        // Deliberately exceed i32::MAX to lock down 64-bit token counters across Rust and Kotlin.
        usage: Some(UsageStats {
            input_tokens: Some(2_500_000_000),
            cached_input_tokens: Some(2_300_000_000),
            output_tokens: Some(2_200_000_000),
            thinking_tokens: Some(2_150_000_000),
            cost_usd: Some(0.1234),
            session_cost_usd: Some(1.5678),
            duration_ms: Some(3_450),
        }),
        created_at: 1_700_000_003_100,
        updated_at: 1_700_000_006_550,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: vec![sample_artifact()],
        exit_code: Some(0),
        model: Some("sonnet".to_string()),
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: true,
        pinned_at: Some(1_700_000_007_000),
        reply_to: None,
    }
}

fn sample_throughput() -> ModelThroughput {
    ModelThroughput {
        agent: AgentKind::claude(),
        model: "sonnet".to_string(),
        tokens_per_second: 84.5,
        expires_at: 1_700_172_800_000,
    }
}

fn sample_desktop_status() -> DesktopStatus {
    DesktopStatus {
        state: DesktopState::Running,
        detail: None,
        width: 1280,
        height: 720,
        display: Some(":1".to_string()),
        xauthority: Some("/home/tester/.agents-term/desktop/Xauthority".to_string()),
        browser_debug_url: Some("http://127.0.0.1:9222".to_string()),
    }
}

fn sample_host_health() -> HostHealth {
    HostHealth {
        cpu_percent: 24.5,
        cpu_cores: 8,
        load_avg_1m: 1.42,
        cpu_level: HostHealthLevel::Normal,
        cpu_level_since: 1_699_992_000_000,
        memory_used_bytes: 20_401_094_656,
        memory_total_bytes: 34_359_738_368,
        memory_percent: 59.4,
        memory_level: HostHealthLevel::Normal,
        memory_level_since: 1_699_985_000_000,
        history_interval_secs: 180,
        history_window_secs: 21_600,
        sampled_at: 1_700_000_025_000,
        history: Some(vec![
            HostHealthSample {
                ts: 1_699_999_665_000,
                cpu_level: HostHealthLevel::Normal,
                memory_level: HostHealthLevel::Normal,
            },
            HostHealthSample {
                ts: 1_699_999_845_000,
                cpu_level: HostHealthLevel::Elevated,
                memory_level: HostHealthLevel::Normal,
            },
            HostHealthSample {
                ts: 1_700_000_025_000,
                cpu_level: HostHealthLevel::Normal,
                memory_level: HostHealthLevel::Normal,
            },
        ]),
    }
}

fn sample_update_status() -> DaemonUpdateStatus {
    DaemonUpdateStatus {
        state: DaemonUpdatePhase::PendingRestart,
        target_version: Some("v0.3.42".to_string()),
        target_build_hash: Some("1111222233334444555566667777888899990000".to_string()),
        current_build_hash: "0123456789abcdef0123456789abcdef01234567".to_string(),
        active_tab_ids: vec!["tab_abc123".to_string()],
        active_turns_count: 1,
        when_busy: Some(WhenBusy::Defer),
        detail: Some("Waiting for 1 active turn".to_string()),
        error: None,
        rollback_available: true,
        previous_build_hash: Some("fedcba9876543210fedcba9876543210fedcba98".to_string()),
        last_error: None,
        updated_at: 1_700_000_020_000,
    }
}

fn sample_note_media_image() -> NoteMediaItem {
    NoteMediaItem {
        id: "med_0123456789abcdef".to_string(),
        kind: NoteMediaKind::Image,
        name: "camp-flyer.png".to_string(),
        title: None,
        mime_type: "image/png".to_string(),
        bytes: 8_192,
        sha256: "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef".to_string(),
        created_at: 1_700_000_011_000,
    }
}

fn sample_note_media_html() -> NoteMediaItem {
    NoteMediaItem {
        id: "med_fedcba9876543210".to_string(),
        kind: NoteMediaKind::HtmlArtifact,
        name: "camp-schedule.html".to_string(),
        title: Some("Summer Camp Schedule".to_string()),
        mime_type: "text/html".to_string(),
        bytes: 4_096,
        sha256: "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210".to_string(),
        created_at: 1_700_000_012_000,
    }
}

fn sample_camp_schedule() -> ReminderSchedule {
    ReminderSchedule {
        timezone: "America/Denver".to_string(),
        rules: vec![
            ScheduleRule::Weekly {
                interval: 1,
                days: vec![Weekday::Tue, Weekday::Thu],
                times: vec!["15:00".to_string()],
            },
            ScheduleRule::Weekly {
                interval: 1,
                days: vec![Weekday::Fri],
                times: vec!["17:00".to_string()],
            },
        ],
        start_date: Some("2026-06-15".to_string()),
        end_date: Some("2026-08-14".to_string()),
        max_occurrences: None,
        exclude_dates: vec!["2026-07-04".to_string()],
    }
}

fn sample_all_rules_schedule() -> ReminderSchedule {
    ReminderSchedule {
        timezone: "UTC".to_string(),
        rules: vec![
            ScheduleRule::Once {
                date: "2026-06-16".to_string(),
                time: "09:30".to_string(),
            },
            ScheduleRule::Dates {
                entries: vec![LocalDateTimeEntry {
                    date: "2026-06-20".to_string(),
                    time: "14:00".to_string(),
                }],
            },
            ScheduleRule::Daily {
                interval: 2,
                times: vec!["08:00".to_string()],
            },
            ScheduleRule::MonthlyDay {
                interval: 1,
                days_of_month: vec![1, -1],
                times: vec!["10:00".to_string()],
            },
            ScheduleRule::MonthlyNthWeekday {
                interval: 1,
                nth: -1,
                weekday: Weekday::Fri,
                times: vec!["16:00".to_string()],
            },
            ScheduleRule::Yearly {
                interval: 1,
                month: 2,
                day: 29,
                times: vec!["12:00".to_string()],
            },
        ],
        start_date: Some("2026-06-01".to_string()),
        end_date: None,
        max_occurrences: Some(20),
        exclude_dates: Vec::new(),
    }
}

fn sample_reminder_note() -> ReminderNote {
    let mut metadata = std::collections::BTreeMap::new();
    metadata.insert("child".to_string(), "Maya".to_string());
    ReminderNote {
        id: "note_0123456789abcdef".to_string(),
        title: "Summer camp pickup".to_string(),
        body: "Pick up at North Entrance. Bring signed pickup card on Fridays.".to_string(),
        status: NoteStatus::Active,
        pinned: true,
        tags: vec!["camp".to_string(), "kids".to_string()],
        location: Some("Boulder Community Park".to_string()),
        duration_minutes: Some(30),
        metadata,
        media: vec![sample_note_media_image(), sample_note_media_html()],
        schedule: Some(sample_camp_schedule()),
        alert: AlertConfig {
            alert_type: AlertType::Alarm,
            snooze_minutes: 10,
            auto_silence_minutes: 10,
            vibrate: true,
            lead_minutes: vec![15],
        },
        snoozed_until_ms: None,
        last_triggered_at_ms: None,
        last_dismissed_at_ms: None,
        occurrence_count: 0,
        next_trigger_at_ms: Some(1_781_643_600_000),
        schedule_summary: Some(
            "Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM (Jun 15 – Aug 14)".to_string(),
        ),
        locked_by_tab_id: Some("tab_abc123".to_string()),
        source_tab_id: Some("tab_abc123".to_string()),
        source_message_id: Some("msg_a1".to_string()),
        created_at: 1_700_000_010_000,
        updated_at: 1_700_000_012_000,
    }
}

fn sample_all_rules_reminder_note() -> ReminderNote {
    ReminderNote {
        id: "note_fedcba9876543210".to_string(),
        title: "Multi-rule schedule sample".to_string(),
        body: "Exercises remaining schedule rule variants.".to_string(),
        status: NoteStatus::Active,
        pinned: false,
        tags: vec!["sample".to_string()],
        location: None,
        duration_minutes: None,
        metadata: std::collections::BTreeMap::new(),
        media: Vec::new(),
        schedule: Some(sample_all_rules_schedule()),
        alert: AlertConfig::default(),
        snoozed_until_ms: Some(1_781_650_000_000),
        last_triggered_at_ms: Some(1_781_649_400_000),
        last_dismissed_at_ms: None,
        occurrence_count: 1,
        next_trigger_at_ms: Some(1_781_650_000_000),
        schedule_summary: Some("Notification · 6 rules".to_string()),
        locked_by_tab_id: None,
        source_tab_id: None,
        source_message_id: None,
        created_at: 1_700_000_013_000,
        updated_at: 1_700_000_014_000,
    }
}

fn sample_schedule_conflict() -> ScheduleConflict {
    ScheduleConflict {
        kind: ConflictKind::Overlap,
        other_note_id: "note_fedcba9876543210".to_string(),
        other_title: "Multi-rule schedule sample".to_string(),
        proposed_start_ms: 1_781_643_600_000,
        proposed_end_ms: 1_781_645_400_000,
        other_start_ms: 1_781_644_200_000,
        other_end_ms: 1_781_646_000_000,
        gap_minutes: 0,
    }
}

fn sample_scheduled_occurrence() -> ScheduledOccurrence {
    ScheduledOccurrence {
        note_id: "note_0123456789abcdef".to_string(),
        title: "Summer camp pickup".to_string(),
        alert_type: AlertType::Alarm,
        trigger_at_ms: 1_781_643_600_000,
        end_at_ms: 1_781_645_400_000,
        duration_minutes: 30,
        is_snooze: false,
        location: Some("Boulder Community Park".to_string()),
    }
}

fn sample_host_health_details() -> HostHealthDetailsResponse {
    let cargo = HostProcessInfo {
        pid: 4242,
        name: "cargo".to_string(),
        command: "cargo test --manifest-path daemon/Cargo.toml".to_string(),
        cpu_percent: 145.2,
        memory_bytes: 2_147_483_648,
        memory_percent: 6.3,
    };
    let node = HostProcessInfo {
        pid: 5100,
        name: "node".to_string(),
        command: "node /usr/local/bin/claude".to_string(),
        cpu_percent: 12.4,
        memory_bytes: 4_294_967_296,
        memory_percent: 12.5,
    };
    HostHealthDetailsResponse {
        health: sample_host_health(),
        swap_used_bytes: 536_870_912,
        swap_total_bytes: 8_589_934_592,
        disk_used_bytes: 224_412_041_216,
        disk_available_bytes: 2_968_681_394_176,
        disk_total_bytes: 3_408_486_047_744,
        uptime_secs: 345_600,
        top_cpu_processes: vec![cargo.clone(), node.clone()],
        top_memory_processes: vec![node, cargo],
    }
}

#[test]
fn server_http_contract_fixtures_match_rust_serialization() {
    verify_or_update_fixture("server_info.json", &sample_server_info());
    verify_or_update_fixture("daemon_update_status.json", &sample_update_status());
    verify_or_update_fixture("desktop_status.json", &sample_desktop_status());
    verify_or_update_fixture("host_health_details.json", &sample_host_health_details());
    verify_or_update_fixture(
        "desktop_status_unavailable.json",
        &DesktopStatus {
            state: DesktopState::Unavailable,
            detail: Some("The desktop needs TigerVNC on the VM.".to_string()),
            ..DesktopStatus::default()
        },
    );
    verify_or_update_fixture(
        "agent_models_response.json",
        &AgentModelsResponse {
            agent: AgentKind::claude(),
            default_model: Some("sonnet".to_string()),
            models: vec![sample_model_option()],
        },
    );
    verify_or_update_fixture(
        "agent_usage_response.json",
        &AgentUsageResponse {
            agent: AgentKind::claude(),
            fetched_at: 1_700_000_015_000,
            plan: Some("Max".to_string()),
            items: vec![AgentUsageItem {
                id: "5h".to_string(),
                label: "5-hour window".to_string(),
                subtitle: Some("All models".to_string()),
                remaining_percent: 76.5,
                used_percent: 23.5,
                resets_at: Some("2026-11-29T05:00:00Z".to_string()),
                resets_at_ms: Some(1_700_018_000_000),
                model_ids: vec!["sonnet".to_string()],
                model_prefixes: vec!["claude-".to_string()],
            }],
            error: None,
        },
    );
    verify_or_update_fixture(
        "tabs_response.json",
        &TabsResponse {
            tabs: vec![sample_open_tab(), sample_pty_tab()],
            active_tab_id: Some("tab_abc123".to_string()),
            closed_tabs: vec![sample_closed_tab()],
        },
    );
    verify_or_update_fixture(
        "single_tab_response.json",
        &SingleTabResponse {
            tab: sample_open_tab(),
        },
    );
    verify_or_update_fixture(
        "closed_tabs_response.json",
        &ClosedTabsResponse {
            closed_tabs: vec![sample_closed_tab()],
        },
    );
    verify_or_update_fixture(
        "delete_tab_response.json",
        &DeleteTabResponse {
            ok: true,
            closed_tab: Some(sample_closed_tab()),
            pruned_tab_ids: vec!["tab_pruned".into()],
        },
    );
    verify_or_update_fixture(
        "revive_tab_response.json",
        &ReviveTabResponse {
            tab: sample_open_tab(),
            messages: vec![
                sample_user_message(),
                sample_assistant_message().to_wire_summary(),
            ],
            artifacts: vec![sample_artifact()],
            pinned_messages: vec![sample_pinned_summary()],
            has_more: false,
            total_count: 2,
            seq: 5,
            stream_epoch: "epoch_0123456789ab".to_string(),
        },
    );
    verify_or_update_fixture(
        "tab_messages_response.json",
        &TabMessagesResponse {
            tab: sample_open_tab(),
            messages: vec![
                sample_user_message(),
                sample_assistant_message().to_wire_summary(),
            ],
            artifacts: vec![sample_artifact()],
            pinned_messages: vec![sample_pinned_summary()],
            has_more: false,
            total_count: 2,
            incremental: false,
            seq: 5,
            stream_epoch: "epoch_0123456789ab".to_string(),
            prev_message_id: None,
        },
    );
    verify_or_update_fixture(
        "single_message_response.json",
        &SingleMessageResponse {
            message: sample_assistant_message().to_wire_summary(),
        },
    );
    verify_or_update_fixture(
        "tool_call_response.json",
        &ToolCallResponse {
            tool_call: sample_tool_call(),
        },
    );
    verify_or_update_fixture(
        "artifacts_response.json",
        &ArtifactsResponse {
            artifacts: vec![sample_artifact()],
        },
    );
    verify_or_update_fixture(
        "single_artifact_response.json",
        &SingleArtifactResponse {
            artifact: sample_artifact(),
        },
    );
    verify_or_update_fixture(
        "publish_artifact_gist_response.json",
        &PublishArtifactGistResponse {
            artifact: sample_artifact(),
            gist_id: Some("a1b2c3d4e5f60718".to_string()),
            gist_url: Some("https://gist.github.com/octocat/a1b2c3d4e5f60718".to_string()),
            already_published: false,
        },
    );
    verify_or_update_fixture(
        "send_message_immediate_response.json",
        &SendMessageResponse::Immediate {
            user_message: Box::new(sample_user_message()),
            assistant_message: Box::new(sample_assistant_message()),
        },
    );
    verify_or_update_fixture(
        "send_message_queued_response.json",
        &SendMessageResponse::Queued {
            queued: true,
            queued_message: Box::new(sample_queued_message()),
            tab: Box::new(sample_open_tab()),
        },
    );
    verify_or_update_fixture(
        "queue_action_response.json",
        &QueueActionResponse {
            ok: true,
            tab: Some(sample_open_tab()),
        },
    );
    verify_or_update_fixture(
        "upload_attachment_response.json",
        &UploadAttachmentResponse {
            attachment: sample_attachment(),
        },
    );
    verify_or_update_fixture(
        "fs_list_response.json",
        &FsListResponse {
            path: "/home/dev".to_string(),
            parent: Some("/home".to_string()),
            directories: vec![FsDirectoryEntry {
                name: "repo".to_string(),
                path: "/home/dev/repo".to_string(),
            }],
            exists: true,
            truncated: false,
            total_count: 1,
        },
    );
    verify_or_update_fixture(
        "debug_dump_upload_response.json",
        &DebugDumpUploadResponse {
            ok: true,
            dump_id: "dump-1".to_string(),
            remote_dir: "/home/dev/.agents-term/debug-dumps/20261129-000000Z_dump-1".to_string(),
            latest_symlink: Some("/home/dev/.agents-term/debug-dumps/latest".to_string()),
            files: vec!["meta.json".to_string(), "summary.md".to_string()],
        },
    );
    verify_or_update_fixture(
        "error_response.json",
        &ErrorResponse::with_code(
            "Custom release URLs are not allowed via HTTP",
            "custom_url_not_allowed",
        ),
    );
    verify_or_update_fixture(
        "reminders_response.json",
        &RemindersResponse {
            reminders: vec![sample_reminder_note(), sample_all_rules_reminder_note()],
            phone_offline: false,
        },
    );
    verify_or_update_fixture(
        "single_reminder_response.json",
        &SingleReminderResponse {
            reminder: sample_reminder_note(),
            conflicts: vec![sample_schedule_conflict()],
        },
    );
    verify_or_update_fixture(
        "delete_reminder_response.json",
        &DeleteReminderResponse {
            ok: true,
            deleted_id: "note_0123456789abcdef".to_string(),
        },
    );
    verify_or_update_fixture(
        "reminder_media_response.json",
        &ReminderMediaResponse {
            reminder: sample_reminder_note(),
            media: sample_note_media_image(),
        },
    );
    verify_or_update_fixture(
        "upcoming_reminders_response.json",
        &UpcomingRemindersResponse {
            from_ms: 1_781_600_000_000,
            to_ms: 1_782_204_800_000,
            occurrences: vec![sample_scheduled_occurrence()],
            phone_offline: false,
        },
    );
    verify_or_update_fixture(
        "check_conflicts_response.json",
        &CheckConflictsResponse {
            conflicts: vec![sample_schedule_conflict()],
            phone_offline: false,
        },
    );
    verify_or_update_fixture(
        "tab_notes_mutation_response.json",
        &TabNotesMutationResponse {
            tab: sample_open_tab(),
            reminders: vec![sample_reminder_note()],
        },
    );
}

#[test]
fn ws_and_pty_server_contract_fixtures_match_rust_serialization() {
    let mut ws_map = Map::new();
    let ws_cases: [(&str, WsServerEvent); 22] = [
        (
            "snapshot",
            WsServerEvent::Snapshot {
                server: sample_server_info(),
                tabs: vec![sample_open_tab(), sample_pty_tab()],
                active_tab_id: Some("tab_abc123".to_string()),
                closed_tabs: vec![sample_closed_tab()],
                throughput: vec![sample_throughput()],
                stream_epoch: "epoch_0123456789ab".to_string(),
                desktop: sample_desktop_status(),
                host_health: Some(sample_host_health()),
                reminders: vec![sample_reminder_note()],
                pending_deleted_reminder_ids: Vec::new(),
                ts: 1_700_000_025_000,
            },
        ),
        (
            "tab_created",
            WsServerEvent::TabCreated {
                tab: sample_open_tab(),
            },
        ),
        (
            "tab_updated",
            WsServerEvent::TabUpdated {
                tab: sample_open_tab(),
            },
        ),
        (
            "tab_status",
            WsServerEvent::TabStatus {
                tab_id: "tab_abc123".to_string(),
                status: TabStatus::Working,
                status_detail: Some("Running Bash: cargo test".to_string()),
                updated_at: 1_700_000_010_500,
            },
        ),
        (
            "tab_deleted",
            WsServerEvent::TabDeleted {
                tab_id: "tab_closed1".to_string(),
                closed_tab: Some(sample_closed_tab()),
                pruned_tab_ids: vec!["tab_pruned".into()],
            },
        ),
        (
            "tab_sync",
            WsServerEvent::TabSync {
                tab_id: "tab_abc123".to_string(),
                mode: TabSyncMode::Delta,
                sync_id: 7,
                tab: sample_open_tab(),
                messages: vec![sample_assistant_message().to_wire_summary()],
                artifacts: vec![sample_artifact()],
                pinned_messages: vec![sample_pinned_summary()],
                has_more: true,
                total_count: 2,
                seq: 5,
                stream_epoch: "epoch_0123456789ab".to_string(),
                prev_message_id: Some("msg_u1".to_string()),
            },
        ),
        (
            "message_created",
            WsServerEvent::MessageCreated {
                tab_id: "tab_abc123".to_string(),
                seq: 1,
                message: sample_user_message(),
            },
        ),
        (
            "message_delta",
            WsServerEvent::MessageDelta {
                tab_id: "tab_abc123".to_string(),
                seq: 2,
                message_id: "msg_a1".to_string(),
                text_delta: Some("All checks ".to_string()),
                thinking_delta: Some("Checking...".to_string()),
            },
        ),
        (
            "tool_update",
            WsServerEvent::ToolUpdate {
                tab_id: "tab_abc123".to_string(),
                seq: 3,
                message_id: "msg_a1".to_string(),
                tool_call: sample_tool_call().to_wire_summary(),
            },
        ),
        (
            "message_updated",
            WsServerEvent::MessageUpdated {
                tab_id: "tab_abc123".to_string(),
                seq: 4,
                message: sample_assistant_message().to_wire_summary(),
            },
        ),
        (
            "messages_truncated",
            WsServerEvent::MessagesTruncated {
                tab_id: "tab_abc123".to_string(),
                seq: 5,
                from_message_id: "msg_u1".to_string(),
                remaining_count: 2,
                pinned_messages: vec![sample_pinned_summary()],
            },
        ),
        (
            "artifact_created",
            WsServerEvent::ArtifactCreated {
                tab_id: "tab_abc123".to_string(),
                seq: 5,
                artifact: sample_artifact(),
            },
        ),
        (
            "artifact_updated",
            WsServerEvent::ArtifactUpdated {
                tab_id: "tab_abc123".to_string(),
                seq: 6,
                artifact: sample_artifact(),
            },
        ),
        (
            "model_throughput",
            WsServerEvent::ModelThroughput {
                throughput: vec![sample_throughput()],
            },
        ),
        (
            "daemon_update_status",
            WsServerEvent::DaemonUpdateStatus {
                update: sample_update_status(),
                ts: 1_700_000_026_000,
            },
        ),
        (
            "desktop_status",
            WsServerEvent::DesktopStatus {
                desktop: sample_desktop_status(),
                ts: 1_700_000_027_000,
            },
        ),
        (
            "host_health",
            WsServerEvent::HostHealth {
                health: sample_host_health(),
                ts: 1_700_000_027_500,
            },
        ),
        (
            "reminder_created",
            WsServerEvent::ReminderCreated {
                reminder: sample_reminder_note(),
            },
        ),
        (
            "reminder_updated",
            WsServerEvent::ReminderUpdated {
                reminder: sample_reminder_note(),
            },
        ),
        (
            "reminder_deleted",
            WsServerEvent::ReminderDeleted {
                reminder_id: "note_0123456789abcdef".to_string(),
            },
        ),
        (
            "app_state_request",
            WsServerEvent::AppStateRequest {
                request_id: "req_1234abcd".to_string(),
                command: "state".to_string(),
                args: json!({ "includeLogs": false }),
            },
        ),
        (
            "phone_notes_request",
            WsServerEvent::PhoneNotesRequest {
                request_id: "nreq_1234abcd".to_string(),
            },
        ),
    ];
    for (name, ev) in &ws_cases {
        let val = serde_json::to_value(ev).expect("serialize ws event");
        let round_tripped: WsServerEvent =
            serde_json::from_value(val.clone()).expect("round-trip ws event");
        assert_eq!(&round_tripped, ev);
        ws_map.insert((*name).to_string(), val);
    }
    verify_or_update_value_fixture("ws_events.json", &Value::Object(ws_map));

    let mut pty_map = Map::new();
    let pty_cases: [(&str, PtyServerControl); 4] = [
        (
            "ready",
            PtyServerControl::Ready {
                session_id: "pty_sess_1".to_string(),
                cols: 120,
                rows: 40,
                base_seq: 0,
                next_seq: 512,
                replay_from: 0,
                truncated: false,
                running: true,
                exit_code: None,
                signal: None,
            },
        ),
        ("replay_end", PtyServerControl::ReplayEnd { seq: 512 }),
        (
            "exit",
            PtyServerControl::Exit {
                exit_code: Some(0),
                signal: None,
            },
        ),
        (
            "error",
            PtyServerControl::Error {
                error: "Tab not found".to_string(),
            },
        ),
    ];
    for (name, ev) in &pty_cases {
        let val = serde_json::to_value(ev).expect("serialize pty event");
        let round_tripped: PtyServerControl =
            serde_json::from_value(val.clone()).expect("round-trip pty event");
        assert_eq!(&round_tripped, ev);
        pty_map.insert((*name).to_string(), val);
    }
    verify_or_update_value_fixture("pty_server_control.json", &Value::Object(pty_map));
}

#[test]
fn client_request_contract_fixtures_deserialize_in_rust() {
    let path = fixtures_dir().join("client_requests.json");
    let raw =
        fs::read_to_string(&path).unwrap_or_else(|e| panic!("missing {}: {e}", path.display()));
    let root: Map<String, Value> = serde_json::from_str(&raw).expect("parse client_requests");

    let create_tab: CreateTabRequest =
        serde_json::from_value(root["createTab"].clone()).expect("createTab");
    assert_eq!(create_tab.agent, Some(AgentKind::claude()));
    assert_eq!(create_tab.title.as_deref(), Some("Refactor API"));
    assert_eq!(create_tab.cwd.as_deref(), Some("/home/dev/repo"));
    assert_eq!(create_tab.permission_mode, Some(PermissionMode::FullAccess));
    assert_eq!(create_tab.model.as_deref(), Some("sonnet"));
    assert_eq!(create_tab.system_prompt.as_deref(), Some("Be concise"));
    assert_eq!(create_tab.shell_mode, None);

    let create_pty: CreateTabRequest =
        serde_json::from_value(root["createPtyTab"].clone()).expect("createPtyTab");
    assert_eq!(create_pty.agent, Some(AgentKind::shell()));
    assert_eq!(create_pty.shell_mode, Some(ShellMode::Pty));

    let update_tab: UpdateTabRequest =
        serde_json::from_value(root["updateTab"].clone()).expect("updateTab");
    assert_eq!(update_tab.title.as_deref(), Some("Renamed Tab"));
    assert_eq!(update_tab.cwd.as_deref(), Some("/home/dev/repo2"));
    assert_eq!(update_tab.permission_mode, Some(PermissionMode::Plan));
    assert_eq!(update_tab.model, PatchOption::Value("opus".to_string()));
    assert_eq!(
        update_tab.system_prompt,
        PatchOption::Value("Updated prompt".to_string())
    );
    assert_eq!(update_tab.status, Some(TabStatus::Done));
    assert_eq!(update_tab.pinned, Some(true));
    assert_eq!(update_tab.interrupted_by_restart, Some(false));

    let update_partial: UpdateTabRequest =
        serde_json::from_value(root["updateTabPartial"].clone()).expect("updateTabPartial");
    assert_eq!(update_partial.title.as_deref(), Some("Only Title"));
    assert_eq!(update_partial.model, PatchOption::Absent);
    assert_eq!(update_partial.system_prompt, PatchOption::Absent);
    assert_eq!(update_partial.pinned, None);
    assert_eq!(update_partial.interrupted_by_restart, None);

    let update_clear: UpdateTabRequest =
        serde_json::from_value(root["updateTabClearNulls"].clone()).expect("updateTabClearNulls");
    assert_eq!(update_clear.title, None);
    assert_eq!(update_clear.model, PatchOption::Null);
    assert_eq!(update_clear.system_prompt, PatchOption::Null);
    assert_eq!(update_clear.pinned, None);
    assert_eq!(update_clear.interrupted_by_restart, None);

    let send_msg: SendMessageRequest =
        serde_json::from_value(root["sendMessage"].clone()).expect("sendMessage");
    assert_eq!(send_msg.text.as_deref(), Some("Check this screenshot"));
    assert_eq!(
        send_msg.override_permission_mode,
        Some(PermissionMode::Plan)
    );
    assert_eq!(
        send_msg.attachments,
        Some(vec!["att_0123456789abcdef".to_string()])
    );
    assert_eq!(send_msg.skills, None);
    assert_eq!(
        send_msg.client_mutation_id.as_deref(),
        Some("550e8400-e29b-41d4-a716-446655440000")
    );
    assert_eq!(send_msg.reply_to_message_id.as_deref(), Some("msg_a0"));

    let update_msg: UpdateMessageRequest =
        serde_json::from_value(root["updateMessage"].clone()).expect("updateMessage");
    assert_eq!(update_msg.pinned, Some(true));

    let edit_msg: EditMessageRequest =
        serde_json::from_value(root["editMessage"].clone()).expect("editMessage");
    assert_eq!(edit_msg.text.as_deref(), Some("Updated prompt"));
    assert_eq!(
        edit_msg.override_permission_mode,
        Some(PermissionMode::Plan)
    );
    assert_eq!(
        edit_msg.attachments,
        Some(vec!["att_0123456789abcdef".to_string()])
    );
    assert_eq!(edit_msg.reply_to_message_id.as_deref(), Some("msg_a0"));
    assert_eq!(
        edit_msg.client_mutation_id.as_deref(),
        Some("550e8400-e29b-41d4-a716-446655440009")
    );

    let update_queued: UpdateQueuedMessageRequest =
        serde_json::from_value(root["updateQueuedMessage"].clone()).expect("updateQueuedMessage");
    assert_eq!(update_queued.text.as_deref(), Some("Updated queued prompt"));
    assert_eq!(
        update_queued.attachments,
        Some(vec!["att_0123456789abcdef".to_string()])
    );
    assert_eq!(update_queued.reply_to_message_id.as_deref(), Some("msg_a0"));

    let send_msg_skills: SendMessageRequest =
        serde_json::from_value(root["sendMessageWithSkills"].clone())
            .expect("sendMessageWithSkills");
    assert_eq!(
        send_msg_skills.text.as_deref(),
        Some("Build a metrics dashboard")
    );
    assert_eq!(
        send_msg_skills.override_permission_mode,
        Some(PermissionMode::Plan)
    );
    assert_eq!(send_msg_skills.attachments, None);
    assert_eq!(send_msg_skills.client_mutation_id, None);
    assert_eq!(
        send_msg_skills.skills,
        Some(vec![MessageSkillInput {
            id: "html-artifacts".to_string(),
            name: "HTML Artifacts".to_string(),
            instructions:
                "Create a self-contained HTML artifact via agentsterm-daemon artifact create."
                    .to_string(),
        }])
    );

    let send_stdin: SendStdinRequest =
        serde_json::from_value(root["sendStdin"].clone()).expect("sendStdin");
    assert_eq!(send_stdin.data.as_deref(), Some("yes\n"));
    assert_eq!(send_stdin.eof, Some(false));

    let interrupt: InterruptTabRequest =
        serde_json::from_value(root["interruptTab"].clone()).expect("interruptTab");
    assert_eq!(interrupt.process_queue, Some(true));
    assert_eq!(interrupt.text.as_deref(), Some("Stop and run tests"));
    assert_eq!(
        interrupt.override_permission_mode,
        Some(PermissionMode::FullAccess)
    );
    assert_eq!(
        interrupt.attachments,
        Some(vec!["att_0123456789abcdef".to_string()])
    );
    assert_eq!(interrupt.skills, None);
    assert_eq!(
        interrupt.client_mutation_id.as_deref(),
        Some("550e8400-e29b-41d4-a716-446655440001")
    );

    let interrupt_skills: InterruptTabRequest =
        serde_json::from_value(root["interruptTabWithSkills"].clone())
            .expect("interruptTabWithSkills");
    assert_eq!(interrupt_skills.process_queue, Some(false));
    assert_eq!(
        interrupt_skills.text.as_deref(),
        Some("Switch to an interactive chart")
    );
    assert_eq!(
        interrupt_skills.override_permission_mode,
        Some(PermissionMode::FullAccess)
    );
    assert_eq!(interrupt_skills.attachments, None);
    assert_eq!(interrupt_skills.client_mutation_id, None);
    assert_eq!(
        interrupt_skills.skills,
        Some(vec![MessageSkillInput {
            id: "html-artifacts".to_string(),
            name: "HTML Artifacts".to_string(),
            instructions:
                "Create a self-contained HTML artifact via agentsterm-daemon artifact create."
                    .to_string(),
        }])
    );

    let daemon_update: DaemonUpdateRequest =
        serde_json::from_value(root["daemonUpdate"].clone()).expect("daemonUpdate");
    assert_eq!(daemon_update.version.as_deref(), Some("v0.3.42"));
    assert_eq!(
        daemon_update.expected_hash.as_deref(),
        Some("0123456789abcdef0123456789abcdef01234567")
    );
    assert_eq!(daemon_update.when_busy, Some(WhenBusy::Defer));
    assert!(!daemon_update.has_custom_url());

    let daemon_rollback: DaemonRollbackRequest =
        serde_json::from_value(root["daemonRollback"].clone()).expect("daemonRollback");
    assert_eq!(daemon_rollback.when_busy, Some(WhenBusy::Force));

    let publish_gist: PublishArtifactGistRequest =
        serde_json::from_value(root["publishArtifactGist"].clone()).expect("publishArtifactGist");
    assert_eq!(publish_gist.force, Some(true));

    let debug_dump: DebugDumpUploadRequest =
        serde_json::from_value(root["debugDumpUpload"].clone()).expect("debugDumpUpload");
    assert_eq!(debug_dump.dump_id.as_deref(), Some("dump-1"));
    assert_eq!(debug_dump.created_at, Some(1_700_000_001_000));
    assert_eq!(debug_dump.note.as_deref(), Some("Repro note"));
    assert_eq!(debug_dump.app_version.as_deref(), Some("0.3.1"));
    assert_eq!(debug_dump.device_info.as_deref(), Some("Pixel 9"));
    assert_eq!(
        debug_dump.connection_summary.as_deref(),
        Some("100.64.0.10:7501")
    );
    assert_eq!(
        debug_dump.workspace_state_json.as_deref(),
        Some(r#"{"tabs":[]}"#)
    );
    assert_eq!(
        debug_dump.events_ndjson.as_deref(),
        Some("{\"event\":\"open\"}\n")
    );
    assert_eq!(debug_dump.logcat.as_deref(), Some("I/App: ok"));
    assert_eq!(debug_dump.last_crash, None);
    assert_eq!(
        debug_dump.screenshot_png_base64.as_deref(),
        Some("iVBORw0KGgo=")
    );

    let pty_resize: PtyClientCommand =
        serde_json::from_value(root["ptyResize"].clone()).expect("ptyResize");
    assert_eq!(
        pty_resize,
        PtyClientCommand::Resize {
            cols: 120,
            rows: 40
        }
    );

    let pty_restart: PtyClientCommand =
        serde_json::from_value(root["ptyRestart"].clone()).expect("ptyRestart");
    assert_eq!(
        pty_restart,
        PtyClientCommand::Restart {
            cols: Some(100),
            rows: Some(30),
        }
    );

    let tab_sub: WsClientMessage =
        serde_json::from_value(root["tabSubscribe"].clone()).expect("tabSubscribe");
    assert_eq!(
        tab_sub,
        WsClientMessage::TabSubscribe {
            tab_id: "tab_abc123".to_string(),
            sync_id: 7,
            stream_epoch: Some("epoch_0123456789ab".to_string()),
            after_seq: Some(5),
            limit: Some(20),
        }
    );

    let tab_unsub: WsClientMessage =
        serde_json::from_value(root["tabUnsubscribe"].clone()).expect("tabUnsubscribe");
    assert_eq!(
        tab_unsub,
        WsClientMessage::TabUnsubscribe {
            tab_id: Some("tab_abc123".to_string()),
        }
    );

    let health_sub: WsClientMessage =
        serde_json::from_value(root["hostHealthSubscribe"].clone()).expect("hostHealthSubscribe");
    assert_eq!(
        health_sub,
        WsClientMessage::HostHealthSubscribe { enabled: true }
    );

    let app_hello: WsClientMessage =
        serde_json::from_value(root["appHello"].clone()).expect("appHello");
    assert_eq!(
        app_hello,
        WsClientMessage::AppHello {
            reporter: Some(AppHelloReporter {
                enabled: true,
                app_version: Some("0.3.1".to_string()),
                device: Some("Pixel 9".to_string()),
                commands: vec!["state".to_string(), "logs".to_string()],
                control_enabled: true,
                control_commands: vec!["tap".to_string(), "type".to_string()],
                recording_enabled: false,
            }),
        }
    );

    let app_state_ok: WsClientMessage =
        serde_json::from_value(root["appStateResponse"].clone()).expect("appStateResponse");
    assert_eq!(
        app_state_ok,
        WsClientMessage::AppStateResponse {
            request_id: "req_1234abcd".to_string(),
            ok: true,
            result: Some(json!({ "ready": true })),
            error: None,
            code: None,
        }
    );

    let app_state_err: WsClientMessage =
        serde_json::from_value(root["appStateResponseError"].clone())
            .expect("appStateResponseError");
    assert_eq!(
        app_state_err,
        WsClientMessage::AppStateResponse {
            request_id: "req_1234abcd".to_string(),
            ok: false,
            result: None,
            error: Some("Control disabled".to_string()),
            code: Some("control_disabled".to_string()),
        }
    );

    let ws_send_stdin: WsClientMessage =
        serde_json::from_value(root["wsSendStdin"].clone()).expect("wsSendStdin");
    assert_eq!(
        ws_send_stdin,
        WsClientMessage::SendStdin {
            tab_id: "tab_abc123".to_string(),
            data: Some("yes\n".to_string()),
            eof: false,
        }
    );

    let create_rem: CreateReminderRequest =
        serde_json::from_value(root["createReminder"].clone()).expect("createReminder");
    assert_eq!(create_rem.title, "Summer camp pickup");
    assert_eq!(create_rem.source_tab_id.as_deref(), Some("tab_abc123"));
    assert_eq!(create_rem.duration_minutes, Some(30));
    assert_eq!(create_rem.schedule, Some(sample_camp_schedule()));

    let update_rem: UpdateReminderRequest =
        serde_json::from_value(root["updateReminder"].clone()).expect("updateReminder");
    assert_eq!(update_rem.title.as_deref(), Some("Updated pickup"));
    assert_eq!(
        update_rem.location,
        PatchOption::Value("South Entrance".to_string())
    );
    assert_eq!(update_rem.schedule, PatchOption::Absent);
    assert_eq!(update_rem.actor_tab_id.as_deref(), Some("tab_abc123"));

    let update_rem_nulls: UpdateReminderRequest =
        serde_json::from_value(root["updateReminderClearNulls"].clone())
            .expect("updateReminderClearNulls");
    assert_eq!(update_rem_nulls.location, PatchOption::Null);
    assert_eq!(update_rem_nulls.duration_minutes, PatchOption::Null);
    assert_eq!(update_rem_nulls.schedule, PatchOption::Null);

    let ack_rem: AckReminderRequest =
        serde_json::from_value(root["ackReminder"].clone()).expect("ackReminder");
    assert_eq!(ack_rem.action, ReminderAckAction::Snooze);
    assert_eq!(ack_rem.snooze_minutes, Some(15));

    let attach_art: AttachReminderHtmlArtifactRequest =
        serde_json::from_value(root["attachReminderHtmlArtifact"].clone())
            .expect("attachReminderHtmlArtifact");
    assert_eq!(attach_art.tab_id.as_deref(), Some("tab_abc123"));
    assert_eq!(
        attach_art.artifact_id.as_deref(),
        Some("art_0123456789abcdef")
    );

    let check_conf: CheckConflictsRequest =
        serde_json::from_value(root["checkConflicts"].clone()).expect("checkConflicts");
    assert_eq!(check_conf.schedule, sample_camp_schedule());
    assert_eq!(check_conf.duration_minutes, Some(30));
    assert_eq!(check_conf.buffer_minutes, Some(15));

    let attach_notes: AttachTabNotesRequest =
        serde_json::from_value(root["attachTabNotes"].clone()).expect("attachTabNotes");
    assert_eq!(
        attach_notes.note_ids,
        vec!["note_0123456789abcdef".to_string()]
    );

    let ack_handoff: AckReminderHandoffRequest =
        serde_json::from_value(root["ackReminderHandoff"].clone()).expect("ackReminderHandoff");
    assert_eq!(ack_handoff.updated_at, Some(1_781_500_000_000));
    assert!(!ack_handoff.deleted);

    let phone_notes_resp: WsClientMessage =
        serde_json::from_value(root["phoneNotesResponse"].clone()).expect("phoneNotesResponse");
    assert_eq!(
        phone_notes_resp,
        WsClientMessage::PhoneNotesResponse {
            request_id: "nreq_1234abcd".to_string(),
            reminders: vec![ReminderNote {
                id: "note_0123456789abcdef".to_string(),
                title: "Groceries".to_string(),
                body: "- Milk".to_string(),
                status: NoteStatus::Active,
                pinned: false,
                tags: Vec::new(),
                location: None,
                duration_minutes: None,
                metadata: std::collections::BTreeMap::new(),
                media: Vec::new(),
                schedule: None,
                alert: AlertConfig::default(),
                snoozed_until_ms: None,
                last_triggered_at_ms: None,
                last_dismissed_at_ms: None,
                occurrence_count: 0,
                next_trigger_at_ms: None,
                schedule_summary: None,
                locked_by_tab_id: None,
                source_tab_id: None,
                source_message_id: None,
                created_at: 1_700_000_010_000,
                updated_at: 1_700_000_020_000,
            }],
        }
    );
}

#[test]
fn skills_field_omitted_when_empty_and_defaults_on_legacy_json() {
    let mut msg = sample_user_message();
    msg.skills.clear();
    let val = serde_json::to_value(&msg).expect("serialize message without skills");
    assert!(val.get("skills").is_none(), "empty skills must be omitted");

    let legacy_msg: ChatMessage = serde_json::from_value(val).expect("deserialize legacy msg");
    assert!(legacy_msg.skills.is_empty());

    let mut queued = sample_queued_message();
    queued.skills.clear();
    let qval = serde_json::to_value(&queued).expect("serialize queued without skills");
    assert!(
        qval.get("skills").is_none(),
        "empty queued skills must be omitted"
    );

    let legacy_q: QueuedMessage = serde_json::from_value(qval).expect("deserialize legacy queued");
    assert!(legacy_q.skills.is_empty());
}

#[test]
fn usage_and_session_baseline_handle_legacy_json_and_omit_none_new_fields() {
    let legacy_baseline: SessionUsageBaseline = serde_json::from_value(json!({
        "sessionId": "sess-old",
        "inputTokens": 1000,
        "outputTokens": 200,
        "thinkingTokens": null,
        "valid": true
    }))
    .expect("deserialize legacy SessionUsageBaseline");
    assert_eq!(legacy_baseline.session_id, "sess-old");
    assert_eq!(legacy_baseline.cached_input_tokens, None);
    assert_eq!(legacy_baseline.cost_usd_nanos, None);
    assert_eq!(legacy_baseline.duration_api_ms, None);
    let serialized_baseline = serde_json::to_value(&legacy_baseline).expect("serialize baseline");
    assert!(serialized_baseline.get("cachedInputTokens").is_none());
    assert!(serialized_baseline.get("costUsdNanos").is_none());
    assert!(serialized_baseline.get("durationApiMs").is_none());

    let legacy_usage: UsageStats = serde_json::from_value(json!({
        "inputTokens": 12,
        "outputTokens": 34,
        "costUsd": 0.01,
        "durationMs": 500
    }))
    .expect("deserialize legacy UsageStats");
    assert_eq!(legacy_usage.cached_input_tokens, None);
    assert_eq!(legacy_usage.session_cost_usd, None);
    let serialized_usage = serde_json::to_value(&legacy_usage).expect("serialize usage");
    assert!(serialized_usage.get("cachedInputTokens").is_none());
    assert!(serialized_usage.get("sessionCostUsd").is_none());
}

#[test]
fn closed_wire_enums_round_trip_and_reject_unknown_values() {
    fn check<T>(cases: &[(T, &str)])
    where
        T: Copy
            + Eq
            + std::fmt::Debug
            + std::fmt::Display
            + std::str::FromStr
            + Serialize
            + DeserializeOwned,
        T::Err: std::fmt::Debug,
    {
        for &(variant, wire) in cases {
            assert_eq!(variant.to_string(), wire);
            assert_eq!(wire.parse::<T>().expect("parse valid wire value"), variant);
            let encoded = serde_json::to_value(variant).expect("serialize enum");
            assert_eq!(encoded, Value::String(wire.to_string()));
            let decoded: T = serde_json::from_value(encoded).expect("deserialize enum");
            assert_eq!(decoded, variant);
        }
        assert!("bogus_value".parse::<T>().is_err());
        assert!(serde_json::from_value::<T>(json!("bogus_value")).is_err());
        assert!(serde_json::from_value::<T>(json!(123)).is_err());
    }

    check(&[
        (TabStatus::Idle, "idle"),
        (TabStatus::Working, "working"),
        (TabStatus::Blocked, "blocked"),
        (TabStatus::Done, "done"),
        (TabStatus::Error, "error"),
    ]);
    check(&[
        (MessageRole::User, "user"),
        (MessageRole::Assistant, "assistant"),
    ]);
    check(&[
        (MessageStatus::Streaming, "streaming"),
        (MessageStatus::Complete, "complete"),
        (MessageStatus::Error, "error"),
        (MessageStatus::Interrupted, "interrupted"),
    ]);
    check(&[
        (ToolCallStatus::Running, "running"),
        (ToolCallStatus::Done, "done"),
        (ToolCallStatus::Error, "error"),
        (ToolCallStatus::Denied, "denied"),
        (ToolCallStatus::Stopped, "stopped"),
    ]);
    check(&[
        (PermissionMode::FullAccess, "full-access"),
        (PermissionMode::AcceptEdits, "accept-edits"),
        (PermissionMode::Plan, "plan"),
        (PermissionMode::Default, "default"),
    ]);
    check(&[(ShellMode::Command, "command"), (ShellMode::Pty, "pty")]);
    check(&[
        (TabSyncMode::UpToDate, "up_to_date"),
        (TabSyncMode::Delta, "delta"),
        (TabSyncMode::Reset, "reset"),
    ]);
    check(&[
        (MessageSegmentType::Text, "text"),
        (MessageSegmentType::Tool, "tool"),
    ]);
    check(&[
        (WhenBusy::Defer, "defer"),
        (WhenBusy::Reject, "reject"),
        (WhenBusy::Force, "force"),
    ]);
    check(&[
        (NoteStatus::Active, "active"),
        (NoteStatus::Completed, "completed"),
        (NoteStatus::Archived, "archived"),
    ]);
    check(&[
        (AlertType::Notification, "notification"),
        (AlertType::Alarm, "alarm"),
    ]);
    check(&[
        (Weekday::Mon, "mon"),
        (Weekday::Tue, "tue"),
        (Weekday::Wed, "wed"),
        (Weekday::Thu, "thu"),
        (Weekday::Fri, "fri"),
        (Weekday::Sat, "sat"),
        (Weekday::Sun, "sun"),
    ]);
}

#[test]
fn open_wire_types_preserve_unknown_and_custom_values_across_versions() {
    let custom_agent = AgentKind::from("gemini");
    assert!(!custom_agent.is_shell());
    assert!(AgentKind::shell().is_shell());
    assert_eq!(
        serde_json::from_value::<AgentKind>(serde_json::to_value(&custom_agent).unwrap()).unwrap(),
        custom_agent
    );

    let unknown_phase: DaemonUpdatePhase =
        serde_json::from_value(json!("future_phase")).expect("unknown phase");
    assert_eq!(
        unknown_phase,
        DaemonUpdatePhase::Unknown("future_phase".to_string())
    );
    assert_eq!(unknown_phase.as_str(), "future_phase");
    assert_eq!(
        serde_json::to_value(&unknown_phase).unwrap(),
        json!("future_phase")
    );

    // Cross-version self-update tolerance: an older/newer daemon may emit an unrecognized
    // `state` or `whenBusy` value in `DaemonUpdateStatus`.
    let cross_version_status: DaemonUpdateStatus = serde_json::from_value(json!({
        "state": "staging_next",
        "currentBuildHash": "abc123",
        "whenBusy": "future_policy",
        "updatedAt": 42
    }))
    .expect("cross-version DaemonUpdateStatus must deserialize");
    assert_eq!(
        cross_version_status.state,
        DaemonUpdatePhase::Unknown("staging_next".to_string())
    );
    assert_eq!(cross_version_status.when_busy, None);
    assert_eq!(cross_version_status.current_build_hash, "abc123");
    assert_eq!(cross_version_status.updated_at, 42);

    // Older daemons omit `AvailableAgentInfo.label`; it defaults to empty string.
    let legacy_agent: AvailableAgentInfo = serde_json::from_value(json!({
        "type": "claude",
        "name": "Claude Code",
        "description": "Claude CLI",
        "binary": "claude",
        "available": true
    }))
    .expect("legacy AvailableAgentInfo without label");
    assert_eq!(legacy_agent.agent_type, AgentKind::claude());
    assert_eq!(legacy_agent.label, "");
}

#[test]
fn request_dto_enum_fields_trim_blanks_and_reject_invalid_values() {
    let trimmed_create: CreateTabRequest = serde_json::from_value(json!({
        "agent": "claude",
        "permissionMode": "  plan  ",
        "shellMode": "   "
    }))
    .expect("trimmed CreateTabRequest");
    assert_eq!(trimmed_create.permission_mode, Some(PermissionMode::Plan));
    assert_eq!(trimmed_create.shell_mode, None);

    assert!(serde_json::from_value::<CreateTabRequest>(json!({
        "permissionMode": "bogus"
    }))
    .is_err());
    assert!(serde_json::from_value::<CreateTabRequest>(json!({
        "permissionMode": { "bad": true }
    }))
    .is_err());
    assert!(serde_json::from_value::<CreateTabRequest>(json!({
        "shellMode": "invalid"
    }))
    .is_err());

    let trimmed_update: UpdateTabRequest = serde_json::from_value(json!({
        "permissionMode": "",
        "status": "  done "
    }))
    .expect("trimmed UpdateTabRequest");
    assert_eq!(trimmed_update.permission_mode, None);
    assert_eq!(trimmed_update.status, Some(TabStatus::Done));
    assert!(serde_json::from_value::<UpdateTabRequest>(json!({
        "status": "unknown_status"
    }))
    .is_err());

    let trimmed_send: SendMessageRequest = serde_json::from_value(json!({
        "text": "hi",
        "overridePermissionMode": "  "
    }))
    .expect("blank overridePermissionMode");
    assert_eq!(trimmed_send.override_permission_mode, None);
    assert!(serde_json::from_value::<SendMessageRequest>(json!({
        "text": "hi",
        "overridePermissionMode": "invalid"
    }))
    .is_err());

    let trimmed_interrupt: InterruptTabRequest = serde_json::from_value(json!({
        "overridePermissionMode": " accept-edits "
    }))
    .expect("trimmed InterruptTabRequest");
    assert_eq!(
        trimmed_interrupt.override_permission_mode,
        Some(PermissionMode::AcceptEdits)
    );
    assert!(serde_json::from_value::<InterruptTabRequest>(json!({
        "overridePermissionMode": "invalid"
    }))
    .is_err());

    let trimmed_update_req: DaemonUpdateRequest = serde_json::from_value(json!({
        "whenBusy": "  "
    }))
    .expect("blank whenBusy");
    assert_eq!(trimmed_update_req.when_busy, None);
    assert!(serde_json::from_value::<DaemonUpdateRequest>(json!({
        "whenBusy": "invalid"
    }))
    .is_err());
    assert!(serde_json::from_value::<DaemonRollbackRequest>(json!({
        "whenBusy": "invalid"
    }))
    .is_err());
}

#[test]
fn persisted_tab_and_message_defaults_remain_compatible() {
    let minimal_tab: TabRecord = serde_json::from_value(json!({
        "id": "tab_min",
        "title": "Tab",
        "cwd": "/tmp"
    }))
    .expect("minimal persisted TabRecord");
    assert_eq!(minimal_tab.agent, AgentKind::from(""));
    assert_eq!(minimal_tab.permission_mode, PermissionMode::FullAccess);
    assert_eq!(minimal_tab.status, TabStatus::Idle);
    assert_eq!(minimal_tab.shell_mode, None);

    let minimal_msg: ChatMessage = serde_json::from_value(json!({
        "id": "msg_min",
        "tabId": "tab_min"
    }))
    .expect("minimal persisted ChatMessage");
    assert_eq!(minimal_msg.role, MessageRole::Assistant);
    assert_eq!(minimal_msg.status, MessageStatus::Complete);
    assert_eq!(minimal_msg.permission_mode, None);

    let minimal_tool: ToolCallItem = serde_json::from_value(json!({
        "id": "tool_min",
        "name": "Bash"
    }))
    .expect("minimal persisted ToolCallItem");
    assert_eq!(minimal_tool.status, ToolCallStatus::Running);
}
