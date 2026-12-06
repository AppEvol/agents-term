"""Enforce required CI job outcomes for the ci-gate ("All Required CI Checks") branch-protection check."""

from __future__ import annotations

import argparse
import os
import sys
from typing import List, Mapping, Optional, Sequence, Tuple

REQUIRED_JOBS: Tuple[Tuple[str, str], ...] = (
    ("CHECKS", "checks"),
    ("DAEMON_CHANGE_CHECK", "daemon-change-check"),
)

ANDROID_JOBS: Tuple[Tuple[str, str], ...] = (
    ("ANDROID_BUILD", "android-build"),
    ("ANDROID_EMULATOR", "android-emulator"),
)

DAEMON_RUN_FLAGS: Tuple[str, ...] = (
    "RUN_RUST_DAEMON_BUILD",
    "RUN_RUST_DAEMON_FUZZ",
    "RUN_DAEMON_VM_E2E",
    "RUN_INSTALLER_TESTS",
)


def _check_outcome(job: str, actual: str, *, allow_skipped: bool) -> Optional[str]:
    if allow_skipped:
        if actual not in ("success", "skipped"):
            return f"FAIL: {job} = {actual} (expected success or skipped)"
    elif actual != "success":
        return f"FAIL: {job} = {actual} (expected success)"
    return None


def evaluate_ci_gate(env: Mapping[str, str]) -> List[str]:
    """Evaluate all required CI job outcomes and return a list of failure messages."""
    failures: List[str] = []

    def check(job: str, env_var: str, *, allow_skipped: bool) -> None:
        failure = _check_outcome(job, env.get(env_var, ""), allow_skipped=allow_skipped)
        if failure is not None:
            failures.append(failure)

    for env_var, job in REQUIRED_JOBS:
        check(job, env_var, allow_skipped=False)

    # Android workflows may only be skipped when change-check determined the PR is documentation-only.
    allow_android_skipped = env.get("RUN_ANDROID_BUILD", "") == "false"
    for env_var, job in ANDROID_JOBS:
        check(job, env_var, allow_skipped=allow_android_skipped)

    # The daemon workflow may only be skipped when none of the four daemon run flags is true.
    daemon_required = any(env.get(flag, "") == "true" for flag in DAEMON_RUN_FLAGS)
    check("daemon", "DAEMON", allow_skipped=not daemon_required)

    check("allure-report", "ALLURE_REPORT", allow_skipped=False)

    return failures


def _build_parser() -> argparse.ArgumentParser:
    return argparse.ArgumentParser(
        prog="infra ci-gate",
        description="Enforce required CI job outcomes for branch protection.",
    )


def main(argv: Optional[Sequence[str]] = None) -> int:
    _build_parser().parse_args(argv)
    failures = evaluate_ci_gate(os.environ)
    for line in failures:
        print(line, file=sys.stderr)
    return 1 if failures else 0
