#!/usr/bin/env python3
"""Docker VM E2E tests for auth/HTTP/WS security contracts and self-update/rollback."""

from __future__ import annotations

import base64
import gzip
import json
import time
import unittest
import urllib.request
from typing import Optional

import vm_harness


class SecurityAndUpdatesDockerVmE2ETest(vm_harness.BaseDockerVmTest):
    """Auth security, HTTP/WS error contracts, and CLI/HTTP self-update + rollback E2E tests."""

    def test_03_auth_security_and_http_error_contracts(self) -> None:
        self.ensure_bootstrapped()

        # Missing & wrong bearer tokens rejected across REST endpoints.
        for path in ("/api/info", "/api/tabs", "/api/fs", "/api/debug/dumps", "/api/app/status"):
            self.assertEqual(self.api("GET", path, token=None)[0], 401, f"Missing token should 401 on {path}")
            self.assertEqual(self.api("GET", path, token="wrong-token")[0], 401, f"Wrong token should 401 on {path}")

        # WebSocket requires Authorization: Bearer header and rejects query-param ?token=.
        with self.assertRaises(ConnectionError):
            vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", token=None)
        with self.assertRaises(ConnectionError):
            vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws?token=wrong-token", token=None)
        with self.assertRaises(ConnectionError):
            vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, f"/ws?token={self.token}", token=None)
        ws_header = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", token=self.token)
        try:
            self.assertIsNone(ws_header.negotiated_extensions)
            snap = ws_header.recv_json()
            self.assertFalse(ws_header.last_frame_compressed)
            self.assertEqual(snap["type"], "snapshot")
            self.assertEqual(snap["server"]["runtime"], "rust")
        finally:
            ws_header.close()

        ws_deflate = vm_harness.MinimalWsClient(
            "127.0.0.1",
            self.daemon_port,
            "/ws",
            token=self.token,
            permessage_deflate=True,
        )
        try:
            self.assertIsNotNone(ws_deflate.negotiated_extensions)
            assert ws_deflate.negotiated_extensions is not None
            self.assertIn("permessage-deflate", ws_deflate.negotiated_extensions)
            self.assertNotIn("client_max_window_bits", ws_deflate.negotiated_extensions)
            snap_deflate = ws_deflate.recv_json()
            self.assertTrue(ws_deflate.last_frame_compressed)
            self.assertEqual(snap_deflate["type"], "snapshot")
            self.assertEqual(snap_deflate["server"]["runtime"], "rust")
        finally:
            ws_deflate.close()

        # HTTP gzip request decompression + response compression, and PTY WS bounded-window deflate.
        compressible_title = "Gzip & Deflate Check " + ("transport-" * 70)
        gz_payload = gzip.compress(
            json.dumps(
                {
                    "agent": "shell",
                    "shellMode": "pty",
                    "cwd": "/home/vmuser",
                    "title": compressible_title,
                }
            ).encode("utf-8")
        )
        gz_req = urllib.request.Request(
            f"{self.base_url}/api/tabs",
            data=gz_payload,
            method="POST",
            headers={
                "Authorization": f"Bearer {self.token}",
                "Content-Type": "application/json",
                "Content-Encoding": "gzip",
            },
        )
        with urllib.request.urlopen(gz_req, timeout=30) as resp:
            self.assertEqual(resp.status, 200)
            gz_created = json.loads(resp.read())
        pty_tab_id = gz_created["tab"]["id"]
        try:
            self.assertEqual(gz_created["tab"]["title"], compressible_title)
            list_req = urllib.request.Request(
                f"{self.base_url}/api/tabs",
                method="GET",
                headers={
                    "Authorization": f"Bearer {self.token}",
                    "Accept-Encoding": "gzip",
                },
            )
            with urllib.request.urlopen(list_req, timeout=30) as resp:
                self.assertEqual(resp.status, 200)
                self.assertEqual(resp.headers.get("Content-Encoding"), "gzip")
                vary = resp.headers.get("Vary", "")
                self.assertIn("accept-encoding", vary.lower())
                listed = json.loads(gzip.decompress(resp.read()).decode("utf-8"))
            self.assertTrue(any(t["id"] == pty_tab_id for t in listed["tabs"]))

            pty_ws = vm_harness.MinimalWsClient(
                "127.0.0.1",
                self.daemon_port,
                f"/api/tabs/{pty_tab_id}/pty?cols=80&rows=24",
                token=self.token,
                permessage_deflate=True,
            )
            try:
                self.assertIsNotNone(pty_ws.negotiated_extensions)
                assert pty_ws.negotiated_extensions is not None
                self.assertIn("permessage-deflate", pty_ws.negotiated_extensions)
                self.assertIn("server_max_window_bits=12", pty_ws.negotiated_extensions)
                self.assertNotIn("client_max_window_bits", pty_ws.negotiated_extensions)
            finally:
                pty_ws.close()
        finally:
            self.api("DELETE", f"/api/tabs/{pty_tab_id}")

        # Unknown endpoint -> 404.
        st, body = self.api("GET", "/api/does-not-exist")
        self.assertEqual(st, 404)
        self.assertIn("error", body)

        # Missing required agent -> 400.
        st, _ = self.api("POST", "/api/tabs", {"title": "No Agent"})
        self.assertEqual(st, 400)

        # Non-existent tab -> 404 across all tab endpoints.
        fake_id = "tab_doesnotexist"
        self.assertEqual(self.api("PATCH", f"/api/tabs/{fake_id}", {"title": "X"})[0], 404)
        self.assertEqual(self.api("GET", f"/api/tabs/{fake_id}/messages")[0], 404)
        self.assertEqual(self.api("POST", f"/api/tabs/{fake_id}/messages", {"text": "hi"})[0], 404)
        self.assertEqual(self.api("DELETE", f"/api/tabs/{fake_id}/queue/q_none")[0], 404)
        self.assertEqual(self.api("POST", f"/api/tabs/{fake_id}/interrupt", {})[0], 404)
        self.assertEqual(self.api("POST", f"/api/tabs/{fake_id}/read")[0], 404)

        # Empty message text -> 400, and unsupported agent type -> error message.
        st, created = self.api("POST", "/api/tabs", {"agent": "unsupported-bot", "cwd": "/home/vmuser"})
        self.assertEqual(st, 200)
        bad_tab = created["tab"]["id"]
        try:
            self.assertEqual(self.api("POST", f"/api/tabs/{bad_tab}/messages", {"text": "   "})[0], 400)
            self.assertEqual(self.api("POST", f"/api/tabs/{bad_tab}/messages", {"text": "hello"})[0], 200)
            tab_err, msgs_err = self.wait_for_tab_idle(bad_tab, allowed_statuses=("error", "idle"))
            self.assertEqual(msgs_err[-1]["status"], "error")
            self.assertIn("Unsupported agent type", msgs_err[-1].get("error") or "")
            self.assertIn(tab_err["status"], ("error", "idle"))
        finally:
            self.api("DELETE", f"/api/tabs/{bad_tab}")

    def test_13_self_update_cli_http_and_rollback(self) -> None:
        self.ensure_bootstrapped()

        v2_hash = "2222222222222222222222222222222222222222"
        st, info_before = self.api("GET", "/api/info")
        self.assertEqual(st, 200)
        self.assertTrue(info_before["selfUpdate"]["supported"])
        self.assertFalse(info_before["selfUpdate"]["rollbackAvailable"])

        # Save original release artifacts and publish a valid v2 wrapper binary to the local mirror
        # served by vm-entrypoint.sh (exercising curl on curl-distros and BusyBox/GNU wget on wget-only distros).
        prep = self.docker_exec(
            f"""
set -eu
RAW_ARCH=$(uname -m)
case "$RAW_ARCH" in
  x86_64|amd64) ARCH="x86_64" ;;
  aarch64|arm64) ARCH="aarch64" ;;
  *) exit 1 ;;
esac
ASSET="agentsterm-daemon-linux-$ARCH"
rm -rf /tmp/orig-release && mkdir -p /tmp/orig-release
cp -a /opt/agentsterm-release/. /tmp/orig-release/
cp "$HOME/.agents-term/bin/agentsterm-daemon" /tmp/real-agentsterm-daemon-v1
chmod 755 /tmp/real-agentsterm-daemon-v1
cat > "/opt/agentsterm-release/$ASSET" <<'SH'
#!/bin/sh
# AGENTSTERM_BUILD_HASH_V1:{v2_hash}:END
if [ "${{1:-}}" = "version" ] && [ "${{2:-}}" = "--hash-only" ]; then
  echo "{v2_hash}"
  exit 0
fi
if [ "${{1:-}}" = "version" ]; then
  echo "0.3.0 {v2_hash}"
  exit 0
fi
export AGENTSTERM_DAEMON_COMMIT="{v2_hash}"
exec /tmp/real-agentsterm-daemon-v1 "$@"
SH
chmod 755 "/opt/agentsterm-release/$ASSET"
(cd /opt/agentsterm-release && sha256sum "$ASSET" > "$ASSET.sha256")
printf '%s\n' "$ASSET"
cat "/opt/agentsterm-release/$ASSET.sha256"
""",
            timeout=30,
        )
        self.assertEqual(prep.returncode, 0, prep.stdout + prep.stderr)
        prep_lines = prep.stdout.splitlines()
        v2_asset = prep_lines[0].strip()
        v2_sha_text = "\n".join(prep_lines[1:]) + "\n"
        v2_sig_text = self.sign_sha256_text(v2_sha_text)

        # Verify forged Ed25519 signature is rejected by self-update before installing the valid signature.
        forged_sig = base64.b64encode(b"\x00" * 64).decode("ascii")
        self.docker_exec(
            f"printf '%s\\n' '{forged_sig}' > '/opt/agentsterm-release/{v2_asset}.sha256.sig'",
            timeout=15,
        )
        forged_res = self.docker_exec(
            f"$HOME/.agents-term/bin/agentsterm-daemon update v0.3.2-2222222 --expected-hash {v2_hash} --stage-only",
            timeout=45,
        )
        self.assertNotEqual(forged_res.returncode, 0, "Forged Ed25519 signature must be rejected")
        self.assertIn("Ed25519 signature verification failed", forged_res.stderr)

        # Install valid Ed25519 signature for v2.
        sig_write = self.docker_exec(
            f"printf '%s' '{v2_sig_text}' > '/opt/agentsterm-release/{v2_asset}.sha256.sig'",
            timeout=15,
        )
        self.assertEqual(sig_write.returncode, 0, sig_write.stdout + sig_write.stderr)

        marker_tab_id: Optional[str] = None
        try:
            # 1. CLI `update --stage-only` and full CLI `update` (curl or wget depending on distro).
            stage_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon update v0.3.2-2222222 "
                f"--expected-hash {v2_hash} --stage-only",
                timeout=45,
            )
            self.assertEqual(stage_res.returncode, 0, stage_res.stdout + stage_res.stderr)
            self.assertEqual(self.docker_exec("test -x ~/.agents-term/bin/.agentsterm-daemon.staged").returncode, 0)

            cli_upd = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon update v0.3.2-2222222 "
                f"--expected-hash {v2_hash} --host 127.0.0.1 --port {self.daemon_port}",
                timeout=45,
            )
            self.assertEqual(cli_upd.returncode, 0, cli_upd.stdout + cli_upd.stderr)
            info_v2 = self.wait_for_daemon_healthy()
            self.assertEqual(info_v2["commit"], v2_hash)
            self.assertTrue(info_v2["selfUpdate"]["rollbackAvailable"])
            self.assertEqual(info_v2["selfUpdate"]["previousBuildHash"], self.binary_hash)

            # 2. Breakglass CLI rollback via `~/.agents-term/bin/agentsterm-daemon.prev rollback`.
            cli_rb = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon.prev rollback --host 127.0.0.1 --port {self.daemon_port}",
                timeout=45,
            )
            self.assertEqual(cli_rb.returncode, 0, cli_rb.stdout + cli_rb.stderr)
            info_v1 = self.wait_for_daemon_healthy()
            self.assertEqual(info_v1["commit"], self.binary_hash)
            self.assertFalse(info_v1["selfUpdate"]["rollbackAvailable"])

            # 3. HTTP `POST /api/daemon/update` + WS `daemon_update_status` + in-place execv() preserving PID & tab.
            st, created = self.api(
                "POST",
                "/api/tabs",
                {"agent": "shell", "title": "Self-Update Persist", "cwd": "/home/vmuser"},
            )
            self.assertEqual(st, 200)
            marker_tab_id = created["tab"]["id"]
            self.assertEqual(
                self.api("POST", f"/api/tabs/{marker_tab_id}/messages", {"text": "echo E2E_EXECV_PERSIST"})[0],
                200,
            )
            self.wait_for_tab_idle(marker_tab_id)

            pid_before = self.docker_exec("cat ~/.agents-term/daemon.lock").stdout.strip()
            self.assertTrue(pid_before.isdigit())

            ws = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", self.token)
            try:
                self.assertEqual(ws.recv_json()["type"], "snapshot")
                upd_st, upd_body = self.api(
                    "POST",
                    "/api/daemon/update",
                    {"version": "v0.3.2-2222222", "expectedHash": v2_hash},
                )
                self.assertEqual(upd_st, 202, f"Unexpected status {upd_st}: {upd_body}")
                ev = ws.recv_until(lambda e: e.get("type") == "daemon_update_status", timeout=10.0)
                self.assertIn("update", ev)
                self.assertIn("state", ev["update"])
            finally:
                ws.close()

            deadline = time.time() + 15.0
            while time.time() < deadline:
                try:
                    st, info = self.api("GET", "/api/info")
                    if st == 200 and info.get("commit") == v2_hash:
                        break
                except OSError:
                    pass
                time.sleep(0.2)
            info_after_http = self.wait_for_daemon_healthy()
            self.assertEqual(info_after_http["commit"], v2_hash)
            self.assertTrue(info_after_http["selfUpdate"]["rollbackAvailable"])
            self.assertEqual(info_after_http["selfUpdate"]["previousBuildHash"], self.binary_hash)
            pid_after_http = self.docker_exec("cat ~/.agents-term/daemon.lock").stdout.strip()
            self.assertEqual(pid_before, pid_after_http, "in-place execv() must preserve daemon PID")

            # 4. HTTP `POST /api/daemon/rollback` reverts in-place while preserving PID and tab history.
            rb_st, rb_body = self.api("POST", "/api/daemon/rollback", {})
            self.assertEqual(rb_st, 202, f"Unexpected rollback status {rb_st}: {rb_body}")

            deadline = time.time() + 15.0
            while time.time() < deadline:
                try:
                    st, info = self.api("GET", "/api/info")
                    if st == 200 and info.get("commit") == self.binary_hash:
                        break
                except OSError:
                    pass
                time.sleep(0.2)
            info_after_rb = self.wait_for_daemon_healthy()
            self.assertEqual(info_after_rb["commit"], self.binary_hash)
            self.assertFalse(info_after_rb["selfUpdate"]["rollbackAvailable"])
            pid_after_rb = self.docker_exec("cat ~/.agents-term/daemon.lock").stdout.strip()
            self.assertEqual(pid_before, pid_after_rb, "rollback execv() must preserve daemon PID")

            st, msgs_resp = self.api("GET", f"/api/tabs/{marker_tab_id}/messages")
            self.assertEqual(st, 200)
            self.assertTrue(any("E2E_EXECV_PERSIST" in m.get("text", "") for m in msgs_resp["messages"]))
        finally:
            if marker_tab_id:
                try:
                    self.api("DELETE", f"/api/tabs/{marker_tab_id}")
                except OSError:
                    pass
            self.docker_exec(
                "if [ -d /tmp/orig-release ]; then cp -a /tmp/orig-release/. /opt/agentsterm-release/ && rm -rf /tmp/orig-release; fi; "
                "rm -f /tmp/real-agentsterm-daemon-v1"
            )


if __name__ == "__main__":
    unittest.main()
