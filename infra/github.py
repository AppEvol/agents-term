"""Shared GitHub Actions plumbing: outputs, environment files, step summaries, and artifact polling."""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.parse
import uuid
from pathlib import Path
from typing import Callable, Mapping, Optional, Sequence

_POSITIVE_INT_RE = re.compile(r"^[1-9][0-9]*$")
_NON_NEGATIVE_INT_RE = re.compile(r"^[0-9]+$")


def _format_kv_entry(key: str, value: str) -> str:
    if not key or any(ch in key for ch in ("=", "\n", "\r")):
        raise ValueError(f"Invalid GitHub Actions key name: {key!r}")
    if "\n" not in value and "\r" not in value:
        return f"{key}={value}\n"
    delimiter = f"GH_EOF_{uuid.uuid4().hex}"
    while delimiter in value:
        delimiter = f"GH_EOF_{uuid.uuid4().hex}"
    return f"{key}<<{delimiter}\n{value}\n{delimiter}\n"


def _write_github_kv_file(values: Mapping[str, str], path: Optional[Path], env_var: str) -> None:
    if path is None:
        raw = os.environ.get(env_var, "").strip()
        if not raw:
            raise ValueError(f"{env_var} is required")
        target = Path(raw)
    else:
        target = path
    target.parent.mkdir(parents=True, exist_ok=True)
    formatted = "".join(_format_kv_entry(key, value) for key, value in values.items())
    with target.open("a", encoding="utf-8") as handle:
        handle.write(formatted)


def write_github_output(values: Mapping[str, str], path: Optional[Path] = None) -> None:
    """Append key-value pairs to the GitHub Actions GITHUB_OUTPUT file."""
    _write_github_kv_file(values, path, "GITHUB_OUTPUT")


def write_github_env(values: Mapping[str, str], path: Optional[Path] = None) -> None:
    """Append key-value pairs to the GitHub Actions GITHUB_ENV file."""
    _write_github_kv_file(values, path, "GITHUB_ENV")


def append_step_summary(markdown: str, path: Optional[Path] = None) -> None:
    """Append Markdown content to GITHUB_STEP_SUMMARY (no-op if unset when path is omitted)."""
    if path is None:
        raw = os.environ.get("GITHUB_STEP_SUMMARY", "").strip()
        if not raw:
            return
        target = Path(raw)
    else:
        target = path
    if not markdown:
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    text = markdown if markdown.endswith("\n") else f"{markdown}\n"
    with target.open("a", encoding="utf-8") as handle:
        handle.write(text)


def _gh_api_get(endpoint: str) -> str:
    try:
        proc = subprocess.run(
            ["gh", "api", endpoint],
            capture_output=True,
            text=True,
            check=False,
        )
    except FileNotFoundError:
        return ""
    return proc.stdout if proc.returncode == 0 else ""


def _parse_matching_artifact_id(raw_json: str, artifact_name: str, expected_artifact_id: str) -> Optional[str]:
    try:
        data = json.loads(raw_json) if raw_json else {}
    except json.JSONDecodeError:
        return None
    if not isinstance(data, dict):
        return None
    artifacts = data.get("artifacts")
    if not isinstance(artifacts, list):
        return None
    for item in artifacts:
        if not isinstance(item, dict):
            continue
        if item.get("name") != artifact_name or item.get("expired"):
            continue
        artifact_id = str(item.get("id", ""))
        if not artifact_id:
            continue
        if expected_artifact_id and artifact_id != expected_artifact_id:
            continue
        return artifact_id
    return None


def wait_for_run_artifact(
    *,
    repository: str,
    run_id: str,
    artifact_name: str,
    expected_artifact_id: str = "",
    max_attempts: int = 6,
    initial_delay_seconds: int = 1,
    max_delay_seconds: int = 16,
    sleep_fn: Callable[[float], None] = time.sleep,
    api_fetch: Optional[Callable[[str], Optional[str]]] = None,
) -> str:
    """Poll the GitHub Actions run artifacts API with exponential backoff until the artifact appears."""
    if not repository:
        raise ValueError("GITHUB_REPOSITORY is required")
    if not run_id:
        raise ValueError("GITHUB_RUN_ID is required")
    if not artifact_name:
        raise ValueError("ARTIFACT_NAME is required")
    if max_attempts < 1:
        raise ValueError(f"MAX_ATTEMPTS must be a positive integer (got {max_attempts!r})")
    if initial_delay_seconds < 0 or max_delay_seconds < 0:
        raise ValueError("INITIAL_DELAY_SECONDS and MAX_DELAY_SECONDS must be non-negative integers")

    expected_id = expected_artifact_id.strip()
    encoded_name = urllib.parse.quote(artifact_name, safe="-_.~")
    endpoint = f"repos/{repository}/actions/runs/{run_id}/artifacts?name={encoded_name}&per_page=100"
    fetch_fn = api_fetch or _gh_api_get
    delay = initial_delay_seconds

    for attempt in range(1, max_attempts + 1):
        raw = fetch_fn(endpoint) or ""
        matched_id = _parse_matching_artifact_id(raw, artifact_name, expected_id)
        if matched_id:
            print(
                f"Artifact '{artifact_name}' (id={matched_id}) is visible in Actions API "
                f"(attempt {attempt}/{max_attempts}).",
                flush=True,
            )
            return matched_id

        if attempt < max_attempts:
            print(
                f"Artifact '{artifact_name}' not yet visible in Actions API "
                f"(attempt {attempt}/{max_attempts}); retrying in {delay}s...",
                flush=True,
            )
            if delay > 0:
                sleep_fn(delay)
            delay = min(delay * 2, max_delay_seconds)

    id_suffix = f" (id={expected_id})" if expected_id else ""
    raise RuntimeError(
        f"Artifact '{artifact_name}'{id_suffix} was not visible in {endpoint} after {max_attempts} attempts."
    )


def _parse_positive_int(raw: str, name: str) -> int:
    if not _POSITIVE_INT_RE.match(raw):
        raise ValueError(f"{name} must be a positive integer (got {raw!r})")
    return int(raw)


def _parse_non_negative_int(raw: str, name: str) -> int:
    if not _NON_NEGATIVE_INT_RE.match(raw):
        raise ValueError(f"{name} must be a non-negative integer (got {raw!r})")
    return int(raw)


def _build_wait_artifact_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="infra wait-artifact",
        description="Wait with exponential backoff until a GitHub Actions run artifact appears in the API.",
    )
    parser.add_argument("--repository", default=None, help="GitHub repository (default: $GITHUB_REPOSITORY)")
    parser.add_argument("--run-id", default=None, help="GitHub Actions run ID (default: $GITHUB_RUN_ID)")
    parser.add_argument("--artifact-name", default=None, help="Artifact name (default: $ARTIFACT_NAME)")
    parser.add_argument(
        "--expected-artifact-id",
        default=None,
        help="Optional expected artifact ID (default: $EXPECTED_ARTIFACT_ID)",
    )
    parser.add_argument("--max-attempts", default=None, help="Maximum polling attempts (default: $MAX_ATTEMPTS or 6)")
    parser.add_argument(
        "--initial-delay-seconds",
        default=None,
        help="Initial retry delay in seconds (default: $INITIAL_DELAY_SECONDS or 1)",
    )
    parser.add_argument(
        "--max-delay-seconds",
        default=None,
        help="Maximum retry delay in seconds (default: $MAX_DELAY_SECONDS or 16)",
    )
    return parser


def wait_artifact_main(argv: Optional[Sequence[str]] = None) -> int:
    """CLI entrypoint for waiting on a newly uploaded GitHub Actions artifact."""
    args = _build_wait_artifact_parser().parse_args(argv)
    env = os.environ

    repository = args.repository if args.repository is not None else env.get("GITHUB_REPOSITORY", "")
    run_id = args.run_id if args.run_id is not None else env.get("GITHUB_RUN_ID", "")
    artifact_name = args.artifact_name if args.artifact_name is not None else env.get("ARTIFACT_NAME", "")
    expected_artifact_id = (
        args.expected_artifact_id if args.expected_artifact_id is not None else env.get("EXPECTED_ARTIFACT_ID", "")
    )
    raw_max_attempts = args.max_attempts if args.max_attempts is not None else (env.get("MAX_ATTEMPTS") or "6")
    raw_initial_delay = (
        args.initial_delay_seconds
        if args.initial_delay_seconds is not None
        else (env.get("INITIAL_DELAY_SECONDS") or "1")
    )
    raw_max_delay = (
        args.max_delay_seconds if args.max_delay_seconds is not None else (env.get("MAX_DELAY_SECONDS") or "16")
    )

    try:
        max_attempts = _parse_positive_int(raw_max_attempts, "MAX_ATTEMPTS")
        initial_delay = _parse_non_negative_int(raw_initial_delay, "INITIAL_DELAY_SECONDS")
        max_delay = _parse_non_negative_int(raw_max_delay, "MAX_DELAY_SECONDS")
        wait_for_run_artifact(
            repository=repository,
            run_id=run_id,
            artifact_name=artifact_name,
            expected_artifact_id=expected_artifact_id,
            max_attempts=max_attempts,
            initial_delay_seconds=initial_delay,
            max_delay_seconds=max_delay,
        )
    except (ValueError, RuntimeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0
