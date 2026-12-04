use serde_json::Value;
use std::fs;
use std::os::unix::fs::PermissionsExt;
use std::path::PathBuf;
use std::process::Command;

fn bin_path() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_agentsterm-daemon"))
}

fn make_temp_dir(prefix: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "{prefix}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

#[test]
fn cli_version_pairing_and_rotate_token() {
    let home = make_temp_dir("agentsterm-cli");

    let ver = Command::new(bin_path())
        .arg("version")
        .env("HOME", &home)
        .output()
        .unwrap();
    assert!(ver.status.success());
    let ver_str = String::from_utf8_lossy(&ver.stdout);
    let parts: Vec<&str> = ver_str.split_whitespace().collect();
    assert_eq!(parts.len(), 2, "unexpected version output: {ver_str}");
    let repo_version =
        fs::read_to_string(PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../VERSION"))
            .expect("read repo VERSION");
    let major_minor = repo_version
        .lines()
        .find_map(|line| line.strip_prefix("version="))
        .expect("VERSION sets version=");
    assert_eq!(parts[0], format!("{}.0", major_minor.trim()));
    assert_eq!(parts[1].len(), 40, "expected 40-char build hash: {ver_str}");

    let hash_only = Command::new(bin_path())
        .args(["version", "--hash-only"])
        .env("HOME", &home)
        .output()
        .unwrap();
    assert!(hash_only.status.success());
    assert_eq!(String::from_utf8_lossy(&hash_only.stdout).trim(), parts[1]);

    let p1 = Command::new(bin_path())
        .args(["pairing", "--host", "100.64.1.2", "--port", "7512"])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(p1.status.success());
    let out1 = String::from_utf8_lossy(&p1.stdout);
    assert!(out1.contains("agentsterm://connect?host=100.64.1.2&port=7512&token="));

    let cfg_dir = home.join(".agents-term");
    let cfg_path = cfg_dir.join("config.json");
    assert_eq!(
        fs::metadata(&cfg_dir).unwrap().permissions().mode() & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(&cfg_path).unwrap().permissions().mode() & 0o777,
        0o600
    );
    let cfg1: Value = serde_json::from_str(&fs::read_to_string(&cfg_path).unwrap()).unwrap();
    let tok1 = cfg1["token"].as_str().unwrap().to_string();
    assert_eq!(tok1.len(), 32);

    let rot = Command::new(bin_path())
        .args(["rotate-token", "--host", "100.64.1.2", "--port", "7512"])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(rot.status.success());
    let cfg2: Value = serde_json::from_str(&fs::read_to_string(&cfg_path).unwrap()).unwrap();
    let tok2 = cfg2["token"].as_str().unwrap().to_string();
    assert_ne!(tok1, tok2);

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn agents_term_home_env_isolates_config_without_touching_home_dot_dir() {
    let home = make_temp_dir("agentsterm-override-home");
    let custom = make_temp_dir("agentsterm-custom-root").join("state");

    let p = Command::new(bin_path())
        .args(["pairing", "--host", "127.0.0.1", "--port", "7599"])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom)
        .output()
        .unwrap();
    assert!(p.status.success());
    assert!(custom.join("config.json").is_file());
    assert!(!home.join(".agents-term").exists());

    let _ = fs::remove_dir_all(&home);
    let _ = fs::remove_dir_all(custom.parent().unwrap());
}

#[test]
fn app_cli_does_not_create_config_or_state_dir() {
    let home = make_temp_dir("agentsterm-cli-readonly");
    let custom = home.join("custom-root");

    let res = Command::new(bin_path())
        .args(["app", "status", "--host", "127.0.0.1", "--port", "1"])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom)
        .output()
        .unwrap();
    assert_eq!(res.status.code(), Some(2));
    assert!(
        !custom.exists(),
        "app CLI must stay read-only and never create AGENTSTERM_HOME"
    );
    assert!(
        !home.join(".agents-term").exists(),
        "app CLI must never create ~/.agents-term"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn app_cli_reports_exit_2_when_daemon_unreachable_and_supports_symlink() {
    let home = make_temp_dir("agentsterm-app-cli");
    let link_dir = home.join("bin");
    fs::create_dir_all(&link_dir).unwrap();
    let primary_link = link_dir.join("agents_term_app_cli");
    std::os::unix::fs::symlink(bin_path(), &primary_link).unwrap();

    // Global flags work both before and after subcommand, and unreachable daemon exits 2.
    let res = Command::new(&primary_link)
        .args(["status", "--host", "127.0.0.1", "--port", "1"])
        .env("HOME", &home)
        .output()
        .unwrap();
    assert_eq!(res.status.code(), Some(2));
    let err_json: Value = serde_json::from_slice(&res.stderr).unwrap();
    assert_eq!(err_json["ok"].as_bool(), Some(false));
    assert_eq!(err_json["code"].as_str(), Some("daemon_unreachable"));

    // Help output via agents_term_app_cli explains agent usage, prerequisites, and exit codes.
    let help = Command::new(&primary_link)
        .arg("--help")
        .env("HOME", &home)
        .output()
        .unwrap();
    assert!(help.status.success());
    let help_str = String::from_utf8_lossy(&help.stdout);
    assert!(help_str.contains("agents_term_app_cli"));
    assert!(help_str.contains("RECOMMENDED AGENT WORKFLOW"));
    assert!(help_str.contains("Allow VM agents to inspect the app"));
    assert!(help_str.contains("Allow VM agents to control the app"));
    assert!(help_str.contains("tap 980 2200"));

    // Usage error (both --tag and --xy on tap) exits 1 with bad_args.
    let bad_tap = Command::new(bin_path())
        .args(["app", "tap", "--tag", "foo", "--xy", "1", "2"])
        .env("HOME", &home)
        .output()
        .unwrap();
    assert_eq!(bad_tap.status.code(), Some(1));
    let bad_json: Value = serde_json::from_slice(&bad_tap.stderr).unwrap();
    assert_eq!(bad_json["code"].as_str(), Some("bad_args"));

    let _ = fs::remove_dir_all(&home);
}

fn write_executable_script(path: &std::path::Path, body: &str) {
    fs::write(path, body).unwrap();
    fs::set_permissions(path, fs::Permissions::from_mode(0o755)).unwrap();
}

#[test]
fn serve_and_subcommands_fail_closed_without_tailscale_and_ignore_cgnat_ip_fallback() {
    let home = make_temp_dir("agentsterm-fail-closed");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();

    // Fake `tailscale` that exits non-zero (Tailscale down/unavailable).
    write_executable_script(
        &fake_bin.join("tailscale"),
        "#!/bin/sh\necho 'Tailscale is stopped.' >&2\nexit 1\n",
    );
    // Fake `ip` that outputs a non-Tailscale CGNAT interface AND even a tailscale0 interface;
    // neither must be used when `tailscale ip -4` fails.
    write_executable_script(
        &fake_bin.join("ip"),
        "#!/bin/sh\nprintf '2: eth0    inet 100.64.9.10/24 scope global eth0\\n3: tailscale0 inet 100.64.9.11/32 scope global tailscale0\\n'\n",
    );

    let custom_home = home.join("state");

    // 1. `serve` must exit 3 and never create/persist 0.0.0.0 in config.json.
    let serve = Command::new(bin_path())
        .arg("serve")
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom_home)
        .env("PATH", &fake_bin)
        .env_remove("AGENTSTERM_HOST")
        .output()
        .unwrap();
    assert_eq!(
        serve.status.code(),
        Some(3),
        "serve should exit 3 without Tailscale: {}",
        String::from_utf8_lossy(&serve.stderr)
    );
    assert!(
        !custom_home.join("config.json").exists(),
        "failed serve must not create or poison config.json"
    );

    // 2. `pairing`, `rotate-token`, `ensure-running`, and `rollback-watch` must also exit 3.
    for args in [
        &["pairing"][..],
        &["rotate-token"][..],
        &["ensure-running"][..],
        &["rollback-watch", "--target-hash", "deadbeef"][..],
    ] {
        let out = Command::new(bin_path())
            .args(args)
            .env("HOME", &home)
            .env("AGENTSTERM_HOME", &custom_home)
            .env("PATH", &fake_bin)
            .env_remove("AGENTSTERM_HOST")
            .output()
            .unwrap();
        assert_eq!(
            out.status.code(),
            Some(3),
            "{args:?} should exit 3 without host/Tailscale: stderr={}",
            String::from_utf8_lossy(&out.stderr)
        );
    }

    // 3. A legacy poisoned config.json containing "host": "0.0.0.0" is ignored on load.
    fs::create_dir_all(&custom_home).unwrap();
    fs::write(
        custom_home.join("config.json"),
        r#"{"token":"legacy-token-1234567890","host":"0.0.0.0","port":7599}"#,
    )
    .unwrap();
    let poisoned_pairing = Command::new(bin_path())
        .arg("pairing")
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom_home)
        .env("PATH", &fake_bin)
        .output()
        .unwrap();
    assert_eq!(
        poisoned_pairing.status.code(),
        Some(3),
        "legacy 0.0.0.0 in config.json must not be reused"
    );

    // Once `tailscale ip -4` works, pairing resolves the real Tailscale IP instead of 0.0.0.0.
    write_executable_script(
        &fake_bin.join("tailscale"),
        "#!/bin/sh\necho '100.77.88.99'\n",
    );
    let healed_pairing = Command::new(bin_path())
        .arg("pairing")
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &custom_home)
        .env("PATH", &fake_bin)
        .output()
        .unwrap();
    assert!(
        healed_pairing.status.success(),
        "pairing should succeed once tailscale ip -4 returns an IP: {}",
        String::from_utf8_lossy(&healed_pairing.stderr)
    );
    let healed_out = String::from_utf8_lossy(&healed_pairing.stdout);
    assert!(
        healed_out.contains(
            "agentsterm://connect?host=100.77.88.99&port=7599&token=legacy-token-1234567890"
        ),
        "unexpected pairing output: {healed_out}"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn cli_rejects_no_auth_unknown_flags_and_invalid_ports() {
    let home = make_temp_dir("agentsterm-strict-cli");

    let bad_invocations: &[&[&str]] = &[
        &["serve", "--host", "127.0.0.1", "--no-auth"],
        &["serve", "--bind", "127.0.0.1"],
        &["serve", "--unknown-flag"],
        &["serve", "--host", "127.0.0.1", "--port", "notaport"],
        &["serve", "--host", "127.0.0.1", "--port=0"],
        &["serve", "--host", "127.0.0.1", "--port", "70000"],
        &["serve", "--host", "127.0.0.1", "--port"],
        &["serve", "--host"],
        &["serve", "--host="],
        &["serve", "--host", "127.0.0.1", "--force-restart"],
        &["serve", "--host", "127.0.0.1", "--hash-only"],
        &["version", "--port", "7501"],
        &["rollback-watch", "--target-hash", "abc", "--no-auth"],
        &["rollback-watch", "--target-hash", "abc", "--port", "0"],
        &["rollback-watch", "--target-hash", "abc", "--timeout", "bad"],
        &["rollback-watch", "--target-hash", "abc", "--bogus"],
    ];

    for args in bad_invocations {
        let out = Command::new(bin_path())
            .args(*args)
            .env("HOME", &home)
            .env("AGENTSTERM_HOME", home.join("state"))
            .output()
            .unwrap();
        assert_eq!(
            out.status.code(),
            Some(2),
            "expected exit 2 for {args:?}, got {:?} (stdout={}, stderr={})",
            out.status.code(),
            String::from_utf8_lossy(&out.stdout),
            String::from_utf8_lossy(&out.stderr),
        );
    }

    // Invalid AGENT_TERMINAL_PORT env var must exit 2 instead of silently falling back to 7501.
    let bad_env_port = Command::new(bin_path())
        .args(["serve", "--host", "127.0.0.1"])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", home.join("state"))
        .env("AGENT_TERMINAL_PORT", "notaport")
        .output()
        .unwrap();
    assert_eq!(bad_env_port.status.code(), Some(2));

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn artifact_cli_does_not_create_config_or_state_dir() {
    let home = make_temp_dir("agentsterm-artifact-cli-ro");
    let state_dir = home.join("never-created");
    let unused_port = std::net::TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port();

    let out = Command::new(bin_path())
        .args([
            "artifact",
            "list",
            "--tab",
            "tab_123456",
            "--host",
            "127.0.0.1",
            "--port",
            &unused_port.to_string(),
        ])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", &state_dir)
        .output()
        .unwrap();
    assert_eq!(out.status.code(), Some(2));
    assert!(
        !state_dir.exists(),
        "artifact CLI must never create $AGENTSTERM_HOME"
    );

    let _ = fs::remove_dir_all(&home);
}
