"""Detect daemon binary, daemon test, and Android source changes for CI job selection.

Verifies signed prebuilt Rust daemon binaries from the latest GitHub Release so
CI can skip redundant Rust cross-compiles whenever the signed release matches
the current source build hash, while preserving fresh builds on manual main
dispatches.
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import math
import os
import re
import shutil
import subprocess
import sys
import time
import urllib.parse
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT
from infra.github import append_step_summary, write_github_output

ZERO_SHA = "0" * 40
DAEMON_BINARY_NAMES = (
    "agentsterm-daemon-linux-x86_64",
    "agentsterm-daemon-linux-aarch64",
)

DAEMON_RS_TESTS_RE = re.compile(
    r"^(contracts/|daemon/tests/.*\.rs$|rust-toolchain\.toml$|"
    r"infra/release/build_daemon\.py$|\.github/actions/(setup-rust|rust-daemon-build-and-test)/|"
    r"\.github/workflows/_daemon\.yml$)"
)
WIRE_MODELS_RE = re.compile(r"^android/core/data/src/main/java/com/appevol/agentsterm/data/WireModels\.kt$")
DAEMON_FUZZ_RE = re.compile(r"^(daemon/fuzz/|\.github/actions/setup-rust-fuzz/|infra/runners/rust_fuzz\.py$)")
DAEMON_ANNEAL_RE = re.compile(
    r"^(specs/anneal/|scripts/run-anneal-checks\.sh$|rust-toolchain\.toml$|"
    r"\.github/actions/(setup-rust|setup-anneal)/|\.github/workflows/_daemon\.yml$)"
)
DAEMON_E2E_HARNESS_RE = re.compile(r"^(e2e/docker-vm/|scripts/(daemon_build_hash|release_signing)\.py$)")
INSTALLER_TESTS_RE = re.compile(r"^(daemon/installer/|scripts/release_signing\.py$)")
COMMON_INFRA_RE = re.compile(r"^infra/([^/]+\.py$|(runners|reporting|policy)/)")
DOC_PATH_RE = re.compile(r"^(docs/|[^/]+\.md$)")
EMBEDDED_DOC_RE = re.compile(r"^docs/(live-debugging|agents_debugging_tips|reminders)\.md$")
TLA_VERIFICATION_RE = re.compile(
    r"^(specs/tla/|scripts/run-tla-checks\.sh$|\.github/workflows/_verification-and-tooling\.yml$|infra/policy/)"
)

# Cache warming runs only on main, so pull requests that change how it works try it out first.
CACHE_WARMING_RE = re.compile(
    r"^\.github/(workflows/_?warm-caches\.yml$|actions/(cache-cargo|setup-(android|anneal|python|rust|rust-fuzz))/)"
)

# Scripts, TLA+ trace specs, and infra tests directly exercised by Android build/unit/E2E/benchmark jobs.
ANDROID_SCRIPT_RE = re.compile(
    r"^scripts/(build-libghostty-vt\.sh|check_compose_stability\.py|ensure-debug-keystore\.sh|"
    r"install-android-sdk\.sh|run-tla-checks\.sh|daemon_build_hash\.py|release_signing\.py)$"
)
ANDROID_TLA_TRACE_RE = re.compile(r"^specs/tla/(TabHistorySyncTrace|OptimisticSendQueueTrace)\.(tla|cfg)$")
ANDROID_INFRA_TEST_RE = re.compile(
    r"^infra/tests/(.*android.*|test_benchmarks\.py|test_emulator_diagnostics\.py|test_verify_release_apk\.py)$"
)

# Explicit fail-closed allowlist of non-Android tooling/script/installer/viewer/TLA/reporting paths
# (in addition to non-embedded docs). Shared infra runners, policy, release, and .github/ workflows
# are intentionally excluded so changes to them always fail closed and run all Android suites.
NON_ANDROID_TOOLING_RE = re.compile(
    r"^(install_deps\.sh$|pyproject\.toml$|"
    r"scripts/|"
    r"artifact-viewer/|"
    r"daemon/installer/|"
    r"e2e/docker-vm/(test_[^/]+\.py|vm_harness\.py|README\.md)$|"
    r"specs/tla/|"
    r"specs/anneal/|"
    r"infra/reporting/|"
    r"infra/tests/)"
)

# Fail-closed allowlist of paths never exercised by Python tooling/script/viewer tests
# (scripts/tests/, infra/tests/, artifact-viewer/tests/). Any unknown root, workflow,
# config, build, or tooling file falls outside this list and runs python-tooling-tests.
NON_PYTHON_TOOLING_RE = re.compile(
    r"^(docs/|[^/]+\.md$|"
    r"expected_golden_themes/|"
    r"contracts/|"
    r"specs/|"
    r"rust-toolchain\.toml$|"
    r"android/(?!app/build\.gradle\.kts$|app/src/androidTest/|benchmarks/)|"
    r"daemon/(?!installer/|src/release_signing\.pub$|build-hash-inputs\.txt$))"
)

# Explicit fail-closed allowlist of pure Android theme/chrome-visual paths (in addition to
# non-embedded docs). PR/merge_group changes limited to these paths (with unchanged daemon
# binaries) still run static-checks, android-build-and-unit (ChromeGoldenTest,
# AccessibilityAuditTest, ThemeEncapsulationTest, Compose stability), android-lint, and
# android-dependency-health, while skipping E2E and offline benchmarks.
# ThemeArtworkBenchmarks.kt is excluded because it is the public bridge consumed by
# :microbenchmark.
THEME_ONLY_PATH_RE = re.compile(
    r"^(android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/(?!ThemeArtworkBenchmarks\.kt$)|"
    r"android/core/ui/src/test/java/com/appevol/agentsterm/ui/theme/|"
    r"android/app/src/test/java/com/appevol/agentsterm/ui/theme/|"
    r"android/app/src/test/snapshots/chrome/|"
    r"android/app/src/test/java/com/appevol/agentsterm/ui/AccessibilityAuditTest\.kt$)"
)

# Additional paths restricted to the Rust daemon and Docker VM harness (never Android app code,
# Gradle, wire contracts, or CI workflows). PR/merge_group changes limited to these paths still
# run Android build/unit tests and live app<->daemon E2E while skipping offline Android benchmarks.
DAEMON_ONLY_EXTRA_RE = re.compile(r"^(daemon/|rust-toolchain\.toml$|e2e/docker-vm/|docs/|[^/]+\.md$)")

# Android modules that `:microbenchmark` does not depend on (it depends only on
# `:core-data`, `:core-markdown`, `:core-terminal`, `:core-trace`, and `:core-ui`). Changes
# restricted to these paths (plus daemon/docs/non-Android paths) skip microbenchmarks while
# still running unit tests, E2E, and macrobenchmarks.
ANDROID_NON_MICROBENCHMARK_RE = re.compile(
    r"^android/(app|core/(attachments|sync|testing)|ui/markdown|feature/(desktop|terminal|reminders)|"
    r"benchmarks/macro|release-e2e)/"
)

MERGE_GROUP_DEFAULT_WORKFLOWS: Tuple[str, ...] = ("batch_submit_queue.yml", "ci.yml")
MERGE_GROUP_DEFAULT_POLL_MAX_SECONDS = 90.0
MERGE_GROUP_DEFAULT_POLL_INTERVAL_SECONDS = 5.0
MERGE_GROUP_BRANCH_PREFIX = "gh-readonly-queue/main/"
MERGE_GROUP_DISALLOWED_CONCLUSIONS = frozenset({"failure", "cancelled", "timed_out", "action_required"})
CI_GATE_JOB_NAME = "All Required CI Checks"
BASELINE_PROFILE_MERGE_JOB_NAME = "Android Benchmarks / Baseline Profile Merge"

RUST_DAEMON_BUILD_JOB_NAME = "Rust VM Daemon (format, clippy, tests, static musl binaries)"
RUST_DAEMON_MUSL_JOB_NAME = "Rust VM Daemon Static Musl Build"
RUST_DAEMON_FUZZ_JOB_NAME = "Rust VM Daemon Checks / Fuzzing (libFuzzer + ASan)"
RUST_DAEMON_ANNEAL_JOB_NAME = "Rust VM Daemon Checks / Formal Verification (Anneal)"
INSTALLER_TESTS_JOB_NAME = "Rust VM Daemon Checks / Installer Tests (Python 3.11 & 3.13)"
DAEMON_VM_E2E_JOB_NAMES: Tuple[str, ...] = (
    "Rust VM Daemon E2E / Linux VM E2E (Ubuntu 24.04 & 22.04 LTS)",
    "Rust VM Daemon E2E / Linux VM E2E (Debian 12 & Alpine 3.21)",
    "Rust VM Daemon E2E / Linux VM E2E (AlmaLinux 9, Fedora 41 & Amazon Linux 2023)",
)
ANDROID_BUILD_JOB_NAMES: Tuple[str, ...] = (
    "Build APK & Unit Tests",
    "Android Lint",
    "Dependency Health",
)
ANDROID_E2E_JOB_NAMES: Tuple[str, ...] = (
    "Android E2E Build (x86_64)",
    "End-to-End Android Instrumented Tests",
    "Android Real-VM E2E (Docker VM)",
    "Release APK E2E Build (R8-Minified)",
    "Release APK E2E (R8-Minified, Non-Debuggable)",
)
TLA_VERIFICATION_JOB_NAME = "Verification & Tooling / TLA+ Formal Verification (TLC)"
PYTHON_TOOLING_TESTS_JOB_NAME = "Verification & Tooling / Python Tooling & Viewer Tests"


def _bool_str(value: bool) -> str:
    return "true" if value else "false"


def _is_non_embedded_doc(rel: str) -> bool:
    return bool(DOC_PATH_RE.search(rel)) and not bool(EMBEDDED_DOC_RE.search(rel))


def _is_non_android_path(rel: str) -> bool:
    if _is_non_embedded_doc(rel):
        return True
    if not NON_ANDROID_TOOLING_RE.search(rel):
        return False
    if ANDROID_SCRIPT_RE.search(rel):
        return False
    if ANDROID_TLA_TRACE_RE.search(rel):
        return False
    return not ANDROID_INFRA_TEST_RE.search(rel)


def _is_daemon_only_path(rel: str) -> bool:
    return _is_non_android_path(rel) or bool(DAEMON_ONLY_EXTRA_RE.search(rel))


def _is_theme_only_path(rel: str) -> bool:
    return _is_non_embedded_doc(rel) or bool(THEME_ONLY_PATH_RE.search(rel))


def _is_non_microbenchmark_path(rel: str) -> bool:
    return _is_daemon_only_path(rel) or bool(ANDROID_NON_MICROBENCHMARK_RE.search(rel))


@dataclass(frozen=True)
class PathClassification:
    daemon_rs_tests_changed: bool = False
    daemon_fuzz_changed: bool = False
    daemon_anneal_changed: bool = False
    daemon_e2e_harness_changed: bool = False
    installer_tests_changed: bool = False
    tla_verification_changed: bool = False
    python_tooling_tests_changed: bool = False
    docs_only: bool = False
    non_android_only: bool = False
    daemon_only: bool = False
    theme_only: bool = False
    non_microbenchmark_only: bool = False


@dataclass(frozen=True)
class ChangeCheckResult:
    expected_hash: str
    published_hash: str
    binary_changed: bool
    run_rust_daemon_build: bool
    run_rust_daemon_fuzz: bool
    run_rust_daemon_anneal: bool
    run_daemon_vm_e2e: bool
    run_installer_tests: bool
    docs_only: bool
    run_android_build: bool
    run_android_e2e: bool
    run_android_benchmarks: bool
    run_android_microbenchmarks: bool = True
    run_tla_verification: bool = True
    run_python_tooling_tests: bool = True
    publish_android_release: bool = False
    reuse_verified_ci: bool = False
    reuse_merge_group_run_id: str = ""
    reuse_reason: str = ""
    has_reused_baseline_profile: bool = False
    run_debug_apk_package: bool = False
    run_cache_warming: bool = False

    def to_github_outputs(self) -> Dict[str, str]:
        return {
            "binary_changed": _bool_str(self.binary_changed),
            "run_rust_daemon_build": _bool_str(self.run_rust_daemon_build),
            "run_rust_daemon_fuzz": _bool_str(self.run_rust_daemon_fuzz),
            "run_rust_daemon_anneal": _bool_str(self.run_rust_daemon_anneal),
            "run_daemon_vm_e2e": _bool_str(self.run_daemon_vm_e2e),
            "run_installer_tests": _bool_str(self.run_installer_tests),
            "docs_only": _bool_str(self.docs_only),
            "run_android_build": _bool_str(self.run_android_build),
            "run_android_e2e": _bool_str(self.run_android_e2e),
            "run_android_benchmarks": _bool_str(self.run_android_benchmarks),
            "run_android_microbenchmarks": _bool_str(self.run_android_microbenchmarks),
            "run_tla_verification": _bool_str(self.run_tla_verification),
            "run_python_tooling_tests": _bool_str(self.run_python_tooling_tests),
            "publish_android_release": _bool_str(self.publish_android_release),
            "reuse_verified_ci": _bool_str(self.reuse_verified_ci),
            "reuse_merge_group_run_id": self.reuse_merge_group_run_id,
            "has_reused_baseline_profile": _bool_str(self.has_reused_baseline_profile),
            "run_debug_apk_package": _bool_str(self.run_debug_apk_package),
            "run_cache_warming": _bool_str(self.run_cache_warming),
        }

    def to_markdown_summary(self) -> str:
        lines = [
            "### Daemon Change Detection",
            f"- Expected build hash: `{self.expected_hash}`",
            f"- Latest release hash: `{self.published_hash}`",
            f"- Binary changed: `{_bool_str(self.binary_changed)}`",
            f"- Run Rust daemon build & tests: `{_bool_str(self.run_rust_daemon_build)}`",
            f"- Run Rust daemon fuzzing: `{_bool_str(self.run_rust_daemon_fuzz)}`",
            f"- Run Rust daemon Anneal verification: `{_bool_str(self.run_rust_daemon_anneal)}`",
            f"- Run multi-distro Linux VM E2E matrix: `{_bool_str(self.run_daemon_vm_e2e)}`",
            f"- Run installer tests: `{_bool_str(self.run_installer_tests)}`",
            f"- Documentation-only change: `{_bool_str(self.docs_only)}`",
            f"- Run Android build & unit tests: `{_bool_str(self.run_android_build)}`",
            f"- Run Android E2E (debug + release APK): `{_bool_str(self.run_android_e2e)}`",
            f"- Run Android benchmarks (micro + macro): `{_bool_str(self.run_android_benchmarks)}`",
            f"- Run Android microbenchmarks: `{_bool_str(self.run_android_microbenchmarks)}`",
            f"- Run TLA+ verification: `{_bool_str(self.run_tla_verification)}`",
            f"- Run Python tooling & viewer tests: `{_bool_str(self.run_python_tooling_tests)}`",
            f"- Publish Android release: `{_bool_str(self.publish_android_release)}`",
            f"- Reuse verified merge_group CI: `{_bool_str(self.reuse_verified_ci)}`",
            f"- Has reused Baseline Profile: `{_bool_str(self.has_reused_baseline_profile)}`",
            f"- Run debug APK package: `{_bool_str(self.run_debug_apk_package)}`",
            f"- Try out cache warming: `{_bool_str(self.run_cache_warming)}`",
        ]
        if self.reuse_merge_group_run_id:
            lines.append(f"- Reused merge_group run ID: `{self.reuse_merge_group_run_id}`")
        if self.reuse_reason:
            lines.append(f"- Merge group reuse note: {self.reuse_reason}")
        lines.append("")
        return "\n".join(lines)


@dataclass(frozen=True)
class MergeGroupReuseDecision:
    reused: bool
    run_id: str = ""
    has_baseline_profile: bool = False
    reason: str = ""


def requires_fresh_daemon_build(event_name: str, github_ref: str) -> bool:
    """Manual main dispatches and scheduled runs compile fresh daemon binaries; other events reuse signed releases."""
    return github_ref == "refs/heads/main" and event_name in ("workflow_dispatch", "schedule")


def resolve_base_sha(
    *,
    event_name: str,
    pr_base_sha: str,
    merge_group_base_sha: str,
    push_before_sha: str,
) -> str:
    if event_name == "pull_request" and pr_base_sha:
        return pr_base_sha
    if event_name == "merge_group" and merge_group_base_sha:
        return merge_group_base_sha
    if event_name == "push" and push_before_sha and push_before_sha != ZERO_SHA:
        return push_before_sha
    return ""


def classify_changed_files(
    changed_files: Sequence[str],
    *,
    event_name: str,
    force_daemon_tests: bool = False,
) -> PathClassification:
    """Classify changed repo-relative paths into CI suite triggers and routing fast paths."""
    daemon_rs_tests_changed = False
    daemon_fuzz_changed = False
    daemon_anneal_changed = False
    daemon_e2e_harness_changed = False
    installer_tests_changed = False
    tla_verification_changed = False

    for rel in changed_files:
        if DAEMON_RS_TESTS_RE.search(rel) or WIRE_MODELS_RE.search(rel):
            daemon_rs_tests_changed = True
        if DAEMON_FUZZ_RE.search(rel):
            daemon_fuzz_changed = True
        if DAEMON_ANNEAL_RE.search(rel):
            daemon_anneal_changed = True
        if DAEMON_E2E_HARNESS_RE.search(rel):
            daemon_e2e_harness_changed = True
        if INSTALLER_TESTS_RE.search(rel):
            installer_tests_changed = True
        if TLA_VERIFICATION_RE.search(rel):
            tla_verification_changed = True
        if COMMON_INFRA_RE.search(rel):
            daemon_rs_tests_changed = True
            daemon_anneal_changed = True
            daemon_e2e_harness_changed = True
            installer_tests_changed = True

    diff_routable = (
        event_name in ("pull_request", "merge_group", "push") and bool(changed_files) and not force_daemon_tests
    )
    docs_only = diff_routable and all(_is_non_embedded_doc(rel) for rel in changed_files)
    non_android_only = diff_routable and all(_is_non_android_path(rel) for rel in changed_files)
    daemon_only = diff_routable and all(_is_daemon_only_path(rel) for rel in changed_files)
    theme_only = diff_routable and all(_is_theme_only_path(rel) for rel in changed_files)
    non_microbenchmark_only = diff_routable and all(_is_non_microbenchmark_path(rel) for rel in changed_files)
    python_tooling_tests_changed = (not diff_routable) or any(
        not NON_PYTHON_TOOLING_RE.search(rel) for rel in changed_files
    )

    return PathClassification(
        daemon_rs_tests_changed=daemon_rs_tests_changed,
        daemon_fuzz_changed=daemon_fuzz_changed,
        daemon_anneal_changed=daemon_anneal_changed,
        daemon_e2e_harness_changed=daemon_e2e_harness_changed,
        installer_tests_changed=installer_tests_changed,
        tla_verification_changed=tla_verification_changed or not diff_routable,
        python_tooling_tests_changed=python_tooling_tests_changed,
        docs_only=docs_only,
        non_android_only=non_android_only,
        daemon_only=daemon_only,
        theme_only=theme_only,
        non_microbenchmark_only=non_microbenchmark_only,
    )


def _file_contains_bytes(path: Path, needle: bytes) -> bool:
    if not needle:
        return True
    overlap = len(needle) - 1
    chunk_size = max(1024 * 1024, len(needle) * 2)
    tail = b""
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(chunk_size)
            if not chunk:
                return False
            buf = tail + chunk
            if needle in buf:
                return True
            tail = buf[-overlap:] if overlap > 0 else b""


def _verify_sha256_file(dist_dir: Path, binary_name: str) -> bool:
    sha_path = dist_dir / f"{binary_name}.sha256"
    binary_path = dist_dir / binary_name
    try:
        lines = [line.strip() for line in sha_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    except OSError:
        return False
    if len(lines) != 1:
        return False
    parts = lines[0].split(None, 1)
    if len(parts) != 2:
        return False
    expected_digest, target_name = parts
    target_name = target_name.lstrip("*").strip()
    if len(expected_digest) != 64 or any(ch not in "0123456789abcdefABCDEF" for ch in expected_digest):
        return False
    if target_name != binary_name:
        return False

    hasher = hashlib.sha256()
    try:
        with binary_path.open("rb") as handle:
            while True:
                chunk = handle.read(65536)
                if not chunk:
                    break
                hasher.update(chunk)
    except OSError:
        return False
    return hmac.compare_digest(hasher.hexdigest().lower(), expected_digest.lower())


def _verify_downloaded_binaries(
    *,
    dist_dir: Path,
    expected_marker: bytes,
    release_signing_script: str,
    release_signing_pubkey_file: str,
    env: Dict[str, str],
) -> bool:
    for binary_name in DAEMON_BINARY_NAMES:
        for suffix in ("", ".sha256", ".sha256.sig"):
            if not (dist_dir / f"{binary_name}{suffix}").is_file():
                return False

    for binary_name in DAEMON_BINARY_NAMES:
        sha_file = dist_dir / f"{binary_name}.sha256"
        verify_proc = subprocess.run(
            [
                sys.executable,
                release_signing_script,
                "verify",
                "--pubkey-file",
                release_signing_pubkey_file,
                str(sha_file),
            ],
            env=env,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )
        if verify_proc.returncode != 0:
            return False

    for binary_name in DAEMON_BINARY_NAMES:
        if not _verify_sha256_file(dist_dir, binary_name):
            return False

    return all(_file_contains_bytes(dist_dir / binary_name, expected_marker) for binary_name in DAEMON_BINARY_NAMES)


def _compute_expected_hash(hash_script: str, *, cwd: Path, env: Dict[str, str]) -> str:
    proc = subprocess.run(
        [sys.executable, hash_script],
        cwd=str(cwd),
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or proc.stdout.strip()
        raise RuntimeError(f"daemon build hash script failed (rc={proc.returncode}): {detail}")
    expected_hash = proc.stdout.strip()
    if not expected_hash:
        raise RuntimeError("daemon build hash script produced empty output")
    return expected_hash


def _list_changed_files(base_sha: str, *, cwd: Path, env: Dict[str, str]) -> List[str]:
    if not base_sha:
        return []
    check_commit = subprocess.run(
        ["git", "cat-file", "-e", f"{base_sha}^{{commit}}"],
        cwd=str(cwd),
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
    )
    if check_commit.returncode != 0:
        return []
    diff_proc = subprocess.run(
        ["git", "diff", "--name-only", base_sha, "HEAD"],
        cwd=str(cwd),
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    if diff_proc.returncode != 0:
        return []
    return [line for line in diff_proc.stdout.splitlines() if line]


def _resolve_head_sha(env: Mapping[str, str], *, cwd: Path, child_env: Dict[str, str]) -> str:
    explicit = env.get("GITHUB_SHA", "").strip()
    if explicit:
        return explicit
    try:
        proc = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=str(cwd),
            env=child_env,
            capture_output=True,
            text=True,
            check=False,
        )
    except OSError:
        return ""
    return proc.stdout.strip() if proc.returncode == 0 else ""


def _parse_workflows(raw: str) -> Tuple[str, ...]:
    items = tuple(part.strip() for part in raw.split(",") if part.strip())
    return items or MERGE_GROUP_DEFAULT_WORKFLOWS


def _parse_non_negative_float(raw: str, default: float, name: str) -> float:
    text = raw.strip()
    if not text:
        return default
    try:
        value = float(text)
    except ValueError:
        raise ValueError(f"{name} must be a non-negative number (got {raw!r})") from None
    if value < 0 or not math.isfinite(value):
        raise ValueError(f"{name} must be a finite non-negative number (got {raw!r})")
    return value


def _default_gh_api_get(endpoint: str, *, env: Mapping[str, str]) -> Optional[str]:
    try:
        proc = subprocess.run(
            ["gh", "api", endpoint],
            env=dict(env),
            capture_output=True,
            text=True,
            check=False,
        )
    except FileNotFoundError:
        return None
    return proc.stdout if proc.returncode == 0 else None


def _fetch_paginated_items(
    endpoint_base: str,
    item_key: str,
    api_fetch: Callable[[str], Optional[str]],
) -> Optional[List[Dict[str, object]]]:
    items: List[Dict[str, object]] = []
    page = 1
    while True:
        separator = "&" if "?" in endpoint_base else "?"
        raw = api_fetch(f"{endpoint_base}{separator}per_page=100&page={page}")
        if not raw:
            return None
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            return None
        if not isinstance(payload, dict):
            return None
        page_items = payload.get(item_key)
        if not isinstance(page_items, list):
            return None
        items.extend(item for item in page_items if isinstance(item, dict))
        total_count = payload.get("total_count")
        if len(page_items) < 100:
            break
        if isinstance(total_count, int) and len(items) >= total_count:
            break
        page += 1
    return items


def _coerce_positive_int(value: object) -> Optional[int]:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if value > 0 else None
    if isinstance(value, str) and value.isdigit():
        parsed = int(value)
        return parsed if parsed > 0 else None
    return None


def _find_merge_group_candidate_run(
    *,
    repository: str,
    head_sha: str,
    workflows: Sequence[str],
    api_fetch: Callable[[str], Optional[str]],
) -> Optional[int]:
    encoded_sha = urllib.parse.quote(head_sha, safe="")
    best_key: Optional[Tuple[str, int]] = None
    best_run_id: Optional[int] = None

    for workflow in workflows:
        encoded_wf = urllib.parse.quote(workflow, safe="")
        endpoint = (
            f"repos/{repository}/actions/workflows/{encoded_wf}/runs"
            f"?event=merge_group&head_sha={encoded_sha}&per_page=10"
        )
        raw = api_fetch(endpoint)
        if not raw:
            continue
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            continue
        if not isinstance(payload, dict):
            continue
        runs = payload.get("workflow_runs")
        if not isinstance(runs, list):
            continue
        for run in runs:
            if not isinstance(run, dict):
                continue
            if run.get("event") != "merge_group":
                continue
            if run.get("head_sha") != head_sha:
                continue
            head_branch = run.get("head_branch")
            if not isinstance(head_branch, str) or not head_branch.startswith(MERGE_GROUP_BRANCH_PREFIX):
                continue
            if run.get("conclusion") in MERGE_GROUP_DISALLOWED_CONCLUSIONS:
                continue
            run_id = _coerce_positive_int(run.get("id"))
            if run_id is None:
                continue
            created_at = run.get("created_at")
            sort_key = (created_at if isinstance(created_at, str) else "", run_id)
            if best_key is None or sort_key > best_key:
                best_key = sort_key
                best_run_id = run_id

    return best_run_id


def _required_merge_group_jobs(
    *,
    binary_changed: bool,
    run_rust_daemon_build: bool,
    run_rust_daemon_fuzz: bool,
    run_rust_daemon_anneal: bool,
    run_daemon_vm_e2e: bool,
    run_installer_tests: bool,
    run_android_build: bool,
    run_android_e2e: bool,
    run_tla_verification: bool,
    run_python_tooling_tests: bool,
) -> List[str]:
    required: List[str] = []
    if run_rust_daemon_build:
        required.append(RUST_DAEMON_BUILD_JOB_NAME)
        if binary_changed:
            required.append(RUST_DAEMON_MUSL_JOB_NAME)
    if run_rust_daemon_fuzz:
        required.append(RUST_DAEMON_FUZZ_JOB_NAME)
    if run_rust_daemon_anneal:
        required.append(RUST_DAEMON_ANNEAL_JOB_NAME)
    if run_installer_tests:
        required.append(INSTALLER_TESTS_JOB_NAME)
    if run_daemon_vm_e2e:
        required.extend(DAEMON_VM_E2E_JOB_NAMES)
    if run_android_build:
        required.extend(ANDROID_BUILD_JOB_NAMES)
    if run_android_e2e:
        required.extend(ANDROID_E2E_JOB_NAMES)
    if run_tla_verification:
        required.append(TLA_VERIFICATION_JOB_NAME)
    if run_python_tooling_tests:
        required.append(PYTHON_TOOLING_TESTS_JOB_NAME)
    return required


def _index_jobs_by_name(jobs: Sequence[Dict[str, object]]) -> Dict[str, Dict[str, object]]:
    by_name: Dict[str, Tuple[int, Dict[str, object]]] = {}
    for idx, job in enumerate(jobs):
        name = job.get("name")
        if not isinstance(name, str) or not name:
            continue
        job_id = _coerce_positive_int(job.get("id"))
        order = job_id if job_id is not None else idx
        existing = by_name.get(name)
        if existing is None or order >= existing[0]:
            by_name[name] = (order, job)
    return {name: entry[1] for name, entry in by_name.items()}


def _check_merge_group_artifacts(
    artifacts: Sequence[Dict[str, object]],
    *,
    require_android_release_artifacts: bool,
    expect_baseline_profile: bool = False,
) -> Tuple[bool, bool, str]:
    unexpired_names = [
        name for item in artifacts if not item.get("expired") and isinstance((name := item.get("name")), str) and name
    ]
    has_baseline_profile = "baseline-profile" in unexpired_names
    if not require_android_release_artifacts:
        return True, False, ""
    missing: List[str] = []
    if "daemon-binaries" not in unexpired_names:
        missing.append("daemon-binaries")
    if not any(name.startswith("allure-results-") for name in unexpired_names):
        missing.append("allure-results-*")
    if expect_baseline_profile and not has_baseline_profile:
        missing.append("baseline-profile")
    if missing:
        return False, False, f"waiting for unexpired artifacts: {', '.join(missing)}"
    return True, has_baseline_profile, ""


def _evaluate_merge_group_reuse(
    *,
    repository: str,
    head_sha: str,
    workflows: Sequence[str],
    required_jobs: Sequence[str],
    publish_android_release: bool,
    poll_max_seconds: float,
    poll_interval_seconds: float,
    api_fetch: Callable[[str], Optional[str]],
    sleep_fn: Callable[[float], None],
    monotonic_fn: Callable[[], float],
) -> MergeGroupReuseDecision:
    if not head_sha:
        return MergeGroupReuseDecision(reused=False, reason="unable to resolve HEAD SHA")

    run_id = _find_merge_group_candidate_run(
        repository=repository,
        head_sha=head_sha,
        workflows=workflows,
        api_fetch=api_fetch,
    )
    if run_id is None:
        return MergeGroupReuseDecision(reused=False, reason=f"no matching merge_group run found for {head_sha}")

    run_id_str = str(run_id)
    deadline = monotonic_fn() + poll_max_seconds
    last_reason = f"timed out waiting for merge_group run {run_id_str}"

    while True:
        jobs = _fetch_paginated_items(f"repos/{repository}/actions/runs/{run_id_str}/jobs", "jobs", api_fetch)
        if jobs is None:
            last_reason = f"failed to fetch jobs for merge_group run {run_id_str}"
        else:
            jobs_by_name = _index_jobs_by_name(jobs)
            gate_job = jobs_by_name.get(CI_GATE_JOB_NAME)
            if gate_job is None or gate_job.get("status") != "completed":
                last_reason = f"merge_group run {run_id_str} job '{CI_GATE_JOB_NAME}' not yet completed"
            elif gate_job.get("conclusion") != "success":
                return MergeGroupReuseDecision(
                    reused=False,
                    reason=(
                        f"merge_group run {run_id_str} job '{CI_GATE_JOB_NAME}' concluded "
                        f"with {gate_job.get('conclusion')!r}"
                    ),
                )
            else:
                failed_or_skipped: List[str] = []
                pending: List[str] = []
                for job_name in required_jobs:
                    job = jobs_by_name.get(job_name)
                    if job is None:
                        failed_or_skipped.append(f"{job_name} (missing)")
                    elif job.get("status") != "completed":
                        pending.append(job_name)
                    elif job.get("conclusion") != "success":
                        failed_or_skipped.append(f"{job_name} ({job.get('conclusion')})")

                if failed_or_skipped:
                    return MergeGroupReuseDecision(
                        reused=False,
                        reason=(
                            f"merge_group run {run_id_str} did not succeed for required jobs: "
                            f"{', '.join(failed_or_skipped)}"
                        ),
                    )
                if pending:
                    last_reason = f"merge_group run {run_id_str} required jobs still finishing: {', '.join(pending)}"
                elif not publish_android_release:
                    return MergeGroupReuseDecision(
                        reused=True,
                        run_id=run_id_str,
                        has_baseline_profile=False,
                        reason=f"reused verified merge_group run {run_id_str}",
                    )
                else:
                    artifacts = _fetch_paginated_items(
                        f"repos/{repository}/actions/runs/{run_id_str}/artifacts",
                        "artifacts",
                        api_fetch,
                    )
                    if artifacts is None:
                        last_reason = f"failed to fetch artifacts for merge_group run {run_id_str}"
                    else:
                        bp_merge_job = jobs_by_name.get(BASELINE_PROFILE_MERGE_JOB_NAME)
                        expect_baseline_profile = (
                            bp_merge_job is not None
                            and bp_merge_job.get("status") == "completed"
                            and bp_merge_job.get("conclusion") == "success"
                        )
                        ready, has_baseline_profile, artifact_reason = _check_merge_group_artifacts(
                            artifacts,
                            require_android_release_artifacts=True,
                            expect_baseline_profile=expect_baseline_profile,
                        )
                        if ready:
                            return MergeGroupReuseDecision(
                                reused=True,
                                run_id=run_id_str,
                                has_baseline_profile=has_baseline_profile,
                                reason=f"reused verified merge_group run {run_id_str}",
                            )
                        last_reason = f"merge_group run {run_id_str} {artifact_reason}"

        remaining = deadline - monotonic_fn()
        if remaining <= 0:
            return MergeGroupReuseDecision(reused=False, reason=last_reason)
        sleep_seconds = min(poll_interval_seconds, remaining) if poll_interval_seconds > 0 else 0.0
        if sleep_seconds > 0:
            sleep_fn(sleep_seconds)


def run_change_check(
    env: Mapping[str, str],
    *,
    cwd: Optional[Path] = None,
    api_fetch: Optional[Callable[[str], Optional[str]]] = None,
    sleep_fn: Callable[[float], None] = time.sleep,
    monotonic_fn: Callable[[], float] = time.monotonic,
) -> ChangeCheckResult:
    """Execute daemon change detection, write GitHub outputs/summary, and return the decision."""
    repository = env.get("GITHUB_REPOSITORY", "").strip()
    if not repository:
        raise ValueError("GITHUB_REPOSITORY is required")
    github_output = env.get("GITHUB_OUTPUT", "").strip()
    if not github_output:
        raise ValueError("GITHUB_OUTPUT is required")

    work_dir = (cwd or Path.cwd()).resolve()
    child_env = dict(env)

    event_name = env.get("EVENT_NAME", "")
    github_ref = env.get("GITHUB_REF", "")
    pr_base_sha = env.get("PR_BASE_SHA", "")
    merge_group_base_sha = env.get("MERGE_GROUP_BASE_SHA", "")
    push_before_sha = env.get("PUSH_BEFORE_SHA", "")
    force_daemon_tests = env.get("FORCE_DAEMON_TESTS", "false") == "true"

    hash_script = env.get("DAEMON_BUILD_HASH_SCRIPT") or str(REPO_ROOT / "scripts" / "daemon_build_hash.py")
    release_signing_script = env.get("RELEASE_SIGNING_SCRIPT") or str(REPO_ROOT / "scripts" / "release_signing.py")
    release_signing_pubkey_file = env.get("RELEASE_SIGNING_PUBKEY_FILE") or str(
        REPO_ROOT / "daemon" / "src" / "release_signing.pub"
    )

    expected_hash = _compute_expected_hash(hash_script, cwd=work_dir, env=child_env)
    expected_marker = f"AGENTSTERM_BUILD_HASH_V1:{expected_hash}:END".encode()
    print(f"Expected daemon build hash: {expected_hash}", flush=True)

    base_sha = resolve_base_sha(
        event_name=event_name,
        pr_base_sha=pr_base_sha,
        merge_group_base_sha=merge_group_base_sha,
        push_before_sha=push_before_sha,
    )
    changed_files = _list_changed_files(base_sha, cwd=work_dir, env=child_env)
    classification = classify_changed_files(
        changed_files,
        event_name=event_name,
        force_daemon_tests=force_daemon_tests,
    )

    dist_dir = work_dir / "dist-daemon"
    binary_changed = True
    published_hash = "none"

    # Manual main dispatches and scheduled runs compile fresh daemon binaries; PRs,
    # merge_group, and pushes to main verify and reuse the signed latest release
    # binaries when their embedded build hash matches HEAD.
    if requires_fresh_daemon_build(event_name, github_ref):
        if event_name == "schedule":
            published_hash = "skipped (scheduled main build)"
            print(
                "Scheduled main run: skipping latest release reuse and compiling fresh daemon binaries.",
                flush=True,
            )
        else:
            published_hash = "skipped (fresh main release build)"
            print(
                "Manual main dispatch run: skipping latest release reuse and compiling fresh daemon binaries.",
                flush=True,
            )
    else:
        dist_dir.mkdir(parents=True, exist_ok=True)
        try:
            download_proc = subprocess.run(
                [
                    "gh",
                    "release",
                    "download",
                    "latest",
                    "--repo",
                    repository,
                    "--dir",
                    "dist-daemon",
                    "--pattern",
                    "agentsterm-daemon-linux-*",
                ],
                cwd=str(work_dir),
                env=child_env,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                check=False,
            )
            download_ok = download_proc.returncode == 0
        except FileNotFoundError:
            download_ok = False
        if download_ok and _verify_downloaded_binaries(
            dist_dir=dist_dir,
            expected_marker=expected_marker,
            release_signing_script=release_signing_script,
            release_signing_pubkey_file=release_signing_pubkey_file,
            env=child_env,
        ):
            published_hash = expected_hash
            print(f"Verified signed latest release binaries match build hash: {published_hash}", flush=True)
            binary_changed = False

    if binary_changed:
        shutil.rmtree(dist_dir, ignore_errors=True)

    if classification.docs_only:
        base_run_rust_daemon_build = False
        base_run_rust_daemon_fuzz = False
        base_run_rust_daemon_anneal = False
        base_run_daemon_vm_e2e = False
        base_run_installer_tests = False
        base_run_android_build = False
        base_run_android_e2e = False
        base_run_android_benchmarks = False
        base_run_android_microbenchmarks = False
    else:
        base_run_rust_daemon_build = (
            binary_changed
            or classification.daemon_rs_tests_changed
            or classification.daemon_fuzz_changed
            or force_daemon_tests
        )
        base_run_rust_daemon_fuzz = base_run_rust_daemon_build
        base_run_rust_daemon_anneal = binary_changed or classification.daemon_anneal_changed or force_daemon_tests
        base_run_daemon_vm_e2e = binary_changed or classification.daemon_e2e_harness_changed or force_daemon_tests
        base_run_installer_tests = binary_changed or classification.installer_tests_changed or force_daemon_tests

        skip_all_android = classification.non_android_only and not binary_changed
        skip_theme_e2e_and_benchmarks = (
            classification.theme_only and not binary_changed and event_name in ("pull_request", "merge_group")
        )
        skip_android_e2e = skip_all_android or skip_theme_e2e_and_benchmarks
        skip_android_benchmarks = (
            skip_all_android
            or skip_theme_e2e_and_benchmarks
            or (classification.daemon_only and event_name in ("pull_request", "merge_group"))
        )
        skip_android_microbenchmarks = skip_android_benchmarks or classification.non_microbenchmark_only
        base_run_android_build = not skip_all_android
        base_run_android_e2e = not skip_android_e2e
        base_run_android_benchmarks = not skip_android_benchmarks
        base_run_android_microbenchmarks = not skip_android_microbenchmarks

    base_run_tla_verification = classification.tla_verification_changed or force_daemon_tests
    base_run_python_tooling_tests = classification.python_tooling_tests_changed or force_daemon_tests
    publish_android_release = base_run_android_build

    reuse_decision = MergeGroupReuseDecision(reused=False)
    if (
        event_name == "push"
        and github_ref == "refs/heads/main"
        and not force_daemon_tests
        and not classification.docs_only
    ):
        if not changed_files:
            reuse_decision = MergeGroupReuseDecision(
                reused=False,
                reason="unable to verify changed files (empty diff)",
            )
        else:
            workflows = _parse_workflows(env.get("MERGE_GROUP_WORKFLOWS", ""))
            poll_max_seconds = _parse_non_negative_float(
                env.get("MERGE_GROUP_POLL_MAX_SECONDS", ""),
                MERGE_GROUP_DEFAULT_POLL_MAX_SECONDS,
                "MERGE_GROUP_POLL_MAX_SECONDS",
            )
            poll_interval_seconds = _parse_non_negative_float(
                env.get("MERGE_GROUP_POLL_INTERVAL_SECONDS", ""),
                MERGE_GROUP_DEFAULT_POLL_INTERVAL_SECONDS,
                "MERGE_GROUP_POLL_INTERVAL_SECONDS",
            )
            head_sha = _resolve_head_sha(env, cwd=work_dir, child_env=child_env)
            # merge_group skips E2E and benchmarks for theme-only diffs with unchanged daemon
            # binaries while keeping Android build/unit/lint/dep-health required and uploading
            # daemon-binaries, so push-to-main must match that requirement when reusing it.
            merge_group_skips_theme_e2e = classification.theme_only and not binary_changed
            required_jobs = _required_merge_group_jobs(
                binary_changed=binary_changed,
                run_rust_daemon_build=base_run_rust_daemon_build,
                run_rust_daemon_fuzz=base_run_rust_daemon_fuzz,
                run_rust_daemon_anneal=base_run_rust_daemon_anneal,
                run_daemon_vm_e2e=base_run_daemon_vm_e2e,
                run_installer_tests=base_run_installer_tests,
                run_android_build=base_run_android_build,
                run_android_e2e=base_run_android_e2e and not merge_group_skips_theme_e2e,
                run_tla_verification=base_run_tla_verification,
                run_python_tooling_tests=base_run_python_tooling_tests,
            )
            fetch_fn = api_fetch or (lambda endpoint: _default_gh_api_get(endpoint, env=child_env))
            reuse_decision = _evaluate_merge_group_reuse(
                repository=repository,
                head_sha=head_sha,
                workflows=workflows,
                required_jobs=required_jobs,
                publish_android_release=publish_android_release,
                poll_max_seconds=poll_max_seconds,
                poll_interval_seconds=poll_interval_seconds,
                api_fetch=fetch_fn,
                sleep_fn=sleep_fn,
                monotonic_fn=monotonic_fn,
            )
        if reuse_decision.reason:
            print(f"merge_group reuse decision (reused={reuse_decision.reused}): {reuse_decision.reason}", flush=True)

    if reuse_decision.reused:
        shutil.rmtree(dist_dir, ignore_errors=True)
        run_rust_daemon_build = False
        run_rust_daemon_fuzz = False
        run_rust_daemon_anneal = False
        run_daemon_vm_e2e = False
        run_installer_tests = False
        run_android_build = False
        run_android_e2e = False
        run_android_benchmarks = False
        run_android_microbenchmarks = False
        run_tla_verification = False
        run_python_tooling_tests = False
        run_debug_apk_package = publish_android_release
    else:
        run_rust_daemon_build = base_run_rust_daemon_build
        run_rust_daemon_fuzz = base_run_rust_daemon_fuzz
        run_rust_daemon_anneal = base_run_rust_daemon_anneal
        run_daemon_vm_e2e = base_run_daemon_vm_e2e
        run_installer_tests = base_run_installer_tests
        run_android_build = base_run_android_build
        run_android_e2e = base_run_android_e2e
        run_android_benchmarks = base_run_android_benchmarks
        run_android_microbenchmarks = base_run_android_microbenchmarks
        run_tla_verification = base_run_tla_verification
        run_python_tooling_tests = base_run_python_tooling_tests
        run_debug_apk_package = False

    result = ChangeCheckResult(
        expected_hash=expected_hash,
        published_hash=published_hash,
        binary_changed=binary_changed,
        run_rust_daemon_build=run_rust_daemon_build,
        run_rust_daemon_fuzz=run_rust_daemon_fuzz,
        run_rust_daemon_anneal=run_rust_daemon_anneal,
        run_daemon_vm_e2e=run_daemon_vm_e2e,
        run_installer_tests=run_installer_tests,
        docs_only=classification.docs_only,
        run_android_build=run_android_build,
        run_android_e2e=run_android_e2e,
        run_android_benchmarks=run_android_benchmarks,
        run_android_microbenchmarks=run_android_microbenchmarks,
        run_tla_verification=run_tla_verification,
        run_python_tooling_tests=run_python_tooling_tests,
        publish_android_release=publish_android_release,
        reuse_verified_ci=reuse_decision.reused,
        reuse_merge_group_run_id=reuse_decision.run_id,
        reuse_reason=reuse_decision.reason,
        has_reused_baseline_profile=reuse_decision.has_baseline_profile,
        run_debug_apk_package=run_debug_apk_package,
        run_cache_warming=event_name == "merge_group" and any(CACHE_WARMING_RE.search(rel) for rel in changed_files),
    )

    write_github_output(result.to_github_outputs(), path=Path(github_output))
    step_summary = env.get("GITHUB_STEP_SUMMARY", "").strip()
    if step_summary:
        append_step_summary(result.to_markdown_summary(), path=Path(step_summary))

    return result


def _build_parser() -> argparse.ArgumentParser:
    return argparse.ArgumentParser(
        prog="infra change-check",
        description="Detect daemon binary, test, and Android source changes for CI job routing.",
    )


def main(argv: Optional[Sequence[str]] = None) -> int:
    _build_parser().parse_args(argv)
    try:
        run_change_check(os.environ, cwd=Path.cwd())
    except (ValueError, RuntimeError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1
    return 0
