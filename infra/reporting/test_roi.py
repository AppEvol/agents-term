"""Persistent CI test bug-catch ledger, incident classification, and ROI analytics."""

from __future__ import annotations

import json
from datetime import datetime, timezone
from typing import Any, Dict, List, Mapping, Optional, Sequence, Set

SCHEMA_VERSION = 1
MAX_INGESTED_RUNS = 2000
MAX_CATCH_EVENTS = 2000
MAX_INFRA_OUTAGES = 200
INFRA_OUTAGE_MIN_FAILURES = 5
INFRA_OUTAGE_MIN_RATIO = 0.5
LOW_ROI_MIN_EXECUTIONS = 5
LOW_ROI_MIN_DURATION_MS = 30_000
LOW_ROI_MIN_FLAKES = 2
LOW_ROI_LIMIT = 50


def empty_state() -> Dict[str, Any]:
    """Return an empty persistent ROI tracking state."""
    return {
        "schema_version": SCHEMA_VERSION,
        "ingested_runs": [],
        "run_counts": {
            "total": 0,
            "pull_request": 0,
            "merge_group": 0,
            "main": 0,
            "other": 0,
        },
        "oldest_run_at": "",
        "newest_run_at": "",
        "main_tests": {},
        "suite_stats": {},
        "test_stats": {},
        "open_incidents": {},
        "catch_events": [],
        "infra_outages": [],
    }


def normalize_state(raw: Any) -> Dict[str, Any]:
    """Validate and normalize a loaded state dictionary, falling back cleanly on missing keys."""
    if not isinstance(raw, Mapping) or raw.get("schema_version") != SCHEMA_VERSION:
        return empty_state()
    state = empty_state()
    ingested = raw.get("ingested_runs")
    if isinstance(ingested, list):
        state["ingested_runs"] = [str(item) for item in ingested if isinstance(item, str) and item][-MAX_INGESTED_RUNS:]
    counts = raw.get("run_counts")
    if isinstance(counts, Mapping):
        for key in state["run_counts"]:
            val = counts.get(key)
            if isinstance(val, int) and not isinstance(val, bool) and val >= 0:
                state["run_counts"][key] = val
    for ts_key in ("oldest_run_at", "newest_run_at"):
        val = raw.get(ts_key)
        if isinstance(val, str):
            state[ts_key] = val
    for map_key in ("main_tests", "suite_stats", "test_stats", "open_incidents"):
        val = raw.get(map_key)
        if isinstance(val, Mapping):
            state[map_key] = {str(k): v for k, v in val.items()}
    events = raw.get("catch_events")
    if isinstance(events, list):
        state["catch_events"] = [dict(ev) for ev in events if isinstance(ev, Mapping)][-MAX_CATCH_EVENTS:]
    outages = raw.get("infra_outages")
    if isinstance(outages, list):
        state["infra_outages"] = [dict(item) for item in outages if isinstance(item, Mapping)][-MAX_INFRA_OUTAGES:]
    return state


def run_key_for(outcomes: Mapping[str, Any]) -> str:
    """Return the unique deduplication key for a workflow run attempt."""
    run_id = int(outcomes.get("run_id") or 0)
    attempt = max(1, int(outcomes.get("run_attempt") or 1))
    return f"{run_id}:{attempt}"


def _is_main_run(outcomes: Mapping[str, Any]) -> bool:
    event = str(outcomes.get("event") or "")
    branch = str(outcomes.get("branch") or "")
    ref = str(outcomes.get("ref") or "")
    return event in ("push", "workflow_dispatch") and (branch == "main" or ref == "refs/heads/main")


def _incident_scope(outcomes: Mapping[str, Any]) -> Optional[str]:
    event = str(outcomes.get("event") or "")
    pr_number = outcomes.get("pr_number")
    branch = str(outcomes.get("branch") or "")
    run_id = int(outcomes.get("run_id") or 0)
    if event == "pull_request":
        if isinstance(pr_number, int) and pr_number > 0:
            return f"pr:{pr_number}"
        if branch:
            return f"branch:{branch}"
        return f"run:{run_id}"
    if event == "merge_group":
        if isinstance(pr_number, int) and pr_number > 0:
            return f"mq:pr:{pr_number}"
        if branch:
            return f"mq:{branch}"
        return f"mq:run:{run_id}"
    return None


def _as_mapping(val: Any) -> Mapping[str, Any]:
    return val if isinstance(val, Mapping) else {}


def _as_list(val: Any) -> List[Any]:
    return val if isinstance(val, list) else []


def _suite_outages_in_run(suites: Mapping[str, Any]) -> Set[str]:
    outages: Set[str] = set()
    for suite_name, counts in suites.items():
        if not isinstance(counts, Mapping):
            continue
        executed = int(counts.get("executed") or 0)
        unresolved = int(counts.get("failed") or 0) + int(counts.get("broken") or 0)
        if (
            executed > 0
            and unresolved >= INFRA_OUTAGE_MIN_FAILURES
            and (unresolved / executed) >= INFRA_OUTAGE_MIN_RATIO
        ):
            outages.add(str(suite_name))
    return outages


def _prune_open_incidents(state: Dict[str, Any]) -> None:
    valid_ids = {str(ev.get("id") or "") for ev in state["catch_events"]}
    state["open_incidents"] = {key: ev_id for key, ev_id in state["open_incidents"].items() if str(ev_id) in valid_ids}


def ingest_outcomes(state: Dict[str, Any], runs: Sequence[Mapping[str, Any]]) -> int:
    """Ingest per-run outcomes chronologically into ``state`` and return the count of new runs."""
    seen: Set[str] = set(state.get("ingested_runs") or [])
    new_runs: List[Mapping[str, Any]] = []
    for run in runs:
        if not isinstance(run, Mapping):
            continue
        key = run_key_for(run)
        if key in seen:
            continue
        seen.add(key)
        new_runs.append(run)

    if not new_runs:
        return 0

    new_runs.sort(
        key=lambda item: (
            str(item.get("recorded_at") or ""),
            int(item.get("run_id") or 0),
            max(1, int(item.get("run_attempt") or 1)),
        )
    )

    events_by_id: Dict[str, Dict[str, Any]] = {
        str(ev["id"]): ev for ev in state["catch_events"] if isinstance(ev, dict) and ev.get("id")
    }
    main_tests: Dict[str, str] = state["main_tests"]
    suite_stats: Dict[str, Dict[str, Any]] = state["suite_stats"]
    test_stats: Dict[str, Dict[str, Any]] = state["test_stats"]
    open_incidents: Dict[str, str] = state["open_incidents"]

    for run in new_runs:
        key = run_key_for(run)
        recorded_at = str(run.get("recorded_at") or "")
        event = str(run.get("event") or "")
        run_id = int(run.get("run_id") or 0)
        run_attempt = max(1, int(run.get("run_attempt") or 1))
        run_url = str(run.get("run_url") or "")
        head_sha = str(run.get("head_sha") or "")
        merge_sha = str(run.get("merge_sha") or head_sha)
        branch = str(run.get("branch") or "")
        pr_number = run.get("pr_number")
        pr_num_int = pr_number if isinstance(pr_number, int) and pr_number > 0 else None
        is_main = _is_main_run(run)

        state["ingested_runs"].append(key)
        state["run_counts"]["total"] += 1
        if event == "pull_request":
            state["run_counts"]["pull_request"] += 1
        elif event == "merge_group":
            state["run_counts"]["merge_group"] += 1
        elif is_main:
            state["run_counts"]["main"] += 1
        else:
            state["run_counts"]["other"] += 1

        if recorded_at:
            if not state["oldest_run_at"] or recorded_at < state["oldest_run_at"]:
                state["oldest_run_at"] = recorded_at
            if not state["newest_run_at"] or recorded_at > state["newest_run_at"]:
                state["newest_run_at"] = recorded_at

        raw_reused = run.get("reused_from_run_id")
        is_reused = isinstance(raw_reused, int) and not isinstance(raw_reused, bool) and raw_reused > 0
        if is_reused:
            if is_main:
                for entry in _as_list(run.get("tests")):
                    if not isinstance(entry, list) or len(entry) < 5:
                        continue
                    hid = str(entry[0])
                    if not hid:
                        continue
                    main_tests[hid] = recorded_at or main_tests.get(hid, "")
                    if hid in test_stats:
                        test_stats[hid]["on_main"] = True
            continue

        suites_map = _as_mapping(run.get("suites"))
        outage_suites = _suite_outages_in_run(suites_map)

        for suite_name, counts in suites_map.items():
            if not isinstance(counts, Mapping):
                continue
            s_entry = suite_stats.setdefault(
                str(suite_name),
                {
                    "runs": 0,
                    "executions": 0,
                    "total_duration_ms": 0,
                    "retry_recoveries": 0,
                    "unresolved_failures": 0,
                    "infra_outages": 0,
                },
            )
            s_entry["runs"] += 1
            s_entry["executions"] += int(counts.get("executed") or 0)
            s_entry["total_duration_ms"] += int(counts.get("duration_ms") or 0)
            s_entry["retry_recoveries"] += int(counts.get("recovered") or 0)
            unresolved = int(counts.get("failed") or 0) + int(counts.get("broken") or 0)
            s_entry["unresolved_failures"] += unresolved
            if str(suite_name) in outage_suites:
                s_entry["infra_outages"] += 1
                state["infra_outages"].append(
                    {
                        "run_id": run_id,
                        "run_attempt": run_attempt,
                        "run_url": run_url,
                        "event": event,
                        "pr_number": pr_num_int,
                        "branch": branch,
                        "suite": str(suite_name),
                        "unresolved": unresolved,
                        "executed": int(counts.get("executed") or 0),
                        "recorded_at": recorded_at,
                    }
                )

        passed_or_recovered: Dict[str, str] = {}
        raw_tests = _as_list(run.get("tests"))
        for entry in raw_tests:
            if not isinstance(entry, list) or len(entry) < 5:
                continue
            hid = str(entry[0])
            suite_name = str(entry[1])
            full_name = str(entry[2])
            code = str(entry[3])
            duration_ms = max(0, int(entry[4] or 0))
            if not hid:
                continue

            if is_main:
                main_tests[hid] = recorded_at or main_tests.get(hid, "")

            if code in ("p", "r"):
                passed_or_recovered[hid] = code

            if code == "s":
                continue

            t_entry = test_stats.setdefault(
                hid,
                {
                    "history_id": hid,
                    "full_name": full_name,
                    "suite": suite_name,
                    "on_main": hid in main_tests,
                    "executions": 0,
                    "total_duration_ms": 0,
                    "retry_recoveries": 0,
                    "infra_outages": 0,
                    "first_seen_at": recorded_at,
                    "last_seen_at": recorded_at,
                },
            )
            t_entry["full_name"] = full_name
            t_entry["suite"] = suite_name
            if hid in main_tests:
                t_entry["on_main"] = True
            t_entry["executions"] += 1
            t_entry["total_duration_ms"] += duration_ms
            if code == "r":
                t_entry["retry_recoveries"] += 1
            if recorded_at:
                if not t_entry["first_seen_at"] or recorded_at < t_entry["first_seen_at"]:
                    t_entry["first_seen_at"] = recorded_at
                if not t_entry["last_seen_at"] or recorded_at > t_entry["last_seen_at"]:
                    t_entry["last_seen_at"] = recorded_at

        scope = _incident_scope(run)
        if scope is None:
            continue

        # Step 1: Close or reclassify open incidents in this scope that passed/recovered now.
        for hid, code in passed_or_recovered.items():
            inc_key = f"{scope}|{hid}"
            ev_id = open_incidents.get(inc_key)
            if not ev_id:
                continue
            ev = events_by_id.get(ev_id)
            if ev is None:
                open_incidents.pop(inc_key, None)
                continue

            if event == "pull_request":
                prev_head_sha = ev.get("last_failing_head_sha") or ev.get("failing_head_sha")
                same_commit = bool(head_sha and head_sha == prev_head_sha)
                if same_commit or code == "r":
                    ev["classification"] = "rerun_flake"
                else:
                    ev["classification"] = "confirmed_pr_catch"
                ev["fixing_sha"] = head_sha
            else:
                # merge_group
                compare_sha = merge_sha or head_sha
                prev_merge_sha = ev.get("last_failing_merge_sha") or ev.get("failing_merge_sha")
                same_commit = bool(compare_sha and compare_sha == prev_merge_sha)
                if same_commit or code == "r":
                    ev["classification"] = "rerun_flake"
                ev["fixing_sha"] = compare_sha

            ev["fixing_run_id"] = run_id
            ev["fixing_run_url"] = run_url
            ev["resolved_at"] = recorded_at
            open_incidents.pop(inc_key, None)

        # Step 2: Open or update incidents for unresolved failures in this run.
        raw_failures = _as_list(run.get("failures"))
        for failure in raw_failures:
            if not isinstance(failure, Mapping):
                continue
            hid = str(failure.get("history_id") or "")
            suite_name = str(failure.get("suite") or "Other")
            if not hid:
                continue
            if suite_name in outage_suites:
                if hid in test_stats:
                    test_stats[hid]["infra_outages"] += 1
                continue

            inc_key = f"{scope}|{hid}"
            existing_id = open_incidents.get(inc_key)
            if existing_id and existing_id in events_by_id:
                ev = events_by_id[existing_id]
                ev["failing_runs"] = int(ev.get("failing_runs") or 1) + 1
                latest_merge_sha = merge_sha or head_sha
                if head_sha:
                    ev["last_failing_head_sha"] = head_sha
                if latest_merge_sha:
                    ev["last_failing_merge_sha"] = latest_merge_sha
                ev["last_failing_sha"] = latest_merge_sha if event == "merge_group" else (head_sha or merge_sha)
                ev["last_failing_run_url"] = run_url
                ev["last_failed_at"] = recorded_at
                if failure.get("message"):
                    ev["message"] = str(failure["message"])
                continue

            suite_counts = _as_mapping(suites_map.get(suite_name))
            suite_unresolved = int(suite_counts.get("failed") or 0) + int(suite_counts.get("broken") or 0)
            suite_executed = int(suite_counts.get("executed") or 0)

            ev_id = f"{scope}:{hid}:{run_id}:{run_attempt}"
            classification = "merge_queue_catch" if event == "merge_group" else "unconfirmed_pr_failure"
            ev = {
                "id": ev_id,
                "classification": classification,
                "event": event,
                "scope": scope,
                "pr_number": pr_num_int,
                "branch": branch,
                "history_id": hid,
                "full_name": str(failure.get("full_name") or failure.get("name") or hid),
                "name": str(failure.get("name") or ""),
                "suite": suite_name,
                "sub_suite": str(failure.get("sub_suite") or ""),
                "status": str(failure.get("status") or "failed"),
                "is_existing_test": hid in main_tests,
                "message": str(failure.get("message") or ""),
                "suite_failed_count": suite_unresolved,
                "suite_executed_count": suite_executed,
                "failing_head_sha": head_sha,
                "failing_merge_sha": merge_sha,
                "last_failing_head_sha": head_sha,
                "last_failing_merge_sha": merge_sha or head_sha,
                "last_failing_sha": (merge_sha or head_sha) if event == "merge_group" else (head_sha or merge_sha),
                "failing_run_id": run_id,
                "failing_run_url": run_url,
                "last_failing_run_url": run_url,
                "failing_runs": 1,
                "failed_at": recorded_at,
                "last_failed_at": recorded_at,
                "fixing_sha": "",
                "fixing_run_id": None,
                "fixing_run_url": "",
                "resolved_at": "",
            }
            state["catch_events"].append(ev)
            events_by_id[ev_id] = ev
            open_incidents[inc_key] = ev_id

    if len(state["ingested_runs"]) > MAX_INGESTED_RUNS:
        state["ingested_runs"] = state["ingested_runs"][-MAX_INGESTED_RUNS:]
    if len(state["catch_events"]) > MAX_CATCH_EVENTS:
        state["catch_events"] = state["catch_events"][-MAX_CATCH_EVENTS:]
        _prune_open_incidents(state)
    if len(state["infra_outages"]) > MAX_INFRA_OUTAGES:
        state["infra_outages"] = state["infra_outages"][-MAX_INFRA_OUTAGES:]

    return len(new_runs)


def build_roi_report(
    state: Mapping[str, Any],
    *,
    updated_at: Optional[str] = None,
) -> Dict[str, Any]:
    """Derive suite-level, test-level, and event-level ROI analytics from ``state``."""
    catch_events: List[Dict[str, Any]] = [
        dict(ev) for ev in (state.get("catch_events") or []) if isinstance(ev, Mapping)
    ]
    infra_outages: List[Dict[str, Any]] = [
        dict(item) for item in (state.get("infra_outages") or []) if isinstance(item, Mapping)
    ]
    main_tests = _as_mapping(state.get("main_tests"))

    per_test_events: Dict[str, Dict[str, Any]] = {}
    per_suite_events: Dict[str, Dict[str, int]] = {}

    confirmed_pr_catches = 0
    regression_catches = 0
    new_test_catches = 0
    merge_queue_catches = 0
    unconfirmed_pr_failures = 0
    rerun_flakes = 0

    for ev in catch_events:
        cls = str(ev.get("classification") or "")
        hid = str(ev.get("history_id") or "")
        suite = str(ev.get("suite") or "Other")
        is_existing = bool(ev.get("is_existing_test"))
        failed_at = str(ev.get("failed_at") or "")

        t_ev = per_test_events.setdefault(
            hid,
            {
                "full_name": str(ev.get("full_name") or hid),
                "suite": suite,
                "confirmed_pr_catches": 0,
                "regression_catches": 0,
                "new_test_catches": 0,
                "merge_queue_catches": 0,
                "unconfirmed_pr_failures": 0,
                "rerun_flakes": 0,
                "last_catch_at": "",
            },
        )
        s_ev = per_suite_events.setdefault(
            suite,
            {
                "confirmed_pr_catches": 0,
                "regression_catches": 0,
                "new_test_catches": 0,
                "merge_queue_catches": 0,
                "unconfirmed_pr_failures": 0,
                "rerun_flakes": 0,
            },
        )

        if cls == "confirmed_pr_catch":
            confirmed_pr_catches += 1
            t_ev["confirmed_pr_catches"] += 1
            s_ev["confirmed_pr_catches"] += 1
            if is_existing:
                regression_catches += 1
                t_ev["regression_catches"] += 1
                s_ev["regression_catches"] += 1
            else:
                new_test_catches += 1
                t_ev["new_test_catches"] += 1
                s_ev["new_test_catches"] += 1
            if failed_at > t_ev["last_catch_at"]:
                t_ev["last_catch_at"] = failed_at
        elif cls == "merge_queue_catch":
            merge_queue_catches += 1
            t_ev["merge_queue_catches"] += 1
            s_ev["merge_queue_catches"] += 1
            if is_existing:
                regression_catches += 1
                t_ev["regression_catches"] += 1
                s_ev["regression_catches"] += 1
            else:
                new_test_catches += 1
                t_ev["new_test_catches"] += 1
                s_ev["new_test_catches"] += 1
            if failed_at > t_ev["last_catch_at"]:
                t_ev["last_catch_at"] = failed_at
        elif cls == "unconfirmed_pr_failure":
            unconfirmed_pr_failures += 1
            t_ev["unconfirmed_pr_failures"] += 1
            s_ev["unconfirmed_pr_failures"] += 1
        elif cls == "rerun_flake":
            rerun_flakes += 1
            t_ev["rerun_flakes"] += 1
            s_ev["rerun_flakes"] += 1

    raw_suites = _as_mapping(state.get("suite_stats"))
    all_suite_names = sorted(set(raw_suites.keys()) | set(per_suite_events.keys()))
    suite_rows: List[Dict[str, Any]] = []
    total_duration_ms = 0
    for suite_name in all_suite_names:
        st = _as_mapping(raw_suites.get(suite_name))
        se = per_suite_events.get(suite_name) or {}
        runs_count = int(st.get("runs") or 0)
        executions = int(st.get("executions") or 0)
        duration_ms = int(st.get("total_duration_ms") or 0)
        retry_rec = int(st.get("retry_recoveries") or 0)
        outage_count = int(st.get("infra_outages") or 0)
        total_duration_ms += duration_ms

        pr_c = int(se.get("confirmed_pr_catches") or 0)
        mq_c = int(se.get("merge_queue_catches") or 0)
        reg_c = int(se.get("regression_catches") or 0)
        new_c = int(se.get("new_test_catches") or 0)
        unconf = int(se.get("unconfirmed_pr_failures") or 0)
        reruns = int(se.get("rerun_flakes") or 0)
        total_c = pr_c + mq_c
        flakes = retry_rec + reruns
        flake_rate_pct = round((flakes / executions) * 100.0, 2) if executions > 0 else 0.0
        avg_run_ms = round(duration_ms / runs_count) if runs_count > 0 else 0
        min_per_catch = round((duration_ms / 60_000.0) / total_c, 2) if total_c > 0 else None

        suite_rows.append(
            {
                "suite": suite_name,
                "runs": runs_count,
                "executions": executions,
                "total_duration_ms": duration_ms,
                "avg_run_duration_ms": avg_run_ms,
                "confirmed_pr_catches": pr_c,
                "merge_queue_catches": mq_c,
                "regression_catches": reg_c,
                "new_test_catches": new_c,
                "total_bug_catches": total_c,
                "unconfirmed_pr_failures": unconf,
                "rerun_flakes": reruns,
                "retry_recoveries": retry_rec,
                "infra_outages": outage_count,
                "flake_rate_pct": flake_rate_pct,
                "minutes_per_catch": min_per_catch,
            }
        )
    suite_rows.sort(key=lambda row: (-row["total_bug_catches"], -row["total_duration_ms"], row["suite"]))

    raw_tests = _as_mapping(state.get("test_stats"))
    all_test_ids = sorted(set(raw_tests.keys()) | set(per_test_events.keys()))
    test_rows: List[Dict[str, Any]] = []
    for hid in all_test_ids:
        ts = _as_mapping(raw_tests.get(hid))
        te = per_test_events.get(hid) or {}
        executions = int(ts.get("executions") or 0)
        duration_ms = int(ts.get("total_duration_ms") or 0)
        avg_ms = round(duration_ms / executions) if executions > 0 else 0
        pr_c = int(te.get("confirmed_pr_catches") or 0)
        mq_c = int(te.get("merge_queue_catches") or 0)
        total_c = pr_c + mq_c
        retry_rec = int(ts.get("retry_recoveries") or 0)
        reruns = int(te.get("rerun_flakes") or 0)

        test_rows.append(
            {
                "history_id": hid,
                "full_name": str(ts.get("full_name") or te.get("full_name") or hid),
                "suite": str(ts.get("suite") or te.get("suite") or "Other"),
                "on_main": bool(ts.get("on_main") or (hid in main_tests)),
                "executions": executions,
                "total_duration_ms": duration_ms,
                "avg_duration_ms": avg_ms,
                "confirmed_pr_catches": pr_c,
                "merge_queue_catches": mq_c,
                "regression_catches": int(te.get("regression_catches") or 0),
                "new_test_catches": int(te.get("new_test_catches") or 0),
                "total_bug_catches": total_c,
                "unconfirmed_pr_failures": int(te.get("unconfirmed_pr_failures") or 0),
                "rerun_flakes": reruns,
                "retry_recoveries": retry_rec,
                "total_flakes": retry_rec + reruns,
                "infra_outages": int(ts.get("infra_outages") or 0),
                "last_catch_at": str(te.get("last_catch_at") or ""),
            }
        )

    top_catchers = sorted(
        (row for row in test_rows if row["total_bug_catches"] > 0),
        key=lambda row: (
            -row["total_bug_catches"],
            -row["merge_queue_catches"],
            -row["regression_catches"],
            row["avg_duration_ms"],
            row["full_name"],
        ),
    )

    low_roi_watchlist = sorted(
        (
            row
            for row in test_rows
            if row["total_bug_catches"] == 0
            and row["executions"] >= LOW_ROI_MIN_EXECUTIONS
            and (row["total_duration_ms"] >= LOW_ROI_MIN_DURATION_MS or row["total_flakes"] >= LOW_ROI_MIN_FLAKES)
        ),
        key=lambda row: (-row["total_flakes"], -row["total_duration_ms"], row["full_name"]),
    )[:LOW_ROI_LIMIT]

    recent_events = sorted(
        catch_events,
        key=lambda ev: (str(ev.get("failed_at") or ""), int(ev.get("failing_run_id") or 0)),
        reverse=True,
    )

    run_counts = _as_mapping(state.get("run_counts"))
    total_bug_catches = confirmed_pr_catches + merge_queue_catches
    timestamp = updated_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    return {
        "schema_version": SCHEMA_VERSION,
        "updated_at": timestamp,
        "summary": {
            "runs_analyzed": int(run_counts.get("total") or 0),
            "pr_runs": int(run_counts.get("pull_request") or 0),
            "merge_group_runs": int(run_counts.get("merge_group") or 0),
            "main_runs": int(run_counts.get("main") or 0),
            "confirmed_pr_catches": confirmed_pr_catches,
            "merge_queue_catches": merge_queue_catches,
            "regression_catches": regression_catches,
            "new_test_catches": new_test_catches,
            "total_bug_catches": total_bug_catches,
            "unconfirmed_pr_failures": unconfirmed_pr_failures,
            "rerun_flakes": rerun_flakes,
            "infra_outage_events": len(infra_outages),
            "unique_tests_caught_bugs": len(top_catchers),
            "total_tracked_tests": len(test_rows),
            "total_test_duration_ms": total_duration_ms,
            "oldest_run_at": str(state.get("oldest_run_at") or ""),
            "newest_run_at": str(state.get("newest_run_at") or ""),
        },
        "suites": suite_rows,
        "top_catchers": top_catchers,
        "low_roi_watchlist": low_roi_watchlist,
        "recent_events": recent_events,
        "infra_outages": sorted(
            infra_outages,
            key=lambda item: (str(item.get("recorded_at") or ""), int(item.get("run_id") or 0)),
            reverse=True,
        ),
    }


def format_catch_events_jsonl(state: Mapping[str, Any]) -> str:
    """Serialize all recorded catch/failure events as chronological JSONL."""
    events = [ev for ev in (state.get("catch_events") or []) if isinstance(ev, Mapping)]
    events.sort(
        key=lambda ev: (str(ev.get("failed_at") or ""), int(ev.get("failing_run_id") or 0), str(ev.get("id") or ""))
    )
    lines = [json.dumps(ev, separators=(",", ":"), sort_keys=True) for ev in events]
    return "\n".join(lines) + ("\n" if lines else "")
