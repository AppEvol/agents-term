#!/usr/bin/env python3
"""Docker VM E2E tests for filesystem listing, debug dumps, and the app state broker / CLI."""

from __future__ import annotations

import json
import socket
import threading
import time
import unittest
from typing import Any, Dict, List

import vm_harness


class AppBrokerAndFsDockerVmE2ETest(vm_harness.BaseDockerVmTest):
    """Filesystem endpoints, debug dumps, and app state broker / `agents_term_app_cli` E2E tests."""

    def test_09_filesystem_and_debug_dumps_endpoints(self) -> None:
        self.ensure_bootstrapped()

        # /api/fs: default HOME, dotdot normalization, hidden dirs excluded, root parent=null, nonexistent.
        self.docker_exec("mkdir -p ~/projects/zeta ~/projects/Alpha ~/projects/.hidden-dir")
        st, fs_default = self.api("GET", "/api/fs")
        self.assertEqual(st, 200)
        self.assertEqual(fs_default["path"], "/home/vmuser")
        self.assertTrue(fs_default["exists"])
        self.assertIn("projects", [e["name"] for e in fs_default["directories"]])

        st, fs_proj = self.api("GET", "/api/fs?path=/home/vmuser/projects/../projects")
        self.assertEqual(st, 200)
        self.assertEqual(fs_proj["path"], "/home/vmuser/projects")
        names = [e["name"] for e in fs_proj["directories"]]
        self.assertEqual(names, ["Alpha", "zeta"])
        self.assertNotIn(".hidden-dir", names)

        st, fs_root = self.api("GET", "/api/fs?path=/")
        self.assertEqual(st, 200)
        self.assertIsNone(fs_root["parent"])

        st, fs_missing = self.api("GET", "/api/fs?path=/nonexistent-agentsterm-dir")
        self.assertEqual(st, 200)
        self.assertFalse(fs_missing["exists"])

        # /api/debug/dumps: full payload + traversal sanitization + permissions + latest symlink.
        st, uploaded = self.api(
            "POST",
            "/api/debug/dumps",
            {
                "dumpId": "../../evil/rust-docker-dump",
                "note": "Zero-dep Rust E2E dump",
                "appVersion": "0.3.e2e",
                "deviceInfo": "DockerE2EPhone",
                "connectionSummary": "127.0.0.1:7591",
                "workspaceStateJson": json.dumps({"screen": "chat", "tabCount": 2}),
                "eventsNdjson": '{"event":"test1"}\n{"event":"test2"}\n',
                "logcat": "I/AgentsTerm: sample logcat line\n",
                "lastCrash": "java.lang.RuntimeException: sample crash\n",
                "screenshotPngBase64": vm_harness.TINY_PNG_B64,
            },
        )
        self.assertEqual(st, 200)
        self.assertTrue(uploaded.get("ok"))
        self.assertNotIn("/", uploaded["dumpId"])
        self.assertTrue(uploaded["remoteDir"].startswith("/home/vmuser/.agents-term/debug-dumps/"))
        expected_files = {
            "meta.json",
            "state.json",
            "events.ndjson",
            "logcat.txt",
            "crash.txt",
            "screenshot.png",
            "summary.md",
        }
        self.assertTrue(expected_files.issubset(set(uploaded["files"])))

        # Verify files & symlink exist on disk with 0600 permissions.
        self.assertEqual(self.docker_exec("test -L ~/.agents-term/debug-dumps/latest").returncode, 0)
        self.assertEqual(self.docker_exec("test -s ~/.agents-term/debug-dumps/latest/screenshot.png").returncode, 0)
        meta_perm = self.docker_exec("stat -c '%a' ~/.agents-term/debug-dumps/latest/meta.json").stdout.strip()
        self.assertEqual(meta_perm, "600")

        st, listed = self.api("GET", "/api/debug/dumps")
        self.assertEqual(st, 200)
        self.assertTrue(any("rust-docker-dump" in d["dirName"] for d in listed["dumps"]))

    def test_10_app_state_broker_and_native_app_cli_full_matrix(self) -> None:
        self.ensure_bootstrapped()

        # 1. No app connected -> ready=False, exit code 3, HTTP 503.
        st, status_empty = self.api("GET", "/api/app/status")
        self.assertEqual(st, 200)
        self.assertFalse(status_empty["ready"])
        self.assertEqual(status_empty["reason"], "no_app_connected")

        cli_help = self.docker_exec("$HOME/.agents-term/bin/agents_term_app_cli --help")
        self.assertEqual(cli_help.returncode, 0, cli_help.stdout + cli_help.stderr)
        self.assertIn("agents_term_app_cli", cli_help.stdout)
        self.assertIn("RECOMMENDED AGENT WORKFLOW", cli_help.stdout)

        cli_no_app = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} status")
        self.assertEqual(cli_no_app.returncode, 3)

        st_cmd, err_no_app = self.api("POST", "/api/app/command", {"command": "state", "args": {}})
        self.assertEqual(st_cmd, 503)
        self.assertEqual(err_no_app["code"], "no_app_connected")

        # Invalid command name -> 400 bad_request.
        st_bad, err_bad = self.api("POST", "/api/app/command", {"command": "BAD!CMD", "args": {}})
        self.assertEqual(st_bad, 400)
        self.assertEqual(err_bad["code"], "bad_request")

        # 2. Connected WS client WITHOUT app_hello -> unsupported_app.
        ws_plain = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", self.token)
        try:
            ws_plain.recv_json()
            time.sleep(0.1)
            _, st_unsup = self.api("GET", "/api/app/status")
            self.assertEqual(st_unsup["reason"], "unsupported_app")
        finally:
            ws_plain.close()
        time.sleep(0.1)

        # 3. Connected WS client with app_hello toggling inspection/control + full command suite.
        ws = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", self.token)
        stop_flag = threading.Event()
        received_commands: List[Dict[str, Any]] = []
        mode_state = {"behavior": "ok"}

        def responder() -> None:
            while not stop_flag.is_set():
                try:
                    frame = ws.recv_json(timeout=0.3)
                except socket.timeout:
                    continue
                except OSError:
                    break
                if frame.get("type") != "app_state_request":
                    continue
                received_commands.append(frame)
                cmd = frame["command"]
                rid = frame["requestId"]
                behavior = mode_state["behavior"]
                if behavior == "error":
                    ws.send_json(
                        {"type": "app_state_response", "requestId": rid, "ok": False, "error": "Simulated app failure"}
                    )
                elif behavior == "timeout":
                    continue
                elif behavior == "disconnect":
                    ws.close()
                    break
                elif cmd == "screenshot":
                    ws.send_json(
                        {
                            "type": "app_state_response",
                            "requestId": rid,
                            "ok": True,
                            "result": {"pngBase64": vm_harness.TINY_PNG_B64, "width": 1, "height": 1},
                        }
                    )
                elif cmd == "ui":
                    node = {
                        "id": 1,
                        "window": 0,
                        "tag": "send_btn",
                        "text": "Send",
                        "kind": "button",
                        "role": "Button",
                        "clickable": True,
                        "bounds": [10, 20, 110, 70],
                        "center": [60, 45],
                    }
                    ui_payload: Dict[str, Any] = {
                        "width": 1080,
                        "height": 2400,
                        "screen": "workspace",
                        "activeWindow": 0,
                        "windows": [{"index": 0, "type": "activity", "bounds": [0, 0, 1080, 2400], "modal": False}],
                        "nodeCount": 1,
                    }
                    if (frame.get("args") or {}).get("flat") is True:
                        ui_payload["nodes"] = [node]
                    else:
                        ui_payload["roots"] = [node]
                    ws.send_json(
                        {
                            "type": "app_state_response",
                            "requestId": rid,
                            "ok": True,
                            "result": ui_payload,
                        }
                    )
                elif cmd in ("logcat", "crash"):
                    ws.send_json(
                        {
                            "type": "app_state_response",
                            "requestId": rid,
                            "ok": True,
                            "result": {"text": f"RAW_{cmd.upper()}_LINE"},
                        }
                    )
                else:
                    ws.send_json(
                        {
                            "type": "app_state_response",
                            "requestId": rid,
                            "ok": True,
                            "result": {"screen": "chat", "echoCommand": cmd, "echoArgs": frame.get("args", {})},
                        }
                    )

        try:
            ws.recv_json()
            # Inspection disabled -> exit 3.
            ws.send_json(
                {
                    "type": "app_hello",
                    "reporter": {
                        "enabled": False,
                        "appVersion": "0.3.e2e",
                        "device": "SimulatedPhone",
                        "commands": ["state", "logs", "logcat", "crash", "ui", "screenshot", "dump"],
                        "controlEnabled": False,
                        "controlCommands": ["tap", "long_press", "swipe", "scroll", "type", "key"],
                    },
                }
            )
            time.sleep(0.15)
            dis_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} status")
            self.assertEqual(dis_res.returncode, 3)
            self.assertEqual(json.loads(dis_res.stdout)["reason"], "inspection_disabled")

            # Inspection enabled, control disabled.
            ws.send_json(
                {
                    "type": "app_hello",
                    "reporter": {
                        "enabled": True,
                        "appVersion": "0.3.e2e",
                        "device": "SimulatedPhone",
                        "commands": ["state", "logs", "logcat", "crash", "ui", "screenshot", "dump", "ping"],
                        "controlEnabled": False,
                        "controlCommands": ["tap", "long_press", "swipe", "scroll", "type", "key"],
                    },
                }
            )
            threading.Thread(target=responder, daemon=True).start()
            time.sleep(0.15)

            st_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli status --port {self.daemon_port}")
            self.assertEqual(st_res.returncode, 0, st_res.stdout + st_res.stderr)
            st_json = json.loads(st_res.stdout)
            self.assertTrue(st_json["ready"])
            self.assertFalse(st_json["controlReady"])
            self.assertEqual(st_json["controlReason"], "control_disabled")

            # Read-only commands via `agents_term_app_cli` and `agentsterm-daemon app`.
            state_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} state")
            self.assertEqual(state_res.returncode, 0)
            self.assertEqual(json.loads(state_res.stdout)["result"]["screen"], "chat")

            ping_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} ping")
            self.assertEqual(ping_res.returncode, 0)
            self.assertEqual(json.loads(ping_res.stdout)["result"]["echoCommand"], "ping")

            logs_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agentsterm-daemon app logs --limit 5 --category net --grep hi --port {self.daemon_port}"
            )
            self.assertEqual(logs_res.returncode, 0)
            self.assertEqual(json.loads(logs_res.stdout)["result"]["echoArgs"]["contains"], "hi")

            logcat_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} logcat --lines 20 --raw"
            )
            self.assertEqual(logcat_res.returncode, 0)
            self.assertIn("RAW_LOGCAT_LINE", logcat_res.stdout)

            crash_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} crash --raw"
            )
            self.assertEqual(crash_res.returncode, 0)
            self.assertIn("RAW_CRASH_LINE", crash_res.stdout)

            ui_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} ui --brief"
            )
            self.assertEqual(ui_res.returncode, 0)
            self.assertIn("# viewport=1080x2400", ui_res.stdout)
            self.assertIn("window[0] activity", ui_res.stdout)
            self.assertIn("@1 button #send_btn", ui_res.stdout)

            shot_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} screenshot -o /tmp/e2e-shot.png"
            )
            self.assertEqual(shot_res.returncode, 0, shot_res.stdout + shot_res.stderr)
            self.assertEqual(self.docker_exec("test -s /tmp/e2e-shot.png").returncode, 0)

            dump_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} dump --note e2e --no-screenshot"
            )
            self.assertEqual(dump_res.returncode, 0)
            self.assertFalse(json.loads(dump_res.stdout)["result"]["echoArgs"]["includeScreenshot"])

            raw_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} raw ping --args '{{\"x\":1}}'"
            )
            self.assertEqual(raw_res.returncode, 0)
            self.assertEqual(json.loads(raw_res.stdout)["result"]["echoArgs"]["x"], 1)

            # Control command rejected with exit 3 when controlEnabled=False.
            tap_denied = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} tap --tag send_btn"
            )
            self.assertEqual(tap_denied.returncode, 3)
            self.assertIn("control_disabled", tap_denied.stderr)

            # Enable control -> tap, long-press, swipe, scroll, type, key, wait all succeed!
            ws.send_json(
                {
                    "type": "app_hello",
                    "reporter": {
                        "enabled": True,
                        "appVersion": "0.3.e2e",
                        "device": "SimulatedPhone",
                        "commands": ["state", "logs", "logcat", "crash", "ui", "screenshot", "dump", "ping"],
                        "controlEnabled": True,
                        "controlCommands": ["tap", "long_press", "swipe", "scroll", "type", "key"],
                    },
                }
            )
            time.sleep(0.15)
            for subcmd in [
                "tap --tag send_btn",
                "tap --id @1",
                "tap 60 45",
                "long-press 10 20 --duration-ms 600",
                "swipe 10 20 30 40 --duration-ms 200 --hold-ms 50",
                "scroll down --amount 0.3",
                "type 'hello world' --tag composer --replace --submit",
                "key back",
                "key ctrl+c",
                "wait --tag send_btn --wait-timeout 2",
            ]:
                c_res = self.docker_exec(
                    f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} {subcmd}"
                )
                self.assertEqual(c_res.returncode, 0, f"Command `{subcmd}` failed:\n{c_res.stdout}\n{c_res.stderr}")

            # App error response -> exit 4.
            mode_state["behavior"] = "error"
            err_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} state")
            self.assertEqual(err_res.returncode, 4)
            self.assertIn("Simulated app failure", err_res.stderr)

            # Timeout -> exit 4 (HTTP 504).
            mode_state["behavior"] = "timeout"
            to_res = self.docker_exec(
                f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} --timeout 1 state"
            )
            self.assertEqual(to_res.returncode, 4)
            self.assertIn("timeout", to_res.stderr)

            # App disconnect mid-flight -> exit 3 (HTTP 503).
            mode_state["behavior"] = "disconnect"
            dc_res = self.docker_exec(f"$HOME/.agents-term/bin/agents_term_app_cli --port {self.daemon_port} state")
            self.assertEqual(dc_res.returncode, 3)
            self.assertIn("app_disconnected", dc_res.stderr)
        finally:
            stop_flag.set()
            ws.close()


if __name__ == "__main__":
    unittest.main()
