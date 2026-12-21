"""Collect recent GitHub Actions CI run durations and emit badge, JSON, and HTML dashboard.

Fetches recent completed ``ci.yml`` workflow runs via ``gh api``, inspects their ran jobs up
through CI completion (excluding post-gate ``GitHub Pages``, ``Release``, and ``CI Timing Report``
jobs so ``push`` to ``main`` is apples-to-apples with PR/``merge_group`` runs and free of
``main`` concurrency-queue wait distortion), classifies each run as ``code_ci`` vs ``fast_path``,
and writes:

* ``ci-runtime.svg``: shields-style badge for the rolling average of the last 5 code CI runs.
* ``ci-runtime.json``: structured rolling stats, trend, and per-run history.
* ``ci-runtime.html``: standalone dark-mode-aware dashboard with KPIs, SVG chart, and run table.
"""

from __future__ import annotations

import argparse
import html
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import urllib.error
import urllib.request
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Set, Tuple

from infra.reporting.badges import render_svg_badge
from infra.reporting.ci_timing import critical_path, format_duration, parse_timestamp

SCHEMA_VERSION = 1
DEFAULT_WORKFLOW = "ci.yml"
DEFAULT_WORKFLOWS: Tuple[str, ...] = ("batch_submit_queue.yml", "main_release.yml", "ci.yml")
DEFAULT_OUTPUT_DIR = "ci-runtime-results"
DEFAULT_MAX_RUNS = 30
DEFAULT_MAX_JOB_FETCHES = 20
DEFAULT_WINDOW_SIZE = 5
HISTORY_STATS_WINDOW = 15
GH_CURRENT_REPO = "{owner}/{repo}"

JSON_FILENAME = "ci-runtime.json"
HTML_FILENAME = "ci-runtime.html"
BADGE_FILENAME = "ci-runtime.svg"

BADGE_LABEL = "CI avg (5 runs)"
GREEN_MAX_SECONDS = 900.0
YELLOW_MAX_SECONDS = 1500.0
COLOR_GREEN = "#2ea44f"
COLOR_YELLOW = "#dbab09"
COLOR_RED = "#cb2431"
COLOR_GRAY = "#6e7781"

EXCLUDED_RUN_CONCLUSIONS = frozenset({"cancelled", "skipped", "action_required"})
CODE_CI_JOB_MARKERS = (
    "build apk",
    "android build",
    "end-to-end android",
    "android instrumented",
    "android e2e",
    "release apk e2e",
    "rust vm daemon",
    "benchmark",
)
REUSE_PUBLISH_JOB_MARKERS = ("package signed debug apk",)

CHART_WIDTH = 860
CHART_HEIGHT = 264
PAD_LEFT = 56
PAD_RIGHT = 24
PAD_TOP = 26
PAD_BOTTOM = 44
MAX_CHART_RUNS = 20

PAGE_CSS = (
    ":root{color-scheme:light dark;--bg:#fff;--fg:#1f2328;--muted:#59636e;--border:#d0d7de;"
    "--card:#f6f8fa;--accent:#0969da;--good:#2ea44f;--warn:#dbab09;--bad:#cb2431;--purple:#8250df;"
    "--fast-fill:#d0d7de;--fast-stroke:#8c959f}"
    "@media(prefers-color-scheme:dark){:root{--bg:#0d1117;--fg:#e6edf3;--muted:#8b949e;"
    "--border:#30363d;--card:#161b22;--accent:#58a6ff;--good:#3fb950;--warn:#d29922;--bad:#f85149;--purple:#d2a8ff;"
    "--fast-fill:#30363d;--fast-stroke:#6e7681}}"
    "*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--fg);"
    "font:15px/1.5 system-ui,-apple-system,Segoe UI,Roboto,sans-serif}"
    "main{max-width:72rem;margin:0 auto;padding:1.25rem}"
    "nav{display:flex;flex-wrap:wrap;gap:.9rem;font-size:.9rem;margin-bottom:.75rem}"
    "a{color:var(--accent);text-decoration:none}a:hover{text-decoration:underline}"
    "h1{margin:.25rem 0 .5rem;font-size:1.6rem}h2{margin:1.5rem 0 .6rem;font-size:1.15rem}"
    ".meta{color:var(--muted);font-size:.9rem;margin:0 0 1rem}"
    ".note{background:var(--card);border:1px solid var(--border);border-radius:8px;"
    "padding:.7rem .9rem;color:var(--muted);font-size:.88rem;margin:0 0 1.25rem}"
    ".kpis{display:grid;grid-template-columns:repeat(auto-fit,minmax(175px,1fr));gap:.75rem;margin-bottom:1.25rem}"
    ".kpi{background:var(--card);border:1px solid var(--border);border-radius:10px;padding:.85rem .95rem}"
    ".kpi-val{font-size:1.45rem;font-weight:700;line-height:1.2}"
    ".kpi-val.tone-good{color:var(--good)}.kpi-val.tone-warn{color:var(--warn)}"
    ".kpi-val.tone-bad{color:var(--bad)}.kpi-val.tone-muted{color:var(--muted)}"
    ".kpi-label{font-size:.82rem;color:var(--muted);margin-top:.2rem}"
    ".kpi-sub{font-size:.78rem;color:var(--muted);margin-top:.15rem}"
    ".chart-card{background:var(--card);border:1px solid var(--border);border-radius:10px;"
    "padding:.95rem 1rem;margin-bottom:1.4rem}"
    ".legend{display:flex;flex-wrap:wrap;gap:.85rem;font-size:.8rem;color:var(--muted);margin:0 0 .65rem}"
    ".legend-item{display:inline-flex;align-items:center;gap:.35rem}"
    ".swatch{display:inline-block;width:11px;height:11px;border-radius:2px}"
    ".swatch-line{display:inline-block;width:16px;height:0;border-top:2px dashed var(--good)}"
    ".swatch-trend{display:inline-block;width:16px;height:0;border-top:2px solid var(--accent)}"
    ".chart{width:100%;height:auto;display:block}"
    ".grid{stroke:var(--border);stroke-width:1;stroke-dasharray:3 3}"
    ".axis{fill:var(--muted);font-size:11px;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}"
    ".bar-lbl{fill:var(--muted);font-size:10px;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}"
    ".threshold-good{stroke:var(--good);stroke-width:1.5;stroke-dasharray:5 4}"
    ".threshold-warn{stroke:var(--warn);stroke-width:1.2;stroke-dasharray:4 4;opacity:.75}"
    ".threshold-lbl{font-size:10.5px;font-weight:600;font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace}"
    ".trend-line{fill:none;stroke:var(--accent);stroke-width:2.2;stroke-linecap:round;stroke-linejoin:round}"
    ".trend-dot{fill:var(--accent);stroke:var(--card);stroke-width:1.5}"
    ".table-wrap{overflow-x:auto;margin-bottom:1.4rem}"
    "table{width:100%;border-collapse:collapse}th,td{padding:.55rem .65rem;"
    "border-bottom:1px solid var(--border);text-align:left;vertical-align:top}"
    "th.num,td.num{text-align:right;white-space:nowrap}"
    "code{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:.86em;overflow-wrap:anywhere}"
    ".sub{display:block;color:var(--muted);font-size:.8rem;margin-top:.15rem}"
    ".badge{display:inline-block;padding:.12rem .45rem;border-radius:999px;font-size:.75rem;font-weight:600;"
    "white-space:nowrap;border:1px solid transparent}"
    ".b-code{color:var(--accent);border-color:var(--accent)}"
    ".b-fast{color:var(--muted);border-color:var(--border)}"
    ".b-push{color:var(--good);border-color:var(--good)}"
    ".b-pr{color:var(--accent);border-color:var(--accent)}"
    ".b-mq{color:var(--purple);border-color:var(--purple)}"
    ".b-other{color:var(--muted);border-color:var(--border)}"
    ".b-ok{color:var(--good);border-color:var(--good)}"
    ".b-fail{color:var(--bad);border-color:var(--bad)}"
    ".b-warn{color:var(--warn);border-color:var(--warn)}"
    ".title-cell{max-width:28rem;overflow-wrap:anywhere}"
    ".muted{color:var(--muted)}"
)

CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
TextFetcher = Callable[[str], Optional[str]]


def _default_run_command(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def _default_fetch_text(url: str) -> Optional[str]:
    try:
        with urllib.request.urlopen(url, timeout=15) as resp:
            return resp.read().decode("utf-8", errors="replace")
    except (urllib.error.URLError, OSError, ValueError):
        return None


def _gh_json(path: str, run_cmd: CommandRunner) -> Any:
    proc = run_cmd(["gh", "api", path])
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"gh api {path} failed: {detail}")
    try:
        return json.loads(proc.stdout or "null")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from gh api {path}: {exc}") from exc


def _iso(value: Optional[datetime]) -> Optional[str]:
    return value.isoformat().replace("+00:00", "Z") if value else None


def _seconds(start: Optional[datetime], end: Optional[datetime]) -> Optional[float]:
    if start is None or end is None:
        return None
    return max(0.0, (end - start).total_seconds())


def format_badge_duration(seconds: Optional[float]) -> str:
    """Format a duration for badges and headlines, returning ``n/a`` when missing."""
    if seconds is None:
        return "n/a"
    return format_duration(seconds)


def badge_color_for_seconds(seconds: Optional[float]) -> str:
    """Return the shields-style hex color for a CI duration in seconds."""
    if seconds is None:
        return COLOR_GRAY
    if seconds <= GREEN_MAX_SECONDS:
        return COLOR_GREEN
    if seconds <= YELLOW_MAX_SECONDS:
        return COLOR_YELLOW
    return COLOR_RED


def _tone_class_for_seconds(seconds: Optional[float]) -> str:
    if seconds is None:
        return "tone-muted"
    if seconds <= GREEN_MAX_SECONDS:
        return "tone-good"
    if seconds <= YELLOW_MAX_SECONDS:
        return "tone-warn"
    return "tone-bad"


def is_post_gate_job(job_name: str) -> bool:
    """Return True for post-CI-gate publishing/reporting jobs excluded from CI wall time."""
    normalized = job_name.strip()
    if not normalized:
        return False
    if normalized.startswith("CI Timing Report"):
        return True
    if normalized == "GitHub Pages" or normalized.startswith(("GitHub Pages /", "GitHub Pages (")):
        return True
    return normalized == "Release" or normalized.startswith(("Release /", "Release ("))


def is_code_ci_job(job_name: str) -> bool:
    """Return True if ``job_name`` is a product/code build, E2E, daemon, or benchmark job."""
    lowered = job_name.strip().lower()
    if not lowered or is_post_gate_job(job_name):
        return False
    return any(marker in lowered for marker in CODE_CI_JOB_MARKERS)


def is_reuse_publish_job(job_name: str) -> bool:
    """Return True if ``job_name`` packages/publishes a debug APK reusing verified merge-queue CI."""
    lowered = job_name.strip().lower()
    if not lowered or is_post_gate_job(job_name):
        return False
    return any(marker in lowered for marker in REUSE_PUBLISH_JOB_MARKERS)


def classify_run_jobs(ran_job_names: Sequence[str]) -> str:
    """Classify a run as ``code_ci``, ``reuse_publish``, or ``fast_path`` based on its ran pre-gate jobs."""
    if any(is_code_ci_job(name) for name in ran_job_names):
        return "code_ci"
    if any(is_reuse_publish_job(name) for name in ran_job_names):
        return "reuse_publish"
    return "fast_path"


def normalize_workflows(
    *,
    workflow: Optional[str] = None,
    workflows: Optional[Sequence[str]] = None,
) -> Tuple[str, ...]:
    """Resolve repeatable/comma-separated workflow filenames, defaulting to ``DEFAULT_WORKFLOWS``."""
    raw_items: Sequence[str]
    if workflows is not None:
        raw_items = workflows
    elif workflow is not None:
        raw_items = (workflow,)
    else:
        return DEFAULT_WORKFLOWS

    resolved: List[str] = []
    seen: Set[str] = set()
    for item in raw_items:
        for part in str(item).split(","):
            name = part.strip()
            if name and name not in seen:
                seen.add(name)
                resolved.append(name)
    return tuple(resolved) if resolved else DEFAULT_WORKFLOWS


def _is_not_found_error(detail: str) -> bool:
    lowered = detail.lower()
    return re.search(r"\b404\b", lowered) is not None or "not found" in lowered


def fetch_completed_runs(
    repo: str,
    *,
    workflow: str = DEFAULT_WORKFLOW,
    workflows: Optional[Sequence[str]] = None,
    max_runs: int = DEFAULT_MAX_RUNS,
    exclude_run_id: str = "",
    run_cmd: CommandRunner = _default_run_command,
) -> List[Dict[str, Any]]:
    """Fetch recent completed workflow runs, excluding cancelled/skipped runs and ``exclude_run_id``."""
    target_workflows = normalize_workflows(workflow=workflow, workflows=workflows)
    per_page = min(100, max(30, max_runs))
    excluded_id = str(exclude_run_id or "").strip()
    filtered: List[Dict[str, Any]] = []
    seen_ids: Set[int] = set()
    errors: List[str] = []
    succeeded = 0

    for wf in target_workflows:
        try:
            payload = _gh_json(
                f"repos/{repo}/actions/workflows/{wf}/runs?status=completed&per_page={per_page}",
                run_cmd,
            )
        except RuntimeError as exc:
            errors.append(f"{wf}: {exc}")
            if not _is_not_found_error(str(exc)):
                print(f"WARNING: failed fetching completed runs for workflow {wf}: {exc}", file=sys.stderr)
            continue
        succeeded += 1
        raw_runs = payload.get("workflow_runs") if isinstance(payload, Mapping) else None
        if not isinstance(raw_runs, list):
            continue
        for item in raw_runs:
            if not isinstance(item, dict):
                continue
            status = str(item.get("status") or "")
            if status and status != "completed":
                continue
            conclusion = str(item.get("conclusion") or "").lower()
            if conclusion in EXCLUDED_RUN_CONCLUSIONS:
                continue
            run_id = item.get("id")
            if excluded_id and str(run_id) == excluded_id:
                continue
            int_id = int(run_id or 0)
            if int_id > 0:
                if int_id in seen_ids:
                    continue
                seen_ids.add(int_id)
            filtered.append(item)

    if succeeded == 0 and errors:
        raise RuntimeError(f"Failed fetching workflow runs for all configured workflows: {'; '.join(errors)}")

    filtered.sort(key=lambda item: (str(item.get("created_at") or ""), int(item.get("id") or 0)), reverse=True)
    return filtered[:max_runs]


def fetch_run_jobs(
    repo: str,
    run_id: int,
    *,
    run_cmd: CommandRunner = _default_run_command,
) -> List[Dict[str, Any]]:
    """Fetch jobs for a single workflow run via ``/jobs?per_page=100``."""
    payload = _gh_json(f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100", run_cmd)
    if not isinstance(payload, Mapping):
        return []
    raw_jobs = payload.get("jobs")
    jobs = [job for job in raw_jobs if isinstance(job, dict)] if isinstance(raw_jobs, list) else []
    total_count = int(payload.get("total_count") or len(jobs))
    page = 2
    while len(jobs) < total_count and page <= 5:
        next_payload = _gh_json(f"repos/{repo}/actions/runs/{run_id}/jobs?per_page=100&page={page}", run_cmd)
        next_jobs = next_payload.get("jobs") if isinstance(next_payload, Mapping) else None
        if not isinstance(next_jobs, list) or not next_jobs:
            break
        jobs.extend(job for job in next_jobs if isinstance(job, dict))
        page += 1
    return jobs


def summarize_run(run: Mapping[str, Any], jobs: Sequence[Mapping[str, Any]]) -> Dict[str, Any]:
    """Compute exact pre-gate CI duration, classification, runner time, and critical path for a run."""
    run_created = parse_timestamp(run.get("created_at"))
    run_started = parse_timestamp(run.get("run_started_at")) or run_created
    run_updated = parse_timestamp(run.get("updated_at"))

    pre_gate_records: List[Dict[str, Any]] = []
    pre_gate_starts: List[datetime] = []
    pre_gate_ends: List[datetime] = []
    runner_seconds = 0.0

    for job in jobs:
        name = str(job.get("name") or "")
        if is_post_gate_job(name):
            continue
        status = str(job.get("status") or "")
        conclusion = str(job.get("conclusion") or "")
        ran = status == "completed" and conclusion not in ("skipped", "")
        start = parse_timestamp(job.get("started_at"))
        end = parse_timestamp(job.get("completed_at"))
        if not ran or start is None or end is None:
            continue
        duration = max(0.0, (end - start).total_seconds())
        runner_seconds += duration
        pre_gate_starts.append(start)
        pre_gate_ends.append(end)
        pre_gate_records.append(
            {
                "name": name,
                "ran": True,
                "started_at": _iso(start),
                "completed_at": _iso(end),
                "duration_seconds": duration,
            }
        )

    if pre_gate_starts and pre_gate_ends:
        effective_start = min(pre_gate_starts)
        effective_end = max(pre_gate_ends)
        wall_seconds = _seconds(effective_start, effective_end)
        queue_wait_seconds = _seconds(run_created, effective_start)
        run_kind = classify_run_jobs([rec["name"] for rec in pre_gate_records])
        crit_path = critical_path(pre_gate_records)
    else:
        effective_start = run_started
        effective_end = run_updated
        wall_seconds = _seconds(effective_start, effective_end)
        queue_wait_seconds = None
        run_kind = "fast_path"
        crit_path = []

    rounded_wall = round(wall_seconds, 1) if wall_seconds is not None else None
    rounded_runner = round(runner_seconds, 1)
    rounded_queue = round(queue_wait_seconds, 1) if queue_wait_seconds is not None else None

    return {
        "id": int(run.get("id") or 0),
        "run_number": int(run["run_number"]) if isinstance(run.get("run_number"), int) else None,
        "attempt": int(run.get("run_attempt") or 1),
        "event": str(run.get("event") or ""),
        "branch": str(run.get("head_branch") or ""),
        "sha": str(run.get("head_sha") or ""),
        "conclusion": str(run.get("conclusion") or ""),
        "run_kind": run_kind,
        "display_title": str(run.get("display_title") or run.get("name") or ""),
        "html_url": str(run.get("html_url") or ""),
        "created_at": _iso(run_created),
        "started_at": _iso(effective_start),
        "completed_at": _iso(effective_end),
        "wall_seconds": rounded_wall,
        "wall_human": format_badge_duration(rounded_wall),
        "runner_seconds": rounded_runner,
        "runner_human": format_duration(rounded_runner) if pre_gate_records else "-",
        "queue_wait_seconds": rounded_queue,
        "ran_jobs_count": len(pre_gate_records),
        "critical_path": crit_path,
    }


def _mean(values: Sequence[float]) -> Optional[float]:
    if not values:
        return None
    return round(sum(values) / float(len(values)), 1)


def _compute_trend(
    runs: Sequence[Mapping[str, Any]],
    *,
    window_size: int,
) -> Dict[str, Any]:
    """Compare the latest ``window_size`` runs against the preceding ``window_size`` runs."""
    durations = [float(r["wall_seconds"]) for r in runs if r.get("wall_seconds") is not None]
    current = durations[:window_size]
    previous = durations[window_size : window_size * 2]
    if not current or len(previous) < 2:
        return {
            "previous_avg_seconds": None,
            "previous_avg_human": "n/a",
            "delta_seconds": None,
            "delta_pct": None,
            "direction": "insufficient_data",
            "previous_sample_count": len(previous),
        }
    curr_avg = sum(current) / float(len(current))
    prev_avg = sum(previous) / float(len(previous))
    delta = round(curr_avg - prev_avg, 1)
    delta_pct = round(((curr_avg - prev_avg) / prev_avg) * 100.0, 1) if prev_avg > 0.0 else None
    if delta <= -30.0 or (delta_pct is not None and delta_pct <= -3.0):
        direction = "faster"
    elif delta >= 30.0 or (delta_pct is not None and delta_pct >= 3.0):
        direction = "slower"
    else:
        direction = "flat"
    return {
        "previous_avg_seconds": round(prev_avg, 1),
        "previous_avg_human": format_badge_duration(prev_avg),
        "delta_seconds": delta,
        "delta_pct": delta_pct,
        "direction": direction,
        "previous_sample_count": len(previous),
    }


def build_runtime_report(
    runs: Sequence[Mapping[str, Any]],
    *,
    repo: str = "",
    workflow: str = DEFAULT_WORKFLOW,
    window_size: int = DEFAULT_WINDOW_SIZE,
    generated_at: Optional[str] = None,
) -> Dict[str, Any]:
    """Aggregate rolling averages, min/max/median, and trend into the ``ci-runtime.json`` schema."""
    ordered = sorted(
        (dict(r) for r in runs),
        key=lambda r: (str(r.get("created_at") or r.get("started_at") or ""), int(r.get("id") or 0)),
        reverse=True,
    )
    valid_runs = [r for r in ordered if r.get("wall_seconds") is not None]
    code_runs = [r for r in valid_runs if r.get("run_kind") == "code_ci"]
    reuse_runs = [r for r in valid_runs if r.get("run_kind") == "reuse_publish"]
    fast_runs = [r for r in valid_runs if r.get("run_kind") == "fast_path"]

    if len(code_runs) >= window_size:
        headline_sample = code_runs[:window_size]
        sample_kind = "code_ci"
    elif valid_runs:
        headline_sample = valid_runs[:window_size]
        sample_kind = "all"
    else:
        headline_sample = []
        sample_kind = "none"

    headline_durations = [float(r["wall_seconds"]) for r in headline_sample]
    avg_last_5 = _mean(headline_durations)

    all_window_durations = [float(r["wall_seconds"]) for r in valid_runs[:window_size]]
    avg_all_last_5 = _mean(all_window_durations)

    code_window_durations = [float(r["wall_seconds"]) for r in code_runs[:window_size]]
    avg_code_last_5 = _mean(code_window_durations)

    history_pool = code_runs[:HISTORY_STATS_WINDOW] if code_runs else valid_runs[:HISTORY_STATS_WINDOW]
    history_kind = "code_ci" if code_runs else ("all" if valid_runs else "none")
    history_durations = [float(r["wall_seconds"]) for r in history_pool]
    min_seconds = round(min(history_durations), 1) if history_durations else None
    max_seconds = round(max(history_durations), 1) if history_durations else None
    median_seconds = round(float(statistics.median(history_durations)), 1) if history_durations else None

    latest_code = code_runs[0] if code_runs else None
    latest_code_seconds = float(latest_code["wall_seconds"]) if latest_code is not None else None

    trend_pool = code_runs if sample_kind == "code_ci" else valid_runs
    trend = _compute_trend(trend_pool, window_size=window_size)

    ts = generated_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    return {
        "schema_version": SCHEMA_VERSION,
        "generated_at": ts,
        "repo": repo,
        "workflow": workflow,
        "window_size": window_size,
        "avg_last_5_seconds": avg_last_5,
        "avg_last_5_human": format_badge_duration(avg_last_5),
        "sample_count": len(headline_sample),
        "sample_kind": sample_kind,
        "avg_code_last_5_seconds": avg_code_last_5,
        "avg_code_last_5_human": format_badge_duration(avg_code_last_5),
        "avg_all_last_5_seconds": avg_all_last_5,
        "avg_all_last_5_human": format_badge_duration(avg_all_last_5),
        "latest_code_run_seconds": latest_code_seconds,
        "latest_code_run_human": format_badge_duration(latest_code_seconds),
        "latest_code_run_number": latest_code.get("run_number") if latest_code else None,
        "latest_code_run_event": latest_code.get("event") if latest_code else None,
        "latest_code_run_conclusion": latest_code.get("conclusion") if latest_code else None,
        "min_seconds": min_seconds,
        "min_human": format_badge_duration(min_seconds),
        "max_seconds": max_seconds,
        "max_human": format_badge_duration(max_seconds),
        "median_seconds": median_seconds,
        "median_human": format_badge_duration(median_seconds),
        "history_sample_count": len(history_pool),
        "history_sample_kind": history_kind,
        "code_runs_count": len(code_runs),
        "fast_path_runs_count": len(fast_runs),
        "reuse_publish_runs_count": len(reuse_runs),
        "trend": trend,
        "thresholds_seconds": {
            "green_max": int(GREEN_MAX_SECONDS),
            "yellow_max": int(YELLOW_MAX_SECONDS),
        },
        "runs": ordered,
    }


def render_runtime_badge(report: Mapping[str, Any]) -> str:
    """Render ``ci-runtime.svg`` using the shared shields-style badge renderer."""
    raw_avg = report.get("avg_last_5_seconds")
    avg_seconds = float(raw_avg) if isinstance(raw_avg, (int, float)) else None
    value = format_badge_duration(avg_seconds)
    color = badge_color_for_seconds(avg_seconds)
    return render_svg_badge(BADGE_LABEL, value, color)


def _safe_url(raw: str) -> str:
    return raw if raw.startswith(("https://", "http://")) else ""


def _fmt_date(raw: str) -> str:
    if not raw:
        return "—"
    return raw[:16].replace("T", " ")


def _fmt_short_minutes(seconds: float) -> str:
    mins = seconds / 60.0
    if mins < 1.0:
        return f"{round(seconds)}s"
    if mins < 10.0:
        return f"{mins:.1f}m"
    return f"{round(mins)}m"


def _fmt_signed_delta(delta_seconds: Optional[float], delta_pct: Optional[float]) -> str:
    if delta_seconds is None:
        return ""
    sign = "-" if delta_seconds < 0 else "+"
    dur = format_duration(abs(delta_seconds))
    if delta_pct is not None:
        pct_sign = "+" if delta_pct > 0 else ""
        return f"{sign}{dur} ({pct_sign}{delta_pct:.1f}%) vs prev 5"
    return f"{sign}{dur} vs prev 5"


def _fmt_event_badge(event: str) -> str:
    if event == "push":
        cls = "b-push"
    elif event == "pull_request":
        cls = "b-pr"
    elif event == "merge_group":
        cls = "b-mq"
    else:
        cls = "b-other"
    return f'<span class="badge {cls}">{html.escape(event or "unknown")}</span>'


def _fmt_conclusion_badge(conclusion: str) -> str:
    lowered = conclusion.lower()
    if lowered == "success":
        cls = "b-ok"
    elif lowered in ("failure", "timed_out"):
        cls = "b-fail"
    else:
        cls = "b-warn"
    return f'<span class="badge {cls}">{html.escape(conclusion or "unknown")}</span>'


def _bar_fill_for_run(run: Mapping[str, Any]) -> str:
    if run.get("run_kind") != "code_ci":
        return "var(--fast-fill)"
    wall = float(run.get("wall_seconds") or 0.0)
    if wall <= GREEN_MAX_SECONDS:
        return "var(--good)"
    if wall <= YELLOW_MAX_SECONDS:
        return "var(--warn)"
    return "var(--bad)"


def _render_runtime_svg_chart(runs: Sequence[Mapping[str, Any]], *, window_size: int = DEFAULT_WINDOW_SIZE) -> str:
    """Render an inline SVG bar chart of recent CI durations with 15m target & rolling average."""
    plotted = [r for r in runs if r.get("wall_seconds") is not None][:MAX_CHART_RUNS]
    if not plotted:
        return "<p class='muted'>No completed CI runs recorded yet.</p>"

    chronological = list(reversed(plotted))
    durations = [float(r["wall_seconds"]) for r in chronological]
    raw_max = max(max(durations) * 1.15, GREEN_MAX_SECONDS * 1.25)
    step_sec = 600.0 if raw_max > 1800.0 else 300.0
    y_max = float(int((raw_max + step_sec - 1.0) // step_sec) * step_sec)
    if y_max <= 0.0:
        y_max = 1200.0

    plot_w = CHART_WIDTH - PAD_LEFT - PAD_RIGHT
    plot_h = CHART_HEIGHT - PAD_TOP - PAD_BOTTOM

    def y_for(val: float) -> float:
        clamped = max(0.0, min(val, y_max))
        return PAD_TOP + (1.0 - clamped / y_max) * plot_h

    grid_parts: List[str] = []
    tick_count = 4
    for i in range(tick_count + 1):
        val = (y_max * i) / float(tick_count)
        y = y_for(val)
        label = f"{round(val / 60.0)}m"
        grid_parts.append(
            f'<line x1="{PAD_LEFT}" y1="{y:.1f}" x2="{CHART_WIDTH - PAD_RIGHT}" y2="{y:.1f}" class="grid"/>'
            f'<text x="{PAD_LEFT - 8}" y="{y + 4:.1f}" text-anchor="end" class="axis">{html.escape(label)}</text>'
        )

    # Threshold reference lines (15m green target, and 25m yellow line when within scale).
    threshold_parts: List[str] = []
    y_green = y_for(GREEN_MAX_SECONDS)
    threshold_parts.append(
        f'<line x1="{PAD_LEFT}" y1="{y_green:.1f}" x2="{CHART_WIDTH - PAD_RIGHT}" y2="{y_green:.1f}" '
        'class="threshold-good"/>'
        f'<text x="{CHART_WIDTH - PAD_RIGHT - 4}" y="{y_green - 5:.1f}" text-anchor="end" '
        'fill="var(--good)" class="threshold-lbl">15m target</text>'
    )
    if y_max >= YELLOW_MAX_SECONDS + 120.0:
        y_yellow = y_for(YELLOW_MAX_SECONDS)
        threshold_parts.append(
            f'<line x1="{PAD_LEFT}" y1="{y_yellow:.1f}" x2="{CHART_WIDTH - PAD_RIGHT}" y2="{y_yellow:.1f}" '
            'class="threshold-warn"/>'
            f'<text x="{CHART_WIDTH - PAD_RIGHT - 4}" y="{y_yellow - 5:.1f}" text-anchor="end" '
            'fill="var(--warn)" class="threshold-lbl">25m</text>'
        )

    count = len(chronological)
    slot_w = plot_w / float(count)
    bar_w = max(10.0, min(36.0, slot_w * 0.66))
    baseline_y = y_for(0.0)
    bar_parts: List[str] = []
    trend_coords: List[Tuple[float, float]] = []
    code_window: List[float] = []

    for idx, run in enumerate(chronological):
        wall = float(run["wall_seconds"])
        center_x = PAD_LEFT + (idx + 0.5) * slot_w
        bar_x = center_x - bar_w / 2.0
        bar_y = y_for(wall)
        bar_h = max(2.0, baseline_y - bar_y)
        fill = _bar_fill_for_run(run)
        is_fast = run.get("run_kind") != "code_ci"
        stroke_attr = ' stroke="var(--fast-stroke)" stroke-width="1"' if is_fast else ""
        run_num = run.get("run_number")
        x_label = f"#{run_num}" if isinstance(run_num, int) else f"#{idx + 1}"
        kind = str(run.get("run_kind") or "fast_path")
        if kind == "code_ci":
            kind_label = "Code CI"
        elif kind == "reuse_publish":
            kind_label = "Reused MQ"
        else:
            kind_label = "Fast-path"
        tooltip = (
            f"{x_label} · {kind_label} · {run.get('event') or ''} · "
            f"{format_duration(wall)} · {run.get('conclusion') or ''}"
        )
        rect = (
            f'<rect x="{bar_x:.1f}" y="{bar_y:.1f}" width="{bar_w:.1f}" height="{bar_h:.1f}" '
            f'rx="3" fill="{fill}"{stroke_attr}><title>{html.escape(tooltip)}</title></rect>'
        )
        bar_parts.append(rect)
        bar_parts.append(
            f'<text x="{center_x:.1f}" y="{max(PAD_TOP - 4, bar_y - 5):.1f}" '
            f'text-anchor="middle" class="bar-lbl">{html.escape(_fmt_short_minutes(wall))}</text>'
        )
        if count <= 16 or idx % 2 == 0 or idx == count - 1:
            bar_parts.append(
                f'<text x="{center_x:.1f}" y="{CHART_HEIGHT - 14}" '
                f'text-anchor="middle" class="axis">{html.escape(x_label)}</text>'
            )

        if not is_fast:
            code_window.append(wall)
            recent_code = code_window[-window_size:]
            rolling_avg = sum(recent_code) / float(len(recent_code))
            trend_coords.append((center_x, y_for(rolling_avg)))

    trend_parts: List[str] = []
    if len(trend_coords) >= 2:
        pts = " ".join(f"{x:.1f},{y:.1f}" for x, y in trend_coords)
        trend_parts.append(f'<polyline points="{pts}" class="trend-line"/>')
        for x, y in trend_coords:
            trend_parts.append(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="3.2" class="trend-dot"/>')

    return (
        f'<svg viewBox="0 0 {CHART_WIDTH} {CHART_HEIGHT}" class="chart" role="img" '
        f'aria-label="Recent CI run wall-clock durations">'
        + "".join(grid_parts)
        + "".join(bar_parts)
        + "".join(threshold_parts)
        + "".join(trend_parts)
        + "</svg>"
    )


def render_runtime_html(report: Mapping[str, Any]) -> str:
    """Render the standalone static HTML dashboard for ``ci-runtime.html``."""
    runs: List[Dict[str, Any]] = list(report.get("runs") or [])
    window_size = int(report.get("window_size") or DEFAULT_WINDOW_SIZE)
    generated_at = str(report.get("generated_at") or "")
    repo = str(report.get("repo") or "")
    workflow = str(report.get("workflow") or DEFAULT_WORKFLOW)

    avg_last_5 = report.get("avg_last_5_seconds")
    avg_last_5_val = float(avg_last_5) if isinstance(avg_last_5, (int, float)) else None
    avg_last_5_human = str(report.get("avg_last_5_human") or format_badge_duration(avg_last_5_val))
    sample_count = int(report.get("sample_count") or 0)
    sample_kind = str(report.get("sample_kind") or "none")

    latest_code_val = report.get("latest_code_run_seconds")
    latest_code_human = str(
        report.get("latest_code_run_human")
        or format_badge_duration(float(latest_code_val) if isinstance(latest_code_val, (int, float)) else None)
    )
    latest_num = report.get("latest_code_run_number")
    latest_event = str(report.get("latest_code_run_event") or "")
    latest_conclusion = str(report.get("latest_code_run_conclusion") or "")

    min_human = str(report.get("min_human") or "n/a")
    max_human = str(report.get("max_human") or "n/a")
    median_human = str(report.get("median_human") or "n/a")
    hist_count = int(report.get("history_sample_count") or 0)
    hist_kind = str(report.get("history_sample_kind") or "none")

    avg_all_human = str(report.get("avg_all_last_5_human") or "n/a")
    code_count = int(report.get("code_runs_count") or 0)
    fast_count = int(report.get("fast_path_runs_count") or 0)
    reuse_count = int(report.get("reuse_publish_runs_count") or 0)

    raw_trend = report.get("trend")
    trend: Mapping[str, Any] = raw_trend if isinstance(raw_trend, Mapping) else {}
    trend_text = _fmt_signed_delta(
        float(trend["delta_seconds"]) if isinstance(trend.get("delta_seconds"), (int, float)) else None,
        float(trend["delta_pct"]) if isinstance(trend.get("delta_pct"), (int, float)) else None,
    )

    sample_desc = (
        f"{sample_count} code CI runs"
        if sample_kind == "code_ci"
        else (f"{sample_count} completed runs (fallback)" if sample_kind == "all" else "No completed runs yet")
    )
    avg_sub = f"{sample_desc} · {trend_text}" if trend_text else f"{sample_desc} · target ≤ 15m"
    latest_sub_parts = []
    if isinstance(latest_num, int):
        latest_sub_parts.append(f"#{latest_num}")
    if latest_event:
        latest_sub_parts.append(latest_event)
    if latest_conclusion:
        latest_sub_parts.append(latest_conclusion)
    latest_sub = " · ".join(latest_sub_parts) if latest_sub_parts else "No code CI runs in history"
    minmax_val = f"{min_human} / {max_human}" if hist_count > 0 else "n/a"
    hist_label = "code CI" if hist_kind == "code_ci" else "all"
    minmax_sub = (
        f"Median {median_human} across {hist_count} {hist_label} run(s)" if hist_count > 0 else "No completed runs yet"
    )
    all_runs_sub = (
        f"{code_count} code CI · {reuse_count} reused MQ · {fast_count} fast-path in history"
        if reuse_count > 0
        else f"{code_count} code CI · {fast_count} fast-path in history"
    )

    kpis_html = (
        '<section class="kpis">'
        f'<div class="kpi"><div class="kpi-val {_tone_class_for_seconds(avg_last_5_val)}">'
        f"{html.escape(avg_last_5_human)}</div>"
        f'<div class="kpi-label">Avg CI Time (Last {window_size} Code Runs)</div>'
        f'<div class="kpi-sub">{html.escape(avg_sub)}</div></div>'
        f'<div class="kpi"><div class="kpi-val">{html.escape(latest_code_human)}</div>'
        '<div class="kpi-label">Latest Code CI Run</div>'
        f'<div class="kpi-sub">{html.escape(latest_sub)}</div></div>'
        f'<div class="kpi"><div class="kpi-val">{html.escape(minmax_val)}</div>'
        f'<div class="kpi-label">Fastest / Slowest (Last {HISTORY_STATS_WINDOW})</div>'
        f'<div class="kpi-sub">{html.escape(minmax_sub)}</div></div>'
        f'<div class="kpi"><div class="kpi-val">{html.escape(avg_all_human)}</div>'
        '<div class="kpi-label">All-Runs Avg (incl. fast-path)</div>'
        f'<div class="kpi-sub">{html.escape(all_runs_sub)}</div></div>'
        "</section>"
    )

    chart_svg = _render_runtime_svg_chart(runs, window_size=window_size)
    chart_section = (
        "<h2>Recent CI Duration Trend</h2>"
        '<section class="chart-card">'
        '<div class="legend">'
        '<span class="legend-item"><span class="swatch" style="background:var(--good)"></span>Code CI (≤15m)</span>'
        '<span class="legend-item"><span class="swatch" style="background:var(--warn)"></span>Code CI (15-25m)</span>'
        '<span class="legend-item"><span class="swatch" style="background:var(--bad)"></span>Code CI (&gt;25m)</span>'
        '<span class="legend-item"><span class="swatch" '
        'style="background:var(--fast-fill);border:1px solid var(--fast-stroke)"></span>'
        "Fast-path / Reused MQ</span>"
        '<span class="legend-item"><span class="swatch-line"></span>15m target</span>'
        '<span class="legend-item"><span class="swatch-trend"></span>Rolling 5-run code avg</span>'
        "</div>"
        f"{chart_svg}"
        "</section>"
    )

    if runs:
        table_rows: List[str] = []
        for run in runs:
            run_num = run.get("run_number")
            run_label = f"#{run_num}" if isinstance(run_num, int) else f"#{run.get('id') or '—'}"
            url = _safe_url(str(run.get("html_url") or ""))
            run_link = (
                f'<a href="{html.escape(url, quote=True)}"><strong>{html.escape(run_label)}</strong></a>'
                if url
                else f"<strong>{html.escape(run_label)}</strong>"
            )
            action_link = f'<a href="{html.escape(url, quote=True)}">Run ↗</a>' if url else "—"
            kind = str(run.get("run_kind") or "fast_path")
            if kind == "code_ci":
                kind_badge = '<span class="badge b-code">Code CI</span>'
            elif kind == "reuse_publish":
                kind_badge = '<span class="badge b-mq">Reused MQ</span>'
            else:
                kind_badge = '<span class="badge b-fast">Fast-path</span>'
            title = str(run.get("display_title") or "")
            branch = str(run.get("branch") or "")
            jobs_count = int(run.get("ran_jobs_count") or 0)
            jobs_sub = f"{jobs_count} job(s)" if jobs_count else "run timestamps"
            wall_text = str(run.get("wall_human") or format_badge_duration(run.get("wall_seconds")))
            runner_text = str(run.get("runner_human") or "-")
            started = _fmt_date(str(run.get("started_at") or run.get("created_at") or ""))
            table_rows.append(
                "<tr>"
                f"<td style='white-space:nowrap'>{run_link}<span class='sub'>{html.escape(started)} UTC</span></td>"
                f"<td>{_fmt_event_badge(str(run.get('event') or ''))}</td>"
                f"<td class='title-cell'>{html.escape(title or '—')}"
                f"<span class='sub'><code>{html.escape(branch or '—')}</code></span></td>"
                f"<td>{kind_badge}</td>"
                f"<td class='num'><strong>{html.escape(wall_text)}</strong>"
                f"<span class='sub'>{html.escape(jobs_sub)}</span></td>"
                f"<td class='num'>{html.escape(runner_text)}</td>"
                f"<td>{_fmt_conclusion_badge(str(run.get('conclusion') or ''))}</td>"
                f"<td style='white-space:nowrap'>{action_link}</td>"
                "</tr>"
            )
        runs_section = (
            "<h2>Recent Completed CI Runs</h2>"
            '<div class="table-wrap"><table><thead><tr>'
            "<th>Run</th><th>Event</th><th>Title / Branch</th><th>Type</th>"
            "<th class='num'>Wall Clock</th><th class='num'>Runner Time</th>"
            "<th>Status</th><th>Link</th>"
            "</tr></thead><tbody>" + "".join(table_rows) + "</tbody></table></div>"
        )
    else:
        runs_section = "<h2>Recent Completed CI Runs</h2><p class='meta'>No completed CI runs recorded yet.</p>"

    nav = (
        "<nav>"
        "<a href='./'>Allure 3</a>"
        "<a href='./flakiness.html'>Flakiness</a>"
        "<a href='./test-roi.html'>Test ROI</a>"
        "<strong>CI Runtime</strong>"
        "<a href='./benchmarks.html'>Benchmarks</a>"
        "<a href='./macrobenchmarks.html'>Macrobenchmarks</a>"
        "<a href='./traces/'>Traces</a>"
        f"<a href='./{JSON_FILENAME}'>JSON</a>"
        "</nav>"
    )
    meta_parts = [f"Workflow <code>{html.escape(workflow)}</code>"]
    if repo and "{" not in repo:
        meta_parts.append(f"Repo <code>{html.escape(repo)}</code>")
    meta_parts.append(f"Updated {html.escape(_fmt_date(generated_at))} UTC")

    return (
        '<!doctype html><html lang="en"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        "<title>CI Runtime Dashboard</title>"
        f"<style>{PAGE_CSS}</style></head><body><main>"
        f"{nav}"
        "<h1>CI Runtime Dashboard</h1>"
        f"<p class='meta'>{' · '.join(meta_parts)}</p>"
        "<div class='note'>"
        "<strong>How CI wall clock is measured:</strong> Computed as <code>max(completed_at) - min(started_at)</code> "
        "across ran jobs up through <code>All Required CI Checks</code>. Post-gate jobs "
        "(<code>GitHub Pages</code>, <code>Release</code>, <code>CI Timing Report</code>) and "
        "<code>main</code> concurrency-queue wait time are excluded so <code>push</code>, "
        "<code>pull_request</code>, and <code>merge_group</code> runs are apples-to-apples. "
        "Badge thresholds: green ≤ 15m, yellow ≤ 25m, red &gt; 25m."
        "</div>"
        f"{kpis_html}"
        f"{chart_section}"
        f"{runs_section}"
        "</main></body></html>\n"
    )


def write_runtime_outputs(report: Mapping[str, Any], output_dir: Path) -> Tuple[Path, Path, Path]:
    """Write ``ci-runtime.json``, ``ci-runtime.html``, and ``ci-runtime.svg`` into ``output_dir``."""
    output_dir.mkdir(parents=True, exist_ok=True)
    json_path = output_dir / JSON_FILENAME
    html_path = output_dir / HTML_FILENAME
    badge_path = output_dir / BADGE_FILENAME

    json_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    html_path.write_text(render_runtime_html(report), encoding="utf-8")
    badge_path.write_text(render_runtime_badge(report), encoding="utf-8")
    return json_path, html_path, badge_path


def copy_runtime_into_pages_dir(output_dir: Path, pages_dir: Path) -> None:
    """Copy ``ci-runtime.json``, ``ci-runtime.html``, and ``badges/ci-runtime.svg`` into ``pages_dir``."""
    pages_dir.mkdir(parents=True, exist_ok=True)
    for filename in (JSON_FILENAME, HTML_FILENAME):
        src = output_dir / filename
        if src.is_file():
            shutil.copy2(src, pages_dir / filename)
    badge_src = output_dir / BADGE_FILENAME
    if badge_src.is_file():
        badges_dir = pages_dir / "badges"
        badges_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(badge_src, badges_dir / BADGE_FILENAME)


def load_fallback_report(pages_url: str, *, fetch_text: TextFetcher = _default_fetch_text) -> Optional[Dict[str, Any]]:
    """Fetch previously published ``ci-runtime.json`` from GitHub Pages when the API is unavailable."""
    if not pages_url:
        return None
    url = f"{pages_url.rstrip('/')}/{JSON_FILENAME}"
    raw = fetch_text(url)
    if not raw:
        return None
    try:
        parsed = json.loads(raw)
    except ValueError:
        return None
    if not isinstance(parsed, dict) or not isinstance(parsed.get("runs"), list):
        return None
    return parsed


def collect_runtime_report(
    repo: str,
    *,
    workflow: str = DEFAULT_WORKFLOW,
    workflows: Optional[Sequence[str]] = None,
    max_runs: int = DEFAULT_MAX_RUNS,
    max_job_fetches: int = DEFAULT_MAX_JOB_FETCHES,
    window_size: int = DEFAULT_WINDOW_SIZE,
    exclude_run_id: str = "",
    run_cmd: CommandRunner = _default_run_command,
) -> Dict[str, Any]:
    """Fetch completed CI runs and their jobs, then build the aggregated runtime report."""
    target_workflows = normalize_workflows(workflow=workflow, workflows=workflows)
    candidates = fetch_completed_runs(
        repo,
        workflow=workflow,
        workflows=target_workflows,
        max_runs=max_runs,
        exclude_run_id=exclude_run_id,
        run_cmd=run_cmd,
    )
    summarized: List[Dict[str, Any]] = []
    job_errors = 0
    fetch_limit = max(0, min(len(candidates), max_job_fetches))
    for run in candidates[:fetch_limit]:
        run_id = int(run.get("id") or 0)
        if run_id <= 0:
            continue
        try:
            jobs = fetch_run_jobs(repo, run_id, run_cmd=run_cmd)
        except RuntimeError as exc:
            job_errors += 1
            print(f"WARNING: skipping run {run_id} after job fetch error: {exc}", file=sys.stderr)
            continue
        summarized.append(summarize_run(run, jobs))

    if fetch_limit > 0 and not summarized and job_errors == fetch_limit:
        raise RuntimeError(f"Failed fetching jobs for all {fetch_limit} candidate CI runs.")

    return build_runtime_report(
        summarized,
        repo=repo,
        workflow=", ".join(target_workflows),
        window_size=window_size,
    )


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY") or GH_CURRENT_REPO,
        help="owner/repo (defaults to $GITHUB_REPOSITORY or current checkout).",
    )
    parser.add_argument(
        "--workflow",
        action="append",
        default=None,
        help=(
            f"Workflow filename(s) to query (repeatable or comma-separated; default: {', '.join(DEFAULT_WORKFLOWS)})."
        ),
    )
    parser.add_argument(
        "--output-dir",
        default=DEFAULT_OUTPUT_DIR,
        help=f"Output directory for {BADGE_FILENAME}, {JSON_FILENAME}, and {HTML_FILENAME}.",
    )
    parser.add_argument(
        "--max-runs",
        type=int,
        default=DEFAULT_MAX_RUNS,
        help=f"Maximum candidate completed runs to query (default: {DEFAULT_MAX_RUNS}).",
    )
    parser.add_argument(
        "--max-job-fetches",
        type=int,
        default=DEFAULT_MAX_JOB_FETCHES,
        help=f"Maximum runs for which /jobs is fetched (default: {DEFAULT_MAX_JOB_FETCHES}).",
    )
    parser.add_argument(
        "--window-size",
        type=int,
        default=DEFAULT_WINDOW_SIZE,
        help=f"Rolling average window size (default: {DEFAULT_WINDOW_SIZE}).",
    )
    parser.add_argument(
        "--exclude-run-id",
        default="",
        help="Optional workflow run ID to exclude (for example, the currently running workflow).",
    )
    parser.add_argument(
        "--pages-url",
        default=os.environ.get("CI_RUNTIME_PAGES_URL") or "",
        help="Optional GitHub Pages base URL used to preserve previous ci-runtime.json if GitHub API fails.",
    )
    parser.add_argument(
        "--copy-into-pages-dir",
        default="",
        help=(
            "Optional staged Pages directory to copy ci-runtime.json, ci-runtime.html, and badges/ci-runtime.svg into."
        ),
    )
    return parser


def main(
    argv: Optional[Sequence[str]] = None,
    *,
    run_cmd: CommandRunner = _default_run_command,
    fetch_text: TextFetcher = _default_fetch_text,
) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    try:
        report = collect_runtime_report(
            args.repo,
            workflows=normalize_workflows(workflows=args.workflow),
            max_runs=max(1, args.max_runs),
            max_job_fetches=max(1, args.max_job_fetches),
            window_size=max(1, args.window_size),
            exclude_run_id=args.exclude_run_id,
            run_cmd=run_cmd,
        )
    except RuntimeError as exc:
        fallback = load_fallback_report(args.pages_url, fetch_text=fetch_text)
        if fallback is None:
            print(f"ERROR: failed collecting CI runtime metrics: {exc}", file=sys.stderr)
            return 1
        print(
            f"WARNING: GitHub API failed ({exc}); preserving previous CI runtime report from {args.pages_url}.",
            file=sys.stderr,
        )
        report = fallback

    out_dir = Path(args.output_dir)
    write_runtime_outputs(report, out_dir)
    if args.copy_into_pages_dir:
        copy_runtime_into_pages_dir(out_dir, Path(args.copy_into_pages_dir))

    print(
        f"Wrote CI runtime dashboard & badge to {out_dir} "
        f"(avg={report.get('avg_last_5_human', 'n/a')} over {report.get('sample_count', 0)} "
        f"{report.get('sample_kind', 'none')} runs, {len(report.get('runs') or [])} total runs)."
    )
    return 0
