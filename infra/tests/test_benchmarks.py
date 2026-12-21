"""Unit tests for Jetpack Microbenchmark JSON parsing, CI reporting, and runner wiring."""

from __future__ import annotations

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import ExitStack
from pathlib import Path
from typing import Dict, List, Sequence, Set, Tuple
from unittest import mock

from infra import REPO_ROOT
from infra.reporting import benchmarks, benchmarks_page, merger
from infra.runners import (
    android_benchmark_outputs,
    android_benchmark_retries,
    android_instrument,
    android_macrobenchmark,
    android_microbenchmark,
    baseline_profile,
)

SAMPLE_JETPACK_JSON = {
    "context": {
        "build": {
            "brand": "google",
            "device": "emu64xa",
            "model": "sdk_gphone64_x86_64",
            "type": "userdebug",
            "version": {"sdk": 35},
        },
        "cpuCoreCount": 4,
        "cpuLocked": False,
    },
    "benchmarks": [
        {
            "name": "streamMarkdownOpenFenceFastPath",
            "className": "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark",
            "totalRunTimeNs": 900_000_000,
            "warmupIterations": 32,
            "repeatIterations": 50,
            "thermalThrottleSleepSeconds": 0,
            "metrics": {
                "timeNs": {
                    "minimum": 42_000.0,
                    "median": 48_500.0,
                    "maximum": 61_000.0,
                    "runs": [42_000.0, 48_500.0, 61_000.0],
                },
                "allocationCount": {
                    "minimum": 120.0,
                    "median": 120.0,
                    "maximum": 122.0,
                    "runs": [120.0, 120.0, 122.0],
                },
            },
        },
        {
            "name": "parseRichChatReply",
            "className": "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark",
            "totalRunTimeNs": 1_500_000_000,
            "warmupIterations": 40,
            "repeatIterations": 50,
            "thermalThrottleSleepSeconds": 0,
            "metrics": {
                "timeNs": {
                    "minimum": 1_100_000.0,
                    "median": 1_250_000.0,
                    "maximum": 1_500_000.0,
                    "runs": [1_100_000.0, 1_250_000.0, 1_500_000.0],
                },
                "allocationCount": {
                    "minimum": 850.0,
                    "median": 850.0,
                    "maximum": 852.0,
                    "runs": [850.0, 850.0, 852.0],
                },
            },
        },
    ],
}

SAMPLE_JUNIT_XML = """<?xml version='1.0' encoding='UTF-8' ?>
<testsuite name="com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark" tests="1" failures="0" errors="0" skipped="0" time="1.5">
  <testcase name="parseRichChatReply" classname="com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark" time="1.5" />
</testsuite>
"""


class BenchmarkParsingTests(unittest.TestCase):
    def test_collect_benchmarks_sorts_and_normalizes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            nested = root / "releaseAndroidTest/connected/Pixel_9a"
            nested.mkdir(parents=True)
            json_path = nested / "com.appevol.agentsterm.microbenchmark-benchmarkData.json"
            json_path.write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")

            report, files = benchmarks.collect_benchmarks(
                root,
                commit_sha="abc1234",
                ref_name="main",
                run_url="https://github.com/AppEvol/agents-term/actions/runs/99",
                updated_at="2026-11-29T03:00:00Z",
            )

        self.assertEqual(files, [json_path])
        self.assertEqual(report["schema_version"], 1)
        self.assertEqual(report["benchmark_count"], 2)
        self.assertEqual(report["device"]["model"], "sdk_gphone64_x86_64")
        self.assertEqual(report["device"]["sdk"], 35)
        self.assertFalse(report["device"]["cpu_locked"])
        names = [item["name"] for item in report["benchmarks"]]
        self.assertEqual(names, ["parseRichChatReply", "streamMarkdownOpenFenceFastPath"])
        self.assertEqual(report["benchmarks"][0]["time_ns"]["median"], 1_250_000.0)
        self.assertEqual(report["benchmarks"][0]["allocation_count"]["median"], 850.0)

    def test_collect_benchmarks_fails_when_empty_or_invalid(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                benchmarks.collect_benchmarks(root)

            bad = root / "bad-benchmarkData.json"
            bad.write_text(json.dumps({"context": {}, "benchmarks": []}), encoding="utf-8")
            with self.assertRaises(ValueError):
                benchmarks.collect_benchmarks(root)

            missing_time = root / "bad-benchmarkData.json"
            missing_time.write_text(
                json.dumps({"benchmarks": [{"name": "x", "className": "A", "metrics": {}}]}),
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                benchmarks.collect_benchmarks(root)

    def test_format_time_ns_scales_units(self) -> None:
        self.assertEqual(benchmarks.format_time_ns(420.0), "420 ns")
        self.assertEqual(benchmarks.format_time_ns(48_500.0), "48.5 µs")
        self.assertEqual(benchmarks.format_time_ns(1_250_000.0), "1.25 ms")
        self.assertEqual(benchmarks.format_time_ns(2_500_000_000.0), "2.50 s")

    def test_markdown_summary_renders_baseline_deltas_and_allocations(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "a-benchmarkData.json").write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
            report, _ = benchmarks.collect_benchmarks(root, updated_at="2026-11-29T03:00:00Z")

        baseline = {
            "benchmarks": [
                {
                    "id": "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark.parseRichChatReply",
                    "time_ns": {"median": 1_000_000.0},
                }
            ]
        }
        md = benchmarks.build_benchmark_markdown(report, baseline=baseline)
        self.assertIn("MarkdownMicrobenchmark.parseRichChatReply", md)
        self.assertIn("1.25 ms", md)
        self.assertIn("850", md)
        self.assertIn("+25.0%", md)
        self.assertIn("MarkdownMicrobenchmark.streamMarkdownOpenFenceFastPath", md)
        self.assertIn("48.5 µs", md)
        self.assertIn("120", md)

    def test_write_benchmark_outputs_caps_and_deduplicates_history(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            raw_file = root / "raw-benchmarkData.json"
            raw_file.write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
            report, files = benchmarks.collect_benchmarks(
                root,
                commit_sha="sha-new",
                ref_name="main",
                run_url="https://example.invalid/runs/3",
                updated_at="2026-11-29T03:00:00Z",
            )
            out_dir = root / "out"
            prior = [
                json.dumps({"commit": "sha-1"}),
                json.dumps({"commit": "sha-2"}),
            ]
            benchmarks.write_benchmark_outputs(
                report,
                out_dir,
                raw_files=files,
                history_lines=prior,
                append_history=True,
                max_history_entries=2,
            )

            written_report = json.loads((out_dir / "benchmarks.json").read_text(encoding="utf-8"))
            self.assertEqual(written_report["commit"], "sha-new")
            self.assertTrue((out_dir / "raw" / "raw-benchmarkData.json").is_file())

            history_lines = (out_dir / "benchmark-history.jsonl").read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(history_lines), 2)
            self.assertEqual(json.loads(history_lines[0])["commit"], "sha-2")
            self.assertEqual(json.loads(history_lines[1])["commit"], "sha-new")

            # Writing the exact same report again does not duplicate the tail line.
            benchmarks.write_benchmark_outputs(
                report,
                out_dir,
                history_lines=history_lines,
                append_history=True,
                max_history_entries=2,
            )
            deduped = (out_dir / "benchmark-history.jsonl").read_text(encoding="utf-8").splitlines()
            self.assertEqual(deduped, history_lines)

    def test_process_ci_benchmarks_writes_outputs_and_step_summary(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            in_dir.mkdir()
            (in_dir / "m-benchmarkData.json").write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
            out_dir = root / "out"
            summary = root / "summary.md"

            env = {
                "BENCHMARK_INPUT_DIR": str(in_dir),
                "BENCHMARK_OUTPUT_DIR": str(out_dir),
                "BENCHMARK_PAGES_URL": "https://appevol.github.io/agents-term",
                "GITHUB_SERVER_URL": "https://github.com",
                "GITHUB_REPOSITORY": "AppEvol/agents-term",
                "GITHUB_RUN_ID": "42",
                "GITHUB_REF": "refs/heads/main",
                "GITHUB_REF_NAME": "main",
                "GITHUB_SHA": "deadbeef",
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_STEP_SUMMARY": str(summary),
            }
            patch_baseline = mock.patch.object(benchmarks, "fetch_remote_baseline", return_value=None)
            patch_history = mock.patch.object(
                benchmarks,
                "fetch_remote_history_lines",
                return_value=[json.dumps({"commit": "prev"})],
            )
            with patch_baseline, patch_history as fetch_hist:
                rc = benchmarks.process_ci_benchmarks(env, repo_root=root)

            self.assertEqual(rc, 0)
            fetch_hist.assert_called_once()
            self.assertTrue((out_dir / "benchmarks.json").is_file())
            self.assertTrue((out_dir / "benchmark-history.jsonl").is_file())
            self.assertTrue((out_dir / "benchmarks.html").is_file())
            self.assertTrue((out_dir / "benchmarks.svg").is_file())
            self.assertEqual(len((out_dir / "benchmark-history.jsonl").read_text(encoding="utf-8").splitlines()), 2)
            summary_text = summary.read_text(encoding="utf-8")
            self.assertIn("MarkdownMicrobenchmark.parseRichChatReply", summary_text)
            self.assertIn("https://appevol.github.io/agents-term/benchmarks.html", summary_text)
            self.assertIn("2 tracked", (out_dir / "benchmarks.svg").read_text(encoding="utf-8"))

    def test_render_benchmarks_html_includes_svg_charts_deltas_and_escapes_html(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "a-benchmarkData.json").write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
            report, _ = benchmarks.collect_benchmarks(
                root,
                commit_sha="abc1234567",
                ref_name="main",
                run_url="https://github.com/AppEvol/agents-term/actions/runs/77",
                updated_at="2026-11-29T04:00:00Z",
            )
        report["device"]["model"] = "emu<script>"
        history = [
            {
                "commit": "1111111",
                "updated_at": "2026-11-28T04:00:00Z",
                "benchmarks": {
                    "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark.parseRichChatReply": {
                        "median_ns": 1_000_000.0,
                        "min_ns": 900_000.0,
                        "max_ns": 1_100_000.0,
                        "allocation_median": 850.0,
                    },
                    "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark.streamMarkdownOpenFenceFastPath": {
                        "median_ns": 60_000.0,
                        "min_ns": 55_000.0,
                        "max_ns": 65_000.0,
                        "allocation_median": 120.0,
                    },
                },
            },
            benchmarks.build_history_entry(report),
        ]

        page = benchmarks_page.render_benchmarks_html(report, history)
        self.assertIn("<svg", page)
        self.assertIn("+25.0%", page)
        self.assertIn("-19.2%", page)
        self.assertNotIn("<script>", page)
        self.assertIn("emu&lt;script&gt;", page)

        single_page = benchmarks_page.render_benchmarks_html(report, [benchmarks.build_history_entry(report)])
        self.assertIn("<svg", single_page)
        self.assertNotIn("<script>", single_page)


class AndroidMicrobenchmarkRunnerTests(unittest.TestCase):
    def setUp(self) -> None:
        lock_tmp = tempfile.TemporaryDirectory(prefix="agentsterm-bench-locks-")
        self.addCleanup(lock_tmp.cleanup)
        patcher = mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": lock_tmp.name})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_build_gradle_command_flags(self) -> None:
        default_cmd = android_microbenchmark.build_gradle_command()
        self.assertIn(":microbenchmark:connectedReleaseAndroidTest", default_cmd)
        self.assertIn("-Pagentsterm.disableUtpAdditionalTestOutput=true", default_cmd)
        self.assertIn("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true", default_cmd)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR",
            default_cmd,
        )
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.profiling.mode=None",
            default_cmd,
        )

        device_cmd = android_microbenchmark.build_gradle_command(
            suppress_emulator_error=False,
            disable_profiling=False,
            disable_utp_additional_test_output=False,
            extra_gradle_args=("--info",),
        )
        self.assertNotIn("-Pagentsterm.disableUtpAdditionalTestOutput=true", device_cmd)
        self.assertNotIn("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true", device_cmd)
        self.assertNotIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR",
            device_cmd,
        )
        self.assertNotIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.profiling.mode=None",
            device_cmd,
        )
        self.assertEqual(device_cmd[-1], "--info")

    def test_retries_once_on_transient_adb_sync_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            calls = {"count": 0}

            def flaky_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                calls["count"] += 1
                self.assertTrue(log_path.parent.is_dir())
                if calls["count"] == 1:
                    return 1, "E/Device: Error during Sync: Writing local file failed!"
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                json_path = destination_dir / "microbenchmark-benchmarkData.json"
                json_path.write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_path,), failed=())

            def fake_capture(**kwargs: object) -> None:
                wait_fn = kwargs.get("wait_fn")
                if callable(wait_fn):
                    wait_fn()

            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(
                android_microbenchmark, "capture_failure_diagnostics", side_effect=fake_capture
            )
            patch_wait = mock.patch.object(android_microbenchmark, "wait_for_device")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", side_effect=flaky_stream)
            patch_pull = mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            with ExitStack() as stack:
                stack.enter_context(patch_prep)
                stack.enter_context(patch_clean)
                stack.enter_context(patch_base)
                diag_mock = stack.enter_context(patch_diag)
                stack.enter_context(patch_wait)
                stack.enter_context(patch_stream)
                pull_mock = stack.enter_context(patch_pull)
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            self.assertEqual(calls["count"], 2)
            pull_mock.assert_called_once()
            diag_mock.assert_called_once()

    def test_does_not_retry_regular_test_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
            patch_wait = mock.patch.object(android_microbenchmark, "wait_for_device")
            patch_pull = mock.patch.object(android_microbenchmark, "pull_benchmark_outputs")
            patch_stream = mock.patch.object(
                android_microbenchmark, "stream_command", return_value=(1, "AssertionError: boom")
            )
            with ExitStack() as stack:
                stack.enter_context(patch_prep)
                stack.enter_context(patch_clean)
                stack.enter_context(patch_base)
                diag_mock = stack.enter_context(patch_diag)
                stack.enter_context(patch_wait)
                pull_mock = stack.enter_context(patch_pull)
                stream_mock = stack.enter_context(patch_stream)
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 1)
            self.assertEqual(stream_mock.call_count, 1)
            pull_mock.assert_not_called()
            diag_mock.assert_called_once()

    def test_run_android_microbenchmark_publishes_allure_and_checks_json(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            def fake_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                self.assertTrue(log_path.parent.is_dir())
                log_path.write_text("ok\n", encoding="utf-8")
                junit_dir = root / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR / "release"
                junit_dir.mkdir(parents=True, exist_ok=True)
                (junit_dir / "TEST-MarkdownMicrobenchmark.xml").write_text(SAMPLE_JUNIT_XML, encoding="utf-8")
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                json_path = destination_dir / "microbenchmark-benchmarkData.json"
                json_path.write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
                trace_path = destination_dir / "MarkdownMicrobenchmark_parse.perfetto-trace"
                trace_path.write_bytes(b"trace")
                return android_benchmark_outputs.BenchmarkOutputPullResult(
                    pulled=(json_path, trace_path),
                    failed=(),
                )

            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
            patch_pull = mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            diag_mock.assert_not_called()
            allure_files = list((root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 1)
            trace_files = list((root / android_microbenchmark.DEFAULT_APP_TRACE_DIR).glob("*.perfetto-trace"))
            self.assertEqual(len(trace_files), 1)

    def test_run_android_microbenchmark_fails_if_adb_pull_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            failed_result = android_benchmark_outputs.BenchmarkOutputPullResult(
                pulled=(),
                failed=(("/sdcard/Android/media/pkg/trace.perfetto-trace", "exit=1, bytes=-1: offline"),),
            )
            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", return_value=(0, "ok\n"))
            patch_pull = mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", return_value=failed_result)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 1)
            diag_mock.assert_called_once()

    def test_run_android_microbenchmark_fails_if_no_json_produced(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty_result = android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(), failed=())
            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", return_value=(0, "ok\n"))
            patch_pull = mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", return_value=empty_result)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)
            self.assertEqual(rc, 1)
            diag_mock.assert_called_once()

    def test_transient_perfetto_failure_recovers_via_isolated_retries_and_merges_outputs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            flaky_cls = "com.appevol.agentsterm.benchmark.StreamingStateMicrobenchmark"
            flaky_method = "tabStatusDetailBurst10Tabs"
            other_cls = "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark"
            all_cases = [(other_cls, f"bench{i:02d}") for i in range(1, 15)] + [
                (flaky_cls, flaky_method),
                (flaky_cls, "tailBench16"),
            ]
            passing_cases = [c for c in all_cases if c != (flaky_cls, flaky_method)]

            def _make_json(entries: list[tuple[str, str, float]]) -> dict[str, object]:
                return {
                    "context": SAMPLE_JETPACK_JSON["context"],
                    "benchmarks": [
                        {
                            "name": method,
                            "className": cls,
                            "totalRunTimeNs": 100_000_000,
                            "warmupIterations": 10,
                            "repeatIterations": 20,
                            "thermalThrottleSleepSeconds": 0,
                            "metrics": {
                                "timeNs": {
                                    "minimum": median * 0.9,
                                    "median": median,
                                    "maximum": median * 1.1,
                                    "runs": [median],
                                }
                            },
                        }
                        for cls, method, median in entries
                    ],
                }

            def _write_junit(junit_root: Path, case_rows: list[tuple[str, str, str]]) -> None:
                out_dir = junit_root / "release"
                out_dir.mkdir(parents=True, exist_ok=True)
                failures = sum(1 for _, _, err in case_rows if err)
                lines = [
                    f'<testsuite name="micro" tests="{len(case_rows)}" failures="{failures}" errors="0" skipped="0">'
                ]
                for cls, method, err in case_rows:
                    if err:
                        lines.append(
                            f'  <testcase name="{method}" classname="{cls}" time="1.0">'
                            f'<failure message="{err}">java.lang.IllegalStateException: {err}</failure>'
                            "</testcase>"
                        )
                    else:
                        lines.append(f'  <testcase name="{method}" classname="{cls}" time="1.0" />')
                lines.append("</testsuite>")
                (out_dir / "TEST-micro.xml").write_text("\n".join(lines), encoding="utf-8")

            seen_cmds: list[list[str]] = []
            sleep_calls: list[float] = []
            pkill_cmds: list[list[str]] = []
            run_index = {"n": 0}

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                cmd_list = list(cmd)
                seen_cmds.append(cmd_list)
                run_index["n"] += 1
                junit_root = root / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR
                if run_index["n"] == 1:
                    rows = [
                        (
                            cls,
                            method,
                            "Perfetto tracing failed to start." if (cls, method) == (flaky_cls, flaky_method) else "",
                        )
                        for cls, method in all_cases
                    ]
                    _write_junit(junit_root, rows)
                    log_text = "\n".join(
                        [
                            "Running tests on devices: test(AVD) - 15",
                            f"Execution failed for task '{android_microbenchmark.MICROBENCHMARK_TASK}'.",
                            "> There were failing tests. See the report at: file:///report/index.html",
                            "BUILD FAILED in 10s",
                        ]
                    )
                    log_path.write_text(log_text, encoding="utf-8")
                    return 1, log_text

                _write_junit(junit_root, [(flaky_cls, flaky_method, "")])
                log_text = "Running tests on devices: test(AVD) - 15\nBUILD SUCCESSFUL in 2s\n"
                log_path.write_text(log_text, encoding="utf-8")
                return 0, log_text

            pull_call = {"n": 0}

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, wait_fn
                pull_call["n"] += 1
                destination_dir.mkdir(parents=True, exist_ok=True)
                pulled: list[Path] = []
                if pull_call["n"] == 1:
                    json_path = destination_dir / "microbenchmark-benchmarkData.json"
                    json_path.write_text(
                        json.dumps(
                            _make_json(
                                [(cls, method, 10_000.0 + idx) for idx, (cls, method) in enumerate(passing_cases)]
                            )
                        ),
                        encoding="utf-8",
                    )
                    pulled.append(json_path)
                    for cls, method in passing_cases:
                        trace = destination_dir / f"{cls.rsplit('.', 1)[-1]}_{method}.perfetto-trace"
                        trace.write_bytes(b"trace-orig")
                        pulled.append(trace)
                else:
                    retry_num = pull_call["n"] - 1
                    json_path = destination_dir / "microbenchmark-benchmarkData.json"
                    json_path.write_text(
                        json.dumps(_make_json([(flaky_cls, flaky_method, 50_000.0 + retry_num)])),
                        encoding="utf-8",
                    )
                    trace = (
                        destination_dir
                        / f"StreamingStateMicrobenchmark_{flaky_method}_attempt{retry_num}.perfetto-trace"
                    )
                    trace.write_bytes(f"trace-attempt-{retry_num}".encode())
                    pulled.extend([json_path, trace])
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=tuple(pulled), failed=())

            def fake_pkill_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
                pkill_cmds.append(cmd)
                return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
                )
                diag_mock = stack.enter_context(
                    mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
                )
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                stack.enter_context(
                    mock.patch.object(android_benchmark_retries.subprocess, "run", side_effect=fake_pkill_run)
                )
                rc = android_microbenchmark.run_android_microbenchmark(
                    repo_root=root,
                    sleep_fn=sleep_calls.append,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(len(seen_cmds), 3)
            for retry_cmd in seen_cmds[1:]:
                self.assertIn(
                    f"-Pandroid.testInstrumentationRunnerArguments.class={flaky_cls}#{flaky_method}",
                    retry_cmd,
                )
            self.assertEqual(pkill_cmds, [["adb", "shell", "pkill", "-f", "perfetto"]] * 2)
            self.assertEqual(sleep_calls, [android_benchmark_retries.PERFETTO_SETTLE_SECONDS] * 2)
            diag_mock.assert_called_once()

            report, _ = benchmarks.collect_benchmarks(
                root / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR
            )
            self.assertEqual(report["benchmark_count"], 16)
            recovered_entry = next(b for b in report["benchmarks"] if b["name"] == flaky_method)
            self.assertEqual(recovered_entry["time_ns"]["median"], 50_002.0)

            collected_traces = sorted((root / android_microbenchmark.DEFAULT_APP_TRACE_DIR).glob("*.perfetto-trace"))
            self.assertEqual(len(collected_traces), 16)
            self.assertTrue(any(p.name.endswith("_attempt2.perfetto-trace") for p in collected_traces))
            self.assertFalse(any(p.name.endswith("_attempt1.perfetto-trace") for p in collected_traces))

            allure_dir = root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR
            folded_count = merger.fold_retries(allure_dir)
            self.assertEqual(folded_count, 16)
            folded_results = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
            flaky_result = next(r for r in folded_results if r["name"] == flaky_method)
            self.assertEqual(flaky_result["status"], "passed")
            self.assertEqual(flaky_result["statusDetails"], {"flaky": True})
            self.assertEqual(len(flaky_result["steps"]), 3)
            self.assertEqual([s["status"] for s in flaky_result["steps"]], ["failed", "passed", "passed"])
            label_pairs = {(lbl["name"], lbl["value"]) for lbl in flaky_result["labels"]}
            self.assertIn(("initialStatus", "failed"), label_pairs)
            self.assertIn(("retryCount", "2"), label_pairs)
            self.assertIn(("tag", "recovered on retry"), label_pairs)

    def test_does_not_retry_when_any_failure_is_not_transient_perfetto(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            def fake_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                junit_dir = root / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR / "release"
                junit_dir.mkdir(parents=True, exist_ok=True)
                (junit_dir / "TEST-mixed.xml").write_text(
                    '<testsuite name="micro" tests="2" failures="2" errors="0" skipped="0">'
                    '<testcase name="perfettoCase" classname="com.example.Bench" time="1.0">'
                    '<failure message="Perfetto tracing failed to start.">Perfetto tracing failed to start.</failure>'
                    "</testcase>"
                    '<testcase name="assertionCase" classname="com.example.Bench" time="1.0">'
                    '<failure message="AssertionError: expected 1">java.lang.AssertionError: expected 1</failure>'
                    "</testcase>"
                    "</testsuite>",
                    encoding="utf-8",
                )
                log_text = "\n".join(
                    [
                        "Running tests on devices: test(AVD) - 15",
                        f"Execution failed for task '{android_microbenchmark.MICROBENCHMARK_TASK}'.",
                        "> There were failing tests. See the report at: file:///report/index.html",
                        "BUILD FAILED in 5s",
                    ]
                )
                log_path.write_text(log_text, encoding="utf-8")
                return 1, log_text

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
                )
                diag_mock = stack.enter_context(
                    mock.patch.object(android_microbenchmark, "capture_failure_diagnostics")
                )
                pull_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "pull_benchmark_outputs"))
                stream_mock = stack.enter_context(
                    mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
                )
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root, sleep_fn=lambda _: None)

            self.assertEqual(rc, 1)
            self.assertEqual(stream_mock.call_count, 1)
            pull_mock.assert_not_called()
            diag_mock.assert_called_once()
            allure_files = list((root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 2)

    def test_exhausted_perfetto_retries_fail_cleanly(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cls = "com.appevol.agentsterm.benchmark.StreamingStateMicrobenchmark"
            method = "tabStatusDetailBurst10Tabs"

            def fake_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                junit_dir = root / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR / "release"
                junit_dir.mkdir(parents=True, exist_ok=True)
                (junit_dir / "TEST-fail.xml").write_text(
                    f'<testsuite name="micro" tests="1" failures="1" errors="0" skipped="0">'
                    f'<testcase name="{method}" classname="{cls}" time="1.0">'
                    '<failure message="Unable to start perfetto tracing">Unable to start perfetto tracing</failure>'
                    "</testcase></testsuite>",
                    encoding="utf-8",
                )
                log_text = "\n".join(
                    [
                        "Running tests on devices: test(AVD) - 15",
                        f"Execution failed for task '{android_microbenchmark.MICROBENCHMARK_TASK}'.",
                        "> There were failing tests. See the report at: file:///report/index.html",
                        "BUILD FAILED in 5s",
                    ]
                )
                log_path.write_text(log_text, encoding="utf-8")
                return 1, log_text

            empty_pull = android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(), failed=())
            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
                )
                stack.enter_context(mock.patch.object(android_microbenchmark, "capture_failure_diagnostics"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", return_value=empty_pull)
                )
                stack.enter_context(mock.patch.object(android_microbenchmark, "reset_perfetto_on_device"))
                stream_mock = stack.enter_context(
                    mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
                )
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root, sleep_fn=lambda _: None)

            self.assertEqual(rc, 1)
            self.assertEqual(stream_mock.call_count, 6)
            allure_dir = root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR
            self.assertEqual(merger.fold_retries(allure_dir), 1)
            folded = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
            self.assertEqual(folded[0]["status"], "failed")
            self.assertEqual(len(folded[0]["steps"]), 6)
            self.assertFalse(
                (root / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "recovered-1").exists()
            )

    def test_sharded_class_filter_perfetto_retry_replaces_shard_class_filter(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shard_cls = "com.appevol.agentsterm.benchmark.StreamingStateMicrobenchmark"
            flaky_method = "tabStatusDetailBurst10Tabs"
            passing_method = "workspaceFinishedTabIds10Tabs"
            shard_arg = f"-Pandroid.testInstrumentationRunnerArguments.class={shard_cls}"
            seen_cmds: list[list[str]] = []
            run_index = {"n": 0}

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                seen_cmds.append(list(cmd))
                run_index["n"] += 1
                junit_dir = root / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR / "release"
                junit_dir.mkdir(parents=True, exist_ok=True)
                if run_index["n"] == 1:
                    (junit_dir / "TEST-shard.xml").write_text(
                        '<testsuite name="micro" tests="2" failures="1" errors="0" skipped="0">'
                        f'<testcase name="{passing_method}" classname="{shard_cls}" time="1.0" />'
                        f'<testcase name="{flaky_method}" classname="{shard_cls}" time="1.0">'
                        '<failure message="Perfetto tracing failed to start.">Perfetto tracing failed to start.</failure>'
                        "</testcase></testsuite>",
                        encoding="utf-8",
                    )
                    log_text = "\n".join(
                        [
                            "Running tests on devices: test(AVD) - 15",
                            f"Execution failed for task '{android_microbenchmark.MICROBENCHMARK_TASK}'.",
                            "> There were failing tests. See the report at: file:///report/index.html",
                            "BUILD FAILED in 5s",
                        ]
                    )
                    log_path.write_text(log_text, encoding="utf-8")
                    return 1, log_text
                (junit_dir / "TEST-shard.xml").write_text(
                    '<testsuite name="micro" tests="1" failures="0" errors="0" skipped="0">'
                    f'<testcase name="{flaky_method}" classname="{shard_cls}" time="1.0" />'
                    "</testsuite>",
                    encoding="utf-8",
                )
                log_text = "Running tests on devices: test(AVD) - 15\nBUILD SUCCESSFUL in 2s\n"
                log_path.write_text(log_text, encoding="utf-8")
                return 0, log_text

            pull_call = {"n": 0}

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, wait_fn
                pull_call["n"] += 1
                destination_dir.mkdir(parents=True, exist_ok=True)
                method = passing_method if pull_call["n"] == 1 else flaky_method
                json_path = destination_dir / "microbenchmark-benchmarkData.json"
                json_path.write_text(
                    json.dumps(
                        {
                            "context": SAMPLE_JETPACK_JSON["context"],
                            "benchmarks": [
                                {
                                    "name": method,
                                    "className": shard_cls,
                                    "metrics": {"timeNs": {"minimum": 100.0, "median": 110.0, "maximum": 120.0}},
                                }
                            ],
                        }
                    ),
                    encoding="utf-8",
                )
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_path,), failed=())

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
                )
                stack.enter_context(mock.patch.object(android_microbenchmark, "capture_failure_diagnostics"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "reset_perfetto_on_device"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_microbenchmark.run_android_microbenchmark(
                    extra_gradle_args=(shard_arg,),
                    repo_root=root,
                    sleep_fn=lambda _: None,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(len(seen_cmds), 3)
            self.assertIn(shard_arg, seen_cmds[0])
            for retry_cmd in seen_cmds[1:]:
                class_args = [
                    arg for arg in retry_cmd if arg.startswith("-Pandroid.testInstrumentationRunnerArguments.class=")
                ]
                self.assertEqual(
                    class_args,
                    [f"-Pandroid.testInstrumentationRunnerArguments.class={shard_cls}#{flaky_method}"],
                )
            report, _ = benchmarks.collect_benchmarks(
                root / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR
            )
            self.assertEqual(
                [b["name"] for b in report["benchmarks"]],
                [flaky_method, passing_method],
            )

    def test_validate_benchmark_run_checks_agp_device_and_build_markers(self) -> None:
        task = android_microbenchmark.MICROBENCHMARK_TASK
        passed_cases = {
            ("com.example.Bench", "caseA"): android_benchmark_retries.BenchmarkCaseResult(
                case=("com.example.Bench", "caseA"),
                status="passed",
                detail="",
            )
        }
        failed_cases = {
            ("com.example.Bench", "caseA"): android_benchmark_retries.BenchmarkCaseResult(
                case=("com.example.Bench", "caseA"),
                status="failed",
                detail="Perfetto tracing failed to start.",
            )
        }

        android_benchmark_retries.validate_benchmark_run(
            task,
            "Running tests on devices: test(AVD) - 15\nBUILD SUCCESSFUL in 3s\n",
            0,
            passed_cases,
        )
        android_benchmark_retries.validate_benchmark_run(
            task,
            "\n".join(
                [
                    "Running tests on devices: test(AVD) - 15",
                    f"Execution failed for task '{task}'.",
                    "> There were failing tests. See the report at: file:///report/index.html",
                    "BUILD FAILED in 3s",
                ]
            ),
            1,
            failed_cases,
        )

        with self.assertRaisesRegex(ValueError, "device run marker"):
            android_benchmark_retries.validate_benchmark_run(task, "BUILD SUCCESSFUL in 3s\n", 0, passed_cases)
        with self.assertRaisesRegex(ValueError, "BUILD SUCCESSFUL"):
            android_benchmark_retries.validate_benchmark_run(
                task,
                "Running tests on devices: test(AVD) - 15\n",
                0,
                passed_cases,
            )
        with self.assertRaisesRegex(ValueError, "BUILD FAILED"):
            android_benchmark_retries.validate_benchmark_run(
                task,
                "\n".join(
                    [
                        "Running tests on devices: test(AVD) - 15",
                        f"Execution failed for task '{task}'.",
                        "> There were failing tests. See the report at: file:///report/index.html",
                    ]
                ),
                1,
                failed_cases,
            )

    def test_cli_subcommands_accept_help(self) -> None:
        for subcommand in (
            "android-microbenchmark",
            "android-macrobenchmark",
            "process-benchmarks",
        ):
            proc = subprocess.run(
                [sys.executable, "-m", "infra", subcommand, "--help"],
                cwd=REPO_ROOT,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, msg=f"{subcommand} failed: {proc.stderr}")


SAMPLE_MACRO_JSON = {
    "context": {
        "build": {
            "brand": "google",
            "device": "emu64xa",
            "model": "sdk_gphone64_x86_64",
            "type": "userdebug",
            "version": {"sdk": 35},
        },
        "cpuCoreCount": 4,
        "cpuLocked": False,
    },
    "benchmarks": [
        {
            "name": "coldStartup",
            "className": "com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark",
            "totalRunTimeNs": 4_200_000_000,
            "repeatIterations": 3,
            "metrics": {
                "timeToInitialDisplayMs": {
                    "minimum": 310.0,
                    "median": 350.0,
                    "maximum": 410.0,
                    "runs": [310.0, 350.0, 410.0],
                }
            },
            "sampledMetrics": {},
        },
        {
            "name": "heavyChatScroll",
            "className": "com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark",
            "totalRunTimeNs": 9_800_000_000,
            "repeatIterations": 3,
            "metrics": {
                "frameCount": {
                    "minimum": 845.0,
                    "median": 885.0,
                    "maximum": 917.0,
                    "runs": [845.0, 885.0, 917.0],
                }
            },
            "sampledMetrics": {
                "frameDurationCpuMs": {
                    "P50": 6.4,
                    "P90": 12.2,
                    "P95": 15.0,
                    "P99": 22.8,
                    "runs": [[6.4, 15.0]],
                },
                "frameOverrunMs": {
                    "P50": -8.2,
                    "P90": -2.1,
                    "P95": 1.4,
                    "P99": 9.3,
                    "runs": [[-8.2, 1.4]],
                },
            },
        },
    ],
}

SAMPLE_MACRO_JUNIT_XML = """<?xml version='1.0' encoding='UTF-8' ?>
<testsuite name="com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark" tests="1" failures="0" errors="0" skipped="0" time="12.0">
  <testcase name="heavyChatScroll" classname="com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark" time="12.0" />
</testsuite>
"""


class MacrobenchmarkParsingTests(unittest.TestCase):
    def test_collect_macrobenchmarks_parses_startup_and_frame_timings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            nested = root / "benchmark/connected/Pixel_9a"
            nested.mkdir(parents=True)
            json_path = nested / "com.appevol.agentsterm.macrobenchmark-benchmarkData.json"
            json_path.write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")

            report, files = benchmarks.collect_macrobenchmarks(
                root,
                commit_sha="feedbeef",
                ref_name="main",
                run_url="https://github.com/AppEvol/agents-term/actions/runs/123",
                updated_at="2026-11-29T07:00:00Z",
            )

        self.assertEqual(files, [json_path])
        self.assertEqual(report["schema_version"], 1)
        self.assertEqual(report["kind"], "macro")
        self.assertEqual(report["benchmark_count"], 2)
        scroll = report["benchmarks"][0]
        startup = report["benchmarks"][1]
        self.assertEqual(scroll["name"], "heavyChatScroll")
        self.assertEqual(scroll["sampled_metrics"]["frameDurationCpuMs"]["p95"], 15.0)
        self.assertEqual(scroll["sampled_metrics"]["frameOverrunMs"]["p50"], -8.2)
        self.assertEqual(startup["name"], "coldStartup")
        self.assertEqual(startup["metrics"]["timeToInitialDisplayMs"]["median"], 350.0)

    def test_collect_macrobenchmarks_rejects_empty_or_missing_metrics(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                benchmarks.collect_macrobenchmarks(root)

            bad = root / "bad-benchmarkData.json"
            bad.write_text(
                json.dumps({"benchmarks": [{"name": "x", "className": "A", "metrics": {}, "sampledMetrics": {}}]}),
                encoding="utf-8",
            )
            with self.assertRaises(ValueError):
                benchmarks.collect_macrobenchmarks(root)

    def test_macrobenchmark_markdown_and_html_render_deltas_and_escape_html(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "m-benchmarkData.json").write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
            report, _ = benchmarks.collect_macrobenchmarks(
                root,
                commit_sha="abc1234567",
                ref_name="main",
                run_url="https://github.com/AppEvol/agents-term/actions/runs/88",
                updated_at="2026-11-29T07:00:00Z",
            )

        baseline = {
            "benchmarks": [
                {
                    "id": "com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark.coldStartup",
                    "metrics": {"timeToInitialDisplayMs": {"median": 300.0}},
                },
                {
                    "id": "com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark.heavyChatScroll",
                    "sampled_metrics": {
                        "frameDurationCpuMs": {"p95": 12.0},
                        "frameOverrunMs": {"p95": 0.4},
                    },
                },
            ]
        }
        md = benchmarks.build_macrobenchmark_markdown(
            report,
            baseline=baseline,
            dashboard_url="https://appevol.github.io/agents-term/macrobenchmarks.html",
        )
        self.assertIn("ChatScrollMacrobenchmark.heavyChatScroll", md)
        self.assertIn("frameDurationCpuMs", md)
        self.assertIn("+25.0%", md)
        self.assertIn("frameOverrunMs", md)
        self.assertIn("+1.0 ms", md)
        self.assertIn("StartupMacrobenchmark.coldStartup", md)
        self.assertIn("timeToInitialDisplayMs", md)
        self.assertIn("+16.7%", md)
        self.assertIn("frameCount", md)
        self.assertIn("885", md)
        self.assertIn("https://appevol.github.io/agents-term/macrobenchmarks.html", md)

        report["device"]["model"] = "emu<script>"
        prev_history = {
            "commit": "1111111",
            "updated_at": "2026-11-28T07:00:00Z",
            "benchmarks": {
                "com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark.coldStartup": {
                    "metrics": {"timeToInitialDisplayMs": {"min": 280.0, "median": 300.0, "max": 330.0}}
                },
                "com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark.heavyChatScroll": {
                    "sampled_metrics": {
                        "frameDurationCpuMs": {"p50": 5.0, "p90": 9.5, "p95": 12.0, "p99": 18.0},
                        "frameOverrunMs": {"p50": -9.0, "p90": -3.0, "p95": 0.4, "p99": 6.0},
                    }
                },
            },
        }
        page = benchmarks_page.render_macrobenchmarks_html(
            report,
            [prev_history, benchmarks.build_macro_history_entry(report)],
        )
        self.assertIn("<svg", page)
        self.assertIn("+25.0%", page)
        self.assertIn("+1.0 ms", page)
        self.assertNotIn("<script>", page)
        self.assertIn("emu&lt;script&gt;", page)

    def test_process_ci_benchmarks_macro_writes_outputs_and_summary(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            in_dir.mkdir()
            (in_dir / "macro-benchmarkData.json").write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
            out_dir = root / "out"
            summary = root / "summary.md"

            env = {
                "BENCHMARK_INPUT_DIR": str(in_dir),
                "BENCHMARK_OUTPUT_DIR": str(out_dir),
                "BENCHMARK_PAGES_URL": "https://appevol.github.io/agents-term",
                "GITHUB_SERVER_URL": "https://github.com",
                "GITHUB_REPOSITORY": "AppEvol/agents-term",
                "GITHUB_RUN_ID": "99",
                "GITHUB_REF": "refs/heads/main",
                "GITHUB_REF_NAME": "main",
                "GITHUB_SHA": "cafebabe",
                "GITHUB_EVENT_NAME": "push",
                "GITHUB_STEP_SUMMARY": str(summary),
            }
            patch_base = mock.patch.object(benchmarks, "fetch_remote_baseline", return_value=None)
            patch_hist = mock.patch.object(
                benchmarks,
                "fetch_remote_history_lines",
                return_value=[json.dumps({"commit": "prev"})],
            )
            with patch_base as base_mock, patch_hist as hist_mock:
                rc = benchmarks.process_ci_benchmarks(env, repo_root=root, kind="macro")

            self.assertEqual(rc, 0)
            base_mock.assert_called_once_with("https://appevol.github.io/agents-term", filename="macrobenchmarks.json")
            hist_mock.assert_called_once_with(
                "https://appevol.github.io/agents-term",
                max_entries=30,
                filename="macrobenchmark-history.jsonl",
            )
            self.assertTrue((out_dir / "macrobenchmarks.json").is_file())
            self.assertTrue((out_dir / "macrobenchmark-history.jsonl").is_file())
            self.assertTrue((out_dir / "macrobenchmarks.html").is_file())
            self.assertTrue((out_dir / "macrobenchmarks.svg").is_file())
            self.assertIn("2 tracked", (out_dir / "macrobenchmarks.svg").read_text(encoding="utf-8"))
            self.assertIn("ChatScrollMacrobenchmark.heavyChatScroll", summary.read_text(encoding="utf-8"))


class AndroidMacrobenchmarkRunnerTests(unittest.TestCase):
    def setUp(self) -> None:
        lock_tmp = tempfile.TemporaryDirectory(prefix="agentsterm-bench-locks-")
        self.addCleanup(lock_tmp.cleanup)
        patcher = mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": lock_tmp.name})
        patcher.start()
        self.addCleanup(patcher.stop)

    @staticmethod
    def _sample_unobfuscated_profile(count: int = 120) -> str:
        lines = [
            "Lcom/appevol/agentsterm/MainActivity;",
            "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V",
            "SPLcom/appevol/agentsterm/MainActivity;->onResume()V",
            "PLcom/appevol/agentsterm/benchmark/BenchmarkActivity;->onCreate(Landroid/os/Bundle;)V",
        ]
        for idx in range(count):
            lines.append(f"HSPLcom/appevol/agentsterm/ui/chat/SampleRow{idx};->render()V")
        return "\n".join(lines) + "\n"

    def test_build_baseline_profile_gradle_command_flags(self) -> None:
        cmd = android_macrobenchmark.build_baseline_profile_gradle_command(
            extra_gradle_args=(
                "-Pandroid.testInstrumentationRunnerArguments.class=com.example.Other",
                "--info",
            ),
        )
        self.assertIn(":macrobenchmark:connectedBenchmarkProfileAndroidTest", cmd)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.class=com.appevol.agentsterm.macrobenchmark.BaselineProfileGenerator",
            cmd,
        )
        self.assertNotIn("-Pandroid.testInstrumentationRunnerArguments.class=com.example.Other", cmd)
        self.assertFalse(any("fullTracing" in arg for arg in cmd))
        self.assertEqual(cmd[-1], "--info")

    def test_build_gradle_command_flags(self) -> None:
        default_cmd = android_macrobenchmark.build_gradle_command(baseline_profile_dir=Path("/tmp/bp"))
        self.assertIn(":macrobenchmark:connectedBenchmarkAndroidTest", default_cmd)
        self.assertIn("-Pagentsterm.disableUtpAdditionalTestOutput=true", default_cmd)
        self.assertIn("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true", default_cmd)
        self.assertIn("-Pagentsterm.baselineProfileDir=/tmp/bp", default_cmd)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.notClass=com.appevol.agentsterm.macrobenchmark.BaselineProfileGenerator",
            default_cmd,
        )
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR,LOW-BATTERY",
            default_cmd,
        )
        self.assertFalse(any("fullTracing" in arg for arg in default_cmd))

        device_cmd = android_macrobenchmark.build_gradle_command(
            suppress_errors="",
            disable_utp_additional_test_output=False,
            extra_gradle_args=(
                "-Pandroid.testInstrumentationRunnerArguments.class=com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark",
                "--info",
            ),
        )
        self.assertNotIn("-Pagentsterm.disableUtpAdditionalTestOutput=true", device_cmd)
        self.assertNotIn("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true", device_cmd)
        self.assertFalse(any("baselineProfileDir" in arg for arg in device_cmd))
        self.assertFalse(any("notClass=" in arg for arg in device_cmd))
        self.assertFalse(any("suppressErrors" in arg for arg in device_cmd))
        self.assertFalse(any("fullTracing" in arg for arg in device_cmd))
        self.assertEqual(device_cmd[-1], "--info")

    def test_two_phase_generates_profile_stages_and_feeds_benchmark_phase(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            commands: list[list[str]] = []

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                cmd_list = list(cmd)
                commands.append(cmd_list)
                log_path.write_text("ok\n", encoding="utf-8")
                if android_macrobenchmark.BASELINE_PROFILE_TASK in cmd_list:
                    junit_dir = root / android_macrobenchmark.MACROBENCHMARK_JUNIT_DIR / "benchmarkProfile"
                    junit_dir.mkdir(parents=True, exist_ok=True)
                    (junit_dir / "TEST-BaselineProfileGenerator.xml").write_text(
                        SAMPLE_MACRO_JUNIT_XML.replace("ChatScrollMacrobenchmark", "BaselineProfileGenerator"),
                        encoding="utf-8",
                    )
                else:
                    junit_dir = root / android_macrobenchmark.MACROBENCHMARK_JUNIT_DIR / "benchmark"
                    junit_dir.mkdir(parents=True, exist_ok=True)
                    (junit_dir / "TEST-ChatScrollMacrobenchmark.xml").write_text(
                        SAMPLE_MACRO_JUNIT_XML,
                        encoding="utf-8",
                    )
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                if suffixes == android_benchmark_outputs.BENCHMARK_PROFILE_SUFFIXES:
                    bp = destination_dir / "BaselineProfileGenerator_generateJourneyBaselineProfile-baseline-prof.txt"
                    bp.write_text(self._sample_unobfuscated_profile(120), encoding="utf-8")
                    sp = destination_dir / "BaselineProfileGenerator_generateStartupProfile-startup-prof.txt"
                    sp.write_text(self._sample_unobfuscated_profile(15), encoding="utf-8")
                    return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(bp, sp), failed=())
                json_path = destination_dir / "macrobenchmark-benchmarkData.json"
                json_path.write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
                trace_path = destination_dir / "ChatScrollMacrobenchmark_heavyChatScroll_iter000.perfetto-trace"
                trace_path.write_bytes(b"trace")
                return android_benchmark_outputs.BenchmarkOutputPullResult(
                    pulled=(json_path, trace_path),
                    failed=(),
                )

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_macrobenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
                )
                diag_mock = stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics")
                )
                stack.enter_context(mock.patch.object(android_macrobenchmark, "_uninstall_target_package"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_macrobenchmark.run_android_macrobenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            diag_mock.assert_not_called()
            self.assertEqual(len(commands), 2)
            self.assertIn(android_macrobenchmark.BASELINE_PROFILE_TASK, commands[0])
            self.assertIn(android_macrobenchmark.MACROBENCHMARK_TASK, commands[1])
            staged_dir = (root / android_macrobenchmark.STAGED_BASELINE_PROFILE_DIR).resolve()
            self.assertIn(f"-Pagentsterm.baselineProfileDir={staged_dir}", commands[1])
            staged_text = (staged_dir / "baseline-prof.txt").read_text(encoding="utf-8")
            self.assertIn("Lcom/appevol/agentsterm/MainActivity;", staged_text)
            self.assertNotIn("Lcom/appevol/agentsterm/benchmark/", staged_text)
            self.assertTrue((staged_dir / "startup-prof.txt").is_file())
            allure_files = list((root / android_macrobenchmark.MACROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 2)

    def test_two_phase_fails_fast_when_generated_profile_is_obfuscated(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            commands: list[list[str]] = []

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                commands.append(list(cmd))
                log_path.write_text("ok\n", encoding="utf-8")
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, suffixes, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                bp = destination_dir / "BaselineProfileGenerator_generateStartupProfile-baseline-prof.txt"
                bp.write_text(
                    "La0;\nSPLa0;->a()V\n" + self._sample_unobfuscated_profile(120),
                    encoding="utf-8",
                )
                sp = destination_dir / "BaselineProfileGenerator_generateStartupProfile-startup-prof.txt"
                sp.write_text(self._sample_unobfuscated_profile(15), encoding="utf-8")
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(bp, sp), failed=())

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_macrobenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
                )
                diag_mock = stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics")
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_macrobenchmark.run_android_macrobenchmark(repo_root=root)

            self.assertEqual(rc, 1)
            self.assertEqual(len(commands), 1)
            diag_mock.assert_called_once()

    def test_retries_once_on_transient_adb_sync_error(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            calls = {"count": 0}

            def flaky_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                calls["count"] += 1
                self.assertTrue(log_path.parent.is_dir())
                if calls["count"] == 1:
                    return 1, "AdbCommandRejectedException: device offline"
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, suffixes, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                json_path = destination_dir / "macrobenchmark-benchmarkData.json"
                json_path.write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_path,), failed=())

            def fake_capture(**kwargs: object) -> None:
                wait_fn = kwargs.get("wait_fn")
                if callable(wait_fn):
                    wait_fn()

            patch_prep = mock.patch.object(android_macrobenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(
                android_macrobenchmark, "capture_failure_diagnostics", side_effect=fake_capture
            )
            patch_wait = mock.patch.object(android_macrobenchmark, "wait_for_device")
            patch_stream = mock.patch.object(android_macrobenchmark, "stream_command", side_effect=flaky_stream)
            patch_pull = mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            with ExitStack() as stack:
                stack.enter_context(patch_prep)
                stack.enter_context(patch_clean)
                stack.enter_context(patch_base)
                diag_mock = stack.enter_context(patch_diag)
                stack.enter_context(patch_wait)
                stack.enter_context(patch_stream)
                pull_mock = stack.enter_context(patch_pull)
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(calls["count"], 2)
            pull_mock.assert_called_once()
            diag_mock.assert_called_once()

    def test_run_android_macrobenchmark_publishes_allure_and_checks_json(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)

            def fake_stream(cmd: object, *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cmd, cwd
                log_path.write_text("ok\n", encoding="utf-8")
                junit_dir = root / android_macrobenchmark.MACROBENCHMARK_JUNIT_DIR / "benchmark"
                junit_dir.mkdir(parents=True, exist_ok=True)
                (junit_dir / "TEST-ChatScrollMacrobenchmark.xml").write_text(SAMPLE_MACRO_JUNIT_XML, encoding="utf-8")
                return 0, "ok\n"

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, suffixes, wait_fn
                destination_dir.mkdir(parents=True, exist_ok=True)
                json_path = destination_dir / "macrobenchmark-benchmarkData.json"
                json_path.write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
                trace_path = destination_dir / "ChatScrollMacrobenchmark_heavyChatScroll_iter000.perfetto-trace"
                trace_path.write_bytes(b"trace")
                return android_benchmark_outputs.BenchmarkOutputPullResult(
                    pulled=(json_path, trace_path),
                    failed=(),
                )

            patch_prep = mock.patch.object(android_macrobenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
            patch_pull = mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                )

            self.assertEqual(rc, 0)
            diag_mock.assert_not_called()
            allure_files = list((root / android_macrobenchmark.MACROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 1)
            trace_files = list((root / android_macrobenchmark.DEFAULT_APP_TRACE_DIR).glob("*.perfetto-trace"))
            self.assertEqual(len(trace_files), 1)

    def test_run_android_macrobenchmark_fails_if_adb_pull_fails(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            failed_result = android_benchmark_outputs.BenchmarkOutputPullResult(
                pulled=(),
                failed=(("/sdcard/Android/media/pkg/profile-baseline-prof.txt", "exit=1, bytes=-1: offline"),),
            )
            patch_prep = mock.patch.object(android_macrobenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_macrobenchmark, "stream_command", return_value=(0, "ok\n"))
            patch_pull = mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", return_value=failed_result)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                )

            self.assertEqual(rc, 1)
            diag_mock.assert_called_once()

    def test_run_android_macrobenchmark_fails_if_no_json_produced(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            empty_result = android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(), failed=())
            patch_prep = mock.patch.object(android_macrobenchmark, "prepare_device")
            patch_clean = mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs")
            patch_base = mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
            patch_diag = mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics")
            patch_stream = mock.patch.object(android_macrobenchmark, "stream_command", return_value=(0, "ok\n"))
            patch_pull = mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", return_value=empty_result)
            with patch_prep, patch_clean, patch_base, patch_diag as diag_mock, patch_stream, patch_pull:
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                )
            self.assertEqual(rc, 1)
            diag_mock.assert_called_once()

    def test_macrobenchmark_transient_perfetto_retry_strips_not_class_and_recovers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            startup_cls = "com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark"
            scroll_cls = "com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark"
            seen_cmds: list[list[str]] = []
            run_index = {"n": 0}

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                cmd_list = list(cmd)
                seen_cmds.append(cmd_list)
                run_index["n"] += 1
                junit_dir = root / android_macrobenchmark.MACROBENCHMARK_JUNIT_DIR / "benchmark"
                junit_dir.mkdir(parents=True, exist_ok=True)
                if run_index["n"] == 1:
                    (junit_dir / "TEST-macro.xml").write_text(
                        '<testsuite name="macro" tests="2" failures="1" errors="0" skipped="0">'
                        f'<testcase name="coldStartup" classname="{startup_cls}" time="5.0" />'
                        f'<testcase name="heavyChatScroll" classname="{scroll_cls}" time="6.0">'
                        '<failure message="Failed to stop perfetto">IllegalStateException: Failed to stop perfetto</failure>'
                        "</testcase>"
                        "</testsuite>",
                        encoding="utf-8",
                    )
                    log_text = "\n".join(
                        [
                            "Running tests on devices: test(AVD) - 15",
                            f"Execution failed for task '{android_macrobenchmark.MACROBENCHMARK_TASK}'.",
                            "> There were failing tests. See the report at: file:///report/index.html",
                            "BUILD FAILED in 12s",
                        ]
                    )
                    log_path.write_text(log_text, encoding="utf-8")
                    return 1, log_text

                (junit_dir / "TEST-macro.xml").write_text(
                    '<testsuite name="macro" tests="1" failures="0" errors="0" skipped="0">'
                    f'<testcase name="heavyChatScroll" classname="{scroll_cls}" time="6.0" />'
                    "</testsuite>",
                    encoding="utf-8",
                )
                log_text = "Running tests on devices: test(AVD) - 15\nBUILD SUCCESSFUL in 6s\n"
                log_path.write_text(log_text, encoding="utf-8")
                return 0, log_text

            pull_call = {"n": 0}

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, suffixes, wait_fn
                pull_call["n"] += 1
                destination_dir.mkdir(parents=True, exist_ok=True)
                json_path = destination_dir / "macrobenchmark-benchmarkData.json"
                macro_entries = SAMPLE_MACRO_JSON["benchmarks"]
                assert isinstance(macro_entries, list)
                if pull_call["n"] == 1:
                    partial_json = {
                        "context": SAMPLE_MACRO_JSON["context"],
                        "benchmarks": [macro_entries[0]],
                    }
                    json_path.write_text(json.dumps(partial_json), encoding="utf-8")
                    trace = destination_dir / "StartupMacrobenchmark_coldStartup_iter000.perfetto-trace"
                    trace.write_bytes(b"startup-trace")
                else:
                    retry_num = pull_call["n"] - 1
                    recovered_json = {
                        "context": SAMPLE_MACRO_JSON["context"],
                        "benchmarks": [macro_entries[1]],
                    }
                    json_path.write_text(json.dumps(recovered_json), encoding="utf-8")
                    trace = (
                        destination_dir / f"ChatScrollMacrobenchmark_heavyChatScroll_retry{retry_num}.perfetto-trace"
                    )
                    trace.write_bytes(f"scroll-trace-{retry_num}".encode())
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_path, trace), failed=())

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_macrobenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
                )
                stack.enter_context(mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "reset_perfetto_on_device"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                    sleep_fn=lambda _: None,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(len(seen_cmds), 3)
            self.assertTrue(any("notClass=" in arg for arg in seen_cmds[0]))
            for retry_cmd in seen_cmds[1:]:
                self.assertFalse(any("notClass=" in arg for arg in retry_cmd))
                self.assertIn(
                    f"-Pandroid.testInstrumentationRunnerArguments.class={scroll_cls}#heavyChatScroll",
                    retry_cmd,
                )

            report, _ = benchmarks.collect_macrobenchmarks(
                root / android_macrobenchmark.MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR
            )
            self.assertEqual(report["benchmark_count"], 2)
            collected_traces = sorted((root / android_macrobenchmark.DEFAULT_APP_TRACE_DIR).glob("*.perfetto-trace"))
            self.assertEqual(len(collected_traces), 2)
            self.assertTrue(any(p.name.endswith("_retry2.perfetto-trace") for p in collected_traces))
            self.assertFalse(any(p.name.endswith("_retry1.perfetto-trace") for p in collected_traces))

            allure_dir = root / android_macrobenchmark.MACROBENCHMARK_ALLURE_DIR
            self.assertEqual(merger.fold_retries(allure_dir), 2)
            folded = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
            scroll_result = next(r for r in folded if r["name"] == "heavyChatScroll")
            self.assertEqual(scroll_result["status"], "passed")
            self.assertEqual(scroll_result["statusDetails"], {"flaky": True})

    def test_sharded_multi_target_class_filter_perfetto_retry_replaces_shard_class_filter(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            startup_cls = "com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark"
            scroll_cls = "com.appevol.agentsterm.macrobenchmark.ChatScrollMacrobenchmark"
            shard_arg = (
                "-Pandroid.testInstrumentationRunnerArguments.class="
                f"{startup_cls}#coldStartup,{scroll_cls}#heavyChatScroll"
            )
            seen_cmds: list[list[str]] = []
            run_index = {"n": 0}

            def fake_stream(cmd: Sequence[str], *, log_path: Path, cwd: Path) -> tuple[int, str]:
                del cwd
                seen_cmds.append(list(cmd))
                run_index["n"] += 1
                junit_dir = root / android_macrobenchmark.MACROBENCHMARK_JUNIT_DIR / "benchmark"
                junit_dir.mkdir(parents=True, exist_ok=True)
                if run_index["n"] == 1:
                    (junit_dir / "TEST-macro.xml").write_text(
                        '<testsuite name="macro" tests="2" failures="1" errors="0" skipped="0">'
                        f'<testcase name="coldStartup" classname="{startup_cls}" time="5.0" />'
                        f'<testcase name="heavyChatScroll" classname="{scroll_cls}" time="6.0">'
                        '<failure message="Failed to stop perfetto">IllegalStateException: Failed to stop perfetto</failure>'
                        "</testcase></testsuite>",
                        encoding="utf-8",
                    )
                    log_text = "\n".join(
                        [
                            "Running tests on devices: test(AVD) - 15",
                            f"Execution failed for task '{android_macrobenchmark.MACROBENCHMARK_TASK}'.",
                            "> There were failing tests. See the report at: file:///report/index.html",
                            "BUILD FAILED in 12s",
                        ]
                    )
                    log_path.write_text(log_text, encoding="utf-8")
                    return 1, log_text
                (junit_dir / "TEST-macro.xml").write_text(
                    '<testsuite name="macro" tests="1" failures="0" errors="0" skipped="0">'
                    f'<testcase name="heavyChatScroll" classname="{scroll_cls}" time="6.0" />'
                    "</testsuite>",
                    encoding="utf-8",
                )
                log_text = "Running tests on devices: test(AVD) - 15\nBUILD SUCCESSFUL in 6s\n"
                log_path.write_text(log_text, encoding="utf-8")
                return 0, log_text

            pull_call = {"n": 0}

            def fake_pull(
                device_dirs: object,
                destination_dir: Path,
                *,
                suffixes: object = None,
                wait_fn: object = None,
            ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
                del device_dirs, suffixes, wait_fn
                pull_call["n"] += 1
                destination_dir.mkdir(parents=True, exist_ok=True)
                macro_entries = SAMPLE_MACRO_JSON["benchmarks"]
                assert isinstance(macro_entries, list)
                entry = macro_entries[0] if pull_call["n"] == 1 else macro_entries[1]
                json_path = destination_dir / "macrobenchmark-benchmarkData.json"
                json_path.write_text(
                    json.dumps({"context": SAMPLE_MACRO_JSON["context"], "benchmarks": [entry]}),
                    encoding="utf-8",
                )
                return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_path,), failed=())

            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_macrobenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None)
                )
                stack.enter_context(mock.patch.object(android_macrobenchmark, "capture_failure_diagnostics"))
                stack.enter_context(mock.patch.object(android_macrobenchmark, "reset_perfetto_on_device"))
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    extra_gradle_args=(shard_arg,),
                    generate_baseline_profile=False,
                    repo_root=root,
                    sleep_fn=lambda _: None,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(len(seen_cmds), 3)
            self.assertIn(shard_arg, seen_cmds[0])
            self.assertFalse(any("notClass=" in arg for arg in seen_cmds[0]))
            for retry_cmd in seen_cmds[1:]:
                self.assertFalse(any("notClass=" in arg for arg in retry_cmd))
                class_args = [
                    arg for arg in retry_cmd if arg.startswith("-Pandroid.testInstrumentationRunnerArguments.class=")
                ]
                self.assertEqual(
                    class_args,
                    [f"-Pandroid.testInstrumentationRunnerArguments.class={scroll_cls}#heavyChatScroll"],
                )

    def test_process_ci_benchmarks_macro_merges_sharded_raw_dirs_and_staged_baseline_profile(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            raw_root = root / "macrobenchmark-raw"
            shard_a = raw_root / "macrobenchmark-raw-baseline-profile" / "benchmark"
            shard_b_orig = raw_root / "macrobenchmark-raw-scroll-stream-pty-startup" / "benchmark" / "original"
            shard_b_rec = raw_root / "macrobenchmark-raw-scroll-stream-pty-startup" / "benchmark" / "recovered-1"
            for folder in (shard_a, shard_b_orig, shard_b_rec):
                folder.mkdir(parents=True)

            entries = SAMPLE_MACRO_JSON["benchmarks"]
            assert isinstance(entries, list)
            (shard_a / "com.appevol.agentsterm.macrobenchmark-benchmarkData.json").write_text(
                json.dumps({"context": SAMPLE_MACRO_JSON["context"], "benchmarks": [entries[0]]}),
                encoding="utf-8",
            )
            (shard_b_orig / "com.appevol.agentsterm.macrobenchmark-benchmarkData.json").write_text(
                json.dumps({"context": SAMPLE_MACRO_JSON["context"], "benchmarks": [entries[0]]}),
                encoding="utf-8",
            )
            (shard_b_rec / "com.appevol.agentsterm.macrobenchmark-benchmarkData.json").write_text(
                json.dumps({"context": SAMPLE_MACRO_JSON["context"], "benchmarks": [entries[1]]}),
                encoding="utf-8",
            )

            staged_profile = root / "android/app/build/generated/ci-baseline-profile"
            staged_profile.mkdir(parents=True)
            (staged_profile / "baseline-prof.txt").write_text(
                "Lcom/appevol/agentsterm/MainActivity;\n", encoding="utf-8"
            )
            (staged_profile / "startup-prof.txt").write_text(
                "PLcom/appevol/agentsterm/MainActivity;\n", encoding="utf-8"
            )

            out_dir = root / "macrobenchmark-results"
            env = {
                "BENCHMARK_INPUT_DIR": str(raw_root),
                "BENCHMARK_OUTPUT_DIR": str(out_dir),
                "GITHUB_SHA": "abc1234",
                "GITHUB_REF": "refs/pull/1/merge",
                "GITHUB_REF_NAME": "1/merge",
                "GITHUB_EVENT_NAME": "pull_request",
            }
            with mock.patch.object(benchmarks, "fetch_remote_baseline", return_value=None):
                rc = benchmarks.process_ci_benchmarks(env, repo_root=root, kind="macro")

            self.assertEqual(rc, 0)
            merged = json.loads((out_dir / "macrobenchmarks.json").read_text(encoding="utf-8"))
            self.assertEqual(merged["benchmark_count"], 2)
            self.assertEqual(
                [b["name"] for b in merged["benchmarks"]],
                ["heavyChatScroll", "coldStartup"],
            )
            self.assertEqual(len(list((out_dir / "raw").glob("*-benchmarkData.json"))), 3)
            self.assertEqual(
                sorted(p.name for p in (out_dir / "baseline-profile").iterdir()),
                ["baseline-prof.txt", "startup-prof.txt"],
            )

    def test_copy_baseline_profiles_exports_generated_profiles(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            out_dir = root / "out"
            (in_dir / "nested").mkdir(parents=True)
            (in_dir / "nested" / "BaselineProfileGenerator_generate-baseline-prof.txt").write_text(
                "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V\n",
                encoding="utf-8",
            )
            (in_dir / "nested" / "BaselineProfileGenerator_generate-startup-prof.txt").write_text(
                "PLcom/appevol/agentsterm/MainActivity;\n",
                encoding="utf-8",
            )
            (in_dir / "nested" / "empty-baseline-prof.txt").write_text("", encoding="utf-8")
            (in_dir / "nested" / "unrelated.txt").write_text("ignore", encoding="utf-8")

            copied = benchmarks.copy_baseline_profiles(in_dir, out_dir)
            self.assertEqual(
                sorted(p.name for p in copied),
                [
                    "BaselineProfileGenerator_generate-baseline-prof.txt",
                    "BaselineProfileGenerator_generate-startup-prof.txt",
                ],
            )
            self.assertTrue(
                (out_dir / "baseline-profile" / "BaselineProfileGenerator_generate-baseline-prof.txt").is_file()
            )

    def test_copy_baseline_profiles_prefers_staged_merged_profiles(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            staged_dir = root / "staged"
            out_dir = root / "out"
            in_dir.mkdir()
            staged_dir.mkdir()
            (in_dir / "raw-baseline-prof.txt").write_text("raw\n", encoding="utf-8")
            (staged_dir / "baseline-prof.txt").write_text("merged-baseline\n", encoding="utf-8")
            (staged_dir / "startup-prof.txt").write_text("merged-startup\n", encoding="utf-8")
            (staged_dir / "extra.txt").write_text("ignore\n", encoding="utf-8")

            copied = benchmarks.copy_baseline_profiles(in_dir, out_dir, staged_dir=staged_dir)
            self.assertEqual(sorted(p.name for p in copied), ["baseline-prof.txt", "startup-prof.txt"])
            self.assertEqual(
                (out_dir / "baseline-profile" / "baseline-prof.txt").read_text(encoding="utf-8"),
                "merged-baseline\n",
            )


class BaselineProfileStagingTests(unittest.TestCase):
    def test_merge_combines_flags_and_strips_benchmark_harness(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            f1 = root / "a-baseline-prof.txt"
            f2 = root / "b-baseline-prof.txt"
            f1.write_text(
                "\n".join(
                    [
                        "# comment",
                        "PLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V",
                        "Lcom/appevol/agentsterm/MainActivity;",
                        "PLcom/appevol/agentsterm/benchmark/BenchmarkActivity;",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            f2.write_text(
                "\n".join(
                    [
                        "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V",
                        "SPLcom/appevol/agentsterm/MainActivity;->onResume()V",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            merged = baseline_profile.merge_hrf_rules([f1, f2])
            self.assertEqual(
                merged,
                [
                    "Lcom/appevol/agentsterm/MainActivity;",
                    "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V",
                    "SPLcom/appevol/agentsterm/MainActivity;->onResume()V",
                ],
            )

    def test_stage_rejects_obfuscated_or_incomplete_profiles(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            out_dir = root / "out"
            in_dir.mkdir()
            (in_dir / "gen-baseline-prof.txt").write_text(
                "La0;\nSPLa0;->a()V\nLcom/appevol/agentsterm/MainActivity;\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "R8-obfuscated"):
                baseline_profile.stage_baseline_profiles(
                    in_dir,
                    out_dir,
                    require_startup=False,
                    min_baseline_rules=1,
                )

    def test_stage_writes_only_clean_merged_profile_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            in_dir = root / "in"
            out_dir = root / "out"
            in_dir.mkdir()
            out_dir.mkdir()
            (out_dir / "stale.txt").write_text("stale", encoding="utf-8")
            (in_dir / "BaselineProfileGenerator_generateJourneyBaselineProfile-baseline-prof.txt").write_text(
                "HSPLcom/appevol/agentsterm/ui/chat/ChatMessageListKt;->ChatMessageList()V\n",
                encoding="utf-8",
            )
            (in_dir / "BaselineProfileGenerator_generateStartupProfile-startup-prof.txt").write_text(
                "Lcom/appevol/agentsterm/MainActivity;\n"
                "SPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V\n",
                encoding="utf-8",
            )
            staged = baseline_profile.stage_baseline_profiles(
                in_dir,
                out_dir,
                require_startup=True,
                min_baseline_rules=3,
                min_startup_rules=2,
            )
            self.assertEqual(staged.baseline_rule_count, 3)
            self.assertEqual(staged.startup_rule_count, 2)
            self.assertEqual(sorted(p.name for p in out_dir.iterdir()), ["baseline-prof.txt", "startup-prof.txt"])
            baseline_text = (out_dir / "baseline-prof.txt").read_text(encoding="utf-8")
            startup_text = (out_dir / "startup-prof.txt").read_text(encoding="utf-8")
            self.assertIn("Lcom/appevol/agentsterm/MainActivity;", baseline_text)
            self.assertIn("ChatMessageListKt", baseline_text)
            self.assertNotIn("ChatMessageListKt", startup_text)


class AndroidBenchmarkOutputsTests(unittest.TestCase):
    def test_list_device_benchmark_outputs_filters_prioritizes_and_retries(self) -> None:
        listing = "\n".join(
            [
                "/sdcard/Android/media/pkg/trace_config.pb",
                "/sdcard/Android/media/pkg/Microbenchmark",
                "/sdcard/Android/media/pkg/Test_parse.perfetto-trace\r",
                "/sdcard/Android/media/pkg/BaselineProfileGenerator-baseline-prof-2026-12-01.txt",
                "/sdcard/Android/media/pkg/BaselineProfileGenerator-baseline-prof.txt",
                "/sdcard/Android/media/pkg/pkg-benchmarkData.json",
                "/sdcard/Android/media/pkg/pkg-benchmarkData.json",
            ]
        )
        calls = {"count": 0}
        wait_calls = {"count": 0}

        def fake_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
            calls["count"] += 1
            self.assertEqual(cmd[:2], ["adb", "shell"])
            self.assertEqual(len(cmd), 3)
            if calls["count"] == 1:
                return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="adb: device offline")
            return subprocess.CompletedProcess(cmd, 0, stdout=listing, stderr="")

        def fake_wait() -> None:
            wait_calls["count"] += 1

        with mock.patch.object(android_benchmark_outputs.subprocess, "run", side_effect=fake_run):
            paths, error = android_benchmark_outputs.list_device_benchmark_outputs(
                ["/sdcard/Android/media/pkg/"],
                wait_fn=fake_wait,
                sleep_fn=lambda _seconds: None,
            )

        self.assertIsNone(error)
        self.assertEqual(calls["count"], 2)
        self.assertEqual(wait_calls["count"], 1)
        self.assertEqual(
            paths,
            [
                "/sdcard/Android/media/pkg/pkg-benchmarkData.json",
                "/sdcard/Android/media/pkg/BaselineProfileGenerator-baseline-prof.txt",
                "/sdcard/Android/media/pkg/Test_parse.perfetto-trace",
            ],
        )

    def test_pull_benchmark_outputs_retries_single_file_after_transient_drop(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "out"
            pull_attempts: dict[str, int] = {}
            wait_calls = {"count": 0}

            def fake_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
                if cmd[:2] == ["adb", "shell"]:
                    stdout = (
                        "/sdcard/Android/media/pkg/a.perfetto-trace\n/sdcard/Android/media/pkg/pkg-benchmarkData.json\n"
                    )
                    return subprocess.CompletedProcess(cmd, 0, stdout=stdout, stderr="")
                self.assertEqual(cmd[:2], ["adb", "pull"])
                remote = cmd[2]
                local = Path(cmd[3])
                pull_attempts[remote] = pull_attempts.get(remote, 0) + 1
                if remote.endswith(".perfetto-trace") and pull_attempts[remote] == 1:
                    local.write_bytes(b"partial")
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="adb: error: device offline")
                local.write_bytes(b"complete-payload")
                return subprocess.CompletedProcess(cmd, 0, stdout="1 file pulled", stderr="")

            def fake_wait() -> None:
                wait_calls["count"] += 1

            with mock.patch.object(android_benchmark_outputs.subprocess, "run", side_effect=fake_run):
                result = android_benchmark_outputs.pull_benchmark_outputs(
                    ["/sdcard/Android/media/pkg"],
                    dest,
                    wait_fn=fake_wait,
                    sleep_fn=lambda _seconds: None,
                )

            self.assertEqual(result.failed, ())
            self.assertEqual(
                [p.name for p in result.pulled],
                ["pkg-benchmarkData.json", "a.perfetto-trace"],
            )
            self.assertEqual(pull_attempts["/sdcard/Android/media/pkg/pkg-benchmarkData.json"], 1)
            self.assertEqual(pull_attempts["/sdcard/Android/media/pkg/a.perfetto-trace"], 2)
            self.assertEqual(wait_calls["count"], 1)
            self.assertEqual((dest / "a.perfetto-trace").read_bytes(), b"complete-payload")

    def test_pull_benchmark_outputs_reports_exhausted_file_failure_and_cleans_partial(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "out"
            wait_calls = {"count": 0}

            def fake_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
                if cmd[:2] == ["adb", "shell"]:
                    return subprocess.CompletedProcess(
                        cmd,
                        0,
                        stdout="/sdcard/Android/media/pkg/pkg-benchmarkData.json\n"
                        "/sdcard/Android/media/pkg/bad.perfetto-trace\n",
                        stderr="",
                    )
                remote = cmd[2]
                local = Path(cmd[3])
                if remote.endswith(".json"):
                    local.write_text("{}", encoding="utf-8")
                    return subprocess.CompletedProcess(cmd, 0, stdout="ok", stderr="")
                local.write_bytes(b"partial")
                return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="protocol fault")

            def fake_wait() -> None:
                wait_calls["count"] += 1

            with mock.patch.object(android_benchmark_outputs.subprocess, "run", side_effect=fake_run):
                result = android_benchmark_outputs.pull_benchmark_outputs(
                    ["/sdcard/Android/media/pkg"],
                    dest,
                    wait_fn=fake_wait,
                    sleep_fn=lambda _seconds: None,
                    max_attempts=3,
                )

            self.assertEqual([p.name for p in result.pulled], ["pkg-benchmarkData.json"])
            self.assertEqual(len(result.failed), 1)
            self.assertEqual(result.failed[0][0], "/sdcard/Android/media/pkg/bad.perfetto-trace")
            self.assertIn("protocol fault", result.failed[0][1])
            self.assertEqual(wait_calls["count"], 2)
            self.assertFalse((dest / "bad.perfetto-trace").exists())

    def test_pull_benchmark_outputs_outlasts_device_drop_that_wait_for_device_does_not_see(self) -> None:
        # Issue #338: adbd dropped for about two seconds while `adb wait-for-device` kept returning
        # at once, so three back-to-back attempts all failed. Model the drop with a fake clock.
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "out"
            clock = {"now": 0.0}
            device_back_at = 3.0

            def fake_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
                if cmd[:2] == ["adb", "shell"]:
                    return subprocess.CompletedProcess(
                        cmd, 0, stdout="/sdcard/Android/media/pkg/a.perfetto-trace\n", stderr=""
                    )
                if clock["now"] < device_back_at:
                    return subprocess.CompletedProcess(cmd, 1, stdout="", stderr="adb: error: device offline")
                Path(cmd[3]).write_bytes(b"complete-payload")
                return subprocess.CompletedProcess(cmd, 0, stdout="1 file pulled", stderr="")

            def fake_sleep(seconds: float) -> None:
                clock["now"] += seconds

            with mock.patch.object(android_benchmark_outputs.subprocess, "run", side_effect=fake_run):
                result = android_benchmark_outputs.pull_benchmark_outputs(
                    ["/sdcard/Android/media/pkg"],
                    dest,
                    wait_fn=lambda: None,
                    sleep_fn=fake_sleep,
                )

            self.assertEqual(result.failed, ())
            self.assertEqual([p.name for p in result.pulled], ["a.perfetto-trace"])

    def test_clean_device_benchmark_outputs_uses_single_shell_arg_and_handles_timeout(self) -> None:
        seen_cmds: list[list[str]] = []

        def fake_run(cmd: list[str], **_kwargs: object) -> subprocess.CompletedProcess[str]:
            seen_cmds.append(cmd)
            raise subprocess.TimeoutExpired(cmd=cmd, timeout=5)

        with mock.patch.object(android_benchmark_outputs.subprocess, "run", side_effect=fake_run):
            android_benchmark_outputs.clean_device_benchmark_outputs(["/sdcard/Android/media/pkg"])

        self.assertEqual(len(seen_cmds), 1)
        self.assertEqual(seen_cmds[0][:2], ["adb", "shell"])
        self.assertEqual(len(seen_cmds[0]), 3)
        self.assertIn("/sdcard/Android/media/pkg", seen_cmds[0][2])


def _strip_kotlin_comments(source: str) -> str:
    without_block = re.sub(r"/\*.*?\*/", "", source, flags=re.DOTALL)
    return re.sub(r"//[^\n]*", "", without_block)


def _discover_kotlin_benchmark_tests(src_dir: Path) -> Dict[str, List[str]]:
    """Return ``{fqcn: [method_name, ...]}`` for all ``@Test`` methods under ``src_dir``."""
    discovered: Dict[str, List[str]] = {}
    test_re = re.compile(
        r"@Test\b(?:\s*@\w+(?:\([^)]*\))?)*\s+(?:override\s+|suspend\s+)?fun\s+(\w+)\s*\(",
    )
    for kt_file in sorted(src_dir.rglob("*.kt")):
        cleaned = _strip_kotlin_comments(kt_file.read_text(encoding="utf-8"))
        pkg_match = re.search(r"^\s*package\s+([\w.]+)", cleaned, re.MULTILINE)
        cls_match = re.search(r"^\s*(?:open\s+|final\s+)?class\s+(\w+)", cleaned, re.MULTILINE)
        if not pkg_match or not cls_match:
            continue
        methods = test_re.findall(cleaned)
        if not methods:
            continue
        fqcn = f"{pkg_match.group(1)}.{cls_match.group(1)}"
        discovered[fqcn] = methods
    return discovered


def _parse_workflow_matrix_shards(workflow_path: Path, job_id: str) -> List[Dict[str, str]]:
    """Parse ``strategy.matrix.shard`` key/value entries for ``job_id`` from a GitHub workflow YAML."""
    lines = workflow_path.read_text(encoding="utf-8").splitlines()
    job_header = f"  {job_id}:"
    in_job = False
    in_shard_list = False
    shards: List[Dict[str, str]] = []
    current: Dict[str, str] = {}

    for line in lines:
        if not in_job:
            if line == job_header:
                in_job = True
            continue
        if line and not line.startswith(" "):
            break
        if line.startswith("  ") and not line.startswith("    ") and line.rstrip().endswith(":"):
            break
        if not in_shard_list:
            if line.strip() == "shard:":
                in_shard_list = True
            continue
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        indent = len(line) - len(line.lstrip())
        if indent <= 8:
            break
        stripped = line.strip()
        if stripped.startswith("- "):
            if current:
                shards.append(current)
            current = {}
            stripped = stripped[2:].strip()
        if ":" in stripped:
            key, _, raw_val = stripped.partition(":")
            val = raw_val.strip().strip("'\"")
            current[key.strip()] = val

    if current:
        shards.append(current)
    return shards


def _extract_workflow_job_block(workflow_path: Path, job_id: str) -> str:
    """Return the raw YAML text of top-level job ``job_id`` under ``jobs:``."""
    lines = workflow_path.read_text(encoding="utf-8").splitlines()
    job_header = f"  {job_id}:"
    in_job = False
    collected: List[str] = []
    for line in lines:
        if not in_job:
            if line == job_header:
                in_job = True
                collected.append(line)
            continue
        if line and not line.startswith(" "):
            break
        if line.startswith("  ") and not line.startswith("    ") and line.rstrip().endswith(":"):
            break
        collected.append(line)
    return "\n".join(collected)


class BenchmarkWorkflowShardingTests(unittest.TestCase):
    WORKFLOW_PATH = REPO_ROOT / ".github" / "workflows" / "_android-benchmarks.yml"
    MACRO_SRC_DIR = REPO_ROOT / "android" / "benchmarks" / "macro" / "src" / "main" / "java"
    MICRO_SRC_DIR = REPO_ROOT / "android" / "benchmarks" / "micro" / "src" / "androidTest" / "java"

    def test_macrobenchmark_shards_cover_all_tests_without_omissions_or_duplicates(self) -> None:
        all_macro_tests = _discover_kotlin_benchmark_tests(self.MACRO_SRC_DIR)
        self.assertIn(android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS, all_macro_tests)
        expected_tests: Set[Tuple[str, str]] = {
            (cls, method)
            for cls, methods in all_macro_tests.items()
            if cls != android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS
            for method in methods
        }
        self.assertTrue(expected_tests, "Expected at least one macrobenchmark @Test method")

        build_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "macrobenchmark-build")
        self.assertTrue(build_block, "Expected macrobenchmark-build job in _android-benchmarks.yml")
        self.assertIn(":app:assembleBenchmark", build_block)
        self.assertIn(":macrobenchmark:assembleBenchmark", build_block)
        self.assertIn("-Pagentsterm.ghosttyVtAbis=x86_64", build_block)
        self.assertIn("actions/cache/restore@", build_block)
        self.assertIn("baseline-profile-v1-", build_block)
        self.assertIn("-Pagentsterm.baselineProfileDir=${profile_dir}", build_block)

        bp_build_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "baseline-profile-build")
        self.assertTrue(bp_build_block, "Expected baseline-profile-build job in _android-benchmarks.yml")
        self.assertIn(":app:assembleBenchmarkProfile", bp_build_block)
        self.assertIn(":macrobenchmark:assembleBenchmarkProfile", bp_build_block)
        self.assertIn("-Pagentsterm.ghosttyVtAbis=x86_64", bp_build_block)

        bp_gen_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "baseline-profile-generate")
        self.assertIn("needs: [baseline-profile-build]", bp_gen_block)
        self.assertIn("skip-android-setup: 'true'", bp_gen_block)
        self.assertIn("--profile-gen-only", bp_gen_block)
        self.assertIn("--skip-profile-stage", bp_gen_block)
        self.assertIn("--app-apk baseline-profile-apks/app-benchmarkProfile.apk", bp_gen_block)
        self.assertIn("--test-apk baseline-profile-apks/macrobenchmark-benchmarkProfile.apk", bp_gen_block)
        bp_shards = _parse_workflow_matrix_shards(self.WORKFLOW_PATH, "baseline-profile-generate")
        expected_bp_methods = set(all_macro_tests[android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS])
        self.assertEqual(len(bp_shards), 3, "Expected Baseline Profile generation to run across 3 balanced shards")
        covered_bp_methods: List[str] = []
        for shard in bp_shards:
            raw_filter = shard.get("class_filter", "")
            self.assertTrue(raw_filter, f"Baseline profile shard {shard.get('id')} is missing class_filter")
            for token in (part.strip() for part in raw_filter.split(",") if part.strip()):
                cls, sep, method = token.partition("#")
                self.assertEqual(cls, android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS)
                self.assertTrue(sep and method, f"Expected explicit method filter in {token!r}")
                covered_bp_methods.append(method)
        self.assertEqual(len(covered_bp_methods), len(set(covered_bp_methods)))
        self.assertEqual(set(covered_bp_methods), expected_bp_methods)

        bp_merge_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "baseline-profile-merge")
        self.assertIn("needs: [baseline-profile-generate]", bp_merge_block)
        self.assertIn("--stage-profiles-from baseline-profile-raw", bp_merge_block)
        self.assertIn("--staged-profile-dir android/app/build/generated/ci-baseline-profile", bp_merge_block)
        self.assertIn("name: baseline-profile", bp_merge_block)
        self.assertIn("actions/cache/save@", bp_merge_block)
        self.assertIn("baseline-profile-v1-", bp_merge_block)
        self.assertIn("github.event_name == 'schedule'", bp_merge_block)

        matrix_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "android-macrobenchmark")
        self.assertIn("needs: [macrobenchmark-build]", matrix_block)
        self.assertIn("skip-android-setup: 'true'", matrix_block)
        self.assertIn("--app-apk macrobenchmark-apks/app-benchmark.apk", matrix_block)
        self.assertIn("--test-apk macrobenchmark-apks/macrobenchmark-benchmark.apk", matrix_block)
        shards = _parse_workflow_matrix_shards(self.WORKFLOW_PATH, "android-macrobenchmark")
        self.assertEqual(
            {s.get("id", "") for s in shards},
            {"tab-switching", "heavy-chat-scroll", "baseline-profile-benchmarks", "stream-pty-newtab-startup"},
        )

        report_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "macrobenchmark-report")
        self.assertIn(
            "needs: [baseline-profile-merge, android-macrobenchmark]",
            report_block,
        )

        self.assertEqual(len(shards), 4, "Expected macrobenchmarks to run across 4 shards")

        shard_ids = [s.get("id", "") for s in shards]
        self.assertEqual(len(shard_ids), len(set(shard_ids)), f"Duplicate macrobenchmark shard IDs: {shard_ids}")
        self.assertTrue(all(shard_ids), f"Empty macrobenchmark shard ID in {shards}")

        covered_list: List[Tuple[str, str]] = []
        covered_by_shard: Dict[str, Set[Tuple[str, str]]] = {}
        for shard in shards:
            raw_filter = shard.get("class_filter", "")
            self.assertTrue(raw_filter, f"Shard {shard.get('id')} is missing class_filter")
            shard_cases: Set[Tuple[str, str]] = set()
            for token in (part.strip() for part in raw_filter.split(",") if part.strip()):
                self.assertNotEqual(
                    token.split("#", 1)[0],
                    android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS,
                    "BaselineProfileGenerator must run in Phase 1, not macrobenchmark shards",
                )
                if "#" in token:
                    cls, method = token.split("#", 1)
                    self.assertIn(cls, all_macro_tests, f"Unknown macrobenchmark class {cls!r} in shard {shard['id']}")
                    self.assertIn(
                        method,
                        all_macro_tests[cls],
                        f"Unknown macrobenchmark method {cls}#{method} in shard {shard['id']}",
                    )
                    covered_list.append((cls, method))
                    shard_cases.add((cls, method))
                else:
                    self.assertIn(
                        token,
                        all_macro_tests,
                        f"Unknown macrobenchmark class {token!r} in shard {shard['id']}",
                    )
                    for method in all_macro_tests[token]:
                        covered_list.append((token, method))
                        shard_cases.add((token, method))
            covered_by_shard[shard["id"]] = shard_cases

        duplicates = [case for case in covered_list if covered_list.count(case) > 1]
        self.assertEqual(duplicates, [], f"Duplicate macrobenchmark test(s) across shards: {sorted(set(duplicates))}")

        covered_set = set(covered_list)
        missing = expected_tests - covered_set
        extra = covered_set - expected_tests
        self.assertEqual(missing, set(), f"Macrobenchmark @Test method(s) missing from shards: {sorted(missing)}")
        self.assertEqual(extra, set(), f"Unexpected macrobenchmark target(s) in shards: {sorted(extra)}")

        # Keep the three *WithBaselineProfile macrobenchmarks grouped in their dedicated shard.
        for cls, method in expected_tests:
            if "BaselineProfile" in method:
                self.assertIn(
                    (cls, method),
                    covered_by_shard["baseline-profile-benchmarks"],
                    f"{cls}#{method} must run in the baseline-profile-benchmarks shard",
                )

    def test_microbenchmark_shards_cover_all_classes_without_omissions_or_duplicates(self) -> None:
        all_micro_tests = _discover_kotlin_benchmark_tests(self.MICRO_SRC_DIR)
        expected_classes = set(all_micro_tests)
        self.assertTrue(expected_classes, "Expected at least one microbenchmark test class")

        build_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "microbenchmark-build")
        self.assertTrue(build_block, "Expected microbenchmark-build job in _android-benchmarks.yml")
        self.assertIn(":microbenchmark:assembleReleaseAndroidTest", build_block)

        matrix_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "android-microbenchmark")
        self.assertIn("needs: [microbenchmark-build]", matrix_block)
        self.assertIn("skip-android-setup: 'true'", matrix_block)
        self.assertIn("--test-apk microbenchmark-apks/microbenchmark-release-androidTest.apk", matrix_block)

        shards = _parse_workflow_matrix_shards(self.WORKFLOW_PATH, "android-microbenchmark")
        self.assertEqual(len(shards), 4, "Expected microbenchmarks to run across 4 shards")

        shard_ids = [s.get("id", "") for s in shards]
        self.assertEqual(len(shard_ids), len(set(shard_ids)), f"Duplicate microbenchmark shard IDs: {shard_ids}")
        self.assertTrue(all(shard_ids), f"Empty microbenchmark shard ID in {shards}")

        covered_classes: List[str] = []
        for shard in shards:
            raw_filter = shard.get("class_filter", "")
            self.assertTrue(raw_filter, f"Microbenchmark shard {shard.get('id')} is missing class_filter")
            for token in (part.strip() for part in raw_filter.split(",") if part.strip()):
                self.assertNotIn("#", token, f"Expected class-level microbenchmark shard filter, got {token!r}")
                covered_classes.append(token)

        duplicates = [cls for cls in covered_classes if covered_classes.count(cls) > 1]
        self.assertEqual(duplicates, [], f"Duplicate microbenchmark class(es) across shards: {sorted(set(duplicates))}")

        covered_set = set(covered_classes)
        missing = expected_classes - covered_set
        extra = covered_set - expected_classes
        self.assertEqual(missing, set(), f"Microbenchmark class(es) missing from shards: {sorted(missing)}")
        self.assertEqual(extra, set(), f"Unknown microbenchmark class(es) in shards: {sorted(extra)}")

    def test_smoke_mode_shards_cover_all_benchmarks_and_workflow_wiring(self) -> None:
        all_macro_tests = _discover_kotlin_benchmark_tests(self.MACRO_SRC_DIR)
        expected_macro: Set[Tuple[str, str]] = {
            (cls, method)
            for cls, methods in all_macro_tests.items()
            if cls != android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS
            for method in methods
        }

        micro_smoke_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "android-microbenchmark-smoke")
        self.assertIn("if: inputs.run_microbenchmarks && inputs.smoke_mode", micro_smoke_block)
        self.assertIn("needs: [microbenchmark-build]", micro_smoke_block)
        self.assertIn("upload-app-traces: 'false'", micro_smoke_block)
        self.assertIn("--smoke", micro_smoke_block)
        self.assertNotIn("--class-filter", micro_smoke_block)

        macro_smoke_block = _extract_workflow_job_block(self.WORKFLOW_PATH, "android-macrobenchmark-smoke")
        self.assertIn("if: inputs.smoke_mode", macro_smoke_block)
        self.assertIn("needs: [macrobenchmark-build]", macro_smoke_block)
        self.assertIn("upload-app-traces: 'false'", macro_smoke_block)
        self.assertIn("--smoke", macro_smoke_block)

        smoke_shards = _parse_workflow_matrix_shards(self.WORKFLOW_PATH, "android-macrobenchmark-smoke")
        self.assertEqual(len(smoke_shards), 4, "Expected macrobenchmark smoke mode to run across 4 shards")
        covered_list: List[Tuple[str, str]] = []
        for shard in smoke_shards:
            raw_filter = shard.get("class_filter", "")
            self.assertTrue(raw_filter)
            for token in (part.strip() for part in raw_filter.split(",") if part.strip()):
                self.assertNotEqual(token.split("#", 1)[0], android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS)
                if "#" in token:
                    cls, method = token.split("#", 1)
                    covered_list.append((cls, method))
                else:
                    for method in all_macro_tests[token]:
                        covered_list.append((token, method))
        duplicates = [case for case in covered_list if covered_list.count(case) > 1]
        self.assertEqual(duplicates, [], f"Duplicate macrobenchmark smoke test(s): {sorted(set(duplicates))}")
        self.assertEqual(set(covered_list), expected_macro)

        micro_report = _extract_workflow_job_block(self.WORKFLOW_PATH, "microbenchmark-report")
        self.assertIn("if: inputs.run_microbenchmarks && !inputs.smoke_mode", micro_report)
        macro_report = _extract_workflow_job_block(self.WORKFLOW_PATH, "macrobenchmark-report")
        self.assertIn("if: '!inputs.smoke_mode'", macro_report)

        bsq_block = _extract_workflow_job_block(
            REPO_ROOT / ".github" / "workflows" / "batch_submit_queue.yml", "android-benchmarks"
        )
        self.assertIn("smoke_mode: true", bsq_block)
        main_bench_block = _extract_workflow_job_block(
            REPO_ROOT / ".github" / "workflows" / "main_benchmarks.yml", "android-benchmarks"
        )
        self.assertIn("smoke_mode: false", main_bench_block)
        main_rel_block = _extract_workflow_job_block(
            REPO_ROOT / ".github" / "workflows" / "main_release.yml", "android-benchmarks"
        )
        self.assertIn("smoke_mode: false", main_rel_block)

    def test_smoke_flags_emit_expected_instrumentation_arguments(self) -> None:
        micro_am = android_microbenchmark.build_am_instrument_command(smoke=True)
        self.assertIn("androidx.benchmark.dryRunMode.enable", micro_am)
        self.assertIn("true", micro_am)
        micro_gradle = android_microbenchmark.build_gradle_command(smoke=True)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.dryRunMode.enable=true", micro_gradle
        )

        macro_am = android_macrobenchmark.build_am_instrument_command(smoke=True)
        self.assertIn("agentsterm.benchmarkSmoke", macro_am)
        self.assertIn("agentsterm.macrobenchmarkIterations", macro_am)
        macro_gradle = android_macrobenchmark.build_gradle_command(smoke=True)
        self.assertIn("-Pandroid.testInstrumentationRunnerArguments.agentsterm.benchmarkSmoke=true", macro_gradle)
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.agentsterm.macrobenchmarkIterations=1", macro_gradle
        )

    def test_prebuilt_microbenchmark_smoke_succeeds_without_json_and_publishes_allure(self) -> None:
        with tempfile.TemporaryDirectory(prefix="agentsterm-micro-smoke-") as tmp_str:
            tmp_root = Path(tmp_str)
            test_apk = tmp_root / "microbenchmark-release-androidTest.apk"
            test_apk.write_bytes(b"fake-apk")
            parsed = android_instrument.InstrumentationParseResult(
                cases={
                    (
                        "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark",
                        "parseRichChatReply",
                    ): android_benchmark_retries.BenchmarkCaseResult(
                        case=("com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark", "parseRichChatReply"),
                        status="passed",
                        detail="",
                    )
                },
                durations_seconds={
                    ("com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark", "parseRichChatReply"): 0.2
                },
                in_flight=(),
                final_code=-1,
                result_summary="",
            )
            with ExitStack() as stack:
                stack.enter_context(mock.patch.object(android_microbenchmark, "wait_for_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "install_microbenchmark_apk"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
                stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
                stack.enter_context(
                    mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None)
                )
                stream_mock = stack.enter_context(
                    mock.patch.object(
                        android_microbenchmark, "stream_instrument_command", return_value=(0, "OK", parsed)
                    )
                )
                pull_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "pull_benchmark_outputs"))
                rc = android_microbenchmark.run_android_microbenchmark(
                    smoke=True,
                    test_apk=test_apk,
                    repo_root=tmp_root,
                )
            self.assertEqual(rc, 0)
            cmd = stream_mock.call_args.args[0]
            self.assertIn("androidx.benchmark.dryRunMode.enable", cmd)
            pull_mock.assert_not_called()
            allure_files = list((tmp_root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 1)

    def test_fetch_remote_text_enforces_scheme_and_byte_cap(self) -> None:
        import http.server
        import threading

        body = b"x" * 200

        class _Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self) -> None:
                if self.path == "/big":
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                elif self.path == "/chunked":
                    self.send_response(200)
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(404)
                    self.end_headers()

            def log_message(self, format: str, *args: object) -> None:
                del format, args

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            base = f"http://127.0.0.1:{server.server_port}"
            self.assertIsNone(benchmarks._fetch_remote_text("file:///etc/passwd", max_bytes=1024))
            self.assertIsNone(benchmarks._fetch_remote_text(f"{base}/big", max_bytes=64))
            self.assertIsNone(benchmarks._fetch_remote_text(f"{base}/chunked", max_bytes=64))
            self.assertEqual(benchmarks._fetch_remote_text(f"{base}/chunked", max_bytes=1024), body.decode("utf-8"))
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)


class MacrobenchmarkPrebuiltApkTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-macro-prebuilt-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.app_apk = self.tmp / "app-benchmark.apk"
        self.test_apk = self.tmp / "macrobenchmark-benchmark.apk"
        self.app_apk.write_bytes(b"app")
        self.test_apk.write_bytes(b"test")

    def test_parse_am_instrument_output_handles_statuses_multiline_stacks_and_durations(self) -> None:
        ticks = iter([10.0, 14.5, 20.0, 23.25, 24.0, 30.0])
        output = "\n".join(
            [
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=fastPass",
                "INSTRUMENTATION_STATUS_CODE: 1",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=fastPass",
                "INSTRUMENTATION_STATUS_CODE: 0",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=boomFail",
                "INSTRUMENTATION_STATUS_CODE: 1",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=boomFail",
                "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: boom",
                "  at com.example.Bench.boomFail(Bench.kt:42)",
                "INSTRUMENTATION_STATUS_CODE: -2",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=boomFail",
                "INSTRUMENTATION_STATUS_CODE: 0",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=ignoredCase",
                "INSTRUMENTATION_STATUS_CODE: -3",
                "INSTRUMENTATION_RESULT: shortMsg=done",
                "INSTRUMENTATION_CODE: -1",
            ]
        )
        parsed = android_macrobenchmark.parse_am_instrument_output(output, clock_fn=lambda: next(ticks))
        self.assertEqual(parsed.final_code, -1)
        self.assertEqual(parsed.in_flight, ())
        self.assertEqual(parsed.cases[("com.example.Bench", "fastPass")].status, "passed")
        self.assertAlmostEqual(parsed.durations_seconds[("com.example.Bench", "fastPass")], 4.5)
        self.assertEqual(parsed.cases[("com.example.Bench", "boomFail")].status, "failed")
        self.assertIn("at com.example.Bench.boomFail", parsed.cases[("com.example.Bench", "boomFail")].detail)
        self.assertAlmostEqual(parsed.durations_seconds[("com.example.Bench", "boomFail")], 3.25)
        self.assertEqual(parsed.cases[("com.example.Bench", "ignoredCase")].status, "skipped")

    def test_parse_am_instrument_detects_in_flight_crash_and_missing_code(self) -> None:
        output = "\n".join(
            [
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=crashedMidRun",
                "INSTRUMENTATION_STATUS_CODE: 1",
                "INSTRUMENTATION_RESULT: shortMsg=Process crashed.",
                "INSTRUMENTATION_CODE: 0",
            ]
        )
        parsed = android_macrobenchmark.parse_am_instrument_output(output, clock_fn=lambda: 1.0)
        self.assertEqual(parsed.final_code, 0)
        self.assertEqual(parsed.in_flight, (("com.example.Bench", "crashedMidRun"),))
        self.assertIn("shortMsg=Process crashed.", parsed.result_summary)
        self.assertIsNotNone(android_macrobenchmark._validate_instrument_result(0, parsed))

    def test_build_am_instrument_command_and_filter_extraction(self) -> None:
        cls_filter, not_cls = android_macrobenchmark.extract_runner_filter_args(
            class_filter=None,
            extra_gradle_args=("-Pandroid.testInstrumentationRunnerArguments.class=A#m1,B#m2",),
        )
        self.assertEqual(cls_filter, "A#m1,B#m2")
        self.assertIsNone(not_cls)

        default_cls, default_not_cls = android_macrobenchmark.extract_runner_filter_args()
        self.assertIsNone(default_cls)
        self.assertEqual(default_not_cls, android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS)

        cmd = android_macrobenchmark.build_am_instrument_command(
            suppress_errors="EMULATOR,LOW-BATTERY",
            class_filter="A#m1,B#m2",
        )
        self.assertEqual(cmd[:6], ["adb", "shell", "am", "instrument", "-w", "-r"])
        self.assertIn("EMULATOR,LOW-BATTERY", cmd)
        self.assertIn("'A#m1,B#m2'", cmd)
        self.assertEqual(cmd[-1], android_macrobenchmark.MACROBENCHMARK_TEST_RUNNER)

    def test_write_junit_xml_round_trips_through_read_benchmark_cases(self) -> None:
        output = "\n".join(
            [
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=ok",
                "INSTRUMENTATION_STATUS_CODE: 1",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=ok",
                "INSTRUMENTATION_STATUS_CODE: 0",
                "INSTRUMENTATION_STATUS: class=com.example.Bench",
                "INSTRUMENTATION_STATUS: test=err",
                "INSTRUMENTATION_STATUS: stack=Perfetto tracing failed to start",
                "INSTRUMENTATION_STATUS_CODE: -1",
                "INSTRUMENTATION_CODE: -1",
            ]
        )
        parsed = android_macrobenchmark.parse_am_instrument_output(output, clock_fn=lambda: 5.0)
        junit_dir = self.tmp / "junit"
        android_macrobenchmark.write_junit_xml(parsed, junit_dir / "TEST-macrobenchmark.xml")
        loaded = android_benchmark_retries.read_benchmark_cases(junit_dir)
        self.assertEqual(loaded[("com.example.Bench", "ok")].status, "passed")
        self.assertEqual(loaded[("com.example.Bench", "err")].status, "broken")
        self.assertIn("Perfetto tracing failed to start", loaded[("com.example.Bench", "err")].detail)

    def test_run_prebuilt_mode_validates_args_and_runs_without_gradle(self) -> None:
        self.assertEqual(android_macrobenchmark.run_android_macrobenchmark(app_apk=self.app_apk), 2)
        self.assertEqual(
            android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                generate_baseline_profile=True,
            ),
            2,
        )
        self.assertEqual(
            android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.tmp / "missing.apk",
                test_apk=self.test_apk,
                generate_baseline_profile=False,
            ),
            1,
        )

        ok_parsed = android_macrobenchmark.parse_am_instrument_output(
            "\n".join(
                [
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=tabSwitchingAndScroll",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=tabSwitchingAndScroll",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 2.0,
        )

        def fake_pull(
            _dirs: object, dest: Path, **_kwargs: object
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            dest.mkdir(parents=True, exist_ok=True)
            json_file = dest / "Bench-benchmarkData.json"
            json_file.write_text('{"benchmarks": []}', encoding="utf-8")
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_file,), failed=())

        with mock.patch.object(android_macrobenchmark, "acquire_file_lock") as lock_mock, mock.patch.object(
            android_macrobenchmark, "wait_for_device"
        ), mock.patch.object(android_macrobenchmark, "prepare_device"), mock.patch.object(
            android_macrobenchmark, "clean_device_benchmark_outputs"
        ), mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None), mock.patch.object(
            android_macrobenchmark, "install_macrobenchmark_apks"
        ) as install_mock, mock.patch.object(
            android_macrobenchmark, "_stream_instrument_command", return_value=(0, "ok", ok_parsed)
        ) as instr_mock, mock.patch.object(
            android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull
        ), mock.patch.object(android_macrobenchmark, "stream_command") as gradle_mock:
            lock_mock.return_value.__enter__.return_value = None
            code = android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                generate_baseline_profile=False,
                class_filter="com.example.Bench#tabSwitchingAndScroll",
                repo_root=self.tmp,
            )

        self.assertEqual(code, 0)
        install_mock.assert_called_once_with(app_apk=self.app_apk, test_apk=self.test_apk)
        instr_mock.assert_called_once()
        gradle_mock.assert_not_called()
        allure_files = list((self.tmp / android_macrobenchmark.MACROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
        self.assertEqual(len(allure_files), 1)

    def test_run_prebuilt_mode_retries_transient_perfetto_failure_and_recovers(self) -> None:
        fail_parsed = android_macrobenchmark.parse_am_instrument_output(
            "\n".join(
                [
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=heavyChatScroll",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=heavyChatScroll",
                    "INSTRUMENTATION_STATUS: stack=Perfetto tracing failed to start",
                    "INSTRUMENTATION_STATUS_CODE: -1",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 1.0,
        )
        pass_parsed = android_macrobenchmark.parse_am_instrument_output(
            "\n".join(
                [
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=heavyChatScroll",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    "INSTRUMENTATION_STATUS: class=com.example.Bench",
                    "INSTRUMENTATION_STATUS: test=heavyChatScroll",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 1.0,
        )
        responses = iter([(0, "", fail_parsed), (0, "", pass_parsed), (0, "", pass_parsed)])

        def fake_pull(
            _dirs: object, dest: Path, **_kwargs: object
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            dest.mkdir(parents=True, exist_ok=True)
            json_file = dest / "Bench-benchmarkData.json"
            json_file.write_text('{"benchmarks": []}', encoding="utf-8")
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_file,), failed=())

        with mock.patch.object(android_macrobenchmark, "acquire_file_lock") as lock_mock, mock.patch.object(
            android_macrobenchmark, "wait_for_device"
        ), mock.patch.object(android_macrobenchmark, "prepare_device"), mock.patch.object(
            android_macrobenchmark, "clean_device_benchmark_outputs"
        ), mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None), mock.patch.object(
            android_macrobenchmark, "install_macrobenchmark_apks"
        ), mock.patch.object(android_macrobenchmark, "reset_perfetto_on_device") as reset_mock, mock.patch.object(
            android_macrobenchmark, "_stream_instrument_command", side_effect=lambda *_a, **_k: next(responses)
        ) as instr_mock, mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull):
            lock_mock.return_value.__enter__.return_value = None
            code = android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                generate_baseline_profile=False,
                class_filter="com.example.Bench#heavyChatScroll",
                repo_root=self.tmp,
                sleep_fn=lambda _s: None,
            )

        self.assertEqual(code, 0)
        self.assertEqual(instr_mock.call_count, 3)
        self.assertEqual(reset_mock.call_count, 2)
        self.assertIn("'com.example.Bench#heavyChatScroll'", instr_mock.call_args_list[1].args[0])

    def test_run_prebuilt_profile_gen_only_stages_profiles_without_running_phase_2(self) -> None:
        self.assertEqual(
            android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                profile_gen_only=True,
                generate_baseline_profile=False,
            ),
            2,
        )
        self.assertEqual(
            android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                profile_gen_only=True,
                baseline_profile_dir=self.tmp,
            ),
            2,
        )

        profile_parsed = android_macrobenchmark.parse_am_instrument_output(
            "\n".join(
                [
                    f"INSTRUMENTATION_STATUS: class={android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS}",
                    "INSTRUMENTATION_STATUS: test=generateJourneyBaselineProfile",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS}",
                    "INSTRUMENTATION_STATUS: test=generateJourneyBaselineProfile",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 3.0,
        )

        def fake_pull(
            _dirs: object,
            dest: Path,
            *,
            suffixes: object = None,
            **_kwargs: object,
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            self.assertEqual(suffixes, android_benchmark_outputs.BENCHMARK_PROFILE_SUFFIXES)
            dest.mkdir(parents=True, exist_ok=True)
            bp = dest / "BaselineProfileGenerator_generateJourneyBaselineProfile-baseline-prof.txt"
            bp.write_text(AndroidMacrobenchmarkRunnerTests._sample_unobfuscated_profile(120), encoding="utf-8")
            sp = dest / "BaselineProfileGenerator_generateStartupProfile-startup-prof.txt"
            sp.write_text(AndroidMacrobenchmarkRunnerTests._sample_unobfuscated_profile(15), encoding="utf-8")
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(bp, sp), failed=())

        with mock.patch.object(android_macrobenchmark, "acquire_file_lock") as lock_mock, mock.patch.object(
            android_macrobenchmark, "wait_for_device"
        ), mock.patch.object(android_macrobenchmark, "prepare_device"), mock.patch.object(
            android_macrobenchmark, "clean_device_benchmark_outputs"
        ), mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None), mock.patch.object(
            android_macrobenchmark, "install_macrobenchmark_apks"
        ) as install_mock, mock.patch.object(
            android_macrobenchmark, "_uninstall_target_package"
        ) as uninstall_mock, mock.patch.object(
            android_macrobenchmark, "_stream_instrument_command", return_value=(0, "ok", profile_parsed)
        ) as instr_mock, mock.patch.object(
            android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull
        ), mock.patch.object(android_macrobenchmark, "stream_command") as gradle_mock:
            lock_mock.return_value.__enter__.return_value = None
            code = android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                profile_gen_only=True,
                repo_root=self.tmp,
            )

        self.assertEqual(code, 0)
        install_mock.assert_called_once_with(app_apk=self.app_apk, test_apk=self.test_apk)
        instr_mock.assert_called_once()
        self.assertIn(android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS, instr_mock.call_args.args[0])
        uninstall_mock.assert_called_once_with()
        gradle_mock.assert_not_called()
        staged_dir = self.tmp / android_macrobenchmark.STAGED_BASELINE_PROFILE_DIR
        self.assertTrue((staged_dir / "baseline-prof.txt").is_file())
        self.assertTrue((staged_dir / "startup-prof.txt").is_file())
        staged_text = (staged_dir / "baseline-prof.txt").read_text(encoding="utf-8")
        self.assertIn("Lcom/appevol/agentsterm/MainActivity;", staged_text)
        self.assertNotIn("Lcom/appevol/agentsterm/benchmark/", staged_text)

    def test_run_prebuilt_keep_allure_preserves_prior_allure_results(self) -> None:
        allure_dir = self.tmp / android_macrobenchmark.MACROBENCHMARK_ALLURE_DIR
        allure_dir.mkdir(parents=True, exist_ok=True)
        prior_file = allure_dir / "phase1-result.json"
        prior_payload = {"name": "generateJourneyBaselineProfile", "status": "passed"}
        prior_file.write_text(json.dumps(prior_payload), encoding="utf-8")

        ok_parsed = android_macrobenchmark.parse_am_instrument_output(
            "\n".join(
                [
                    "INSTRUMENTATION_STATUS: class=com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark",
                    "INSTRUMENTATION_STATUS: test=coldStartupWithBaselineProfile",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    "INSTRUMENTATION_STATUS: class=com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark",
                    "INSTRUMENTATION_STATUS: test=coldStartupWithBaselineProfile",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 2.0,
        )

        def fake_pull(
            _dirs: object, dest: Path, **_kwargs: object
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            dest.mkdir(parents=True, exist_ok=True)
            json_file = dest / "Startup-benchmarkData.json"
            json_file.write_text(json.dumps(SAMPLE_MACRO_JSON), encoding="utf-8")
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_file,), failed=())

        with mock.patch.object(android_macrobenchmark, "acquire_file_lock") as lock_mock, mock.patch.object(
            android_macrobenchmark, "wait_for_device"
        ), mock.patch.object(android_macrobenchmark, "prepare_device"), mock.patch.object(
            android_macrobenchmark, "clean_device_benchmark_outputs"
        ), mock.patch.object(android_macrobenchmark, "safe_capture_baseline", return_value=None), mock.patch.object(
            android_macrobenchmark, "install_macrobenchmark_apks"
        ), mock.patch.object(
            android_macrobenchmark, "_stream_instrument_command", return_value=(0, "ok", ok_parsed)
        ), mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull):
            lock_mock.return_value.__enter__.return_value = None
            code = android_macrobenchmark.run_android_macrobenchmark(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                generate_baseline_profile=False,
                keep_allure=True,
                class_filter="com.appevol.agentsterm.macrobenchmark.StartupMacrobenchmark#coldStartupWithBaselineProfile",
                repo_root=self.tmp,
            )

        self.assertEqual(code, 0)
        self.assertTrue(prior_file.is_file())
        self.assertEqual(json.loads(prior_file.read_text(encoding="utf-8")), prior_payload)
        allure_files = sorted(allure_dir.glob("*-result.json"))
        self.assertEqual(len(allure_files), 2)


class MicrobenchmarkPrebuiltApkTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-micro-prebuilt-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.test_apk = self.tmp / "microbenchmark-release-androidTest.apk"
        self.test_apk.write_bytes(b"micro-test-apk")
        lock_tmp = tempfile.TemporaryDirectory(prefix="agentsterm-micro-prebuilt-locks-")
        self.addCleanup(lock_tmp.cleanup)
        patcher = mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": lock_tmp.name})
        patcher.start()
        self.addCleanup(patcher.stop)

    @staticmethod
    def _make_micro_json(entries: List[Tuple[str, str, float]]) -> Dict[str, object]:
        return {
            "context": SAMPLE_JETPACK_JSON["context"],
            "benchmarks": [
                {
                    "name": method,
                    "className": cls,
                    "totalRunTimeNs": 100_000_000,
                    "warmupIterations": 10,
                    "repeatIterations": 20,
                    "thermalThrottleSleepSeconds": 0,
                    "metrics": {
                        "timeNs": {
                            "minimum": median * 0.9,
                            "median": median,
                            "maximum": median * 1.1,
                            "runs": [median],
                        }
                    },
                }
                for cls, method, median in entries
            ],
        }

    def test_prebuilt_happy_path_installs_runs_instrument_and_collects_outputs(self) -> None:
        self.assertEqual(
            android_microbenchmark.run_android_microbenchmark(
                test_apk=self.tmp / "missing.apk",
                repo_root=self.tmp,
            ),
            1,
        )

        cls = "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark"
        ok_parsed = android_instrument.parse_am_instrument_output(
            "\n".join(
                [
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=parseRichChatReply",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=parseRichChatReply",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 2.0,
        )

        def fake_pull(
            _dirs: object, dest: Path, **_kwargs: object
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            dest.mkdir(parents=True, exist_ok=True)
            json_file = dest / "microbenchmark-benchmarkData.json"
            json_file.write_text(json.dumps(SAMPLE_JETPACK_JSON), encoding="utf-8")
            trace_file = dest / "MarkdownMicrobenchmark_parseRichChatReply.perfetto-trace"
            trace_file.write_bytes(b"trace")
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_file, trace_file), failed=())

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_microbenchmark, "wait_for_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None))
            diag_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "capture_failure_diagnostics"))
            install_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "install_microbenchmark_apk"))
            instr_mock = stack.enter_context(
                mock.patch.object(
                    android_microbenchmark,
                    "stream_instrument_command",
                    return_value=(0, "ok", ok_parsed),
                )
            )
            stack.enter_context(
                mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            )
            gradle_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "stream_command"))
            rc = android_microbenchmark.run_android_microbenchmark(
                test_apk=self.test_apk,
                class_filter=cls,
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 0)
        install_mock.assert_called_once_with(test_apk=self.test_apk)
        gradle_mock.assert_not_called()
        diag_mock.assert_not_called()
        instr_mock.assert_called_once()
        cmd = instr_mock.call_args.args[0]
        self.assertEqual(cmd[:6], ["adb", "shell", "am", "instrument", "-w", "-r"])
        self.assertIn(cls, cmd)
        self.assertEqual(cmd[-1], android_microbenchmark.MICROBENCHMARK_TEST_RUNNER)
        self.assertTrue(
            (self.tmp / android_microbenchmark.MICROBENCHMARK_JUNIT_DIR / "TEST-microbenchmark.xml").is_file()
        )
        allure_files = list((self.tmp / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
        self.assertEqual(len(allure_files), 1)
        trace_files = list((self.tmp / android_microbenchmark.DEFAULT_APP_TRACE_DIR).glob("*.perfetto-trace"))
        self.assertEqual(len(trace_files), 1)

    def test_prebuilt_transient_perfetto_failure_recovers_via_isolated_retries(self) -> None:
        cls = "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark"
        initial_parsed = android_instrument.parse_am_instrument_output(
            "\n".join(
                [
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchA",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchA",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchB",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchB",
                    "INSTRUMENTATION_STATUS: stack=Perfetto tracing failed to start",
                    "INSTRUMENTATION_STATUS_CODE: -1",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 1.0,
        )
        retry_pass_parsed = android_instrument.parse_am_instrument_output(
            "\n".join(
                [
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchB",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=benchB",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 1.0,
        )
        responses = iter([(0, "", initial_parsed), (0, "", retry_pass_parsed), (0, "", retry_pass_parsed)])
        pull_calls = {"n": 0}

        def fake_pull(
            _dirs: object, dest: Path, **_kwargs: object
        ) -> android_benchmark_outputs.BenchmarkOutputPullResult:
            pull_calls["n"] += 1
            dest.mkdir(parents=True, exist_ok=True)
            json_file = dest / "microbenchmark-benchmarkData.json"
            if pull_calls["n"] == 1:
                json_file.write_text(json.dumps(self._make_micro_json([(cls, "benchA", 10_000.0)])), encoding="utf-8")
            else:
                json_file.write_text(
                    json.dumps(self._make_micro_json([(cls, "benchB", 20_000.0 + pull_calls["n"])])),
                    encoding="utf-8",
                )
            return android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(json_file,), failed=())

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_microbenchmark, "wait_for_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None))
            stack.enter_context(mock.patch.object(android_microbenchmark, "install_microbenchmark_apk"))
            reset_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "reset_perfetto_on_device"))
            instr_mock = stack.enter_context(
                mock.patch.object(
                    android_microbenchmark,
                    "stream_instrument_command",
                    side_effect=lambda *_a, **_k: next(responses),
                )
            )
            stack.enter_context(
                mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
            )
            rc = android_microbenchmark.run_android_microbenchmark(
                test_apk=self.test_apk,
                class_filter=cls,
                repo_root=self.tmp,
                sleep_fn=lambda _s: None,
            )

        self.assertEqual(rc, 0)
        self.assertEqual(instr_mock.call_count, 3)
        self.assertEqual(reset_mock.call_count, 2)
        for retry_call in instr_mock.call_args_list[1:]:
            self.assertIn(f"'{cls}#benchB'", retry_call.args[0])

        report, _ = benchmarks.collect_benchmarks(
            self.tmp / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR
        )
        self.assertEqual([b["name"] for b in report["benchmarks"]], ["benchA", "benchB"])

        allure_dir = self.tmp / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR
        self.assertEqual(merger.fold_retries(allure_dir), 2)
        folded = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
        flaky_result = next(r for r in folded if r["name"] == "benchB")
        self.assertEqual(flaky_result["status"], "passed")
        self.assertEqual(flaky_result["statusDetails"], {"flaky": True})
        self.assertEqual([s["status"] for s in flaky_result["steps"]], ["broken", "passed", "passed"])

    def test_prebuilt_fails_when_no_json_produced(self) -> None:
        cls = "com.appevol.agentsterm.benchmark.MarkdownMicrobenchmark"
        ok_parsed = android_instrument.parse_am_instrument_output(
            "\n".join(
                [
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=parseRichChatReply",
                    "INSTRUMENTATION_STATUS_CODE: 1",
                    f"INSTRUMENTATION_STATUS: class={cls}",
                    "INSTRUMENTATION_STATUS: test=parseRichChatReply",
                    "INSTRUMENTATION_STATUS_CODE: 0",
                    "INSTRUMENTATION_CODE: -1",
                ]
            ),
            clock_fn=lambda: 1.0,
        )
        empty_pull = android_benchmark_outputs.BenchmarkOutputPullResult(pulled=(), failed=())

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_microbenchmark, "wait_for_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "prepare_device"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "clean_device_benchmark_outputs"))
            stack.enter_context(mock.patch.object(android_microbenchmark, "safe_capture_baseline", return_value=None))
            stack.enter_context(mock.patch.object(android_microbenchmark, "install_microbenchmark_apk"))
            diag_mock = stack.enter_context(mock.patch.object(android_microbenchmark, "capture_failure_diagnostics"))
            stack.enter_context(
                mock.patch.object(
                    android_microbenchmark,
                    "stream_instrument_command",
                    return_value=(0, "ok", ok_parsed),
                )
            )
            stack.enter_context(
                mock.patch.object(android_microbenchmark, "pull_benchmark_outputs", return_value=empty_pull)
            )
            rc = android_microbenchmark.run_android_microbenchmark(
                test_apk=self.test_apk,
                class_filter=cls,
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 1)
        diag_mock.assert_called_once()
        self.assertEqual(diag_mock.call_args.kwargs["label"], "missing-json")

    def test_install_microbenchmark_apk_aot_compiles_package(self) -> None:
        with mock.patch.object(android_microbenchmark, "install_prebuilt_apks") as install_mock, mock.patch.object(
            android_microbenchmark.subprocess, "run"
        ) as run_mock:
            android_microbenchmark.install_microbenchmark_apk(test_apk=self.test_apk)

        install_mock.assert_called_once_with(
            packages_to_uninstall=(android_microbenchmark.MICROBENCHMARK_TEST_PACKAGE,),
            apk_paths=(self.test_apk,),
        )
        run_mock.assert_called_once_with(
            [
                "adb",
                "shell",
                "cmd",
                "package",
                "compile",
                "-m",
                "speed",
                "-f",
                android_microbenchmark.MICROBENCHMARK_TEST_PACKAGE,
            ],
            check=True,
            timeout=120,
        )


class SplitBaselineProfileRunnerTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-bp-split-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        lock_tmp = tempfile.TemporaryDirectory(prefix="agentsterm-bp-locks-")
        self.addCleanup(lock_tmp.cleanup)
        patcher = mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": lock_tmp.name})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_profile_gen_only_respects_class_filter_and_skip_profile_stage(self) -> None:
        app_apk = self.tmp / "app-benchmarkProfile.apk"
        test_apk = self.tmp / "macrobenchmark-benchmarkProfile.apk"
        app_apk.write_bytes(b"apk")
        test_apk.write_bytes(b"apk")
        selected = f"{android_macrobenchmark.BASELINE_PROFILE_TEST_CLASS}#generateNewTabSheetBaselineProfile"
        staged_dir = self.tmp / "staged"
        staged_dir.mkdir()
        sentinel = staged_dir / "keep-me.txt"
        sentinel.write_text("keep", encoding="utf-8")

        def fake_prebuilt(**kwargs: object) -> Tuple[int, None]:
            self.assertEqual(kwargs["class_filter"], selected)
            out_dir = kwargs["additional_output_subdir"]
            assert isinstance(out_dir, Path)
            out_dir.mkdir(parents=True, exist_ok=True)
            (out_dir / "BaselineProfileGenerator_generateNewTabSheetBaselineProfile-baseline-prof.txt").write_text(
                "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V\n",
                encoding="utf-8",
            )
            return 0, None

        with mock.patch.object(
            android_macrobenchmark, "_run_prebuilt_phase", side_effect=fake_prebuilt
        ), mock.patch.object(android_macrobenchmark, "_uninstall_target_package"):
            rc = android_macrobenchmark.run_android_macrobenchmark(
                profile_gen_only=True,
                skip_profile_stage=True,
                app_apk=app_apk,
                test_apk=test_apk,
                class_filter=selected,
                staged_profile_dir=staged_dir,
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 0)
        self.assertTrue(sentinel.is_file(), "--skip-profile-stage must not wipe staged_profile_dir")

    def test_stage_profiles_from_merges_and_validates_split_shard_outputs(self) -> None:
        raw_root = self.tmp / "raw"
        startup_dir = raw_root / "baseline-profile-raw-startup"
        journey_dir = raw_root / "baseline-profile-raw-journey"
        startup_dir.mkdir(parents=True)
        journey_dir.mkdir(parents=True)

        startup_lines = [
            "HSPLcom/appevol/agentsterm/MainActivity;->onCreate(Landroid/os/Bundle;)V",
            *[f"HSPLcom/appevol/agentsterm/StartupHelper{i};->init()V" for i in range(15)],
        ]
        journey_lines = [
            "PLcom/appevol/agentsterm/MainActivity;->onResume()V",
            *[f"HPLcom/appevol/agentsterm/ChatItem{i};->bind()V" for i in range(110)],
        ]
        (startup_dir / "BaselineProfileGenerator_generateStartupProfile-startup-prof.txt").write_text(
            "\n".join(startup_lines) + "\n",
            encoding="utf-8",
        )
        (
            journey_dir / "BaselineProfileGenerator_generateChatScrollAndTabSwitchBaselineProfile-baseline-prof.txt"
        ).write_text(
            "\n".join(journey_lines) + "\n",
            encoding="utf-8",
        )

        staged_dir = self.tmp / "merged"
        rc = android_macrobenchmark.run_android_macrobenchmark(
            stage_profiles_from=raw_root,
            staged_profile_dir=staged_dir,
            repo_root=self.tmp,
        )
        self.assertEqual(rc, 0)
        self.assertTrue((staged_dir / baseline_profile.BASELINE_PROFILE_FILENAME).is_file())
        self.assertTrue((staged_dir / baseline_profile.STARTUP_PROFILE_FILENAME).is_file())
        baseline_text = (staged_dir / baseline_profile.BASELINE_PROFILE_FILENAME).read_text(encoding="utf-8")
        self.assertIn("StartupHelper0", baseline_text)
        self.assertIn("ChatItem0", baseline_text)

    def test_scheduled_main_benchmarks_fetch_remote_history(self) -> None:
        for kind, sample, history_file, fetched_name in (
            ("micro", SAMPLE_JETPACK_JSON, "benchmark-history.jsonl", "benchmark-history.jsonl"),
            ("macro", SAMPLE_MACRO_JSON, "macrobenchmark-history.jsonl", "macrobenchmark-history.jsonl"),
        ):
            with self.subTest(kind=kind):
                in_dir = self.tmp / f"in-{kind}"
                out_dir = self.tmp / f"out-{kind}"
                in_dir.mkdir(parents=True)
                (in_dir / "sample-benchmarkData.json").write_text(json.dumps(sample), encoding="utf-8")
                prior_line = json.dumps({"commit": "0000000", "benchmarks": {}}, separators=(",", ":"))
                with mock.patch.object(benchmarks, "fetch_remote_baseline", return_value=None), mock.patch.object(
                    benchmarks, "fetch_remote_history_lines", return_value=[prior_line]
                ) as mock_hist:
                    rc = benchmarks.process_ci_benchmarks(
                        env={
                            "BENCHMARK_INPUT_DIR": str(in_dir),
                            "BENCHMARK_OUTPUT_DIR": str(out_dir),
                            "BENCHMARK_PAGES_URL": "https://appevol.github.io/agents-term",
                            "GITHUB_REF": "refs/heads/main",
                            "GITHUB_EVENT_NAME": "schedule",
                            "GITHUB_SHA": "abcdef1234567890",
                        },
                        repo_root=self.tmp,
                        kind=kind,
                    )
                self.assertEqual(rc, 0)
                mock_hist.assert_called_once()
                if kind == "macro":
                    self.assertEqual(mock_hist.call_args.kwargs.get("filename"), fetched_name)
                lines = (out_dir / history_file).read_text(encoding="utf-8").splitlines()
                self.assertEqual(len(lines), 2)
                self.assertEqual(lines[0], prior_line)
