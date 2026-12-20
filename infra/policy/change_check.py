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
import os
import re
import shutil
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Mapping, Optional, Sequence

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

# Additional paths restricted to the Rust daemon and Docker VM harness (never Android app code,
# Gradle, wire contracts, or CI workflows). PR/merge_group changes limited to these paths still
# run Android build/unit tests and live app<->daemon E2E while skipping offline Android benchmarks.
DAEMON_ONLY_EXTRA_RE = re.compile(r"^(daemon/|rust-toolchain\.toml$|e2e/docker-vm/|docs/|[^/]+\.md$)")

# Android modules that `:microbenchmark` does not depend on (it depends only on
# `:core-data`, `:core-markdown`, `:core-terminal`, and `:core-trace`). Changes
# restricted to these paths (plus daemon/docs/non-Android paths) skip microbenchmarks while
# still running unit tests, E2E, and macrobenchmarks.
ANDROID_NON_MICROBENCHMARK_RE = re.compile(
    r"^android/(app|core/(attachments|sync|ui|testing)|ui/markdown|feature/(desktop|terminal|reminders)|"
    r"benchmarks/macro|release-e2e)/"
)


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
    docs_only: bool = False
    non_android_only: bool = False
    daemon_only: bool = False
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
        }

    def to_markdown_summary(self) -> str:
        return "\n".join(
            [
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
                "",
            ]
        )


def requires_fresh_daemon_build(event_name: str, github_ref: str) -> bool:
    """Manual main dispatches force fresh daemon binaries; pushes reuse verified signed releases."""
    return github_ref == "refs/heads/main" and event_name == "workflow_dispatch"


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
    non_microbenchmark_only = diff_routable and all(_is_non_microbenchmark_path(rel) for rel in changed_files)

    return PathClassification(
        daemon_rs_tests_changed=daemon_rs_tests_changed,
        daemon_fuzz_changed=daemon_fuzz_changed,
        daemon_anneal_changed=daemon_anneal_changed,
        daemon_e2e_harness_changed=daemon_e2e_harness_changed,
        installer_tests_changed=installer_tests_changed,
        tla_verification_changed=tla_verification_changed or not diff_routable,
        docs_only=docs_only,
        non_android_only=non_android_only,
        daemon_only=daemon_only,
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


def run_change_check(env: Mapping[str, str], *, cwd: Optional[Path] = None) -> ChangeCheckResult:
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

    # Manual main dispatches compile fresh daemon binaries; PRs, merge_group, and
    # pushes to main verify and reuse the signed latest release binaries when their
    # embedded build hash matches HEAD.
    if requires_fresh_daemon_build(event_name, github_ref):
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
        run_rust_daemon_build = False
        run_rust_daemon_fuzz = False
        run_rust_daemon_anneal = False
        run_daemon_vm_e2e = False
        run_installer_tests = False
        run_android_build = False
        run_android_e2e = False
        run_android_benchmarks = False
        run_android_microbenchmarks = False
    else:
        run_rust_daemon_build = (
            binary_changed
            or classification.daemon_rs_tests_changed
            or classification.daemon_fuzz_changed
            or force_daemon_tests
        )
        run_rust_daemon_fuzz = run_rust_daemon_build
        run_rust_daemon_anneal = binary_changed or classification.daemon_anneal_changed or force_daemon_tests
        run_daemon_vm_e2e = binary_changed or classification.daemon_e2e_harness_changed or force_daemon_tests
        run_installer_tests = binary_changed or classification.installer_tests_changed or force_daemon_tests

        skip_all_android = classification.non_android_only and not binary_changed
        skip_android_benchmarks = skip_all_android or (
            classification.daemon_only and event_name in ("pull_request", "merge_group")
        )
        skip_android_microbenchmarks = skip_android_benchmarks or classification.non_microbenchmark_only
        run_android_build = not skip_all_android
        run_android_e2e = not skip_all_android
        run_android_benchmarks = not skip_android_benchmarks
        run_android_microbenchmarks = not skip_android_microbenchmarks

    run_tla_verification = classification.tla_verification_changed or force_daemon_tests
    run_python_tooling_tests = not classification.docs_only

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
