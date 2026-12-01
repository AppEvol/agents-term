"""Unit tests for Android emulator failure/retry diagnostics capture."""

from __future__ import annotations

import io
import json
import subprocess
import tempfile
import unittest
from pathlib import Path
from typing import List, Sequence
from unittest import mock

from infra.runners import android_e2e
from infra.runners import emulator_diagnostics as diag


class EmulatorDiagnosticsUnitTests(unittest.TestCase):
    def test_parse_pid_list_and_host_processes(self) -> None:
        self.assertEqual(diag.parse_pid_list(" 412 412  89 \n"), (89, 412))
        self.assertEqual(diag.parse_pid_list("not-a-pid"), ())

        ps_out = "\n".join(
            [
                "  PID  PPID     ELAPSED   RSS COMMAND         COMMAND",
                "  100     1       05:00  4096 systemd         /sbin/init",
                " 3190  3180       04:12 850000 qemu-system-x86 /usr/local/lib/android/sdk/emulator/qemu/linux-x86_64/qemu-system-x86_64 -avd test",
                " 3294     1       04:00 12000 adb             adb -L tcp:5037 fork-server server",
                " 9999   100       00:01  2048 python3         python3 run_android_microbenchmark.py",
            ]
        )
        adb_pids, qemu_pids, matched = diag.parse_host_processes(ps_out)
        self.assertEqual(adb_pids, (3294,))
        self.assertEqual(qemu_pids, (3190,))
        self.assertIn("qemu-system-x86_64", matched)
        self.assertIn("fork-server", matched)
        self.assertNotIn("systemd", matched)
        self.assertNotIn("python3", matched)

    def test_capture_failure_diagnostics_detects_adbd_restart_and_collects_bundle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tmp_dir = root / "tmp"
            tmp_dir.mkdir()
            (tmp_dir / "adb.1001.log").write_text("adb server transport disconnected\n", encoding="utf-8")
            crash_db = tmp_dir / "android-runner" / "emu-crash-37.3.10.db" / "completed"
            crash_db.mkdir(parents=True)
            (crash_db / "dump-1.dmp").write_bytes(b"minidump")

            gradle_log = root / "gradle.log"
            gradle_log.write_text("E/Device: Error during Sync: EOF\n", encoding="utf-8")

            junit_root = root / "junit"
            junit_dir = junit_root / "release"
            junit_dir.mkdir(parents=True)
            (junit_dir / "TEST-MarkdownMicrobenchmark.xml").write_text("<testsuite tests='1'/>", encoding="utf-8")
            (junit_dir / "utp.0.log").write_text("INFO: pulling outputs\n", encoding="utf-8")

            additional_dir = root / "additional"
            additional_dir.mkdir()
            (additional_dir / "partial.perfetto-trace").write_bytes(b"0" * 1234)

            baseline = diag.EmulatorBaseline(
                captured_at="2026-11-30T19:48:45Z",
                adb_version="Android Debug Bridge version 1.0.41",
                adb_devices="emulator-5554 device",
                host_adb_pids=(3294,),
                host_qemu_pids=(3190,),
                host_processes="3190 qemu-system-x86_64",
                guest_adbd_pids=(1050,),
                guest_processes="1050 adbd",
                guest_mem="Mem: 2500 1200 1300",
                guest_disk="/data 10G 2G 8G",
            )

            reconnected = {"ready": False}
            invoked: List[List[str]] = []

            def fake_run_capture(cmd: Sequence[str], *, timeout: int = 10) -> diag.CommandCapture:
                del timeout
                args = list(cmd)
                invoked.append(args)
                if args == ["adb", "get-state"]:
                    if not reconnected["ready"]:
                        return diag.CommandCapture(False, 1, "error: device offline", "exit 1")
                    return diag.CommandCapture(True, 0, "device")
                if args == ["adb", "devices", "-l"]:
                    state = "device" if reconnected["ready"] else "offline"
                    return diag.CommandCapture(True, 0, f"List of devices attached\nemulator-5554 {state}")
                if args[:2] == ["ps", "-eo"]:
                    return diag.CommandCapture(
                        True,
                        0,
                        "PID PPID ELAPSED RSS COMMAND COMMAND\n"
                        "3190 1 05:00 900000 qemu-system-x86 qemu-system-x86_64 -avd test\n"
                        "3294 1 05:00 15000 adb adb -L tcp:5037 fork-server server",
                    )
                if args == ["free", "-m"]:
                    return diag.CommandCapture(True, 0, "Mem: 16000 4000 12000")
                if args == ["df", "-h"]:
                    return diag.CommandCapture(True, 0, "/ 50G 20G 30G")
                if args == ["adb", "shell", "pidof", "adbd"]:
                    return diag.CommandCapture(True, 0, "4821")
                if args == ["adb", "shell", "ps", "-A", "-o", "PID,PPID,ETIME,RSS,ARGS"]:
                    return diag.CommandCapture(
                        True,
                        0,
                        "PID PPID ELAPSED RSS ARGS\n4821 1 00:01 4096 /apex/com.android.adbd/bin/adbd\n99 1 05:00 100 init",
                    )
                if args == ["adb", "shell", "free", "-m"]:
                    return diag.CommandCapture(True, 0, "Mem: 2500 2200 300")
                if args == ["adb", "shell", "df", "-h", "/data", "/sdcard"]:
                    return diag.CommandCapture(True, 0, "/data 6G 1G 5G")
                if args == ["adb", "shell", "ls", "-la", "/data/tombstones"]:
                    return diag.CommandCapture(False, 1, "ls: /data/tombstones: Permission denied", "exit 1")
                if args == ["adb", "shell", "su", "0", "ls", "-la", "/data/tombstones"]:
                    return diag.CommandCapture(True, 0, "-rw------- 1 tombstoned 12345 tombstone_00")
                if args[:4] == ["adb", "shell", "ls", "-laR"]:
                    return diag.CommandCapture(
                        True,
                        0,
                        "-rw-rw---- 1 u0_a1 25165824 MarkdownMicrobenchmark_parseRichChatReply_2026-11-30.perfetto-trace",
                    )
                if args[:5] == ["adb", "logcat", "-d", "-v", "threadtime"] and "crash" in args:
                    return diag.CommandCapture(True, 0, "11-30 19:50:58.700 F DEBUG : signal 11 (SIGSEGV) in adbd")
                if args[:5] == ["adb", "logcat", "-d", "-v", "threadtime"]:
                    return diag.CommandCapture(True, 0, "11-30 19:50:58.710 I adbd : restarted")
                if args == ["adb", "shell", "dmesg"]:
                    return diag.CommandCapture(False, 1, "dmesg: klogctl: Operation not permitted", "exit 1")
                if args == ["adb", "shell", "su", "0", "dmesg"]:
                    return diag.CommandCapture(
                        True,
                        0,
                        "[ 170.123] init: Service 'adbd' (pid 1050) received signal 11\n"
                        "[ 170.456] init: starting service 'adbd'...",
                    )
                return diag.CommandCapture(True, 0, "")

            def fake_wait() -> None:
                reconnected["ready"] = True

            stderr_buf = io.StringIO()
            patch_run = mock.patch.object(diag, "_run_capture", side_effect=fake_run_capture)
            patch_err = mock.patch.object(diag.sys, "stderr", stderr_buf)
            with patch_run, patch_err:
                bundle = diag.capture_failure_diagnostics(
                    diagnostics_dir=root / "diag",
                    suite="android-microbenchmark",
                    label="attempt-1-transient-adb-drop",
                    reason="Transient ADB sync/offline error on attempt 1 (exit 1)",
                    baseline=baseline,
                    wait_fn=fake_wait,
                    device_media_dirs=("/sdcard/Android/media/com.appevol.agentsterm.microbenchmark.test",),
                    additional_output_dir=additional_dir,
                    gradle_log=gradle_log,
                    junit_dir=junit_root,
                    tmp_dir=tmp_dir,
                )

            assert bundle is not None
            self.assertTrue((bundle / "summary.txt").is_file())
            self.assertTrue((bundle / "metadata.json").is_file())
            self.assertTrue((bundle / "host_state.txt").is_file())
            self.assertTrue((bundle / "guest_state.txt").is_file())
            self.assertTrue((bundle / "logcat_crash.txt").is_file())
            self.assertTrue((bundle / "logcat_tail.txt").is_file())
            self.assertTrue((bundle / "dmesg.txt").is_file())
            self.assertTrue((bundle / "gradle.log").is_file())
            self.assertTrue((bundle / "host_adb_logs" / "adb.1001.log").is_file())
            self.assertTrue((bundle / "utp_logs" / "release" / "utp.0.log").is_file())
            self.assertTrue((bundle / "utp_logs" / "release" / "TEST-MarkdownMicrobenchmark.xml").is_file())

            summary = (bundle / "summary.txt").read_text(encoding="utf-8")
            self.assertIn("guest_adbd_pids: before=[1050] after=[4821] changed=true adbd_restarted=true", summary)
            self.assertIn("host_adb_pids: before=[3294] after=[3294] changed=false", summary)
            self.assertIn("host_qemu_pids: before=[3190] after=[3190] changed=false alive=true", summary)
            self.assertIn("partial.perfetto-trace (1234 bytes)", summary)
            self.assertIn("MarkdownMicrobenchmark_parseRichChatReply_2026-11-30.perfetto-trace", summary)
            self.assertIn("Service 'adbd' (pid 1050) received signal 11", summary)
            self.assertIn(
                "Emulator Diagnostics (android-microbenchmark / attempt-1-transient-adb-drop)", stderr_buf.getvalue()
            )

            metadata = json.loads((bundle / "metadata.json").read_text(encoding="utf-8"))
            self.assertEqual(metadata["guest"]["guest_adbd_pids"], [4821])
            self.assertTrue(metadata["guest"]["reachable"])
            self.assertIsNotNone(metadata["reconnect_seconds"])
            self.assertIn(["adb", "shell", "su", "0", "dmesg"], invoked)
            self.assertIn("dump-1.dmp (8 bytes)", (bundle / "emu_crash_db.txt").read_text(encoding="utf-8"))

    def test_capture_failure_diagnostics_handles_permanently_offline_device(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            def fake_run_capture(cmd: Sequence[str], *, timeout: int = 10) -> diag.CommandCapture:
                del timeout
                if list(cmd) == ["adb", "get-state"]:
                    return diag.CommandCapture(False, 1, "error: device offline", "exit 1")
                return diag.CommandCapture(True, 0, "")

            stderr_buf = io.StringIO()
            patch_run = mock.patch.object(diag, "_run_capture", side_effect=fake_run_capture)
            patch_wait = mock.patch.object(diag, "wait_for_adb_device", return_value=15.0)
            patch_err = mock.patch.object(diag.sys, "stderr", stderr_buf)
            with patch_run, patch_wait as wait_mock, patch_err:
                bundle = diag.capture_failure_diagnostics(
                    diagnostics_dir=root / "diag",
                    suite="android-e2e",
                    label="e2e-failure",
                    reason="android-e2e suite failed",
                    baseline=None,
                    wait_timeout_seconds=15,
                    tmp_dir=root / "missing-tmp",
                )

            assert bundle is not None
            wait_mock.assert_called_once_with(timeout_seconds=15)
            summary = (bundle / "summary.txt").read_text(encoding="utf-8")
            self.assertIn("guest_reachable_after: false", summary)
            self.assertIn("reconnect_seconds: 15.00", summary)
            self.assertIn("reachable: false", (bundle / "guest_state.txt").read_text(encoding="utf-8"))

    def test_copy_tail_truncates_large_host_adb_log(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "adb.1001.log"
            src.write_bytes(b"A" * 500 + b"TAIL-MARKER")
            dst = root / "out" / "adb.1001.log"
            diag._copy_tail(src, dst, max_bytes=64)
            content = dst.read_text(encoding="utf-8")
            self.assertIn("[truncated: showing last 64 of 511 bytes]", content)
            self.assertTrue(content.endswith("TAIL-MARKER"))

    def test_android_e2e_captures_diagnostics_only_on_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            p_prep = mock.patch.object(android_e2e, "prepare_emulator")
            p_base = mock.patch.object(android_e2e, "safe_capture_baseline", return_value=None)
            p_run = mock.patch.object(android_e2e, "run_suite_locked", return_value=True)
            p_diag = mock.patch.object(android_e2e, "capture_failure_diagnostics")
            with p_prep, p_base, p_run, p_diag as diag_mock:
                rc = android_e2e.run_android_e2e(repo_root=root)
            self.assertEqual(rc, 0)
            diag_mock.assert_not_called()

            p_prep = mock.patch.object(android_e2e, "prepare_emulator")
            p_base = mock.patch.object(android_e2e, "safe_capture_baseline", return_value=None)
            p_run = mock.patch.object(android_e2e, "run_suite_locked", return_value=False)
            p_diag = mock.patch.object(android_e2e, "capture_failure_diagnostics")
            with p_prep, p_base, p_run, p_diag as diag_mock:
                rc = android_e2e.run_android_e2e(repo_root=root)
            self.assertEqual(rc, 1)
            diag_mock.assert_called_once()
            self.assertEqual(diag_mock.call_args.kwargs["label"], "e2e-failure")

            p_prep = mock.patch.object(
                android_e2e,
                "prepare_emulator",
                side_effect=subprocess.CalledProcessError(1, ["adb", "reverse"]),
            )
            p_diag = mock.patch.object(android_e2e, "capture_failure_diagnostics")
            with p_prep, p_diag as diag_mock, self.assertRaises(subprocess.CalledProcessError):
                android_e2e.run_android_e2e(repo_root=root)
            diag_mock.assert_called_once()
            self.assertEqual(diag_mock.call_args.kwargs["label"], "prepare-failed")


if __name__ == "__main__":
    unittest.main()
