#!/usr/bin/env python3
"""Host-driven E2E verification suite for the R8-minified, non-debuggable release APK.

Runs against a live Android emulator running `:app:releaseE2e` (`isMinifyEnabled=true`,
`isShrinkResources=true`, `isDebuggable=false`, `OFFICIAL_RELEASE_BUILD=true`) paired with a
real zero-dependency Linux Docker VM (`sshd` + static Rust `agentsterm-daemon`) and a local
mock HTTP update server.

Invoked by `python3 -m infra android-release-e2e` via `python3 -m infra native-retries unittest`.
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import tempfile
import time
import unittest
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

from infra.release.verify_apk import verify_release_apk
from infra.runners.android_release_e2e import (
    DEFAULT_APP_APK,
    DEFAULT_CONTAINER_NAME,
    DEFAULT_DAEMON_BINARY,
    DEFAULT_DAEMON_PORT,
    DEFAULT_MAPPING_FILE,
    DEFAULT_SSH_PORT,
    TARGET_APP_PACKAGE,
    build_ui_helper_command,
    verify_r8_mapping_invariants,
)
from infra.runners.emulator_diagnostics import capture_device_failure_snapshot, device_clock_now

HELPER_TEST_CLASS = "com.appevol.agentsterm.releasee2e.ReleaseE2eUiHelperTest"
PNG_MAGIC = b"\x89PNG\r\n\x1a\n"
FATAL_LOGCAT_MARKERS: Tuple[str, ...] = (
    "FATAL EXCEPTION",
    "UnsatisfiedLinkError",
    "ClassNotFoundException",
    "NoSuchMethodError",
    "JsonDataException",
    "Cannot serialize Kotlin type",
)
_STAGED_IMAGE_BYTES_RE = re.compile(r"stagedImageBytes=(\d+)")


def _env_path(key: str, default: Path) -> Path:
    raw = os.environ.get(key, "").strip()
    return Path(raw) if raw else default


def _env_int(key: str, default: int) -> int:
    raw = os.environ.get(key, "").strip()
    return int(raw) if raw else default


class ReleaseApkE2ETest(unittest.TestCase):
    """End-to-end verification of the R8-minified non-debuggable APK and `agents_term_app_cli`."""

    apk_path: Path
    mapping_path: Path
    daemon_binary: Path
    container_name: str
    ssh_port: int
    daemon_port: int
    token_file: Optional[Path]
    diagnostics_dir: Optional[Path]
    _logcat_since: Optional[str] = None
    _cached_token: Optional[str] = None

    @classmethod
    def setUpClass(cls) -> None:
        cls.apk_path = _env_path("RELEASE_E2E_APK_PATH", DEFAULT_APP_APK)
        cls.mapping_path = _env_path("RELEASE_E2E_MAPPING_PATH", DEFAULT_MAPPING_FILE)
        cls.daemon_binary = _env_path("RELEASE_E2E_DAEMON_BINARY", DEFAULT_DAEMON_BINARY)
        cls.container_name = os.environ.get("RELEASE_E2E_CONTAINER_NAME", DEFAULT_CONTAINER_NAME)
        cls.ssh_port = _env_int("RELEASE_E2E_SSH_PORT", DEFAULT_SSH_PORT)
        cls.daemon_port = _env_int("RELEASE_E2E_DAEMON_PORT", DEFAULT_DAEMON_PORT)
        raw_token_file = os.environ.get("RELEASE_E2E_TOKEN_FILE", "").strip()
        cls.token_file = Path(raw_token_file) if raw_token_file else None
        cls._cached_token = None
        raw_diagnostics_dir = os.environ.get("RELEASE_E2E_DIAGNOSTICS_DIR", "").strip()
        cls.diagnostics_dir = Path(raw_diagnostics_dir) if raw_diagnostics_dir else None

    def setUp(self) -> None:
        # Device clock at test start, so a failure snapshot can pull exactly this test's logcat.
        self._logcat_since = device_clock_now()

    # ------------------------------------------------------------------
    # Helpers: ADB, Docker VM, UiAutomator helper, and agents_term_app_cli
    # ------------------------------------------------------------------

    def _run_cmd(
        self,
        cmd: List[str],
        *,
        stdin_text: Optional[str] = None,
        timeout: int = 60,
        check: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        proc = subprocess.run(
            cmd,
            input=stdin_text,
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        if check and proc.returncode != 0:
            self.fail(
                f"Command failed (exit {proc.returncode}): {' '.join(cmd)}\n"
                f"--- stdout ---\n{proc.stdout}\n--- stderr ---\n{proc.stderr}"
            )
        return proc

    def _adb(self, *args: str, timeout: int = 60, check: bool = True) -> subprocess.CompletedProcess[str]:
        return self._run_cmd(["adb", *args], timeout=timeout, check=check)

    def _docker_exec(
        self,
        command: str,
        *,
        user: str = "vmuser",
        timeout: int = 30,
        check: bool = True,
    ) -> subprocess.CompletedProcess[str]:
        return self._run_cmd(
            ["docker", "exec", "-u", user, self.container_name, "sh", "-lc", command],
            timeout=timeout,
            check=check,
        )

    def _run_ui_helper(self, method: str, extra_args: Optional[Dict[str, str]] = None, *, timeout: int = 180) -> str:
        cmd = build_ui_helper_command(HELPER_TEST_CLASS, method, extra_args=extra_args)
        proc = self._run_cmd(cmd, timeout=timeout, check=False)
        combined = f"{proc.stdout}\n{proc.stderr}"
        if proc.returncode != 0 or "OK (1 test)" not in combined:
            self._snapshot_failure(f"ui-helper-{method}")
            self.fail(f"UiAutomator helper {method} failed (exit {proc.returncode}):\n{combined}")
        return proc.stdout

    def _snapshot_failure(self, label: str) -> None:
        """Save what the device shows right now; the end-of-suite bundle is taken after all retries."""
        if self.diagnostics_dir is None:
            return
        saved = capture_device_failure_snapshot(
            self.diagnostics_dir,
            test_id=self.id(),
            label=label,
            logcat_since=self._logcat_since,
        )
        if saved is not None:
            print(f"Failure snapshot saved to {saved}", flush=True)

    def _read_daemon_token(self) -> str:
        cached = type(self)._cached_token
        if cached:
            return cached
        if self.token_file is not None and self.token_file.is_file():
            tok = self.token_file.read_text(encoding="utf-8").strip()
            if tok:
                type(self)._cached_token = tok
                return tok
        proc = self._docker_exec("cat /home/vmuser/.agents-term/config.json", check=False)
        if proc.returncode != 0 or not proc.stdout.strip():
            return ""
        cfg = json.loads(proc.stdout)
        tok = str(cfg.get("token", "")).strip()
        if tok:
            type(self)._cached_token = tok
            if self.token_file is not None:
                fd = os.open(str(self.token_file), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
                with os.fdopen(fd, "w", encoding="utf-8") as handle:
                    handle.write(tok)
        return tok

    def _app_cli_raw(
        self,
        *args: str,
        timeout: int = 45,
        token: Optional[str] = None,
    ) -> subprocess.CompletedProcess[str]:
        tok = token if token is not None else self._read_daemon_token()
        self.assertTrue(tok, "Daemon bearer token is not available yet")
        cmd = [
            str(self.daemon_binary),
            "app",
            "--host",
            "127.0.0.1",
            "--port",
            str(self.daemon_port),
            "--token-stdin",
            *args,
        ]
        return self._run_cmd(cmd, stdin_text=f"{tok}\n", timeout=timeout, check=False)

    def _app_cli_json(
        self,
        *args: str,
        expect_exit: int = 0,
        timeout: int = 45,
    ) -> Dict[str, Any]:
        proc = self._app_cli_raw(*args, timeout=timeout)
        if proc.returncode != expect_exit:
            self.fail(
                f"agents_term_app_cli {' '.join(args)} returned exit {proc.returncode} (expected {expect_exit})\n"
                f"stdout={proc.stdout}\nstderr={proc.stderr}"
            )
        raw = proc.stdout.strip() if expect_exit == 0 else (proc.stderr.strip() or proc.stdout.strip())
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError as exc:
            self.fail(f"Non-JSON output from agents_term_app_cli {' '.join(args)}: {raw!r} ({exc})")
        self.assertIsInstance(parsed, dict)
        return parsed

    def _daemon_api(self, method: str, path: str, body: Optional[Dict[str, Any]] = None) -> Tuple[int, Any]:
        tok = self._read_daemon_token()
        self.assertTrue(tok, "Daemon bearer token is not available yet")
        url = f"http://127.0.0.1:{self.daemon_port}{path}"
        data = json.dumps(body).encode("utf-8") if body is not None else None
        headers = {"Authorization": f"Bearer {tok}"}
        if data is not None:
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                raw = resp.read().decode("utf-8")
                return resp.status, json.loads(raw) if raw else None
        except urllib.error.HTTPError as err:
            try:
                raw = err.read().decode("utf-8")
            finally:
                err.close()
            try:
                return err.code, json.loads(raw) if raw else None
            except json.JSONDecodeError:
                return err.code, raw

    def _wait_until(
        self,
        description: str,
        predicate: Callable[[], Any],
        *,
        timeout: float = 30.0,
        interval: float = 0.4,
    ) -> Any:
        deadline = time.monotonic() + timeout
        last_exc: Optional[BaseException] = None
        while time.monotonic() < deadline:
            try:
                val = predicate()
                if val:
                    return val
            except Exception as exc:  # noqa: BLE001 - polling transient UI/network state
                last_exc = exc
            time.sleep(interval)
        detail = f" (last error: {last_exc})" if last_exc is not None else ""
        self._snapshot_failure(f"timeout-{description}")
        raise AssertionError(f"Timed out after {timeout:.1f}s waiting for {description}{detail}")

    @staticmethod
    def _collect_ui_nodes(result: Dict[str, Any]) -> List[Dict[str, Any]]:
        """Walk hierarchical `result['roots']` in pre-order, falling back to flat `result['nodes']`."""
        roots = result.get("roots")
        if isinstance(roots, list):
            collected: List[Dict[str, Any]] = []
            stack: List[Dict[str, Any]] = list(reversed(roots))
            while stack:
                node = stack.pop()
                if not isinstance(node, dict):
                    continue
                collected.append(node)
                children = node.get("children")
                if isinstance(children, list) and children:
                    stack.extend(reversed(children))
            return collected
        return list(result.get("nodes", []))

    @staticmethod
    def _matches_ui_filter(
        node: Dict[str, Any],
        *,
        tag: Optional[str] = None,
        text: Optional[str] = None,
    ) -> bool:
        if tag is not None and node.get("tag") != tag:
            return False
        if text is not None:
            needle = text.lower()
            candidates = (
                node.get("text"),
                node.get("value"),
                node.get("description"),
                node.get("contentDescription"),
            )
            if not any(isinstance(c, str) and needle in c.lower() for c in candidates):
                return False
        return True

    def _ui_nodes(self, *, tag: Optional[str] = None, text: Optional[str] = None) -> List[Dict[str, Any]]:
        args: List[str] = ["ui"]
        if tag is not None:
            args.extend(["--tag", tag])
        if text is not None:
            args.extend(["--text", text])
        resp = self._app_cli_json(*args)
        self.assertTrue(resp.get("ok"), resp)
        nodes = self._collect_ui_nodes(resp["result"])
        if tag is not None or text is not None:
            nodes = [n for n in nodes if self._matches_ui_filter(n, tag=tag, text=text)]
        return nodes

    def _wait_for_tag(self, tag: str, *, timeout: float = 20.0) -> Dict[str, Any]:
        return self._wait_until(
            f"UI node tag={tag!r}",
            lambda: (self._ui_nodes(tag=tag) or [None])[0],
            timeout=timeout,
        )

    def _wait_for_tag_gone(self, tag: str, *, timeout: float = 20.0) -> None:
        self._wait_until(
            f"UI node tag={tag!r} to disappear",
            lambda: len(self._ui_nodes(tag=tag)) == 0,
            timeout=timeout,
        )

    def _wait_for_stable_bounds(
        self,
        tag: str,
        *,
        timeout: float = 10.0,
        interval: float = 0.25,
        allow_gone: bool = False,
    ) -> Optional[Dict[str, Any]]:
        """Wait until `tag` reports identical non-empty bounds across two consecutive polls.

        When `allow_gone` is True, returns None immediately if the node disappears.
        """
        prev_bounds: Optional[List[int]] = None
        gone = False

        def _check() -> Any:
            nonlocal prev_bounds, gone
            nodes = self._ui_nodes(tag=tag)
            if not nodes:
                prev_bounds = None
                if allow_gone:
                    gone = True
                    return True
                return None
            node = nodes[0]
            bounds = node.get("bounds") or node.get("b") or []
            if len(bounds) != 4 or int(bounds[2]) <= int(bounds[0]) or int(bounds[3]) <= int(bounds[1]):
                prev_bounds = None
                return None
            cur = [int(v) for v in bounds]
            if prev_bounds == cur:
                return node
            prev_bounds = cur
            return None

        result = self._wait_until(
            f"UI node tag={tag!r} bounds to stabilize",
            _check,
            timeout=timeout,
            interval=interval,
        )
        return None if gone else result

    def _scroll_to_tag(self, tag: str, *, direction: str = "down", max_scrolls: int = 8) -> Dict[str, Any]:
        last_node: Optional[Dict[str, Any]] = None
        for _ in range(max_scrolls + 1):
            resp = self._app_cli_json("ui", "--tag", tag)
            self.assertTrue(resp.get("ok"), resp)
            result = resp["result"]
            screen_height = int(result.get("height", 0) or 0)
            nodes = [n for n in self._collect_ui_nodes(result) if self._matches_ui_filter(n, tag=tag)]
            if nodes:
                node = nodes[0]
                last_node = node
                bounds = node.get("bounds") or [0, 0, 0, 0]
                height_px = int(bounds[3]) - int(bounds[1]) if len(bounds) == 4 else 0
                center_y = int((node.get("center") or [0, 0])[1])
                in_safe_band = screen_height <= 0 or (height_px >= 16 and 96 <= center_y <= max(96, screen_height - 64))
                if in_safe_band:
                    return node
            self._app_cli_json("scroll", direction)
        if last_node is not None:
            return last_node
        raise AssertionError(f"Could not find UI tag {tag!r} after {max_scrolls} '{direction}' scrolls")

    def _bootstrap_over_real_ssh(self) -> Dict[str, Any]:
        self._run_ui_helper(
            "bootstrapOverRealSshAndEnableAppCli",
            extra_args={
                "sshHost": "127.0.0.1",
                "sshPort": str(self.ssh_port),
                "sshUser": "vmuser",
                "sshPass": "agentsterm-e2e-pass",
                "daemonPort": str(self.daemon_port),
            },
        )
        self._wait_until("daemon config.json token in Docker VM", self._read_daemon_token, timeout=20.0)

        def _ready() -> Optional[Dict[str, Any]]:
            proc = self._app_cli_raw("status")
            if proc.returncode != 0:
                return None
            data = json.loads(proc.stdout)
            if data.get("ready") and data.get("controlReady"):
                return data
            return None

        return self._wait_until("agents_term_app_cli ready + controlReady", _ready, timeout=30.0)

    def _dismiss_ime_if_visible(self) -> None:
        ui_resp = self._app_cli_json("ui")
        header = ui_resp.get("result", {}).get("header", {})
        if isinstance(header, dict) and isinstance(header.get("ime"), dict) and header["ime"].get("visible"):
            self._app_cli_json("key", "back")

            def _ime_hidden() -> bool:
                hdr = self._app_cli_json("ui").get("result", {}).get("header", {})
                return not (isinstance(hdr, dict) and isinstance(hdr.get("ime"), dict) and hdr["ime"].get("visible"))

            self._wait_until("soft keyboard to hide", _ime_hidden, timeout=5.0, interval=0.25)

    def _ensure_ready_on_workspace(self) -> Dict[str, Any]:
        tok = self._read_daemon_token()
        if tok:
            proc = self._app_cli_raw("status", token=tok)
            if proc.returncode == 0:
                data = json.loads(proc.stdout)
                if data.get("ready") and data.get("controlReady"):
                    for _ in range(6):
                        state = self._app_cli_json("state")
                        screen = state["result"]["ui"].get("screen", "")
                        if screen == "settings":
                            self._app_cli_json("tap", "--tag", "settings_back_button")
                        elif self._ui_nodes(tag="artifact_viewer_close"):
                            self._app_cli_json("tap", "--tag", "artifact_viewer_close")
                        elif self._ui_nodes(tag="inline_image_viewer_close"):
                            self._app_cli_json("tap", "--tag", "inline_image_viewer_close")
                        elif self._ui_nodes(tag="attachment_viewer_close"):
                            self._app_cli_json("tap", "--tag", "attachment_viewer_close")
                        elif (
                            self._ui_nodes(tag="create_tab_button")
                            or self._ui_nodes(tag="artifact_share_sheet")
                            or self._ui_nodes(tag="menu_app_settings")
                        ):
                            self._app_cli_json("key", "back")
                        elif self._ui_nodes(tag="quick_tab_new_button") or self._ui_nodes(tag="empty_new_tab_button"):
                            self._dismiss_ime_if_visible()
                            target_tag = (
                                "empty_new_tab_button"
                                if self._ui_nodes(tag="empty_new_tab_button")
                                else "quick_tab_new_button"
                            )
                            self._wait_for_stable_bounds(target_tag, timeout=5.0)
                            return data
                        else:
                            self._app_cli_json("key", "back")
                        time.sleep(0.35)
                    self._wait_until(
                        "workspace root ready without open modal sheets",
                        lambda: (
                            not self._ui_nodes(tag="create_tab_button")
                            and not self._ui_nodes(tag="artifact_share_sheet")
                            and not self._ui_nodes(tag="inline_image_viewer")
                            and not self._ui_nodes(tag="attachment_viewer")
                            and bool(
                                self._ui_nodes(tag="quick_tab_new_button") or self._ui_nodes(tag="empty_new_tab_button")
                            )
                        ),
                        timeout=10.0,
                    )
                    self._dismiss_ime_if_visible()
                    return data
        return self._bootstrap_over_real_ssh()

    def _create_tab(self, agent: str, title: str) -> str:
        agent_tag = f"agent_option_{agent}"

        def _resolve_new_tab_tag() -> Optional[str]:
            if self._ui_nodes(tag="empty_new_tab_button"):
                return "empty_new_tab_button"
            if self._ui_nodes(tag="quick_tab_new_button"):
                return "quick_tab_new_button"
            return None

        new_tab_tag = str(self._wait_until("new tab button", _resolve_new_tab_tag, timeout=10.0))
        self._wait_for_stable_bounds(new_tab_tag, timeout=10.0)
        self._app_cli_json("tap", "--tag", new_tab_tag)
        last_open_tap_at = time.monotonic()

        def _new_tab_sheet_open() -> bool:
            nonlocal last_open_tap_at
            if self._ui_nodes(tag=agent_tag):
                return True
            if self._ui_nodes(tag="create_tab_button"):
                return False
            now = time.monotonic()
            if now - last_open_tap_at >= 3.0:
                current_tag = _resolve_new_tab_tag()
                if current_tag is not None:
                    node = self._wait_for_stable_bounds(current_tag, timeout=3.0, allow_gone=True)
                    if node is not None and bool(node.get("enabled", True)):
                        proc = self._app_cli_raw("tap", "--tag", current_tag)
                        last_open_tap_at = time.monotonic()
                        if proc.returncode != 0 and not self._ui_nodes(tag=agent_tag):
                            raise RuntimeError(
                                f"agents_term_app_cli tap --tag {current_tag} failed ({proc.returncode}): "
                                f"{proc.stdout}\n{proc.stderr}"
                            )
            return False

        self._wait_until(f"UI node tag={agent_tag!r}", _new_tab_sheet_open, timeout=20.0)
        # Wait for the modal sheet slide-up animation to settle before tapping an option row.
        self._wait_for_stable_bounds(agent_tag, timeout=10.0)
        self._app_cli_json("tap", "--tag", agent_tag)
        if agent == "shell":
            self._wait_for_tag("new_tab_shell_description")
        self._scroll_to_tag("new_tab_name_input")
        self._app_cli_json("type", "--tag", "new_tab_name_input", "--replace", title)
        if not self._ui_nodes(tag="create_tab_button"):
            self._app_cli_json("key", "back")
        # Wait for IME/sheet animations to settle so tap coordinates do not land on a stale button position.
        self._wait_for_stable_bounds("create_tab_button")
        self._app_cli_json("tap", "--tag", "create_tab_button")

        last_tap_at = time.monotonic()

        def _create_tab_dismissed() -> bool:
            nonlocal last_tap_at
            nodes = self._ui_nodes(tag="create_tab_button")
            if not nodes:
                return True
            node = nodes[0]
            text = str(node.get("text") or "")
            enabled = bool(node.get("enabled", True))
            now = time.monotonic()
            if enabled and "creating" not in text.lower() and now - last_tap_at >= 3.0:
                if self._wait_for_stable_bounds("create_tab_button", timeout=3.0, allow_gone=True) is None:
                    return True
                proc = self._app_cli_raw("tap", "--tag", "create_tab_button")
                last_tap_at = time.monotonic()
                if proc.returncode != 0:
                    if not self._ui_nodes(tag="create_tab_button"):
                        return True
                    raise RuntimeError(
                        f"agents_term_app_cli tap --tag create_tab_button failed ({proc.returncode}): "
                        f"{proc.stdout}\n{proc.stderr}"
                    )
            return False

        self._wait_until(
            "UI node tag='create_tab_button' to disappear",
            _create_tab_dismissed,
            timeout=20.0,
        )

        def _selected_tab_id() -> Optional[str]:
            ws = self._app_cli_json("state")["result"]["workspace"]
            selected = ws.get("selectedTabId")
            for tab in ws.get("tabs", []):
                if tab.get("id") == selected and tab.get("title") == title:
                    return str(selected)
            return None

        return str(self._wait_until(f"new tab {title!r} selected", _selected_tab_id, timeout=20.0))

    # ------------------------------------------------------------------
    # Test Cases (ordered so the full suite runs once without re-bootstrapping,
    # while every case remains self-healing if retried in isolation)
    # ------------------------------------------------------------------

    def test_01_apk_packaging_non_debuggable_and_r8_minified(self) -> None:
        """Verify `android:debuggable=false`, R8 obfuscation + keep rules, JNI libs, and on-device flags."""
        summary = verify_release_apk(
            self.apk_path,
            expected_package=TARGET_APP_PACKAGE,
            allow_debug_signer=True,
            mapping_file=self.mapping_path,
        )
        self.assertTrue(any("debuggable=false" in line for line in summary), summary)

        mapping_errors = verify_r8_mapping_invariants(self.mapping_path)
        self.assertEqual(mapping_errors, [], "\n".join(mapping_errors))

        with zipfile.ZipFile(self.apk_path) as zf:
            entries = set(zf.namelist())
        self.assertIn("lib/x86_64/libghostty_vt_jni.so", entries)
        self.assertIn("lib/arm64-v8a/libghostty_vt_jni.so", entries)

        dumpsys = self._adb("shell", "dumpsys", "package", TARGET_APP_PACKAGE).stdout
        pkg_flags = [line for line in dumpsys.splitlines() if "pkgFlags=[" in line]
        self.assertTrue(pkg_flags, f"Expected pkgFlags in dumpsys package {TARGET_APP_PACKAGE}")
        for line in pkg_flags:
            self.assertNotIn("DEBUGGABLE", line, f"Installed APK must not be debuggable: {line}")

    def test_02_real_ssh_bootstrap_jsch_handshake_and_app_cli_ready(self) -> None:
        """Run real JSch SSH handshake + host-key confirm + remote daemon bootstrap on minified APK."""
        status = self._bootstrap_over_real_ssh()
        self.assertTrue(status.get("ready"), status)
        self.assertTrue(status.get("controlReady"), status)
        app_version = str((status.get("activeClient") or {}).get("appVersion", ""))
        self.assertIn("debug=false", app_version, f"Expected non-debug build in appVersion: {status!r}")

        token = self._read_daemon_token()
        state_json = json.dumps(self._app_cli_json("state"))
        logs_json = json.dumps(self._app_cli_json("logs", "--limit", "50"))
        self.assertNotIn(token, state_json, "Bearer token leaked in app state output")
        self.assertNotIn(token, logs_json, "Bearer token leaked in app logs output")

    def test_03_app_cli_inspection_screenshot_dump_and_recording_gate(self) -> None:
        """Exercise all read/diagnostic `agents_term_app_cli` commands against the minified APK."""
        self._ensure_ready_on_workspace()

        ping = self._app_cli_json("ping")
        self.assertTrue(ping["result"]["pong"], ping)
        self.assertIn("debug=false", str(ping["result"].get("appVersion", "")))

        state = self._app_cli_json("state")
        self.assertEqual(state["result"]["workspace"]["connectionState"], "CONNECTED")
        self.assertEqual(state["result"]["ui"]["screen"], "workspace")

        logs = self._app_cli_json("logs", "--limit", "25")
        self.assertGreater(logs["result"]["returnedCount"], 0, logs)
        self.assertIsInstance(logs["result"]["events"], list)

        logcat = self._app_cli_json("logcat", "--lines", "120")
        self.assertTrue(str(logcat["result"].get("text", "")).strip(), "Expected non-empty app logcat")

        crash = self._app_cli_json("crash")
        self.assertFalse(crash["result"]["hasCrash"], crash)

        ui_json = self._app_cli_json("ui")
        ui_result = ui_json["result"]
        self.assertGreater(ui_result["nodeCount"], 0, ui_json)
        self.assertIsInstance(ui_result.get("roots"), list, ui_json)
        tags = {node.get("tag") for node in self._collect_ui_nodes(ui_result) if node.get("tag")}
        self.assertIn("quick_tab_new_button", tags)
        self.assertIn("overflow_menu_button", tags)

        brief_proc = self._app_cli_raw("ui", "--brief")
        self.assertEqual(brief_proc.returncode, 0, brief_proc.stderr)
        self.assertIn("#quick_tab_new_button", brief_proc.stdout)
        self.assertIn("window[", brief_proc.stdout)

        # Verify single-RPC `--ui-diff` + reliable modal `key back` dismissal without screenshots.
        open_diff = self._app_cli_json("tap", "--tag", "quick_tab_new_button", "--ui-diff", "--settle", "0.4")
        self.assertTrue(open_diff.get("ok"), open_diff)
        self.assertIsInstance(open_diff["result"].get("uiDiff"), dict, open_diff)
        self.assertTrue(open_diff["result"]["uiDiff"].get("changed"), open_diff)
        close_diff = self._app_cli_json("key", "back", "--ui-diff", "--settle", "0.4")
        self.assertTrue(close_diff.get("ok"), close_diff)
        self.assertIn(close_diff["result"].get("outcome"), ("dismissed", "navigated"), close_diff)
        self.assertIsInstance(close_diff["result"].get("uiDiff"), dict, close_diff)
        self._wait_for_tag_gone("create_tab_button", timeout=10.0)

        with tempfile.TemporaryDirectory(prefix="release-e2e-shot-") as tmp_dir:
            shot_path = Path(tmp_dir) / "workspace.png"
            shot_resp = self._app_cli_json("screenshot", "-o", str(shot_path))
            self.assertTrue(shot_resp.get("ok"), shot_resp)
            self.assertTrue(shot_path.is_file(), "Screenshot file was not written")
            raw_png = shot_path.read_bytes()
            self.assertTrue(raw_png.startswith(PNG_MAGIC), "Screenshot is not a valid PNG")
            self.assertGreater(len(raw_png), 1024, "Screenshot PNG unexpectedly tiny")

        dump_resp = self._app_cli_json("dump", "--note", "release-apk-e2e", timeout=60)
        self.assertTrue(dump_resp.get("ok"), dump_resp)
        remote_dir = str(dump_resp["result"].get("remoteDir", ""))
        self.assertTrue(remote_dir, dump_resp)
        check_files = self._docker_exec(
            f'test -s "{remote_dir}/summary.md" && test -s "{remote_dir}/state.json" '
            f'&& test -s "{remote_dir}/events.ndjson" && test -s "{remote_dir}/screenshot.png"'
        )
        self.assertEqual(check_files.returncode, 0)

        # Official Play release builds omit MEDIA_PROJECTION and screen recording commands completely.
        rec_err = self._app_cli_json("record", "status", expect_exit=4)
        self.assertEqual(rec_err.get("code"), "app_error", rec_err)
        self.assertIn("Unknown command 'record_status'", str(rec_err.get("error", "")), rec_err)

    def test_04_moshi_rest_ws_claude_chat_streaming_tool_calls_and_scroll(self) -> None:
        """Verify Moshi REST/WS chat streaming, tool calls, usage stats, and UI scroll via app CLI."""
        self._ensure_ready_on_workspace()
        tab_id = self._create_tab("claude", "Release Claude")
        self._wait_for_tag("composer_input")

        self._app_cli_json("type", "--tag", "composer_input", "--replace", "Verify release R8 streaming")
        self._wait_for_stable_bounds("send_button", timeout=10.0)
        self._app_cli_json("tap", "--tag", "send_button")

        def _assistant_done() -> Optional[Dict[str, Any]]:
            ws = self._app_cli_json("state")["result"]["workspace"]
            if ws.get("selectedTabId") != tab_id:
                return None
            for msg in ws.get("activeTabMessages", []):
                if (
                    msg.get("role") == "assistant"
                    and msg.get("status") == "complete"
                    and "Claude reply [sess=claude-sess-e2e-1" in msg.get("text", "")
                ):
                    return msg
            return None

        reply_msg = self._wait_until("Claude streaming reply complete", _assistant_done, timeout=30.0)
        tool_calls = reply_msg.get("toolCalls") or []
        self.assertTrue(any(tc.get("name") == "Bash" for tc in tool_calls), reply_msg)
        usage = reply_msg.get("usage") or {}
        self.assertEqual(usage.get("inputTokens"), 10, reply_msg)
        self.assertEqual(usage.get("outputTokens"), 20, reply_msg)

        def _tab_summary_ready() -> Optional[Dict[str, Any]]:
            ws = self._app_cli_json("state")["result"]["workspace"]
            tab_rec = next((t for t in ws.get("tabs", []) if t.get("id") == tab_id), None)
            if tab_rec is not None and tab_rec.get("taskSummary") == "Docker E2E Claude Task":
                return tab_rec
            return None

        self._wait_until("tab taskSummary == 'Docker E2E Claude Task'", _tab_summary_ready, timeout=10.0)

        scroll_down = self._app_cli_json("scroll", "down", "--tag", "chat_message_list")
        self.assertTrue(scroll_down.get("ok"), scroll_down)
        scroll_up = self._app_cli_json("scroll", "up", "--tag", "chat_message_list")
        self.assertTrue(scroll_up.get("ok"), scroll_up)

    def test_05_ghostty_jni_pty_terminal_command_output_and_resize(self) -> None:
        """Verify libghostty-vt JNI PTY rendering, shell input/output, toolbar keys, and resize."""
        self._ensure_ready_on_workspace()
        self._create_tab("shell", "Release PTY")

        self._wait_for_tag("pty_terminal_canvas", timeout=20.0)
        self._wait_for_tag("pty_terminal_input", timeout=10.0)
        self._wait_for_tag("pty_control_toolbar", timeout=10.0)
        self._wait_for_tag("pty_key_tab", timeout=10.0)
        self._wait_for_tag("pty_key_ctrl_c", timeout=10.0)
        self._wait_for_tag("pty_key_esc", timeout=10.0)

        def _canvas_text() -> str:
            nodes = self._ui_nodes(tag="pty_terminal_canvas")
            return str(nodes[0].get("text", "")) if nodes else ""

        self._wait_until(
            "initial PTY prompt rendered by libghostty-vt", lambda: bool(_canvas_text().strip()), timeout=20.0
        )

        self._wait_for_stable_bounds("pty_terminal_canvas", timeout=10.0)
        self._app_cli_json("tap", "--tag", "pty_terminal_canvas")
        self._wait_until(
            "pty_terminal_input focused",
            lambda: any(bool(n.get("focused")) for n in self._ui_nodes(tag="pty_terminal_input")),
            timeout=10.0,
            interval=0.25,
        )
        # Commit text directly through TerminalImeInputView's InputConnection so slow CI emulators
        # cannot drop ADB keystrokes while the soft keyboard animates in.
        self._app_cli_json("type", "--tag", "pty_terminal_input", "--submit", "echo GHOSTTY_R8_OK_77")
        self._wait_until(
            "GHOSTTY_R8_OK_77 on Ghostty canvas",
            lambda: "GHOSTTY_R8_OK_77" in _canvas_text(),
            timeout=20.0,
        )

        self._app_cli_json("type", "--tag", "pty_terminal_input", "--submit", 'echo "SZ:$(stty size):END"')
        self._wait_until(
            "stty size non-zero rows/cols output",
            lambda: bool(re.search(r"SZ:[1-9]\d*\s+[1-9]\d*:END", _canvas_text())),
            timeout=15.0,
        )

        self._wait_for_stable_bounds("pty_key_ctrl_c", timeout=10.0)
        self._app_cli_json("tap", "--tag", "pty_key_ctrl_c")

    def test_06_image_attachment_upload_agent_read_and_viewer_download(self) -> None:
        """Verify clipboard image paste, upload to VM, fake claude read, and full-screen download."""
        self._ensure_ready_on_workspace()
        tab_id = self._create_tab("claude", "Release Images")
        self._wait_for_tag("composer_plus_button")

        helper_out = self._run_ui_helper("pasteClipboardImageIntoComposer")
        match = _STAGED_IMAGE_BYTES_RE.search(helper_out)
        assert match is not None, f"Expected stagedImageBytes in helper output:\n{helper_out}"
        expected_bytes = int(match.group(1))
        self.assertGreater(expected_bytes, 0)

        self._app_cli_json("type", "--tag", "composer_input", "--replace", "Inspect attached release screenshot")
        self._wait_for_stable_bounds("send_button", timeout=10.0)
        self._app_cli_json("tap", "--tag", "send_button")

        expected_marker = f".png:{expected_bytes}"

        def _reply_saw_image() -> Optional[str]:
            ws = self._app_cli_json("state")["result"]["workspace"]
            if ws.get("selectedTabId") != tab_id:
                return None
            for msg in ws.get("activeTabMessages", []):
                if msg.get("role") == "assistant" and msg.get("status") == "complete":
                    text = str(msg.get("text", ""))
                    if expected_marker in text:
                        return text
            return None

        reply_text = str(self._wait_until(f"Claude reply containing {expected_marker}", _reply_saw_image, timeout=30.0))
        self.assertNotIn("image-unreadable", reply_text)
        self.assertNotIn("image-outside-add-dir", reply_text)

        self._dismiss_ime_if_visible()
        self._scroll_to_tag("message_attachments", direction="up", max_scrolls=4)
        self._wait_until("Sent image 1 of 1 node", lambda: bool(self._ui_nodes(text="Sent image 1 of 1")), timeout=15.0)
        self._app_cli_json("tap", "--text", "Sent image 1 of 1")
        self._wait_for_tag("attachment_viewer", timeout=15.0)
        self._wait_for_tag("attachment_viewer_image", timeout=30.0)
        self._app_cli_json("tap", "--tag", "attachment_viewer_close")
        self._wait_for_tag_gone("attachment_viewer", timeout=10.0)

        # Verify inline VM image rendering + full-screen zoom viewer in the R8-minified APK.
        self._app_cli_json("type", "--tag", "composer_input", "--replace", "INLINE_IMAGE_DEMO")
        self._wait_for_stable_bounds("send_button", timeout=10.0)
        self._app_cli_json("tap", "--tag", "send_button")

        def _inline_reply_ready() -> bool:
            ws = self._app_cli_json("state")["result"]["workspace"]
            if ws.get("selectedTabId") != tab_id:
                return False
            return any(
                msg.get("role") == "assistant"
                and msg.get("status") == "complete"
                and "Generated inline theme previews:" in str(msg.get("text", ""))
                for msg in ws.get("activeTabMessages", [])
            )

        self._wait_until("Claude inline image reply", _inline_reply_ready, timeout=30.0)
        self._dismiss_ime_if_visible()
        if self._ui_nodes(tag="scroll_to_bottom_fab"):
            self._wait_for_stable_bounds("scroll_to_bottom_fab", timeout=5.0, allow_gone=True)
            if self._ui_nodes(tag="scroll_to_bottom_fab"):
                self._app_cli_json("tap", "--tag", "scroll_to_bottom_fab")
                time.sleep(0.35)
        self._wait_until(
            "2 inline VM images rendered",
            lambda: len(self._ui_nodes(tag="markdown_inline_image")) >= 2,
            timeout=25.0,
        )
        self._wait_for_stable_bounds("markdown_inline_image", timeout=10.0)
        self._app_cli_json("tap", "--tag", "markdown_inline_image", "--index", "0")
        self._wait_for_tag("inline_image_viewer", timeout=15.0)
        self._wait_for_tag("inline_image_viewer_image", timeout=30.0)
        self._app_cli_json("tap", "--tag", "inline_image_viewer_close")
        self._wait_for_tag_gone("inline_image_viewer", timeout=10.0)

    def test_07_html_artifact_preview_viewer_and_file_share(self) -> None:
        """Verify HTML artifact creation, offscreen `artifact-preview`, viewer WebView, and `.html` share."""
        self._ensure_ready_on_workspace()
        tab_id = self._create_tab("claude", "Release Artifacts")
        self._wait_for_tag("composer_input")

        sample_html = (
            "<!doctype html><html><head><meta charset='utf-8'><title>Release R8 Artifact</title></head>"
            "<body style='margin:0;padding:24px;background:#102030;color:#fff;font-family:sans-serif'>"
            "<h1>Release Artifact Ready</h1>"
            "<script>console.log('artifact-r8-ok');</script>"
            "</body></html>"
        )
        status, created = self._daemon_api(
            "POST",
            f"/api/tabs/{tab_id}/artifacts",
            {"title": "Release R8 Artifact", "html": sample_html},
        )
        self.assertIn(status, (200, 201), f"Artifact create failed: HTTP {status} {created}")
        artifact_id = str(created["artifact"]["id"])

        with tempfile.TemporaryDirectory(prefix="release-e2e-artifact-") as tmp_dir:
            preview_path = Path(tmp_dir) / "artifact-preview.png"
            preview = self._app_cli_json(
                "artifact-preview",
                "--tab",
                tab_id,
                artifact_id,
                "-o",
                str(preview_path),
                timeout=60,
            )
            self.assertTrue(preview.get("ok"), preview)
            result = preview["result"]
            self.assertTrue(result.get("pageLoaded"), preview)
            viewport = result.get("viewport") or {}
            self.assertGreater(viewport.get("width", 0), 0, preview)
            console_lines = result.get("console") or []
            self.assertTrue(any("artifact-r8-ok" in line for line in console_lines), preview)
            self.assertTrue(preview_path.is_file(), "Artifact preview PNG was not saved")
            self.assertTrue(preview_path.read_bytes().startswith(PNG_MAGIC))

        open_tag = f"artifact_open_button_{artifact_id}"
        self._wait_for_tag(open_tag, timeout=20.0)
        self._wait_for_stable_bounds(open_tag, timeout=10.0)
        self._app_cli_json("tap", "--tag", open_tag)
        self._wait_for_tag("artifact_viewer_dialog", timeout=15.0)
        self._wait_for_tag("artifact_viewer_webview", timeout=20.0)

        self._wait_for_stable_bounds("artifact_viewer_share", timeout=10.0)
        self._app_cli_json("tap", "--tag", "artifact_viewer_share")
        self._wait_for_tag("artifact_share_sheet", timeout=15.0)
        self._scroll_to_tag("artifact_share_file_button", max_scrolls=4)
        self._wait_for_stable_bounds("artifact_share_file_button", timeout=10.0)
        self._app_cli_json("tap", "--tag", "artifact_share_file_button")
        self._run_ui_helper("verifyAndDismissSystemShareChooser")

        if self._ui_nodes(tag="artifact_viewer_close"):
            self._app_cli_json("tap", "--tag", "artifact_viewer_close")
            self._wait_for_tag_gone("artifact_viewer_dialog", timeout=10.0)

    def test_08_official_update_check_daemon_update_status_and_clean_logcat(self) -> None:
        """Verify Official channel `official-release-tag.txt` check, daemon update/rollback parsing, and clean logcat."""
        self._ensure_ready_on_workspace()

        self._app_cli_json("tap", "--tag", "overflow_menu_button")
        self._wait_for_tag("menu_app_settings")
        self._app_cli_json("tap", "--tag", "menu_app_settings")
        self._wait_for_tag("settings_back_button")

        version_node = self._scroll_to_tag("settings_version_summary", max_scrolls=4)
        self.assertTrue(str(version_node.get("text", "")).strip(), version_node)

        # Verify daemon update status endpoint & Moshi round-trip via Settings manual update button.
        manual_update_btn = self._scroll_to_tag("settings_manual_update_daemon_button", max_scrolls=6)
        self.assertTrue(manual_update_btn.get("enabled", True), manual_update_btn)
        self._app_cli_json("tap", "--tag", "settings_manual_update_daemon_button")

        def _saw_daemon_update_http() -> bool:
            events = self._app_cli_json("logs", "--category", "http", "--limit", "100")["result"]["events"]
            details = [str(ev.get("detail", "")) for ev in events]
            has_get = any("GET /api/daemon/update -> 200" in d for d in details)
            has_post = any("POST /api/daemon/update ->" in d for d in details)
            return has_get and has_post

        self._wait_until("GET and POST /api/daemon/update HTTP events", _saw_daemon_update_http, timeout=20.0)

        # Also verify daemon rollback endpoint JSON contract cleanly (no .prev binary -> structured 400/404/409).
        rb_status, rb_body = self._daemon_api("POST", "/api/daemon/rollback", {"whenBusy": "force"})
        self.assertIn(rb_status, (200, 400, 404, 409), f"Unexpected rollback status {rb_status}: {rb_body}")
        self.assertIsInstance(rb_body, dict, rb_body)

        # Verify Official (Google Play) build does not poll GitHub releases or offer APK sideloading.
        # UpdateChannelBadge puts `testTag("settings_app_update_channel")` on the outer Surface,
        # while the "Google Play" label sits on its child Text node.
        self._scroll_to_tag("settings_app_update_channel", max_scrolls=6)
        self._wait_until(
            "Google Play update channel badge text",
            lambda: bool(self._ui_nodes(text="Google Play")),
            timeout=10.0,
        )
        self._scroll_to_tag("settings_app_update_play_store_button", max_scrolls=4)
        status_nodes = self._ui_nodes(tag="settings_app_update_status")
        self.assertTrue(status_nodes, "Expected settings_app_update_status to be rendered")
        self.assertIn("Google Play", str(status_nodes[0].get("text", "")), status_nodes[0])
        self.assertEqual(self._ui_nodes(tag="settings_app_update_check_button"), [])
        self.assertEqual(self._ui_nodes(tag="settings_app_update_download_button"), [])
        update_events = self._app_cli_json("logs", "--category", "update", "--limit", "50")["result"]["events"]
        self.assertEqual(
            [ev for ev in update_events if "app_release_check" in str(ev.get("event", ""))],
            [],
            f"Play release build should never check GitHub releases: {update_events}",
        )

        # Official Play release builds hide the remote screen recording toggle (debug-only feature).
        self._scroll_to_tag("debug_remote_control_switch", max_scrolls=8)
        self.assertEqual(self._ui_nodes(tag="debug_remote_recording_switch"), [])

        # Return to Workspace and verify zero crashes or R8 reflection/JNI errors in logcat.
        self._app_cli_json("tap", "--tag", "settings_back_button")
        self._wait_for_tag("quick_tab_new_button")

        crash = self._app_cli_json("crash")
        self.assertFalse(crash["result"]["hasCrash"], crash)
        logcat_text = str(self._app_cli_json("logcat", "--lines", "400")["result"].get("text", ""))
        for marker in FATAL_LOGCAT_MARKERS:
            self.assertNotIn(marker, logcat_text, f"Found {marker!r} in minified app logcat")


if __name__ == "__main__":
    unittest.main()
