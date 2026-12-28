#!/usr/bin/env python3
"""Docker VM E2E tests for SSH bootstrap, CLI lifecycle, crash recovery, and systemd install."""

from __future__ import annotations

import json
import time
import unittest
import urllib.parse

import vm_harness


class LifecycleDockerVmE2ETest(vm_harness.BaseDockerVmTest):
    """Bootstrap, CLI lifecycle, restart/crash recovery, and systemd --user install E2E tests."""

    def test_01_ssh_bootstrap_distro_environment_and_idempotency(self) -> None:
        prof = self.profile()
        if prof.expect_no_git:
            self.assertNotEqual(self.docker_exec("command -v git").returncode, 0)
        if prof.expect_no_python:
            self.assertNotEqual(self.docker_exec("command -v python3").returncode, 0)
        if prof.expect_no_curl:
            self.assertNotEqual(self.docker_exec("command -v curl").returncode, 0)
            self.assertEqual(self.docker_exec("command -v wget").returncode, 0)
        if prof.expect_musl:
            os_rel = self.docker_exec("cat /etc/os-release").stdout.lower()
            self.assertIn("alpine", os_rel)

        # First bootstrap over real SSH.
        res1 = self.ssh_exec(vm_harness.build_rust_bootstrap_command(self.daemon_port))
        self.assertEqual(res1.returncode, 0, f"SSH bootstrap failed:\nSTDOUT:\n{res1.stdout}\nSTDERR:\n{res1.stderr}")
        match = vm_harness.PAIRING_URI_RE.search(res1.stdout + "\n" + res1.stderr)
        assert match is not None, f"No pairing URI in bootstrap output:\n{res1.stdout}"
        params = urllib.parse.parse_qs(urllib.parse.urlparse(match.group(0)).query)
        type(self).token = params["token"][0]

        st, info = self.api("GET", "/api/info")
        self.assertEqual(st, 200)
        self.assertEqual(info["hostname"], "docker-e2e-vm")
        self.assertEqual(info["runtime"], "rust")
        self.assertEqual(info["buildHash"], self.binary_hash)
        self.assertEqual(info["commit"], self.binary_hash)
        self.assertEqual(info["defaultCwd"], "/home/vmuser")
        self.assertIn("live-debugging.md", info["defaultSystemPrompt"])
        self.assertIn("agents_term_app_cli", info["defaultSystemPrompt"])
        self.assertIn("close this tab", info["defaultSystemPromptFullAccess"])
        agent_types = {a["type"]: a for a in info["agents"]}
        for kind in ("agy", "claude", "codex", "shell"):
            self.assertIn(kind, agent_types)
            self.assertTrue(agent_types[kind]["available"], f"Agent {kind} should be available")

        # Verify unified ~/.agents-term/ layout: embedded doc, bin symlink, lock, and strict permissions.
        self.assertEqual(self.docker_exec("test -f ~/.agents-term/live-debugging.md").returncode, 0)
        self.assertEqual(self.docker_exec("test -L ~/.agents-term/bin/agents_term_app_cli").returncode, 0)
        self.assertEqual(
            self.docker_exec("readlink ~/.agents-term/bin/agents_term_app_cli").stdout.strip(),
            "agentsterm-daemon",
        )
        self.assertEqual(self.docker_exec("test -f ~/.agents-term/daemon.lock").returncode, 0)
        perms = self.docker_exec(
            "stat -c '%a' ~/.agents-term ~/.agents-term/config.json ~/.agents-term/daemon.lock"
        ).stdout.split()
        self.assertEqual(perms, ["700", "600", "600"])

        pid_before = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
        self.assertTrue(pid_before.isdigit())

        # Second SSH bootstrap skips download and preserves live daemon PID.
        res2 = self.ssh_exec(vm_harness.build_rust_bootstrap_command(self.daemon_port))
        self.assertEqual(res2.returncode, 0, res2.stdout + res2.stderr)
        self.assertIn("already matches release SHA-256", res2.stdout)
        self.assertIn("skipping restart to preserve live turns", res2.stdout)
        pid_after = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
        self.assertEqual(pid_before, pid_after)

        # Verify reboot persistence handling matches distro capabilities.
        if prof.expect_cron is True:
            cron_out = self.docker_exec("crontab -l").stdout
            self.assertIn("@reboot", cron_out)
            self.assertIn("ensure-running", cron_out)
            self.assertIn("will survive reboots", res1.stdout)
        elif prof.expect_cron is False:
            self.assertIn("will NOT survive a reboot", res1.stdout)

    def test_02_bootstrap_sha256_mismatch_and_tailscale_failure_guards(self) -> None:
        self.ensure_bootstrapped()

        # 1. Tampered SHA-256 mirror (with valid signature so it reaches SHA-256 verification)
        # must fail with exit code 3 and leave installed binary untouched.
        sha_before = self.docker_exec(
            "sha256sum ~/.agents-term/bin/agentsterm-daemon | awk '{print $1}'"
        ).stdout.strip()
        bad_port = 18089
        arch = self.docker_exec(
            'case "$(uname -m)" in x86_64|amd64) echo x86_64;; aarch64|arm64) echo aarch64;; esac'
        ).stdout.strip()
        asset = f"agentsterm-daemon-linux-{arch}"
        bad_sha_text = f"{'0' * 64}  {asset}\n"
        bad_sha_sig = self.sign_sha256_text(bad_sha_text)
        self.docker_exec(
            f"rm -rf /tmp/bad-release && mkdir -p /tmp/bad-release && "
            f"cp /opt/agentsterm-release/{asset} /tmp/bad-release/ && "
            f"printf '%s' '{bad_sha_text}' > /tmp/bad-release/{asset}.sha256 && "
            f"printf '%s' '{bad_sha_sig}' > /tmp/bad-release/{asset}.sha256.sig",
            user="root",
        )
        # Spin up temporary HTTP server for tampered artifacts inside the container.
        self.docker_exec(
            f"if command -v httpd >/dev/null 2>&1 && httpd --help 2>&1 | grep -qi busybox; then "
            f"  httpd -p 127.0.0.1:{bad_port} -h /tmp/bad-release; "
            f"elif command -v busybox >/dev/null 2>&1 && busybox httpd --help >/dev/null 2>&1; then "
            f"  busybox httpd -p 127.0.0.1:{bad_port} -h /tmp/bad-release; "
            f"else "
            f"  nohup python3 -m http.server {bad_port} --bind 127.0.0.1 --directory /tmp/bad-release >/dev/null 2>&1 & "
            f"fi",
            user="root",
        )
        time.sleep(0.3)
        bad_cmd = vm_harness.build_rust_bootstrap_command(
            self.daemon_port,
            env_override={"AGENTSTERM_RELEASE_BASE_URL": f"http://127.0.0.1:{bad_port}"},
        )
        bad_res = self.ssh_exec(bad_cmd)
        self.assertEqual(bad_res.returncode, 3, f"Expected exit 3 on SHA mismatch:\n{bad_res.stdout}\n{bad_res.stderr}")
        self.assertIn("SHA-256 mismatch", bad_res.stderr)
        sha_after = self.docker_exec("sha256sum ~/.agents-term/bin/agentsterm-daemon | awk '{print $1}'").stdout.strip()
        self.assertEqual(sha_before, sha_after)

        # 2. Tailscale down without --host must exit 3; explicit --host must still succeed.
        try:
            self.docker_exec("touch /tmp/tailscale-down", user="root")
            no_host_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon install --port {self.daemon_port}"
            )
            self.assertEqual(no_host_res.returncode, 3, no_host_res.stdout + no_host_res.stderr)
            self.assertIn("Tailscale", no_host_res.stderr)

            with_host_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon install --host 127.0.0.1 --port {self.daemon_port}"
            )
            self.assertEqual(with_host_res.returncode, 0, with_host_res.stdout + with_host_res.stderr)
        finally:
            self.docker_exec("rm -f /tmp/tailscale-down", user="root")

    def test_04_cli_subcommands_ensure_running_pairing_and_token_rotation(self) -> None:
        self.ensure_bootstrapped()

        # version & version --hash-only
        ver = self.docker_exec("$HOME/.agents-term/bin/agentsterm-daemon version")
        self.assertEqual(ver.returncode, 0)
        self.assertIn(self.binary_hash, ver.stdout)
        hash_only = self.docker_exec("$HOME/.agents-term/bin/agentsterm-daemon version --hash-only")
        self.assertEqual(hash_only.returncode, 0)
        self.assertEqual(hash_only.stdout.strip(), self.binary_hash)

        # pairing prints active host/port/token URI
        pair = self.docker_exec("$HOME/.agents-term/bin/agentsterm-daemon pairing")
        self.assertEqual(pair.returncode, 0)
        self.assertIn(f"token={self.token}", pair.stdout)

        # Create a persistence marker tab before testing stop/ensure-running/token rotation.
        st, created = self.api("POST", "/api/tabs", {"agent": "claude", "title": "Persist Across Lifecycle"})
        self.assertEqual(st, 200)
        marker_tab_id = created["tab"]["id"]
        self.assertEqual(
            self.api("POST", f"/api/tabs/{marker_tab_id}/messages", {"text": "E2E_TOKEN_SURVIVED_LIFECYCLE"})[0], 200
        )
        self.wait_for_tab_idle(marker_tab_id)

        # ensure-running while already running is a no-op (PID unchanged).
        pid1 = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
        er1 = self.docker_exec(
            f"$HOME/.agents-term/bin/agentsterm-daemon ensure-running --host 127.0.0.1 --port {self.daemon_port}"
        )
        self.assertEqual(er1.returncode, 0, er1.stdout + er1.stderr)
        pid2 = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
        self.assertEqual(pid1, pid2)

        # Stop daemon via SIGTERM, then use ensure-running to revive it cleanly.
        self.docker_exec("kill -TERM $(cat ~/.agents-term/daemon.pid)")
        deadline = time.time() + 6
        while time.time() < deadline:
            if self.docker_exec(f"kill -0 {pid1} 2>/dev/null").returncode != 0:
                break
            time.sleep(0.1)
        self.assertNotEqual(self.docker_exec(f"kill -0 {pid1} 2>/dev/null").returncode, 0)

        er2 = self.docker_exec(
            f"$HOME/.agents-term/bin/agentsterm-daemon ensure-running --host 127.0.0.1 --port {self.daemon_port}"
        )
        self.assertEqual(er2.returncode, 0, er2.stdout + er2.stderr)
        self.wait_for_daemon_healthy()
        pid3 = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
        self.assertNotEqual(pid1, pid3)

        # Verify marker tab survived stop + ensure-running.
        st, msgs_resp = self.api("GET", f"/api/tabs/{marker_tab_id}/messages")
        self.assertEqual(st, 200)
        self.assertTrue(any("E2E_TOKEN_SURVIVED_LIFECYCLE" in m.get("text", "") for m in msgs_resp["messages"]))

        # Rotate token + restart daemon: old token must fail with 401, new token succeeds.
        old_token = self.token
        rot = self.docker_exec(
            f"$HOME/.agents-term/bin/agentsterm-daemon rotate-token --host 127.0.0.1 --port {self.daemon_port}"
        )
        self.assertEqual(rot.returncode, 0, rot.stdout + rot.stderr)
        rot_match = vm_harness.PAIRING_URI_RE.search(rot.stdout)
        assert rot_match is not None, rot.stdout
        new_token = urllib.parse.parse_qs(urllib.parse.urlparse(rot_match.group(0)).query)["token"][0]
        self.assertNotEqual(old_token, new_token)

        restart = self.docker_exec(
            f"$HOME/.agents-term/bin/agentsterm-daemon install --host 127.0.0.1 --port {self.daemon_port} --force-restart"
        )
        self.assertEqual(restart.returncode, 0, restart.stdout + restart.stderr)
        type(self).token = new_token

        self.assertEqual(self.api("GET", "/api/info", token=old_token)[0], 401)
        self.assertEqual(self.api("GET", "/api/info", token=new_token)[0], 200)
        st, msgs_after_rot = self.api("GET", f"/api/tabs/{marker_tab_id}/messages")
        self.assertEqual(st, 200)
        self.assertTrue(any("SURVIVED_LIFECYCLE" in m.get("text", "") for m in msgs_after_rot["messages"]))
        self.assertEqual(self.api("DELETE", f"/api/tabs/{marker_tab_id}")[0], 200)

    def test_11_issues_61_62_graceful_restart_and_sigkill_crash_recovery(self) -> None:
        self.ensure_bootstrapped()

        st, created = self.api(
            "POST",
            "/api/tabs",
            {"agent": "claude", "title": "MidTurn Restart", "cwd": "/home/vmuser"},
        )
        self.assertEqual(st, 200)
        tab_id = created["tab"]["id"]
        try:
            # Part A: Graceful restart (--force-restart / SIGTERM) mid-turn.
            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "SLOW_TURN check #62"})[0], 200)

            deadline = time.time() + 5
            saved_ref = None
            while time.time() < deadline:
                raw = self.docker_exec("cat ~/.agents-term/agents_tabs/tabs.jsonl").stdout
                if raw.strip():
                    for line in raw.splitlines():
                        if not line.strip():
                            continue
                        tab = json.loads(line)
                        if tab.get("id") == tab_id and isinstance(tab.get("sessionRef"), dict):
                            saved_ref = tab["sessionRef"].get("value")
                            if saved_ref:
                                break
                    if saved_ref:
                        break
                time.sleep(0.1)
            self.assertEqual(saved_ref, "claude-sess-e2e-1", "Issue #62: sessionRef not persisted mid-turn")
            self.assertEqual(
                self.docker_exec(f"test -f ~/.agents-term/agents_tabs/{tab_id}/messages.jsonl").returncode, 0
            )
            self.assertEqual(self.docker_exec("test -f ~/.agents-term/agents_tabs/workspace.json").returncode, 0)

            restart_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon install --host 127.0.0.1 --port {self.daemon_port} --force-restart"
            )
            self.assertEqual(restart_res.returncode, 0, restart_res.stdout + restart_res.stderr)

            st, resp = self.api("GET", f"/api/tabs/{tab_id}/messages")
            self.assertEqual(st, 200)
            self.assertEqual(resp["tab"]["sessionRef"]["value"], "claude-sess-e2e-1")
            last_msg = resp["messages"][-1]
            self.assertEqual(last_msg["status"], "interrupted")
            self.assertIn("daemon restarted", last_msg.get("error") or "")

            # Part B: Hard SIGKILL crash mid-turn + ensure-running recovery + resumed follow-up!
            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "SLOW_TURN hard crash"})[0], 200)
            time.sleep(0.4)
            pid_now = self.docker_exec("cat ~/.agents-term/daemon.pid").stdout.strip()
            self.docker_exec(f"kill -KILL {pid_now}")
            time.sleep(0.3)

            revive = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon ensure-running --host 127.0.0.1 --port {self.daemon_port}"
            )
            self.assertEqual(revive.returncode, 0, revive.stdout + revive.stderr)
            self.wait_for_daemon_healthy()

            st, after_crash = self.api("GET", f"/api/tabs/{tab_id}/messages")
            self.assertEqual(st, 200)
            self.assertEqual(after_crash["tab"]["status"], "idle")
            self.assertEqual(after_crash["tab"]["sessionRef"]["value"], "claude-sess-e2e-1")
            self.assertEqual(after_crash["messages"][-1]["status"], "interrupted")
            self.assertIn("daemon restarted", after_crash["messages"][-1].get("error") or "")

            # Follow-up message resumes the preserved sessionRef!
            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "Continue after crash"})[0], 200)
            _, resumed_msgs = self.wait_for_tab_idle(tab_id, min_messages=6)
            self.assertIn("resumed=yes", resumed_msgs[-1]["text"])
            self.assertIn("sess=claude-sess-e2e-1", resumed_msgs[-1]["text"])

            # Verify daemon.log has ISO-8601 UTC timestamps (#61).
            daemon_log = self.docker_exec("cat ~/.agents-term/daemon.log").stdout
            self.assertRegex(
                daemon_log, vm_harness.ISO_TS_RE, f"Expected ISO-8601 timestamps in daemon.log:\n{daemon_log}"
            )
        finally:
            self.api("DELETE", f"/api/tabs/{tab_id}")

    def test_12_systemd_user_unit_install_path(self) -> None:
        self.ensure_bootstrapped()

        # Exercise `install`'s systemd --user branch in an isolated scratch HOME + port
        # using tiny fake `systemctl` + `loginctl` shims so we don't disturb the main daemon.
        scratch_port = 17655
        script = f"""
set -eu
SCRATCH=$(mktemp -d /tmp/agentsterm-systemd-e2e.XXXXXX)
trap 'if [ -f "$SCRATCH/svc.pid" ]; then kill "$(cat "$SCRATCH/svc.pid")" 2>/dev/null || true; fi; rm -rf "$SCRATCH"' EXIT
mkdir -p "$SCRATCH/bin" "$SCRATCH/home/.agents-term/bin"
cp "$HOME/.agents-term/bin/agentsterm-daemon" "$SCRATCH/home/.agents-term/bin/agentsterm-daemon"
chmod 755 "$SCRATCH/home/.agents-term/bin/agentsterm-daemon"

cat > "$SCRATCH/bin/loginctl" <<'SH'
#!/bin/sh
if [ "${{1:-}}" = "show-user" ]; then
  echo "yes"
  exit 0
fi
exit 0
SH
chmod 755 "$SCRATCH/bin/loginctl"

cat > "$SCRATCH/bin/systemctl" <<SH
#!/bin/sh
export PATH="/usr/local/bin:/usr/bin:/bin"
echo "\\$*" >> "$SCRATCH/systemctl.log"
case "\\$*" in
  *"show-environment"*) exit 0 ;;
  *"daemon-reload"*|*"enable"*) exit 0 ;;
  *"restart"*)
    if [ -f "$SCRATCH/svc.pid" ]; then kill "\\$(cat "$SCRATCH/svc.pid")" 2>/dev/null || true; fi
    HOME="$SCRATCH/home" "$SCRATCH/home/.agents-term/bin/agentsterm-daemon" serve --host 127.0.0.1 --port {scratch_port} >> "$SCRATCH/svc.log" 2>&1 < /dev/null &
    echo \\$! > "$SCRATCH/svc.pid"
    exit 0
    ;;
esac
exit 0
SH
chmod 755 "$SCRATCH/bin/systemctl"

OUT=$(HOME="$SCRATCH/home" PATH="$SCRATCH/bin" AGENTSTERM_NO_CRON=1 \
  "$SCRATCH/home/.agents-term/bin/agentsterm-daemon" install --host 127.0.0.1 --port {scratch_port})
printf '%s\\n' "$OUT"
grep -q "systemd --user (agentsterm-daemon.service)" <<EOF
$OUT
EOF
grep -q "will survive reboots (systemd --user with linger enabled)" <<EOF
$OUT
EOF
UNIT="$SCRATCH/home/.config/systemd/user/agentsterm-daemon.service"
test -f "$UNIT"
grep -q "ExecStart=$SCRATCH/home/.agents-term/bin/agentsterm-daemon serve --host 127.0.0.1 --port {scratch_port}" "$UNIT"
grep -q "Environment=PATH=%h/.agents-term/bin:" "$UNIT"
grep -q "Restart=always" "$UNIT"
grep -q "daemon-reload" "$SCRATCH/systemctl.log"
grep -q "enable -q agentsterm-daemon.service" "$SCRATCH/systemctl.log"
grep -q "restart agentsterm-daemon.service" "$SCRATCH/systemctl.log"
"""
        res = self.docker_exec(script, timeout=45)
        self.assertEqual(
            res.returncode, 0, f"systemd --user E2E check failed:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}"
        )


if __name__ == "__main__":
    unittest.main()
