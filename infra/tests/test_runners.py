"""Unit tests for infra runners (unittest, cargo, process streaming)."""

from __future__ import annotations

import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict, List
from unittest import mock

from infra import REPO_ROOT
from infra.process import acquire_file_lock, lock_path_for, stream_command
from infra.reporting.allure_model import read_results
from infra.runners import android_e2e
from infra.runners.cargo_runner import parse_cargo_test_output
from infra.runners.native_retries import cargo_failed_targets


def _read_results(results_dir: Path) -> List[Dict[str, Any]]:
    return [json.loads(p.read_text(encoding="utf-8")) for p in sorted(results_dir.glob("*-result.json"))]


def _label_map(result: Dict[str, Any]) -> Dict[str, List[str]]:
    mapping: Dict[str, List[str]] = {}
    for label in result.get("labels", []):
        mapping.setdefault(label["name"], []).append(label["value"])
    return mapping


class ProcessHelperTest(unittest.TestCase):
    def test_stream_command_captures_output_and_writes_log(self) -> None:
        with tempfile.TemporaryDirectory(prefix="agentsterm-proc-") as tmp:
            log_path = Path(tmp) / "run.log"
            code, output = stream_command(
                [sys.executable, "-c", 'import sys; print("out-line"); print("err-line", file=sys.stderr)'],
                log_path=log_path,
            )
            self.assertEqual(code, 0)
            self.assertIn("out-line", output)
            self.assertIn("err-line", output)
            self.assertEqual(log_path.read_text(encoding="utf-8"), output)

    def test_lock_dir_prefers_xdg_runtime_then_cache_then_tmp(self) -> None:
        with tempfile.TemporaryDirectory(prefix="agentsterm-lock-env-") as tmp:
            base = Path(tmp)
            runtime_dir = base / "runtime"
            runtime_dir.mkdir(mode=0o700)
            cache_dir = base / "cache"
            home_dir = base / "home"
            home_dir.mkdir(mode=0o700)

            with mock.patch.dict(
                os.environ,
                {"XDG_RUNTIME_DIR": str(runtime_dir), "XDG_CACHE_HOME": str(cache_dir), "HOME": str(home_dir)},
                clear=True,
            ):
                p_runtime = lock_path_for("unit", vm_wide=True)
                self.assertEqual(p_runtime, runtime_dir / "agentsterm-locks" / "unit.lock")

            with mock.patch.dict(
                os.environ,
                {"XDG_CACHE_HOME": str(cache_dir), "HOME": str(home_dir)},
                clear=True,
            ):
                p_cache = lock_path_for("unit", vm_wide=True)
                self.assertEqual(p_cache, cache_dir / "agentsterm-locks" / "unit.lock")

            with mock.patch.dict(os.environ, {"HOME": str(home_dir)}, clear=True):
                p_home = lock_path_for("unit", vm_wide=True)
                self.assertEqual(p_home, home_dir / ".cache" / "agentsterm-locks" / "unit.lock")

            with mock.patch.dict(os.environ, {}, clear=True):
                p_tmp = lock_path_for("unit", vm_wide=True)
                self.assertEqual(
                    p_tmp,
                    Path(tempfile.gettempdir()) / f"agentsterm-locks-{os.getuid()}" / "unit.lock",
                )

    def test_lock_refuses_symlinks_world_writable_dirs_wrong_owner_and_bad_names(self) -> None:
        with tempfile.TemporaryDirectory(prefix="agentsterm-lock-sec-") as tmp:
            base = Path(tmp)

            # 1. Refuse symlink lock directory.
            real_target = base / "real-dir"
            real_target.mkdir(mode=0o700)
            link_dir = base / "symlink-locks"
            link_dir.symlink_to(real_target)
            with mock.patch.dict(
                os.environ, {"AGENTSTERM_LOCK_DIR": str(link_dir)}, clear=True
            ), self.assertRaisesRegex(PermissionError, "symlink lock directory"):
                lock_path_for("unit", vm_wide=True)

            # 2. Refuse world-writable lock directory.
            world_dir = base / "world-locks"
            world_dir.mkdir()
            world_dir.chmod(0o777)
            with mock.patch.dict(
                os.environ, {"AGENTSTERM_LOCK_DIR": str(world_dir)}, clear=True
            ), self.assertRaisesRegex(PermissionError, "world-writable lock directory"):
                lock_path_for("unit", vm_wide=True)

            # 3. Refuse lock directory owned by a different UID.
            safe_dir = base / "safe-locks"
            safe_dir.mkdir(mode=0o700)
            fake_uid = os.getuid() + 1
            with mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": str(safe_dir)}, clear=True), mock.patch(
                "infra.process.os.getuid", return_value=fake_uid
            ), self.assertRaisesRegex(PermissionError, "owned by uid"):
                lock_path_for("unit", vm_wide=True)

            # 4. Refuse symlink lock file and never truncate its target.
            victim = base / "victim.txt"
            victim.write_text("precious-data", encoding="utf-8")
            (safe_dir / "unit.lock").symlink_to(victim)
            with mock.patch.dict(
                os.environ, {"AGENTSTERM_LOCK_DIR": str(safe_dir)}, clear=True
            ), self.assertRaisesRegex(PermissionError, "symlink lock file"), acquire_file_lock("unit", vm_wide=True):
                pass
            self.assertEqual(victim.read_text(encoding="utf-8"), "precious-data")

            # 5. Refuse lock names with path traversal / separators.
            for bad_name in ("", ".", "..", "a/b", "a\\b"):
                with mock.patch.dict(
                    os.environ, {"AGENTSTERM_LOCK_DIR": str(safe_dir)}, clear=True
                ), self.assertRaisesRegex(ValueError, "Invalid lock name"):
                    lock_path_for(bad_name, vm_wide=True)

            # 6. Normal lock acquisition works and creates a 0600 file.
            (safe_dir / "unit.lock").unlink()
            with mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": str(safe_dir)}, clear=True), acquire_file_lock(
                "unit", vm_wide=True
            ) as lock_path:
                self.assertEqual(lock_path, safe_dir / "unit.lock")
                self.assertEqual(stat.S_IMODE(lock_path.stat().st_mode), 0o600)


class UnittestRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-allure-ut-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.tests_dir = self.tmp / "suite"
        self.tests_dir.mkdir()

    def _write_sample_suite(self, *, include_failure: bool) -> None:
        fail_body = "self.assertEqual(1, 2)" if include_failure else "self.assertEqual(2, 2)"
        err_body = 'raise RuntimeError("boom")' if include_failure else "self.assertTrue(True)"
        sub_fail = "self.assertEqual(i, 0)" if include_failure else "self.assertGreaterEqual(i, 0)"
        (self.tests_dir / "test_sample.py").write_text(
            "\n".join(
                [
                    "import unittest",
                    "",
                    "class SampleCase(unittest.TestCase):",
                    "    def test_pass(self):",
                    "        self.assertTrue(True)",
                    "",
                    "    def test_fail(self):",
                    f"        {fail_body}",
                    "",
                    "    def test_error(self):",
                    f"        {err_body}",
                    "",
                    "    @unittest.skip('not applicable here')",
                    "    def test_skip(self):",
                    "        pass",
                    "",
                    "    def test_subtests(self):",
                    "        for i in (0, 1):",
                    "            with self.subTest(i=i):",
                    f"                {sub_fail}",
                    "",
                ]
            ),
            encoding="utf-8",
        )

    def test_emits_all_statuses_and_propagates_failure_exit_code(self) -> None:
        self._write_sample_suite(include_failure=True)
        out_dir = self.tmp / "out-fail"
        proc = subprocess.run(
            [
                sys.executable,
                "-W",
                "error::ResourceWarning",
                "-m",
                "infra",
                "unittest",
                "--start-dir",
                str(self.tests_dir),
                "--output",
                str(out_dir),
                "--parent-suite",
                "Sample Suite",
                "--suite",
                "Python 3.13",
                "--variant",
                "py3.13",
                "--param",
                "python=3.13",
                "--tag",
                "installer",
            ],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        results = {r["name"]: r for r in _read_results(out_dir)}
        self.assertEqual(
            {name: r["status"] for name, r in results.items()},
            {
                "test_pass": "passed",
                "test_fail": "failed",
                "test_error": "broken",
                "test_skip": "skipped",
                "test_subtests": "failed",
            },
        )
        self.assertIn("AssertionError", results["test_fail"]["statusDetails"]["message"])
        self.assertIn("RuntimeError: boom", results["test_error"]["statusDetails"]["message"])
        self.assertEqual(results["test_skip"]["statusDetails"]["message"], "not applicable here")
        self.assertEqual(len(results["test_subtests"]["steps"]), 2)
        labels = _label_map(results["test_pass"])
        self.assertEqual(labels["parentSuite"], ["Sample Suite"])
        self.assertEqual(labels["suite"], ["Python 3.13"])
        self.assertEqual(labels["subSuite"], ["SampleCase"])
        self.assertEqual(labels["tag"], ["installer"])
        self.assertEqual(results["test_pass"]["parameters"], [{"name": "python", "value": "3.13"}])
        self.assertGreaterEqual(results["test_pass"]["stop"], results["test_pass"]["start"])

    def test_matrix_shards_have_distinct_history_and_testcase_ids(self) -> None:
        self._write_sample_suite(include_failure=False)
        out_a = self.tmp / "shard-a"
        out_b = self.tmp / "shard-b"

        for out_dir, variant, distro in (
            (out_a, "vm-ubuntu-2404", "vm-ubuntu-2404"),
            (out_b, "vm-alpine-321", "vm-alpine-321"),
        ):
            proc = subprocess.run(
                [
                    sys.executable,
                    "-W",
                    "error::ResourceWarning",
                    "-m",
                    "infra",
                    "unittest",
                    "--start-dir",
                    str(self.tests_dir),
                    "--output",
                    str(out_dir),
                    "--parent-suite",
                    "Linux VM E2E",
                    "--suite",
                    distro,
                    "--variant",
                    variant,
                    "--param",
                    f"vm_target={distro}",
                ],
                cwd=REPO_ROOT,
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

        res_a = {r["name"]: r for r in _read_results(out_a)}
        res_b = {r["name"]: r for r in _read_results(out_b)}
        self.assertNotEqual(res_a["test_pass"]["historyId"], res_b["test_pass"]["historyId"])
        self.assertNotEqual(res_a["test_pass"]["testCaseId"], res_b["test_pass"]["testCaseId"])
        self.assertNotEqual(res_a["test_pass"]["fullName"], res_b["test_pass"]["fullName"])

    def test_emits_setup_class_error_without_start_test(self) -> None:
        (self.tests_dir / "test_fixture_err.py").write_text(
            "\n".join(
                [
                    "import unittest",
                    "",
                    "class BrokenFixtureCase(unittest.TestCase):",
                    "    @classmethod",
                    "    def setUpClass(cls):",
                    '        raise RuntimeError("fixture setup exploded")',
                    "",
                    "    def test_never_runs(self):",
                    "        self.assertTrue(True)",
                    "",
                ]
            ),
            encoding="utf-8",
        )
        out_dir = self.tmp / "out-fixture-err"
        proc = subprocess.run(
            [
                sys.executable,
                "-W",
                "error::ResourceWarning",
                "-m",
                "infra",
                "unittest",
                "--start-dir",
                str(self.tests_dir),
                "--output",
                str(out_dir),
                "--parent-suite",
                "Fixture Suite",
            ],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
        results = _read_results(out_dir)
        self.assertEqual(len(results), 1)
        self.assertEqual(results[0]["status"], "broken")
        self.assertIn("fixture setup exploded", results[0]["statusDetails"]["message"])


class CargoParserTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-allure-cargo-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def test_parses_multi_target_show_output_including_failures_and_doctests(self) -> None:
        sample_log = """\
   Compiling agentsterm-daemon v0.3.0
    Finished `test` profile [unoptimized + debuginfo] target(s) in 1.20s
     Running unittests src/main.rs (target/debug/deps/agentsterm_daemon-abc)

running 3 tests
test util::tests::works_ok ... ok
test util::tests::panics_as_expected - should panic ... ok
test util::tests::skipped_case ... ignored, requires live device

successes:

---- util::tests::works_ok stdout ----
debug line from passing test


successes:
    util::tests::panics_as_expected
    util::tests::works_ok

test result: ok. 2 passed; 0 failed; 1 ignored; 0 measured; 0 filtered out; finished in 0.30s

     Running tests/daemon_integration.rs (target/debug/deps/daemon_integration-def)

running 2 tests
test healthy_case ... ok
test broken_case ... FAILED

failures:

---- broken_case stdout ----

thread 'broken_case' panicked at tests/daemon_integration.rs:42:9:
assertion `left == right` failed
  left: 1
 right: 2
note: run with `RUST_BACKTRACE=1` environment variable to display a backtrace


failures:
    broken_case

test result: FAILED. 1 passed; 1 failed; 0 ignored; 0 measured; 0 filtered out; finished in 1.00s

   Doc-tests agentsterm_daemon

running 0 tests

test result: ok. 0 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.00s
"""
        out_dir = self.tmp / "rust-allure"
        count = parse_cargo_test_output(
            output_text=sample_log,
            output_dir=out_dir,
            parent_suite="Rust VM Daemon",
            exit_code=101,
            tags=["rust-daemon"],
        )
        self.assertEqual(count, 5)
        results = {r["fullName"]: r for r in _read_results(out_dir)}

        ok_res = results["src/main.rs::util::tests::works_ok"]
        self.assertEqual(ok_res["status"], "passed")
        self.assertEqual(ok_res["name"], "works_ok")
        self.assertEqual(len(ok_res["attachments"]), 1)
        self.assertIn("debug line from passing test", (out_dir / ok_res["attachments"][0]["source"]).read_text())

        panic_ok = results["src/main.rs::util::tests::panics_as_expected"]
        self.assertEqual(panic_ok["status"], "passed")

        ignored = results["src/main.rs::util::tests::skipped_case"]
        self.assertEqual(ignored["status"], "skipped")
        self.assertEqual(ignored["statusDetails"]["message"], "requires live device")

        failed = results["tests/daemon_integration.rs::broken_case"]
        self.assertEqual(failed["status"], "failed")
        self.assertIn("panicked at tests/daemon_integration.rs:42:9", failed["statusDetails"]["message"])
        self.assertIn("assertion `left == right` failed", failed["statusDetails"]["trace"])
        self.assertEqual(_label_map(failed)["suite"], ["tests/daemon_integration.rs"])

    def test_stderr_interleaved_with_test_lines_keeps_every_result(self) -> None:
        # A log line from another test thread can land between a test's name and its status.
        sample_log = """\
     Running unittests src/main.rs (target/debug/deps/agentsterm_daemon-abc)

running 5 tests
test runner::tests::before ... ok
test runner::tests::split_ok ... 2026-12-01T00:15:38.239Z [INFO] Turn finished tab=tab_1 status=complete
ok
test runner::tests::split_failed ... 2026-12-01T00:15:38.240Z [INFO] first line
2026-12-01T00:15:38.241Z [INFO] second line
FAILED
test runner::tests::split_ignored ... 2026-12-01T00:15:38.242Z [INFO] another
ignored, needs a device
test runner::tests::status_then_log ... ok2026-12-01T00:15:38.243Z [INFO] trailing

test result: FAILED. 3 passed; 1 failed; 1 ignored; 0 measured; 0 filtered out; finished in 0.10s

error: test failed, to rerun pass `--bin agentsterm-daemon`
error: 1 target failed:
"""
        out_dir = self.tmp / "rust-interleaved"
        count = parse_cargo_test_output(
            output_text=sample_log,
            output_dir=out_dir,
            parent_suite="Rust VM Daemon",
            exit_code=101,
        )
        self.assertEqual(count, 5)
        statuses = {r["name"]: r["status"] for r in _read_results(out_dir)}
        self.assertEqual(
            statuses,
            {
                "before": "passed",
                "split_ok": "passed",
                "split_failed": "failed",
                "split_ignored": "skipped",
                "status_then_log": "passed",
            },
        )
        # The CI gate compares these results with the target's own summary line.
        self.assertEqual(
            cargo_failed_targets(sample_log, read_results(out_dir)),
            {"src/main.rs": ["--bin", "agentsterm-daemon"]},
        )

    def test_test_line_without_any_status_is_not_recorded(self) -> None:
        sample_log = """\
     Running unittests src/main.rs (target/debug/deps/agentsterm_daemon-abc)

running 2 tests
test runner::tests::lost ... 2026-12-01T00:15:38.239Z [INFO] the process died here
test runner::tests::fine ... ok

test result: ok. 2 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.10s
"""
        out_dir = self.tmp / "rust-lost-status"
        count = parse_cargo_test_output(output_text=sample_log, output_dir=out_dir, parent_suite="Rust VM Daemon")
        self.assertEqual(count, 1)
        self.assertIsNone(cargo_failed_targets(sample_log, read_results(out_dir)))

    def test_compile_failure_emits_synthetic_broken_result(self) -> None:
        out_dir = self.tmp / "rust-compile-fail"
        count = parse_cargo_test_output(
            output_text="error[E0425]: cannot find value `foo` in this scope\n",
            output_dir=out_dir,
            parent_suite="Rust VM Daemon",
            exit_code=101,
        )
        self.assertEqual(count, 1)
        results = _read_results(out_dir)
        self.assertEqual(results[0]["status"], "broken")
        self.assertIn("E0425", results[0]["statusDetails"]["trace"])

    def test_partial_run_failure_after_passing_binary_emits_broken_result(self) -> None:
        sample_log = """\
     Running unittests src/main.rs (target/debug/deps/agentsterm_daemon-abc)

running 1 test
test util::tests::works_ok ... ok

test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out; finished in 0.10s

error: test failed, to rerun pass `--test daemon_integration`
Caused by:
  process didn't exit successfully (signal: 11, SIGSEGV)
"""
        out_dir = self.tmp / "rust-partial-fail"
        count = parse_cargo_test_output(
            output_text=sample_log,
            output_dir=out_dir,
            parent_suite="Rust VM Daemon",
            exit_code=101,
        )
        self.assertEqual(count, 2)
        statuses = {r["name"]: r["status"] for r in _read_results(out_dir)}
        self.assertEqual(
            statuses,
            {
                "works_ok": "passed",
                "Cargo build / test execution": "broken",
            },
        )


class AndroidE2EBuildOnlyTest(unittest.TestCase):
    def test_build_only_assembles_debug_and_android_test_apks_without_emulator(self) -> None:
        with tempfile.TemporaryDirectory(prefix="agentsterm-e2e-build-") as tmp:
            root = Path(tmp)
            with mock.patch.object(
                android_e2e, "stream_command", return_value=(0, "ok")
            ) as stream_mock, mock.patch.object(android_e2e, "prepare_emulator") as prep_mock, mock.patch.object(
                android_e2e, "run_suite_locked"
            ) as run_mock:
                code = android_e2e.run_android_e2e(
                    ["-Pagentsterm.ghosttyVtAbis=x86_64"],
                    build_only=True,
                    repo_root=root,
                )

            self.assertEqual(code, 0)
            cmd = stream_mock.call_args.args[0]
            self.assertIn(":app:assembleDebug", cmd)
            self.assertIn(":app:assembleDebugAndroidTest", cmd)
            self.assertIn("-Pagentsterm.ghosttyVtAbis=x86_64", cmd)
            prep_mock.assert_not_called()
            run_mock.assert_not_called()


if __name__ == "__main__":
    unittest.main()
