"""Sync CI test outcomes from GitHub Actions runs into a persistent Test ROI ledger and HTML dashboard."""

from __future__ import annotations

import argparse
import concurrent.futures
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence, Set, Tuple

from infra.reporting.badges import render_svg_badge
from infra.reporting.merger import merge_results
from infra.reporting.metrics import format_duration_ms
from infra.reporting.outcomes import OUTCOMES_FILENAME, extract_run_outcomes, parse_pr_number
from infra.reporting.pages_site import download_and_unpack_pages_bundle
from infra.reporting.test_roi import (
    build_roi_report,
    empty_state,
    format_catch_events_jsonl,
    ingest_outcomes,
    normalize_state,
)
from infra.reporting.test_roi_page import write_test_roi_page

DEFAULT_WORKFLOW = "ci.yml"
DEFAULT_WORKFLOWS: Tuple[str, ...] = ("batch_submit_queue.yml", "main_release.yml", "ci.yml")
DEFAULT_OUTPUT_DIR = "test-roi-results"
DEFAULT_MAX_RUNS = 50
DEFAULT_MAX_PAGES = 3
OUTCOMES_ARTIFACT_NAME = "test-outcomes"
GH_CURRENT_REPO = "{owner}/{repo}"

STATE_FILENAME = "test-roi-state.json"
REPORT_FILENAME = "test-roi.json"
EVENTS_JSONL_FILENAME = "bug-catches.jsonl"
HTML_FILENAME = "test-roi.html"
BADGE_FILENAME = "bug-catches.svg"

TRACKED_EVENTS = ("pull_request", "merge_group", "push", "workflow_dispatch")
SKIPPED_CONCLUSIONS = ("cancelled", "action_required", "skipped")
BACKFILL_DOWNLOAD_WORKERS = 4

CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
BytesCommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
TextFetcher = Callable[[str], Optional[str]]


def _default_run_text(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def _default_run_bytes(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, check=False)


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


def _gh_download_zip(repo: str, artifact_id: int, run_bytes: BytesCommandRunner) -> bytes:
    path = f"repos/{repo}/actions/artifacts/{artifact_id}/zip"
    proc = run_bytes(["gh", "api", path])
    if proc.returncode != 0:
        stderr = proc.stderr.decode("utf-8", errors="replace") if isinstance(proc.stderr, bytes) else str(proc.stderr)
        raise RuntimeError(f"gh api {path} failed: {stderr.strip()}")
    if not isinstance(proc.stdout, bytes) or not proc.stdout:
        raise RuntimeError(f"Empty zip payload from gh api {path}")
    return proc.stdout


def load_remote_state(pages_url: str, *, fetch_text: TextFetcher = _default_fetch_text) -> Dict[str, Any]:
    """Fetch and normalize ``test-roi-state.json`` from GitHub Pages (best-effort)."""
    if not pages_url:
        return empty_state()
    url = f"{pages_url.rstrip('/')}/{STATE_FILENAME}"
    raw = fetch_text(url)
    if not raw:
        print(f"No existing Test ROI state at {url} (starting fresh).")
        return empty_state()
    try:
        parsed = json.loads(raw)
    except ValueError:
        print(f"Ignoring invalid JSON at {url} (starting fresh).")
        return empty_state()
    state = normalize_state(parsed)
    print(f"Restored Test ROI state from {url} ({len(state['ingested_runs'])} runs ingested).")
    return state


def load_local_state(path: Optional[Path]) -> Dict[str, Any]:
    """Load and normalize ``test-roi-state.json`` from a local file if it exists."""
    if path is None or not path.is_file():
        return empty_state()
    try:
        parsed = json.loads(path.read_text(encoding="utf-8"))
    except ValueError:
        return empty_state()
    return normalize_state(parsed)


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


def fetch_recent_runs(
    repo: str,
    *,
    workflow: str = DEFAULT_WORKFLOW,
    workflows: Optional[Sequence[str]] = None,
    max_pages: int = DEFAULT_MAX_PAGES,
    run_cmd: CommandRunner = _default_run_text,
) -> List[Dict[str, Any]]:
    """Fetch recent completed workflow runs across one or more workflow files, deduped and sorted newest-first."""
    target_workflows = normalize_workflows(workflow=workflow, workflows=workflows)
    runs: List[Dict[str, Any]] = []
    seen_ids: Set[int] = set()
    errors: List[str] = []
    succeeded = 0

    for wf in target_workflows:
        wf_runs: List[Dict[str, Any]] = []
        try:
            for page in range(1, max(1, max_pages) + 1):
                payload = _gh_json(
                    f"repos/{repo}/actions/workflows/{wf}/runs?per_page=100&status=completed&page={page}",
                    run_cmd,
                )
                batch = payload.get("workflow_runs") if isinstance(payload, Mapping) else None
                if not isinstance(batch, list) or not batch:
                    break
                for item in batch:
                    if not isinstance(item, dict):
                        continue
                    if item.get("event") not in TRACKED_EVENTS:
                        continue
                    if item.get("conclusion") in SKIPPED_CONCLUSIONS:
                        continue
                    wf_runs.append(item)
                if len(batch) < 100:
                    break
        except RuntimeError as exc:
            errors.append(f"{wf}: {exc}")
            if not _is_not_found_error(str(exc)):
                print(f"Warning: failed fetching runs for workflow {wf}: {exc}", file=sys.stderr)
            continue
        succeeded += 1
        for item in wf_runs:
            run_id = int(item.get("id") or 0)
            if run_id > 0:
                if run_id in seen_ids:
                    continue
                seen_ids.add(run_id)
            runs.append(item)

    if succeeded == 0 and errors:
        raise RuntimeError(f"Failed fetching workflow runs for all configured workflows: {'; '.join(errors)}")

    runs.sort(key=lambda item: (str(item.get("created_at") or ""), int(item.get("id") or 0)), reverse=True)
    return runs


def _extract_outcomes_from_zip(raw_zip: bytes) -> Optional[Dict[str, Any]]:
    try:
        with zipfile.ZipFile(io.BytesIO(raw_zip)) as zf:
            target = next((n for n in zf.namelist() if Path(n).name == OUTCOMES_FILENAME), None)
            if target is None:
                return None
            parsed = json.loads(zf.read(target).decode("utf-8"))
            return parsed if isinstance(parsed, dict) else None
    except (zipfile.BadZipFile, KeyError, ValueError):
        return None


def _pr_number_from_run(run: Mapping[str, Any]) -> Optional[int]:
    prs = run.get("pull_requests")
    if isinstance(prs, list):
        for pr in prs:
            if isinstance(pr, Mapping):
                num = pr.get("number")
                if isinstance(num, int) and num > 0:
                    return num
    return parse_pr_number("", ref_name=str(run.get("head_branch") or ""))


def _backfill_run_from_allure(
    repo: str,
    run: Mapping[str, Any],
    *,
    run_cmd: CommandRunner,
    run_bytes: BytesCommandRunner,
) -> Optional[Dict[str, Any]]:
    """Download ``allure-results-*`` artifacts from an older run, fold retries, and extract outcomes."""
    run_id = int(run.get("id") or 0)
    if run_id <= 0:
        return None
    payload = _gh_json(f"repos/{repo}/actions/runs/{run_id}/artifacts?per_page=100", run_cmd)
    artifacts = payload.get("artifacts") if isinstance(payload, Mapping) else None
    if not isinstance(artifacts, list):
        return None

    allure_artifacts = [
        art
        for art in artifacts
        if isinstance(art, Mapping)
        and not art.get("expired")
        and str(art.get("name") or "").startswith("allure-results-")
    ]
    if not allure_artifacts:
        return None

    with tempfile.TemporaryDirectory(prefix="agentsterm-roi-backfill-") as tmp:
        raw_dir = Path(tmp) / "raw"
        merged_dir = Path(tmp) / "merged"
        raw_dir.mkdir()

        def _download_one(art: Mapping[str, Any]) -> Optional[Tuple[int, str, bytes]]:
            art_id = int(art.get("id") or 0)
            if art_id <= 0:
                return None
            try:
                return art_id, str(art.get("name") or "allure"), _gh_download_zip(repo, art_id, run_bytes)
            except RuntimeError:
                return None

        extracted_any = False
        workers = min(BACKFILL_DOWNLOAD_WORKERS, len(allure_artifacts))
        with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
            downloads = list(pool.map(_download_one, allure_artifacts))

        for item in downloads:
            if item is None:
                continue
            art_id, art_name, raw_zip = item
            try:
                subdir = raw_dir / f"{art_id}-{art_name}"
                subdir.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(io.BytesIO(raw_zip)) as zf:
                    zf.extractall(subdir)
                extracted_any = True
            except zipfile.BadZipFile:
                continue

        if not extracted_any:
            return None

        try:
            count = merge_results(input_dirs=[raw_dir], output_dir=merged_dir)
        except ValueError as exc:
            print(f"Skipping backfill for run {run_id} due to malformed retry metadata: {exc}", file=sys.stderr)
            return None
        if count == 0:
            return None

        head_branch = str(run.get("head_branch") or "")
        head_sha = str(run.get("head_sha") or "")
        return extract_run_outcomes(
            merged_dir,
            run_id=run_id,
            run_attempt=max(1, int(run.get("run_attempt") or 1)),
            run_number=int(run.get("run_number") or 0),
            event=str(run.get("event") or ""),
            ref=f"refs/heads/{head_branch}" if head_branch == "main" else "",
            ref_name=head_branch,
            head_ref=head_branch,
            head_sha=head_sha,
            merge_sha=head_sha,
            pr_number=_pr_number_from_run(run),
            run_url=str(run.get("html_url") or ""),
            recorded_at=str(run.get("created_at") or ""),
        )


def fetch_unseen_outcomes(
    repo: str,
    seen_keys: Set[str],
    *,
    workflow: str = DEFAULT_WORKFLOW,
    workflows: Optional[Sequence[str]] = None,
    max_runs: int = DEFAULT_MAX_RUNS,
    max_pages: int = DEFAULT_MAX_PAGES,
    backfill_allure: bool = False,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
) -> List[Dict[str, Any]]:
    """Fetch ``test-outcomes`` (or backfilled Allure) snapshots for completed runs not yet in ``seen_keys``."""
    runs = fetch_recent_runs(repo, workflow=workflow, workflows=workflows, max_pages=max_pages, run_cmd=run_cmd)
    collected: List[Dict[str, Any]] = []
    inspected = 0

    for run in runs:
        if inspected >= max_runs:
            break
        run_id = int(run.get("id") or 0)
        latest_attempt = max(1, int(run.get("run_attempt") or 1))
        if run_id <= 0:
            continue
        # If every attempt up to latest_attempt is already seen, skip without extra API calls.
        if all(f"{run_id}:{att}" in seen_keys for att in range(1, latest_attempt + 1)):
            continue

        inspected += 1
        try:
            payload = _gh_json(
                f"repos/{repo}/actions/runs/{run_id}/artifacts?name={OUTCOMES_ARTIFACT_NAME}&per_page=100",
                run_cmd,
            )
        except RuntimeError as exc:
            print(f"Warning: failed to list artifacts for run {run_id}: {exc}", file=sys.stderr)
            continue

        artifacts = payload.get("artifacts") if isinstance(payload, Mapping) else None
        live_artifacts = [art for art in (artifacts or []) if isinstance(art, Mapping) and not art.get("expired")]

        found_outcomes = False
        for art in live_artifacts:
            art_id = int(art.get("id") or 0)
            if art_id <= 0:
                continue
            try:
                raw_zip = _gh_download_zip(repo, art_id, run_bytes)
            except RuntimeError as exc:
                print(f"Warning: failed to download artifact {art_id} for run {run_id}: {exc}", file=sys.stderr)
                continue
            outcomes = _extract_outcomes_from_zip(raw_zip)
            if outcomes is None:
                continue
            found_outcomes = True
            key = f"{int(outcomes.get('run_id') or run_id)}:{max(1, int(outcomes.get('run_attempt') or 1))}"
            if key not in seen_keys:
                collected.append(outcomes)

        if not found_outcomes and backfill_allure:
            key = f"{run_id}:{latest_attempt}"
            if key not in seen_keys:
                backfilled = _backfill_run_from_allure(repo, run, run_cmd=run_cmd, run_bytes=run_bytes)
                if backfilled is not None:
                    collected.append(backfilled)

    return collected


def build_roi_badge(report: Mapping[str, Any]) -> str:
    """Render the self-hosted SVG badge for confirmed CI bug catches."""
    raw_summary = report.get("summary")
    summary: Mapping[str, Any] = raw_summary if isinstance(raw_summary, Mapping) else {}
    total = int(summary.get("total_bug_catches") or 0)
    mq = int(summary.get("merge_queue_catches") or 0)
    runs = int(summary.get("runs_analyzed") or 0)
    if runs == 0:
        return render_svg_badge("bug catches", "no data", "#6e7781")
    value = f"{total} caught ({mq} MQ)" if mq > 0 else f"{total} caught"
    color = "#2ea44f" if total > 0 else "#0969da"
    return render_svg_badge("bug catches", value, color)


def build_roi_markdown(report: Mapping[str, Any], *, dashboard_url: str = "") -> str:
    """Render a concise Markdown summary of CI Test ROI for terminal or step summary."""
    raw_summary = report.get("summary")
    summary: Mapping[str, Any] = raw_summary if isinstance(raw_summary, Mapping) else {}
    lines = [
        "## CI Test ROI & Bug Catches",
        "",
        f"**{summary.get('total_bug_catches', 0)} confirmed bug catches** "
        f"({summary.get('confirmed_pr_catches', 0)} PR · {summary.get('merge_queue_catches', 0)} merge queue · "
        f"{summary.get('regression_catches', 0)} regressions) across "
        f"**{summary.get('runs_analyzed', 0)} runs** "
        f"({summary.get('pr_runs', 0)} PR · {summary.get('merge_group_runs', 0)} MQ · "
        f"{summary.get('main_runs', 0)} main).",
        f"Noise filtered: {summary.get('rerun_flakes', 0)} rerun flakes · "
        f"{summary.get('infra_outage_events', 0)} suite outages · "
        f"{summary.get('unconfirmed_pr_failures', 0)} unconfirmed PR failures.",
        "",
    ]

    suites = list(report.get("suites") or [])
    if suites:
        lines.extend(
            [
                "| Suite | Bug catches (PR / MQ) | Flake rate | Test time | Time / catch |",
                "| --- | ---: | ---: | ---: | ---: |",
            ]
        )
        for s in suites:
            mpc = s.get("minutes_per_catch")
            mpc_str = f"{mpc:.1f}m" if isinstance(mpc, (int, float)) else "—"
            lines.append(
                f"| {s['suite']} | {s['total_bug_catches']} ({s['confirmed_pr_catches']} / "
                f"{s['merge_queue_catches']}) | {s['flake_rate_pct']:.2f}% | "
                f"{format_duration_ms(int(s['total_duration_ms']))} | {mpc_str} |"
            )
        lines.append("")

    top_catchers = list(report.get("top_catchers") or [])[:10]
    if top_catchers:
        lines.extend(["### Top Bug-Catching Tests", ""])
        for row in top_catchers:
            lines.append(
                f"- `{row['full_name']}` ({row['suite']}) — **{row['total_bug_catches']}** "
                f"({row['confirmed_pr_catches']} PR, {row['merge_queue_catches']} MQ)"
            )
        lines.append("")

    if dashboard_url:
        lines.append(f"Dashboard: [CI Test ROI]({dashboard_url.rstrip('/')}/{HTML_FILENAME})")
        lines.append("")
    return "\n".join(lines)


def write_roi_outputs(
    state: Mapping[str, Any],
    output_dir: Path,
    *,
    repo_url: str = "",
) -> Tuple[Dict[str, Any], Path]:
    """Write ``test-roi-state.json``, ``test-roi.json``, ``bug-catches.jsonl``, HTML, and SVG badge."""
    output_dir.mkdir(parents=True, exist_ok=True)
    report = build_roi_report(state)

    (output_dir / STATE_FILENAME).write_text(
        json.dumps(state, separators=(",", ":"), sort_keys=True) + "\n",
        encoding="utf-8",
    )
    (output_dir / REPORT_FILENAME).write_text(
        json.dumps(report, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    (output_dir / EVENTS_JSONL_FILENAME).write_text(format_catch_events_jsonl(state), encoding="utf-8")
    html_path = output_dir / HTML_FILENAME
    write_test_roi_page(html_path, report, repo_url=repo_url)
    (output_dir / BADGE_FILENAME).write_text(build_roi_badge(report), encoding="utf-8")
    return report, html_path


def overlay_roi_into_pages_bundle(
    repo: str,
    roi_dir: Path,
    pages_out_dir: Path,
    *,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
) -> bool:
    """Download the latest ``github-pages`` artifact from ``main`` and overlay ROI outputs onto it."""
    art_id = download_and_unpack_pages_bundle(repo, pages_out_dir, run_cmd=run_cmd, run_bytes=run_bytes)
    if art_id is None:
        print("No existing non-expired github-pages artifact on main; skipping Pages overlay.")
        return False

    for filename in (STATE_FILENAME, REPORT_FILENAME, EVENTS_JSONL_FILENAME, HTML_FILENAME):
        src = roi_dir / filename
        if src.is_file():
            shutil.copy2(src, pages_out_dir / filename)
    badge_src = roi_dir / BADGE_FILENAME
    if badge_src.is_file():
        badges_dir = pages_out_dir / "badges"
        badges_dir.mkdir(parents=True, exist_ok=True)
        shutil.copy2(badge_src, badges_dir / BADGE_FILENAME)
    (pages_out_dir / ".nojekyll").write_text("", encoding="utf-8")
    print(f"Overlaid Test ROI files onto latest github-pages artifact ({art_id}) in {pages_out_dir}.")
    return True


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__)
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
        "--pages-url",
        default=os.environ.get("TEST_ROI_PAGES_URL") or "",
        help="Base GitHub Pages URL for restoring previous state and linking in summaries.",
    )
    parser.add_argument("--state-file", default="", help="Optional local test-roi-state.json to seed from.")
    parser.add_argument(
        "--local-outcomes",
        action="append",
        default=[],
        help="Optional local outcomes.json file(s) to ingest (repeatable).",
    )
    parser.add_argument("--output-dir", default=DEFAULT_OUTPUT_DIR, help="Directory to write ROI outputs into.")
    parser.add_argument("--max-runs", type=int, default=DEFAULT_MAX_RUNS, help="Max unseen CI runs to fetch.")
    parser.add_argument("--max-pages", type=int, default=DEFAULT_MAX_PAGES, help="Max API pages of runs to scan.")
    parser.add_argument(
        "--backfill-allure",
        action="store_true",
        help="Fall back to downloading allure-results-* artifacts on older runs without test-outcomes.",
    )
    parser.add_argument(
        "--skip-github-api",
        action="store_true",
        help="Skip GitHub Actions API sync (only process --state-file / --pages-url / --local-outcomes).",
    )
    parser.add_argument(
        "--overlay-pages-dir",
        default="",
        help="If set, download the latest main github-pages artifact into this dir and overlay ROI outputs.",
    )
    parser.add_argument(
        "--github-output",
        default=os.environ.get("GITHUB_OUTPUT") or "",
        help="Path to $GITHUB_OUTPUT (writes has_pages when --overlay-pages-dir is used).",
    )
    parser.add_argument(
        "--step-summary",
        default=os.environ.get("GITHUB_STEP_SUMMARY") or "",
        help="Optional Markdown file to append the ROI summary to.",
    )
    parser.add_argument("--print-summary", action="store_true", help="Print the Markdown summary to stdout.")
    return parser


def main(
    argv: Optional[Sequence[str]] = None,
    *,
    run_cmd: CommandRunner = _default_run_text,
    run_bytes: BytesCommandRunner = _default_run_bytes,
    fetch_text: TextFetcher = _default_fetch_text,
) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)

    if args.state_file:
        state = load_local_state(Path(args.state_file))
    elif args.pages_url:
        state = load_remote_state(args.pages_url, fetch_text=fetch_text)
    else:
        state = empty_state()

    pending_outcomes: List[Dict[str, Any]] = []
    for raw_path in args.local_outcomes:
        path = Path(raw_path)
        if not path.is_file():
            continue
        try:
            parsed = json.loads(path.read_text(encoding="utf-8"))
        except ValueError:
            continue
        if isinstance(parsed, dict):
            pending_outcomes.append(parsed)

    if not args.skip_github_api:
        seen = set(state.get("ingested_runs") or [])
        for item in pending_outcomes:
            seen.add(f"{int(item.get('run_id') or 0)}:{max(1, int(item.get('run_attempt') or 1))}")
        try:
            fetched = fetch_unseen_outcomes(
                args.repo,
                seen,
                workflows=normalize_workflows(workflows=args.workflow),
                max_runs=args.max_runs,
                max_pages=args.max_pages,
                backfill_allure=args.backfill_allure,
                run_cmd=run_cmd,
                run_bytes=run_bytes,
            )
            pending_outcomes.extend(fetched)
        except RuntimeError as exc:
            print(f"ERROR: failed syncing CI test outcomes: {exc}", file=sys.stderr)
            return 1

    ingested = ingest_outcomes(state, pending_outcomes)
    gh_server = os.environ.get("GITHUB_SERVER_URL") or "https://github.com"
    repo_url = f"{gh_server.rstrip('/')}/{args.repo}" if args.repo and "{" not in args.repo else ""

    out_dir = Path(args.output_dir)
    report, _ = write_roi_outputs(state, out_dir, repo_url=repo_url)
    summary = report["summary"]
    print(
        f"Ingested {ingested} new CI run(s); total {summary['runs_analyzed']} runs, "
        f"{summary['total_bug_catches']} confirmed bug catches ({summary['merge_queue_catches']} MQ). "
        f"Wrote outputs to {out_dir}"
    )

    markdown = build_roi_markdown(report, dashboard_url=args.pages_url)
    if args.print_summary:
        sys.stdout.write(markdown)
    if args.step_summary:
        step_path = Path(args.step_summary)
        step_path.parent.mkdir(parents=True, exist_ok=True)
        with step_path.open("a", encoding="utf-8") as fh:
            fh.write(markdown)

    if args.overlay_pages_dir:
        try:
            has_pages = overlay_roi_into_pages_bundle(
                args.repo,
                out_dir,
                Path(args.overlay_pages_dir),
                run_cmd=run_cmd,
                run_bytes=run_bytes,
            )
        except RuntimeError as exc:
            print(f"ERROR: failed overlaying github-pages bundle: {exc}", file=sys.stderr)
            return 1
        if args.github_output:
            gh_out = Path(args.github_output)
            gh_out.parent.mkdir(parents=True, exist_ok=True)
            with gh_out.open("a", encoding="utf-8") as fh:
                fh.write(f"has_pages={'true' if has_pages else 'false'}\n")

    return 0
