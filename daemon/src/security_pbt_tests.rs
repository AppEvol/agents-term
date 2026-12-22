//! Crate-wide property tests for security boundaries: hosts, paths and ids, HTTP request heads,
//! and systemd, cron and curl escaping. CLI argument injection is covered in
//! `harnesses/security_pbt_tests.rs`.

use std::fs;
use std::os::unix::fs::{symlink, PermissionsExt};
use std::path::{Component, Path};

use proptest::prelude::*;

use crate::content::attachments::{find_attachment_in, is_safe_attachment_id};
use crate::fuzz_targets::{
    assert_cron_entry_invariants, assert_curl_escaped_invariants,
    assert_http_request_head_invariants, assert_systemd_unit_invariants,
};
use crate::harnesses::usage::{escape_curl_config_value, validate_https_inputs};
use crate::protocol::DebugDumpUploadRequest;
use crate::server::{sanitize_dump_segment, save_debug_dump_in};
use crate::sys::config::{
    ensure_dir_0700, is_safe_tab_id, is_valid_host, tab_attachments_dir, tab_dir, tabs_root,
};
use crate::sys::http_client::{format_http_request_head, validate_request_parts};
use crate::sys::install::{
    build_cron_reboot_entry, build_systemd_unit, cron_escape_arg, is_safe_username,
    systemd_escape_env_line, systemd_escape_exec_arg,
};

fn pbt_config(cases: u32) -> ProptestConfig {
    ProptestConfig {
        cases,
        failure_persistence: None,
        ..ProptestConfig::default()
    }
}

fn arb_host() -> impl Strategy<Value = String> {
    let candidates = vec![
        "127.0.0.1",
        "100.64.0.1",
        "0.0.0.0",
        "::1",
        "[::1]",
        "fd7a:115c:a1e0::1",
        "localhost",
        "my-vm.tail1234.ts.net",
        "host01.example.com",
        "",
        " ",
        "127.0.0.1 --extra",
        "127.0.0.1\nExecStart=/bin/sh",
        "127.0.0.1\r\nX-Evil: 1",
        "127.0.0.1\0",
        "host%h",
        "fe80::1%eth0",
        "-bad",
        "bad-",
        "a..b",
        ".dot",
        "dot.",
        "127.0.0.1:7501",
        "http://127.0.0.1",
        "host/path",
        "host\"quote",
    ];
    prop_oneof![
        3 => prop::sample::select(candidates).prop_map(str::to_string),
        2 => "[a-z0-9.-]{1,40}",
        2 => "[ -~\\x00-\\x1f\\x7f]{0,48}",
    ]
}

fn arb_path_or_home() -> impl Strategy<Value = String> {
    let candidates = vec![
        "/usr/local/bin/agentsterm-daemon",
        "/home/user/.agents-term",
        "/home/user with spaces/.agents-term",
        "/home/user%h/$HOME/\"quote\"/'single'/\\slash;cmd",
        "/home/user/a\\%b/%%c/$VAR/${VAR}",
        "/home/user\nExecStart=/bin/sh -c id",
        "/home/user\r\n[Install]\nWantedBy=evil",
        "/home/user\0null",
        "/home/user\x7fdel",
        "/home/user/$(id)/`id`",
        "'; rm -rf / #",
        "",
    ];
    prop_oneof![
        3 => prop::sample::select(candidates).prop_map(str::to_string),
        2 => "/[a-zA-Z0-9._/%$'\"\\\\ ;:-]{0,60}",
        2 => "[ -~\\x00-\\x1f\\x7f]{0,64}",
    ]
}

fn arb_http_piece() -> impl Strategy<Value = String> {
    let candidates = vec![
        "GET",
        "POST",
        "DELETE",
        "PATCH",
        "GET\r\nX-Injected: 1",
        "GET /evil HTTP/1.1\r\n",
        "/api/info",
        "/api/tabs?limit=50",
        "/api/info HTTP/1.1\r\nHost: evil",
        "/api/info\nEvil: 1",
        "/api/info\0",
        "/api/with space",
        "no-leading-slash",
        "secret-token-123",
        "tok\r\nX-Evil: 1",
        "tok\nnext",
        "tok\0null",
        "tok\x7fdel",
        "Bearer tok\"\nurl = \"https://evil.invalid\"\r\n\t\\end\0\x1b",
        "trailing-backslash\\",
        "quotes\"\"\"and\\\\slashes",
        "Authorization",
        "X-Custom-Header",
        "Bad:Header",
        "Bad Header",
        "https://api.example.com/v1/usage",
        "https://example.com/\r\nX: 1",
        "",
    ];
    prop_oneof![
        3 => prop::sample::select(candidates).prop_map(str::to_string),
        2 => "[ -~\\x00-\\x1f\\x7f]{0,64}",
        1 => prop::collection::vec(any::<char>(), 0..48).prop_map(|v| v.into_iter().collect()),
    ]
}

fn arb_tab_or_id() -> impl Strategy<Value = String> {
    let candidates = vec![
        "tab_0123abcd",
        "open-1",
        "tab.v1",
        "T1",
        "",
        ".",
        "..",
        ".hidden",
        "a..b",
        "../escape",
        "../../etc/passwd",
        "a/b",
        "a\\b",
        "a\0b",
        "tab\nline",
        "tab\r\n",
        "tab\x1fctrl",
        "tab with space",
        "tab;rm -rf /",
        "-leading-dash",
        "att_0123456789abcdef",
        "att_../escape",
    ];
    prop_oneof![
        3 => prop::sample::select(candidates).prop_map(str::to_string),
        2 => "[a-zA-Z0-9._/\\\\-]{0,40}",
        2 => "[ -~\\x00-\\x1f\\x7f]{0,48}",
        1 => "[a-zA-Z0-9_-]{129,145}",
    ]
}

/// Minimal POSIX shell single/double-quote tokenizer matching the subset emitted by `shell_quote`
/// after `crontab(5)` unescapes `\%` -> `%`. Used as an oracle to verify cron command arguments
/// cannot inject extra tokens or shell operators.
fn parse_cron_shell_words(unescaped_cmd: &str) -> Result<Vec<String>, String> {
    let mut words = Vec::new();
    let mut cur = String::new();
    let mut in_word = false;
    let mut chars = unescaped_cmd.chars().peekable();
    while let Some(ch) = chars.next() {
        match ch {
            ' ' | '\t' => {
                if in_word {
                    words.push(std::mem::take(&mut cur));
                    in_word = false;
                }
            }
            '\'' => {
                in_word = true;
                let mut closed = false;
                for c in chars.by_ref() {
                    if c == '\'' {
                        closed = true;
                        break;
                    }
                    cur.push(c);
                }
                if !closed {
                    return Err("unterminated single quote".into());
                }
            }
            '"' => {
                in_word = true;
                let mut closed = false;
                for c in chars.by_ref() {
                    if c == '"' {
                        closed = true;
                        break;
                    }
                    if matches!(c, '$' | '`' | '\\') {
                        return Err(format!("unsafe char inside double quotes: {c:?}"));
                    }
                    cur.push(c);
                }
                if !closed {
                    return Err("unterminated double quote".into());
                }
            }
            c if matches!(
                c,
                ';' | '|' | '&' | '$' | '`' | '>' | '<' | '(' | ')' | '\n' | '\r'
            ) =>
            {
                return Err(format!("unquoted shell metacharacter: {c:?}"));
            }
            c => {
                in_word = true;
                cur.push(c);
            }
        }
    }
    if in_word {
        words.push(cur);
    }
    Ok(words)
}

proptest! {
    #![proptest_config(pbt_config(256))]

    #[test]
    fn host_validation_enforces_strict_ip_or_rfc1123_bounds(host in arb_host()) {
        if is_valid_host(&host) {
            prop_assert!(!host.is_empty() && host.len() <= 253);
            prop_assert!(!host.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'%'));
            prop_assert!(!host.contains(['/', '\\', '"', '\'', ';', '`', '$']));
        } else if host.is_empty()
            || host.len() > 253
            || host.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'%')
        {
            prop_assert!(!is_valid_host(&host));
        }
    }

    #[test]
    fn systemd_unit_generator_blocks_directive_injection_and_escapes_specifiers(
        exe in arb_path_or_home(),
        host in arb_host(),
        port in 1u16..=65535u16,
        custom_home in prop::option::of(arb_path_or_home()),
    ) {
        let res = build_systemd_unit(Path::new(&exe), &host, port, custom_home.as_deref());
        let exe_has_ctrl = exe.is_empty() || exe.bytes().any(|b| b < 0x20 || b == 0x7f);
        let home_has_ctrl = custom_home
            .as_deref()
            .is_some_and(|h| h.is_empty() || h.bytes().any(|b| b < 0x20 || b == 0x7f));

        if !is_valid_host(&host) || exe_has_ctrl || home_has_ctrl {
            prop_assert!(
                res.is_err(),
                "build_systemd_unit must reject invalid host/control chars: exe={exe:?} host={host:?} home={custom_home:?}"
            );
        } else {
            let unit = res.expect("valid inputs must produce a systemd unit");
            assert_systemd_unit_invariants(&unit, &exe, &host, port, custom_home.as_deref());
        }

        // Also check the low-level escapers directly on arbitrary control-free strings.
        if !exe_has_ctrl {
            let escaped_arg = systemd_escape_exec_arg(&exe);
            prop_assert!(!escaped_arg.bytes().any(|b| b < 0x20 || b == 0x7f));
            // Every '%' and '$' must be doubled.
            let mut chars = escaped_arg.chars();
            while let Some(c) = chars.next() {
                if c == '%' {
                    prop_assert_eq!(chars.next(), Some('%'), "unescaped % in {:?}", escaped_arg);
                } else if c == '$' {
                    prop_assert_eq!(chars.next(), Some('$'), "unescaped $ in {:?}", escaped_arg);
                }
            }
            let env_line = systemd_escape_env_line("AGENTSTERM_HOME", &exe);
            prop_assert!(env_line.starts_with("Environment=\"AGENTSTERM_HOME="));
            prop_assert!(env_line.ends_with("\"\n"));
            prop_assert_eq!(env_line.matches('\n').count(), 1);
        }
    }

    #[test]
    fn crontab_reboot_generator_blocks_multiline_and_percent_injection_and_roundtrips_shell_words(
        exe in arb_path_or_home(),
        host in arb_host(),
        port in 1u16..=65535u16,
        custom_home in prop::option::of(arb_path_or_home()),
    ) {
        let res = build_cron_reboot_entry(Path::new(&exe), &host, port, custom_home.as_deref());
        let exe_has_ctrl = exe.is_empty() || exe.bytes().any(|b| b < 0x20 || b == 0x7f);
        let home_has_ctrl = custom_home
            .as_deref()
            .is_some_and(|h| h.is_empty() || h.bytes().any(|b| b < 0x20 || b == 0x7f));

        if !is_valid_host(&host) || exe_has_ctrl || home_has_ctrl {
            prop_assert!(
                res.is_err(),
                "build_cron_reboot_entry must reject invalid host/control chars"
            );
        } else {
            let entry = res.expect("valid inputs must produce a crontab entry");
            assert_cron_entry_invariants(&entry);

            // Simulate crontab(5) `\%` -> `%` unescaping and verify POSIX shell tokenization
            // recovers the exact literal arguments with zero injected operators or extra words.
            let body = entry
                .strip_prefix("@reboot ")
                .and_then(|s| s.strip_suffix(" # agentsterm-daemon-reboot"))
                .expect("cron prefix/suffix");
            let unescaped = body.replace("\\%", "%");
            let words = parse_cron_shell_words(&unescaped)
                .unwrap_or_else(|e| panic!("cron shell parse failed ({e}): {unescaped:?}"));

            let mut expected = Vec::new();
            if let Some(ref home) = custom_home {
                expected.push(format!("AGENTSTERM_HOME={home}"));
            }
            expected.push(exe.clone());
            expected.push("ensure-running".to_string());
            expected.push("--host".to_string());
            expected.push(host.clone());
            expected.push("--port".to_string());
            expected.push(port.to_string());
            prop_assert_eq!(words, expected);
        }

        if !exe_has_ctrl {
            let escaped = cron_escape_arg(&exe);
            let mut prev = '\0';
            for ch in escaped.chars() {
                if ch == '%' {
                    prop_assert_eq!(prev, '\\', "unescaped % in cron_escape_arg: {:?}", escaped);
                }
                prev = ch;
            }
        }
    }

    #[test]
    fn curl_config_escaping_and_https_input_validation_block_directive_and_crlf_injection(
        method in arb_http_piece(),
        url in arb_http_piece(),
        hdr_name in arb_http_piece(),
        hdr_val in arb_http_piece(),
    ) {
        let escaped = escape_curl_config_value(&hdr_val);
        assert_curl_escaped_invariants(&escaped);

        let headers = [(hdr_name.as_str(), hdr_val.clone())];
        let res = validate_https_inputs(&method, &url, &headers);
        let bad_method = method.is_empty()
            || !method
                .bytes()
                .all(|b| b.is_ascii_alphabetic() || matches!(b, b'-' | b'_'));
        let bad_url = url.is_empty() || url.bytes().any(|b| b <= 0x20 || b == 0x7f);
        let bad_name = hdr_name.is_empty()
            || hdr_name
                .bytes()
                .any(|b| b <= 0x20 || b == 0x7f || b == b':');
        let bad_val = hdr_val
            .bytes()
            .any(|b| b == b'\r' || b == b'\n' || b == 0 || (b < 0x20 && b != b'\t') || b == 0x7f);

        if bad_method || bad_url || bad_name || bad_val {
            prop_assert!(
                res.is_err(),
                "validate_https_inputs accepted unsafe input: method={method:?} url={url:?} hdr=({hdr_name:?}, {hdr_val:?})"
            );
        } else {
            prop_assert!(res.is_ok());
        }
    }

    #[test]
    fn http_client_request_builder_never_emits_crlf_or_nul_injection(
        method in arb_http_piece(),
        host in arb_host(),
        port in 1u16..=65535u16,
        path in arb_http_piece(),
        token in prop::option::of(arb_http_piece()),
        body_len in prop::option::of(0usize..4096usize),
    ) {
        let valid_res = validate_request_parts(&method, &host, &path, token.as_deref());
        let head_res = format_http_request_head(&method, &host, port, &path, token.as_deref(), body_len);

        let any_crlf_or_nul = |s: &str| s.bytes().any(|b| matches!(b, b'\r' | b'\n' | 0));
        if any_crlf_or_nul(&method)
            || any_crlf_or_nul(&host)
            || any_crlf_or_nul(&path)
            || token.as_deref().is_some_and(any_crlf_or_nul)
            || !is_valid_host(&host)
            || !path.starts_with('/')
        {
            prop_assert!(valid_res.is_err());
            prop_assert!(head_res.is_err());
        }

        if let Ok(head) = head_res {
            prop_assert!(valid_res.is_ok());
            assert_http_request_head_invariants(
                &head,
                &method,
                &host,
                port,
                &path,
                token.as_deref(),
                body_len,
            );
        }
    }

    #[test]
    fn tab_id_and_username_validators_block_traversal_and_unsafe_chars(raw in arb_tab_or_id()) {
        let safe_tab = is_safe_tab_id(&raw);
        let has_traversal_or_ctrl = raw.is_empty()
            || raw.len() > 128
            || raw.starts_with('.')
            || raw.contains("..")
            || raw.contains(['/', '\\', '\0'])
            || raw.bytes().any(|b| b <= 0x20 || b == 0x7f);
        if has_traversal_or_ctrl {
            prop_assert!(!safe_tab, "is_safe_tab_id accepted unsafe id: {raw:?}");
        }
        if safe_tab {
            prop_assert!(raw
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.')));
            let td = tab_dir(&raw).expect("safe tab id must resolve tab_dir");
            let root = tabs_root();
            prop_assert_eq!(td.parent(), Some(root.as_path()));
            let att_dir = tab_attachments_dir(&raw).expect("safe tab id must resolve att dir");
            prop_assert_eq!(att_dir.parent(), Some(td.as_path()));
            prop_assert!(!td
                .components()
                .any(|c| matches!(c, Component::ParentDir)));
        } else {
            prop_assert!(tab_dir(&raw).is_none());
            prop_assert!(tab_attachments_dir(&raw).is_none());
        }

        if is_safe_username(&raw) {
            prop_assert!(!raw.is_empty() && raw.len() <= 256);
            prop_assert!(!raw.starts_with('-'));
            prop_assert!(raw != "." && raw != "..");
            prop_assert!(!raw.contains(['/', '\\', '\0']));
            prop_assert!(!raw.chars().any(|c| c.is_whitespace() || c.is_control()));
        }
    }
}

proptest! {
    #![proptest_config(pbt_config(48))]

    #[test]
    fn filesystem_permissions_and_symlink_guards_hold_for_dirs_attachments_and_dumps(
        raw_dump_id in arb_tab_or_id(),
        raw_att_id in arb_tab_or_id(),
        raw_dir_seg in "[a-zA-Z0-9_-]{1,20}",
    ) {
        let base = crate::sys::util::TempDirGuard::new("agentsterm-sec-fs-pbt");

        // 1. ensure_dir_0700 creates 0700 directories, tightens loose perms, and rejects symlinks.
        let nested = base.join("priv").join(&raw_dir_seg);
        ensure_dir_0700(&nested).unwrap();
        let mode = fs::symlink_metadata(&nested).unwrap().permissions().mode() & 0o777;
        prop_assert_eq!(mode, 0o700);

        let sym_dir = base.join(format!("sym_{raw_dir_seg}"));
        symlink(&nested, &sym_dir).unwrap();
        prop_assert!(ensure_dir_0700(&sym_dir).is_err());

        // 2. find_attachment_in rejects symlinks (even pointing to a real PNG) and unsafe IDs.
        let att_dir = base.join("attachments");
        ensure_dir_0700(&att_dir).unwrap();
        let outside_png = base.join("secret.png");
        fs::write(&outside_png, b"\x89PNG\r\n\x1a\nfake-png-body").unwrap();
        let valid_id = "att_0123456789abcdef";
        let sym_att = att_dir.join(format!("{valid_id}.png"));
        symlink(&outside_png, &sym_att).unwrap();
        prop_assert!(
            find_attachment_in(&att_dir, valid_id).is_none(),
            "find_attachment_in must refuse symlinked attachment"
        );
        if !is_safe_attachment_id(&raw_att_id) {
            prop_assert!(find_attachment_in(&att_dir, &raw_att_id).is_none());
        }

        // 3. save_debug_dump_in keeps output strictly under dump_root with 0700/0600 perms
        //    and refuses symlinked dump_root.
        let dump_root = base.join("dumps");
        let payload = DebugDumpUploadRequest {
            dump_id: Some(raw_dump_id.clone()),
            created_at: Some(1_700_000_000_000),
            note: Some("pbt".to_string()),
            app_version: Some("1.0".to_string()),
            device_info: Some("test".to_string()),
            connection_summary: None,
            workspace_state_json: None,
            events_ndjson: Some("{}".to_string()),
            logcat: None,
            last_crash: None,
            screenshot_png_base64: None,
        };
        let resp = save_debug_dump_in(&dump_root, &payload);
        prop_assert!(resp.ok, "save_debug_dump_in failed for dump_id={raw_dump_id:?}");
        let remote = Path::new(&resp.remote_dir);
        prop_assert_eq!(remote.parent(), Some(dump_root.as_path()));
        let dir_mode = fs::symlink_metadata(remote).unwrap().permissions().mode() & 0o777;
        prop_assert_eq!(dir_mode, 0o700);
        for file_name in &resp.files {
            let fmeta = fs::symlink_metadata(remote.join(file_name)).unwrap();
            prop_assert!(!fmeta.file_type().is_symlink());
            prop_assert_eq!(fmeta.permissions().mode() & 0o777, 0o600);
        }
        let seg = sanitize_dump_segment(Some(&raw_dump_id));
        prop_assert!(!seg.contains(['/', '\\', '\0']) && !seg.contains(".."));

        // Symlinked dump root must be refused cleanly (ok = false).
        let sym_dump_root = base.join("sym_dumps");
        symlink(&dump_root, &sym_dump_root).unwrap();
        let sym_resp = save_debug_dump_in(&sym_dump_root, &payload);
        prop_assert!(!sym_resp.ok, "save_debug_dump_in must refuse symlinked root");

        let _ = fs::remove_dir_all(&base);
    }
}
