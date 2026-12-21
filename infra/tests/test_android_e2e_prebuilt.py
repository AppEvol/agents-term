"""Unit tests for prebuilt-APK android-e2e execution and CI workflow partitioning."""

from __future__ import annotations

import json
import os
import re
import shutil
import tempfile
import unittest
from contextlib import ExitStack
from pathlib import Path
from unittest import mock

from infra import REPO_ROOT, retry
from infra.reporting import merger
from infra.runners import android_e2e, android_instrument
from infra.tests.test_benchmarks import (
    _discover_kotlin_benchmark_tests,
    _extract_workflow_job_block,
)


def _instrument_result(*cases: tuple[str, str, int, str]) -> android_instrument.InstrumentationParseResult:
    """Build a parsed ``am instrument`` result from ``(class, method, status_code, stack)`` tuples."""
    lines: list[str] = []
    for cls, method, status_code, stack in cases:
        lines.extend(
            [
                f"INSTRUMENTATION_STATUS: class={cls}",
                f"INSTRUMENTATION_STATUS: test={method}",
                "INSTRUMENTATION_STATUS_CODE: 1",
                f"INSTRUMENTATION_STATUS: class={cls}",
                f"INSTRUMENTATION_STATUS: test={method}",
            ]
        )
        if stack:
            lines.append(f"INSTRUMENTATION_STATUS: stack={stack}")
        lines.append(f"INSTRUMENTATION_STATUS_CODE: {status_code}")
    lines.append("INSTRUMENTATION_CODE: -1")
    return android_instrument.parse_am_instrument_output("\n".join(lines), clock_fn=lambda: 1.0)


class AndroidE2EPrebuiltTests(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-e2e-prebuilt-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.app_apk = self.tmp / "app-debug.apk"
        self.test_apk = self.tmp / "app-debug-androidTest.apk"
        self.app_apk.write_bytes(b"app-apk")
        self.test_apk.write_bytes(b"test-apk")

        lock_tmp = tempfile.TemporaryDirectory(prefix="agentsterm-e2e-prebuilt-locks-")
        self.addCleanup(lock_tmp.cleanup)
        patcher = mock.patch.dict(os.environ, {"AGENTSTERM_LOCK_DIR": lock_tmp.name})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_build_e2e_am_instrument_command_filters_and_default_runner_args(self) -> None:
        default_cmd = android_e2e.build_e2e_am_instrument_command()
        self.assertEqual(default_cmd[:6], ["adb", "shell", "am", "instrument", "-w", "-r"])
        self.assertEqual(default_cmd[-1], android_e2e.DEBUG_TEST_RUNNER)
        self.assertNotIn("class", default_cmd)
        self.assertNotIn("notClass", default_cmd)
        for key, value in android_e2e.DEFAULT_INSTRUMENTATION_RUNNER_ARGS.items():
            idx = default_cmd.index(key)
            self.assertEqual(default_cmd[idx - 1], "-e")
            self.assertEqual(default_cmd[idx + 1], value)

        filtered_cmd = android_e2e.build_e2e_am_instrument_command(
            class_filter="com.appevol.agentsterm.RealVmDockerE2ETest#realVmEndToEnd",
        )
        cls_idx = filtered_cmd.index("class")
        self.assertEqual(filtered_cmd[cls_idx - 1], "-e")
        self.assertEqual(
            filtered_cmd[cls_idx + 1],
            "'com.appevol.agentsterm.RealVmDockerE2ETest#realVmEndToEnd'",
        )

        excluded_cmd = android_e2e.build_e2e_am_instrument_command(
            not_class_filter="com.appevol.agentsterm.RealVmDockerE2ETest",
        )
        not_cls_idx = excluded_cmd.index("notClass")
        self.assertEqual(excluded_cmd[not_cls_idx - 1], "-e")
        self.assertEqual(excluded_cmd[not_cls_idx + 1], "com.appevol.agentsterm.RealVmDockerE2ETest")

    def test_run_android_e2e_rejects_mismatched_args_build_only_and_missing_apks(self) -> None:
        self.assertEqual(android_e2e.run_android_e2e(app_apk=self.app_apk), 2)
        self.assertEqual(android_e2e.run_android_e2e(test_apk=self.test_apk), 2)
        self.assertEqual(
            android_e2e.run_android_e2e(
                build_only=True,
                app_apk=self.app_apk,
                test_apk=self.test_apk,
            ),
            2,
        )
        self.assertEqual(
            android_e2e.run_android_e2e(
                app_apk=self.tmp / "missing-app.apk",
                test_apk=self.test_apk,
                repo_root=self.tmp,
            ),
            1,
        )
        self.assertEqual(
            android_e2e.run_android_e2e(
                app_apk=self.app_apk,
                test_apk=self.tmp / "missing-test.apk",
                repo_root=self.tmp,
            ),
            1,
        )

    def test_run_android_e2e_prebuilt_happy_path_writes_junit_allure_and_custom_trace(self) -> None:
        trace_dir = self.tmp / "traces"
        parsed = _instrument_result(
            ("com.appevol.agentsterm.ConnectAndBootstrapE2ETest", "connectsSuccessfully", 0, ""),
        )

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_e2e, "prepare_emulator"))
            stack.enter_context(mock.patch.object(android_e2e, "safe_capture_baseline", return_value=None))
            stack.enter_context(mock.patch.object(android_e2e, "wait_for_device"))
            install_mock = stack.enter_context(mock.patch.object(android_e2e, "install_e2e_apks"))
            instr_mock = stack.enter_context(
                mock.patch.object(android_e2e, "stream_instrument_command", return_value=(0, "ok", parsed))
            )
            recorder_mock = stack.enter_context(mock.patch.object(android_e2e, "AndroidPerfettoRecorder"))
            recorder_mock.return_value.__enter__.return_value = None
            recorder_mock.return_value.__exit__.return_value = False
            gradle_suite_mock = stack.enter_context(mock.patch.object(android_e2e, "run_suite_locked"))
            diag_mock = stack.enter_context(mock.patch.object(android_e2e, "capture_failure_diagnostics"))

            rc = android_e2e.run_android_e2e(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                not_class_filter="com.appevol.agentsterm.RealVmDockerE2ETest",
                trace_dir=trace_dir,
                trace_filename="android-e2e-real-vm.pftrace",
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 0)
        install_mock.assert_called_once_with(app_apk=self.app_apk, test_apk=self.test_apk)
        gradle_suite_mock.assert_not_called()
        diag_mock.assert_not_called()
        recorder_mock.assert_called_once_with(
            output_path=trace_dir / "android-e2e-real-vm.pftrace",
            enabled=True,
        )
        instr_mock.assert_called_once()
        cmd = instr_mock.call_args.args[0]
        self.assertIn("notClass", cmd)
        self.assertIn("com.appevol.agentsterm.RealVmDockerE2ETest", cmd)
        self.assertTrue(
            (self.tmp / android_e2e.E2E_ATTEMPTS_DIR / "initial" / "results" / "TEST-android-e2e.xml").is_file()
        )
        allure_files = list((self.tmp / android_e2e.E2E_ALLURE_DIR).glob("*-result.json"))
        self.assertEqual(len(allure_files), 1)

        with mock.patch.object(android_e2e, "run_android_e2e", return_value=0) as run_mock:
            cli_rc = android_e2e.main(
                [
                    "--app-apk",
                    str(self.app_apk),
                    "--test-apk",
                    str(self.test_apk),
                    "--trace-filename",
                    "android-e2e-cli.pftrace",
                ]
            )
        self.assertEqual(cli_rc, 0)
        self.assertEqual(run_mock.call_args.kwargs["trace_filename"], "android-e2e-cli.pftrace")

    def test_run_android_e2e_prebuilt_recovers_flaky_test_via_isolated_retries(self) -> None:
        cls = "com.appevol.agentsterm.ConnectAndBootstrapE2ETest"
        initial = _instrument_result(
            (cls, "stableCase", 0, ""),
            (cls, "flakyCase", -2, "java.lang.AssertionError: transient"),
        )
        retry_pass = _instrument_result((cls, "flakyCase", 0, ""))
        responses = iter([(0, "", initial), (0, "", retry_pass), (0, "", retry_pass)])

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_e2e, "prepare_emulator"))
            stack.enter_context(mock.patch.object(android_e2e, "safe_capture_baseline", return_value=None))
            stack.enter_context(mock.patch.object(android_e2e, "wait_for_device"))
            stack.enter_context(mock.patch.object(android_e2e, "install_e2e_apks"))
            recorder_mock = stack.enter_context(mock.patch.object(android_e2e, "AndroidPerfettoRecorder"))
            recorder_mock.return_value.__enter__.return_value = None
            recorder_mock.return_value.__exit__.return_value = False
            diag_mock = stack.enter_context(mock.patch.object(android_e2e, "capture_failure_diagnostics"))
            instr_mock = stack.enter_context(
                mock.patch.object(
                    android_e2e,
                    "stream_instrument_command",
                    side_effect=lambda *_a, **_k: next(responses),
                )
            )
            rc = android_e2e.run_android_e2e(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 0)
        diag_mock.assert_not_called()
        self.assertEqual(instr_mock.call_count, 3)
        for retry_call in instr_mock.call_args_list[1:]:
            self.assertIn(f"'{cls}#flakyCase'", retry_call.args[0])
        for attempt in (1, 2):
            self.assertTrue(
                (
                    self.tmp
                    / android_e2e.E2E_ATTEMPTS_DIR
                    / f"retry-1-attempt-{attempt}"
                    / "results"
                    / "TEST-android-e2e.xml"
                ).is_file()
            )
        allure_dir = self.tmp / android_e2e.E2E_ALLURE_DIR
        self.assertEqual(merger.fold_retries(allure_dir), 2)
        folded = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
        flaky_result = next(r for r in folded if r["name"] == "flakyCase")
        self.assertEqual(flaky_result["status"], "passed")
        self.assertEqual(flaky_result["statusDetails"], {"flaky": True})
        self.assertEqual([s["status"] for s in flaky_result["steps"]], ["failed", "passed", "passed"])

    def test_run_android_e2e_prebuilt_hard_failure_captures_diagnostics(self) -> None:
        cls = "com.appevol.agentsterm.RealVmDockerE2ETest"
        failed = _instrument_result((cls, "hardFailCase", -2, "java.lang.AssertionError: boom"))

        with ExitStack() as stack:
            stack.enter_context(mock.patch.object(android_e2e, "prepare_emulator"))
            stack.enter_context(mock.patch.object(android_e2e, "safe_capture_baseline", return_value=None))
            stack.enter_context(mock.patch.object(android_e2e, "wait_for_device"))
            stack.enter_context(mock.patch.object(android_e2e, "install_e2e_apks"))
            recorder_mock = stack.enter_context(mock.patch.object(android_e2e, "AndroidPerfettoRecorder"))
            recorder_mock.return_value.__enter__.return_value = None
            recorder_mock.return_value.__exit__.return_value = False
            diag_mock = stack.enter_context(mock.patch.object(android_e2e, "capture_failure_diagnostics"))
            instr_mock = stack.enter_context(
                mock.patch.object(android_e2e, "stream_instrument_command", return_value=(0, "", failed))
            )
            rc = android_e2e.run_android_e2e(
                app_apk=self.app_apk,
                test_apk=self.test_apk,
                class_filter=cls,
                repo_root=self.tmp,
            )

        self.assertEqual(rc, 1)
        self.assertEqual(instr_mock.call_count, 1 + retry.MAX_RETRIES)
        diag_mock.assert_called_once()
        self.assertEqual(diag_mock.call_args.kwargs["suite"], android_e2e.E2E_DIAGNOSTICS_SUITE)
        self.assertEqual(diag_mock.call_args.kwargs["label"], "e2e-failure")
        allure_dir = self.tmp / android_e2e.E2E_ALLURE_DIR
        self.assertEqual(merger.fold_retries(allure_dir), 1)
        folded = [json.loads(p.read_text(encoding="utf-8")) for p in allure_dir.glob("*-result.json")]
        self.assertEqual(folded[0]["status"], "failed")
        self.assertEqual(len(folded[0]["steps"]), 1 + retry.MAX_RETRIES)


class AndroidE2EWorkflowPartitionTests(unittest.TestCase):
    WORKFLOW_PATHS = (
        REPO_ROOT / ".github" / "workflows" / "batch_submit_queue.yml",
        REPO_ROOT / ".github" / "workflows" / "main_release.yml",
    )
    ANDROID_TEST_SRC_DIR = REPO_ROOT / "android" / "app" / "src" / "androidTest" / "java"

    def test_ci_workflows_partition_android_test_cleanly_with_prebuilt_apks(self) -> None:
        expected_real_vm_cls = "com.appevol.agentsterm.RealVmDockerE2ETest"
        all_android_tests = _discover_kotlin_benchmark_tests(self.ANDROID_TEST_SRC_DIR)
        self.assertIn(expected_real_vm_cls, all_android_tests)
        remaining_tests = set(all_android_tests) - {expected_real_vm_cls}
        self.assertTrue(remaining_tests, "Expected at least one non-RealVm androidTest class")

        for workflow_path in self.WORKFLOW_PATHS:
            with self.subTest(workflow=workflow_path.name):
                build_block = _extract_workflow_job_block(workflow_path, "android-e2e-build")
                self.assertTrue(build_block, f"Expected android-e2e-build job in {workflow_path.name}")
                self.assertIn("android-e2e --build-only -Pagentsterm.ghosttyVtAbis=x86_64", build_block)
                self.assertIn("name: android-e2e-apks", build_block)
                self.assertIn("app-debug.apk", build_block)
                self.assertIn("app-debug-androidTest.apk", build_block)

                e2e_block = _extract_workflow_job_block(workflow_path, "android-e2e")
                self.assertIn("needs: [change-check, android-e2e-build]", e2e_block)
                self.assertIn("skip-android-setup: 'true'", e2e_block)
                self.assertIn("--app-apk android-e2e-apks/app-debug.apk", e2e_block)
                self.assertIn("--test-apk android-e2e-apks/app-debug-androidTest.apk", e2e_block)
                self.assertNotIn("--class-filter", e2e_block)
                not_class_match = re.search(r"--not-class-filter\s+([^\s'\"]+)", e2e_block)
                self.assertIsNotNone(
                    not_class_match, f"android-e2e must specify --not-class-filter in {workflow_path.name}"
                )
                assert not_class_match is not None

                real_vm_block = _extract_workflow_job_block(workflow_path, "android-e2e-real-vm")
                self.assertIn("needs: [change-check, android-e2e-build, rust-daemon-musl-build]", real_vm_block)
                self.assertIn("skip-android-setup: 'true'", real_vm_block)
                self.assertIn("--app-apk android-e2e-apks/app-debug.apk", real_vm_block)
                self.assertIn("--test-apk android-e2e-apks/app-debug-androidTest.apk", real_vm_block)
                self.assertIn("--trace-filename android-e2e-real-vm.pftrace", real_vm_block)
                self.assertNotIn("--not-class-filter", real_vm_block)
                class_match = re.search(r"--class-filter\s+([^\s'\"]+)", real_vm_block)
                self.assertIsNotNone(
                    class_match, f"android-e2e-real-vm must specify --class-filter in {workflow_path.name}"
                )
                assert class_match is not None

                self.assertEqual(not_class_match.group(1), expected_real_vm_cls)
                self.assertEqual(class_match.group(1), expected_real_vm_cls)
