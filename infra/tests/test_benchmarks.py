"""Unit tests for Jetpack Microbenchmark JSON parsing, CI reporting, and runner wiring."""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from infra import REPO_ROOT
from infra.ci import benchmarks
from infra.reporters import benchmarks_page
from infra.runners import android_microbenchmark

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
            extra_gradle_args=("--info",),
        )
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
                out_dir = root / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "release"
                out_dir.mkdir(parents=True, exist_ok=True)
                (out_dir / "microbenchmark-benchmarkData.json").write_text(
                    json.dumps(SAMPLE_JETPACK_JSON),
                    encoding="utf-8",
                )
                return 0, "ok\n"

            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_wait = mock.patch.object(android_microbenchmark, "wait_for_device")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", side_effect=flaky_stream)
            with patch_prep, patch_wait as wait_mock, patch_stream:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            self.assertEqual(calls["count"], 2)
            wait_mock.assert_called_once()

    def test_does_not_retry_regular_test_failure(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_wait = mock.patch.object(android_microbenchmark, "wait_for_device")
            patch_stream = mock.patch.object(
                android_microbenchmark, "stream_command", return_value=(1, "AssertionError: boom")
            )
            with patch_prep, patch_wait as wait_mock, patch_stream as stream_mock:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 1)
            self.assertEqual(stream_mock.call_count, 1)
            wait_mock.assert_not_called()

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
                out_dir = root / android_microbenchmark.MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "release"
                out_dir.mkdir(parents=True, exist_ok=True)
                (out_dir / "microbenchmark-benchmarkData.json").write_text(
                    json.dumps(SAMPLE_JETPACK_JSON),
                    encoding="utf-8",
                )
                return 0, "ok\n"

            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", side_effect=fake_stream)
            with patch_prep, patch_stream:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)

            self.assertEqual(rc, 0)
            allure_files = list((root / android_microbenchmark.MICROBENCHMARK_ALLURE_DIR).glob("*-result.json"))
            self.assertEqual(len(allure_files), 1)

    def test_run_android_microbenchmark_fails_if_no_json_produced(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            patch_prep = mock.patch.object(android_microbenchmark, "prepare_device")
            patch_stream = mock.patch.object(android_microbenchmark, "stream_command", return_value=(0, "ok\n"))
            with patch_prep, patch_stream:
                rc = android_microbenchmark.run_android_microbenchmark(repo_root=root)
            self.assertEqual(rc, 1)

    def test_cli_wrappers_accept_help(self) -> None:
        for rel in ("scripts/ci/run_android_microbenchmark.py", "scripts/ci/process_benchmarks.py"):
            proc = subprocess.run(
                [sys.executable, str(REPO_ROOT / rel), "--help"],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, msg=f"{rel} failed: {proc.stderr}")
