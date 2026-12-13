//! Self-update, backup, automatic rollback watchdog, and breakglass revert for `agentsterm-daemon`.

mod cli;
mod manager;
mod staging;
pub(crate) mod verify;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::fs;
use std::os::unix::process::CommandExt;
use std::path::PathBuf;
use std::process::Command;
use std::time::Duration;

pub use cli::{run_rollback_cli, run_rollback_watch_cli, run_update_cli};
pub use manager::UpdateManager;
#[cfg(test)]
use manager::{prepare_rollback_for_restart, prepare_staged_update_for_restart};
#[cfg(test)]
use staging::{
    atomic_copy_or_link, atomic_move_file, backup_current_binary_if_healthy, clear_pending_update,
    is_executable_file, query_binary_hash, read_last_error, read_pending_update, read_prev_meta,
    record_last_error, rollback_status_snapshot, rollback_watch_restore_and_clear,
    run_command_with_timeout, verify_staged_binary, write_pending_update,
};
pub use staging::{check_startup_crash_loop_guard, confirm_daemon_healthy, self_update_info};
#[cfg(test)]
pub use verify::parse_sha256_file;
#[cfg(test)]
use verify::{
    compute_file_sha256, read_installed_binary_hash, resolve_release_urls_with_base,
    resolve_release_verifying_key, ED25519_SPKI_PREFIX, RELEASE_SIGNATURE_DOMAIN_PREFIX,
};
#[cfg(any(test, feature = "fuzzing"))]
pub use verify::{
    extract_embedded_build_hash_from_bytes, parse_ed25519_public_key, parse_sha256_file_for_asset,
    validate_build_hash, validate_release_base_url, validate_version_tag, verify_sha256_signature,
};

pub(super) const DEFAULT_ROLLBACK_WATCH_TIMEOUT_SECS: u64 = 15;
pub(super) const VERIFY_BINARY_TIMEOUT: Duration = Duration::from_secs(10);
pub(super) const DOWNLOAD_MAX_TIMEOUT: Duration = Duration::from_secs(180);
pub(super) const WGET_IO_TIMEOUT_SECS: &str = "30";
pub(super) const COMMAND_CAPTURE_MAX_BYTES: u64 = 256 * 1024;
pub(super) const RESTART_FLUSH_DELAY: Duration = Duration::from_millis(150);

/// Describes an in-place `execv()` restart to perform after graceful server shutdown.
#[derive(Clone, Debug)]
pub struct RestartPlan {
    pub binary_path: PathBuf,
    pub serve_args: Vec<String>,
}

/// Reaps any remaining direct child processes before in-place `execv()`.
///
/// Dropping the Tokio runtime cancels background tasks (such as startup model-cache probes)
/// whose `tokio::process::Child` handles have `kill_on_drop(true)`: `Drop` sends `SIGKILL`
/// without synchronously calling `waitpid()`. Reaping here before `execv()` prevents those
/// already-exiting children from being inherited by the new daemon image as permanent
/// `<defunct>` zombies.
fn reap_children_before_exec(max_wait: Duration) {
    let deadline = std::time::Instant::now() + max_wait;
    loop {
        let mut status: libc::c_int = 0;
        let rc = unsafe { libc::waitpid(-1, &mut status, libc::WNOHANG) };
        if rc > 0 {
            continue;
        }
        if rc == -1 {
            if std::io::Error::last_os_error().raw_os_error() == Some(libc::EINTR) {
                continue;
            }
            break;
        }
        if std::time::Instant::now() >= deadline {
            break;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
}

impl RestartPlan {
    pub fn exec(self) -> Result<(), String> {
        reap_children_before_exec(Duration::from_millis(500));
        let err = Command::new(&self.binary_path)
            .args(&self.serve_args)
            .env_remove("AGENTSTERM_DAEMON_COMMIT")
            .exec();
        Err(format!(
            "Failed to execv {}: {err}",
            self.binary_path.display()
        ))
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct PrevMeta {
    build_hash: String,
    version: String,
    saved_at: i64,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct PendingUpdate {
    pub(super) target_hash: String,
    previous_hash: Option<String>,
    pub(super) started_at: i64,
    attempts: u32,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct LastUpdateError {
    error: String,
    pub(super) target_hash: Option<String>,
    recorded_at: i64,
}

#[cfg(any(test, feature = "fuzzing"))]
pub use crate::protocol::WhenBusy;

#[derive(Clone, Debug, thiserror::Error)]
#[error("{message}")]
pub struct ApiError {
    pub http_status: u16,
    pub code: &'static str,
    pub message: String,
    pub extra: Option<Value>,
}

impl ApiError {
    pub(super) fn new(http_status: u16, code: &'static str, message: impl Into<String>) -> Self {
        Self {
            http_status,
            code,
            message: message.into(),
            extra: None,
        }
    }

    pub(super) fn with_extra(mut self, extra: Value) -> Self {
        self.extra = Some(extra);
        self
    }

    pub fn to_json(&self) -> Value {
        let mut obj = serde_json::Map::new();
        obj.insert("error".into(), json!(self.message));
        obj.insert("code".into(), json!(self.code));
        if let Some(Value::Object(extra_map)) = &self.extra {
            for (k, v) in extra_map {
                obj.insert(k.clone(), v.clone());
            }
        }
        Value::Object(obj)
    }
}

pub struct StagedBinary {
    pub staged_path: PathBuf,
    pub build_hash: String,
    #[allow(dead_code)]
    pub sha256: String,
}

pub(super) struct TempDirGuard(pub(super) PathBuf);

impl Drop for TempDirGuard {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sys::config::{
        installed_daemon_path, prev_daemon_path, write_atomic_file, BUILD_HASH,
    };
    use crate::sys::util::now_ms;
    use base64::Engine;
    use std::env;
    use std::os::unix::fs::PermissionsExt;
    use std::path::Path;
    use std::time::Instant;

    fn lock_env() -> std::sync::MutexGuard<'static, ()> {
        crate::sys::failpoint::env_lock()
    }

    fn make_temp_dir(prefix: &str) -> crate::sys::util::TempDirGuard {
        crate::sys::util::TempDirGuard::new(prefix)
    }

    fn write_fake_daemon_script(path: &Path, hash: &str, version: &str) {
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent).unwrap();
        }
        let script = format!(
            "#!/bin/sh\nif [ \"$1\" = \"version\" ] && [ \"$2\" = \"--hash-only\" ]; then\n  echo \"{hash}\"\n  exit 0\nfi\nif [ \"$1\" = \"version\" ]; then\n  echo \"{version} {hash}\"\n  exit 0\nfi\nexit 0\n"
        );
        write_atomic_file(path, script.as_bytes(), 0o755).unwrap();
    }

    #[test]
    fn validate_version_tag_accepts_valid_and_rejects_malicious() {
        assert_eq!(validate_version_tag("latest").unwrap(), "latest");
        assert_eq!(validate_version_tag("  latest  ").unwrap(), "latest");
        assert_eq!(
            validate_version_tag("v0.3.42-abcdef1").unwrap(),
            "v0.3.42-abcdef1"
        );
        assert_eq!(
            validate_version_tag("v0.3.123-0123456789abcdef0123456789abcdef01234567-preview")
                .unwrap(),
            "v0.3.123-0123456789abcdef0123456789abcdef01234567-preview"
        );

        for bad in [
            "",
            "   ",
            "v0.3.1",
            "v0.3.1-abc",
            "v0.3.1-ABCDEF1",
            "v0.3.1-abcdef1-beta",
            "../v0.3.1-abcdef1",
            "v0.3.1-abcdef1/evil",
            "https://evil.example/bin",
            "v0.3.1-abcdef1?foo=bar",
            "v0.3.1-abcdef1;rm -rf /",
        ] {
            assert!(
                validate_version_tag(bad).is_err(),
                "expected tag '{bad}' to be rejected"
            );
        }
    }

    #[test]
    fn resolve_release_urls_builds_github_and_enforces_https() {
        let latest =
            resolve_release_urls_with_base("latest", "agentsterm-daemon-linux-x86_64", None, false)
                .unwrap();
        assert_eq!(
            latest.bin_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64"
        );
        assert_eq!(
            latest.sha_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64.sha256"
        );
        assert_eq!(
            latest.sig_url,
            "https://github.com/AppEvol/agents-term/releases/latest/download/agentsterm-daemon-linux-x86_64.sha256.sig"
        );
        assert!(!latest.is_custom_loopback_http);

        let tag = resolve_release_urls_with_base(
            "v0.3.99-1234abc-preview",
            "agentsterm-daemon-linux-aarch64",
            None,
            false,
        )
        .unwrap();
        assert_eq!(
            tag.bin_url,
            "https://github.com/AppEvol/agents-term/releases/download/v0.3.99-1234abc-preview/agentsterm-daemon-linux-aarch64"
        );
        assert_eq!(
            tag.sig_url,
            "https://github.com/AppEvol/agents-term/releases/download/v0.3.99-1234abc-preview/agentsterm-daemon-linux-aarch64.sha256.sig"
        );

        // Plain HTTP is rejected by default even for loopback.
        assert!(resolve_release_urls_with_base(
            "v0.3.99-1234abc",
            "agentsterm-daemon-linux-x86_64",
            Some("http://127.0.0.1:18080/"),
            false,
        )
        .is_err());

        // Loopback HTTP is accepted only with the explicit test opt-in.
        let loopback = resolve_release_urls_with_base(
            "v0.3.99-1234abc",
            "agentsterm-daemon-linux-x86_64",
            Some("http://127.0.0.1:18080/"),
            true,
        )
        .unwrap();
        assert_eq!(
            loopback.bin_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64"
        );
        assert_eq!(
            loopback.sha_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64.sha256"
        );
        assert_eq!(
            loopback.sig_url,
            "http://127.0.0.1:18080/agentsterm-daemon-linux-x86_64.sha256.sig"
        );
        assert!(loopback.is_custom_loopback_http);

        // IPv6 loopback and localhost also work with opt-in.
        assert!(validate_release_base_url("http://[::1]:18080/rel", true).is_ok());
        assert!(validate_release_base_url("http://localhost:8080", true).is_ok());

        // Non-loopback HTTP, userinfo tricks, non-HTTPS schemes, and flag injection are rejected
        // even when allow_insecure_http is true.
        for bad in [
            "http://example.com/releases",
            "http://127.0.0.1.evil.com/releases",
            "http://127.0.0.1:80@evil.com/releases",
            "http://localhost@evil.com/releases",
            "http://[::1]@evil.com/releases",
            "http://127.0.0.1:0/releases",
            "https://user@evil.com/releases",
            "file:///tmp/releases",
            "ftp://example.com/releases",
            "--output=/tmp/evil",
            "https://example.com/has space",
            "https://example.com/releases?foo=bar",
            "https://example.com/releases#frag",
            "",
        ] {
            assert!(
                validate_release_base_url(bad, true).is_err(),
                "expected base URL '{bad}' to be rejected"
            );
        }
    }

    #[test]
    fn ed25519_signature_and_key_resolution_enforcement() {
        use ed25519_dalek::{Signer, SigningKey};

        // Compiled-in production public key must always parse cleanly.
        let prod_key = resolve_release_verifying_key(false, None).unwrap();

        // Generate a deterministic test keypair.
        let signing_key = SigningKey::from_bytes(&[7u8; 32]);
        let verifying_key = signing_key.verifying_key();
        let mut spki = Vec::with_capacity(44);
        spki.extend_from_slice(&ED25519_SPKI_PREFIX);
        spki.extend_from_slice(verifying_key.as_bytes());
        let spki_b64 = base64::engine::general_purpose::STANDARD.encode(&spki);
        let pem = format!("-----BEGIN PUBLIC KEY-----\n{spki_b64}\n-----END PUBLIC KEY-----\n");

        // Test pubkey override is forbidden on HTTPS / production URLs.
        assert!(resolve_release_verifying_key(false, Some(&spki_b64)).is_err());
        // Allowed only in custom loopback HTTP test mode.
        assert_eq!(
            resolve_release_verifying_key(true, Some(&spki_b64)).unwrap(),
            verifying_key
        );
        assert_eq!(parse_ed25519_public_key(&pem).unwrap(), verifying_key);

        // 64-character hex and 32-byte raw base64 public keys must decode identically,
        // while malformed hex or unexpected lengths must fail.
        let hex_key: String = verifying_key
            .to_bytes()
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(parse_ed25519_public_key(&hex_key).unwrap(), verifying_key);
        assert!(parse_ed25519_public_key(&"z".repeat(64)).is_err());

        let raw_b64 = base64::engine::general_purpose::STANDARD.encode(verifying_key.to_bytes());
        assert_eq!(parse_ed25519_public_key(&raw_b64).unwrap(), verifying_key);
        let bad_len_b64 = base64::engine::general_purpose::STANDARD.encode([0u8; 31]);
        assert!(parse_ed25519_public_key(&bad_len_b64).is_err());

        let sha_bytes =
            b"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa  agentsterm-daemon-linux-x86_64\n";
        let mut payload = Vec::new();
        payload.extend_from_slice(RELEASE_SIGNATURE_DOMAIN_PREFIX);
        payload.extend_from_slice(sha_bytes);
        let sig = signing_key.sign(&payload);
        let sig_b64 = format!(
            "{}\n",
            base64::engine::general_purpose::STANDARD.encode(sig.to_bytes())
        );

        assert!(verify_sha256_signature(sha_bytes, &sig_b64, &verifying_key).is_ok());
        // Wrong key fails.
        assert!(verify_sha256_signature(sha_bytes, &sig_b64, &prod_key).is_err());
        // Tampered checksum fails.
        let tampered =
            b"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb  agentsterm-daemon-linux-x86_64\n";
        assert!(verify_sha256_signature(tampered, &sig_b64, &verifying_key).is_err());
        // Missing domain prefix (raw signature over sha_bytes alone) fails.
        let raw_sig = signing_key.sign(sha_bytes);
        let raw_sig_b64 = base64::engine::general_purpose::STANDARD.encode(raw_sig.to_bytes());
        assert!(verify_sha256_signature(sha_bytes, &raw_sig_b64, &verifying_key).is_err());
        // Empty or truncated signature fails.
        assert!(verify_sha256_signature(sha_bytes, "", &verifying_key).is_err());
        assert!(verify_sha256_signature(sha_bytes, "AAAA", &verifying_key).is_err());
    }

    #[test]
    fn verify_staged_binary_inspects_bytes_without_chmod_or_execution() {
        let dir = make_temp_dir("agentsterm-no-exec-verify");
        let sentinel = dir.join("pwned");
        let expected = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        let wrong = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

        // Malicious script that would create a sentinel file and print the expected hash if executed.
        let malicious = dir.join("malicious-daemon");
        let script = format!(
            "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{wrong}:END\ntouch \"{}\"\necho \"{expected}\"\n",
            sentinel.display()
        );
        fs::write(&malicious, script.as_bytes()).unwrap();
        fs::set_permissions(&malicious, fs::Permissions::from_mode(0o600)).unwrap();

        let err = verify_staged_binary(&malicious, Some(expected)).unwrap_err();
        assert!(err.contains("does not match expected hash"), "err: {err}");
        assert!(
            !sentinel.exists(),
            "downloaded binary MUST NEVER be executed during verification"
        );
        let mode = fs::metadata(&malicious).unwrap().permissions().mode() & 0o777;
        assert_eq!(
            mode, 0o600,
            "downloaded binary MUST NOT be chmod +x during verification"
        );

        // Matching embedded marker succeeds without executing or chmod +x.
        let matching = dir.join("matching-daemon");
        let matching_script = format!(
            "#!/bin/sh\n# AGENTSTERM_BUILD_HASH_V1:{expected}:END\ntouch \"{}\"\n",
            sentinel.display()
        );
        fs::write(&matching, matching_script.as_bytes()).unwrap();
        fs::set_permissions(&matching, fs::Permissions::from_mode(0o600)).unwrap();

        assert_eq!(
            verify_staged_binary(&matching, Some(expected)).unwrap(),
            expected
        );
        assert!(
            !sentinel.exists(),
            "matching binary MUST NOT be executed during verify"
        );
        assert_eq!(
            fs::metadata(&matching).unwrap().permissions().mode() & 0o777,
            0o600
        );

        // Missing or conflicting markers are rejected.
        let no_marker = dir.join("no-marker");
        fs::write(&no_marker, b"#!/bin/sh\necho hi\n").unwrap();
        assert!(verify_staged_binary(&no_marker, None).is_err());

        let conflicting = dir.join("conflicting");
        fs::write(
            &conflicting,
            format!(
                "AGENTSTERM_BUILD_HASH_V1:{expected}:END\nAGENTSTERM_BUILD_HASH_V1:{wrong}:END\n"
            ),
        )
        .unwrap();
        assert!(verify_staged_binary(&conflicting, None).is_err());

        // Real compiled test binary embeds its own BUILD_HASH marker cleanly.
        let self_bytes = fs::read(env::current_exe().unwrap()).unwrap();
        assert_eq!(
            extract_embedded_build_hash_from_bytes(&self_bytes).unwrap(),
            BUILD_HASH
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn sha256_parsing_and_file_hashing() {
        let dir = make_temp_dir("agentsterm-sha256-unit");
        let file = dir.join("payload.bin");
        fs::write(&file, b"hello agentsterm\n").unwrap();
        let digest = compute_file_sha256(&file).unwrap();
        let expected_hello: String = <sha2::Sha256 as sha2::Digest>::digest(b"hello agentsterm\n")
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(digest, expected_hello);
        let empty_file = dir.join("empty.bin");
        fs::write(&empty_file, b"").unwrap();
        assert_eq!(
            compute_file_sha256(&empty_file).unwrap(),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );

        let parsed = parse_sha256_file_for_asset(
            &format!(
                "  {}  agentsterm-daemon-linux-x86_64\n",
                digest.to_uppercase()
            ),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .unwrap();
        assert_eq!(parsed, digest);

        // Mismatched asset filename, missing filename, or extra lines must fail.
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}  agentsterm-daemon-linux-aarch64\n"),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .is_err());
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}\n"),
            Some("agentsterm-daemon-linux-x86_64")
        )
        .is_err());
        assert!(parse_sha256_file_for_asset(
            &format!("{digest}  agentsterm-daemon-linux-x86_64\n{digest}  extra\n"),
            Some("agentsterm-daemon-linux-x86_64"),
        )
        .is_err());

        assert!(parse_sha256_file("").is_err());
        assert!(parse_sha256_file("not-a-sha256  file").is_err());
        assert!(parse_sha256_file("deadbeef  file").is_err());

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn anti_clobber_prev_backup_preserves_known_good_binary() {
        let _guard = lock_env();
        let tmp_home = make_temp_dir("agentsterm-anticlobber");
        let prev_env = env::var("AGENTSTERM_HOME").ok();
        env::set_var("AGENTSTERM_HOME", &tmp_home);

        let hash_v1 = "1111111111111111111111111111111111111111";
        let hash_v2 = "2222222222222222222222222222222222222222";
        let hash_v3 = "3333333333333333333333333333333333333333";

        // Install healthy v1.
        write_fake_daemon_script(&installed_daemon_path(), hash_v1, "0.3.0");

        // Replacing v1 with the same hash must NOT create/clobber .prev.
        backup_current_binary_if_healthy(hash_v1).unwrap();
        assert!(!prev_daemon_path().exists());

        // Replacing healthy v1 with v2 saves v1 to .prev + update-prev.json.
        backup_current_binary_if_healthy(hash_v2).unwrap();
        assert!(prev_daemon_path().is_file());
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v1);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v1);

        // Simulate v2 installed while update-pending.json is still present (unconfirmed):
        // attempting another backup must NOT clobber .prev (must keep v1!).
        write_fake_daemon_script(&installed_daemon_path(), hash_v2, "0.3.1");
        write_pending_update(&PendingUpdate {
            target_hash: hash_v2.to_string(),
            previous_hash: Some(hash_v1.to_string()),
            started_at: now_ms(),
            attempts: 1,
        })
        .unwrap();
        backup_current_binary_if_healthy(hash_v3).unwrap();
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v1);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v1);

        // Once update-pending.json is cleared (v2 confirmed healthy), updating to v3 saves v2 to .prev.
        clear_pending_update();
        backup_current_binary_if_healthy(hash_v3).unwrap();
        assert_eq!(query_binary_hash(&prev_daemon_path()).unwrap(), hash_v2);
        assert_eq!(read_prev_meta().unwrap().build_hash, hash_v2);

        match prev_env {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        let _ = fs::remove_dir_all(&tmp_home);
    }

    #[test]
    fn repeated_atomic_copy_or_link_same_inode_leaves_no_temp_files() {
        let dir = make_temp_dir("agentsterm-hardlink-repeat");
        let src = dir.join("agentsterm-daemon.prev");
        let dest = dir.join("agentsterm-daemon");
        fs::write(&src, b"#!/bin/sh\necho ok\n").unwrap();
        fs::set_permissions(&src, fs::Permissions::from_mode(0o755)).unwrap();

        atomic_copy_or_link(&src, &dest, 0o755).unwrap();
        atomic_copy_or_link(&src, &dest, 0o755).unwrap();

        let entries: Vec<String> = fs::read_dir(&dir)
            .unwrap()
            .flatten()
            .map(|e| e.file_name().to_string_lossy().to_string())
            .collect();
        assert!(
            !entries.iter().any(|n| n.contains(".tmp.")),
            "unexpected leaked temp files: {entries:?}"
        );
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn run_command_with_timeout_enforces_timeout_without_pipe_deadlock() {
        let mut cmd = Command::new("sh");
        cmd.args(["-c", "head -c 131072 /dev/zero | tr '\\0' 'x'; sleep 30"]);
        let started = Instant::now();
        let err = run_command_with_timeout(cmd, Duration::from_millis(250), "testing timeout")
            .unwrap_err();
        assert!(err.contains("Timed out"), "unexpected error: {err}");
        assert!(
            started.elapsed() < Duration::from_secs(5),
            "timeout took too long: {:?}",
            started.elapsed()
        );
    }

    #[test]
    fn probe_host_for_bind_host_remaps_ipv4_and_ipv6_wildcards() {
        assert_eq!(cli::probe_host_for_bind_host("0.0.0.0"), "127.0.0.1");
        assert_eq!(cli::probe_host_for_bind_host(" 0.0.0.0 "), "127.0.0.1");
        assert_eq!(cli::probe_host_for_bind_host("::"), "::1");
        assert_eq!(cli::probe_host_for_bind_host("[::]"), "::1");
        assert_eq!(cli::probe_host_for_bind_host("  [::]  "), "::1");
        assert_eq!(cli::probe_host_for_bind_host("127.0.0.1"), "127.0.0.1");
        assert_eq!(cli::probe_host_for_bind_host("::1"), "::1");
        assert_eq!(cli::probe_host_for_bind_host("[::1]"), "[::1]");
        assert_eq!(cli::probe_host_for_bind_host("100.64.0.1"), "100.64.0.1");
        assert_eq!(
            cli::probe_host_for_bind_host("my-vm.ts.net"),
            "my-vm.ts.net"
        );
    }

    #[test]
    fn stop_stuck_daemon_for_this_home_ignores_unrelated_and_unlocked_pids() {
        use std::process::Stdio;
        let _guard = lock_env();
        let tmp_home = make_temp_dir("agentsterm-stop-stuck");
        let prev_env = env::var_os("AGENTSTERM_HOME");
        env::set_var("AGENTSTERM_HOME", &tmp_home);

        let mut sleeper = Command::new(
            crate::sys::config::resolve_system_binary("sleep")
                .unwrap_or_else(|| "/bin/sleep".into()),
        )
        .arg("30")
        .env("AGENTSTERM_HOME", &tmp_home)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn sleep");
        let sleeper_pid = sleeper.id();
        fs::write(tmp_home.join("daemon.pid"), format!("{sleeper_pid}\n")).unwrap();
        fs::write(tmp_home.join("daemon.lock"), format!("{sleeper_pid}\n")).unwrap();

        staging::stop_stuck_daemon_for_this_home();

        assert!(
            sleeper.try_wait().unwrap().is_none(),
            "stop_stuck_daemon_for_this_home must never kill an unrelated process"
        );
        let _ = sleeper.kill();
        let _ = sleeper.wait();

        match prev_env {
            Some(v) => env::set_var("AGENTSTERM_HOME", v),
            None => env::remove_var("AGENTSTERM_HOME"),
        }
        let _ = fs::remove_dir_all(&tmp_home);
    }

    fn zombie_children_matching_comm(parent_pid: u32, target_comm: &str) -> Vec<String> {
        let mut zombies = Vec::new();
        let Ok(rd) = fs::read_dir("/proc") else {
            return zombies;
        };
        for entry in rd.flatten() {
            let name = entry.file_name();
            let Some(pid_str) = name.to_str() else {
                continue;
            };
            if !pid_str.bytes().all(|b| b.is_ascii_digit()) {
                continue;
            }
            let Ok(stat) = fs::read_to_string(entry.path().join("stat")) else {
                continue;
            };
            let Some(lparen) = stat.find('(') else {
                continue;
            };
            let Some(rparen) = stat.rfind(')') else {
                continue;
            };
            let comm = &stat[lparen + 1..rparen];
            let after = stat.get(rparen + 2..).unwrap_or("");
            let mut fields = after.split_whitespace();
            let state = fields.next().unwrap_or("");
            let ppid = fields.next().and_then(|s| s.parse::<u32>().ok());
            if ppid == Some(parent_pid) && state == "Z" && comm == target_comm {
                zombies.push(format!("pid={pid_str} comm={comm}"));
            }
        }
        zombies
    }

    #[test]
    fn spawn_fully_detached_runs_command_and_leaves_no_zombie_children() {
        use std::process::Stdio;
        let _guard = lock_env();
        let dir = make_temp_dir("agentsterm-detached-ok");
        let marker = dir.join("marker.txt");
        let my_pid = std::process::id();
        let self_comm = fs::read_to_string("/proc/self/comm")
            .unwrap_or_default()
            .trim()
            .to_string();

        let mut cmd = Command::new("/bin/sh");
        cmd.args([
            "-c",
            "printf '%s %s\\n' \"$$\" \"$PPID\" > \"$1.tmp\" && mv \"$1.tmp\" \"$1\"",
            "--",
        ])
        .arg(&marker)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

        staging::spawn_fully_detached(&mut cmd).expect("spawn_fully_detached should succeed");

        let deadline = Instant::now() + Duration::from_secs(5);
        while !marker.is_file() && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        let content = fs::read_to_string(&marker).expect("detached command should write marker");
        let mut parts = content.split_whitespace();
        let grandchild_pid: u32 = parts
            .next()
            .expect("grandchild pid")
            .parse()
            .expect("valid pid");
        let grandchild_ppid: u32 = parts
            .next()
            .expect("grandchild ppid")
            .parse()
            .expect("valid ppid");

        assert_ne!(
            grandchild_ppid, my_pid,
            "detached grandchild must be reparented away from caller"
        );

        // Wait for PID 1 / subreaper to reap the exited grandchild completely.
        let proc_dir = PathBuf::from(format!("/proc/{grandchild_pid}"));
        let reap_deadline = Instant::now() + Duration::from_secs(2);
        while proc_dir.exists() && Instant::now() < reap_deadline {
            std::thread::sleep(Duration::from_millis(10));
        }
        assert!(
            !proc_dir.exists(),
            "grandchild pid {grandchild_pid} should be reaped, not left as a zombie"
        );

        // Confirm the grandchild is not a child of this process (waitpid returns ECHILD).
        let mut status: libc::c_int = 0;
        let rc =
            unsafe { libc::waitpid(grandchild_pid as libc::pid_t, &mut status, libc::WNOHANG) };
        assert_eq!(rc, -1, "grandchild must not be waitable by original parent");
        assert_eq!(
            std::io::Error::last_os_error().raw_os_error(),
            Some(libc::ECHILD)
        );

        if !self_comm.is_empty() {
            let leaked = zombie_children_matching_comm(my_pid, &self_comm);
            assert!(
                leaked.is_empty(),
                "intermediate double-fork child leaked as zombie: {leaked:?}"
            );
        }

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn spawn_fully_detached_propagates_exec_error_without_leaking_zombie() {
        use std::process::Stdio;
        let _guard = lock_env();
        let my_pid = std::process::id();
        let self_comm = fs::read_to_string("/proc/self/comm")
            .unwrap_or_default()
            .trim()
            .to_string();

        for _ in 0..5 {
            let mut cmd = Command::new("/nonexistent/agentsterm-definitely-missing-binary");
            cmd.stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null());
            let err = staging::spawn_fully_detached(&mut cmd)
                .expect_err("exec of missing binary must fail");
            assert_eq!(err.kind(), std::io::ErrorKind::NotFound);
        }

        if !self_comm.is_empty() {
            let leaked = zombie_children_matching_comm(my_pid, &self_comm);
            assert!(
                leaked.is_empty(),
                "failed spawn_fully_detached leaked zombie intermediate child: {leaked:?}"
            );
        }
    }

    #[test]
    fn release_url_asset_and_build_hash_boundary_guards() {
        // Userinfo / query / fragment in release URL authority must be rejected.
        assert!(validate_release_base_url("http://user@127.0.0.1:7500", true).is_err());
        assert!(validate_release_base_url("https://user@example.com/releases", false).is_err());

        // Platform asset name must match the current Linux architecture.
        let expected_asset = match env::consts::ARCH {
            "x86_64" => "agentsterm-daemon-linux-x86_64",
            "aarch64" => "agentsterm-daemon-linux-aarch64",
            other => panic!("unexpected test arch {other}"),
        };
        assert_eq!(verify::release_asset_name().unwrap(), expected_asset);

        // Embedded build hash extraction boundary conditions: exact length, 1-byte short,
        // trailing marker, and missing :END terminator.
        let hash = "0123456789abcdef0123456789abcdef01234567";
        let exact = format!("AGENTSTERM_BUILD_HASH_V1:{hash}:END");
        assert_eq!(
            extract_embedded_build_hash_from_bytes(exact.as_bytes()).unwrap(),
            hash
        );
        assert!(
            extract_embedded_build_hash_from_bytes(&exact.as_bytes()[..exact.len() - 1]).is_err()
        );
        let with_prefix = format!("prefix-bytes-{exact}");
        assert_eq!(
            extract_embedded_build_hash_from_bytes(with_prefix.as_bytes()).unwrap(),
            hash
        );
        let bad_suffix = format!("AGENTSTERM_BUILD_HASH_V1:{hash}:BAD");
        assert!(extract_embedded_build_hash_from_bytes(bad_suffix.as_bytes()).is_err());
    }
}

#[cfg(test)]
mod crash_tests;
