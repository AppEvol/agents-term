"""Unit tests for infra.reporting.ci_timing and `python3 -m infra ci-timing`."""

from __future__ import annotations

import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence
from unittest import mock

from infra import REPO_ROOT
from infra.reporting.ci_timing import (
    build_timing,
    critical_path,
    format_duration,
    main,
    parse_timestamp,
    render_markdown,
)

RUN = {
    "id": 42,
    "run_attempt": 2,
    "name": "AgentsTerm CI",
    "event": "pull_request",
    "head_branch": "feature",
    "head_sha": "abc123",
    "html_url": "https://github.com/o/r/actions/runs/42",
    "created_at": "2026-11-29T10:00:00Z",
    "run_started_at": "2026-11-29T10:00:00Z",
}


def _job(name: str, start: str, end: str, conclusion: str = "success", steps: Optional[List[Dict[str, Any]]] = None):
    return {
        "id": hash(name) & 0xFFFF,
        "name": name,
        "status": "completed",
        "conclusion": conclusion,
        "created_at": f"2026-11-29T10:{start}Z",
        "started_at": f"2026-11-29T10:{start}Z",
        "completed_at": f"2026-11-29T10:{end}Z",
        "steps": steps or [],
    }


def _step(name: str, start: str, end: str) -> Dict[str, Any]:
    return {
        "number": 1,
        "name": name,
        "status": "completed",
        "conclusion": "success",
        "started_at": f"2026-11-29T10:{start}Z",
        "completed_at": f"2026-11-29T10:{end}Z",
    }


JOBS = [
    _job("Change check", "00:02", "00:10", steps=[_step("Checkout repository", "00:02", "00:04")]),
    _job(
        "Build: APK",
        "00:12",
        "06:12",
        steps=[_step("Checkout repository", "00:12", "00:15"), _step("Gradle build", "00:15", "06:00")],
    ),
    _job("Lint", "00:02", "00:40"),
    _job("E2E", "06:14", "15:14", conclusion="failure", steps=[_step("Emulator tests", "06:20", "15:00")]),
    {**_job("Skipped", "15:14", "15:14"), "conclusion": "skipped"},
    {"name": "Timing report", "status": "in_progress", "conclusion": None, "started_at": "2026-11-29T10:15:20Z"},
]


class FakeGh:
    def __init__(self, run: Dict[str, Any], jobs: List[Dict[str, Any]], fail: bool = False) -> None:
        self.run = run
        self.jobs = jobs
        self.fail = fail
        self.calls: List[List[str]] = []

    def __call__(self, cmd: Sequence[str]) -> subprocess.CompletedProcess:
        self.calls.append(list(cmd))
        if self.fail:
            return subprocess.CompletedProcess(cmd, 1, "", "HTTP 404")
        if "/jobs" in cmd[-1]:
            pages = [{"total_count": len(self.jobs), "jobs": self.jobs[:3]}, {"jobs": self.jobs[3:]}]
            return subprocess.CompletedProcess(cmd, 0, json.dumps(pages), "")
        return subprocess.CompletedProcess(cmd, 0, json.dumps(self.run), "")


class CiTimingTest(unittest.TestCase):
    def test_parse_timestamp_and_format_duration(self) -> None:
        parsed = parse_timestamp("2026-11-29T10:00:05Z")
        self.assertIsNotNone(parsed)
        self.assertIsNone(parse_timestamp("not a date"))
        self.assertIsNone(parse_timestamp(None))
        self.assertEqual(format_duration(None), "-")
        self.assertEqual(format_duration(9.4), "9s")
        self.assertEqual(format_duration(545), "9m 05s")

    def test_build_timing_computes_durations_offsets_and_totals(self) -> None:
        timing = build_timing(RUN, JOBS)
        run = timing["run"]
        self.assertEqual(run["wall_seconds"], 914.0)  # 10:00:00 -> 10:15:14
        self.assertEqual(run["runner_seconds"], 8 + 360 + 38 + 540)
        by_name = {job["name"]: job for job in timing["jobs"]}
        self.assertEqual(by_name["E2E"]["offset_seconds"], 374.0)
        self.assertFalse(by_name["Skipped"]["ran"])
        self.assertIsNone(by_name["Skipped"]["duration_seconds"])
        self.assertFalse(by_name["Timing report"]["ran"])
        self.assertEqual(by_name["Build: APK"]["steps"][1]["duration_seconds"], 345.0)
        checkout = next(e for e in timing["step_totals"] if e["name"] == "Checkout repository")
        self.assertEqual((checkout["count"], checkout["total_seconds"]), (2, 5.0))
        self.assertEqual(timing["critical_path"], ["Change check", "Build: APK", "E2E"])

    def test_critical_path_stops_at_a_long_gap(self) -> None:
        jobs = build_timing(RUN, [_job("A", "00:00", "01:00"), _job("B", "05:00", "06:00")])["jobs"]
        self.assertEqual(critical_path(jobs), ["B"])
        self.assertEqual(critical_path([]), [])

    def test_render_markdown_has_gantt_tables_and_safe_labels(self) -> None:
        markdown = render_markdown(build_timing(RUN, JOBS))
        self.assertIn("```mermaid\ngantt\n  dateFormat X", markdown)
        # ':' would end the task name in Mermaid.
        self.assertIn("  Build - APK :", markdown)
        self.assertIn("  E2E :crit, ", markdown)
        self.assertNotIn("Skipped :", markdown)
        self.assertIn("Critical path (likely): Change check (8s) → Build: APK (6m 00s) → E2E (9m 00s)", markdown)
        self.assertIn("| Emulator tests | E2E | 8m 40s |", markdown)
        self.assertIn("| Checkout repository | 2 | 5s |", markdown)

    def test_reusable_workflow_prefixed_job_names(self) -> None:
        reusable_jobs = [
            _job(
                "Checks / Static Checks",
                "00:02",
                "00:50",
                steps=[_step("Run static checks", "00:05", "00:48")],
            ),
            _job(
                "Daemon / Build: Linux musl",
                "00:02",
                "02:00",
                steps=[_step("Build daemon", "00:10", "01:55")],
            ),
            _job(
                "Android Build / Build & Unit Tests",
                "00:02",
                "06:00",
                steps=[_step("Gradle build", "00:15", "05:50")],
            ),
            _job(
                "Android Emulator / Android Macrobenchmarks",
                "06:05",
                "14:05",
                steps=[_step("Run macrobenchmarks", "06:20", "14:00")],
            ),
            {
                **_job("Release / Publish APK", "14:05", "14:05"),
                "conclusion": "skipped",
            },
            {
                "name": "CI Timing Report",
                "status": "in_progress",
                "conclusion": None,
                "started_at": "2026-11-29T10:14:10Z",
            },
        ]
        timing = build_timing(RUN, reusable_jobs)
        self.assertEqual(
            timing["critical_path"],
            ["Android Build / Build & Unit Tests", "Android Emulator / Android Macrobenchmarks"],
        )
        markdown = render_markdown(timing)
        self.assertIn("  Checks / Static Checks :", markdown)
        self.assertIn("  Daemon / Build - Linux musl :", markdown)
        self.assertIn("  Android Emulator / Android Macrobenchmarks :", markdown)
        self.assertIn("| Android Emulator / Android Macrobenchmarks | success |", markdown)
        self.assertIn("| Run macrobenchmarks | Android Emulator / Android Macrobenchmarks | 7m 40s |", markdown)
        self.assertNotIn("Release / Publish APK :", markdown)
        self.assertNotIn("CI Timing Report :", markdown)

    # CI sets GITHUB_RUN_ATTEMPT etc. for the real run; the parser defaults must not see them.
    @mock.patch.dict("os.environ", {"GITHUB_RUN_ATTEMPT": "", "GITHUB_RUN_ID": "", "GITHUB_STEP_SUMMARY": ""})
    def test_main_writes_json_summary_and_step_summary(self) -> None:
        gh = FakeGh(RUN, JOBS)
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            step_summary = Path(tmp) / "summary.md"
            step_summary.write_text("existing\n", encoding="utf-8")
            code = main(
                ["--repo", "o/r", "--run-id", "42", "--output-dir", str(out), "--step-summary", str(step_summary)],
                run_cmd=gh,
            )
            self.assertEqual(code, 0)
            timing = json.loads((out / "timing.json").read_text(encoding="utf-8"))
            self.assertEqual(len(timing["jobs"]), len(JOBS))
            self.assertTrue((out / "summary.md").read_text(encoding="utf-8").startswith("## CI timing"))
            self.assertTrue(step_summary.read_text(encoding="utf-8").startswith("existing\n## CI timing"))
        # No --attempt: uses the run's latest attempt; jobs are paginated.
        self.assertEqual(gh.calls[1][:4], ["gh", "api", "--paginate", "--slurp"])
        self.assertTrue(gh.calls[1][-1].startswith("repos/o/r/actions/runs/42/attempts/2/jobs"))

    @mock.patch.dict("os.environ", {"GITHUB_RUN_ATTEMPT": "", "GITHUB_RUN_ID": "", "GITHUB_STEP_SUMMARY": ""})
    def test_main_reports_api_errors_and_missing_run_id(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            args = ["--repo", "o/r", "--output-dir", tmp, "--step-summary", ""]
            self.assertEqual(main([*args, "--run-id", "42"], run_cmd=FakeGh(RUN, JOBS, fail=True)), 1)
            self.assertEqual(main([*args, "--run-id", ""], run_cmd=FakeGh(RUN, JOBS)), 2)

    def test_cli_subcommand_runs(self) -> None:
        proc = subprocess.run(
            [sys.executable, "-m", "infra", "ci-timing", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertIn("--run-id", proc.stdout)

    @mock.patch.dict(
        "os.environ", {"GITHUB_RUN_ATTEMPT": "not-a-number", "GITHUB_RUN_ID": "", "GITHUB_STEP_SUMMARY": ""}
    )
    def test_invalid_run_attempt_env_does_not_crash_parser_and_returns_exit_2(self) -> None:
        stderr = io.StringIO()
        with redirect_stderr(stderr):
            code = main(["--repo", "o/r", "--run-id", "42"], run_cmd=FakeGh(RUN, JOBS))
        self.assertEqual(code, 2)
        self.assertIn("GITHUB_RUN_ATTEMPT", stderr.getvalue())

        proc = subprocess.run(
            [sys.executable, "-m", "infra", "ci-timing", "--help"],
            cwd=REPO_ROOT,
            env={**os.environ, "GITHUB_RUN_ATTEMPT": "not-a-number"},
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

    @mock.patch.dict("os.environ", {"GITHUB_RUN_ATTEMPT": "", "GITHUB_RUN_ID": "", "GITHUB_STEP_SUMMARY": ""})
    def test_main_creates_missing_parent_dir_for_step_summary(self) -> None:
        gh = FakeGh(RUN, JOBS)
        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "out"
            nested_summary = Path(tmp) / "nested" / "dir" / "summary.md"
            code = main(
                ["--repo", "o/r", "--run-id", "42", "--output-dir", str(out), "--step-summary", str(nested_summary)],
                run_cmd=gh,
            )
            self.assertEqual(code, 0)
            self.assertTrue(nested_summary.is_file())
            self.assertTrue(nested_summary.read_text(encoding="utf-8").startswith("## CI timing"))


if __name__ == "__main__":
    unittest.main()
