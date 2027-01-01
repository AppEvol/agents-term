use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

#[test]
fn image_attachments_are_validated_and_stored_privately_in_the_tab_folder() {
    let home = make_temp_dir("agentsterm-rs-att-upload");
    let daemon = TestDaemon::start(&home, None);

    // The app reads the limits from /api/info, and hides the attach button without them.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["attachments"]["maxBytes"].as_u64(),
        Some(500 * 1024 * 1024)
    );
    assert_eq!(info["attachments"]["maxPerMessage"].as_u64(), Some(8));
    assert_eq!(info["attachments"]["allowAnyFile"].as_bool(), Some(true));
    assert!(info["attachments"]["mimeTypes"]
        .as_array()
        .unwrap()
        .contains(&json!("image/png")));

    let tab_id = daemon.create_tab("claude", &home);
    let png = fake_png(7, 4096);
    let (st, uploaded) = daemon.upload_image(&tab_id, &png);
    assert_eq!(st, 200, "{uploaded}");
    let att = &uploaded["attachment"];
    let att_id = att["id"].as_str().unwrap();
    assert!(att_id.starts_with("att_"));
    assert_eq!(att["mimeType"].as_str(), Some("image/png"));
    assert_eq!(att["bytes"].as_u64(), Some(4096));

    // Stored under ~/.agents-term/agents_tabs/<tabId>/attachments/, readable by the owner only.
    let dir = home
        .join(".agents-term")
        .join("agents_tabs")
        .join(&tab_id)
        .join("attachments");
    let stored = dir.join(format!("{att_id}.png"));
    assert_eq!(
        att["path"].as_str(),
        Some(stored.to_string_lossy().as_ref())
    );
    assert_eq!(fs::read(&stored).unwrap(), png);
    assert_eq!(fs::metadata(&stored).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::metadata(&dir).unwrap().mode() & 0o777, 0o700);

    // The transcript downloads it back with the right type.
    let path = format!("/api/tabs/{tab_id}/attachments/{att_id}");
    let (st, head, body) = daemon.api_raw("GET", &path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    assert!(head.contains("content-type: image/png"), "{head}");
    assert_eq!(body, png);
    let (st, _, _) = daemon.api_raw("GET", &path, None, None);
    assert_eq!(st, 401, "downloads need the bearer token");
    let (st, _, _) = daemon.api_raw("GET", &path, Some("wrong"), None);
    assert_eq!(st, 401);
    for missing in ["att_00", "att_..%2F..%2Fconfig", "config.json"] {
        let (st, _, _) = daemon.api_raw(
            "GET",
            &format!("/api/tabs/{tab_id}/attachments/{missing}"),
            Some(&daemon.token),
            None,
        );
        assert_eq!(st, 404, "{missing}");
    }

    // A JPEG keeps its own type; the type is read from the bytes, not claimed by the client.
    let (st, jpeg) = daemon.upload_image(&tab_id, b"\xff\xd8\xff\xe0JFIF-ish");
    assert_eq!(st, 200);
    assert_eq!(jpeg["attachment"]["mimeType"].as_str(), Some("image/jpeg"));
    assert!(jpeg["attachment"]["name"]
        .as_str()
        .unwrap()
        .ends_with(".jpg"));

    // Non-image files are stored privately (mode 0600, non-executable) with sanitized filenames.
    let pdf_body = b"%PDF-1.7\nreport content\n";
    let (st, _, raw_pdf_resp) = daemon.api_raw(
        "POST",
        &format!("/api/tabs/{tab_id}/attachments?filename=..%2FQ4%20Report.pdf"),
        Some(&daemon.token),
        Some(pdf_body),
    );
    assert_eq!(st, 200);
    let uploaded_pdf: Value = serde_json::from_slice(&raw_pdf_resp).unwrap();
    let pdf_id = uploaded_pdf["attachment"]["id"].as_str().unwrap();
    assert_eq!(
        uploaded_pdf["attachment"]["name"].as_str(),
        Some("Q4_Report.pdf")
    );
    assert_eq!(
        uploaded_pdf["attachment"]["mimeType"].as_str(),
        Some("application/pdf")
    );
    let pdf_path = Path::new(uploaded_pdf["attachment"]["path"].as_str().unwrap());
    assert_eq!(fs::read(pdf_path).unwrap(), pdf_body);
    assert_eq!(fs::metadata(pdf_path).unwrap().mode() & 0o777, 0o600);
    let (st, head, body) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{pdf_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(head.contains("content-type: application/pdf"), "{head}");
    assert!(head.contains("x-content-type-options: nosniff"), "{head}");
    assert!(
        head.contains("content-disposition: attachment; filename=\"q4_report.pdf\""),
        "{head}"
    );
    assert_eq!(body, pdf_body);

    // Large video (>25 MB, previously rejected) streams cleanly to disk and back.
    let large_video = vec![0x5Au8; 26 * 1024 * 1024];
    let (st, _, raw_video_resp) = daemon.api_raw(
        "POST",
        &format!("/api/tabs/{tab_id}/attachments?filename=clip.mp4"),
        Some(&daemon.token),
        Some(&large_video),
    );
    assert_eq!(st, 200, "large video (>25 MB) must be accepted");
    let uploaded_video: Value = serde_json::from_slice(&raw_video_resp).unwrap();
    let video_id = uploaded_video["attachment"]["id"].as_str().unwrap();
    assert_eq!(
        uploaded_video["attachment"]["mimeType"].as_str(),
        Some("video/mp4")
    );
    assert_eq!(
        uploaded_video["attachment"]["bytes"].as_u64(),
        Some(large_video.len() as u64)
    );
    let (st, head, body) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{video_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(head.contains("content-type: video/mp4"), "{head}");
    assert_eq!(body.len(), large_video.len());
    assert_eq!(body, large_video);

    // Rejections.
    let (st, _) = daemon.upload_image(&tab_id, b"");
    assert_eq!(st, 400);
    // Declared Content-Length above the 500 MB cap is rejected immediately with 413.
    {
        use std::io::{Read, Write};
        use std::net::TcpStream;
        let mut conn = TcpStream::connect(("127.0.0.1", daemon.port)).unwrap();
        let over_len = 500u64 * 1024 * 1024 + 1;
        let req = format!(
            "POST /api/tabs/{tab_id}/attachments?filename=huge.mp4 HTTP/1.1\r\n\
             Host: 127.0.0.1:{}\r\n\
             Authorization: Bearer {}\r\n\
             Content-Type: video/mp4\r\n\
             Content-Length: {over_len}\r\n\
             Connection: close\r\n\r\n",
            daemon.port, daemon.token
        );
        conn.write_all(req.as_bytes()).unwrap();
        let mut resp_bytes = Vec::new();
        conn.read_to_end(&mut resp_bytes).unwrap();
        let resp_str = String::from_utf8_lossy(&resp_bytes);
        assert!(resp_str.starts_with("HTTP/1.1 413"), "{resp_str}");
        assert!(resp_str.contains("500 MB"), "{resp_str}");
    }
    let (st, _) = daemon.upload_image("tab_missing", &png);
    assert_eq!(st, 404);
    let (st, _, _) = daemon.api_raw(
        "POST",
        &format!("/api/tabs/{tab_id}/attachments"),
        None,
        Some(&png),
    );
    assert_eq!(st, 401);

    // Shell tabs run commands, so they take no images.
    let shell_id = daemon.create_tab("shell", &home);
    let (st, err) = daemon.upload_image(&shell_id, &png);
    assert_eq!(st, 400, "{err}");
    let (st, err) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_id}/messages"),
        Some(json!({ "text": "echo hi", "attachments": [att_id] })),
    );
    assert_eq!(st, 400, "an attachment of another tab is not found: {err}");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn message_with_images_hands_the_file_paths_to_the_agent_and_survives_restart() {
    let home = make_temp_dir("agentsterm-rs-att-send");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    // Old app builds send text only: no attachments field appears and the prompt is untouched.
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "PLAIN_TURN" })),
    );
    assert_eq!(st, 200);
    assert!(sent["userMessage"].get("attachments").is_none());
    daemon.wait_settled(&tab_id, 2);
    let log = fs::read_to_string(&args_log).unwrap();
    assert!(!log.contains("--add-dir"), "{log}");
    assert!(!log.contains("attached"), "{log}");

    let (_, first) = daemon.upload_image(&tab_id, &fake_png(1, 512));
    let (_, second) = daemon.upload_image(&tab_id, &fake_png(2, 1024));
    let first_id = first["attachment"]["id"].as_str().unwrap().to_string();
    let second_id = second["attachment"]["id"].as_str().unwrap().to_string();
    let first_path = first["attachment"]["path"].as_str().unwrap().to_string();
    let second_path = second["attachment"]["path"].as_str().unwrap().to_string();

    // Unknown ids are refused rather than silently dropped, and nothing is sent.
    let (st, err) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "look", "attachments": [first_id, "att_ffff"] })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(err["error"].as_str().unwrap().contains("att_ffff"));
    let too_many: Vec<String> = (0..9)
        .map(|i| {
            let (_, up) = daemon.upload_image(&tab_id, &fake_png(i, 64));
            up["attachment"]["id"].as_str().unwrap().to_string()
        })
        .collect();
    let (st, err) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "look", "attachments": too_many })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(err["error"].as_str().unwrap().contains("at most 8"));
    let (_, unchanged) = daemon.api("GET", &messages_path, None);
    assert_eq!(unchanged["messages"].as_array().unwrap().len(), 2);

    // Text plus two images.
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "What is wrong in these?", "attachments": [first_id, second_id] })),
    );
    assert_eq!(st, 200, "{sent}");
    let user_atts = sent["userMessage"]["attachments"].as_array().unwrap();
    assert_eq!(user_atts.len(), 2);
    assert_eq!(user_atts[0]["id"].as_str(), Some(first_id.as_str()));
    assert_eq!(user_atts[1]["mimeType"].as_str(), Some("image/png"));
    assert_eq!(
        sent["userMessage"]["text"].as_str(),
        Some("What is wrong in these?"),
        "the transcript keeps the text the user typed, without the file paths"
    );
    daemon.wait_settled(&tab_id, 4);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(1).unwrap();
    assert!(turn.contains("What is wrong in these?"), "{turn}");
    assert!(turn.contains(&format!("- {first_path}")), "{turn}");
    assert!(turn.contains(&format!("- {second_path}")), "{turn}");
    let att_dir = Path::new(&first_path).parent().unwrap();
    assert!(
        turn.contains(&format!("--add-dir={}", att_dir.display())),
        "the agent is given read access to the attachment folder: {turn}"
    );

    // Images only, no text.
    let (_, third) = daemon.upload_image(&tab_id, &fake_png(3, 256));
    let third_id = third["attachment"]["id"].as_str().unwrap().to_string();
    let third_path = third["attachment"]["path"].as_str().unwrap().to_string();
    let (st, sent) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "", "attachments": [third_id] })),
    );
    assert_eq!(st, 200, "{sent}");
    assert_eq!(sent["userMessage"]["text"].as_str(), Some(""));
    daemon.wait_settled(&tab_id, 6);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(2).unwrap();
    assert!(turn.contains(&format!("- {third_path}")), "{turn}");

    // A message with neither text nor images is still refused.
    let (st, _) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "  ", "attachments": [] })),
    );
    assert_eq!(st, 400);

    // After a daemon restart the transcript still lists the images and can download them.
    drop(daemon);
    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, reloaded) = daemon.api("GET", &messages_path, None);
    assert_eq!(st, 200);
    let msgs = reloaded["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 6);
    assert_eq!(msgs[2]["attachments"].as_array().unwrap().len(), 2);
    assert_eq!(
        msgs[4]["attachments"][0]["id"].as_str(),
        Some(third_id.as_str())
    );
    let (st, _, body) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{second_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(body, fake_png(2, 1024));

    // Closing the tab keeps its images (it can be revived); they go when the tab is purged.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    assert!(Path::new(&first_path).exists());
    let (st, _) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    let (st, _, _) = daemon.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{first_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(st, 200);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn queued_messages_keep_their_images_and_removed_ones_delete_them() {
    let home = make_temp_dir("agentsterm-rs-att-queue");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    let (st, _) = daemon.api("POST", &messages_path, Some(json!({ "text": "SLOW_TURN" })));
    assert_eq!(st, 200);

    let upload = |fill: u8| -> (String, String) {
        let (st, up) = daemon.upload_image(&tab_id, &fake_png(fill, 128));
        assert_eq!(st, 200);
        (
            up["attachment"]["id"].as_str().unwrap().to_string(),
            up["attachment"]["path"].as_str().unwrap().to_string(),
        )
    };
    let (dropped_id, dropped_path) = upload(1);
    let (kept_id, kept_path) = upload(2);
    let (image_only_id, image_only_path) = upload(3);

    // While the agent is busy, messages with images are queued with their images.
    let (st, queued) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "never mind this one", "attachments": [dropped_id] })),
    );
    assert_eq!(st, 200, "{queued}");
    assert_eq!(queued["queued"].as_bool(), Some(true));
    let dropped_queue_id = queued["queuedMessage"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        queued["queuedMessage"]["attachments"][0]["id"].as_str(),
        Some(dropped_id.as_str())
    );
    let (st, _) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "QUEUED_WITH_IMAGE", "attachments": [kept_id] })),
    );
    assert_eq!(st, 200);
    let (st, queued) = daemon.api(
        "POST",
        &messages_path,
        Some(json!({ "text": "", "attachments": [image_only_id] })),
    );
    assert_eq!(st, 200, "{queued}");
    assert_eq!(queued["tab"]["queuedMessages"].as_array().unwrap().len(), 3);

    // Removing a queued message deletes the images that will now never be sent.
    assert!(Path::new(&dropped_path).exists());
    let (st, removed) = daemon.api(
        "DELETE",
        &format!("/api/tabs/{tab_id}/queue/{dropped_queue_id}"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(
        removed["tab"]["queuedMessages"].as_array().unwrap().len(),
        2
    );
    assert!(!Path::new(&dropped_path).exists());
    assert!(Path::new(&kept_path).exists());

    // When the running turn ends, the queue runs as one turn carrying every image.
    let settled = daemon.wait_settled(&tab_id, 4);
    assert!(settled["tab"]["queuedMessages"]
        .as_array()
        .unwrap()
        .is_empty());
    let msgs = settled["messages"].as_array().unwrap();
    assert_eq!(msgs[2]["role"].as_str(), Some("user"));
    assert_eq!(msgs[2]["text"].as_str(), Some("QUEUED_WITH_IMAGE"));
    let ids: Vec<&str> = msgs[2]["attachments"]
        .as_array()
        .unwrap()
        .iter()
        .filter_map(|a| a["id"].as_str())
        .collect();
    assert_eq!(ids, vec![kept_id.as_str(), image_only_id.as_str()]);
    let log = fs::read_to_string(&args_log).unwrap();
    let turn = log.split("\n---\n").nth(1).unwrap();
    assert!(turn.contains("QUEUED_WITH_IMAGE"), "{turn}");
    assert!(turn.contains(&format!("- {kept_path}")), "{turn}");
    assert!(turn.contains(&format!("- {image_only_path}")), "{turn}");
    assert!(!turn.contains(&dropped_path), "{turn}");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn skills_validation_and_immediate_next_message_only_prompt_injection() {
    let home = make_temp_dir("agentsterm-rs-skills-immediate");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let count_file = home.join("turn-count.txt");
    fs::write(&count_file, "0").unwrap();

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
prompt=""
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--" ]; then
    shift
    if [ "$#" -gt 0 ]; then
      prompt="$1"
    fi
    break
  fi
  shift
done
c=$(cat "{count}")
c=$((c + 1))
printf '%s' "$c" > "{count}"
printf '%s' "$prompt" > "{home}/prompt-$c.txt"
printf '{{"type":"stream_event","session_id":"sess-skill","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Reply %s"}}}}}}\n' "$c"
printf '{{"type":"result","session_id":"sess-skill"}}\n'
"#,
            count = count_file.display(),
            home = home.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));

    // /api/info and WS snapshot advertise skills limits.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["skills"],
        json!({ "maxPerMessage": 5, "maxInstructionBytes": 16384 })
    );

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let snapshot = read_ws_event_of_type(&mut ws, "snapshot");
    assert_eq!(
        snapshot["server"]["skills"],
        json!({ "maxPerMessage": 5, "maxInstructionBytes": 16384 })
    );

    let tab_id = daemon.create_tab("claude", &home);
    let shell_tab_id = daemon.create_tab("shell", &home);

    let valid_skill = json!({
        "id": "html-artifacts",
        "name": "HTML Artifacts",
        "instructions": "Create a self-contained mobile HTML page and register it."
    });

    // Validation bounds: all invalid payloads must return 400.
    let too_many: Vec<Value> = (0..6)
        .map(|i| json!({ "id": format!("skill-{i}"), "name": format!("S{i}"), "instructions": "do" }))
        .collect();
    for bad_body in [
        json!({ "text": "hi", "skills": too_many }),
        json!({ "text": "hi", "skills": [{ "id": "BadUpper", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "-bad-lead", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "", "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "a".repeat(65), "name": "Ok", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [valid_skill, valid_skill] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "   ", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "n".repeat(81), "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Line1\nLine2", "instructions": "do" }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Ok", "instructions": "   " }] }),
        json!({ "text": "hi", "skills": [{ "id": "ok", "name": "Ok", "instructions": "x".repeat(16385) }] }),
        // Skill alone without text or attachments must not send an empty prompt.
        json!({ "text": "   ", "skills": [valid_skill] }),
    ] {
        let (st, resp) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(bad_body),
        );
        assert_eq!(st, 400, "Expected 400, got {st}: {resp}");
    }

    // Skills alone on /interrupt without text or attachments must also return 400.
    let (st, resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/interrupt"),
        Some(json!({ "processQueue": true, "skills": [valid_skill] })),
    );
    assert_eq!(
        st, 400,
        "Expected 400 on interrupt with skills only: {resp}"
    );

    // Shell tabs reject skills.
    let (st, resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_tab_id}/messages"),
        Some(json!({ "text": "echo hi", "skills": [valid_skill] })),
    );
    assert_eq!(st, 400, "Expected 400 on shell tab with skills: {resp}");

    // Turn 1: send message with HTML Artifacts skill.
    let _sync = ws.subscribe_tab(&tab_id, 1, None, None);
    let (st, sent1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Create a sales chart",
            "skills": [valid_skill],
        })),
    );
    assert_eq!(st, 200, "send turn 1 failed: {sent1}");
    assert_eq!(sent1["userMessage"]["text"], json!("Create a sales chart"));
    assert_eq!(
        sent1["userMessage"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(
        sent1["userMessage"]["skills"][0]
            .get("instructions")
            .is_none(),
        "wire userMessage.skills must not include instructions"
    );

    // WS message_created for user message carries lightweight skills without instructions.
    let ws_user_created = read_ws_event_of_type(&mut ws, "message_created");
    assert_eq!(ws_user_created["message"]["role"], json!("user"));
    assert_eq!(
        ws_user_created["message"]["text"],
        json!("Create a sales chart")
    );
    assert_eq!(
        ws_user_created["message"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(ws_user_created["message"]["skills"][0]
        .get("instructions")
        .is_none());

    let _ = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    let prompt1 = fs::read_to_string(home.join("prompt-1.txt")).unwrap();
    assert!(prompt1.contains("Create a sales chart"), "{prompt1}");
    assert!(prompt1.contains("<active_skills>"), "{prompt1}");
    assert!(
        prompt1.contains("<skill id=\"html-artifacts\" name=\"HTML Artifacts\">"),
        "{prompt1}"
    );
    assert!(
        prompt1.contains("Create a self-contained mobile HTML page and register it."),
        "{prompt1}"
    );
    assert!(prompt1.contains("</active_skills>"), "{prompt1}");

    // Turn 2: follow-up WITHOUT skills must NOT receive <active_skills> and omits `skills` field.
    let (st, sent2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Summarize the key numbers" })),
    );
    assert_eq!(st, 200, "send turn 2 failed: {sent2}");
    assert!(
        sent2["userMessage"].get("skills").is_none(),
        "empty skills must be omitted from JSON: {}",
        sent2["userMessage"]
    );
    let _ = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    let prompt2 = fs::read_to_string(home.join("prompt-2.txt")).unwrap();
    assert!(prompt2.contains("Summarize the key numbers"), "{prompt2}");
    assert!(
        !prompt2.contains("<active_skills>"),
        "next-message-only skills leaked to turn 2: {prompt2}"
    );
    assert!(
        !prompt2.contains("Create a self-contained mobile HTML page"),
        "skill instructions leaked to turn 2: {prompt2}"
    );

    // Persisted messages.jsonl keeps lightweight skills on turn 1, no instructions, and omits skills on turn 2.
    // finalize_turn updates in-memory status to idle before save_now_async() flushes messages.jsonl,
    // so wait for both completed turns to appear on disk before asserting on the raw file.
    let messages_jsonl_path =
        home.join(format!(".agents-term/agents_tabs/{tab_id}/messages.jsonl"));
    let deadline = Instant::now() + Duration::from_secs(5);
    let raw_messages_jsonl = loop {
        if let Ok(raw) = fs::read_to_string(&messages_jsonl_path) {
            let mut by_id = std::collections::HashMap::<String, Value>::new();
            let mut order = Vec::<String>::new();
            let mut valid = true;
            for line in raw.lines().filter(|l| !l.trim().is_empty()) {
                match serde_json::from_str::<Value>(line) {
                    Ok(v) => match v.get("id").and_then(Value::as_str) {
                        Some(id) => {
                            if !by_id.contains_key(id) {
                                order.push(id.to_string());
                            }
                            by_id.insert(id.to_string(), v);
                        }
                        None => {
                            valid = false;
                            break;
                        }
                    },
                    Err(_) => {
                        valid = false;
                        break;
                    }
                }
            }
            let all_complete = valid
                && order.len() == 4
                && order
                    .iter()
                    .all(|id| by_id.get(id).and_then(|m| m["status"].as_str()) == Some("complete"));
            if all_complete
                && raw.contains("Create a sales chart")
                && raw.contains("Summarize the key numbers")
            {
                break raw;
            }
        }
        assert!(
            Instant::now() < deadline,
            "Timed out waiting for {} to persist both completed turns",
            messages_jsonl_path.display()
        );
        thread::sleep(Duration::from_millis(25));
    };
    assert!(
        !raw_messages_jsonl.contains("Create a self-contained mobile HTML page"),
        "stored messages.jsonl must not persist skill instructions"
    );

    drop(ws);
    drop(daemon);

    // Restart daemon and verify transcript metadata persists cleanly.
    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, transcript) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    let user_msgs: Vec<&Value> = transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    assert_eq!(user_msgs.len(), 2);
    assert_eq!(user_msgs[0]["text"], json!("Create a sales chart"));
    assert_eq!(
        user_msgs[0]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert_eq!(user_msgs[1]["text"], json!("Summarize the key numbers"));
    assert!(user_msgs[1].get("skills").is_none());

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn skills_queued_messages_merge_delete_and_interrupt_run() {
    let home = make_temp_dir("agentsterm-rs-skills-queue");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let count_file = home.join("turn-count.txt");
    fs::write(&count_file, "0").unwrap();
    let gate1 = home.join("gate-1");
    let ready1 = home.join("ready-1");
    let gate3 = home.join("gate-3");
    let ready3 = home.join("ready-3");

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
prompt=""
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--" ]; then
    shift
    if [ "$#" -gt 0 ]; then
      prompt="$1"
    fi
    break
  fi
  shift
done
c=$(cat "{count}")
c=$((c + 1))
printf '%s' "$c" > "{count}"
printf '%s' "$prompt" > "{home}/prompt-$c.txt"
if [ "$c" -eq 1 ]; then
  touch "{ready1}"
  while [ ! -f "{gate1}" ]; do
    sleep 0.05
  done
elif [ "$c" -eq 3 ]; then
  trap 'exit 130' INT TERM
  touch "{ready3}"
  while [ ! -f "{gate3}" ]; do
    sleep 0.05
  done
fi
printf '{{"type":"stream_event","session_id":"sess-q","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Done %s"}}}}}}\n' "$c"
printf '{{"type":"result","session_id":"sess-q"}}\n'
"#,
            count = count_file.display(),
            home = home.display(),
            ready1 = ready1.display(),
            gate1 = gate1.display(),
            ready3 = ready3.display(),
            gate3 = gate3.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);

    // Start turn 1 and wait until fake claude is running.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Long running turn 1" })),
    );
    assert_eq!(st, 200);
    let wait_ready = |path: &Path| {
        let deadline = Instant::now() + Duration::from_secs(10);
        while Instant::now() < deadline && !path.exists() {
            thread::sleep(Duration::from_millis(30));
        }
        assert!(path.exists(), "Timed out waiting for {}", path.display());
    };
    wait_ready(&ready1);

    // Enqueue 3 messages while turn 1 is running: Q1 (html-artifacts), Q2 (cancelled-skill), Q3 (dup html-artifacts + code-review).
    let (st, q1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "First queued task",
            "skills": [{
                "id": "html-artifacts",
                "name": "HTML Artifacts",
                "instructions": "Build an interactive chart artifact."
            }]
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(q1["queued"], json!(true));
    assert_eq!(
        q1["queuedMessage"]["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );
    assert!(
        q1["queuedMessage"]["skills"][0]
            .get("instructions")
            .is_none(),
        "queuedMessage.skills must not expose instructions"
    );

    let (st, q2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Cancel this queued task",
            "skills": [{
                "id": "cancelled-skill",
                "name": "Cancelled Skill",
                "instructions": "THIS MUST NEVER RUN"
            }]
        })),
    );
    assert_eq!(st, 200);
    let q2_id = q2["queuedMessage"]["id"].as_str().unwrap().to_string();

    let (st, q3) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({
            "text": "Second queued task",
            "skills": [
                {
                    "id": "html-artifacts",
                    "name": "HTML Artifacts",
                    "instructions": "Duplicate instructions should not repeat."
                },
                {
                    "id": "code-review",
                    "name": "Code Review",
                    "instructions": "Audit edge cases carefully."
                }
            ]
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(q3["queued"], json!(true));

    // Delete Q2 before turn 1 completes.
    let (st, del) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}/queue/{q2_id}"), None);
    assert_eq!(st, 200);
    assert_eq!(del["ok"], json!(true));

    // Release turn 1; turn 2 should auto-drain Q1 + Q3 with merged, deduplicated skills.
    fs::write(&gate1, "go").unwrap();
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !home.join("prompt-2.txt").exists() {
        thread::sleep(Duration::from_millis(40));
    }
    let transcript = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));

    let prompt2 = fs::read_to_string(home.join("prompt-2.txt")).unwrap();
    assert!(
        prompt2.contains("First queued task\n\nSecond queued task"),
        "{prompt2}"
    );
    assert_eq!(
        prompt2.matches("<skill id=\"html-artifacts\"").count(),
        1,
        "duplicate queued skill must be deduplicated: {prompt2}"
    );
    assert!(
        prompt2.contains("Build an interactive chart artifact."),
        "{prompt2}"
    );
    assert!(
        prompt2.contains("<skill id=\"code-review\" name=\"Code Review\">"),
        "{prompt2}"
    );
    assert!(prompt2.contains("Audit edge cases carefully."), "{prompt2}");
    assert!(
        !prompt2.contains("cancelled-skill") && !prompt2.contains("THIS MUST NEVER RUN"),
        "deleted queued message's skill leaked into turn 2: {prompt2}"
    );

    let user_msgs: Vec<&Value> = transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    assert_eq!(user_msgs.len(), 2);
    assert_eq!(
        user_msgs[1]["text"],
        json!("First queued task\n\nSecond queued task")
    );
    assert_eq!(
        user_msgs[1]["skills"],
        json!([
            { "id": "html-artifacts", "name": "HTML Artifacts" },
            { "id": "code-review", "name": "Code Review" }
        ])
    );

    // Verify tabs.jsonl never persisted raw instructions.
    let raw_tabs = fs::read_to_string(home.join(".agents-term/agents_tabs/tabs.jsonl")).unwrap();
    assert!(!raw_tabs.contains("Build an interactive chart artifact."));
    assert!(!raw_tabs.contains("Audit edge cases carefully."));

    // Now test POST /api/tabs/:id/interrupt with processQueue=true + text + skills.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Interruptible turn 3" })),
    );
    assert_eq!(st, 200);
    wait_ready(&ready3);

    let (st, intr) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/interrupt"),
        Some(json!({
            "processQueue": true,
            "text": "Pivot to SVG diagram",
            "skills": [{
                "id": "html-artifacts",
                "name": "HTML Artifacts",
                "instructions": "Render a responsive SVG diagram artifact."
            }]
        })),
    );
    assert_eq!(st, 200, "interrupt failed: {intr}");

    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline && !home.join("prompt-4.txt").exists() {
        thread::sleep(Duration::from_millis(40));
    }
    let final_transcript = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));

    let prompt4 = fs::read_to_string(home.join("prompt-4.txt")).unwrap();
    assert!(prompt4.contains("Pivot to SVG diagram"), "{prompt4}");
    assert!(
        prompt4.contains("<skill id=\"html-artifacts\" name=\"HTML Artifacts\">"),
        "{prompt4}"
    );
    assert!(
        prompt4.contains("Render a responsive SVG diagram artifact."),
        "{prompt4}"
    );

    let final_user_msgs: Vec<&Value> = final_transcript["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"] == "user")
        .collect();
    let last_user = final_user_msgs.last().unwrap();
    assert_eq!(last_user["text"], json!("Pivot to SVG diagram"));
    assert_eq!(
        last_user["skills"],
        json!([{ "id": "html-artifacts", "name": "HTML Artifacts" }])
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
