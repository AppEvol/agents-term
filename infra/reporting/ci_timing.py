"""Collect where a GitHub Actions run spent its time and write it as JSON and Markdown.

Reads the run and its jobs (with steps) from the GitHub API through ``gh api``, then writes:

* ``timing.json``: every job and step with start/end timestamps, queue time, duration and the
  offset from the start of the run, plus totals per job and per step name.
* ``summary.md``: a Mermaid Gantt chart of the jobs and tables of the slowest jobs and steps,
  also appended to ``$GITHUB_STEP_SUMMARY`` when that is set.

It runs as the last job of CI, and can be pointed at any past run from a checkout:
``python3 -m infra ci-timing --run-id <id>``.
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence

SCHEMA_VERSION = 1
DEFAULT_OUTPUT_DIR = "ci-timing"
# gh fills {owner}/{repo} in from the repository of the current checkout.
GH_CURRENT_REPO = "{owner}/{repo}"
SLOWEST_STEPS_IN_SUMMARY = 20
# A job that starts within this many seconds of another job finishing is taken to have waited on it.
CRITICAL_PATH_MAX_GAP_SECONDS = 60

CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]


def _default_run_command(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def parse_timestamp(raw: Any) -> Optional[datetime]:
    """Parse a GitHub ISO-8601 timestamp (``2026-11-29T10:00:00Z``) into an aware datetime."""
    if not isinstance(raw, str) or not raw:
        return None
    try:
        parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
    except ValueError:
        return None
    return parsed if parsed.tzinfo else parsed.replace(tzinfo=timezone.utc)


def _seconds(start: Optional[datetime], end: Optional[datetime]) -> Optional[float]:
    if start is None or end is None:
        return None
    return max(0.0, (end - start).total_seconds())


def _gh_json(path: str, run_cmd: CommandRunner, *, paginate: bool = False) -> Any:
    cmd = ["gh", "api"]
    if paginate:
        cmd += ["--paginate", "--slurp"]
    cmd.append(path)
    proc = run_cmd(cmd)
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"gh api {path} failed: {detail}")
    try:
        return json.loads(proc.stdout or "null")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from gh api {path}: {exc}") from exc


def fetch_run(repo: str, run_id: str, run_cmd: CommandRunner) -> Dict[str, Any]:
    run = _gh_json(f"repos/{repo}/actions/runs/{run_id}", run_cmd)
    if not isinstance(run, dict):
        raise RuntimeError(f"Unexpected response for run {run_id}")
    return run


def fetch_jobs(repo: str, run_id: str, attempt: int, run_cmd: CommandRunner) -> List[Dict[str, Any]]:
    pages = _gh_json(f"repos/{repo}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100", run_cmd, paginate=True)
    if isinstance(pages, dict):
        pages = [pages]
    jobs: List[Dict[str, Any]] = []
    for page in pages if isinstance(pages, list) else []:
        if isinstance(page, dict):
            jobs.extend(job for job in page.get("jobs") or [] if isinstance(job, dict))
    return jobs


def _iso(value: Optional[datetime]) -> Optional[str]:
    return value.isoformat().replace("+00:00", "Z") if value else None


def critical_path(jobs: List[Dict[str, Any]]) -> List[str]:
    """Return the names of the chain of jobs that decided the run's wall clock, first job first.

    The API does not return ``needs:``, so this walks back from the job that finished last: each
    job's predecessor is the job that finished most recently before it started, if that was no
    more than ``CRITICAL_PATH_MAX_GAP_SECONDS`` earlier (jobs start a few seconds after their
    dependencies finish).
    """
    spans = []
    for job in jobs:
        start = parse_timestamp(job.get("started_at"))
        end = parse_timestamp(job.get("completed_at"))
        if job.get("ran") and start and end:
            spans.append((start, end, job["name"]))
    if not spans:
        return []
    current = max(spans, key=lambda span: span[1])
    chain = [current]
    while True:
        start = current[0]
        before = [span for span in spans if span[1] <= start and span not in chain]
        if not before:
            break
        previous = max(before, key=lambda span: span[1])
        if (start - previous[1]).total_seconds() > CRITICAL_PATH_MAX_GAP_SECONDS:
            break
        chain.append(previous)
        current = previous
    return [span[2] for span in reversed(chain)]


def build_timing(run: Dict[str, Any], jobs: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Turn the API payloads into the ``timing.json`` document."""
    run_created = parse_timestamp(run.get("created_at"))
    run_started = parse_timestamp(run.get("run_started_at")) or run_created

    job_records: List[Dict[str, Any]] = []
    for job in jobs:
        created = parse_timestamp(job.get("created_at"))
        started = parse_timestamp(job.get("started_at"))
        completed = parse_timestamp(job.get("completed_at"))
        ran = job.get("conclusion") != "skipped" and job.get("status") == "completed"
        steps = []
        for step in job.get("steps") or []:
            if not isinstance(step, dict):
                continue
            step_start = parse_timestamp(step.get("started_at"))
            step_end = parse_timestamp(step.get("completed_at"))
            steps.append(
                {
                    "number": step.get("number"),
                    "name": step.get("name") or "",
                    "status": step.get("status"),
                    "conclusion": step.get("conclusion"),
                    "started_at": _iso(step_start),
                    "completed_at": _iso(step_end),
                    "duration_seconds": _seconds(step_start, step_end),
                    "offset_seconds": _seconds(run_started, step_start),
                }
            )
        job_records.append(
            {
                "id": job.get("id"),
                "name": job.get("name") or "",
                "status": job.get("status"),
                "conclusion": job.get("conclusion"),
                "ran": ran,
                "runner_name": job.get("runner_name"),
                "labels": job.get("labels") or [],
                "html_url": job.get("html_url"),
                "created_at": _iso(created),
                "started_at": _iso(started),
                "completed_at": _iso(completed),
                "queue_seconds": _seconds(created, started) if ran else None,
                "duration_seconds": _seconds(started, completed) if ran else None,
                "offset_seconds": _seconds(run_started, started) if ran else None,
                "steps": steps,
            }
        )

    finished = [parse_timestamp(j["completed_at"]) for j in job_records if j["ran"]]
    run_completed = max((t for t in finished if t), default=None)
    ran_jobs = [j for j in job_records if j["ran"]]

    by_step: Dict[str, Dict[str, Any]] = {}
    for job in ran_jobs:
        for step in job["steps"]:
            if step["duration_seconds"] is None:
                continue
            entry = by_step.setdefault(step["name"], {"name": step["name"], "total_seconds": 0.0, "count": 0})
            entry["total_seconds"] += step["duration_seconds"]
            entry["count"] += 1

    return {
        "schema_version": SCHEMA_VERSION,
        "run": {
            "id": run.get("id"),
            "attempt": run.get("run_attempt"),
            "name": run.get("name"),
            "event": run.get("event"),
            "branch": run.get("head_branch"),
            "sha": run.get("head_sha"),
            "html_url": run.get("html_url"),
            "created_at": _iso(run_created),
            "started_at": _iso(run_started),
            "completed_at": _iso(run_completed),
            "wall_seconds": _seconds(run_started, run_completed),
            "runner_seconds": sum(j["duration_seconds"] or 0.0 for j in ran_jobs),
            "queue_seconds": sum(j["queue_seconds"] or 0.0 for j in ran_jobs),
        },
        "jobs": job_records,
        "critical_path": critical_path(job_records),
        "step_totals": sorted(by_step.values(), key=lambda e: -e["total_seconds"]),
    }


def format_duration(seconds: Optional[float]) -> str:
    if seconds is None:
        return "-"
    total = round(seconds)
    minutes, secs = divmod(total, 60)
    return f"{minutes}m {secs:02d}s" if minutes else f"{secs}s"


def _mermaid_label(name: str) -> str:
    # ':' separates a Gantt task's name from its data, '#' and ';' start comments/statements.
    cleaned = name.replace(":", " -").replace("#", "").replace(";", ",").strip()
    return cleaned or "(unnamed)"


def _md_cell(text: str) -> str:
    return text.replace("|", "\\|")


def render_markdown(timing: Dict[str, Any]) -> str:
    run = timing["run"]
    ran_jobs = [j for j in timing["jobs"] if j["ran"] and j["started_at"] and j["completed_at"]]
    lines = [
        "## CI timing: where the time went",
        "",
        f"Wall clock **{format_duration(run['wall_seconds'])}**, "
        f"runner time **{format_duration(run['runner_seconds'])}** over {len(ran_jobs)} jobs, "
        f"queued **{format_duration(run['queue_seconds'])}** in total. "
        "Full job and step data: the `ci-timing` artifact (`timing.json`).",
        "",
    ]
    if timing["critical_path"]:
        durations = {j["name"]: j["duration_seconds"] for j in ran_jobs}
        chain = " → ".join(f"{name} ({format_duration(durations.get(name))})" for name in timing["critical_path"])
        lines += [f"Critical path (likely): {chain}", ""]
    if ran_jobs:
        lines += ["```mermaid", "gantt", "  dateFormat X", "  axisFormat %H:%M", "  section Jobs"]
        for job in sorted(ran_jobs, key=lambda j: j["started_at"]):
            start = parse_timestamp(job["started_at"])
            end = parse_timestamp(job["completed_at"])
            if start is None or end is None:
                continue
            start_ts = int(start.timestamp())
            end_ts = max(int(end.timestamp()), start_ts + 1)
            tag = "crit, " if job["conclusion"] not in ("success", "skipped") else ""
            lines.append(f"  {_mermaid_label(job['name'])} :{tag}{start_ts}, {end_ts}")
        lines += ["```", ""]

        lines += ["### Jobs by duration", "", "| Job | Result | Queued | Ran | Starts at |", "|---|---|---|---|---|"]
        for job in sorted(ran_jobs, key=lambda j: -(j["duration_seconds"] or 0)):
            lines.append(
                f"| {_md_cell(job['name'])} | {job['conclusion']} | {format_duration(job['queue_seconds'])} "
                f"| {format_duration(job['duration_seconds'])} | +{format_duration(job['offset_seconds'])} |"
            )
        lines.append("")

    steps = [(job["name"], step) for job in ran_jobs for step in job["steps"] if step["duration_seconds"] is not None]
    if steps:
        steps.sort(key=lambda item: -item[1]["duration_seconds"])
        lines += [
            f"### Slowest {min(len(steps), SLOWEST_STEPS_IN_SUMMARY)} steps",
            "",
            "| Step | Job | Took |",
            "|---|---|---|",
        ]
        for job_name, step in steps[:SLOWEST_STEPS_IN_SUMMARY]:
            lines.append(
                f"| {_md_cell(step['name'])} | {_md_cell(job_name)} | {format_duration(step['duration_seconds'])} |"
            )
        lines.append("")

    repeated = [entry for entry in timing["step_totals"] if entry["count"] > 1][:10]
    if repeated:
        lines += [
            "### Steps repeated across jobs (total time)",
            "",
            "| Step | Jobs | Total |",
            "|---|---|---|",
        ]
        for entry in repeated:
            lines.append(
                f"| {_md_cell(entry['name'])} | {entry['count']} | {format_duration(entry['total_seconds'])} |"
            )
        lines.append("")
    return "\n".join(lines)


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY") or GH_CURRENT_REPO,
        help="owner/repo (defaults to $GITHUB_REPOSITORY, then the repository of the current checkout).",
    )
    parser.add_argument("--run-id", default=os.environ.get("GITHUB_RUN_ID", ""), help="Workflow run id.")
    parser.add_argument(
        "--attempt",
        default=os.environ.get("GITHUB_RUN_ATTEMPT", ""),
        help="Run attempt (defaults to $GITHUB_RUN_ATTEMPT, then the run's latest attempt).",
    )
    parser.add_argument("--output-dir", default=DEFAULT_OUTPUT_DIR, help="Where to write timing.json and summary.md.")
    parser.add_argument(
        "--step-summary",
        default=os.environ.get("GITHUB_STEP_SUMMARY", ""),
        help="Markdown file to append the summary to (defaults to $GITHUB_STEP_SUMMARY).",
    )
    return parser


def main(argv: Optional[Sequence[str]] = None, *, run_cmd: CommandRunner = _default_run_command) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    if not args.run_id:
        print("ERROR: --run-id or GITHUB_RUN_ID is required.", file=sys.stderr)
        return 2
    raw_attempt = str(args.attempt or "").strip()
    if not raw_attempt:
        attempt_override = 0
    else:
        try:
            attempt_override = int(raw_attempt)
        except ValueError:
            attempt_override = -1
        if attempt_override < 0:
            print(
                f"ERROR: --attempt / GITHUB_RUN_ATTEMPT must be a non-negative integer (got {raw_attempt!r}).",
                file=sys.stderr,
            )
            return 2
    try:
        run = fetch_run(args.repo, args.run_id, run_cmd)
        attempt = attempt_override or int(run.get("run_attempt") or 1)
        jobs = fetch_jobs(args.repo, args.run_id, attempt, run_cmd)
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    timing = build_timing(run, jobs)
    markdown = render_markdown(timing)
    out_dir = Path(args.output_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    (out_dir / "timing.json").write_text(json.dumps(timing, indent=2) + "\n", encoding="utf-8")
    (out_dir / "summary.md").write_text(markdown + "\n", encoding="utf-8")
    if args.step_summary:
        summary_path = Path(args.step_summary)
        summary_path.parent.mkdir(parents=True, exist_ok=True)
        with summary_path.open("a", encoding="utf-8") as handle:
            handle.write(markdown + "\n")
    print(f"Wrote {out_dir / 'timing.json'} and {out_dir / 'summary.md'}")
    return 0
