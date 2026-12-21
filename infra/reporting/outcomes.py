"""Extract compact per-run CI test outcome snapshots from merged Allure results."""

from __future__ import annotations

import json
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional

from infra.reporting.allure_model import label_value, md5_hex

SCHEMA_VERSION = 1
OUTCOMES_FILENAME = "outcomes.json"
MAX_MESSAGE_LEN = 240

_MERGE_QUEUE_PR_RE = re.compile(r"gh-readonly-queue/[^/]+/pr-(\d+)-")
_PULL_REF_RE = re.compile(r"^refs/pull/(\d+)/(?:merge|head)$")


def parse_pr_number(
    raw_pr_number: str = "",
    *,
    ref_name: str = "",
    ref: str = "",
) -> Optional[int]:
    """Parse a GitHub pull request number from env or git ref (including merge-queue refs)."""
    cleaned = str(raw_pr_number or "").strip()
    if cleaned.isdigit():
        num = int(cleaned)
        if num > 0:
            return num

    for candidate in (ref_name, ref):
        text = str(candidate or "").strip()
        if not text:
            continue
        mq_match = _MERGE_QUEUE_PR_RE.search(text)
        if mq_match:
            return int(mq_match.group(1))
        pr_match = _PULL_REF_RE.match(text)
        if pr_match:
            return int(pr_match.group(1))
    return None


def _parse_int(raw: Any, default: int = 0) -> int:
    text = str(raw or "").strip()
    if not text:
        return default
    try:
        return int(text)
    except ValueError:
        return default


def _first_message_line(details: Any) -> str:
    if not isinstance(details, Mapping):
        return ""
    raw = str(details.get("message") or details.get("trace") or "")
    for line in raw.splitlines():
        stripped = line.strip()
        if stripped:
            return stripped[:MAX_MESSAGE_LEN]
    return ""


def _duration_ms(data: Mapping[str, Any], retries: int) -> int:
    if retries:
        steps = data.get("steps")
        if isinstance(steps, list) and steps:
            return sum(
                max(0, _parse_int(step.get("stop")) - _parse_int(step.get("start")))
                for step in steps
                if isinstance(step, Mapping)
            )
    start = _parse_int(data.get("start"))
    stop = _parse_int(data.get("stop"), start)
    return max(0, stop - start)


def extract_run_outcomes(
    results_dir: Path,
    *,
    run_id: int = 0,
    run_attempt: int = 1,
    run_number: int = 0,
    event: str = "",
    ref: str = "",
    ref_name: str = "",
    head_ref: str = "",
    head_sha: str = "",
    base_sha: str = "",
    merge_sha: str = "",
    pr_number: Optional[int] = None,
    run_url: str = "",
    recorded_at: Optional[str] = None,
    reused_from_run_id: Optional[int] = None,
) -> Dict[str, Any]:
    """Build a compact per-run outcomes document from merged, retry-folded Allure results."""
    result_files = sorted(results_dir.glob("*-result.json")) if results_dir.is_dir() else []
    suites: Dict[str, Dict[str, int]] = {}
    failures: List[Dict[str, Any]] = []
    recovered: List[Dict[str, Any]] = []
    tests: List[List[Any]] = []

    for path in result_files:
        data = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(data, dict):
            continue
        parent_suite = label_value(data, "parentSuite", "Other")
        sub_suite = label_value(data, "suite", "")
        name = str(data.get("name") or "unnamed")
        full_name = str(data.get("fullName") or name)
        history_id = str(data.get("historyId") or "") or md5_hex(f"{parent_suite}||{full_name}")

        status = str(data.get("status") or "broken")
        if status not in ("passed", "failed", "broken", "skipped"):
            status = "broken"
        initial = label_value(data, "initialStatus", status)
        retries = _parse_int(label_value(data, "retryCount", "0"))
        duration = _duration_ms(data, retries)

        is_recovered = status == "passed" and initial in ("failed", "broken")
        if is_recovered:
            code = "r"
        elif status == "passed":
            code = "p"
        elif status == "failed":
            code = "f"
        elif status == "broken":
            code = "b"
        else:
            code = "s"

        bucket = suites.setdefault(
            parent_suite,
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
        bucket[status] += 1
        if status != "skipped":
            bucket["executed"] += 1
        if is_recovered:
            bucket["recovered"] += 1
        bucket["duration_ms"] += duration
        bucket["retry_count"] += retries

        tests.append([history_id, parent_suite, full_name, code, duration])

        if status in ("failed", "broken"):
            failures.append(
                {
                    "history_id": history_id,
                    "full_name": full_name,
                    "name": name,
                    "suite": parent_suite,
                    "sub_suite": sub_suite,
                    "status": status,
                    "retry_count": retries,
                    "duration_ms": duration,
                    "message": _first_message_line(data.get("statusDetails")),
                }
            )
        elif is_recovered:
            recovered.append(
                {
                    "history_id": history_id,
                    "full_name": full_name,
                    "name": name,
                    "suite": parent_suite,
                    "sub_suite": sub_suite,
                    "initial_status": initial,
                    "retry_count": retries,
                    "duration_ms": duration,
                }
            )

    tests.sort(key=lambda row: (str(row[1]), str(row[2]), str(row[0])))
    failures.sort(key=lambda item: (item["suite"], item["full_name"], item["history_id"]))
    recovered.sort(key=lambda item: (item["suite"], item["full_name"], item["history_id"]))

    resolved_pr = pr_number if pr_number is not None else parse_pr_number("", ref_name=ref_name, ref=ref)
    branch = head_ref or ref_name or ref
    timestamp = recorded_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")

    payload: Dict[str, Any] = {
        "schema_version": SCHEMA_VERSION,
        "run_id": run_id,
        "run_attempt": max(1, run_attempt),
        "run_number": run_number,
        "recorded_at": timestamp,
        "event": event,
        "pr_number": resolved_pr,
        "ref": ref,
        "branch": branch,
        "head_sha": head_sha or merge_sha,
        "base_sha": base_sha,
        "merge_sha": merge_sha or head_sha,
        "run_url": run_url,
        "suites": {name: suites[name] for name in sorted(suites)},
        "failures": failures,
        "recovered": recovered,
        "tests": tests,
    }
    if isinstance(reused_from_run_id, int) and not isinstance(reused_from_run_id, bool) and reused_from_run_id > 0:
        payload["reused_from_run_id"] = reused_from_run_id
    return payload


def extract_run_outcomes_from_env(results_dir: Path, env: Mapping[str, str]) -> Dict[str, Any]:
    """Build a per-run outcomes document using standard GitHub Actions environment variables."""
    gh_server = env.get("GITHUB_SERVER_URL") or ""
    gh_repo = env.get("GITHUB_REPOSITORY") or ""
    gh_run_id = env.get("GITHUB_RUN_ID") or ""
    run_url = f"{gh_server}/{gh_repo}/actions/runs/{gh_run_id}" if (gh_server and gh_repo and gh_run_id) else ""

    ref = env.get("GITHUB_REF") or ""
    ref_name = env.get("GITHUB_REF_NAME") or ""
    head_ref = env.get("GITHUB_HEAD_REF") or ""
    merge_sha = env.get("GITHUB_SHA") or ""
    head_sha = env.get("HEAD_COMMIT_SHA") or merge_sha
    base_sha = env.get("BASE_SHA") or ""
    pr_number = parse_pr_number(env.get("PR_NUMBER") or "", ref_name=ref_name, ref=ref)
    raw_reused = _parse_int(env.get("REUSED_FROM_RUN_ID"), 0)
    reused_from_run_id = raw_reused if raw_reused > 0 else None

    return extract_run_outcomes(
        results_dir,
        run_id=_parse_int(gh_run_id, 0),
        run_attempt=_parse_int(env.get("GITHUB_RUN_ATTEMPT"), 1),
        run_number=_parse_int(env.get("GITHUB_RUN_NUMBER"), 0),
        event=env.get("GITHUB_EVENT_NAME") or "",
        ref=ref,
        ref_name=ref_name,
        head_ref=head_ref,
        head_sha=head_sha,
        base_sha=base_sha,
        merge_sha=merge_sha,
        pr_number=pr_number,
        run_url=run_url,
        recorded_at=env.get("OUTCOMES_RECORDED_AT") or None,
        reused_from_run_id=reused_from_run_id,
    )


def write_run_outcomes(results_dir: Path, output_path: Path, env: Mapping[str, str]) -> Dict[str, Any]:
    """Extract per-run outcomes from ``results_dir`` and write them as compact JSON."""
    payload = extract_run_outcomes_from_env(results_dir, env)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(json.dumps(payload, separators=(",", ":"), sort_keys=True) + "\n", encoding="utf-8")
    return payload
