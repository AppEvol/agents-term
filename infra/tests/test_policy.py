"""Unit tests for infra.policy.ci_gate and infra.policy.change_check."""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import stat
import subprocess
import tempfile
import textwrap
import time
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple
from unittest import mock

from infra import REPO_ROOT
from infra.policy import change_check, ci_gate

EXPECTED_HASH = "a" * 40

ALL_GREEN_GATE_ENV: Dict[str, str] = {
    "STATIC_CHECKS": "success",
    "VERIFICATION_AND_TOOLING": "success",
    "CHANGE_CHECK": "success",
    "BINARY_CHANGED": "true",
    "RUST_DAEMON_BUILD": "success",
    "RUST_DAEMON_MUSL_BUILD": "success",
    "RUST_DAEMON_CHECKS": "success",
    "RUST_DAEMON_VM_E2E": "success",
    "ANDROID_BUILD_AND_UNIT": "success",
    "ANDROID_LINT": "success",
    "ANDROID_DEPENDENCY_HEALTH": "success",
    "ANDROID_E2E_BUILD": "success",
    "ANDROID_E2E": "success",
    "ANDROID_E2E_REAL_VM": "success",
    "RELEASE_APK_E2E_BUILD": "success",
    "RELEASE_APK_E2E": "success",
    "ANDROID_BENCHMARKS": "success",
    "RUN_ANDROID_BUILD": "true",
    "RUN_ANDROID_E2E": "true",
    "RUN_ANDROID_BENCHMARKS": "true",
    "RUN_RUST_DAEMON_BUILD": "true",
    "RUN_RUST_DAEMON_FUZZ": "true",
    "RUN_RUST_DAEMON_ANNEAL": "true",
    "RUN_DAEMON_VM_E2E": "true",
    "RUN_INSTALLER_TESTS": "true",
    "RUN_TLA_VERIFICATION": "true",
    "RUN_PYTHON_TOOLING_TESTS": "true",
}


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _parse_kv_file(path: Path) -> Dict[str, str]:
    result: Dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            key, value = line.split("=", 1)
            result[key] = value
    return result


class CiGateTest(unittest.TestCase):
    def _run_gate(self, **overrides: str) -> Tuple[int, str]:
        env = {**ALL_GREEN_GATE_ENV, **overrides}
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, env, clear=True), redirect_stderr(stderr):
            rc = ci_gate.main([])
        return rc, stderr.getvalue()

    def test_all_success_passes(self) -> None:
        rc, stderr = self._run_gate()
        self.assertEqual(rc, 0, msg=stderr)
        self.assertEqual(stderr, "")

    def test_daemon_skipped_passes_when_all_daemon_flags_false(self) -> None:
        rc, stderr = self._run_gate(
            BINARY_CHANGED="false",
            RUST_DAEMON_BUILD="skipped",
            RUST_DAEMON_MUSL_BUILD="skipped",
            RUST_DAEMON_CHECKS="skipped",
            RUST_DAEMON_VM_E2E="skipped",
            RUN_RUST_DAEMON_BUILD="false",
            RUN_RUST_DAEMON_FUZZ="false",
            RUN_RUST_DAEMON_ANNEAL="false",
            RUN_DAEMON_VM_E2E="false",
            RUN_INSTALLER_TESTS="false",
        )
        self.assertEqual(rc, 0, msg=stderr)

    def test_cache_warming_trial_blocks_only_when_it_ran_or_was_required(self) -> None:
        for result, flag, expected_rc in (
            ("success", "true", 0),
            ("skipped", "false", 0),
            ("failure", "true", 1),
            ("skipped", "true", 1),
            ("skipped", "", 1),
        ):
            with self.subTest(result=result, flag=flag):
                rc, _stderr = self._run_gate(CACHE_WARMING=result, RUN_CACHE_WARMING=flag)
                self.assertEqual(rc, expected_rc)

    def test_rust_daemon_skipped_rejected_when_build_flag_not_false(self) -> None:
        for flag_val in ("true", ""):
            with self.subTest(flag_val=flag_val):
                rc, stderr = self._run_gate(RUST_DAEMON_BUILD="skipped", RUN_RUST_DAEMON_BUILD=flag_val)
                self.assertEqual(rc, 1)
                self.assertIn("FAIL: rust-daemon-build-and-test = skipped (expected success)", stderr)

    def test_rust_daemon_musl_build_skip_rules(self) -> None:
        for overrides in (
            {"RUN_RUST_DAEMON_BUILD": "false", "BINARY_CHANGED": "true"},
            {"RUN_RUST_DAEMON_BUILD": "true", "BINARY_CHANGED": "false"},
            {"RUN_RUST_DAEMON_BUILD": "false", "BINARY_CHANGED": "false"},
        ):
            with self.subTest(allowed=overrides):
                rc, stderr = self._run_gate(RUST_DAEMON_MUSL_BUILD="skipped", **overrides)
                self.assertEqual(rc, 0, msg=stderr)

        for build_flag in ("true", ""):
            for binary_changed in ("true", ""):
                with self.subTest(build_flag=build_flag, binary_changed=binary_changed):
                    rc, stderr = self._run_gate(
                        RUST_DAEMON_MUSL_BUILD="skipped",
                        RUN_RUST_DAEMON_BUILD=build_flag,
                        BINARY_CHANGED=binary_changed,
                    )
                    self.assertEqual(rc, 1)
                    self.assertIn("FAIL: rust-daemon-musl-build = skipped (expected success)", stderr)

    def test_daemon_skipped_rejected_when_any_daemon_checks_flag_not_false(self) -> None:
        all_false = {
            "RUN_RUST_DAEMON_FUZZ": "false",
            "RUN_RUST_DAEMON_ANNEAL": "false",
            "RUN_INSTALLER_TESTS": "false",
        }
        for flag in ci_gate.DAEMON_CHECKS_RUN_FLAGS:
            for flag_val in ("true", ""):
                with self.subTest(flag=flag, flag_val=flag_val):
                    rc, stderr = self._run_gate(RUST_DAEMON_CHECKS="skipped", **{**all_false, flag: flag_val})
                    self.assertEqual(rc, 1)
                    self.assertIn("FAIL: rust-daemon-checks = skipped (expected success)", stderr)

    def test_rust_daemon_vm_e2e_skipped_rejected_when_flag_not_false(self) -> None:
        rc_ok, stderr_ok = self._run_gate(RUST_DAEMON_VM_E2E="skipped", RUN_DAEMON_VM_E2E="false")
        self.assertEqual(rc_ok, 0, msg=stderr_ok)

        for flag_val in ("true", ""):
            with self.subTest(flag_val=flag_val):
                rc, stderr = self._run_gate(RUST_DAEMON_VM_E2E="skipped", RUN_DAEMON_VM_E2E=flag_val)
                self.assertEqual(rc, 1)
                self.assertIn("FAIL: rust-daemon-vm-e2e = skipped (expected success)", stderr)

    def test_docs_only_allows_skipped_android_and_daemon_jobs(self) -> None:
        rc, stderr = self._run_gate(
            BINARY_CHANGED="false",
            RUN_ANDROID_BUILD="false",
            RUN_ANDROID_E2E="false",
            RUN_ANDROID_BENCHMARKS="false",
            ANDROID_BUILD_AND_UNIT="skipped",
            ANDROID_LINT="skipped",
            ANDROID_DEPENDENCY_HEALTH="skipped",
            ANDROID_E2E_BUILD="skipped",
            ANDROID_E2E="skipped",
            ANDROID_E2E_REAL_VM="skipped",
            RELEASE_APK_E2E_BUILD="skipped",
            RELEASE_APK_E2E="skipped",
            ANDROID_BENCHMARKS="skipped",
            RUST_DAEMON_BUILD="skipped",
            RUST_DAEMON_MUSL_BUILD="skipped",
            RUST_DAEMON_CHECKS="skipped",
            RUST_DAEMON_VM_E2E="skipped",
            RUN_RUST_DAEMON_BUILD="false",
            RUN_RUST_DAEMON_FUZZ="false",
            RUN_RUST_DAEMON_ANNEAL="false",
            RUN_DAEMON_VM_E2E="false",
            RUN_INSTALLER_TESTS="false",
        )
        self.assertEqual(rc, 0, msg=stderr)

    def test_daemon_only_pr_allows_skipping_benchmarks_only(self) -> None:
        rc, stderr = self._run_gate(
            RUN_ANDROID_BUILD="true",
            RUN_ANDROID_E2E="true",
            RUN_ANDROID_BENCHMARKS="false",
            ANDROID_BENCHMARKS="skipped",
        )
        self.assertEqual(rc, 0, msg=stderr)

        for var, job in (
            ("ANDROID_BUILD_AND_UNIT", "android-build-and-unit"),
            ("ANDROID_LINT", "android-lint"),
            ("ANDROID_DEPENDENCY_HEALTH", "android-dependency-health"),
            ("ANDROID_E2E_BUILD", "android-e2e-build"),
            ("ANDROID_E2E", "android-e2e"),
            ("ANDROID_E2E_REAL_VM", "android-e2e-real-vm"),
            ("RELEASE_APK_E2E_BUILD", "release-apk-e2e-build"),
            ("RELEASE_APK_E2E", "release-apk-e2e"),
        ):
            with self.subTest(job=job):
                rc_bad, stderr_bad = self._run_gate(
                    RUN_ANDROID_BUILD="true",
                    RUN_ANDROID_E2E="true",
                    RUN_ANDROID_BENCHMARKS="false",
                    ANDROID_BENCHMARKS="skipped",
                    **{var: "skipped"},
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn(f"FAIL: {job} = skipped (expected success)", stderr_bad)

    def test_android_jobs_independently_reject_unintended_skips(self) -> None:
        for var, job, run_flag in ci_gate.ANDROID_JOB_GATES:
            for flag_val in ("true", ""):
                with self.subTest(job=job, run_flag=run_flag, flag_val=flag_val):
                    rc, stderr = self._run_gate(**{run_flag: flag_val, var: "skipped"})
                    self.assertEqual(rc, 1)
                    self.assertIn(f"FAIL: {job} = skipped (expected success)", stderr)

        # Skipping build alone must never allow skipping E2E or benchmarks.
        for var, job in (
            ("ANDROID_E2E_BUILD", "android-e2e-build"),
            ("ANDROID_E2E", "android-e2e"),
            ("ANDROID_E2E_REAL_VM", "android-e2e-real-vm"),
            ("RELEASE_APK_E2E_BUILD", "release-apk-e2e-build"),
            ("RELEASE_APK_E2E", "release-apk-e2e"),
            ("ANDROID_BENCHMARKS", "android-benchmarks"),
        ):
            with self.subTest(cross_gate=job):
                rc, stderr = self._run_gate(
                    RUN_ANDROID_BUILD="false",
                    ANDROID_BUILD_AND_UNIT="skipped",
                    ANDROID_LINT="skipped",
                    ANDROID_DEPENDENCY_HEALTH="skipped",
                    **{var: "skipped"},
                )
                self.assertEqual(rc, 1)
                self.assertIn(f"FAIL: {job} = skipped (expected success)", stderr)

    def test_android_skip_flags_still_reject_failed_android_jobs(self) -> None:
        for var, job, run_flag in ci_gate.ANDROID_JOB_GATES:
            for bad_state in ("failure", "cancelled", ""):
                with self.subTest(job=job, bad_state=bad_state):
                    rc, stderr = self._run_gate(**{run_flag: "false", var: bad_state})
                    self.assertEqual(rc, 1)
                    self.assertIn(f"FAIL: {job} = {bad_state} (expected success or skipped)", stderr)

    def test_required_jobs_must_succeed(self) -> None:
        for var, job in (
            ("STATIC_CHECKS", "static-checks"),
            ("CHANGE_CHECK", "change-check"),
        ):
            for bad_state in ("failure", "skipped", "cancelled", ""):
                with self.subTest(job=job, bad_state=bad_state):
                    rc, stderr = self._run_gate(**{var: bad_state})
                    self.assertEqual(rc, 1)
                    self.assertIn(f"FAIL: {job} = {bad_state} (expected success)", stderr)

    def test_allure_report_does_not_gate_ci_gate(self) -> None:
        for state in ("failure", "skipped", "cancelled", ""):
            with self.subTest(allure_state=state):
                rc, stderr = self._run_gate(ALLURE_REPORT=state)
                self.assertEqual(rc, 0, msg=stderr)

    def test_verification_skipped_allowed_only_when_both_flags_false(self) -> None:
        rc, stderr = self._run_gate(
            VERIFICATION_AND_TOOLING="skipped",
            RUN_TLA_VERIFICATION="false",
            RUN_PYTHON_TOOLING_TESTS="false",
        )
        self.assertEqual(rc, 0, msg=stderr)

        for flag in ci_gate.VERIFICATION_WORKFLOW_RUN_FLAGS:
            for flag_val in ("true", ""):
                with self.subTest(flag=flag, flag_val=flag_val):
                    base = {"RUN_TLA_VERIFICATION": "false", "RUN_PYTHON_TOOLING_TESTS": "false"}
                    rc_bad, stderr_bad = self._run_gate(
                        VERIFICATION_AND_TOOLING="skipped",
                        **{**base, flag: flag_val},
                    )
                    self.assertEqual(rc_bad, 1)
                    self.assertIn("FAIL: verification-and-tooling = skipped (expected success)", stderr_bad)

        for bad_state in ("failure", "cancelled", ""):
            with self.subTest(bad_state=bad_state):
                rc_bad, stderr_bad = self._run_gate(
                    VERIFICATION_AND_TOOLING=bad_state,
                    RUN_TLA_VERIFICATION="false",
                    RUN_PYTHON_TOOLING_TESTS="false",
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn(
                    f"FAIL: verification-and-tooling = {bad_state} (expected success or skipped)",
                    stderr_bad,
                )

    def test_failed_daemon_job_blocks_gate_even_when_flags_false(self) -> None:
        for var, job in (
            ("RUST_DAEMON_BUILD", "rust-daemon-build-and-test"),
            ("RUST_DAEMON_MUSL_BUILD", "rust-daemon-musl-build"),
            ("RUST_DAEMON_CHECKS", "rust-daemon-checks"),
            ("RUST_DAEMON_VM_E2E", "rust-daemon-vm-e2e"),
        ):
            for bad_state in ("failure", "cancelled", ""):
                with self.subTest(job=job, bad_state=bad_state):
                    rc, stderr = self._run_gate(
                        BINARY_CHANGED="false",
                        RUN_RUST_DAEMON_BUILD="false",
                        RUN_RUST_DAEMON_FUZZ="false",
                        RUN_RUST_DAEMON_ANNEAL="false",
                        RUN_DAEMON_VM_E2E="false",
                        RUN_INSTALLER_TESTS="false",
                        **{var: bad_state},
                    )
                    self.assertEqual(rc, 1)
                    self.assertIn(f"FAIL: {job} = {bad_state} (expected success or skipped)", stderr)

    def test_package_debug_apk_and_reuse_mode_gating(self) -> None:
        all_skipped_reuse = {
            "BINARY_CHANGED": "false",
            "VERIFICATION_AND_TOOLING": "skipped",
            "RUST_DAEMON_BUILD": "skipped",
            "RUST_DAEMON_MUSL_BUILD": "skipped",
            "RUST_DAEMON_CHECKS": "skipped",
            "RUST_DAEMON_VM_E2E": "skipped",
            "ANDROID_BUILD_AND_UNIT": "skipped",
            "ANDROID_LINT": "skipped",
            "ANDROID_DEPENDENCY_HEALTH": "skipped",
            "ANDROID_E2E_BUILD": "skipped",
            "ANDROID_E2E": "skipped",
            "ANDROID_E2E_REAL_VM": "skipped",
            "RELEASE_APK_E2E_BUILD": "skipped",
            "RELEASE_APK_E2E": "skipped",
            "ANDROID_BENCHMARKS": "skipped",
            "RUN_ANDROID_BUILD": "false",
            "RUN_ANDROID_E2E": "false",
            "RUN_ANDROID_BENCHMARKS": "false",
            "RUN_RUST_DAEMON_BUILD": "false",
            "RUN_RUST_DAEMON_FUZZ": "false",
            "RUN_RUST_DAEMON_ANNEAL": "false",
            "RUN_DAEMON_VM_E2E": "false",
            "RUN_INSTALLER_TESTS": "false",
            "RUN_TLA_VERIFICATION": "false",
            "RUN_PYTHON_TOOLING_TESTS": "false",
        }

        rc_ok, stderr_ok = self._run_gate(
            **all_skipped_reuse,
            REUSE_VERIFIED_CI="true",
            PUBLISH_ANDROID_RELEASE="true",
            RUN_DEBUG_APK_PACKAGE="true",
            PACKAGE_DEBUG_APK="success",
        )
        self.assertEqual(rc_ok, 0, msg=stderr_ok)

        # Non-Android reuse push permits skipping package-debug-apk.
        rc_non_android, stderr_non_android = self._run_gate(
            **all_skipped_reuse,
            REUSE_VERIFIED_CI="true",
            PUBLISH_ANDROID_RELEASE="false",
            RUN_DEBUG_APK_PACKAGE="false",
            PACKAGE_DEBUG_APK="skipped",
        )
        self.assertEqual(rc_non_android, 0, msg=stderr_non_android)

        # When RUN_DEBUG_APK_PACKAGE=true, package-debug-apk must succeed.
        for bad_state in ("skipped", "failure", "cancelled", ""):
            with self.subTest(run_true_state=bad_state):
                rc_bad, stderr_bad = self._run_gate(
                    **all_skipped_reuse,
                    REUSE_VERIFIED_CI="true",
                    PUBLISH_ANDROID_RELEASE="true",
                    RUN_DEBUG_APK_PACKAGE="true",
                    PACKAGE_DEBUG_APK=bad_state,
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn(f"FAIL: package-debug-apk = {bad_state} (expected success)", stderr_bad)

        # Fail closed when reuse mode claims an Android release without enabling package-debug-apk.
        for flag_val in ("false", ""):
            with self.subTest(missing_pkg_flag=flag_val):
                rc_bad, stderr_bad = self._run_gate(
                    **all_skipped_reuse,
                    REUSE_VERIFIED_CI="true",
                    PUBLISH_ANDROID_RELEASE="true",
                    RUN_DEBUG_APK_PACKAGE=flag_val,
                    PACKAGE_DEBUG_APK="skipped",
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn("FAIL: package-debug-apk must run when REUSE_VERIFIED_CI=true", stderr_bad)

        # Explicit PACKAGE_DEBUG_APK failures still block even when RUN_DEBUG_APK_PACKAGE=false.
        for bad_state in ("failure", "cancelled", ""):
            with self.subTest(run_false_state=bad_state):
                rc_bad, stderr_bad = self._run_gate(
                    RUN_DEBUG_APK_PACKAGE="false",
                    PACKAGE_DEBUG_APK=bad_state,
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn(f"FAIL: package-debug-apk = {bad_state} (expected success or skipped)", stderr_bad)

        # Invalid RUN_DEBUG_APK_PACKAGE values fail closed.
        rc_invalid, stderr_invalid = self._run_gate(
            RUN_DEBUG_APK_PACKAGE="maybe",
            PACKAGE_DEBUG_APK="skipped",
        )
        self.assertEqual(rc_invalid, 1)
        self.assertIn("FAIL: package-debug-apk = skipped (expected success)", stderr_invalid)


class ChangeCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-change-check-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.repo = self.tmp / "repo"
        self.repo.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.hash_script = self.tmp / "fake-hash.py"
        self.hash_script.write_text(f"print({EXPECTED_HASH!r})\n", encoding="utf-8")
        self.signing_key_path = self.tmp / "release-signing.pem"
        self.signing_pub_path = self.tmp / "release-signing.pub"
        subprocess.run(
            [
                "python3",
                str(REPO_ROOT / "scripts" / "release_signing.py"),
                "keygen",
                "--out",
                str(self.signing_key_path),
                "--pub-out",
                str(self.signing_pub_path),
            ],
            check=True,
            capture_output=True,
            text=True,
        )

        self._git("init", "-q")
        self._git("config", "user.name", "Test User")
        self._git("config", "user.email", "test@example.com")

        self._write_repo_file("README.md", "# Repo\n")
        self._write_repo_file("docs/architecture.md", "# Arch\n")
        self._write_repo_file("docs/live-debugging.md", "# Live\n")
        self._write_repo_file("docs/agents_debugging_tips.md", "# Tips\n")
        self._write_repo_file("android/app/Main.kt", "fun main() {}\n")
        self._write_repo_file("daemon/installer/install.sh", "#!/bin/sh\n")
        self._write_repo_file("daemon/tests/integration.rs", "// test\n")
        self._write_repo_file("daemon/installer/test_install.py", "# test\n")
        self._write_repo_file("e2e/docker-vm/test_e2e.py", "# test\n")
        self._git("add", ".")
        self._git("commit", "-q", "-m", "initial")
        self.base_sha = self._git("rev-parse", "HEAD").stdout.strip()

    def _git(self, *args: str) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["git", *args],
            cwd=self.repo,
            check=True,
            capture_output=True,
            text=True,
        )

    def _write_repo_file(self, rel: str, content: str) -> None:
        path = self.repo / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    def _commit_change(self, rel: str, content: str) -> None:
        self._write_repo_file(rel, content)
        self._git("add", rel)
        self._git("commit", "-q", "-m", f"update {rel}")

    def _install_fake_gh(
        self,
        *,
        published_hash: Optional[str] = EXPECTED_HASH,
        arm_hash: Optional[str] = None,
        fail_download: bool = False,
        bad_sha256: bool = False,
        wrong_sha_target: bool = False,
        bad_sig: bool = False,
        omit_sig: bool = False,
        sentinel_path: Optional[Path] = None,
    ) -> None:
        if fail_download:
            _write_executable(self.fake_bin / "gh", "#!/usr/bin/env bash\nexit 1\n")
            return

        assert published_hash is not None
        effective_arm_hash = arm_hash or published_hash
        sentinel_line = f'touch "{sentinel_path}"\n' if sentinel_path else ""
        x86_bytes = (
            "#!/usr/bin/env bash\n"
            f"# AGENTSTERM_BUILD_HASH_V1:{published_hash}:END\n"
            f"{sentinel_line}"
            f'if [ "${{1:-}}" = "version" ] && [ "${{2:-}}" = "--hash-only" ]; then echo "{published_hash}"; fi\n'
        ).encode()
        arm_bytes = (f"#!/usr/bin/env bash\n# AGENTSTERM_BUILD_HASH_V1:{effective_arm_hash}:END\necho arm64\n").encode()

        x86_sha = "0" * 64 if bad_sha256 else hashlib.sha256(x86_bytes).hexdigest()
        arm_sha = hashlib.sha256(arm_bytes).hexdigest()
        x86_target = "other-file" if wrong_sha_target else "agentsterm-daemon-linux-x86_64"

        assets_dir = self.tmp / "release-assets"
        if assets_dir.exists():
            shutil.rmtree(assets_dir)
        assets_dir.mkdir(exist_ok=True)
        (assets_dir / "agentsterm-daemon-linux-x86_64").write_bytes(x86_bytes)
        x86_sha_file = assets_dir / "agentsterm-daemon-linux-x86_64.sha256"
        x86_sha_file.write_text(f"{x86_sha}  {x86_target}\n", encoding="utf-8")
        (assets_dir / "agentsterm-daemon-linux-aarch64").write_bytes(arm_bytes)
        arm_sha_file = assets_dir / "agentsterm-daemon-linux-aarch64.sha256"
        arm_sha_file.write_text(f"{arm_sha}  agentsterm-daemon-linux-aarch64\n", encoding="utf-8")
        if not omit_sig:
            if bad_sig:
                (assets_dir / "agentsterm-daemon-linux-x86_64.sha256.sig").write_text("AAAA\n", encoding="utf-8")
                (assets_dir / "agentsterm-daemon-linux-aarch64.sha256.sig").write_text("AAAA\n", encoding="utf-8")
            else:
                subprocess.run(
                    [
                        "python3",
                        str(REPO_ROOT / "scripts" / "release_signing.py"),
                        "sign",
                        "--key-file",
                        str(self.signing_key_path),
                        str(x86_sha_file),
                        str(arm_sha_file),
                    ],
                    check=True,
                    capture_output=True,
                    text=True,
                )

        _write_executable(
            self.fake_bin / "gh",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                if [ "${{1:-}}" != "release" ] || [ "${{2:-}}" != "download" ]; then
                  exit 1
                fi
                dir="."
                while [ $# -gt 0 ]; do
                  if [ "$1" = "--dir" ]; then
                    dir="$2"
                    shift 2
                  else
                    shift
                  fi
                done
                cp "{assets_dir}"/agentsterm-daemon-linux-* "$dir/"
                """
            ),
        )

    def _run_check(self, **extra_env: str) -> Tuple[Dict[str, str], str]:
        return self._run_check_with_hooks(extra_env=extra_env)

    def _run_check_with_hooks(
        self,
        *,
        api_fetch: Optional[Callable[[str], Optional[str]]] = None,
        sleep_fn: Callable[[float], None] = time.sleep,
        monotonic_fn: Callable[[], float] = time.monotonic,
        extra_env: Optional[Dict[str, str]] = None,
    ) -> Tuple[Dict[str, str], str]:
        output_file = self.tmp / "github_output.txt"
        summary_file = self.tmp / "github_summary.md"
        output_file.write_text("", encoding="utf-8")
        summary_file.write_text("", encoding="utf-8")

        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "GITHUB_REPOSITORY": "AppEvol/agents-term",
            "GITHUB_OUTPUT": str(output_file),
            "GITHUB_STEP_SUMMARY": str(summary_file),
            "DAEMON_BUILD_HASH_SCRIPT": str(self.hash_script),
            "RELEASE_SIGNING_SCRIPT": str(REPO_ROOT / "scripts" / "release_signing.py"),
            "RELEASE_SIGNING_PUBKEY_FILE": str(self.signing_pub_path),
        }
        for key in (
            "GITHUB_REF",
            "GITHUB_SHA",
            "EVENT_NAME",
            "PR_BASE_SHA",
            "MERGE_GROUP_BASE_SHA",
            "PUSH_BEFORE_SHA",
            "FORCE_DAEMON_TESTS",
            "MERGE_GROUP_WORKFLOWS",
            "MERGE_GROUP_POLL_MAX_SECONDS",
            "MERGE_GROUP_POLL_INTERVAL_SECONDS",
        ):
            env.pop(key, None)
        if extra_env:
            env.update(extra_env)

        stdout = io.StringIO()
        stderr = io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            change_check.run_change_check(
                env,
                cwd=self.repo,
                api_fetch=api_fetch,
                sleep_fn=sleep_fn,
                monotonic_fn=monotonic_fn,
            )
        self.assertEqual(stderr.getvalue(), "")
        return _parse_kv_file(output_file), summary_file.read_text(encoding="utf-8")

    def test_matching_published_hash_reuses_binaries(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(1) }\n")

        outputs, summary = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(
            outputs,
            {
                "binary_changed": "false",
                "run_rust_daemon_build": "false",
                "run_rust_daemon_fuzz": "false",
                "run_rust_daemon_anneal": "false",
                "run_daemon_vm_e2e": "false",
                "run_installer_tests": "false",
                "docs_only": "false",
                "run_android_build": "true",
                "run_android_e2e": "true",
                "run_android_benchmarks": "true",
                "run_android_microbenchmarks": "false",
                "run_tla_verification": "false",
                "run_python_tooling_tests": "false",
                "publish_android_release": "true",
                "reuse_verified_ci": "false",
                "reuse_merge_group_run_id": "",
                "has_reused_baseline_profile": "false",
                "run_debug_apk_package": "false",
                "run_cache_warming": "false",
            },
        )
        self.assertTrue((self.repo / "dist-daemon" / "agentsterm-daemon-linux-x86_64").is_file())
        self.assertIn("Binary changed: `false`", summary)
        self.assertIn("Run Android benchmarks (micro + macro): `true`", summary)

    def test_mismatched_published_hash_rebuilds_and_cleans_dist(self) -> None:
        self._install_fake_gh(published_hash="b" * 40)
        self._commit_change("android/app/Main.kt", "fun main() { println(2) }\n")

        outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(outputs["binary_changed"], "true")
        self.assertEqual(outputs["run_rust_daemon_build"], "true")
        self.assertEqual(outputs["run_rust_daemon_fuzz"], "true")
        self.assertEqual(outputs["run_rust_daemon_anneal"], "true")
        self.assertEqual(outputs["run_daemon_vm_e2e"], "true")
        self.assertEqual(outputs["run_installer_tests"], "true")
        self.assertEqual(outputs["docs_only"], "false")
        self.assertEqual(outputs["run_android_build"], "true")
        self.assertEqual(outputs["run_android_e2e"], "true")
        self.assertEqual(outputs["run_android_benchmarks"], "true")
        self.assertFalse((self.repo / "dist-daemon").exists())

    def test_bad_sha256_or_wrong_target_triggers_rebuild(self) -> None:
        for label, bad_sha256, wrong_sha_target in (
            ("bad_digest", True, False),
            ("wrong_target", False, True),
        ):
            with self.subTest(case=label):
                self._install_fake_gh(
                    published_hash=EXPECTED_HASH,
                    bad_sha256=bad_sha256,
                    wrong_sha_target=wrong_sha_target,
                )
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["binary_changed"], "true")
                self.assertFalse((self.repo / "dist-daemon").exists())

    def test_bad_sig_missing_sig_or_arm64_mismatch_triggers_rebuild_without_executing(self) -> None:
        sentinel = self.tmp / "ci-executed-sentinel"
        cases = (
            ("bad_sig", None, True, False),
            ("omit_sig", None, False, True),
            ("arm64_mismatch", "c" * 40, False, False),
        )
        for label, arm_hash, bad_sig, omit_sig in cases:
            with self.subTest(case=label):
                self._install_fake_gh(
                    published_hash=EXPECTED_HASH,
                    arm_hash=arm_hash,
                    bad_sig=bad_sig,
                    omit_sig=omit_sig,
                    sentinel_path=sentinel,
                )
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["binary_changed"], "true")
                self.assertFalse((self.repo / "dist-daemon").exists())
                self.assertFalse(sentinel.exists(), "change_check must never execute downloaded binaries")

    def test_missing_release_triggers_rebuild(self) -> None:
        self._install_fake_gh(fail_download=True)

        outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(outputs["binary_changed"], "true")
        self.assertFalse((self.repo / "dist-daemon").exists())

    def test_docs_only_skips_android_and_daemon_across_pr_merge_group_and_main_push(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("docs/architecture.md", "# Updated\n")
        self._commit_change("README.md", "# Updated README\n")

        cases = (
            ("pull_request", {"EVENT_NAME": "pull_request", "PR_BASE_SHA": self.base_sha}),
            ("merge_group", {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": self.base_sha}),
            ("push_main", {"EVENT_NAME": "push", "GITHUB_REF": "refs/heads/main", "PUSH_BEFORE_SHA": self.base_sha}),
        )
        for label, extra_env in cases:
            with self.subTest(event=label):
                outputs, summary = self._run_check(**extra_env)
                self.assertEqual(
                    outputs,
                    {
                        "binary_changed": "false",
                        "run_rust_daemon_build": "false",
                        "run_rust_daemon_fuzz": "false",
                        "run_rust_daemon_anneal": "false",
                        "run_daemon_vm_e2e": "false",
                        "run_installer_tests": "false",
                        "docs_only": "true",
                        "run_android_build": "false",
                        "run_android_e2e": "false",
                        "run_android_benchmarks": "false",
                        "run_android_microbenchmarks": "false",
                        "run_tla_verification": "false",
                        "run_python_tooling_tests": "false",
                        "publish_android_release": "false",
                        "reuse_verified_ci": "false",
                        "reuse_merge_group_run_id": "",
                        "has_reused_baseline_profile": "false",
                        "run_debug_apk_package": "false",
                        "run_cache_warming": "false",
                    },
                )
                self.assertTrue((self.repo / "dist-daemon" / "agentsterm-daemon-linux-x86_64").is_file())
                self.assertIn("Documentation-only change: `true`", summary)

        # Even if downloading latest fails on a docs-only push, docs_only still skips all build/test suites
        # and cleans dist-daemon so ci.yml does not attempt to upload missing artifacts.
        self._install_fake_gh(fail_download=True)
        outputs_no_gh, _ = self._run_check(
            EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha
        )
        self.assertEqual(outputs_no_gh["docs_only"], "true")
        self.assertEqual(outputs_no_gh["binary_changed"], "true")
        self.assertEqual(outputs_no_gh["run_rust_daemon_build"], "false")
        self.assertEqual(outputs_no_gh["run_rust_daemon_fuzz"], "false")
        self.assertEqual(outputs_no_gh["run_rust_daemon_anneal"], "false")
        self.assertEqual(outputs_no_gh["run_daemon_vm_e2e"], "false")
        self.assertEqual(outputs_no_gh["run_installer_tests"], "false")
        self.assertEqual(outputs_no_gh["run_android_build"], "false")
        self.assertEqual(outputs_no_gh["run_android_e2e"], "false")
        self.assertEqual(outputs_no_gh["run_android_benchmarks"], "false")
        self.assertFalse((self.repo / "dist-daemon").exists())

    def test_docs_only_fails_closed_on_dispatch_force_or_missing_before_sha(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("docs/architecture.md", "# Updated\n")

        dispatch_outputs, _ = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/feat/demo")
        self.assertEqual(dispatch_outputs["docs_only"], "false")
        self.assertEqual(dispatch_outputs["run_android_build"], "true")
        self.assertEqual(dispatch_outputs["run_android_e2e"], "true")
        self.assertEqual(dispatch_outputs["run_android_benchmarks"], "true")

        forced_outputs, _ = self._run_check(
            EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            PUSH_BEFORE_SHA=self.base_sha,
            FORCE_DAEMON_TESTS="true",
        )
        self.assertEqual(forced_outputs["docs_only"], "false")
        self.assertEqual(forced_outputs["binary_changed"], "false")
        self.assertEqual(forced_outputs["run_rust_daemon_build"], "true")
        self.assertEqual(forced_outputs["run_android_build"], "true")
        self.assertEqual(forced_outputs["run_android_e2e"], "true")
        self.assertEqual(forced_outputs["run_android_benchmarks"], "true")
        self.assertEqual(forced_outputs["run_android_microbenchmarks"], "true")
        self.assertEqual(forced_outputs["run_tla_verification"], "true")
        self.assertEqual(forced_outputs["run_python_tooling_tests"], "true")

        zero_sha_outputs, _ = self._run_check(
            EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            PUSH_BEFORE_SHA=change_check.ZERO_SHA,
        )
        self.assertEqual(zero_sha_outputs["docs_only"], "false")
        self.assertEqual(zero_sha_outputs["binary_changed"], "false")
        self.assertEqual(zero_sha_outputs["run_android_build"], "true")
        self.assertEqual(zero_sha_outputs["run_android_e2e"], "true")
        self.assertEqual(zero_sha_outputs["run_android_benchmarks"], "true")
        self.assertEqual(zero_sha_outputs["run_android_microbenchmarks"], "true")
        self.assertEqual(zero_sha_outputs["run_tla_verification"], "true")
        self.assertEqual(zero_sha_outputs["run_python_tooling_tests"], "true")

    def test_embedded_docs_do_not_skip_android_build(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        for doc in ("docs/live-debugging.md", "docs/agents_debugging_tips.md", "docs/reminders.md"):
            with self.subTest(doc=doc):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(doc, "# Embedded doc change\n")
                pr_outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(pr_outputs["docs_only"], "false")
                self.assertEqual(pr_outputs["run_android_build"], "true")
                self.assertEqual(pr_outputs["run_android_e2e"], "true")
                self.assertEqual(pr_outputs["run_android_benchmarks"], "false")

                main_outputs, _ = self._run_check(
                    EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha
                )
                self.assertEqual(main_outputs["docs_only"], "false")
                self.assertEqual(main_outputs["binary_changed"], "false")
                self.assertEqual(main_outputs["run_android_build"], "true")
                self.assertEqual(main_outputs["run_android_e2e"], "true")
                self.assertEqual(main_outputs["run_android_benchmarks"], "true")
                self.assertEqual(main_outputs["run_android_microbenchmarks"], "false")

    def test_non_android_tooling_only_skips_android_across_pr_merge_group_and_main_push(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        cases = (
            ("install_deps.sh", "false", "false", "false", "false"),
            ("pyproject.toml", "false", "false", "false", "false"),
            ("scripts/static-checks.sh", "false", "false", "false", "false"),
            ("scripts/run-anneal-checks.sh", "false", "true", "false", "false"),
            ("scripts/tests/test_supply_chain_invariants.py", "false", "false", "false", "false"),
            ("artifact-viewer/index.html", "false", "false", "false", "false"),
            ("daemon/installer/install.sh", "false", "false", "false", "true"),
            ("e2e/docker-vm/test_lifecycle_e2e.py", "false", "false", "true", "false"),
            ("e2e/docker-vm/vm_harness.py", "false", "false", "true", "false"),
            ("specs/tla/TabHistorySync.tla", "false", "false", "false", "false"),
            ("specs/anneal/pty_ring_math/Proof.lean", "false", "true", "false", "false"),
            ("infra/reporting/ci_timing.py", "true", "true", "true", "true"),
            ("infra/tests/test_policy.py", "false", "false", "false", "false"),
        )
        events = (
            ("pull_request", {"EVENT_NAME": "pull_request", "PR_BASE_SHA": self.base_sha}),
            ("merge_group", {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": self.base_sha}),
            ("push_main", {"EVENT_NAME": "push", "GITHUB_REF": "refs/heads/main", "PUSH_BEFORE_SHA": self.base_sha}),
        )
        for path, exp_rust, exp_anneal, exp_vm, exp_inst in cases:
            self._git("reset", "--hard", "-q", self.base_sha)
            self._commit_change(path, "# tooling update\n")
            for event_label, extra_env in events:
                with self.subTest(path=path, event=event_label):
                    outputs, _ = self._run_check(**extra_env)
                    self.assertEqual(outputs["docs_only"], "false")
                    self.assertEqual(outputs["binary_changed"], "false")
                    self.assertEqual(outputs["run_rust_daemon_build"], exp_rust)
                    self.assertEqual(outputs["run_rust_daemon_fuzz"], exp_rust)
                    self.assertEqual(outputs["run_rust_daemon_anneal"], exp_anneal)
                    self.assertEqual(outputs["run_daemon_vm_e2e"], exp_vm)
                    self.assertEqual(outputs["run_installer_tests"], exp_inst)
                    self.assertEqual(outputs["run_android_build"], "false")
                    self.assertEqual(outputs["run_android_e2e"], "false")
                    self.assertEqual(outputs["run_android_benchmarks"], "false")

        # Non-Android tooling changes fail closed when signed latest binaries cannot be verified.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._commit_change("daemon/installer/install.sh", "# changed installer\n")
        self._install_fake_gh(fail_download=True)
        pr_fail, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(pr_fail["binary_changed"], "true")
        self.assertEqual(pr_fail["run_android_build"], "true")
        self.assertEqual(pr_fail["run_android_e2e"], "true")
        self.assertEqual(pr_fail["run_android_benchmarks"], "false")

        main_fail, _ = self._run_check(EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha)
        self.assertEqual(main_fail["binary_changed"], "true")
        self.assertEqual(main_fail["run_android_build"], "true")
        self.assertEqual(main_fail["run_android_e2e"], "true")
        self.assertEqual(main_fail["run_android_benchmarks"], "true")

    def test_daemon_only_skips_android_benchmarks_on_pr_and_merge_group_only(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        daemon_paths = (
            "daemon/src/main.rs",
            "daemon/tests/integration.rs",
            "daemon/fuzz/fuzz_targets/protocol_wire.rs",
            "rust-toolchain.toml",
            "e2e/docker-vm/start_vm.sh",
            "e2e/docker-vm/Dockerfile",
        )
        for path in daemon_paths:
            self._git("reset", "--hard", "-q", self.base_sha)
            self._commit_change(path, "// daemon change\n")
            for event_label, extra_env in (
                ("pull_request", {"EVENT_NAME": "pull_request", "PR_BASE_SHA": self.base_sha}),
                ("merge_group", {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": self.base_sha}),
            ):
                with self.subTest(path=path, event=event_label):
                    outputs, _ = self._run_check(**extra_env)
                    self.assertEqual(outputs["docs_only"], "false")
                    self.assertEqual(outputs["run_android_build"], "true")
                    self.assertEqual(outputs["run_android_e2e"], "true")
                    self.assertEqual(outputs["run_android_benchmarks"], "false")

            with self.subTest(path=path, event="push_main"):
                main_outputs, _ = self._run_check(
                    EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha
                )
                self.assertEqual(main_outputs["binary_changed"], "false")
                self.assertEqual(main_outputs["run_android_build"], "true")
                self.assertEqual(main_outputs["run_android_e2e"], "true")
                self.assertEqual(main_outputs["run_android_benchmarks"], "true")
                self.assertEqual(main_outputs["run_android_microbenchmarks"], "false")

        # Mixed daemon + docs + non-Android tooling stays daemon-only on PR.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._commit_change("daemon/src/main.rs", "// daemon\n")
        self._commit_change("docs/architecture.md", "# doc\n")
        self._commit_change("install_deps.sh", "#!/bin/sh\n")
        mixed_pr, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(mixed_pr["run_android_build"], "true")
        self.assertEqual(mixed_pr["run_android_e2e"], "true")
        self.assertEqual(mixed_pr["run_android_benchmarks"], "false")

        # Adding contracts or Android code immediately re-enables Android benchmarks.
        for coupled_path in ("contracts/wire-v1/server_info.json", "android/app/Main.kt"):
            with self.subTest(coupled_path=coupled_path):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change("daemon/src/main.rs", "// daemon\n")
                self._commit_change(coupled_path, "// coupled\n")
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["run_android_build"], "true")
                self.assertEqual(outputs["run_android_e2e"], "true")
                self.assertEqual(outputs["run_android_benchmarks"], "true")

    def test_android_coupled_and_unknown_paths_fail_closed(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        fail_closed_paths = (
            "scripts/build-libghostty-vt.sh",
            "scripts/ensure-debug-keystore.sh",
            "scripts/install-android-sdk.sh",
            "scripts/run-tla-checks.sh",
            "scripts/daemon_build_hash.py",
            "scripts/release_signing.py",
            "specs/tla/TabHistorySyncTrace.tla",
            "specs/tla/TabHistorySyncTrace.cfg",
            "specs/tla/OptimisticSendQueueTrace.tla",
            "specs/tla/OptimisticSendQueueTrace.cfg",
            "infra/tests/test_android_retries.py",
            "infra/tests/test_benchmarks.py",
            "infra/tests/test_emulator_diagnostics.py",
            "infra/tests/test_verify_release_apk.py",
            "infra/runners/android_e2e.py",
            "infra/runners/rust_fuzz.py",
            "infra/policy/change_check.py",
            ".github/actions/setup-anneal/action.yml",
            ".github/workflows/ci.yml",
            "VERSION",
            "contracts/wire-v1/server_info.json",
            "unknown/new_component.txt",
        )
        for path in fail_closed_paths:
            with self.subTest(path=path):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(path, "# changed\n")
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["docs_only"], "false")
                self.assertEqual(outputs["run_android_build"], "true")
                self.assertEqual(outputs["run_android_e2e"], "true")
                self.assertEqual(outputs["run_android_benchmarks"], "true")

    def test_manual_main_dispatch_always_compiles_fresh_daemon_binaries(self) -> None:
        gh_log = self.tmp / "gh-called-dispatch-main"
        _write_executable(
            self.fake_bin / "gh",
            f'#!/usr/bin/env bash\necho "$@" >> "{gh_log}"\nexit 99\n',
        )
        outputs, summary = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main")
        self.assertEqual(
            outputs,
            {
                "binary_changed": "true",
                "run_rust_daemon_build": "true",
                "run_rust_daemon_fuzz": "true",
                "run_rust_daemon_anneal": "true",
                "run_daemon_vm_e2e": "true",
                "run_installer_tests": "true",
                "docs_only": "false",
                "run_android_build": "true",
                "run_android_e2e": "true",
                "run_android_benchmarks": "true",
                "run_android_microbenchmarks": "true",
                "run_tla_verification": "true",
                "run_python_tooling_tests": "true",
                "publish_android_release": "true",
                "reuse_verified_ci": "false",
                "reuse_merge_group_run_id": "",
                "has_reused_baseline_profile": "false",
                "run_debug_apk_package": "false",
                "run_cache_warming": "false",
            },
        )
        self.assertFalse((self.repo / "dist-daemon").exists())
        self.assertFalse(gh_log.exists(), "manual main dispatch must not download binaries from latest")
        self.assertIn("skipped (fresh main release build)", summary)

    def test_push_main_reuses_verified_signed_binaries_and_skips_unchanged_microbenchmarks(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/src/main/java/Main.kt", "fun main() { println(99) }\n")

        outputs, summary = self._run_check(
            EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha
        )
        self.assertEqual(
            outputs,
            {
                "binary_changed": "false",
                "run_rust_daemon_build": "false",
                "run_rust_daemon_fuzz": "false",
                "run_rust_daemon_anneal": "false",
                "run_daemon_vm_e2e": "false",
                "run_installer_tests": "false",
                "docs_only": "false",
                "run_android_build": "true",
                "run_android_e2e": "true",
                "run_android_benchmarks": "true",
                "run_android_microbenchmarks": "false",
                "run_tla_verification": "false",
                "run_python_tooling_tests": "false",
                "publish_android_release": "true",
                "reuse_verified_ci": "false",
                "reuse_merge_group_run_id": "",
                "has_reused_baseline_profile": "false",
                "run_debug_apk_package": "false",
                "run_cache_warming": "false",
            },
        )
        self.assertTrue((self.repo / "dist-daemon" / "agentsterm-daemon-linux-x86_64").is_file())
        self.assertIn(f"Latest release hash: `{EXPECTED_HASH}`", summary)

        # Mismatched release hash on push main still rebuilds daemon and runs all daemon suites.
        self._install_fake_gh(published_hash="b" * 40)
        rebuilt, _ = self._run_check(EVENT_NAME="push", GITHUB_REF="refs/heads/main", PUSH_BEFORE_SHA=self.base_sha)
        self.assertEqual(rebuilt["binary_changed"], "true")
        self.assertEqual(rebuilt["run_rust_daemon_build"], "true")
        self.assertEqual(rebuilt["run_rust_daemon_fuzz"], "true")
        self.assertEqual(rebuilt["run_rust_daemon_anneal"], "true")
        self.assertEqual(rebuilt["run_daemon_vm_e2e"], "true")
        self.assertEqual(rebuilt["run_installer_tests"], "true")
        self.assertEqual(rebuilt["run_android_microbenchmarks"], "false")
        self.assertFalse((self.repo / "dist-daemon").exists())

    def test_non_main_workflow_dispatch_still_reuses_signed_latest_binaries(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        outputs, _ = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/feat/demo")
        self.assertEqual(outputs["binary_changed"], "false")
        self.assertEqual(outputs["run_rust_daemon_build"], "false")
        self.assertEqual(outputs["run_rust_daemon_fuzz"], "false")
        self.assertEqual(outputs["run_rust_daemon_anneal"], "false")
        self.assertEqual(outputs["run_daemon_vm_e2e"], "false")
        self.assertEqual(outputs["run_installer_tests"], "false")
        self.assertEqual(outputs["docs_only"], "false")
        self.assertEqual(outputs["run_android_build"], "true")
        self.assertEqual(outputs["run_android_e2e"], "true")
        self.assertEqual(outputs["run_android_benchmarks"], "true")

    def test_app_only_changes_skip_microbenchmarks_and_core_ui_runs_them_on_pr(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        for rel_path in (
            "android/app/src/main/java/com/appevol/agentsterm/ui/chat/ChatScreen.kt",
            "android/feature/terminal/src/main/java/com/appevol/agentsterm/terminal/PtySessionManager.kt",
            "android/feature/reminders/src/main/java/com/appevol/agentsterm/reminders/ReminderController.kt",
            "android/core/testing/src/main/java/com/appevol/agentsterm/testing/TestIo.kt",
        ):
            with self.subTest(skip_micro=rel_path):
                base = self._git("rev-parse", "HEAD").stdout.strip()
                self._commit_change(rel_path, f"// {rel_path}\n")
                pr_out, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=base)
                self.assertEqual(pr_out["run_android_benchmarks"], "true")
                self.assertEqual(pr_out["run_android_microbenchmarks"], "false")

                mq_out, _ = self._run_check(EVENT_NAME="merge_group", MERGE_GROUP_BASE_SHA=base)
                self.assertEqual(mq_out["run_android_benchmarks"], "true")
                self.assertEqual(mq_out["run_android_microbenchmarks"], "false")

                main_out, _ = self._run_check(
                    EVENT_NAME="push",
                    GITHUB_REF="refs/heads/main",
                    PUSH_BEFORE_SHA=base,
                )
                self.assertEqual(main_out["run_android_microbenchmarks"], "false")

        for rel_path in (
            "android/core/markdown/src/main/java/com/appevol/agentsterm/markdown/MarkdownParser.kt",
            "android/core/data/src/main/java/com/appevol/agentsterm/data/WorkspaceStore.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/ThemeArtworkBenchmarks.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/icons/AppIcons.kt",
            "android/benchmarks/micro/src/androidTest/java/Micro.kt",
            "gradle/libs.versions.toml",
        ):
            with self.subTest(run_micro=rel_path):
                base = self._git("rev-parse", "HEAD").stdout.strip()
                self._commit_change(rel_path, f"// {rel_path}\n")
                pr_out, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=base)
                self.assertEqual(pr_out["run_android_benchmarks"], "true")
                self.assertEqual(pr_out["run_android_microbenchmarks"], "true")

    def test_specific_test_path_triggers_and_force_flag(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        cases = [
            ("contracts/wire-v1/server_info.json", "true", "false", "false", "false"),
            (
                "android/core/data/src/main/java/com/appevol/agentsterm/data/WireModels.kt",
                "true",
                "false",
                "false",
                "false",
            ),
            (
                "android/core/data/src/main/java/com/appevol/agentsterm/data/WireJson.kt",
                "false",
                "false",
                "false",
                "false",
            ),
            ("daemon/tests/integration.rs", "true", "false", "false", "false"),
            ("rust-toolchain.toml", "true", "true", "false", "false"),
            ("infra/release/build_daemon.py", "true", "false", "false", "false"),
            (".github/actions/setup-rust/action.yml", "true", "true", "false", "false"),
            (".github/actions/setup-anneal/action.yml", "false", "true", "false", "false"),
            (".github/workflows/_daemon.yml", "true", "true", "false", "false"),
            ("specs/anneal/security_checks/Spec.lean", "false", "true", "false", "false"),
            ("scripts/run-anneal-checks.sh", "false", "true", "false", "false"),
            ("daemon/fuzz/corpus/protocol_wire/seed.json", "true", "false", "false", "false"),
            (".github/actions/setup-rust-fuzz/action.yml", "true", "false", "false", "false"),
            ("infra/runners/rust_fuzz.py", "true", "true", "true", "true"),
            ("e2e/docker-vm/test_e2e.py", "false", "false", "true", "false"),
            ("scripts/daemon_build_hash.py", "false", "false", "true", "false"),
            ("scripts/release_signing.py", "false", "false", "true", "true"),
            ("infra/retry.py", "true", "true", "true", "true"),
            ("infra/cli.py", "true", "true", "true", "true"),
            ("infra/github.py", "true", "true", "true", "true"),
            ("infra/runners/native_retries.py", "true", "true", "true", "true"),
            ("infra/reporting/ci_report.py", "true", "true", "true", "true"),
            ("infra/policy/change_check.py", "true", "true", "true", "true"),
            ("infra/release/cleanup.py", "false", "false", "false", "false"),
            ("daemon/installer/install.sh", "false", "false", "false", "true"),
            ("daemon/installer/test_install.py", "false", "false", "false", "true"),
        ]
        for path, exp_rust, exp_anneal, exp_vm, exp_inst in cases:
            with self.subTest(path=path):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(path, "# changed\n")
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["binary_changed"], "false")
                self.assertEqual(outputs["run_rust_daemon_build"], exp_rust)
                self.assertEqual(outputs["run_rust_daemon_fuzz"], exp_rust)
                self.assertEqual(outputs["run_rust_daemon_anneal"], exp_anneal)
                self.assertEqual(outputs["run_daemon_vm_e2e"], exp_vm)
                self.assertEqual(outputs["run_installer_tests"], exp_inst)

        self._git("reset", "--hard", "-q", self.base_sha)
        outputs, _ = self._run_check(EVENT_NAME="workflow_dispatch", FORCE_DAEMON_TESTS="true")
        self.assertEqual(outputs["binary_changed"], "false")
        self.assertEqual(outputs["run_rust_daemon_build"], "true")
        self.assertEqual(outputs["run_rust_daemon_fuzz"], "true")
        self.assertEqual(outputs["run_rust_daemon_anneal"], "true")
        self.assertEqual(outputs["run_daemon_vm_e2e"], "true")
        self.assertEqual(outputs["run_installer_tests"], "true")

    def test_main_cli_entrypoint_and_missing_env(self) -> None:
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, {"GITHUB_REPOSITORY": "", "GITHUB_OUTPUT": ""}, clear=True), redirect_stderr(
            stderr
        ):
            rc = change_check.main([])
        self.assertEqual(rc, 1)
        self.assertIn("GITHUB_REPOSITORY is required", stderr.getvalue())

        self._install_fake_gh(published_hash=EXPECTED_HASH)
        output_file = self.tmp / "cli_out.txt"
        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "GITHUB_REPOSITORY": "AppEvol/agents-term",
            "GITHUB_OUTPUT": str(output_file),
            "DAEMON_BUILD_HASH_SCRIPT": str(self.hash_script),
            "RELEASE_SIGNING_SCRIPT": str(REPO_ROOT / "scripts" / "release_signing.py"),
            "RELEASE_SIGNING_PUBKEY_FILE": str(self.signing_pub_path),
            "EVENT_NAME": "pull_request",
            "PR_BASE_SHA": self.base_sha,
        }
        old_cwd = Path.cwd()
        try:
            os.chdir(self.repo)
            with mock.patch.dict(os.environ, env, clear=True), redirect_stdout(io.StringIO()):
                rc = change_check.main([])
        finally:
            os.chdir(old_cwd)
        self.assertEqual(rc, 0)
        self.assertEqual(_parse_kv_file(output_file)["binary_changed"], "false")

    def test_build_hash_uses_plain_utf8_relative_path_order(self) -> None:
        hash_script = REPO_ROOT / "scripts" / "daemon_build_hash.py"
        fixture_root = self.tmp / "utf8-order-fixture"
        daemon_dir = fixture_root / "daemon"
        (daemon_dir / "src" / "a").mkdir(parents=True)

        # In plain UTF-8 byte order, "src/a-b.rs" ('-' = 0x2D) sorts BEFORE "src/a/c.rs" ('/' = 0x2F),
        # unlike Rust's Path::Component::Ord where component "a" sorts before "a-b.rs".
        inputs_manifest = "../VERSION\nCargo.toml\n"
        rel_contents = {
            "../VERSION": "0.4\n",
            "Cargo.toml": '[package]\nname = "agentsterm-daemon"\n',
            "build-hash-inputs.txt": inputs_manifest,
            "src/a-b.rs": "// hyphen\n",
            "src/a/c.rs": "// nested\n",
        }
        for rel, content in rel_contents.items():
            path = (daemon_dir / rel).resolve()
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8")

        proc = subprocess.run(
            ["python3", str(hash_script), str(daemon_dir)],
            check=True,
            capture_output=True,
            text=True,
        )
        hasher = hashlib.sha256()
        for rel in sorted(rel_contents.keys(), key=lambda s: s.encode("utf-8")):
            hasher.update(rel.encode("utf-8"))
            hasher.update(b"\0")
            hasher.update(rel_contents[rel].encode("utf-8"))
            hasher.update(b"\0")
        self.assertEqual(proc.stdout.strip(), hasher.hexdigest()[:40])

    def test_tla_and_python_tooling_path_gating(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        cases = (
            ("specs/tla/TabHistorySync.tla", "true", "false"),
            ("specs/anneal/pty_ring_math/Proof.lean", "false", "false"),
            ("scripts/run-tla-checks.sh", "true", "true"),
            ("scripts/static-checks.sh", "false", "true"),
            (".github/workflows/_verification-and-tooling.yml", "true", "true"),
            (".github/workflows/batch_submit_queue.yml", "false", "true"),
            ("infra/policy/ci_gate.py", "true", "true"),
            ("infra/runners/android_e2e.py", "false", "true"),
            ("artifact-viewer/index.html", "false", "true"),
            ("pyproject.toml", "false", "true"),
            ("install_deps.sh", "false", "true"),
            ("config/allure/allurerc.json", "false", "true"),
            ("config/dependency-rules.json", "false", "true"),
            ("VERSION", "false", "true"),
            ("gradle/wrapper/gradle-wrapper.properties", "false", "true"),
            ("e2e/docker-vm/Dockerfile", "false", "true"),
            ("e2e/release-apk/test_release_apk_e2e.py", "false", "true"),
            ("daemon/installer/install.sh", "false", "true"),
            ("daemon/src/release_signing.pub", "false", "true"),
            ("daemon/build-hash-inputs.txt", "false", "true"),
            ("android/app/build.gradle.kts", "false", "true"),
            ("android/app/src/androidTest/java/com/appevol/agentsterm/RealVmDockerE2ETest.kt", "false", "true"),
            ("android/benchmarks/macro/src/main/java/Bench.kt", "false", "true"),
            ("android/benchmarks/micro/src/androidTest/java/Micro.kt", "false", "true"),
            ("unknown/foo.txt", "false", "true"),
            ("root_tool.py", "false", "true"),
            ("android/app/src/main/java/Main.kt", "false", "false"),
            ("android/core/data/src/main/java/Data.kt", "false", "false"),
            ("android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/FeverMuseumHero.kt", "false", "false"),
            ("android/app/src/test/snapshots/chrome/connect__fever_museum.png", "false", "false"),
            ("daemon/src/main.rs", "false", "false"),
            ("daemon/tests/integration.rs", "false", "false"),
            ("contracts/wire-v1/server_info.json", "false", "false"),
            ("rust-toolchain.toml", "false", "false"),
            ("docs/architecture.md", "false", "false"),
            ("docs/live-debugging.md", "false", "false"),
            ("expected_golden_themes/paris/01_connect.jpg", "false", "false"),
        )
        for path, exp_tla, exp_py in cases:
            with self.subTest(path=path):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(path, "# changed\n")
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["run_tla_verification"], exp_tla)
                self.assertEqual(outputs["run_python_tooling_tests"], exp_py)

        # Mixed Kotlin + tooling path runs Python tooling tests.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._commit_change("android/app/src/main/java/Main.kt", "// kt\n")
        self._commit_change("scripts/static-checks.sh", "# sh\n")
        mixed_out, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
        self.assertEqual(mixed_out["run_python_tooling_tests"], "true")

        # Non-diff-routable events (workflow_dispatch, schedule, empty diff) and force flag fail closed.
        self._git("reset", "--hard", "-q", self.base_sha)
        dispatch_out, _ = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/feat/demo")
        self.assertEqual(dispatch_out["run_tla_verification"], "true")
        self.assertEqual(dispatch_out["run_python_tooling_tests"], "true")

        schedule_out, _ = self._run_check(EVENT_NAME="schedule", GITHUB_REF="refs/heads/main")
        self.assertEqual(schedule_out["run_python_tooling_tests"], "true")

        empty_out, _ = self._run_check(
            EVENT_NAME="push",
            GITHUB_REF="refs/heads/main",
            PUSH_BEFORE_SHA=change_check.ZERO_SHA,
        )
        self.assertEqual(empty_out["run_python_tooling_tests"], "true")

        forced_out, _ = self._run_check(
            EVENT_NAME="pull_request",
            PR_BASE_SHA=self.base_sha,
            FORCE_DAEMON_TESTS="true",
        )
        self.assertEqual(forced_out["run_tla_verification"], "true")
        self.assertEqual(forced_out["run_python_tooling_tests"], "true")

    def test_theme_only_fast_path_and_fail_closed_boundaries(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        theme_paths = (
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/FeverMuseumHero.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/Theme.kt",
            "android/core/ui/src/test/java/com/appevol/agentsterm/ui/theme/AppThemeTest.kt",
            "android/app/src/test/java/com/appevol/agentsterm/ui/theme/ChromeGoldenTest.kt",
            "android/app/src/test/snapshots/chrome/connect__fever_museum.png",
            "android/app/src/test/java/com/appevol/agentsterm/ui/AccessibilityAuditTest.kt",
        )
        for path in theme_paths:
            self._git("reset", "--hard", "-q", self.base_sha)
            self._commit_change(path, "// theme tweak\n")
            for event_label, extra_env in (
                ("pull_request", {"EVENT_NAME": "pull_request", "PR_BASE_SHA": self.base_sha}),
                ("merge_group", {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": self.base_sha}),
            ):
                with self.subTest(path=path, event=event_label):
                    out, _ = self._run_check(**extra_env)
                    self.assertEqual(out["docs_only"], "false")
                    self.assertEqual(out["binary_changed"], "false")
                    self.assertEqual(out["run_android_build"], "true")
                    self.assertEqual(out["run_android_e2e"], "false")
                    self.assertEqual(out["run_android_benchmarks"], "false")
                    self.assertEqual(out["run_android_microbenchmarks"], "false")
                    self.assertEqual(out["run_python_tooling_tests"], "false")
                    self.assertEqual(out["run_tla_verification"], "false")
                    self.assertEqual(out["run_rust_daemon_build"], "false")
                    self.assertEqual(out["publish_android_release"], "true")

        # Multi-file theme PR with feature log doc stays on the theme-only fast path.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._commit_change(
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/HalftoneJellyfish.kt",
            "// jellyfish\n",
        )
        self._commit_change(
            "android/app/src/test/snapshots/chrome/drawer_whitespace__halftone_jellyfish_dark.png",
            "png\n",
        )
        self._commit_change("docs/features_logs/2026-12-21/2026-12-24-jellyfish.md", "- tweak\n")
        mixed_theme, _ = self._run_check(EVENT_NAME="merge_group", MERGE_GROUP_BASE_SHA=self.base_sha)
        self.assertEqual(mixed_theme["run_android_build"], "true")
        self.assertEqual(mixed_theme["run_android_e2e"], "false")
        self.assertEqual(mixed_theme["run_android_benchmarks"], "false")
        self.assertEqual(mixed_theme["run_python_tooling_tests"], "false")

        # Non-theme paths mixed with a theme file must fail closed and run E2E + benchmarks.
        non_theme_paths = (
            "android/app/src/main/java/com/appevol/agentsterm/MainActivity.kt",
            "android/app/src/main/AndroidManifest.xml",
            "android/app/src/main/res/values/strings.xml",
            "android/app/proguard-rules.pro",
            "android/core/data/src/main/java/com/appevol/agentsterm/data/WorkspaceStore.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/ThemeArtworkBenchmarks.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/icons/AppIcons.kt",
            "android/core/ui/src/main/res/values/strings.xml",
            "android/core/ui/build.gradle.kts",
            "build.gradle.kts",
            "daemon/src/main.rs",
            "contracts/wire-v1/server_info.json",
            "docs/live-debugging.md",
            "android/app/src/test/snapshots/chat/agent_tab_inline_images__daylight.png",
        )
        for non_theme in non_theme_paths:
            with self.subTest(non_theme=non_theme):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(
                    "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/VacationHero.kt",
                    "// theme\n",
                )
                self._commit_change(non_theme, "// not theme-only\n")
                out, _ = self._run_check(EVENT_NAME="merge_group", MERGE_GROUP_BASE_SHA=self.base_sha)
                self.assertEqual(out["run_android_build"], "true")
                self.assertEqual(out["run_android_e2e"], "true")
                self.assertEqual(out["run_android_benchmarks"], "true")

        # When daemon binary changed or force/dispatch/schedule runs, theme_only fails closed.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._commit_change(
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/VacationHero.kt",
            "// theme\n",
        )
        self._install_fake_gh(fail_download=True)
        bin_changed_out, _ = self._run_check(EVENT_NAME="merge_group", MERGE_GROUP_BASE_SHA=self.base_sha)
        self.assertEqual(bin_changed_out["binary_changed"], "true")
        self.assertEqual(bin_changed_out["run_android_build"], "true")
        self.assertEqual(bin_changed_out["run_android_e2e"], "true")
        self.assertEqual(bin_changed_out["run_android_benchmarks"], "true")

        self._install_fake_gh(published_hash=EXPECTED_HASH)
        forced_out, _ = self._run_check(
            EVENT_NAME="merge_group",
            MERGE_GROUP_BASE_SHA=self.base_sha,
            FORCE_DAEMON_TESTS="true",
        )
        self.assertEqual(forced_out["run_android_e2e"], "true")
        self.assertEqual(forced_out["run_android_benchmarks"], "true")

        dispatch_out, _ = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/main")
        self.assertEqual(dispatch_out["run_android_e2e"], "true")
        self.assertEqual(dispatch_out["run_android_benchmarks"], "true")

        schedule_out, _ = self._run_check(EVENT_NAME="schedule", GITHUB_REF="refs/heads/main")
        self.assertEqual(schedule_out["run_android_e2e"], "true")
        self.assertEqual(schedule_out["run_android_benchmarks"], "true")

    def test_theme_only_merge_group_reuse_on_main_push(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change(
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/FeverMuseumHero.kt",
            "// fever museum\n",
        )
        self._commit_change("android/app/src/test/snapshots/chrome/connect__fever_museum.png", "png\n")
        theme_sha = self._git("rev-parse", "HEAD").stdout.strip()

        # Without a matching merge_group run, push-to-main falls back to full Android verification
        # (including Baseline Profile generation so _release.yml never lacks a profile artifact).
        fallback_out, _ = self._run_check_with_hooks(
            api_fetch=lambda _endpoint: None,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(fallback_out["reuse_verified_ci"], "false")
        self.assertEqual(fallback_out["run_android_build"], "true")
        self.assertEqual(fallback_out["run_android_e2e"], "true")
        self.assertEqual(fallback_out["run_android_benchmarks"], "true")
        self.assertEqual(fallback_out["run_android_microbenchmarks"], "true")
        self.assertEqual(fallback_out["run_python_tooling_tests"], "false")
        self.assertEqual(fallback_out["publish_android_release"], "true")

        # With a green theme-only merge_group run (E2E, benchmarks, verification, and daemon skipped;
        # daemon-binaries + allure-results-android-unit uploaded), main reuses it cleanly.
        def fake_api_theme_ok(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 505,
                                "event": "merge_group",
                                "head_sha": theme_sha,
                                "head_branch": "gh-readonly-queue/main/pr-593",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/505/jobs" in endpoint:
                jobs = [
                    {"id": 1, "name": change_check.CI_GATE_JOB_NAME, "status": "completed", "conclusion": "success"},
                    *[
                        {"id": idx, "name": name, "status": "completed", "conclusion": "success"}
                        for idx, name in enumerate(change_check.ANDROID_BUILD_JOB_NAMES, start=2)
                    ],
                    *[
                        {"id": idx, "name": name, "status": "completed", "conclusion": "skipped"}
                        for idx, name in enumerate(change_check.ANDROID_E2E_JOB_NAMES, start=10)
                    ],
                    {
                        "id": 20,
                        "name": change_check.PYTHON_TOOLING_TESTS_JOB_NAME,
                        "status": "completed",
                        "conclusion": "skipped",
                    },
                    {
                        "id": 21,
                        "name": change_check.BASELINE_PROFILE_MERGE_JOB_NAME,
                        "status": "completed",
                        "conclusion": "skipped",
                    },
                ]
                return json.dumps({"total_count": len(jobs), "jobs": jobs})
            if "/actions/runs/505/artifacts" in endpoint:
                return json.dumps(
                    {
                        "total_count": 2,
                        "artifacts": [
                            {"id": 1, "name": "daemon-binaries", "expired": False},
                            {"id": 2, "name": "allure-results-android-unit", "expired": False},
                        ],
                    }
                )
            return None

        reused_out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_theme_ok,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(reused_out["reuse_verified_ci"], "true")
        self.assertEqual(reused_out["reuse_merge_group_run_id"], "505")
        self.assertEqual(reused_out["has_reused_baseline_profile"], "false")
        self.assertEqual(reused_out["publish_android_release"], "true")
        self.assertEqual(reused_out["run_debug_apk_package"], "true")
        self.assertEqual(reused_out["run_android_build"], "false")
        self.assertEqual(reused_out["run_android_e2e"], "false")
        self.assertEqual(reused_out["run_android_benchmarks"], "false")
        self.assertEqual(reused_out["run_python_tooling_tests"], "false")

        # If merge_group skipped an Android build job (e.g. Android Lint), reuse must reject it.
        def fake_api_theme_missing_lint(endpoint: str) -> Optional[str]:
            if "/actions/runs/505/jobs" in endpoint:
                jobs = [
                    {"id": 1, "name": change_check.CI_GATE_JOB_NAME, "status": "completed", "conclusion": "success"},
                    {
                        "id": 2,
                        "name": change_check.ANDROID_BUILD_JOB_NAMES[0],
                        "status": "completed",
                        "conclusion": "success",
                    },
                    {
                        "id": 3,
                        "name": change_check.ANDROID_BUILD_JOB_NAMES[1],
                        "status": "completed",
                        "conclusion": "skipped",
                    },
                    {
                        "id": 4,
                        "name": change_check.ANDROID_BUILD_JOB_NAMES[2],
                        "status": "completed",
                        "conclusion": "success",
                    },
                ]
                return json.dumps({"total_count": len(jobs), "jobs": jobs})
            return fake_api_theme_ok(endpoint)

        rejected_out, rejected_summary = self._run_check_with_hooks(
            api_fetch=fake_api_theme_missing_lint,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(rejected_out["reuse_verified_ci"], "false")
        self.assertEqual(rejected_out["run_android_build"], "true")
        self.assertIn(f"{change_check.ANDROID_BUILD_JOB_NAMES[1]} (skipped)", rejected_summary)

        # If daemon binary hash changed on main push, theme_only must still require E2E.
        self._install_fake_gh(published_hash="b" * 40)
        binary_changed_out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_theme_ok,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(binary_changed_out["binary_changed"], "true")
        self.assertEqual(binary_changed_out["reuse_verified_ci"], "false")
        self.assertEqual(binary_changed_out["run_android_e2e"], "true")

        # Verify ci-gate accepts the exact theme-only merge_group outcome shape.
        theme_gate_env = {
            **ALL_GREEN_GATE_ENV,
            "BINARY_CHANGED": "false",
            "VERIFICATION_AND_TOOLING": "skipped",
            "RUST_DAEMON_BUILD": "skipped",
            "RUST_DAEMON_MUSL_BUILD": "skipped",
            "RUST_DAEMON_CHECKS": "skipped",
            "RUST_DAEMON_VM_E2E": "skipped",
            "ANDROID_E2E_BUILD": "skipped",
            "ANDROID_E2E": "skipped",
            "ANDROID_E2E_REAL_VM": "skipped",
            "RELEASE_APK_E2E_BUILD": "skipped",
            "RELEASE_APK_E2E": "skipped",
            "ANDROID_BENCHMARKS": "skipped",
            "RUN_ANDROID_BUILD": "true",
            "RUN_ANDROID_E2E": "false",
            "RUN_ANDROID_BENCHMARKS": "false",
            "RUN_RUST_DAEMON_BUILD": "false",
            "RUN_RUST_DAEMON_FUZZ": "false",
            "RUN_RUST_DAEMON_ANNEAL": "false",
            "RUN_DAEMON_VM_E2E": "false",
            "RUN_INSTALLER_TESTS": "false",
            "RUN_TLA_VERIFICATION": "false",
            "RUN_PYTHON_TOOLING_TESTS": "false",
        }
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, theme_gate_env, clear=True), redirect_stderr(stderr):
            self.assertEqual(ci_gate.main([]), 0, msg=stderr.getvalue())

        # Verify batch_submit_queue.yml still uploads daemon-binaries when run_android_build == 'true'.
        batch_yml = (REPO_ROOT / ".github" / "workflows" / "batch_submit_queue.yml").read_text(encoding="utf-8")
        self.assertIn("steps.detect.outputs.run_android_build == 'true'", batch_yml)

        # Verify main_release.yml restores the main-cached Baseline Profile when source_run_id is
        # reused without a benchmark-generated baseline-profile artifact.
        release_reusable = (REPO_ROOT / ".github" / "workflows" / "_release.yml").read_text(encoding="utf-8")
        self.assertIn("inputs.source_run_id != '' && !inputs.has_reused_baseline_profile", release_reusable)

    def _all_success_merge_group_jobs(self, *, omit: Tuple[str, ...] = ()) -> List[Dict[str, object]]:
        names = [
            change_check.CI_GATE_JOB_NAME,
            change_check.RUST_DAEMON_BUILD_JOB_NAME,
            change_check.RUST_DAEMON_MUSL_JOB_NAME,
            change_check.RUST_DAEMON_FUZZ_JOB_NAME,
            change_check.RUST_DAEMON_ANNEAL_JOB_NAME,
            change_check.INSTALLER_TESTS_JOB_NAME,
            *change_check.DAEMON_VM_E2E_JOB_NAMES,
            *change_check.ANDROID_BUILD_JOB_NAMES,
            *change_check.ANDROID_E2E_JOB_NAMES,
            change_check.TLA_VERIFICATION_JOB_NAME,
            change_check.PYTHON_TOOLING_TESTS_JOB_NAME,
            "CI Timing Report (where the time went)",
        ]
        jobs: List[Dict[str, object]] = []
        for idx, name in enumerate(names, start=1):
            if name in omit:
                continue
            status = "in_progress" if name == "CI Timing Report (where the time went)" else "completed"
            conclusion = None if status != "completed" else "success"
            jobs.append({"id": idx, "name": name, "status": status, "conclusion": conclusion})
        return jobs

    def test_merge_group_reuse_succeeds_with_and_without_baseline_profile(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(42) }\n")
        head_sha = self._git("rev-parse", "HEAD").stdout.strip()

        for has_bp in (True, False):
            with self.subTest(has_baseline_profile=has_bp):
                artifacts = [
                    {"id": 1, "name": "daemon-binaries", "expired": False},
                    {"id": 2, "name": "allure-results-android-unit", "expired": False},
                ]
                if has_bp:
                    artifacts.append({"id": 3, "name": "baseline-profile", "expired": False})
                else:
                    artifacts.append({"id": 3, "name": "baseline-profile", "expired": True})

                def fake_api(endpoint: str, artifacts_list=artifacts) -> Optional[str]:
                    if "workflows/batch_submit_queue.yml/runs" in endpoint:
                        return json.dumps(
                            {
                                "workflow_runs": [
                                    {
                                        "id": 9001,
                                        "event": "merge_group",
                                        "head_sha": head_sha,
                                        "head_branch": "gh-readonly-queue/main/pr-540-abc123",
                                        "created_at": "2026-12-20T01:00:00Z",
                                        "conclusion": "success",
                                    }
                                ]
                            }
                        )
                    if "/actions/runs/9001/jobs" in endpoint:
                        return json.dumps({"total_count": 20, "jobs": self._all_success_merge_group_jobs()})
                    if "/actions/runs/9001/artifacts" in endpoint:
                        return json.dumps({"total_count": len(artifacts_list), "artifacts": artifacts_list})
                    return None

                outputs, summary = self._run_check_with_hooks(
                    api_fetch=fake_api,
                    extra_env={
                        "EVENT_NAME": "push",
                        "GITHUB_REF": "refs/heads/main",
                        "PUSH_BEFORE_SHA": self.base_sha,
                    },
                )
                self.assertEqual(
                    outputs,
                    {
                        "binary_changed": "false",
                        "run_rust_daemon_build": "false",
                        "run_rust_daemon_fuzz": "false",
                        "run_rust_daemon_anneal": "false",
                        "run_daemon_vm_e2e": "false",
                        "run_installer_tests": "false",
                        "docs_only": "false",
                        "run_android_build": "false",
                        "run_android_e2e": "false",
                        "run_android_benchmarks": "false",
                        "run_android_microbenchmarks": "false",
                        "run_tla_verification": "false",
                        "run_python_tooling_tests": "false",
                        "publish_android_release": "true",
                        "reuse_verified_ci": "true",
                        "reuse_merge_group_run_id": "9001",
                        "has_reused_baseline_profile": "true" if has_bp else "false",
                        "run_debug_apk_package": "true",
                        "run_cache_warming": "false",
                    },
                )
                self.assertFalse((self.repo / "dist-daemon").exists())
                self.assertIn("Reuse verified merge_group CI: `true`", summary)
                self.assertIn("Reused merge_group run ID: `9001`", summary)

    def test_merge_group_reuse_polls_pending_gate_and_aborts_immediately_on_failure(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(7) }\n")
        head_sha = self._git("rev-parse", "HEAD").stdout.strip()

        now = [0.0]
        sleeps: List[float] = []
        job_calls = [0]

        def sleep_fn(seconds: float) -> None:
            sleeps.append(seconds)
            now[0] += seconds

        def fake_api_pending_then_ok(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 1234,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-1",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": None,
                            }
                        ]
                    }
                )
            if "/actions/runs/1234/jobs" in endpoint:
                job_calls[0] += 1
                jobs = self._all_success_merge_group_jobs()
                if job_calls[0] == 1:
                    jobs[0] = {
                        "id": 1,
                        "name": change_check.CI_GATE_JOB_NAME,
                        "status": "in_progress",
                        "conclusion": None,
                    }
                return json.dumps({"total_count": len(jobs), "jobs": jobs})
            if "/actions/runs/1234/artifacts" in endpoint:
                return json.dumps(
                    {
                        "total_count": 2,
                        "artifacts": [
                            {"id": 1, "name": "daemon-binaries", "expired": False},
                            {"id": 2, "name": "allure-results-scripts", "expired": False},
                        ],
                    }
                )
            return None

        outputs, _ = self._run_check_with_hooks(
            api_fetch=fake_api_pending_then_ok,
            sleep_fn=sleep_fn,
            monotonic_fn=lambda: now[0],
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
                "MERGE_GROUP_POLL_MAX_SECONDS": "30",
                "MERGE_GROUP_POLL_INTERVAL_SECONDS": "5",
            },
        )
        self.assertEqual(outputs["reuse_verified_ci"], "true")
        self.assertEqual(outputs["reuse_merge_group_run_id"], "1234")
        self.assertEqual(sleeps, [5.0])

        # Immediate abort when ci-gate fails (no sleeping).
        fail_sleeps: List[float] = []

        def fake_api_gate_failed(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 5678,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-2",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": None,
                            }
                        ]
                    }
                )
            if "/actions/runs/5678/jobs" in endpoint:
                jobs = self._all_success_merge_group_jobs()
                jobs[0] = {
                    "id": 1,
                    "name": change_check.CI_GATE_JOB_NAME,
                    "status": "completed",
                    "conclusion": "failure",
                }
                return json.dumps({"total_count": len(jobs), "jobs": jobs})
            return None

        failed_out, failed_summary = self._run_check_with_hooks(
            api_fetch=fake_api_gate_failed,
            sleep_fn=fail_sleeps.append,
            monotonic_fn=lambda: 0.0,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(failed_out["reuse_verified_ci"], "false")
        self.assertEqual(failed_out["run_android_build"], "true")
        self.assertEqual(fail_sleeps, [])
        self.assertIn("concluded with 'failure'", failed_summary)

    def test_merge_group_reuse_waits_for_artifact_lag_and_fails_closed_on_timeout(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(8) }\n")
        head_sha = self._git("rev-parse", "HEAD").stdout.strip()

        now = [0.0]
        sleeps: List[float] = []
        artifact_calls = [0]

        def sleep_fn(seconds: float) -> None:
            sleeps.append(seconds)
            now[0] += seconds

        def fake_api_lag(endpoint: str) -> Optional[str]:
            if "workflows/ci.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 777,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-lag",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/777/jobs" in endpoint:
                return json.dumps({"total_count": 20, "jobs": self._all_success_merge_group_jobs()})
            if "/actions/runs/777/artifacts" in endpoint:
                artifact_calls[0] += 1
                if artifact_calls[0] == 1:
                    items = [{"id": 1, "name": "allure-results-unit", "expired": False}]
                elif artifact_calls[0] == 2:
                    items = [{"id": 1, "name": "daemon-binaries", "expired": False}]
                else:
                    items = [
                        {"id": 1, "name": "daemon-binaries", "expired": False},
                        {"id": 2, "name": "allure-results-unit", "expired": False},
                    ]
                return json.dumps({"total_count": len(items), "artifacts": items})
            return None

        ok_out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_lag,
            sleep_fn=sleep_fn,
            monotonic_fn=lambda: now[0],
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
                "MERGE_GROUP_POLL_MAX_SECONDS": "20",
                "MERGE_GROUP_POLL_INTERVAL_SECONDS": "4",
            },
        )
        self.assertEqual(ok_out["reuse_verified_ci"], "true")
        self.assertEqual(ok_out["reuse_merge_group_run_id"], "777")
        self.assertEqual(sleeps, [4.0, 4.0])

        # Timeout while artifacts remain missing/expired must fail closed.
        timeout_now = [0.0]
        timeout_sleeps: List[float] = []

        def timeout_sleep(seconds: float) -> None:
            timeout_sleeps.append(seconds)
            timeout_now[0] += seconds

        def fake_api_missing_artifacts(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 778,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-timeout",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/778/jobs" in endpoint:
                return json.dumps({"total_count": 20, "jobs": self._all_success_merge_group_jobs()})
            if "/actions/runs/778/artifacts" in endpoint:
                return json.dumps(
                    {
                        "total_count": 2,
                        "artifacts": [
                            {"id": 1, "name": "daemon-binaries", "expired": True},
                            {"id": 2, "name": "allure-results-unit", "expired": False},
                        ],
                    }
                )
            return None

        timeout_out, timeout_summary = self._run_check_with_hooks(
            api_fetch=fake_api_missing_artifacts,
            sleep_fn=timeout_sleep,
            monotonic_fn=lambda: timeout_now[0],
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
                "MERGE_GROUP_POLL_MAX_SECONDS": "10",
                "MERGE_GROUP_POLL_INTERVAL_SECONDS": "4",
            },
        )
        self.assertEqual(timeout_out["reuse_verified_ci"], "false")
        self.assertEqual(timeout_out["run_android_build"], "true")
        self.assertEqual(timeout_out["run_debug_apk_package"], "false")
        self.assertEqual(timeout_sleeps, [4.0, 4.0, 2.0])
        self.assertIn("waiting for unexpired artifacts: daemon-binaries", timeout_summary)

    def test_merge_group_reuse_validates_candidate_runs_and_events(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(9) }\n")
        head_sha = self._git("rev-parse", "HEAD").stdout.strip()

        def fake_api_invalid_candidates(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 100,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "main",
                                "created_at": "2026-12-20T01:05:00Z",
                                "conclusion": "success",
                            },
                            {
                                "id": 101,
                                "event": "merge_group",
                                "head_sha": "f" * 40,
                                "head_branch": "gh-readonly-queue/main/pr-wrong-sha",
                                "created_at": "2026-12-20T01:05:00Z",
                                "conclusion": "success",
                            },
                            {
                                "id": 102,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-failed",
                                "created_at": "2026-12-20T01:06:00Z",
                                "conclusion": "cancelled",
                            },
                        ]
                    }
                )
            return None

        rejected_out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_invalid_candidates,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(rejected_out["reuse_verified_ci"], "false")

        # Picks newest valid run across configured MERGE_GROUP_WORKFLOWS.
        def fake_api_newest(endpoint: str) -> Optional[str]:
            if "workflows/first.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 200,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-older",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "workflows/second.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 201,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-newer",
                                "created_at": "2026-12-20T02:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/201/jobs" in endpoint:
                return json.dumps({"total_count": 20, "jobs": self._all_success_merge_group_jobs()})
            if "/actions/runs/201/artifacts" in endpoint:
                return json.dumps(
                    {
                        "total_count": 2,
                        "artifacts": [
                            {"id": 1, "name": "daemon-binaries", "expired": False},
                            {"id": 2, "name": "allure-results-android-unit", "expired": False},
                        ],
                    }
                )
            return None

        newest_out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_newest,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
                "MERGE_GROUP_WORKFLOWS": "first.yml, second.yml",
            },
        )
        self.assertEqual(newest_out["reuse_verified_ci"], "true")
        self.assertEqual(newest_out["reuse_merge_group_run_id"], "201")

        # Non-push-main events never call api_fetch.
        api_called = []

        def forbid_api(endpoint: str) -> Optional[str]:
            api_called.append(endpoint)
            return None

        for label, extra in (
            ("pull_request", {"EVENT_NAME": "pull_request", "PR_BASE_SHA": self.base_sha}),
            ("merge_group", {"EVENT_NAME": "merge_group", "MERGE_GROUP_BASE_SHA": self.base_sha}),
            ("workflow_dispatch", {"EVENT_NAME": "workflow_dispatch", "GITHUB_REF": "refs/heads/main"}),
            ("schedule", {"EVENT_NAME": "schedule", "GITHUB_REF": "refs/heads/main"}),
            (
                "push_feature",
                {"EVENT_NAME": "push", "GITHUB_REF": "refs/heads/feat/x", "PUSH_BEFORE_SHA": self.base_sha},
            ),
            (
                "push_empty_diff",
                {"EVENT_NAME": "push", "GITHUB_REF": "refs/heads/main", "PUSH_BEFORE_SHA": change_check.ZERO_SHA},
            ),
        ):
            with self.subTest(event=label):
                out, _ = self._run_check_with_hooks(api_fetch=forbid_api, extra_env=extra)
                self.assertEqual(out["reuse_verified_ci"], "false")
        self.assertEqual(api_called, [])

    def test_schedule_event_forces_fresh_daemon_and_full_verification(self) -> None:
        self.assertTrue(change_check.requires_fresh_daemon_build("schedule", "refs/heads/main"))
        self.assertFalse(change_check.requires_fresh_daemon_build("schedule", "refs/heads/feat/x"))

        gh_log = self.tmp / "gh-called-schedule"
        _write_executable(
            self.fake_bin / "gh",
            f'#!/usr/bin/env bash\necho "$@" >> "{gh_log}"\nexit 99\n',
        )
        outputs, summary = self._run_check(EVENT_NAME="schedule", GITHUB_REF="refs/heads/main")
        self.assertEqual(outputs["binary_changed"], "true")
        self.assertEqual(outputs["run_rust_daemon_build"], "true")
        self.assertEqual(outputs["run_rust_daemon_fuzz"], "true")
        self.assertEqual(outputs["run_rust_daemon_anneal"], "true")
        self.assertEqual(outputs["run_daemon_vm_e2e"], "true")
        self.assertEqual(outputs["run_installer_tests"], "true")
        self.assertEqual(outputs["run_android_build"], "true")
        self.assertEqual(outputs["run_android_e2e"], "true")
        self.assertEqual(outputs["run_android_benchmarks"], "true")
        self.assertEqual(outputs["run_android_microbenchmarks"], "true")
        self.assertEqual(outputs["run_tla_verification"], "true")
        self.assertEqual(outputs["run_python_tooling_tests"], "true")
        self.assertEqual(outputs["publish_android_release"], "true")
        self.assertEqual(outputs["reuse_verified_ci"], "false")
        self.assertFalse(gh_log.exists())
        self.assertIn("skipped (scheduled main build)", summary)

    def test_merge_group_reuse_rejects_skipped_required_jobs_and_allows_daemon_only(self) -> None:
        # Case 1: Daemon binary changed, Rust VM Daemon Static Musl Build was skipped -> fail closed.
        self._install_fake_gh(published_hash="b" * 40)
        self._commit_change("daemon/src/main.rs", "// daemon change\n")
        daemon_sha = self._git("rev-parse", "HEAD").stdout.strip()

        for skipped_job in (change_check.RUST_DAEMON_MUSL_JOB_NAME, change_check.ANDROID_BUILD_JOB_NAMES[0]):
            with self.subTest(skipped_job=skipped_job):
                sleeps: List[float] = []

                def fake_api_skipped(endpoint: str, target=skipped_job) -> Optional[str]:
                    if "workflows/batch_submit_queue.yml/runs" in endpoint:
                        return json.dumps(
                            {
                                "workflow_runs": [
                                    {
                                        "id": 300,
                                        "event": "merge_group",
                                        "head_sha": daemon_sha,
                                        "head_branch": "gh-readonly-queue/main/pr-batch",
                                        "created_at": "2026-12-20T01:00:00Z",
                                        "conclusion": "success",
                                    }
                                ]
                            }
                        )
                    if "/actions/runs/300/jobs" in endpoint:
                        jobs = self._all_success_merge_group_jobs()
                        for job in jobs:
                            if job["name"] == target:
                                job["conclusion"] = "skipped"
                        return json.dumps({"total_count": len(jobs), "jobs": jobs})
                    return None

                out, summary = self._run_check_with_hooks(
                    api_fetch=fake_api_skipped,
                    sleep_fn=sleeps.append,
                    monotonic_fn=lambda: 0.0,
                    extra_env={
                        "EVENT_NAME": "push",
                        "GITHUB_REF": "refs/heads/main",
                        "PUSH_BEFORE_SHA": self.base_sha,
                    },
                )
                self.assertEqual(out["reuse_verified_ci"], "false")
                self.assertEqual(out["run_rust_daemon_build"], "true")
                self.assertEqual(sleeps, [])
                self.assertIn(f"{skipped_job} (skipped)", summary)

        # Case 2: Daemon-only PR reuse succeeds without benchmarks or baseline-profile.
        def fake_api_daemon_only(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 301,
                                "event": "merge_group",
                                "head_sha": daemon_sha,
                                "head_branch": "gh-readonly-queue/main/pr-daemon",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/301/jobs" in endpoint:
                return json.dumps({"total_count": 20, "jobs": self._all_success_merge_group_jobs()})
            if "/actions/runs/301/artifacts" in endpoint:
                return json.dumps(
                    {
                        "total_count": 2,
                        "artifacts": [
                            {"id": 1, "name": "daemon-binaries", "expired": False},
                            {"id": 2, "name": "allure-results-docker-vm-vm-ubuntu-2404", "expired": False},
                        ],
                    }
                )
            return None

        daemon_ok, _ = self._run_check_with_hooks(
            api_fetch=fake_api_daemon_only,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(daemon_ok["reuse_verified_ci"], "true")
        self.assertEqual(daemon_ok["reuse_merge_group_run_id"], "301")
        self.assertEqual(daemon_ok["publish_android_release"], "true")
        self.assertEqual(daemon_ok["run_debug_apk_package"], "true")
        self.assertEqual(daemon_ok["has_reused_baseline_profile"], "false")

        # Case 3: Non-Android tooling push succeeds without requiring Android release artifacts.
        self._git("reset", "--hard", "-q", self.base_sha)
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("scripts/tests/test_example.py", "# test\n")
        tooling_sha = self._git("rev-parse", "HEAD").stdout.strip()

        def fake_api_tooling(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 302,
                                "event": "merge_group",
                                "head_sha": tooling_sha,
                                "head_branch": "gh-readonly-queue/main/pr-tooling",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/302/jobs" in endpoint:
                jobs = [
                    {"id": 1, "name": change_check.CI_GATE_JOB_NAME, "status": "completed", "conclusion": "success"},
                    {
                        "id": 2,
                        "name": change_check.PYTHON_TOOLING_TESTS_JOB_NAME,
                        "status": "completed",
                        "conclusion": "success",
                    },
                ]
                return json.dumps({"total_count": 2, "jobs": jobs})
            if "/artifacts" in endpoint:
                raise AssertionError(f"Unexpected artifacts call for non-Android push: {endpoint}")
            return None

        tooling_ok, _ = self._run_check_with_hooks(
            api_fetch=fake_api_tooling,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
            },
        )
        self.assertEqual(tooling_ok["reuse_verified_ci"], "true")
        self.assertEqual(tooling_ok["publish_android_release"], "false")
        self.assertEqual(tooling_ok["run_debug_apk_package"], "false")
        self.assertEqual(tooling_ok["has_reused_baseline_profile"], "false")

    def test_cache_warming_trial_runs_only_on_merge_group_that_changes_warming(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        for path, event, expected in (
            (".github/workflows/_warm-caches.yml", "merge_group", "true"),
            (".github/workflows/warm-caches.yml", "merge_group", "true"),
            (".github/actions/setup-android/action.yml", "merge_group", "true"),
            (".github/actions/cache-cargo/action.yml", "merge_group", "true"),
            (".github/workflows/_warm-caches.yml", "pull_request", "false"),
            (".github/workflows/_warm-caches.yml", "push", "false"),
            (".github/workflows/warm-caches-watch.yml", "merge_group", "false"),
            ("android/app/Main.kt", "merge_group", "false"),
        ):
            with self.subTest(path=path, event=event):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(path, "changed\n")
                outputs, _summary = self._run_check(
                    EVENT_NAME=event,
                    PR_BASE_SHA=self.base_sha,
                    MERGE_GROUP_BASE_SHA=self.base_sha,
                    PUSH_BEFORE_SHA=self.base_sha,
                )
                self.assertEqual(outputs["run_cache_warming"], expected)

    def test_merge_group_reuse_paginates_jobs_and_artifacts(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(100) }\n")
        head_sha = self._git("rev-parse", "HEAD").stdout.strip()

        def fake_api_paginated(endpoint: str) -> Optional[str]:
            if "workflows/batch_submit_queue.yml/runs" in endpoint:
                return json.dumps(
                    {
                        "workflow_runs": [
                            {
                                "id": 404,
                                "event": "merge_group",
                                "head_sha": head_sha,
                                "head_branch": "gh-readonly-queue/main/pr-paged",
                                "created_at": "2026-12-20T01:00:00Z",
                                "conclusion": "success",
                            }
                        ]
                    }
                )
            if "/actions/runs/404/jobs?per_page=100&page=1" in endpoint:
                filler = [
                    {"id": i, "name": f"extra-{i}", "status": "completed", "conclusion": "success"}
                    for i in range(1, 101)
                ]
                return json.dumps({"total_count": 120, "jobs": filler})
            if "/actions/runs/404/jobs?per_page=100&page=2" in endpoint:
                return json.dumps({"total_count": 120, "jobs": self._all_success_merge_group_jobs()})
            if "/actions/runs/404/artifacts?per_page=100&page=1" in endpoint:
                filler = [{"id": i, "name": f"other-{i}", "expired": False} for i in range(1, 101)]
                return json.dumps({"total_count": 103, "artifacts": filler})
            if "/actions/runs/404/artifacts?per_page=100&page=2" in endpoint:
                return json.dumps(
                    {
                        "total_count": 103,
                        "artifacts": [
                            {"id": 101, "name": "daemon-binaries", "expired": False},
                            {"id": 102, "name": "allure-results-android-e2e", "expired": False},
                            {"id": 103, "name": "baseline-profile", "expired": False},
                        ],
                    }
                )
            return None

        out, _ = self._run_check_with_hooks(
            api_fetch=fake_api_paginated,
            extra_env={
                "EVENT_NAME": "push",
                "GITHUB_REF": "refs/heads/main",
                "PUSH_BEFORE_SHA": self.base_sha,
                "GITHUB_SHA": head_sha,
            },
        )
        self.assertEqual(out["reuse_verified_ci"], "true")
        self.assertEqual(out["reuse_merge_group_run_id"], "404")
        self.assertEqual(out["has_reused_baseline_profile"], "true")

    def test_merge_group_poll_env_validation(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)
        self._commit_change("android/app/Main.kt", "fun main() { println(101) }\n")
        for key, bad_val in (
            ("MERGE_GROUP_POLL_MAX_SECONDS", "-1"),
            ("MERGE_GROUP_POLL_MAX_SECONDS", "nan"),
            ("MERGE_GROUP_POLL_INTERVAL_SECONDS", "abc"),
        ):
            with self.subTest(key=key, bad_val=bad_val), self.assertRaises(ValueError):
                self._run_check(
                    EVENT_NAME="push",
                    GITHUB_REF="refs/heads/main",
                    PUSH_BEFORE_SHA=self.base_sha,
                    **{key: bad_val},
                )

    def test_android_build_action_uploads_multi_module_lint_reports(self) -> None:
        for wf_name in ("batch_submit_queue.yml", "main_release.yml"):
            with self.subTest(workflow=wf_name):
                wf_text = (REPO_ROOT / ".github" / "workflows" / wf_name).read_text(encoding="utf-8")
                marker = "\n  android-lint:\n"
                self.assertIn(marker, wf_text)
                after_marker = wf_text.split(marker, 1)[1]
                job_lines = []
                for line in after_marker.splitlines():
                    if line.startswith("  ") and not line.startswith("    ") and line.endswith(":"):
                        break
                    job_lines.append(line)
                lint_job = "\n".join(job_lines)
                self.assertIn("path: android/**/build/reports/lint-results-debug.*", lint_job)
                self.assertNotIn("path: android/app/build/reports/lint-results-debug.*", lint_job)

    def test_release_job_guards_against_skipped_transitive_ancestors(self) -> None:
        release_yml = (REPO_ROOT / ".github" / "workflows" / "main_release.yml").read_text(encoding="utf-8")
        marker = "\n  release:\n"
        self.assertIn(marker, release_yml)
        after_marker = release_yml.split(marker, 1)[1]
        job_lines = []
        for line in after_marker.splitlines():
            if line.startswith("  ") and not line.startswith("    ") and line.endswith(":"):
                break
            job_lines.append(line)
        if_lines = []
        in_if = False
        for line in job_lines:
            if line.startswith("    if:"):
                in_if = True
                if_lines.append(line)
            elif in_if:
                if line.startswith("      "):
                    if_lines.append(line)
                else:
                    break
        release_if = "\n".join(if_lines)
        self.assertTrue(release_if, "Expected if: condition on release job in main_release.yml")
        for expr in (
            "always() &&",
            "!cancelled() &&",
            "needs.change-check.result == 'success'",
            "needs.ci-gate.result == 'success'",
        ):
            self.assertIn(expr, release_if)


if __name__ == "__main__":
    unittest.main()
