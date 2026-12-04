"""Unit tests for Jetpack Microbenchmark JSON parsing, CI reporting, and runner wiring."""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from contextlib import ExitStack
from pathlib import Path
from typing import Sequence
from unittest import mock

from infra import REPO_ROOT
from infra.ci import baseline_profile, benchmarks
from infra.reporters import benchmarks_page
from infra.runners import (
    android_benchmark_outputs,
    android_macrobenchmark,
    android_microbenchmark,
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
        self.assertIn("### Android Microbenchmarks", md)
        self.assertIn("`sdk_gphone64_x86_64` · API 35 · cpuLocked=false", md)
        self.assertIn(
            "| `MarkdownMicrobenchmark.parseRichChatReply` | 1.25 ms | 1.10 ms | 1.50 ms | 850 | +25.0% |", md
        )
        self.assertIn(
            "| `MarkdownMicrobenchmark.streamMarkdownOpenFenceFastPath` | 48.5 µs | 42.0 µs | 61.0 µs | 120 | — |", md
        )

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
        self.assertIn("<title>Android Microbenchmark Performance</title>", page)
        self.assertIn("<polyline ", page)
        self.assertIn("<polygon ", page)
        self.assertIn("+25.0%", page)
        self.assertIn("-19.2%", page)
        self.assertIn("delta-bad", page)
        self.assertIn("delta-good", page)
        self.assertNotIn("<script>", page)
        self.assertIn("emu&lt;script&gt;", page)

        single_page = benchmarks_page.render_benchmarks_html(report, [benchmarks.build_history_entry(report)])
        self.assertIn("1 run recorded so far", single_page)
        self.assertIn('class="whisker"', single_page)


class AndroidMicrobenchmarkRunnerTests(unittest.TestCase):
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
                clean_mock = stack.enter_context(patch_clean)
                stack.enter_context(patch_base)
                diag_mock = stack.enter_context(patch_diag)
                wait_mock = stack.enter_context(patch_wait)
                stack.enter_context(patch_stream)
                pull_mock = stack.enter_context(patch_pull)
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            self.assertEqual(calls["count"], 2)
            self.assertEqual(clean_mock.call_count, 2)
            pull_mock.assert_called_once()
            wait_mock.assert_called_once()
            diag_mock.assert_called_once()
            self.assertEqual(diag_mock.call_args.kwargs["label"], "attempt-1-transient-adb-drop")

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
                wait_mock = stack.enter_context(patch_wait)
                pull_mock = stack.enter_context(patch_pull)
                stream_mock = stack.enter_context(patch_stream)
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 1)
            self.assertEqual(stream_mock.call_count, 1)
            wait_mock.assert_not_called()
            pull_mock.assert_not_called()
            diag_mock.assert_called_once()
            self.assertEqual(diag_mock.call_args.kwargs["label"], "attempt-1-failure")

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
            self.assertEqual(diag_mock.call_args.kwargs["label"], "adb-pull-failure")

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
            self.assertEqual(diag_mock.call_args.kwargs["label"], "missing-json")

    def test_cli_wrappers_accept_help(self) -> None:
        for rel in (
            "scripts/ci/run_android_microbenchmark.py",
            "scripts/ci/run_android_macrobenchmark.py",
            "scripts/ci/process_benchmarks.py",
        ):
            proc = subprocess.run(
                [sys.executable, str(REPO_ROOT / rel), "--help"],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, msg=f"{rel} failed: {proc.stderr}")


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
        self.assertIn("### Android Macrobenchmarks", md)
        self.assertIn(
            "`ChatScrollMacrobenchmark.heavyChatScroll` | `frameDurationCpuMs` | 6.4 ms | 12.2 ms | 15.0 ms | 22.8 ms | +25.0%",
            md,
        )
        self.assertIn(
            "`ChatScrollMacrobenchmark.heavyChatScroll` | `frameOverrunMs` | -8.2 ms | -2.1 ms | 1.4 ms | 9.3 ms | +1.0 ms",
            md,
        )
        self.assertIn(
            "`StartupMacrobenchmark.coldStartup` | `timeToInitialDisplayMs` | 350.0 ms | 310.0 ms | 410.0 ms | +16.7%",
            md,
        )
        self.assertIn(
            "`ChatScrollMacrobenchmark.heavyChatScroll` | `frameCount` | 885 | 845 | 917 | —",
            md,
        )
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
        self.assertIn("<title>Android Macrobenchmark Performance</title>", page)
        self.assertIn("<a href='./benchmarks.html'>Microbenchmarks</a>", page)
        self.assertIn('class="line-secondary"', page)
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
        self.assertIn(
            "-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.fullTracing.enable=true",
            default_cmd,
        )

        device_cmd = android_macrobenchmark.build_gradle_command(
            suppress_errors="",
            enable_full_tracing=False,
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
                uninstall_mock = stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "_uninstall_target_package")
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "stream_command", side_effect=fake_stream)
                )
                stack.enter_context(
                    mock.patch.object(android_macrobenchmark, "pull_benchmark_outputs", side_effect=fake_pull)
                )
                rc = android_macrobenchmark.run_android_macrobenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            diag_mock.assert_not_called()
            uninstall_mock.assert_called_once()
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
            self.assertEqual(diag_mock.call_args.kwargs["label"], "invalid-baseline-profile")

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
                clean_mock = stack.enter_context(patch_clean)
                stack.enter_context(patch_base)
                diag_mock = stack.enter_context(patch_diag)
                wait_mock = stack.enter_context(patch_wait)
                stack.enter_context(patch_stream)
                pull_mock = stack.enter_context(patch_pull)
                rc = android_macrobenchmark.run_android_macrobenchmark(
                    generate_baseline_profile=False,
                    repo_root=root,
                )

            self.assertEqual(rc, 0)
            self.assertEqual(calls["count"], 2)
            self.assertEqual(clean_mock.call_count, 2)
            pull_mock.assert_called_once()
            wait_mock.assert_called_once()
            diag_mock.assert_called_once()
            self.assertEqual(diag_mock.call_args.kwargs["label"], "macrobenchmark-attempt-1-transient-adb-drop")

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
            self.assertEqual(diag_mock.call_args.kwargs["label"], "macrobenchmark-adb-pull-failure")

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
            self.assertEqual(diag_mock.call_args.kwargs["label"], "missing-json")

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
                    max_attempts=3,
                )

            self.assertEqual([p.name for p in result.pulled], ["pkg-benchmarkData.json"])
            self.assertEqual(len(result.failed), 1)
            self.assertEqual(result.failed[0][0], "/sdcard/Android/media/pkg/bad.perfetto-trace")
            self.assertIn("protocol fault", result.failed[0][1])
            self.assertEqual(wait_calls["count"], 2)
            self.assertFalse((dest / "bad.perfetto-trace").exists())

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
