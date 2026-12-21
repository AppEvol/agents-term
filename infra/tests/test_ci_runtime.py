"""Unit tests for infra.reporting.ci_runtime and `python3 -m infra ci-runtime`."""

from __future__ import annotations

import contextlib
import io
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence
from unittest import mock

from infra import REPO_ROOT
from infra.reporting.ci_runtime import (
    BADGE_LABEL,
    COLOR_GRAY,
    COLOR_GREEN,
    COLOR_RED,
    COLOR_YELLOW,
    badge_color_for_seconds,
    build_runtime_report,
    classify_run_jobs,
    fetch_completed_runs,
    is_post_gate_job,
    main,
    render_runtime_badge,
    render_runtime_html,
    summarize_run,
)


def _ts(hour: int, minute: int, second: int = 0) -> str:
    return f"2026-12-08T{hour:02d}:{minute:02d}:{second:02d}Z"


def _make_run(
    run_id: int,
    *,
    run_number: int = 1000,
    event: str = "pull_request",
    branch: str = "feat/demo",
    conclusion: str = "success",
    status: str = "completed",
    title: str = "Test change",
    created_at: str = "2026-12-08T08:00:00Z",
    run_started_at: Optional[str] = None,
    updated_at: str = "2026-12-08T08:20:00Z",
) -> Dict[str, Any]:
    return {
        "id": run_id,
        "run_number": run_number,
        "run_attempt": 1,
        "name": "AgentsTerm CI",
        "display_title": title,
        "event": event,
        "head_branch": branch,
        "head_sha": f"sha{run_id:06d}",
        "status": status,
        "conclusion": conclusion,
        "html_url": f"https://github.com/AppEvol/agents-term/actions/runs/{run_id}",
        "created_at": created_at,
        "run_started_at": run_started_at or created_at,
        "updated_at": updated_at,
    }


def _make_job(
    name: str,
    started_at: str,
    completed_at: str,
    *,
    status: str = "completed",
    conclusion: str = "success",
) -> Dict[str, Any]:
    return {
        "id": hash(name) & 0xFFFF,
        "name": name,
        "status": status,
        "conclusion": conclusion,
        "started_at": started_at,
        "completed_at": completed_at,
    }


def _summary_entry(
    run_id: int,
    wall_seconds: float,
    *,
    run_kind: str = "code_ci",
    event: str = "pull_request",
    conclusion: str = "success",
    created_hour: int = 8,
    created_minute: int = 0,
    title: str = "Change",
    html_url: Optional[str] = None,
) -> Dict[str, Any]:
    ts = _ts(created_hour, created_minute)
    return {
        "id": run_id,
        "run_number": 1000 + run_id,
        "attempt": 1,
        "event": event,
        "branch": "main" if event == "push" else f"feat/{run_id}",
        "sha": f"abc{run_id:04d}",
        "conclusion": conclusion,
        "run_kind": run_kind,
        "display_title": title,
        "html_url": html_url
        if html_url is not None
        else f"https://github.com/AppEvol/agents-term/actions/runs/{run_id}",
        "created_at": ts,
        "started_at": ts,
        "completed_at": ts,
        "wall_seconds": wall_seconds,
        "wall_human": f"{int(wall_seconds // 60)}m {int(wall_seconds % 60):02d}s",
        "runner_seconds": wall_seconds * 2.0,
        "runner_human": f"{int((wall_seconds * 2) // 60)}m {int((wall_seconds * 2) % 60):02d}s",
        "queue_wait_seconds": 5.0,
        "ran_jobs_count": 10 if run_kind == "code_ci" else 5,
        "critical_path": ["Build APK & Unit Tests"] if run_kind == "code_ci" else ["Static Checks"],
    }


class FakeGhApi:
    def __init__(
        self,
        runs: Sequence[Mapping[str, Any]],
        jobs_by_run: Mapping[int, Sequence[Mapping[str, Any]]],
        *,
        fail_runs: bool = False,
        fail_job_ids: Sequence[int] = (),
    ) -> None:
        self.runs = [dict(r) for r in runs]
        self.jobs_by_run = {int(k): [dict(j) for j in v] for k, v in jobs_by_run.items()}
        self.fail_runs = fail_runs
        self.fail_job_ids = set(fail_job_ids)
        self.calls: List[List[str]] = []

    def __call__(self, cmd: Sequence[str]) -> subprocess.CompletedProcess:
        self.calls.append(list(cmd))
        path = cmd[-1]
        if "/workflows/" in path and "/runs" in path:
            if self.fail_runs:
                return subprocess.CompletedProcess(cmd, 1, "", "HTTP 503 Service Unavailable")
            return subprocess.CompletedProcess(cmd, 0, json.dumps({"workflow_runs": self.runs}), "")
        if "/jobs" in path:
            # repos/{repo}/actions/runs/{run_id}/jobs?per_page=100
            parts = path.split("/")
            run_id = int(parts[parts.index("runs") + 1])
            if run_id in self.fail_job_ids:
                return subprocess.CompletedProcess(cmd, 1, "", f"HTTP 500 for run {run_id}")
            jobs = self.jobs_by_run.get(run_id, [])
            return subprocess.CompletedProcess(
                cmd,
                0,
                json.dumps({"total_count": len(jobs), "jobs": jobs}),
                "",
            )
        return subprocess.CompletedProcess(cmd, 1, "", f"Unexpected gh api path: {path}")


class CiRuntimeTest(unittest.TestCase):
    def test_post_gate_exclusion_and_concurrency_queue_wait(self) -> None:
        # Simulate a push to main that waited 12 minutes in the concurrency queue,
        # ran CI for 13 minutes, then spent 6+ minutes in post-gate Pages/Release/Timing jobs.
        run = _make_run(
            48015,
            run_number=1072,
            event="push",
            branch="main",
            created_at=_ts(8, 0, 0),
            run_started_at=_ts(8, 0, 0),
            updated_at=_ts(8, 31, 20),
        )
        jobs = [
            _make_job("Daemon Change Check (reuse verified binaries when unchanged)", _ts(8, 12, 0), _ts(8, 12, 10)),
            _make_job("Static Checks (lint, formatting, import order, dead code)", _ts(8, 12, 0), _ts(8, 13, 0)),
            _make_job("Build APK & Unit Tests", _ts(8, 12, 12), _ts(8, 20, 12)),
            _make_job(
                "Android Release & Benchmarks / Release APK E2E (R8-Minified, Non-Debuggable)",
                _ts(8, 20, 15),
                _ts(8, 24, 30),
            ),
            _make_job("Allure 3 Test Report", _ts(8, 24, 32), _ts(8, 24, 50)),
            _make_job("All Required CI Checks", _ts(8, 24, 52), _ts(8, 25, 0)),
            _make_job("Rust VM Daemon", _ts(8, 12, 10), _ts(8, 12, 10), conclusion="skipped"),
            # Post-gate jobs that must NOT inflate wall clock or runner time:
            _make_job(
                "GitHub Pages / Publish (Allure 3, Benchmarks, Test ROI, Traces, Viewer)",
                _ts(8, 25, 5),
                _ts(8, 26, 30),
            ),
            _make_job("Release / Build Official Release APK", _ts(8, 25, 5), _ts(8, 30, 0)),
            _make_job("Release / Publish Verified APK & Rust VM Daemon Release", _ts(8, 30, 5), _ts(8, 31, 0)),
            _make_job("CI Timing Report (where the time went)", _ts(8, 31, 5), _ts(8, 31, 20)),
        ]

        summary = summarize_run(run, jobs)
        self.assertEqual(summary["wall_seconds"], 780.0)  # 08:12:00 -> 08:25:00 (13m 00s)
        self.assertEqual(summary["wall_human"], "13m 00s")
        self.assertEqual(summary["queue_wait_seconds"], 720.0)  # 12m concurrency wait excluded
        self.assertEqual(summary["ran_jobs_count"], 6)
        self.assertEqual(summary["runner_seconds"], 10 + 60 + 480 + 255 + 18 + 8)
        self.assertEqual(summary["run_kind"], "code_ci")
        self.assertEqual(
            summary["critical_path"],
            [
                "Daemon Change Check (reuse verified binaries when unchanged)",
                "Build APK & Unit Tests",
                "Android Release & Benchmarks / Release APK E2E (R8-Minified, Non-Debuggable)",
                "Allure 3 Test Report",
                "All Required CI Checks",
            ],
        )

    def test_post_gate_filter_keeps_release_apk_e2e_and_excludes_publish_jobs(self) -> None:
        self.assertTrue(is_post_gate_job("CI Timing Report (where the time went)"))
        self.assertTrue(is_post_gate_job("CI Timing Report"))
        self.assertTrue(is_post_gate_job("GitHub Pages"))
        self.assertTrue(is_post_gate_job("GitHub Pages / Publish (Allure 3, Benchmarks, Test ROI, Traces, Viewer)"))
        self.assertTrue(is_post_gate_job("Release"))
        self.assertTrue(is_post_gate_job("Release / Build Official Release APK"))
        self.assertTrue(is_post_gate_job("Release / Publish Verified APK & Rust VM Daemon Release"))

        self.assertFalse(is_post_gate_job("Release APK E2E (R8-Minified, Non-Debuggable)"))
        self.assertFalse(
            is_post_gate_job("Android Release & Benchmarks / Release APK E2E (R8-Minified, Non-Debuggable)")
        )
        self.assertFalse(is_post_gate_job("Build APK & Unit Tests"))

    def test_summarize_run_falls_back_gracefully_when_jobs_empty(self) -> None:
        run = _make_run(99, created_at=_ts(9, 0, 0), run_started_at=_ts(9, 0, 10), updated_at=_ts(9, 5, 10))
        summary = summarize_run(run, [])
        self.assertEqual(summary["wall_seconds"], 300.0)
        self.assertEqual(summary["wall_human"], "5m 00s")
        self.assertEqual(summary["ran_jobs_count"], 0)
        self.assertEqual(summary["runner_seconds"], 0.0)
        self.assertEqual(summary["run_kind"], "fast_path")
        self.assertEqual(summary["critical_path"], [])

    def test_classify_code_ci_vs_fast_path(self) -> None:
        fast_jobs = [
            "Daemon Change Check (reuse verified binaries when unchanged)",
            "Static Checks (lint, formatting, import order, dead code)",
            "Verification & Tooling / TLA+ Formal Verification (TLC)",
            "Verification & Tooling / Python Tooling & Viewer Tests",
            "Allure 3 Test Report",
            "All Required CI Checks",
        ]
        self.assertEqual(classify_run_jobs(fast_jobs), "fast_path")

        for code_job in (
            "Build APK & Unit Tests",
            "End-to-End Android Instrumented Tests",
            "Release APK E2E (R8-Minified, Non-Debuggable)",
            "Android Release & Benchmarks / Release APK E2E (R8-Minified, Non-Debuggable)",
            "Rust VM Daemon (format, clippy, tests, static musl binaries)",
            "Rust VM Daemon / Fuzzing (libFuzzer + ASan)",
            "Android Release & Benchmarks / Microbenchmarks",
            "Android Release & Benchmarks / Macrobenchmarks",
        ):
            self.assertEqual(classify_run_jobs([*fast_jobs, code_job]), "code_ci", msg=code_job)

    def test_classify_and_render_reuse_publish_runs(self) -> None:
        reuse_jobs = [
            "Daemon Change Check (reuse verified binaries when unchanged)",
            "Static Checks (lint, formatting, import order, dead code)",
            "Package Signed Debug APK",
            "Allure 3 Test Report",
            "All Required CI Checks",
        ]
        self.assertEqual(classify_run_jobs(reuse_jobs), "reuse_publish")
        self.assertEqual(classify_run_jobs([*reuse_jobs, "Build APK & Unit Tests"]), "code_ci")

        runs = [
            _summary_entry(3, 180.0, run_kind="reuse_publish", event="push", created_hour=10, title="Reuse push"),
            _summary_entry(2, 720.0, run_kind="code_ci", event="merge_group", created_hour=9, title="MQ run"),
            _summary_entry(1, 90.0, run_kind="fast_path", event="pull_request", created_hour=8, title="Docs PR"),
        ]
        report = build_runtime_report(runs, repo="AppEvol/agents-term", generated_at="2026-12-08T11:00:00Z")
        self.assertEqual(report["code_runs_count"], 1)
        self.assertEqual(report["fast_path_runs_count"], 1)
        self.assertEqual(report["reuse_publish_runs_count"], 1)
        self.assertEqual(report["avg_code_last_5_seconds"], 720.0)

        page = render_runtime_html(report)
        self.assertIn('<span class="badge b-mq">Reused MQ</span>', page)
        self.assertIn("1 code CI · 1 reused MQ · 1 fast-path in history", page)
        self.assertIn("Reused MQ · push", page)
        self.assertIn('fill="var(--fast-fill)"', page)

    def test_fetch_completed_runs_multi_workflow_404_dedupe_sort_and_all_fail(self) -> None:
        def fake_gh(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            path = cmd[-1]
            if "workflows/batch_submit_queue.yml/runs" in path:
                payload = {
                    "workflow_runs": [
                        _make_run(10, created_at=_ts(8, 0)),
                        _make_run(30, created_at=_ts(10, 0)),
                    ]
                }
                return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")
            if "workflows/main_release.yml/runs" in path:
                payload = {
                    "workflow_runs": [
                        _make_run(30, created_at=_ts(10, 0)),
                        _make_run(20, created_at=_ts(9, 0)),
                    ]
                }
                return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")
            if "workflows/ci.yml/runs" in path:
                return subprocess.CompletedProcess(list(cmd), 1, "", "gh: Not Found (HTTP 404)")
            return subprocess.CompletedProcess(list(cmd), 1, "", f"unexpected {path}")

        runs = fetch_completed_runs(
            "AppEvol/agents-term",
            workflows=("batch_submit_queue.yml", "main_release.yml", "ci.yml"),
            max_runs=2,
            run_cmd=fake_gh,
        )
        self.assertEqual([r["id"] for r in runs], [30, 20])

        with self.assertRaises(RuntimeError):
            fetch_completed_runs(
                "AppEvol/agents-term",
                workflows=("a.yml", "b.yml"),
                run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 1, "", "HTTP 404 Not Found"),
            )

    def test_rolling_average_uses_last_5_code_runs_and_computes_trend(self) -> None:
        # 10 code_ci runs (older 5 slower at 1800s, newer 5 faster at 720s) + 2 fast_path runs at 90s.
        runs = [
            _summary_entry(12, 90.0, run_kind="fast_path", created_hour=12),
            _summary_entry(11, 600.0, run_kind="code_ci", created_hour=11),
            _summary_entry(10, 720.0, run_kind="code_ci", created_hour=10),
            _summary_entry(9, 780.0, run_kind="code_ci", created_hour=9),
            _summary_entry(8, 90.0, run_kind="fast_path", created_hour=8),
            _summary_entry(7, 720.0, run_kind="code_ci", created_hour=7),
            _summary_entry(6, 780.0, run_kind="code_ci", created_hour=6),
            # Previous 5 code runs (all 1800s):
            _summary_entry(5, 1800.0, run_kind="code_ci", created_hour=5),
            _summary_entry(4, 1800.0, run_kind="code_ci", created_hour=4),
            _summary_entry(3, 1800.0, run_kind="code_ci", created_hour=3),
            _summary_entry(2, 1800.0, run_kind="code_ci", created_hour=2),
            _summary_entry(1, 1800.0, run_kind="code_ci", created_hour=1),
        ]
        report = build_runtime_report(runs, repo="AppEvol/agents-term", generated_at="2026-12-08T13:00:00Z")

        # Last 5 code runs: 600, 720, 780, 720, 780 -> avg 720.0s (12m 00s)
        self.assertEqual(report["schema_version"], 1)
        self.assertEqual(report["window_size"], 5)
        self.assertEqual(report["sample_count"], 5)
        self.assertEqual(report["sample_kind"], "code_ci")
        self.assertEqual(report["avg_last_5_seconds"], 720.0)
        self.assertEqual(report["avg_last_5_human"], "12m 00s")
        # Last 5 all runs: 90, 600, 720, 780, 90 -> avg 456.0s
        self.assertEqual(report["avg_all_last_5_seconds"], 456.0)
        self.assertEqual(report["min_seconds"], 600.0)
        self.assertEqual(report["max_seconds"], 1800.0)
        self.assertEqual(report["median_seconds"], 1290.0)
        self.assertEqual(report["trend"]["direction"], "faster")
        self.assertEqual(report["trend"]["previous_avg_seconds"], 1800.0)
        self.assertEqual(report["trend"]["delta_seconds"], -1080.0)
        self.assertEqual(report["trend"]["delta_pct"], -60.0)

    def test_rolling_average_falls_back_to_all_runs_when_fewer_than_5_code_runs(self) -> None:
        runs = [
            _summary_entry(6, 120.0, run_kind="fast_path", created_hour=6),
            _summary_entry(5, 900.0, run_kind="code_ci", created_hour=5),
            _summary_entry(4, 100.0, run_kind="fast_path", created_hour=4),
            _summary_entry(3, 800.0, run_kind="code_ci", created_hour=3),
            _summary_entry(2, 80.0, run_kind="fast_path", created_hour=2),
            _summary_entry(1, 500.0, run_kind="fast_path", created_hour=1),
        ]
        report = build_runtime_report(runs)
        self.assertEqual(report["sample_kind"], "all")
        self.assertEqual(report["sample_count"], 5)
        # (120 + 900 + 100 + 800 + 80) / 5 = 400.0
        self.assertEqual(report["avg_last_5_seconds"], 400.0)
        self.assertEqual(report["avg_last_5_human"], "6m 40s")

    def test_badge_thresholds_and_svg_output(self) -> None:
        self.assertEqual(badge_color_for_seconds(None), COLOR_GRAY)
        self.assertEqual(badge_color_for_seconds(0.0), COLOR_GREEN)
        self.assertEqual(badge_color_for_seconds(738.0), COLOR_GREEN)
        self.assertEqual(badge_color_for_seconds(900.0), COLOR_GREEN)
        self.assertEqual(badge_color_for_seconds(900.1), COLOR_YELLOW)
        self.assertEqual(badge_color_for_seconds(1500.0), COLOR_YELLOW)
        self.assertEqual(badge_color_for_seconds(1500.1), COLOR_RED)
        self.assertEqual(badge_color_for_seconds(2700.0), COLOR_RED)

        green_svg = render_runtime_badge({"avg_last_5_seconds": 738.0})
        self.assertIn(BADGE_LABEL, green_svg)
        self.assertIn("12m 18s", green_svg)
        self.assertIn(COLOR_GREEN, green_svg)

        yellow_svg = render_runtime_badge({"avg_last_5_seconds": 1200.0})
        self.assertIn("20m 00s", yellow_svg)
        self.assertIn(COLOR_YELLOW, yellow_svg)

        red_svg = render_runtime_badge({"avg_last_5_seconds": 1805.0})
        self.assertIn("30m 05s", red_svg)
        self.assertIn(COLOR_RED, red_svg)

        empty_svg = render_runtime_badge({"avg_last_5_seconds": None})
        self.assertIn("n/a", empty_svg)
        self.assertIn(COLOR_GRAY, empty_svg)

    def test_html_dashboard_contains_kpis_chart_nav_and_escapes_untrusted_input(self) -> None:
        runs = [
            _summary_entry(
                2,
                738.0,
                run_kind="code_ci",
                event="push",
                created_hour=9,
                title="<script>alert(1)</script> fix",
                html_url="javascript:alert(1)",
            ),
            _summary_entry(1, 110.0, run_kind="fast_path", event="pull_request", created_hour=8, title="Docs tweak"),
        ]
        report = build_runtime_report(runs, repo="AppEvol/agents-term", generated_at="2026-12-08T10:00:00Z")
        page = render_runtime_html(report)

        self.assertIn("Avg CI Time (Last 5 Code Runs)", page)
        self.assertIn("Latest Code CI Run", page)
        self.assertIn("Fastest / Slowest (Last 15)", page)
        self.assertIn("All-Runs Avg (incl. fast-path)", page)
        self.assertIn("15m target", page)
        self.assertIn("<svg viewBox=", page)
        for nav_href in (
            "href='./'",
            "href='./test-roi.html'",
            "href='./benchmarks.html'",
            "href='./macrobenchmarks.html'",
            "href='./flakiness.html'",
            "href='./traces/'",
        ):
            self.assertIn(nav_href, page)
        self.assertNotIn("<script>alert(1)</script>", page)
        self.assertIn("&lt;script&gt;alert(1)&lt;/script&gt;", page)
        self.assertNotIn('href="javascript:', page)

        empty_page = render_runtime_html(build_runtime_report([]))
        self.assertIn("No completed CI runs recorded yet.", empty_page)

    def test_fetch_completed_runs_excludes_cancelled_skipped_and_exclude_id(self) -> None:
        raw_runs = [
            _make_run(10, conclusion="success"),
            _make_run(9, conclusion="cancelled"),
            _make_run(8, conclusion="skipped"),
            _make_run(7, conclusion="failure"),
            _make_run(6, conclusion="success"),
        ]
        gh = FakeGhApi(raw_runs, {})
        got = fetch_completed_runs("AppEvol/agents-term", exclude_run_id="10", run_cmd=gh)
        self.assertEqual([r["id"] for r in got], [7, 6])
        self.assertEqual(
            gh.calls[0],
            ["gh", "api", "repos/AppEvol/agents-term/actions/workflows/ci.yml/runs?status=completed&per_page=30"],
        )

    @mock.patch.dict("os.environ", {"GITHUB_REPOSITORY": "", "CI_RUNTIME_PAGES_URL": ""})
    def test_main_writes_artifacts_and_copies_into_pages_dir(self) -> None:
        runs = [
            _make_run(105, run_number=105, event="push", branch="main", created_at=_ts(10, 0)),
            _make_run(104, run_number=104, event="merge_group", branch="mq", created_at=_ts(9, 0)),
            _make_run(103, run_number=103, event="pull_request", branch="docs", created_at=_ts(8, 0)),
        ]
        jobs = {
            105: [
                _make_job("Build APK & Unit Tests", _ts(10, 0, 10), _ts(10, 12, 10)),
                _make_job("GitHub Pages / Publish", _ts(10, 12, 15), _ts(10, 15, 0)),
            ],
            104: [_make_job("Rust VM Daemon (format, clippy, tests, static musl binaries)", _ts(9, 0), _ts(9, 10))],
            103: [_make_job("Static Checks (lint, formatting, import order, dead code)", _ts(8, 0), _ts(8, 1))],
        }
        gh = FakeGhApi(runs, jobs)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            out_dir = root / "ci-runtime-results"
            pages_dir = root / "pages-site"
            pages_dir.mkdir()
            (pages_dir / "index.html").write_text("<html>Allure</html>", encoding="utf-8")

            stdout_buf = io.StringIO()
            stderr_buf = io.StringIO()
            with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
                code = main(
                    [
                        "--repo",
                        "AppEvol/agents-term",
                        "--output-dir",
                        str(out_dir),
                        "--copy-into-pages-dir",
                        str(pages_dir),
                        "--exclude-run-id",
                        "9999",
                    ],
                    run_cmd=gh,
                )

            self.assertEqual(code, 0, msg=stderr_buf.getvalue())
            data = json.loads((out_dir / "ci-runtime.json").read_text(encoding="utf-8"))
            self.assertEqual(data["schema_version"], 1)
            self.assertEqual(len(data["runs"]), 3)
            self.assertEqual(data["runs"][0]["wall_seconds"], 720.0)  # excludes GitHub Pages job
            self.assertEqual(data["runs"][0]["run_kind"], "code_ci")
            self.assertEqual(data["runs"][2]["run_kind"], "fast_path")
            self.assertIn("batch_submit_queue.yml", data["workflow"])
            self.assertIn("main_release.yml", data["workflow"])
            self.assertIn("ci.yml", data["workflow"])
            self.assertTrue((out_dir / "ci-runtime.svg").is_file())
            self.assertTrue((out_dir / "ci-runtime.html").is_file())

            # --copy-into-pages-dir copied JSON/HTML to root and SVG to badges/
            self.assertEqual(
                (pages_dir / "ci-runtime.json").read_text(encoding="utf-8"),
                (out_dir / "ci-runtime.json").read_text(encoding="utf-8"),
            )
            self.assertEqual(
                (pages_dir / "ci-runtime.html").read_text(encoding="utf-8"),
                (out_dir / "ci-runtime.html").read_text(encoding="utf-8"),
            )
            self.assertEqual(
                (pages_dir / "badges" / "ci-runtime.svg").read_text(encoding="utf-8"),
                (out_dir / "ci-runtime.svg").read_text(encoding="utf-8"),
            )

    @mock.patch.dict("os.environ", {"GITHUB_REPOSITORY": "", "CI_RUNTIME_PAGES_URL": ""})
    def test_main_uses_pages_url_fallback_when_api_fails(self) -> None:
        previous_report = build_runtime_report(
            [_summary_entry(1, 750.0, run_kind="code_ci")],
            repo="AppEvol/agents-term",
            generated_at="2026-12-07T00:00:00Z",
        )
        gh = FakeGhApi([], {}, fail_runs=True)

        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp) / "out"
            stderr_buf = io.StringIO()
            with contextlib.redirect_stderr(stderr_buf):
                # Without --pages-url, API failure returns non-zero.
                self.assertEqual(
                    main(["--repo", "AppEvol/agents-term", "--output-dir", str(out_dir)], run_cmd=gh),
                    1,
                )

            fetched_urls: List[str] = []

            def fake_fetch(url: str) -> Optional[str]:
                fetched_urls.append(url)
                return json.dumps(previous_report)

            stdout_buf = io.StringIO()
            stderr_buf = io.StringIO()
            with contextlib.redirect_stdout(stdout_buf), contextlib.redirect_stderr(stderr_buf):
                code = main(
                    [
                        "--repo",
                        "AppEvol/agents-term",
                        "--output-dir",
                        str(out_dir),
                        "--pages-url",
                        "https://appevol.github.io/agents-term",
                    ],
                    run_cmd=gh,
                    fetch_text=fake_fetch,
                )

            self.assertEqual(code, 0)
            self.assertEqual(fetched_urls, ["https://appevol.github.io/agents-term/ci-runtime.json"])
            self.assertIn("preserving previous CI runtime report", stderr_buf.getvalue())
            preserved = json.loads((out_dir / "ci-runtime.json").read_text(encoding="utf-8"))
            self.assertEqual(preserved["avg_last_5_seconds"], 750.0)
            self.assertIn("12m 30s", (out_dir / "ci-runtime.svg").read_text(encoding="utf-8"))
            self.assertTrue((out_dir / "ci-runtime.html").is_file())

    def test_cli_subcommand_runs(self) -> None:
        proc = subprocess.run(
            [sys.executable, "-m", "infra", "ci-runtime", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertIn("--copy-into-pages-dir", proc.stdout)
        self.assertIn("--exclude-run-id", proc.stdout)


if __name__ == "__main__":
    unittest.main()
