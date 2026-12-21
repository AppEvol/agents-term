"""Unit tests for infra.policy.ci_gate and infra.policy.change_check."""

from __future__ import annotations

import hashlib
import io
import os
import shutil
import stat
import subprocess
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from typing import Dict, Optional, Tuple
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
            "EVENT_NAME",
            "PR_BASE_SHA",
            "MERGE_GROUP_BASE_SHA",
            "PUSH_BEFORE_SHA",
            "FORCE_DAEMON_TESTS",
        ):
            env.pop(key, None)
        env.update(extra_env)

        stdout = io.StringIO()
        stderr = io.StringIO()
        with redirect_stdout(stdout), redirect_stderr(stderr):
            change_check.run_change_check(env, cwd=self.repo)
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
                "run_python_tooling_tests": "true",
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
                "run_python_tooling_tests": "true",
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

    def test_app_only_and_core_ui_changes_skip_microbenchmarks_on_pr(self) -> None:
        self._install_fake_gh(published_hash=EXPECTED_HASH)

        for rel_path in (
            "android/app/src/main/java/com/appevol/agentsterm/ui/chat/ChatScreen.kt",
            "android/core/ui/src/main/java/com/appevol/agentsterm/ui/theme/Theme.kt",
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
            "android/core/markdown/src/main/java/com/appevol/agentsterm/ui/markdown/MarkdownParser.kt",
            "android/core/data/src/main/java/com/appevol/agentsterm/data/WorkspaceStore.kt",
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
            ("specs/tla/TabHistorySync.tla", "true", "true"),
            ("scripts/run-tla-checks.sh", "true", "true"),
            (".github/workflows/_verification-and-tooling.yml", "true", "true"),
            ("infra/policy/ci_gate.py", "true", "true"),
            ("android/app/src/main/java/Main.kt", "false", "true"),
            ("android/core/data/src/main/java/Data.kt", "false", "true"),
            ("daemon/src/main.rs", "false", "true"),
            ("daemon/tests/integration.rs", "false", "true"),
            ("docs/architecture.md", "false", "false"),
            ("daemon/src/release_signing.pub", "false", "true"),
            ("android/app/build.gradle.kts", "false", "true"),
            ("android/benchmarks/macro/src/main/java/Bench.kt", "false", "true"),
            ("scripts/static-checks.sh", "false", "true"),
            ("unknown/foo.txt", "false", "true"),
        )
        for path, exp_tla, exp_py in cases:
            with self.subTest(path=path):
                self._git("reset", "--hard", "-q", self.base_sha)
                self._commit_change(path, "# changed\n")
                outputs, _ = self._run_check(EVENT_NAME="pull_request", PR_BASE_SHA=self.base_sha)
                self.assertEqual(outputs["run_tla_verification"], exp_tla)
                self.assertEqual(outputs["run_python_tooling_tests"], exp_py)

        self._git("reset", "--hard", "-q", self.base_sha)
        dispatch_out, _ = self._run_check(EVENT_NAME="workflow_dispatch", GITHUB_REF="refs/heads/feat/demo")
        self.assertEqual(dispatch_out["run_tla_verification"], "true")
        self.assertEqual(dispatch_out["run_python_tooling_tests"], "true")

        forced_out, _ = self._run_check(
            EVENT_NAME="pull_request",
            PR_BASE_SHA=self.base_sha,
            FORCE_DAEMON_TESTS="true",
        )
        self.assertEqual(forced_out["run_tla_verification"], "true")
        self.assertEqual(forced_out["run_python_tooling_tests"], "true")

    def test_android_build_action_uploads_multi_module_lint_reports(self) -> None:
        ci_yml = (REPO_ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        marker = "\n  android-lint:\n"
        self.assertIn(marker, ci_yml)
        after_marker = ci_yml.split(marker, 1)[1]
        job_lines = []
        for line in after_marker.splitlines():
            if line.startswith("  ") and not line.startswith("    ") and line.endswith(":"):
                break
            job_lines.append(line)
        lint_job = "\n".join(job_lines)
        self.assertIn("path: android/**/build/reports/lint-results-debug.*", lint_job)
        self.assertNotIn("path: android/app/build/reports/lint-results-debug.*", lint_job)

    def test_release_job_guards_against_skipped_transitive_ancestors(self) -> None:
        ci_yml = (REPO_ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        marker = "\n  release:\n"
        self.assertIn(marker, ci_yml)
        after_marker = ci_yml.split(marker, 1)[1]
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
        self.assertTrue(release_if, "Expected if: condition on release job in ci.yml")
        for expr in (
            "always() &&",
            "!cancelled() &&",
            "needs.change-check.result == 'success'",
            "needs.ci-gate.result == 'success'",
        ):
            self.assertIn(expr, release_if)


if __name__ == "__main__":
    unittest.main()
