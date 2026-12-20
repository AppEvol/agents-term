#![allow(clippy::too_many_lines)]

mod common;

use common::daemon::TestDaemon;
use common::ws::{read_ws_event_of_type, TestWsClient};
use common::{bin_path, make_temp_dir, write_exec};
use serde_json::{json, Value};
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::process::Command;
use std::thread;
use std::time::{Duration, Instant};

fn fake_png(fill: u8, len: usize) -> Vec<u8> {
    let mut bytes = b"\x89PNG\r\n\x1a\n".to_vec();
    bytes.resize(len.max(bytes.len()), fill);
    bytes
}

fn camp_schedule_json() -> Value {
    json!({
        "timezone": "America/Denver",
        "startDate": "2026-06-15",
        "endDate": "2026-08-14",
        "excludeDates": ["2026-07-04"],
        "rules": [
            { "type": "weekly", "interval": 1, "days": ["tue", "thu"], "times": ["15:00"] },
            { "type": "weekly", "interval": 1, "days": ["fri"], "times": ["17:00"] }
        ]
    })
}

fn run_reminder_cli(
    home: &Path,
    extra_env: &[(&str, &str)],
    args: &[&str],
) -> (bool, String, String) {
    let mut cmd = Command::new(bin_path());
    cmd.arg("reminder")
        .args(args)
        .env("HOME", home)
        .env_remove("AGENTSTERM_HOME")
        .env_remove("AGENTSTERM_TAB_ID")
        .env_remove("AGENTSTERM_MESSAGE_ID");
    for (k, v) in extra_env {
        cmd.env(k, v);
    }
    let out = cmd.output().expect("run reminder cli");
    (
        out.status.success(),
        String::from_utf8_lossy(&out.stdout).into_owned(),
        String::from_utf8_lossy(&out.stderr).into_owned(),
    )
}

fn wait_for_tab_idle(daemon: &TestDaemon, tab_id: &str) -> Value {
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let status = resp["tab"]["status"].as_str().unwrap_or("");
        if status == "idle" || status == "done" || status == "error" {
            return resp;
        }
        thread::sleep(Duration::from_millis(40));
    }
    panic!("Timed out waiting for tab {tab_id} to become idle");
}

#[test]
fn reminders_strict_lock_lifecycle_ws_broadcasts_and_tab_revive() {
    let home = make_temp_dir("agentsterm-rs-rem-lifecycle");
    let daemon = TestDaemon::start(&home, None);

    // 1. /api/info advertises reminders capabilities and system prompt references reminders.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["reminders"]["maxNotes"].as_u64(), Some(1000));
    assert_eq!(info["reminders"]["maxMediaPerNote"].as_u64(), Some(16));
    assert_eq!(
        info["reminders"]["maxImageBytes"].as_u64(),
        Some(8 * 1024 * 1024)
    );
    assert_eq!(
        info["reminders"]["maxHtmlBytes"].as_u64(),
        Some(2 * 1024 * 1024)
    );
    assert!(
        info["defaultSystemPrompt"]
            .as_str()
            .unwrap_or("")
            .contains("agentsterm-daemon reminder"),
        "defaultSystemPrompt missing reminder hint: {}",
        info["defaultSystemPrompt"]
    );

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snap = read_ws_event_of_type(&mut ws, "snapshot");
    assert_eq!(snap["reminders"], json!([]));

    let tab_a = daemon.create_tab("claude", &home);
    let _ = read_ws_event_of_type(&mut ws, "tab_created");
    let tab_b = daemon.create_tab("claude", &home);
    let _ = read_ws_event_of_type(&mut ws, "tab_created");
    let shell_tab = daemon.create_tab("shell", &home);
    let _ = read_ws_event_of_type(&mut ws, "tab_created");

    // 2. Create unlocked note (no sourceTabId).
    let (st, created_free) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Packing list",
            "body": "Sunscreen and water bottle",
            "tags": ["travel", "kids"],
            "pinned": true
        })),
    );
    assert_eq!(st, 200, "{created_free}");
    let free_id = created_free["reminder"]["id"].as_str().unwrap().to_string();
    assert!(created_free["reminder"]["lockedByTabId"].is_null());
    let ev = read_ws_event_of_type(&mut ws, "reminder_created");
    assert_eq!(ev["reminder"]["id"].as_str(), Some(free_id.as_str()));

    // 3. Creating from a shell tab does NOT lock or attach it.
    let (st, created_shell) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Shell note",
            "sourceTabId": shell_tab
        })),
    );
    assert_eq!(st, 200, "{created_shell}");
    assert!(created_shell["reminder"]["lockedByTabId"].is_null());
    let _ = read_ws_event_of_type(&mut ws, "reminder_created");

    // 4. Creating from an open agent tab auto-attaches & locks to tab_a, broadcasting BOTH
    //    reminder_created AND tab_updated.
    let (st, created_locked) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Camp pickup",
            "body": "North Entrance",
            "sourceTabId": tab_a,
            "schedule": camp_schedule_json(),
            "alert": { "alertType": "alarm", "snoozeMinutes": 10 }
        })),
    );
    assert_eq!(st, 200, "{created_locked}");
    let locked_id = created_locked["reminder"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    assert_eq!(
        created_locked["reminder"]["lockedByTabId"].as_str(),
        Some(tab_a.as_str())
    );
    let ev_created = read_ws_event_of_type(&mut ws, "reminder_created");
    assert_eq!(
        ev_created["reminder"]["id"].as_str(),
        Some(locked_id.as_str())
    );
    let ev_tab = read_ws_event_of_type(&mut ws, "tab_updated");
    assert_eq!(ev_tab["tab"]["id"].as_str(), Some(tab_a.as_str()));
    assert_eq!(ev_tab["tab"]["attachedNoteIds"], json!([locked_id]));

    // 5. Strict lock enforcement:
    //    - Agent tab_b cannot edit unlocked note -> 409 note_not_attached
    let (st, err) = daemon.api(
        "PATCH",
        &format!("/api/reminders/{free_id}"),
        Some(json!({ "title": "Hijacked", "actorTabId": tab_b })),
    );
    assert_eq!(st, 409, "{err}");
    assert_eq!(err["code"].as_str(), Some("note_not_attached"));

    //    - Agent tab_b cannot edit note locked by tab_a -> 409 note_locked
    let (st, err) = daemon.api(
        "PATCH",
        &format!("/api/reminders/{locked_id}"),
        Some(json!({ "title": "Hijacked", "actorTabId": tab_b })),
    );
    assert_eq!(st, 409, "{err}");
    assert_eq!(err["code"].as_str(), Some("note_locked"));

    //    - Human/phone UI (no actorTabId) cannot edit note locked by tab_a -> 409 note_locked
    let (st, err) = daemon.api(
        "PATCH",
        &format!("/api/reminders/{locked_id}"),
        Some(json!({ "title": "Phone edit while locked" })),
    );
    assert_eq!(st, 409, "{err}");
    assert_eq!(err["code"].as_str(), Some("note_locked"));

    //    - Owning agent tab_a CAN edit its locked note -> 200 + reminder_updated
    let (st, patched) = daemon.api(
        "PATCH",
        &format!("/api/reminders/{locked_id}"),
        Some(json!({ "body": "North Entrance — Gate B", "actorTabId": tab_a })),
    );
    assert_eq!(st, 200, "{patched}");
    assert_eq!(
        patched["reminder"]["body"].as_str(),
        Some("North Entrance — Gate B")
    );
    let ev_upd = read_ws_event_of_type(&mut ws, "reminder_updated");
    assert_eq!(ev_upd["reminder"]["id"].as_str(), Some(locked_id.as_str()));

    //    - Ack (snooze) is ALWAYS allowed even while locked!
    let (st, acked) = daemon.api(
        "POST",
        &format!("/api/reminders/{locked_id}/ack"),
        Some(json!({ "action": "snooze", "snoozeMinutes": 5 })),
    );
    assert_eq!(st, 200, "{acked}");
    assert!(acked["reminder"]["snoozedUntilMs"].as_i64().is_some());
    let _ = read_ws_event_of_type(&mut ws, "reminder_updated");

    // 6. POST /api/tabs/{id}/notes:
    //    - Shell tab rejected with 400
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_tab}/notes"),
        Some(json!({ "noteIds": [free_id] })),
    );
    assert_eq!(st, 400);

    //    - Atomic all-or-nothing: [free_id, locked_id] on tab_b fails 409 note_locked and leaves
    //      free_id UNLOCKED!
    let (st, err) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_b}/notes"),
        Some(json!({ "noteIds": [free_id, locked_id] })),
    );
    assert_eq!(st, 409, "{err}");
    assert_eq!(err["code"].as_str(), Some("note_locked"));
    let (st, check_free) = daemon.api("GET", &format!("/api/reminders/{free_id}"), None);
    assert_eq!(st, 200);
    assert!(check_free["reminder"]["lockedByTabId"].is_null());

    //    - Attach free_id to tab_b succeeds
    let (st, attached) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_b}/notes"),
        Some(json!({ "noteIds": [free_id] })),
    );
    assert_eq!(st, 200, "{attached}");
    assert_eq!(attached["tab"]["attachedNoteIds"], json!([free_id]));
    assert_eq!(
        attached["reminders"][0]["lockedByTabId"].as_str(),
        Some(tab_b.as_str())
    );
    let _ = read_ws_event_of_type(&mut ws, "tab_updated");
    let _ = read_ws_event_of_type(&mut ws, "reminder_updated");

    //    - Detach free_id from tab_b unlocks it
    let (st, detached) = daemon.api(
        "DELETE",
        &format!("/api/tabs/{tab_b}/notes/{free_id}"),
        None,
    );
    assert_eq!(st, 200, "{detached}");
    assert!(detached["tab"]
        .get("attachedNoteIds")
        .is_none_or(|v| v == &json!([])));
    assert!(detached["reminders"][0]["lockedByTabId"].is_null());
    let _ = read_ws_event_of_type(&mut ws, "tab_updated");
    let _ = read_ws_event_of_type(&mut ws, "reminder_updated");

    // 7. Closing tab_a releases locked_id automatically and reviving tab_a strips attachedNoteIds.
    let (st, deleted_tab) = daemon.api("DELETE", &format!("/api/tabs/{tab_a}"), None);
    assert_eq!(st, 200, "{deleted_tab}");
    let _ = read_ws_event_of_type(&mut ws, "tab_deleted");
    let ev_rel = read_ws_event_of_type(&mut ws, "reminder_updated");
    assert_eq!(ev_rel["reminder"]["id"].as_str(), Some(locked_id.as_str()));
    assert!(ev_rel["reminder"]["lockedByTabId"].is_null());

    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_a}/revive"), None);
    assert_eq!(st, 200, "{revived}");
    assert!(revived["tab"]
        .get("attachedNoteIds")
        .is_none_or(|v| v == &json!([])));
    let (st, check_locked) = daemon.api("GET", &format!("/api/reminders/{locked_id}"), None);
    assert_eq!(st, 200);
    assert!(check_locked["reminder"]["lockedByTabId"].is_null());

    // 8. Query filters on GET /api/reminders
    let (st, q_res) = daemon.api("GET", "/api/reminders?scheduledOnly=true", None);
    assert_eq!(st, 200);
    assert_eq!(q_res["reminders"].as_array().unwrap().len(), 1);
    assert_eq!(
        q_res["reminders"][0]["id"].as_str(),
        Some(locked_id.as_str())
    );

    let (st, q_notes) = daemon.api("GET", "/api/reminders?notesOnly=true&tag=travel", None);
    assert_eq!(st, 200);
    assert_eq!(q_notes["reminders"].as_array().unwrap().len(), 1);
    assert_eq!(
        q_notes["reminders"][0]["id"].as_str(),
        Some(free_id.as_str())
    );

    // 9. Deleting a locked note also detaches it from its owning tab.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_b}/notes"),
        Some(json!({ "noteIds": [free_id] })),
    );
    assert_eq!(st, 200);
    let _ = read_ws_event_of_type(&mut ws, "tab_updated");
    let _ = read_ws_event_of_type(&mut ws, "reminder_updated");

    let (st, del_resp) = daemon.api(
        "DELETE",
        &format!("/api/reminders/{free_id}?actorTabId={tab_b}"),
        None,
    );
    assert_eq!(st, 200, "{del_resp}");
    assert_eq!(del_resp["deletedId"].as_str(), Some(free_id.as_str()));
    let ev_del = read_ws_event_of_type(&mut ws, "reminder_deleted");
    assert_eq!(ev_del["reminderId"].as_str(), Some(free_id.as_str()));
    let ev_tab_after = read_ws_event_of_type(&mut ws, "tab_updated");
    assert_eq!(ev_tab_after["tab"]["id"].as_str(), Some(tab_b.as_str()));
    assert!(ev_tab_after["tab"]
        .get("attachedNoteIds")
        .is_none_or(|v| v == &json!([])));
}

#[test]
fn multi_note_fork_on_post_tabs_and_ten_tab_limit_rollback() {
    let home = make_temp_dir("agentsterm-rs-rem-fork");
    let daemon = TestDaemon::start(&home, None);

    let (_, r1) = daemon.api("POST", "/api/reminders", Some(json!({ "title": "Note 1" })));
    let (_, r2) = daemon.api("POST", "/api/reminders", Some(json!({ "title": "Note 2" })));
    let (_, r3) = daemon.api("POST", "/api/reminders", Some(json!({ "title": "Note 3" })));
    let n1 = r1["reminder"]["id"].as_str().unwrap().to_string();
    let n2 = r2["reminder"]["id"].as_str().unwrap().to_string();
    let n3 = r3["reminder"]["id"].as_str().unwrap().to_string();

    // Shell tab with attachedNoteIds is rejected with 400.
    let (st, _) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "cwd": home.to_string_lossy(),
            "attachedNoteIds": [n1]
        })),
    );
    assert_eq!(st, 400);

    // Multi-note fork succeeds atomically and locks both notes.
    let (st, forked) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "attachedNoteIds": [n1, n2]
        })),
    );
    assert_eq!(st, 200, "{forked}");
    let fork_tab_id = forked["tab"]["id"].as_str().unwrap().to_string();
    assert_eq!(forked["tab"]["attachedNoteIds"], json!([n1, n2]));

    // Trying to fork with [n3, n1] fails with 409 note_locked and leaves n3 unlocked!
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "attachedNoteIds": [n3, n1]
        })),
    );
    assert_eq!(st, 409, "{err}");
    assert_eq!(err["code"].as_str(), Some("note_locked"));
    let (_, check_n3) = daemon.api("GET", &format!("/api/reminders/{n3}"), None);
    assert!(check_n3["reminder"]["lockedByTabId"].is_null());

    // Fill up to 10 open tabs total (currently 1 open), then verify 11th tab with attachedNoteIds
    // fails 409 and leaves n3 unlocked.
    for _ in 0..9 {
        let _ = daemon.create_tab("claude", &home);
    }
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "attachedNoteIds": [n3]
        })),
    );
    assert_eq!(st, 409, "{err}");
    let (_, check_n3) = daemon.api("GET", &format!("/api/reminders/{n3}"), None);
    assert!(check_n3["reminder"]["lockedByTabId"].is_null());

    // Deleting fork_tab_id releases both n1 and n2.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{fork_tab_id}"), None);
    assert_eq!(st, 200);
    let (_, check_n1) = daemon.api("GET", &format!("/api/reminders/{n1}"), None);
    let (_, check_n2) = daemon.api("GET", &format!("/api/reminders/{n2}"), None);
    assert!(check_n1["reminder"]["lockedByTabId"].is_null());
    assert!(check_n2["reminder"]["lockedByTabId"].is_null());
}

#[test]
fn reminder_conflicts_upcoming_and_oneshot_ack_completion() {
    let home = make_temp_dir("agentsterm-rs-rem-conflicts");
    let daemon = TestDaemon::start(&home, None);

    // Create a scheduled reminder on 2026-07-07 (Tuesday) 15:00 America/Denver (30 min).
    let (st, created) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Summer camp pickup",
            "durationMinutes": 30,
            "schedule": camp_schedule_json(),
            "alert": { "alertType": "alarm" }
        })),
    );
    assert_eq!(st, 200, "{created}");
    let camp_id = created["reminder"]["id"].as_str().unwrap().to_string();

    // Check conflicts with overlapping Tuesday 15:15 schedule.
    let overlapping = json!({
        "timezone": "America/Denver",
        "rules": [{ "type": "once", "date": "2026-07-07", "time": "15:15" }]
    });
    let (st, conf) = daemon.api(
        "POST",
        "/api/reminders/conflicts",
        Some(json!({
            "schedule": overlapping,
            "durationMinutes": 30,
            "fromMs": 1_780_000_000_000_i64,
            "days": 90
        })),
    );
    assert_eq!(st, 200, "{conf}");
    let conflicts = conf["conflicts"].as_array().unwrap();
    assert_eq!(conflicts.len(), 1, "{conf}");
    assert_eq!(conflicts[0]["kind"].as_str(), Some("overlap"));
    assert_eq!(conflicts[0]["otherNoteId"].as_str(), Some(camp_id.as_str()));

    // Upcoming window over Jun 15 - Jun 21, 2026 UTC covers Tue 15:00, Thu 15:00, Fri 17:00 MDT.
    let from_ms = 1_781_481_600_000_i64; // 2026-06-15T00:00:00Z
    let to_ms = 1_782_086_400_000_i64; // 2026-06-22T00:00:00Z
    let (st, up) = daemon.api(
        "GET",
        &format!("/api/reminders/upcoming?from={from_ms}&to={to_ms}"),
        None,
    );
    assert_eq!(st, 200, "{up}");
    assert_eq!(up["occurrences"].as_array().unwrap().len(), 3, "{up}");

    // Strict conflict check on create rejects overlapping reminder with 409 schedule_conflict.
    let future_ts = jiff::Timestamp::now()
        .checked_add(jiff::SignedDuration::from_secs(30 * 24 * 60 * 60))
        .unwrap();
    let future_date = jiff::tz::TimeZone::UTC
        .to_datetime(future_ts)
        .date()
        .to_string();
    let (st, one_shot_existing) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Dentist",
            "durationMinutes": 60,
            "schedule": {
                "timezone": "UTC",
                "rules": [{ "type": "once", "date": future_date, "time": "10:00" }]
            }
        })),
    );
    assert_eq!(st, 200, "{one_shot_existing}");
    let dentist_id = one_shot_existing["reminder"]["id"]
        .as_str()
        .unwrap()
        .to_string();

    let (st, strict_err) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Overlapping call",
            "durationMinutes": 30,
            "strictConflicts": true,
            "schedule": {
                "timezone": "UTC",
                "rules": [{ "type": "once", "date": future_date, "time": "10:30" }]
            }
        })),
    );
    assert_eq!(st, 409, "{strict_err}");
    assert_eq!(strict_err["code"].as_str(), Some("schedule_conflict"));

    // Dismissing a one-shot reminder marks it completed.
    let (st, dismissed) = daemon.api(
        "POST",
        &format!("/api/reminders/{dentist_id}/ack"),
        Some(json!({ "action": "dismiss" })),
    );
    assert_eq!(st, 200, "{dismissed}");
    assert_eq!(dismissed["reminder"]["status"].as_str(), Some("completed"));
}

#[test]
fn reminder_media_upload_copy_isolation_after_tab_delete_and_security_headers() {
    let home = make_temp_dir("agentsterm-rs-rem-media");
    let daemon = TestDaemon::start(&home, None);

    let tab_id = daemon.create_tab("claude", &home);
    let html =
        "<!DOCTYPE html><html><head><title>Camp Map</title></head><body><h1>Map</h1></body></html>";
    let (st, art_resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": html })),
    );
    assert_eq!(st, 200, "{art_resp}");
    let art_id = art_resp["artifact"]["id"].as_str().unwrap().to_string();

    // Create note from tab_id (auto-locked to tab_id).
    let (st, created) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({ "title": "Camp info", "sourceTabId": tab_id })),
    );
    assert_eq!(st, 200, "{created}");
    let note_id = created["reminder"]["id"].as_str().unwrap().to_string();

    // Upload raw PNG with X-Agentsterm-Tab-Id + X-Filename.
    let png = fake_png(0x42, 256);
    let auth = format!("Bearer {}", daemon.token);
    let (st, body_str) = daemon.raw_request(
        "POST",
        &format!("/api/reminders/{note_id}/media/image"),
        &[
            ("Authorization", auth.as_str()),
            ("Content-Type", "application/octet-stream"),
            ("X-Agentsterm-Tab-Id", tab_id.as_str()),
            ("X-Filename", "flyer.png"),
        ],
        &png,
    );
    assert_eq!(st, 200, "{body_str}");
    let img_resp: Value = serde_json::from_str(&body_str).unwrap();
    let img_id = img_resp["media"]["id"].as_str().unwrap().to_string();
    assert_eq!(img_resp["media"]["name"].as_str(), Some("flyer.png"));

    // Copy tab HTML artifact into note.
    let (st, copy_resp) = daemon.api(
        "POST",
        &format!("/api/reminders/{note_id}/media/artifact"),
        Some(json!({
            "tabId": tab_id,
            "artifactId": art_id,
            "actorTabId": tab_id
        })),
    );
    assert_eq!(st, 200, "{copy_resp}");
    let html_med_id = copy_resp["media"]["id"].as_str().unwrap().to_string();
    assert_eq!(copy_resp["media"]["title"].as_str(), Some("Camp Map"));

    // Verify private 0700 / 0600 permissions on reminders directory and files.
    let rem_dir = home.join(".agents-term").join("reminders");
    let media_dir = rem_dir.join("media");
    assert_eq!(fs::metadata(&rem_dir).unwrap().mode() & 0o777, 0o700);
    assert_eq!(fs::metadata(&media_dir).unwrap().mode() & 0o777, 0o700);
    assert_eq!(
        fs::metadata(rem_dir.join("notes.jsonl")).unwrap().mode() & 0o777,
        0o600
    );

    // Delete the source tab completely — reminder media MUST remain accessible!
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);

    let (st, head, body) = daemon.api_raw(
        "GET",
        &format!("/api/reminders/{note_id}/media/{html_med_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(
        head.contains("content-type: text/html; charset=utf-8"),
        "{head}"
    );
    assert!(
        head.contains("content-security-policy: sandbox; default-src 'none'"),
        "{head}"
    );
    assert!(head.contains("x-content-type-options: nosniff"), "{head}");
    assert_eq!(body, html.as_bytes());

    let (st, head, body) = daemon.api_raw(
        "GET",
        &format!("/api/reminders/{note_id}/media/{img_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(head.contains("content-type: image/png"), "{head}");
    assert!(head.contains("x-content-type-options: nosniff"), "{head}");
    assert_eq!(body, png);

    // Delete image media (note is now unlocked after tab close -> human delete succeeds).
    let (st, _) = daemon.api(
        "DELETE",
        &format!("/api/reminders/{note_id}/media/{img_id}"),
        None,
    );
    assert_eq!(st, 200);
    let (st, _, _) = daemon.api_raw(
        "GET",
        &format!("/api/reminders/{note_id}/media/{img_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 404);
}

#[test]
fn attached_notes_injected_into_non_shell_turn_prompt_only() {
    let home = make_temp_dir("agentsterm-rs-rem-prompt");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let args_log = home.join("claude-args.log");
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            "#!/usr/bin/env sh\n\
             case \"${{1:-}} ${{2:-}}\" in \"-p --input-format\") exit 0 ;; esac\n\
             printf '%s\\n' \"$*\" >> \"{}\"\n\
             printf '{{\"type\":\"stream_event\",\"session_id\":\"sess-note\",\"event\":{{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{{\"type\":\"text_delta\",\"text\":\"Noted.\"}}}}}}\\n'\n",
            args_log.display()
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (_, note_resp) = daemon.api(
        "POST",
        "/api/reminders",
        Some(json!({
            "title": "Project checklist",
            "body": "Verify attached notes reach the agent CLI prompt"
        })),
    );
    let note_id = note_resp["reminder"]["id"].as_str().unwrap().to_string();

    let (st, tab_resp) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "attachedNoteIds": [note_id]
        })),
    );
    assert_eq!(st, 200, "{tab_resp}");
    let tab_id = tab_resp["tab"]["id"].as_str().unwrap().to_string();

    let (st, sent) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Summarize my checklist" })),
    );
    assert_eq!(st, 200, "{sent}");
    assert_eq!(
        sent["userMessage"]["text"].as_str(),
        Some("Summarize my checklist")
    );

    let _ = wait_for_tab_idle(&daemon, &tab_id);
    let logged = fs::read_to_string(&args_log).expect("claude args log");
    assert!(
        logged.contains("<attached_notes>"),
        "missing block: {logged}"
    );
    assert!(logged.contains(&note_id), "missing note_id: {logged}");
    assert!(
        logged.contains("Project checklist"),
        "missing note title: {logged}"
    );
    assert!(
        logged.contains("Verify attached notes reach the agent CLI prompt"),
        "missing body: {logged}"
    );
}

#[test]
fn reminder_cli_subcommands_enforce_tab_locks_and_persist_across_restart() {
    let home = make_temp_dir("agentsterm-rs-rem-cli");

    // Offline subcommands work without a running daemon.
    let (ok, schema_out, err) = run_reminder_cli(&home, &[], &["schema"]);
    assert!(ok, "schema failed: {err}");
    let schema_val: Value = serde_json::from_str(&schema_out).unwrap();
    assert!(schema_val["scheduleRuleTypes"].as_array().unwrap().len() == 7);

    let (ok, help_out, _) = run_reminder_cli(&home, &[], &["--help"]);
    assert!(ok);
    assert!(help_out.contains("attach-image"));

    let daemon = TestDaemon::start(&home, None);
    let tab_a = daemon.create_tab("claude", &home);
    let tab_b = daemon.create_tab("claude", &home);

    // Create via CLI inside tab_a -> auto-locks to tab_a.
    let sched_str = camp_schedule_json().to_string();
    let (ok, out, err) = run_reminder_cli(
        &home,
        &[
            ("AGENTSTERM_TAB_ID", &tab_a),
            ("AGENTSTERM_MESSAGE_ID", "msg_1"),
        ],
        &[
            "create",
            "--title",
            "CLI Camp Reminder",
            "--body",
            "Bring lunch",
            "--tag",
            "camp",
            "--schedule",
            &sched_str,
            "--alert",
            "alarm",
            "--json",
        ],
    );
    assert!(ok, "create failed: {err}");
    let created: Value = serde_json::from_str(&out).unwrap();
    let note_id = created["reminder"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        created["reminder"]["lockedByTabId"].as_str(),
        Some(tab_a.as_str())
    );
    assert_eq!(
        created["reminder"]["sourceMessageId"].as_str(),
        Some("msg_1")
    );

    // Read commands work from tab_b (full read visibility).
    let (ok, out, err) =
        run_reminder_cli(&home, &[("AGENTSTERM_TAB_ID", &tab_b)], &["list", "--json"]);
    assert!(ok, "list failed: {err}");
    let listed: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(listed["reminders"].as_array().unwrap().len(), 1);

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &["get", &note_id, "--json"],
    );
    assert!(ok, "get failed: {err}");
    let got: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(got["reminder"]["title"].as_str(), Some("CLI Camp Reminder"));

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &["search", "lunch", "--json"],
    );
    assert!(ok, "search failed: {err}");
    let searched: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(searched["reminders"].as_array().unwrap().len(), 1);

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &[
            "upcoming",
            "--from",
            "1781481600000",
            "--to",
            "1782086400000",
            "--json",
        ],
    );
    assert!(ok, "upcoming failed: {err}");
    let up: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(up["occurrences"].as_array().unwrap().len(), 3);

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &[
            "conflicts",
            "--schedule",
            &sched_str,
            "--from",
            "1781481600000",
            "--days",
            "14",
            "--json",
        ],
    );
    assert!(ok, "conflicts failed: {err}");
    let conf: Value = serde_json::from_str(&out).unwrap();
    assert!(!conf["conflicts"].as_array().unwrap().is_empty());

    // Update from tab_b is rejected by strict lock enforcement!
    let (ok, _, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &["update", &note_id, "--title", "Hijack", "--json"],
    );
    assert!(!ok, "tab_b update should fail");
    assert!(err.contains("note_locked"), "{err}");

    // Update, attach-image, attach-artifact, snooze from owning tab_a succeed.
    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &["update", &note_id, "--title", "CLI Camp Updated", "--json"],
    );
    assert!(ok, "update failed: {err}");
    let updated: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(
        updated["reminder"]["title"].as_str(),
        Some("CLI Camp Updated")
    );

    let img_path = home.join("sample.png");
    fs::write(&img_path, fake_png(0x55, 128)).unwrap();
    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &[
            "attach-image",
            &note_id,
            "--file",
            img_path.to_str().unwrap(),
            "--json",
        ],
    );
    assert!(ok, "attach-image failed: {err}");
    let img_val: Value = serde_json::from_str(&out).unwrap();
    assert!(img_val["media"]["id"].as_str().unwrap().starts_with("med_"));

    let html_path = home.join("card.html");
    fs::write(
        &html_path,
        "<html><title>Checklist</title><body>Hi</body></html>",
    )
    .unwrap();
    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &[
            "attach-artifact",
            &note_id,
            "--html-file",
            html_path.to_str().unwrap(),
            "--json",
        ],
    );
    assert!(ok, "attach-artifact failed: {err}");
    let art_val: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(art_val["media"]["title"].as_str(), Some("Checklist"));

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_b)],
        &["snooze", &note_id, "--minutes", "5", "--json"],
    );
    assert!(ok, "snooze failed: {err}");
    let snoozed: Value = serde_json::from_str(&out).unwrap();
    assert!(snoozed["reminder"]["snoozedUntilMs"].as_i64().is_some());

    // Restart daemon and verify persistence + note survives cleanly.
    drop(daemon);
    let daemon2 = TestDaemon::start(&home, None);
    let (st, persisted) = daemon2.api("GET", &format!("/api/reminders/{note_id}"), None);
    assert_eq!(st, 200, "{persisted}");
    assert_eq!(
        persisted["reminder"]["title"].as_str(),
        Some("CLI Camp Updated")
    );
    assert_eq!(persisted["reminder"]["media"].as_array().unwrap().len(), 2);

    // Complete, archive, and delete via CLI from owning tab_a.
    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &["complete", &note_id, "--json"],
    );
    assert!(ok, "complete failed: {err}");
    let comp: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(comp["reminder"]["status"].as_str(), Some("completed"));

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &["archive", &note_id, "--json"],
    );
    assert!(ok, "archive failed: {err}");
    let arch: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(arch["reminder"]["status"].as_str(), Some("archived"));

    let (ok, out, err) = run_reminder_cli(
        &home,
        &[("AGENTSTERM_TAB_ID", &tab_a)],
        &["delete", &note_id, "--json"],
    );
    assert!(ok, "delete failed: {err}");
    let del: Value = serde_json::from_str(&out).unwrap();
    assert_eq!(del["deletedId"].as_str(), Some(note_id.as_str()));
}

#[test]
fn phone_first_checkout_handoff_ack_and_live_phone_notes_rpc() {
    let home = make_temp_dir("agentsterm-rs-rem-phone-first-a2");
    let daemon = TestDaemon::start(&home, None);

    // 1. Connect a simulated phone app WS client (sends app_hello with debug sharing OFF —
    //    live phone notes RPC must still work without debug sharing enabled).
    let mut phone_ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snap = read_ws_event_of_type(&mut phone_ws, "snapshot");
    assert_eq!(snap["reminders"], json!([]));
    phone_ws.send_text(
        &json!({
            "type": "app_hello",
            "reporter": { "enabled": false }
        })
        .to_string(),
    );

    // 2. Phone checks out a phone-owned note directly when creating an agent tab ("Agent edit").
    let phone_checked_out_note = json!({
        "id": "note_aa0000000001",
        "title": "Tax Strategy",
        "body": "Initial phone draft",
        "status": "active",
        "pinned": false,
        "tags": ["finance"],
        "metadata": {},
        "media": [],
        "alert": {
            "alertType": "notification",
            "snoozeMinutes": 10,
            "autoSilenceMinutes": 10,
            "vibrate": true,
            "leadMinutes": []
        },
        "occurrenceCount": 0,
        "createdAt": 1700000000000i64,
        "updatedAt": 1700000001000i64
    });
    let (st, created_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "title": "Agent Edit Tab",
            "attachedNoteIds": ["note_aa0000000001"],
            "attachedNotes": [phone_checked_out_note]
        })),
    );
    assert_eq!(st, 200, "{created_tab}");
    let tab_id = created_tab["tab"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        created_tab["tab"]["attachedNoteIds"],
        json!(["note_aa0000000001"])
    );
    let _ = read_ws_event_of_type(&mut phone_ws, "tab_created");
    let locked_ev = read_ws_event_of_type(&mut phone_ws, "reminder_updated");
    assert_eq!(
        locked_ev["reminder"]["lockedByTabId"].as_str(),
        Some(tab_id.as_str())
    );

    // 3. Agent edits the checked-out copy; phone receives live update immediately.
    let (st, patched) = daemon.api(
        "PATCH",
        "/api/reminders/note_aa0000000001",
        Some(json!({
            "body": "Updated by agent",
            "actorTabId": tab_id,
            "checkConflicts": false
        })),
    );
    assert_eq!(st, 200, "{patched}");
    let updated_at = patched["reminder"]["updatedAt"].as_i64().unwrap();
    let updated_ev = read_ws_event_of_type(&mut phone_ws, "reminder_updated");
    assert_eq!(
        updated_ev["reminder"]["body"].as_str(),
        Some("Updated by agent")
    );

    // 4. Live phone-RPC read: daemon queries phone for unattached notes and merges with host
    //    checked-out note (host wins for locked note).
    let phone_unattached = json!({
        "id": "note_aa0000000002",
        "title": "Vacation Flight",
        "body": "SFO -> DEN",
        "status": "active",
        "pinned": true,
        "tags": ["travel"],
        "metadata": {},
        "media": [],
        "schedule": camp_schedule_json(),
        "alert": {
            "alertType": "alarm",
            "snoozeMinutes": 10,
            "autoSilenceMinutes": 10,
            "vibrate": true,
            "leadMinutes": []
        },
        "occurrenceCount": 0,
        "createdAt": 1700000002000i64,
        "updatedAt": 1700000003000i64
    });
    let stale_phone_copy = json!({
        "id": "note_aa0000000001",
        "title": "Tax Strategy",
        "body": "Stale copy before agent edit",
        "status": "active",
        "pinned": false,
        "tags": ["finance"],
        "metadata": {},
        "media": [],
        "alert": {
            "alertType": "notification",
            "snoozeMinutes": 10,
            "autoSilenceMinutes": 10,
            "vibrate": true,
            "leadMinutes": []
        },
        "occurrenceCount": 0,
        "createdAt": 1700000000000i64,
        "updatedAt": 1700000001000i64
    });

    let responder = std::thread::spawn(move || {
        // Answer 2 RPC requests (GET /api/reminders and POST /api/reminders/conflicts).
        for _ in 0..2 {
            let req = read_ws_event_of_type(&mut phone_ws, "phone_notes_request");
            let req_id = req["requestId"].as_str().unwrap().to_string();
            phone_ws.send_text(
                &json!({
                    "type": "phone_notes_response",
                    "requestId": req_id,
                    "reminders": [phone_unattached, stale_phone_copy]
                })
                .to_string(),
            );
        }
        phone_ws
    });

    let (st, listed) = daemon.api("GET", "/api/reminders", None);
    assert_eq!(st, 200, "{listed}");
    assert_ne!(listed["phoneOffline"].as_bool(), Some(true));
    let notes_arr = listed["reminders"].as_array().unwrap();
    assert_eq!(notes_arr.len(), 2);
    // Host's actively locked copy wins over phone's stale copy.
    let tax_note = notes_arr
        .iter()
        .find(|n| n["id"].as_str() == Some("note_aa0000000001"))
        .unwrap();
    assert_eq!(tax_note["body"].as_str(), Some("Updated by agent"));
    assert!(notes_arr
        .iter()
        .any(|n| n["id"].as_str() == Some("note_aa0000000002")));

    // Conflict check sees unattached phone-only schedule over live RPC!
    let (st, conf) = daemon.api(
        "POST",
        "/api/reminders/conflicts",
        Some(json!({
            "schedule": camp_schedule_json(),
            "fromMs": 1781481600000i64,
            "days": 14
        })),
    );
    assert_eq!(st, 200, "{conf}");
    assert_ne!(conf["phoneOffline"].as_bool(), Some(true));
    assert!(!conf["conflicts"].as_array().unwrap().is_empty());

    let mut phone_ws = responder.join().unwrap();
    // Disconnect phone and verify offline fallback sets phoneOffline=true and returns host copy.
    phone_ws.send_close();
    drop(phone_ws);
    std::thread::sleep(Duration::from_millis(100));

    let (st, offline_list) = daemon.api("GET", "/api/reminders", None);
    assert_eq!(st, 200, "{offline_list}");
    assert_eq!(offline_list["phoneOffline"].as_bool(), Some(true));
    assert_eq!(offline_list["reminders"].as_array().unwrap().len(), 1);

    // 5. Detach note -> host keeps temporary unlocked copy until phone ACKs handoff, then removes it.
    let (st, detached) = daemon.api(
        "DELETE",
        &format!("/api/tabs/{tab_id}/notes/note_aa0000000001"),
        None,
    );
    assert_eq!(st, 200, "{detached}");
    // Still present on host before phone acks handoff (protects against phone offline/sleep).
    let (st, before_ack) = daemon.api("GET", "/api/reminders/note_aa0000000001", None);
    assert_eq!(st, 200, "{before_ack}");
    assert!(before_ack["reminder"]["lockedByTabId"].is_null());

    // Phone ACKs handoff with final updatedAt -> host removes its temporary copy completely!
    let (st, acked) = daemon.api(
        "POST",
        "/api/reminders/note_aa0000000001/ack-handoff",
        Some(json!({ "updatedAt": updated_at })),
    );
    assert_eq!(st, 200, "{acked}");
    let (st, after_ack) = daemon.api("GET", "/api/reminders", None);
    assert_eq!(st, 200, "{after_ack}");
    assert_eq!(after_ack["reminders"].as_array().unwrap().len(), 0);
}
