"""Unit tests for CI test outcome extraction, bug-catch ROI ledger, HTML dashboard, and GitHub sync."""

from __future__ import annotations

import io
import json
import shutil
import subprocess
import tarfile
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path
from typing import Any, Dict, List, Sequence

from infra.reporting.allure_model import build_result, write_result
from infra.reporting.ci_report import run_ci_report
from infra.reporting.merger import merge_results
from infra.reporting.outcomes import (
    OUTCOMES_FILENAME,
    extract_run_outcomes,
    parse_pr_number,
    write_run_outcomes,
)
from infra.reporting.sync_test_roi import (
    BADGE_FILENAME,
    EVENTS_JSONL_FILENAME,
    HTML_FILENAME,
    REPORT_FILENAME,
    STATE_FILENAME,
    overlay_roi_into_pages_bundle,
)
from infra.reporting.sync_test_roi import (
    main as sync_main,
)
from infra.reporting.test_roi import (
    build_roi_report,
    empty_state,
    format_catch_events_jsonl,
    ingest_outcomes,
    normalize_state,
)
from infra.reporting.test_roi_page import render_test_roi_html
from infra.retry import record_attempt


def _make_outcomes(
    *,
    run_id: int,
    run_attempt: int = 1,
    recorded_at: str = "2026-12-02T10:00:00Z",
    event: str = "pull_request",
    pr_number: int | None = 350,
    branch: str = "feat/demo",
    head_sha: str = "aaa1111",
    merge_sha: str = "",
    tests: Sequence[List[Any]] = (),
    failures: Sequence[Dict[str, Any]] = (),
    suites: Dict[str, Dict[str, int]] | None = None,
) -> Dict[str, Any]:
    computed_suites: Dict[str, Dict[str, int]] = {}
    if suites is not None:
        computed_suites = suites
    else:
        for hid, suite, _name, code, dur in tests:
            del hid
            bucket = computed_suites.setdefault(
                suite,
                {
                    "executed": 0,
                    "passed": 0,
                    "failed": 0,
                    "broken": 0,
                    "recovered": 0,
                    "skipped": 0,
                    "duration_ms": 0,
                    "retry_count": 0,
                },
            )
            if code != "s":
                bucket["executed"] += 1
            if code == "p":
                bucket["passed"] += 1
            elif code == "r":
                bucket["passed"] += 1
                bucket["recovered"] += 1
            elif code == "f":
                bucket["failed"] += 1
            elif code == "b":
                bucket["broken"] += 1
            elif code == "s":
                bucket["skipped"] += 1
            bucket["duration_ms"] += int(dur)
    return {
        "schema_version": 1,
        "run_id": run_id,
        "run_attempt": run_attempt,
        "run_number": run_id,
        "recorded_at": recorded_at,
        "event": event,
        "pr_number": pr_number,
        "ref": "refs/heads/main" if event == "push" and branch == "main" else "",
        "branch": branch,
        "head_sha": head_sha,
        "base_sha": "base000",
        "merge_sha": merge_sha or head_sha,
        "run_url": f"https://github.com/AppEvol/agents-term/actions/runs/{run_id}",
        "suites": computed_suites,
        "failures": list(failures),
        "recovered": [],
        "tests": [list(t) for t in tests],
    }


def _zip_bytes(entries: Dict[str, bytes]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return buf.getvalue()


class OutcomesExtractionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-outcomes-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def test_parse_pr_number_handles_env_pull_ref_and_merge_queue(self) -> None:
        self.assertEqual(parse_pr_number("342"), 342)
        self.assertEqual(parse_pr_number("", ref="refs/pull/99/merge"), 99)
        self.assertEqual(
            parse_pr_number("", ref_name="gh-readonly-queue/main/pr-345-5b70094042775b3c"),
            345,
        )
        self.assertIsNone(parse_pr_number("", ref_name="main", ref="refs/heads/main"))

    def test_extract_run_outcomes_separates_unresolved_failures_from_retry_recoveries(self) -> None:
        raw_dir = self.tmp / "raw"
        merged_dir = self.tmp / "merged"
        labels = [{"name": "parentSuite", "value": "Android Unit Tests"}, {"name": "suite", "value": "SyncTest"}]

        # Passed test
        write_result(
            raw_dir,
            build_result(
                name="passesCleanly",
                full_name="SyncTest#passesCleanly",
                status="passed",
                start_ms=1000,
                stop_ms=1250,
                labels=list(labels),
            ),
        )
        # Unresolved failure
        write_result(
            raw_dir,
            build_result(
                name="catchesBug",
                full_name="SyncTest#catchesBug",
                status="failed",
                start_ms=2000,
                stop_ms=2600,
                labels=list(labels),
                status_details={"message": "AssertionError: expected 3 but was 2\nmore trace"},
            ),
        )
        # Flaky test that recovers after 2 isolated passes
        write_result(
            raw_dir,
            build_result(
                name="flakyCase",
                full_name="SyncTest#flakyCase",
                status="failed",
                start_ms=3000,
                stop_ms=3400,
                labels=list(labels),
            ),
        )
        for attempt in (1, 2):
            retry_payload = build_result(
                name="flakyCase",
                full_name="SyncTest#flakyCase",
                status="passed",
                start_ms=4000 + attempt * 1000,
                stop_ms=4300 + attempt * 1000,
                labels=list(labels),
            )
            record_attempt(retry_payload, attempt)
            write_result(raw_dir, retry_payload)

        merge_results(input_dirs=[raw_dir], output_dir=merged_dir)
        out = extract_run_outcomes(
            merged_dir,
            run_id=1234,
            run_attempt=1,
            event="pull_request",
            pr_number=350,
            head_ref="feat/sync-fix",
            head_sha="deadbeef",
            recorded_at="2026-12-02T12:00:00Z",
        )

        self.assertEqual(out["pr_number"], 350)
        self.assertEqual(out["branch"], "feat/sync-fix")
        self.assertEqual(len(out["tests"]), 3)
        self.assertEqual(len(out["failures"]), 1)
        self.assertEqual(out["failures"][0]["full_name"], "SyncTest#catchesBug")
        self.assertEqual(out["failures"][0]["message"], "AssertionError: expected 3 but was 2")
        self.assertEqual(len(out["recovered"]), 1)
        self.assertEqual(out["recovered"][0]["full_name"], "SyncTest#flakyCase")
        self.assertEqual(out["suites"]["Android Unit Tests"]["executed"], 3)
        self.assertEqual(out["suites"]["Android Unit Tests"]["failed"], 1)
        self.assertEqual(out["suites"]["Android Unit Tests"]["recovered"], 1)

    def test_extract_run_outcomes_reused_from_run_id(self) -> None:
        raw_dir = self.tmp / "reused"
        write_result(
            raw_dir,
            build_result(
                name="ok",
                full_name="Suite#ok",
                status="passed",
                start_ms=100,
                stop_ms=200,
                labels=[{"name": "parentSuite", "value": "Android Unit Tests"}],
            ),
        )
        default_out = extract_run_outcomes(raw_dir, run_id=10)
        self.assertNotIn("reused_from_run_id", default_out)

        reused_out = extract_run_outcomes(raw_dir, run_id=11, reused_from_run_id=999)
        self.assertEqual(reused_out["reused_from_run_id"], 999)

        from_env = write_run_outcomes(
            raw_dir,
            self.tmp / "env-reused" / OUTCOMES_FILENAME,
            {"GITHUB_RUN_ID": "12", "GITHUB_EVENT_NAME": "push", "REUSED_FROM_RUN_ID": "12345"},
        )
        self.assertEqual(from_env["reused_from_run_id"], 12345)

        for invalid in ("", "abc", "0", "-5"):
            out = write_run_outcomes(
                raw_dir,
                self.tmp / f"env-invalid-{invalid or 'empty'}" / OUTCOMES_FILENAME,
                {"GITHUB_RUN_ID": "13", "GITHUB_EVENT_NAME": "push", "REUSED_FROM_RUN_ID": invalid},
            )
            self.assertNotIn("reused_from_run_id", out, msg=f"invalid={invalid!r}")

    def test_ci_report_writes_outcomes_when_configured(self) -> None:
        raw_dir = self.tmp / "raw"
        write_result(
            raw_dir,
            build_result(
                name="ok",
                full_name="Suite#ok",
                status="passed",
                start_ms=100,
                stop_ms=200,
                labels=[{"name": "parentSuite", "value": "Rust VM Daemon"}],
            ),
        )
        stub_report = self.tmp / "stub-report.sh"
        stub_report.write_text(
            "#!/usr/bin/env bash\n"
            "set -euo pipefail\n"
            'out=""\n'
            "while [ $# -gt 0 ]; do\n"
            '  if [ "$1" = "--output" ]; then out="$2"; shift 2; else shift; fi\n'
            "done\n"
            'mkdir -p "$out"\n'
            'printf "<html>ok</html>\\n" > "$out/index.html"\n',
            encoding="utf-8",
        )
        stub_report.chmod(0o755)
        outcomes_dir = self.tmp / "outcomes"
        code = run_ci_report(
            env={
                "ALLURE_RAW_DIR": str(raw_dir),
                "ALLURE_MERGED_DIR": str(self.tmp / "merged"),
                "ALLURE_REPORT_DIR": str(self.tmp / "report"),
                "ALLURE_REPORT_SCRIPT": str(stub_report),
                "TEST_OUTCOMES_DIR": str(outcomes_dir),
                "GITHUB_RUN_ID": "777",
                "GITHUB_RUN_ATTEMPT": "2",
                "GITHUB_EVENT_NAME": "pull_request",
                "PR_NUMBER": "41",
                "GITHUB_HEAD_REF": "fix/foo",
                "HEAD_COMMIT_SHA": "abc1234",
                "GITHUB_SHA": "merge999",
            },
            repo_root=self.tmp,
        )
        self.assertEqual(code, 0)
        outcomes_file = outcomes_dir / OUTCOMES_FILENAME
        self.assertTrue(outcomes_file.is_file())
        parsed = json.loads(outcomes_file.read_text(encoding="utf-8"))
        self.assertEqual(parsed["run_id"], 777)
        self.assertEqual(parsed["run_attempt"], 2)
        self.assertEqual(parsed["pr_number"], 41)
        self.assertEqual(parsed["head_sha"], "abc1234")
        self.assertEqual(parsed["merge_sha"], "merge999")


class TestRoiStateMachineTest(unittest.TestCase):
    def test_classifies_pr_catch_regression_vs_new_test_rerun_flake_merge_queue_and_outage(self) -> None:
        state = empty_state()

        # 1. Seed main inventory with existing test T_REG and T_FLAKY and T_SLOW.
        main_run = _make_outcomes(
            run_id=100,
            recorded_at="2026-12-01T10:00:00Z",
            event="push",
            pr_number=None,
            branch="main",
            head_sha="main001",
            tests=[
                ["t_reg", "Android Unit Tests", "SyncTest#reconcilesGap", "p", 500],
                ["t_flaky", "Android Instrumented E2E", "ChatE2E#scrolls", "p", 12000],
                ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000],
            ],
        )

        # 2. PR #350 commit C1: existing T_REG fails AND brand-new T_NEW fails AND T_FLAKY fails.
        pr_fail_1 = _make_outcomes(
            run_id=101,
            recorded_at="2026-12-01T11:00:00Z",
            event="pull_request",
            pr_number=350,
            head_sha="c111111",
            tests=[
                ["t_reg", "Android Unit Tests", "SyncTest#reconcilesGap", "f", 600],
                ["t_new", "Android Unit Tests", "SyncTest#newFeature", "f", 400],
                ["t_flaky", "Android Instrumented E2E", "ChatE2E#scrolls", "f", 15000],
                ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000],
            ],
            failures=[
                {
                    "history_id": "t_reg",
                    "full_name": "SyncTest#reconcilesGap",
                    "name": "reconcilesGap",
                    "suite": "Android Unit Tests",
                    "sub_suite": "SyncTest",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 600,
                    "message": "expected 2 != 1",
                },
                {
                    "history_id": "t_new",
                    "full_name": "SyncTest#newFeature",
                    "name": "newFeature",
                    "suite": "Android Unit Tests",
                    "sub_suite": "SyncTest",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 400,
                    "message": "NPE in new code",
                },
                {
                    "history_id": "t_flaky",
                    "full_name": "ChatE2E#scrolls",
                    "name": "scrolls",
                    "suite": "Android Instrumented E2E",
                    "sub_suite": "ChatE2E",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 15000,
                    "message": "timeout waiting for idle",
                },
            ],
        )

        # 3. PR #350 SAME commit C1 rerun (attempt 2): T_FLAKY passes -> rerun_flake! T_REG still fails -> deduped!
        pr_rerun_same_sha = _make_outcomes(
            run_id=101,
            run_attempt=2,
            recorded_at="2026-12-01T11:20:00Z",
            event="pull_request",
            pr_number=350,
            head_sha="c111111",
            tests=[
                ["t_reg", "Android Unit Tests", "SyncTest#reconcilesGap", "f", 600],
                ["t_new", "Android Unit Tests", "SyncTest#newFeature", "f", 400],
                ["t_flaky", "Android Instrumented E2E", "ChatE2E#scrolls", "p", 12000],
                ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000],
            ],
            failures=[
                {
                    "history_id": "t_reg",
                    "full_name": "SyncTest#reconcilesGap",
                    "name": "reconcilesGap",
                    "suite": "Android Unit Tests",
                    "sub_suite": "SyncTest",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 600,
                    "message": "still broken",
                },
                {
                    "history_id": "t_new",
                    "full_name": "SyncTest#newFeature",
                    "name": "newFeature",
                    "suite": "Android Unit Tests",
                    "sub_suite": "SyncTest",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 400,
                    "message": "still broken",
                },
            ],
        )

        # 4. PR #350 NEW commit C2: T_REG and T_NEW now pass -> confirmed_pr_catch (1 regression, 1 new_test)!
        pr_fixed = _make_outcomes(
            run_id=102,
            recorded_at="2026-12-01T12:00:00Z",
            event="pull_request",
            pr_number=350,
            head_sha="c222222",
            tests=[
                ["t_reg", "Android Unit Tests", "SyncTest#reconcilesGap", "p", 500],
                ["t_new", "Android Unit Tests", "SyncTest#newFeature", "p", 400],
                ["t_flaky", "Android Instrumented E2E", "ChatE2E#scrolls", "r", 12000],
                ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000],
            ],
        )

        # 5. Merge queue run for PR #350: T_REG catches an integration bug in merge_group!
        mq_fail = _make_outcomes(
            run_id=103,
            recorded_at="2026-12-01T13:00:00Z",
            event="merge_group",
            pr_number=350,
            branch="gh-readonly-queue/main/pr-350-main001",
            head_sha="mq11111",
            merge_sha="mq11111",
            tests=[
                ["t_reg", "Android Unit Tests", "SyncTest#reconcilesGap", "f", 550],
                ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000],
            ],
            failures=[
                {
                    "history_id": "t_reg",
                    "full_name": "SyncTest#reconcilesGap",
                    "name": "reconcilesGap",
                    "suite": "Android Unit Tests",
                    "sub_suite": "SyncTest",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 550,
                    "message": "merge conflict regression",
                }
            ],
        )

        # 6. PR #351 suffers an emulator outage (5 of 5 tests fail in Android Instrumented E2E -> infra_outage!)
        outage_tests = [[f"e2e_{i}", "Android Instrumented E2E", f"E2E#case{i}", "b", 1000] for i in range(5)]
        outage_failures = [
            {
                "history_id": f"e2e_{i}",
                "full_name": f"E2E#case{i}",
                "name": f"case{i}",
                "suite": "Android Instrumented E2E",
                "sub_suite": "E2E",
                "status": "broken",
                "retry_count": 5,
                "duration_ms": 1000,
                "message": "adb offline",
            }
            for i in range(5)
        ]
        pr_outage = _make_outcomes(
            run_id=104,
            recorded_at="2026-12-01T14:00:00Z",
            event="pull_request",
            pr_number=351,
            head_sha="d111111",
            tests=[*outage_tests, ["t_slow", "Linux VM E2E", "VmE2E#coldBoot", "p", 10000]],
            failures=outage_failures,
        )

        # 7. PR #352 has an unconfirmed failure (never fixed yet).
        pr_unconfirmed = _make_outcomes(
            run_id=105,
            recorded_at="2026-12-01T15:00:00Z",
            event="pull_request",
            pr_number=352,
            head_sha="e111111",
            tests=[["t_open", "Rust VM Daemon", "daemon::open_bug", "f", 300]],
            failures=[
                {
                    "history_id": "t_open",
                    "full_name": "daemon::open_bug",
                    "name": "open_bug",
                    "suite": "Rust VM Daemon",
                    "sub_suite": "daemon",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 300,
                    "message": "panicked",
                }
            ],
        )

        # Ingest out-of-order to verify chronological sorting, then re-ingest to verify idempotency.
        added = ingest_outcomes(
            state,
            [pr_unconfirmed, pr_outage, mq_fail, pr_fixed, pr_rerun_same_sha, pr_fail_1, main_run],
        )
        self.assertEqual(added, 7)
        self.assertEqual(ingest_outcomes(state, [main_run, pr_fail_1]), 0)

        # Round-trip normalize_state
        state = normalize_state(json.loads(json.dumps(state)))
        report = build_roi_report(state, updated_at="2026-12-02T00:00:00Z")
        summary = report["summary"]

        self.assertEqual(summary["runs_analyzed"], 7)
        self.assertEqual(summary["pr_runs"], 5)
        self.assertEqual(summary["merge_group_runs"], 1)
        self.assertEqual(summary["main_runs"], 1)
        self.assertEqual(summary["confirmed_pr_catches"], 2)  # T_REG + T_NEW
        self.assertEqual(summary["merge_queue_catches"], 1)  # T_REG in merge_group
        self.assertEqual(summary["total_bug_catches"], 3)
        self.assertEqual(summary["regression_catches"], 2)  # T_REG (PR) + T_REG (MQ)
        self.assertEqual(summary["new_test_catches"], 1)  # T_NEW (PR)
        self.assertEqual(summary["rerun_flakes"], 1)  # T_FLAKY passed on same SHA
        self.assertEqual(summary["unconfirmed_pr_failures"], 1)  # T_OPEN
        self.assertEqual(summary["infra_outage_events"], 1)  # PR #351 emulator crash

        # Verify T_REG deduplicated its 2 failing PR runs into 1 confirmed PR catch + 1 MQ catch.
        top = {row["history_id"]: row for row in report["top_catchers"]}
        self.assertEqual(top["t_reg"]["confirmed_pr_catches"], 1)
        self.assertEqual(top["t_reg"]["merge_queue_catches"], 1)
        self.assertEqual(top["t_reg"]["total_bug_catches"], 2)
        self.assertEqual(top["t_new"]["new_test_catches"], 1)

        # Verify T_SLOW appears in zero-catch watchlist (6 executions, 60s total, 0 catches).
        watch_ids = [row["history_id"] for row in report["low_roi_watchlist"]]
        self.assertIn("t_slow", watch_ids)

        # Verify JSONL serialization & HTML rendering.
        jsonl_lines = format_catch_events_jsonl(state).splitlines()
        self.assertEqual(len(jsonl_lines), 5)  # T_REG PR, T_NEW PR, T_FLAKY rerun_flake, T_REG MQ, T_OPEN
        html_doc = render_test_roi_html(report, repo_url="https://github.com/AppEvol/agents-term")
        self.assertIn("CI Test ROI", html_doc)
        self.assertIn("SyncTest#reconcilesGap", html_doc)
        self.assertIn("PR #350", html_doc)
        self.assertIn("Merge queue", html_doc)
        self.assertIn("Filtered Suite Outages", html_doc)

    def test_reused_main_run_marks_tests_on_main_without_double_counting(self) -> None:
        state = empty_state()
        mq_pass = _make_outcomes(
            run_id=500,
            recorded_at="2026-12-01T10:00:00Z",
            event="merge_group",
            pr_number=410,
            head_sha="mq410",
            tests=[["t_new_on_main", "Android Unit Tests", "Feat#works", "p", 400]],
        )
        reused_main = _make_outcomes(
            run_id=501,
            recorded_at="2026-12-01T10:10:00Z",
            event="push",
            pr_number=None,
            branch="main",
            head_sha="main410",
            tests=[
                ["t_new_on_main", "Android Unit Tests", "Feat#works", "p", 400],
                ["t_other_main", "Rust VM Daemon", "daemon::other", "f", 900],
            ],
            failures=[
                {
                    "history_id": "t_other_main",
                    "full_name": "daemon::other",
                    "name": "other",
                    "suite": "Rust VM Daemon",
                    "sub_suite": "daemon",
                    "status": "failed",
                    "retry_count": 1,
                    "duration_ms": 900,
                    "message": "should not be counted",
                }
            ],
        )
        reused_main["reused_from_run_id"] = 500

        # Also verify a reused non-main run skips stats/incidents and does not populate main_tests.
        reused_other = _make_outcomes(
            run_id=502,
            recorded_at="2026-12-01T10:15:00Z",
            event="pull_request",
            pr_number=411,
            head_sha="pr411",
            tests=[["t_pr_only", "Android Unit Tests", "Other#case", "f", 300]],
            failures=[
                {
                    "history_id": "t_pr_only",
                    "full_name": "Other#case",
                    "name": "case",
                    "suite": "Android Unit Tests",
                    "sub_suite": "Other",
                    "status": "failed",
                    "retry_count": 0,
                    "duration_ms": 300,
                    "message": "ignored",
                }
            ],
        )
        reused_other["reused_from_run_id"] = 499

        # Subsequent PR breaks t_new_on_main and fixes it -> should count as a regression catch!
        pr_fail = _make_outcomes(
            run_id=503,
            recorded_at="2026-12-01T11:00:00Z",
            event="pull_request",
            pr_number=412,
            head_sha="bad412",
            tests=[["t_new_on_main", "Android Unit Tests", "Feat#works", "f", 500]],
            failures=[
                {
                    "history_id": "t_new_on_main",
                    "full_name": "Feat#works",
                    "name": "works",
                    "suite": "Android Unit Tests",
                    "sub_suite": "Feat",
                    "status": "failed",
                    "retry_count": 0,
                    "duration_ms": 500,
                    "message": "regression",
                }
            ],
        )
        pr_fix = _make_outcomes(
            run_id=504,
            recorded_at="2026-12-01T12:00:00Z",
            event="pull_request",
            pr_number=412,
            head_sha="fix412",
            tests=[["t_new_on_main", "Android Unit Tests", "Feat#works", "p", 400]],
        )

        self.assertEqual(ingest_outcomes(state, [mq_pass, reused_main, reused_other, pr_fail, pr_fix]), 5)
        self.assertIn("501:1", state["ingested_runs"])
        self.assertEqual(state["run_counts"]["main"], 1)
        self.assertEqual(state["run_counts"]["total"], 5)
        self.assertIn("t_new_on_main", state["main_tests"])
        self.assertIn("t_other_main", state["main_tests"])
        self.assertNotIn("t_pr_only", state["main_tests"])
        self.assertTrue(state["test_stats"]["t_new_on_main"]["on_main"])
        # Reused runs must NOT increment suite_stats or test_stats execution/duration counters.
        self.assertEqual(state["suite_stats"]["Android Unit Tests"]["runs"], 3)
        self.assertEqual(state["suite_stats"]["Android Unit Tests"]["executions"], 3)
        self.assertEqual(state["suite_stats"]["Android Unit Tests"]["total_duration_ms"], 1300)
        self.assertNotIn("Rust VM Daemon", state["suite_stats"])
        self.assertEqual(state["test_stats"]["t_new_on_main"]["executions"], 3)
        self.assertEqual(state["test_stats"]["t_new_on_main"]["total_duration_ms"], 1300)
        self.assertNotIn("t_other_main", state["test_stats"])

        report = build_roi_report(state)
        self.assertEqual(report["summary"]["confirmed_pr_catches"], 1)
        self.assertEqual(report["summary"]["regression_catches"], 1)
        self.assertEqual(report["summary"]["new_test_catches"], 0)
        self.assertEqual(report["summary"]["unconfirmed_pr_failures"], 0)

    def test_merge_group_same_sha_rerun_downgrades_to_rerun_flake(self) -> None:
        state = empty_state()
        mq_1 = _make_outcomes(
            run_id=200,
            run_attempt=1,
            recorded_at="2026-12-01T10:00:00Z",
            event="merge_group",
            pr_number=360,
            head_sha="mqsame",
            merge_sha="mqsame",
            tests=[["t1", "Android Unit Tests", "A#b", "f", 100]],
            failures=[
                {
                    "history_id": "t1",
                    "full_name": "A#b",
                    "name": "b",
                    "suite": "Android Unit Tests",
                    "sub_suite": "A",
                    "status": "failed",
                    "retry_count": 5,
                    "duration_ms": 100,
                    "message": "transient",
                }
            ],
        )
        mq_2 = _make_outcomes(
            run_id=200,
            run_attempt=2,
            recorded_at="2026-12-01T10:15:00Z",
            event="merge_group",
            pr_number=360,
            head_sha="mqsame",
            merge_sha="mqsame",
            tests=[["t1", "Android Unit Tests", "A#b", "p", 100]],
        )
        ingest_outcomes(state, [mq_1, mq_2])
        report = build_roi_report(state)
        self.assertEqual(report["summary"]["merge_queue_catches"], 0)
        self.assertEqual(report["summary"]["rerun_flakes"], 1)

    def test_pr_rerun_on_second_failing_commit_downgrades_to_rerun_flake(self) -> None:
        state = empty_state()
        fail_def = [
            {
                "history_id": "t1",
                "full_name": "A#b",
                "name": "b",
                "suite": "Android Unit Tests",
                "sub_suite": "A",
                "status": "failed",
                "retry_count": 5,
                "duration_ms": 100,
                "message": "transient",
            }
        ]
        pr_a_fail = _make_outcomes(
            run_id=210,
            recorded_at="2026-12-01T10:00:00Z",
            event="pull_request",
            pr_number=361,
            head_sha="sha_a",
            tests=[["t1", "Android Unit Tests", "A#b", "f", 100]],
            failures=fail_def,
        )
        pr_b_fail = _make_outcomes(
            run_id=211,
            recorded_at="2026-12-01T10:10:00Z",
            event="pull_request",
            pr_number=361,
            head_sha="sha_b",
            tests=[["t1", "Android Unit Tests", "A#b", "f", 100]],
            failures=fail_def,
        )
        pr_b_rerun_pass = _make_outcomes(
            run_id=211,
            run_attempt=2,
            recorded_at="2026-12-01T10:20:00Z",
            event="pull_request",
            pr_number=361,
            head_sha="sha_b",
            tests=[["t1", "Android Unit Tests", "A#b", "p", 100]],
        )
        ingest_outcomes(state, [pr_a_fail, pr_b_fail, pr_b_rerun_pass])
        report = build_roi_report(state)
        self.assertEqual(report["summary"]["confirmed_pr_catches"], 0)
        self.assertEqual(report["summary"]["rerun_flakes"], 1)

    def test_merge_group_rerun_on_second_failing_merge_sha_downgrades_to_rerun_flake(self) -> None:
        state = empty_state()
        fail_def = [
            {
                "history_id": "t1",
                "full_name": "A#b",
                "name": "b",
                "suite": "Android Unit Tests",
                "sub_suite": "A",
                "status": "failed",
                "retry_count": 5,
                "duration_ms": 100,
                "message": "transient",
            }
        ]
        mq_1 = _make_outcomes(
            run_id=220,
            recorded_at="2026-12-01T11:00:00Z",
            event="merge_group",
            pr_number=362,
            head_sha="head_1",
            merge_sha="merge_1",
            tests=[["t1", "Android Unit Tests", "A#b", "f", 100]],
            failures=fail_def,
        )
        mq_2 = _make_outcomes(
            run_id=221,
            recorded_at="2026-12-01T11:10:00Z",
            event="merge_group",
            pr_number=362,
            head_sha="head_2",
            merge_sha="merge_2",
            tests=[["t1", "Android Unit Tests", "A#b", "f", 100]],
            failures=fail_def,
        )
        mq_2_rerun_pass = _make_outcomes(
            run_id=221,
            run_attempt=2,
            recorded_at="2026-12-01T11:20:00Z",
            event="merge_group",
            pr_number=362,
            head_sha="head_2_other",
            merge_sha="merge_2",
            tests=[["t1", "Android Unit Tests", "A#b", "p", 100]],
        )
        ingest_outcomes(state, [mq_1, mq_2, mq_2_rerun_pass])
        report = build_roi_report(state)
        self.assertEqual(report["summary"]["merge_queue_catches"], 0)
        self.assertEqual(report["summary"]["rerun_flakes"], 1)
        self.assertEqual(state["catch_events"][0]["last_failing_sha"], "merge_2")


class SyncTestRoiCliTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-roi-sync-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def test_sync_fetches_outcomes_backfills_allure_and_overlays_pages_bundle(self) -> None:
        # Build a test-outcomes zip for run 302 (PR fix commit) and an allure-results zip for run 301 (older PR fail).
        outcomes_302 = _make_outcomes(
            run_id=302,
            recorded_at="2026-12-02T02:00:00Z",
            event="pull_request",
            pr_number=400,
            head_sha="fix2222",
            tests=[["hid_x", "Rust VM Daemon", "daemon::sync_test", "p", 150]],
        )
        zip_302 = _zip_bytes({OUTCOMES_FILENAME: json.dumps(outcomes_302).encode("utf-8")})

        # Build an Allure result file for run 301 (backfill path) with matching historyId.
        allure_result = {
            "uuid": "u-301",
            "name": "sync_test",
            "fullName": "daemon::sync_test",
            "historyId": "hid_x",
            "testCaseId": "hid_x",
            "status": "failed",
            "stage": "finished",
            "start": 1000,
            "stop": 1300,
            "labels": [{"name": "parentSuite", "value": "Rust VM Daemon"}, {"name": "suite", "value": "daemon"}],
            "statusDetails": {"message": "assertion failed: sync mismatch"},
        }
        zip_301_allure = _zip_bytes({"u-301-result.json": json.dumps(allure_result).encode("utf-8")})

        # Build a fake github-pages artifact zip containing artifact.tar with index.html.
        tar_buf = io.BytesIO()
        with tarfile.open(fileobj=tar_buf, mode="w") as tf:
            idx = b"<html>Allure Root</html>"
            info = tarfile.TarInfo(name="index.html")
            info.size = len(idx)
            tf.addfile(info, io.BytesIO(idx))
        zip_pages = _zip_bytes({"artifact.tar": tar_buf.getvalue()})

        def fake_run_text(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            path = cmd[-1]
            if "workflows/batch_submit_queue.yml/runs" in path or "workflows/main_release.yml/runs" in path:
                return subprocess.CompletedProcess(list(cmd), 1, "", "gh: Not Found (HTTP 404)")
            if "workflows/ci.yml/runs" in path:
                payload = {
                    "workflow_runs": [
                        {
                            "id": 302,
                            "run_attempt": 1,
                            "run_number": 802,
                            "event": "pull_request",
                            "conclusion": "success",
                            "head_branch": "fix/sync",
                            "head_sha": "fix2222",
                            "pull_requests": [{"number": 400}],
                            "html_url": "https://github.com/AppEvol/agents-term/actions/runs/302",
                            "created_at": "2026-12-02T02:00:00Z",
                        },
                        {
                            "id": 301,
                            "run_attempt": 1,
                            "run_number": 801,
                            "event": "pull_request",
                            "conclusion": "failure",
                            "head_branch": "fix/sync",
                            "head_sha": "bad1111",
                            "pull_requests": [{"number": 400}],
                            "html_url": "https://github.com/AppEvol/agents-term/actions/runs/301",
                            "created_at": "2026-12-02T01:00:00Z",
                        },
                    ]
                }
            elif "runs/302/artifacts?name=test-outcomes" in path:
                payload = {"artifacts": [{"id": 9302, "name": "test-outcomes", "expired": False}]}
            elif "runs/301/artifacts?name=test-outcomes" in path:
                payload = {"artifacts": []}
            elif "runs/301/artifacts?per_page=100" in path:
                payload = {"artifacts": [{"id": 9301, "name": "allure-results-rust-daemon", "expired": False}]}
            elif "actions/artifacts?name=github-pages" in path:
                payload = {
                    "artifacts": [
                        {
                            "id": 9999,
                            "name": "github-pages",
                            "expired": False,
                            "workflow_run": {"head_branch": "main"},
                        }
                    ]
                }
            else:
                return subprocess.CompletedProcess(list(cmd), 1, "", f"unexpected path {path}")
            return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")

        def fake_run_bytes(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            path = cmd[-1]
            if "/artifacts/9302/zip" in path:
                return subprocess.CompletedProcess(list(cmd), 0, zip_302, b"")
            if "/artifacts/9301/zip" in path:
                return subprocess.CompletedProcess(list(cmd), 0, zip_301_allure, b"")
            if "/artifacts/9999/zip" in path:
                return subprocess.CompletedProcess(list(cmd), 0, zip_pages, b"")
            return subprocess.CompletedProcess(list(cmd), 1, b"", b"not found")

        out_dir = self.tmp / "roi-out"
        pages_dir = self.tmp / "pages-site"
        gh_output = self.tmp / "gh_output.txt"
        step_summary = self.tmp / "step_summary.md"

        rc = sync_main(
            [
                "--repo",
                "AppEvol/agents-term",
                "--pages-url",
                "https://appevol.github.io/agents-term",
                "--output-dir",
                str(out_dir),
                "--backfill-allure",
                "--overlay-pages-dir",
                str(pages_dir),
                "--github-output",
                str(gh_output),
                "--step-summary",
                str(step_summary),
            ],
            run_cmd=fake_run_text,
            run_bytes=fake_run_bytes,
            fetch_text=lambda _url: None,
        )
        self.assertEqual(rc, 0)

        report = json.loads((out_dir / REPORT_FILENAME).read_text(encoding="utf-8"))
        self.assertEqual(report["summary"]["runs_analyzed"], 2)
        self.assertEqual(report["summary"]["confirmed_pr_catches"], 1)
        self.assertEqual(report["top_catchers"][0]["full_name"], "daemon::sync_test")

        svg = (out_dir / BADGE_FILENAME).read_text(encoding="utf-8")
        self.assertTrue(ET.fromstring(svg).tag.endswith("svg"))
        self.assertIn("1 caught", svg)

        # Verify Pages overlay preserved index.html and copied all ROI assets.
        self.assertEqual((pages_dir / "index.html").read_text(encoding="utf-8"), "<html>Allure Root</html>")
        for name in (STATE_FILENAME, REPORT_FILENAME, EVENTS_JSONL_FILENAME, HTML_FILENAME):
            self.assertTrue((pages_dir / name).is_file(), f"missing {name}")
        self.assertTrue((pages_dir / "badges" / BADGE_FILENAME).is_file())
        self.assertIn("has_pages=true", gh_output.read_text(encoding="utf-8"))
        self.assertIn("CI Test ROI", step_summary.read_text(encoding="utf-8"))

    def test_multi_workflow_dedupes_sorts_ignores_404_and_fails_when_all_fail(self) -> None:
        from infra.reporting.sync_test_roi import fetch_recent_runs, normalize_workflows

        self.assertEqual(
            normalize_workflows(workflows=["batch_submit_queue.yml,main_release.yml", "ci.yml", "ci.yml"]),
            ("batch_submit_queue.yml", "main_release.yml", "ci.yml"),
        )

        def fake_multi(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            path = cmd[-1]
            if "workflows/batch_submit_queue.yml/runs" in path:
                payload = {
                    "workflow_runs": [
                        {
                            "id": 10,
                            "event": "merge_group",
                            "conclusion": "success",
                            "created_at": "2026-12-02T01:00:00Z",
                        },
                        {
                            "id": 20,
                            "event": "pull_request",
                            "conclusion": "success",
                            "created_at": "2026-12-02T03:00:00Z",
                        },
                    ]
                }
                return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")
            if "workflows/main_release.yml/runs" in path:
                payload = {
                    "workflow_runs": [
                        {
                            "id": 20,
                            "event": "push",
                            "conclusion": "success",
                            "created_at": "2026-12-02T03:00:00Z",
                        },
                        {
                            "id": 15,
                            "event": "push",
                            "conclusion": "success",
                            "created_at": "2026-12-02T02:00:00Z",
                        },
                    ]
                }
                return subprocess.CompletedProcess(list(cmd), 0, json.dumps(payload), "")
            if "workflows/ci.yml/runs" in path:
                return subprocess.CompletedProcess(list(cmd), 1, "", "gh: Not Found (HTTP 404)")
            return subprocess.CompletedProcess(list(cmd), 1, "", f"unexpected {path}")

        runs = fetch_recent_runs(
            "AppEvol/agents-term",
            workflows=("batch_submit_queue.yml", "main_release.yml", "ci.yml"),
            run_cmd=fake_multi,
        )
        self.assertEqual([r["id"] for r in runs], [20, 15, 10])

        with self.assertRaises(RuntimeError):
            fetch_recent_runs(
                "AppEvol/agents-term",
                workflows=("a.yml", "b.yml"),
                run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 1, "", "HTTP 404 Not Found"),
            )

    def test_overlay_returns_false_when_no_pages_artifact_exists(self) -> None:
        roi_dir = self.tmp / "roi"
        roi_dir.mkdir()
        pages_dir = self.tmp / "pages"
        ok = overlay_roi_into_pages_bundle(
            "AppEvol/agents-term",
            roi_dir,
            pages_dir,
            run_cmd=lambda cmd: subprocess.CompletedProcess(list(cmd), 0, json.dumps({"artifacts": []}), ""),
            run_bytes=lambda cmd: subprocess.CompletedProcess(list(cmd), 1, b"", b""),
        )
        self.assertFalse(ok)

    def test_write_run_outcomes_helper(self) -> None:
        res_dir = self.tmp / "res"
        write_result(
            res_dir,
            build_result(
                name="t1",
                full_name="Mod#t1",
                status="passed",
                start_ms=10,
                stop_ms=50,
                labels=[{"name": "parentSuite", "value": "Suite"}],
            ),
        )
        out_path = self.tmp / "out" / OUTCOMES_FILENAME
        payload = write_run_outcomes(res_dir, out_path, {"GITHUB_RUN_ID": "55", "GITHUB_EVENT_NAME": "push"})
        self.assertEqual(payload["run_id"], 55)
        self.assertTrue(out_path.is_file())


if __name__ == "__main__":
    unittest.main()
