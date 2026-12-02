"""Unit tests for Android Perfetto trace capture and benchmark trace collection."""

from __future__ import annotations

import subprocess
import tempfile
import unittest
from pathlib import Path
from typing import Any, List
from unittest import mock

from infra.runners import android_perfetto


class AndroidPerfettoTest(unittest.TestCase):
    def test_default_debug_package_matches_agentsterm_debug_id(self) -> None:
        self.assertEqual(android_perfetto.DEFAULT_DEBUG_PACKAGE, "com.appevol.agentsterm.debug")

    def test_build_perfetto_config_includes_package_and_ring_buffer(self) -> None:
        cfg = android_perfetto.build_perfetto_config(
            "com.example.app.debug",
            buffer_kb=16_384,
            max_file_size_bytes=8 * 1024 * 1024,
        )
        self.assertIn('atrace_apps: "com.example.app.debug"', cfg)
        self.assertIn("size_kb: 16384", cfg)
        self.assertIn("fill_policy: RING_BUFFER", cfg)
        self.assertIn("android.surfaceflinger.frametimeline", cfg)
        self.assertIn("write_into_file: true", cfg)
        self.assertIn(f"max_file_size_bytes: {8 * 1024 * 1024}", cfg)

    def test_recorder_starts_stops_and_pulls_trace(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "traces" / "android-e2e.pftrace"
            calls: List[List[str]] = []

            def fake_run(cmd: List[str], **kwargs: Any) -> subprocess.CompletedProcess[str]:
                calls.append(cmd)
                if cmd[:4] == ["adb", "shell", "perfetto", "--background-wait"]:
                    self.assertIn("atrace_apps:", kwargs.get("input", ""))
                    return subprocess.CompletedProcess(cmd, 0, stdout="4321\n", stderr="")
                if cmd[:4] == ["adb", "shell", "kill", "-0"]:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="")
                if cmd[:2] == ["adb", "pull"]:
                    Path(cmd[3]).write_bytes(b"fake-perfetto-trace")
                    return subprocess.CompletedProcess(cmd, 0, stdout="1 file pulled\n", stderr="")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            patch_run = mock.patch.object(android_perfetto.subprocess, "run", side_effect=fake_run)
            with patch_run, android_perfetto.AndroidPerfettoRecorder(out_path) as rec:
                self.assertEqual(rec.pid, 4321)

            self.assertEqual(rec.saved_path, out_path)
            self.assertEqual(out_path.read_bytes(), b"fake-perfetto-trace")
            self.assertIn(["adb", "shell", "kill", "-TERM", "4321"], calls)
            self.assertIn(["adb", "shell", "rm", "-f", rec.remote_path], calls)

    def test_recorder_is_best_effort_when_perfetto_fails_to_start(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "android-e2e.pftrace"

            def fake_run(cmd: List[str], **_kwargs: Any) -> subprocess.CompletedProcess[str]:
                if cmd[:3] == ["adb", "shell", "perfetto"]:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="traced unavailable")
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            patch_run = mock.patch.object(android_perfetto.subprocess, "run", side_effect=fake_run)
            with patch_run, android_perfetto.AndroidPerfettoRecorder(out_path) as rec:
                self.assertIsNone(rec.pid)

            self.assertIsNone(rec.saved_path)
            self.assertFalse(out_path.exists())

    def test_recorder_noop_when_disabled(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            out_path = Path(tmp) / "disabled.pftrace"
            patch_run = mock.patch.object(android_perfetto.subprocess, "run")
            with patch_run as run_mock, android_perfetto.AndroidPerfettoRecorder(out_path, enabled=False) as rec:
                self.assertIsNone(rec.pid)
            run_mock.assert_not_called()

    def test_collect_benchmark_traces_copies_non_empty_traces_only(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "additional_output"
            dst = root / "app-traces"
            (src / "a").mkdir(parents=True)
            (src / "b").mkdir(parents=True)
            (src / "a" / "bench_iter000.perfetto-trace").write_bytes(b"trace0")
            (src / "a" / "bench_iter001.perfetto-trace").write_bytes(b"trace1")
            (src / "a" / "empty.perfetto-trace").write_bytes(b"")
            (src / "a" / "results-benchmarkData.json").write_text("{}", encoding="utf-8")
            (src / "b" / "bench_iter000.perfetto-trace").write_bytes(b"dup-name")
            dst.mkdir()
            (dst / "stale.perfetto-trace").write_bytes(b"stale")

            copied = android_perfetto.collect_benchmark_traces(src, dst)
            names = sorted(p.name for p in copied)
            self.assertEqual(
                names,
                [
                    "2-bench_iter000.perfetto-trace",
                    "bench_iter000.perfetto-trace",
                    "bench_iter001.perfetto-trace",
                ],
            )
            self.assertFalse((dst / "stale.perfetto-trace").exists())


if __name__ == "__main__":
    unittest.main()
