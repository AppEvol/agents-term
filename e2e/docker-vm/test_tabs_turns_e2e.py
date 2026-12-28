#!/usr/bin/env python3
"""Docker VM E2E tests for tabs, shell runner, message queues, coding agents, and image attachments."""

from __future__ import annotations

import http.client
import json
import time
import unittest

import vm_harness


class TabsAndTurnsDockerVmE2ETest(vm_harness.BaseDockerVmTest):
    """Shell runner, message queue, coding-agent turns, attachments, and tab CRUD E2E tests."""

    def test_05_agent_runner_multi_ws_broadcast_and_issue_52_cleanup(self) -> None:
        self.ensure_bootstrapped()
        ws1 = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", self.token)
        ws2 = vm_harness.MinimalWsClient("127.0.0.1", self.daemon_port, "/ws", self.token)
        try:
            self.assertEqual(ws1.recv_json()["type"], "snapshot")
            self.assertEqual(ws2.recv_json()["type"], "snapshot")

            st, created = self.api(
                "POST",
                "/api/tabs",
                {"agent": "claude", "title": "Docker Agent", "cwd": "/home/vmuser"},
            )
            self.assertEqual(st, 200)
            tab_id = created["tab"]["id"]

            # Both WS clients must receive tab_created.
            ws1.recv_until(lambda e: e.get("type") == "tab_created" and e["tab"]["id"] == tab_id)
            ws2.recv_until(lambda e: e.get("type") == "tab_created" and e["tab"]["id"] == tab_id)

            # Normal turn succeeds and sets unread=true.
            st, _ = self.api(
                "POST",
                f"/api/tabs/{tab_id}/messages",
                {"text": "Run E2E_TOKEN_DOCKER_OK"},
            )
            self.assertEqual(st, 200)
            tab, msgs = self.wait_for_tab_idle(tab_id)
            self.assertIn("E2E_TOKEN_DOCKER_OK", msgs[-1]["text"])
            self.assertTrue(tab.get("unread"))

            # Mark read clears unread flag.
            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/read")[0], 200)
            _, tabs_after_read = self.api("GET", "/api/tabs")
            read_tab = next(t for t in tabs_after_read["tabs"] if t["id"] == tab_id)
            self.assertFalse(read_tab.get("unread"))

            # Non-zero exit code attaches error banner.
            self.assertEqual(
                self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "FAIL_TURN"})[0],
                200,
            )
            _, fail_msgs = self.wait_for_tab_idle(tab_id, allowed_statuses=("idle", "error"), min_messages=4)
            self.assertIn("simulated claude CLI error", fail_msgs[-1].get("error") or "")

            # Issue #52: interrupting must kill child process group so `finished` never appears.
            self.docker_exec("rm -rf /tmp/issue52 && mkdir -p /tmp/issue52")
            st, _ = self.api(
                "POST",
                f"/api/tabs/{tab_id}/messages",
                {"text": "ORPHAN_TEST:/tmp/issue52"},
            )
            self.assertEqual(st, 200)
            deadline = time.time() + 5
            while time.time() < deadline:
                if self.docker_exec("test -f /tmp/issue52/started").returncode == 0:
                    break
                time.sleep(0.1)
            self.assertEqual(self.docker_exec("test -f /tmp/issue52/started").returncode, 0)

            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/interrupt", {})[0], 200)
            _, msgs_after = self.wait_for_tab_idle(tab_id, min_messages=6)
            self.assertEqual(msgs_after[-1]["status"], "interrupted")

            time.sleep(3.2)
            self.assertNotEqual(
                self.docker_exec("test -f /tmp/issue52/finished").returncode,
                0,
                "Issue #52 regression: orphaned child process created /tmp/issue52/finished after interrupt",
            )

            # DELETE while a turn is actively running must kill its child process group & broadcast tab_deleted.
            self.docker_exec("rm -rf /tmp/delete_running && mkdir -p /tmp/delete_running")
            self.assertEqual(
                self.api(
                    "POST",
                    f"/api/tabs/{tab_id}/messages",
                    {"text": "ORPHAN_TEST:/tmp/delete_running"},
                )[0],
                200,
            )
            deadline = time.time() + 5
            while time.time() < deadline:
                if self.docker_exec("test -f /tmp/delete_running/started").returncode == 0:
                    break
                time.sleep(0.1)
            self.assertEqual(self.docker_exec("test -f /tmp/delete_running/started").returncode, 0)

            self.assertEqual(self.api("DELETE", f"/api/tabs/{tab_id}")[0], 200)
            ws1.recv_until(lambda e: e.get("type") == "tab_deleted" and e.get("tabId") == tab_id)
            ws2.recv_until(lambda e: e.get("type") == "tab_deleted" and e.get("tabId") == tab_id)

            time.sleep(3.2)
            self.assertNotEqual(
                self.docker_exec("test -f /tmp/delete_running/finished").returncode,
                0,
                "Deleting an active tab left an orphaned child process running",
            )
        finally:
            ws1.close()
            ws2.close()

    def test_06_message_queue_auto_drain_and_interrupt_with_queue(self) -> None:
        self.ensure_bootstrapped()
        st, created = self.api("POST", "/api/tabs", {"agent": "claude", "title": "Queue Test", "cwd": "/home/vmuser"})
        self.assertEqual(st, 200)
        tab_id = created["tab"]["id"]
        try:
            # Start a short busy turn and enqueue 3 follow-ups; delete the middle one.
            self.assertEqual(
                self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "BRIEF_SLOW E2E_TOKEN_TURN_ONE"})[0], 200
            )
            q1 = self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "E2E_TOKEN_QUEUED_PART_A"})[1]
            q2 = self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "E2E_TOKEN_QUEUED_REMOVED"})[1]
            q3 = self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "E2E_TOKEN_QUEUED_PART_B"})[1]
            self.assertTrue(q1.get("queued"))
            self.assertTrue(q2.get("queued"))
            self.assertTrue(q3.get("queued"))
            self.assertEqual(len(q3["tab"]["queuedMessages"]), 3)

            del_st, del_resp = self.api("DELETE", f"/api/tabs/{tab_id}/queue/{q2['queuedMessage']['id']}")
            self.assertEqual(del_st, 200)
            self.assertEqual(len(del_resp["tab"]["queuedMessages"]), 2)

            # Agent tabs combine remaining queued prompts into one follow-up turn (4 messages: U1, A1, U2, A2).
            tab, msgs = self.wait_for_tab_idle(tab_id, timeout=15.0, min_messages=4)
            self.assertEqual(tab["queuedMessages"], [])
            self.assertIn("E2E_TOKEN_TURN_ONE", msgs[1]["text"])
            self.assertIn("E2E_TOKEN_QUEUED_PART_A", msgs[3]["text"])
            self.assertIn("E2E_TOKEN_QUEUED_PART_B", msgs[3]["text"])
            self.assertNotIn("E2E_TOKEN_QUEUED_REMOVED", "\n".join(m.get("text", "") for m in msgs))

            # Interrupt active turn with processQueue=True + inline replacement text.
            self.docker_exec("rm -rf /tmp/q_int_dir && mkdir -p /tmp/q_int_dir")
            self.assertEqual(
                self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "ORPHAN_TEST:/tmp/q_int_dir"})[0],
                200,
            )
            deadline = time.time() + 5
            while time.time() < deadline:
                if self.docker_exec("test -f /tmp/q_int_dir/started").returncode == 0:
                    break
                time.sleep(0.1)
            self.assertEqual(
                self.api(
                    "POST",
                    f"/api/tabs/{tab_id}/interrupt",
                    {"processQueue": True, "text": "E2E_TOKEN_INTERRUPT_HANDOFF_OK"},
                )[0],
                200,
            )
            _, msgs_handoff = self.wait_for_tab_idle(tab_id, timeout=15.0, min_messages=8)
            self.assertEqual(msgs_handoff[5]["status"], "interrupted")
            self.assertIn("E2E_TOKEN_INTERRUPT_HANDOFF_OK", msgs_handoff[-1]["text"])

            # Interrupting an idle tab is a safe 200 no-op.
            self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/interrupt", {})[0], 200)
        finally:
            self.api("DELETE", f"/api/tabs/{tab_id}")

    def test_07_coding_agents_models_streaming_resume_system_prompt_and_permissions(self) -> None:
        self.ensure_bootstrapped()

        # Model discovery: ANSI + tab/space + dedup (agy); claude and codex ask their CLIs (aliases
        # merged into resolved IDs, paging, hidden filter, unavailable configured model replaced).
        st, agy_m = self.api("GET", "/api/agents/agy/models?refresh=1")
        self.assertEqual(st, 200)
        self.assertEqual([m["id"] for m in agy_m["models"]], ["gemini-4-pro", "gemini-4-flash"])
        self.assertEqual(agy_m["defaultModel"], "gemini-4-pro")

        st, claude_m = self.api("GET", "/api/agents/claude/models?refresh=1")
        self.assertEqual(st, 200)
        self.assertEqual([m["id"] for m in claude_m["models"]], ["claude-opus-e2e", "claude-sonnet-e2e"])
        self.assertEqual(claude_m["defaultModel"], "claude-sonnet-e2e")

        st, codex_m = self.api("GET", "/api/agents/codex/models?refresh=1")
        self.assertEqual(st, 200)
        codex_ids = [m["id"] for m in codex_m["models"]]
        self.assertEqual(codex_ids, ["gpt-6-e2e", "o4-mini"], f"Paging / hide filter failed: {codex_m}")
        self.assertEqual(codex_m["defaultModel"], "gpt-6-e2e")

        # Full multi-turn lifecycle for all 3 coding agents.
        for agent, expected_summary, target_model in [
            ("agy", "Docker E2E Agy Task", "gemini-4-flash"),
            ("claude", "Docker E2E Claude Task", "opus"),
            ("codex", "Docker E2E Codex Task", "o4-mini"),
        ]:
            st, created = self.api(
                "POST",
                "/api/tabs",
                {
                    "agent": agent,
                    "title": f"E2E {agent}",
                    "cwd": "/home/vmuser",
                    "permissionMode": "full-access",
                    "systemPrompt": "CUSTOM_SP_V1",
                },
            )
            self.assertEqual(st, 200)
            tab_id = created["tab"]["id"]
            try:
                # Turn 1: task summary extraction, tool calls, usage, sessionRef, systemPrompt v1.
                self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "Check status"})[0], 200)
                tab1, msgs1 = self.wait_for_tab_idle(tab_id, min_messages=2)
                self.assertEqual(tab1.get("taskSummary"), expected_summary)
                self.assertNotIn("<tab_task_summary>", msgs1[-1]["text"])
                self.assertTrue(msgs1[-1].get("toolCalls"))
                self.assertIsNotNone(msgs1[-1].get("usage"))
                self.assertIsNotNone(tab1.get("sessionRef"))
                self.assertIn("resumed=no", msgs1[-1]["text"])
                self.assertIn("sp=v1", msgs1[-1]["text"])
                # A tab without a model runs the CLI default, except that Codex's configured model is
                # unavailable to the account, so the daemon passes Codex's own default instead.
                if agent == "codex":
                    self.assertIn("model=gpt-6-e2e", msgs1[-1]["text"])
                elif agent == "claude":
                    self.assertIn("model=default", msgs1[-1]["text"])
                if agent in ("claude", "codex"):
                    self.assertTrue(msgs1[-1].get("thinking"), f"{agent} should capture thinking/reasoning")

                # /model query, set, reset, and set again.
                self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "/model"})[0], 200)
                _, msgs_q = self.wait_for_tab_idle(tab_id, min_messages=4)
                self.assertIn("Current model", msgs_q[-1]["text"])

                self.assertEqual(
                    self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": f"/model {target_model}"})[0], 200
                )
                tab_m, _ = self.wait_for_tab_idle(tab_id, min_messages=6)
                self.assertEqual(tab_m.get("model"), target_model)

                self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "/model default"})[0], 200)
                tab_rst, _ = self.wait_for_tab_idle(tab_id, min_messages=8)
                self.assertIsNone(tab_rst.get("model"))

                self.assertEqual(
                    self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": f"/model {target_model}"})[0], 200
                )
                self.wait_for_tab_idle(tab_id, min_messages=10)

                # Update systemPrompt to v2 and run Turn 2 with TASK_DONE -> verifies resume + model + sp=v2 + done status!
                p_st, patched = self.api("PATCH", f"/api/tabs/{tab_id}", {"systemPrompt": "CUSTOM_SP_V2"})
                self.assertEqual(p_st, 200)
                self.assertEqual(patched["tab"]["systemPrompt"], "CUSTOM_SP_V2")

                self.assertEqual(
                    self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "Follow up TASK_DONE"})[0], 200
                )
                tab2, msgs2 = self.wait_for_tab_idle(tab_id, allowed_statuses=("done",), min_messages=12)
                self.assertEqual(tab2["status"], "done")
                self.assertNotIn("<this-work-is-done-172728>", msgs2[-1]["text"])
                self.assertIn("resumed=yes", msgs2[-1]["text"])
                self.assertIn(f"model={target_model}", msgs2[-1]["text"])
                self.assertIn("sp=v2", msgs2[-1]["text"])

                # Manual status toggle done -> idle via PATCH.
                st_p, p_idle = self.api("PATCH", f"/api/tabs/{tab_id}", {"status": "idle"})
                self.assertEqual(st_p, 200)
                self.assertEqual(p_idle["tab"]["status"], "idle")

                # CLI failure turn -> surfaces error cleanly (partial output preserves text + error banner;
                # empty output sets status="error").
                self.assertEqual(self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "FAIL_TURN now"})[0], 200)
                _, msgs_fail = self.wait_for_tab_idle(tab_id, allowed_statuses=("error", "idle"), min_messages=14)
                if agent == "agy":
                    self.assertIn("Agy failing", msgs_fail[-1]["text"])
                    self.assertIn("Exited with code 1", msgs_fail[-1].get("error") or "")
                else:
                    self.assertEqual(msgs_fail[-1]["status"], "error")
                    self.assertIn("simulated", msgs_fail[-1].get("error") or "")
            finally:
                self.api("DELETE", f"/api/tabs/{tab_id}")

        # Permission denials, single-turn overridePermissionMode, and PATCH full-access for claude & agy.
        for agent in ("claude", "agy"):
            st, created = self.api(
                "POST",
                "/api/tabs",
                {"agent": agent, "title": f"Perm {agent}", "cwd": "/home/vmuser", "permissionMode": "default"},
            )
            self.assertEqual(st, 200)
            perm_tab = created["tab"]["id"]
            try:
                self.api("POST", f"/api/tabs/{perm_tab}/messages", {"text": "DENY_TOOL please"})
                perm_state, denied_msgs = self.wait_for_tab_idle(
                    perm_tab, allowed_statuses=("blocked",), min_messages=2
                )
                self.assertEqual(perm_state["status"], "blocked")
                self.assertTrue(denied_msgs[-1].get("deniedActions"))

                # Single-message overridePermissionMode succeeds without mutating tab's permissionMode.
                self.api(
                    "POST",
                    f"/api/tabs/{perm_tab}/messages",
                    {"text": "DENY_TOOL once", "overridePermissionMode": "full-access"},
                )
                after_override, override_msgs = self.wait_for_tab_idle(perm_tab, min_messages=4)
                self.assertEqual(after_override["permissionMode"], "default")
                self.assertFalse(override_msgs[-1].get("deniedActions"))
                self.assertIn("perms=1", override_msgs[-1]["text"])

                # Upgrading tab to full-access applies permanently.
                self.api("PATCH", f"/api/tabs/{perm_tab}", {"permissionMode": "full-access"})
                self.api("POST", f"/api/tabs/{perm_tab}/messages", {"text": "DENY_TOOL retry"})
                _, retry_msgs = self.wait_for_tab_idle(perm_tab, min_messages=6)
                self.assertFalse(retry_msgs[-1].get("deniedActions"))
                self.assertIn("perms=1", retry_msgs[-1]["text"])
            finally:
                self.api("DELETE", f"/api/tabs/{perm_tab}")

    def test_07b_image_attachments_reach_the_agent_and_stay_private(self) -> None:
        self.ensure_bootstrapped()

        st, info = self.api("GET", "/api/info")
        self.assertEqual(st, 200)
        self.assertEqual(info["attachments"]["maxBytes"], 500 * 1024 * 1024)
        self.assertTrue(info["attachments"]["allowAnyFile"])
        self.assertIn("image/png", info["attachments"]["mimeTypes"])

        # "default" permission mode is the hard case: the agent may only read what it is given.
        st, created = self.api(
            "POST",
            "/api/tabs",
            {"agent": "claude", "title": "E2E images", "cwd": "/home/vmuser", "permissionMode": "default"},
        )
        self.assertEqual(st, 200, created)
        tab_id = created["tab"]["id"]
        attachments_path = f"/api/tabs/{tab_id}/attachments"

        png = b"\x89PNG\r\n\x1a\n" + bytes(range(256)) * 20
        jpeg = b"\xff\xd8\xff\xe0" + b"photo-bytes" * 300
        st, _, raw = self.api_bytes("POST", attachments_path, png)
        self.assertEqual(st, 200, raw)
        first = json.loads(raw)["attachment"]
        st, _, raw = self.api_bytes("POST", attachments_path, jpeg)
        self.assertEqual(st, 200, raw)
        second = json.loads(raw)["attachment"]
        self.assertEqual(first["mimeType"], "image/png")
        self.assertEqual(second["mimeType"], "image/jpeg")

        # Stored in the tab's own folder under ~/.agents-term, readable by the VM user only.
        folder = f"/home/vmuser/.agents-term/agents_tabs/{tab_id}/attachments"
        self.assertEqual(first["path"], f"{folder}/{first['id']}.png")
        self.assertEqual(second["path"], f"{folder}/{second['id']}.jpg")
        listing = self.docker_exec(f"stat -c '%a %s %n' {folder} {folder}/*").stdout.split("\n")
        self.assertTrue(listing[0].startswith("700 "), listing)
        self.assertIn(f"600 {len(png)} {first['path']}", listing)
        self.assertIn(f"600 {len(jpeg)} {second['path']}", listing)

        # Refused uploads leave nothing behind.
        st, _, raw = self.api_bytes("POST", attachments_path, b"")
        self.assertEqual(st, 400, raw)
        st, _, raw = self.api_bytes("POST", attachments_path, png, token="wrong-token")
        self.assertEqual(st, 401, raw)
        conn = http.client.HTTPConnection("127.0.0.1", self.daemon_port, timeout=15)
        try:
            conn.putrequest("POST", attachments_path)
            conn.putheader("Authorization", f"Bearer {self.token}")
            conn.putheader("Content-Type", "video/mp4")
            conn.putheader("Content-Length", str(500 * 1024 * 1024 + 1))
            conn.endheaders()
            resp = conn.getresponse()
            raw = resp.read()
            self.assertEqual(resp.status, 413, raw)
        finally:
            conn.close()
        self.assertEqual(self.docker_exec(f"ls {folder} | wc -l").stdout.strip(), "2")

        # General non-image files are stored privately (mode 0600, non-executable) and reach the agent.
        pdf = b"%PDF-1.7\nQuarterly report bytes\n"
        st, _, raw = self.api_bytes(
            "POST",
            f"{attachments_path}?filename=..%2FQ4%20Report.pdf",
            pdf,
        )
        self.assertEqual(st, 200, raw)
        doc = json.loads(raw)["attachment"]
        self.assertEqual(doc["name"], "Q4_Report.pdf")
        self.assertEqual(doc["mimeType"], "application/pdf")
        self.assertTrue(doc["path"].startswith(f"{folder}/{doc['id']}_Q4_Report.pdf"))
        doc_stat = self.docker_exec(f"stat -c '%a %s' {doc['path']}").stdout.strip()
        self.assertEqual(doc_stat, f"600 {len(pdf)}")
        st, content_type, body = self.api_bytes("GET", f"{attachments_path}/{doc['id']}")
        self.assertEqual((st, content_type, body), (200, "application/pdf", pdf))

        # The transcript can download each image back, byte for byte.
        st, content_type, body = self.api_bytes("GET", f"{attachments_path}/{first['id']}")
        self.assertEqual((st, content_type, body), (200, "image/png", png))
        st, _, _ = self.api_bytes("GET", f"{attachments_path}/{first['id']}", token=None)
        self.assertEqual(st, 401)
        st, _, _ = self.api_bytes("GET", f"{attachments_path}/..%2F..%2F..%2Fconfig.json")
        self.assertEqual(st, 404)

        # Sending: the agent is handed both paths, is allowed to read them, and opens the files.
        st, sent = self.api(
            "POST",
            f"/api/tabs/{tab_id}/messages",
            {"text": "What is wrong in these screenshots?", "attachments": [first["id"], second["id"]]},
        )
        self.assertEqual(st, 200, sent)
        self.assertEqual([a["id"] for a in sent["userMessage"]["attachments"]], [first["id"], second["id"]])
        self.assertEqual(sent["userMessage"]["text"], "What is wrong in these screenshots?")
        _, messages = self.wait_for_tab_idle(tab_id, min_messages=2)
        reply = messages[-1]["text"]
        self.assertIn(f"image={first['id']}.png:{len(png)}", reply)
        self.assertIn(f"image={second['id']}.jpg:{len(jpeg)}", reply)
        self.assertNotIn("image-unreadable", reply)
        self.assertNotIn("image-outside-add-dir", reply)

        # An image with no text is a complete message, and works on the resumed session too.
        st, _, raw = self.api_bytes("POST", attachments_path, png + b"third")
        third = json.loads(raw)["attachment"]
        st, sent = self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "", "attachments": [third["id"]]})
        self.assertEqual(st, 200, sent)
        _, messages = self.wait_for_tab_idle(tab_id, min_messages=4)
        self.assertIn("resumed=yes", messages[-1]["text"])
        self.assertIn(f"image={third['id']}.png:{len(png) + 5}", messages[-1]["text"])
        self.assertEqual(messages[-2]["attachments"][0]["id"], third["id"])

        # A non-image file reaches the agent with --add-dir read access too.
        st, sent = self.api(
            "POST",
            f"/api/tabs/{tab_id}/messages",
            {"text": "Summarize this report", "attachments": [doc["id"]]},
        )
        self.assertEqual(st, 200, sent)
        _, messages = self.wait_for_tab_idle(tab_id, min_messages=6)
        file_reply = messages[-1]["text"]
        self.assertIn(f"image={doc['id']}_Q4_Report.pdf:{len(pdf)}", file_reply)
        self.assertNotIn("image-unreadable", file_reply)
        self.assertNotIn("image-outside-add-dir", file_reply)

        # An unknown attachment id fails the send instead of quietly dropping the attachment.
        st, err = self.api("POST", f"/api/tabs/{tab_id}/messages", {"text": "x", "attachments": ["att_dead"]})
        self.assertEqual(st, 400, err)
        self.assertIn("att_dead", err["error"])

        # Shell tabs take no images.
        st, shell_tab = self.api("POST", "/api/tabs", {"agent": "shell", "cwd": "/home/vmuser"})
        self.assertEqual(st, 200)
        st, _, raw = self.api_bytes("POST", f"/api/tabs/{shell_tab['tab']['id']}/attachments", png)
        self.assertEqual(st, 400, raw)

        self.api("DELETE", f"/api/tabs/{shell_tab['tab']['id']}")
        self.api("DELETE", f"/api/tabs/{tab_id}")

    def test_08_tab_crud_defaults_and_cwd_normalization(self) -> None:
        self.ensure_bootstrapped()
        st, created = self.api(
            "POST",
            "/api/tabs",
            {"agent": "claude", "cwd": "/tmp/../home/vmuser/projects"},
        )
        self.assertEqual(st, 200)
        tab = created["tab"]
        tab_id = tab["id"]
        shell_tab_id = None
        try:
            self.assertEqual(tab["cwd"], "/home/vmuser/projects")
            self.assertEqual(tab["title"], "Claude · projects")

            # PATCH title, cwd normalization, and status=done on an agent tab.
            p_st, patched = self.api(
                "PATCH",
                f"/api/tabs/{tab_id}",
                {
                    "title": "Normalized Agent",
                    "cwd": "/home/vmuser/projects/..",
                    "status": "done",
                },
            )
            self.assertEqual(p_st, 200)
            self.assertEqual(patched["tab"]["title"], "Normalized Agent")
            self.assertEqual(patched["tab"]["cwd"], "/home/vmuser")
            self.assertEqual(patched["tab"]["status"], "done")

            # Shell tabs always start in $HOME with title "Terminal", ignore systemPrompt, and reject PATCH cwd.
            sh_st, sh_created = self.api(
                "POST",
                "/api/tabs",
                {"agent": "shell", "cwd": "/home/vmuser/projects", "systemPrompt": "ignored-for-shell"},
            )
            self.assertEqual(sh_st, 200)
            shell_tab = sh_created["tab"]
            shell_tab_id = shell_tab["id"]
            self.assertEqual(shell_tab["cwd"], "/home/vmuser")
            self.assertEqual(shell_tab["title"], "Terminal")
            self.assertIsNone(shell_tab["systemPrompt"])

            bad_cwd_st, _ = self.api("PATCH", f"/api/tabs/{shell_tab_id}", {"cwd": "/home/vmuser/projects"})
            self.assertEqual(bad_cwd_st, 400)

            p_sh_st, p_sh = self.api(
                "PATCH",
                f"/api/tabs/{shell_tab_id}",
                {"title": "My Terminal", "systemPrompt": "still-ignored", "status": "done"},
            )
            self.assertEqual(p_sh_st, 200)
            self.assertEqual(p_sh["tab"]["title"], "My Terminal")
            self.assertIsNone(p_sh["tab"]["systemPrompt"])
            self.assertEqual(p_sh["tab"]["status"], "idle")

            st_list, listed = self.api("GET", "/api/tabs")
            self.assertEqual(st_list, 200)
            self.assertEqual(listed["activeTabId"], shell_tab_id)
        finally:
            if shell_tab_id:
                self.api("DELETE", f"/api/tabs/{shell_tab_id}")
            self.api("DELETE", f"/api/tabs/{tab_id}")


if __name__ == "__main__":
    unittest.main()
