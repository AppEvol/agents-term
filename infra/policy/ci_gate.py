"""Enforce required CI job outcomes for the ci-gate ("All Required CI Checks") branch-protection check."""

from __future__ import annotations

import argparse
import os
import sys
from typing import List, Mapping, Optional, Sequence, Tuple

REQUIRED_JOBS: Tuple[Tuple[str, str], ...] = (
    ("STATIC_CHECKS", "static-checks"),
    ("CHANGE_CHECK", "change-check"),
)

VERIFICATION_WORKFLOW_RUN_FLAGS: Tuple[str, ...] = (
    "RUN_TLA_VERIFICATION",
    "RUN_PYTHON_TOOLING_TESTS",
)

ANDROID_JOB_GATES: Tuple[Tuple[str, str, str], ...] = (
    ("ANDROID_BUILD_AND_UNIT", "android-build-and-unit", "RUN_ANDROID_BUILD"),
    ("ANDROID_LINT", "android-lint", "RUN_ANDROID_BUILD"),
    ("ANDROID_DEPENDENCY_HEALTH", "android-dependency-health", "RUN_ANDROID_BUILD"),
    ("ANDROID_E2E_BUILD", "android-e2e-build", "RUN_ANDROID_E2E"),
    ("ANDROID_E2E", "android-e2e", "RUN_ANDROID_E2E"),
    ("ANDROID_E2E_REAL_VM", "android-e2e-real-vm", "RUN_ANDROID_E2E"),
    ("RELEASE_APK_E2E_BUILD", "release-apk-e2e-build", "RUN_ANDROID_E2E"),
    ("RELEASE_APK_E2E", "release-apk-e2e", "RUN_ANDROID_E2E"),
    ("ANDROID_BENCHMARKS", "android-benchmarks", "RUN_ANDROID_BENCHMARKS"),
)

DAEMON_CHECKS_RUN_FLAGS: Tuple[str, ...] = (
    "RUN_RUST_DAEMON_FUZZ",
    "RUN_RUST_DAEMON_ANNEAL",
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

    # Verification & Tooling (TLA+, Python tooling tests) may only be skipped when both
    # change-check flags are explicitly "false".
    allow_verification_skipped = all(env.get(flag, "") == "false" for flag in VERIFICATION_WORKFLOW_RUN_FLAGS)
    check("verification-and-tooling", "VERIFICATION_AND_TOOLING", allow_skipped=allow_verification_skipped)

    # Each Android job may only be skipped when change-check explicitly set its run flag to "false".
    for env_var, job, run_flag in ANDROID_JOB_GATES:
        check(job, env_var, allow_skipped=env.get(run_flag, "") == "false")

    # Rust daemon unit/integration tests may only be skipped when RUN_RUST_DAEMON_BUILD is "false".
    check(
        "rust-daemon-build-and-test",
        "RUST_DAEMON_BUILD",
        allow_skipped=env.get("RUN_RUST_DAEMON_BUILD", "") == "false",
    )

    # Static musl cross-compilation may only be skipped when the daemon build is skipped or
    # cached release binaries were verified unchanged (BINARY_CHANGED == "false").
    allow_musl_skipped = env.get("RUN_RUST_DAEMON_BUILD", "") == "false" or env.get("BINARY_CHANGED", "") == "false"
    check("rust-daemon-musl-build", "RUST_DAEMON_MUSL_BUILD", allow_skipped=allow_musl_skipped)

    # Secondary daemon checks (fuzz, Anneal verification, installer) may only be skipped when all
    # three flags are explicitly "false".
    allow_daemon_checks_skipped = all(env.get(flag, "") == "false" for flag in DAEMON_CHECKS_RUN_FLAGS)
    check("rust-daemon-checks", "RUST_DAEMON_CHECKS", allow_skipped=allow_daemon_checks_skipped)

    # Multi-distro Linux VM E2E may only be skipped when RUN_DAEMON_VM_E2E is explicitly "false".
    check(
        "rust-daemon-vm-e2e",
        "RUST_DAEMON_VM_E2E",
        allow_skipped=env.get("RUN_DAEMON_VM_E2E", "") == "false",
    )

    # The cache warming trial exists only in batch_submit_queue.yml and may only be skipped when
    # RUN_CACHE_WARMING is explicitly "false".
    if "CACHE_WARMING" in env:
        check("cache-warming", "CACHE_WARMING", allow_skipped=env.get("RUN_CACHE_WARMING", "") == "false")

    # Fast debug APK packaging runs on `main` when reusing verified `merge_group` CI for an
    # Android release push. Fail closed if reuse mode claims an Android release without
    # enabling `package-debug-apk`, so both `android-build-and-unit` and `package-debug-apk`
    # can never be skipped together.
    run_debug_apk_package = env.get("RUN_DEBUG_APK_PACKAGE", "false")
    if (
        env.get("REUSE_VERIFIED_CI", "") == "true"
        and env.get("PUBLISH_ANDROID_RELEASE", "") == "true"
        and run_debug_apk_package != "true"
    ):
        failures.append(
            "FAIL: package-debug-apk must run when REUSE_VERIFIED_CI=true and "
            f"PUBLISH_ANDROID_RELEASE=true (RUN_DEBUG_APK_PACKAGE={run_debug_apk_package})"
        )

    if run_debug_apk_package == "true":
        check("package-debug-apk", "PACKAGE_DEBUG_APK", allow_skipped=False)
    elif run_debug_apk_package in ("false", ""):
        if "PACKAGE_DEBUG_APK" in env:
            check("package-debug-apk", "PACKAGE_DEBUG_APK", allow_skipped=True)
    else:
        check("package-debug-apk", "PACKAGE_DEBUG_APK", allow_skipped=False)

    return failures


def _build_parser() -> argparse.ArgumentParser:
    return argparse.ArgumentParser(
        prog="infra ci-gate",
        description="Enforce required CI workflow results for branch protection.",
    )


def main(argv: Optional[Sequence[str]] = None) -> int:
    _build_parser().parse_args(argv)
    failures = evaluate_ci_gate(os.environ)
    for line in failures:
        print(line, file=sys.stderr)
    return 1 if failures else 0
