"""Run Jetpack Microbenchmark instrumentation tests and emit Allure, JSON, and Perfetto trace outputs."""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import Callable, List, Optional, Sequence, Tuple

from infra.process import acquire_file_lock, stream_command
from infra.reporting.benchmarks import find_benchmark_json_files
from infra.retry import retry_case
from infra.runners.android_benchmark_outputs import (
    clean_device_benchmark_outputs,
    pull_benchmark_outputs,
)
from infra.runners.android_benchmark_retries import (
    Case,
    find_retryable_perfetto_failures,
    is_transient_perfetto_failure,
    publish_junit_to_allure,
    reset_perfetto_on_device,
    retry_transient_perfetto_failures,
)
from infra.runners.android_instrument import (
    InstrumentationParseResult,
    build_instrument_command,
    install_prebuilt_apks,
    stream_instrument_command,
    validate_instrument_result,
    write_junit_xml,
)
from infra.runners.android_perfetto import collect_benchmark_traces, resolve_app_trace_dir
from infra.runners.emulator_diagnostics import (
    EmulatorBaseline,
    capture_failure_diagnostics,
    clean_diagnostics_dir,
    diagnostics_dir_for,
    safe_capture_baseline,
)

MICROBENCHMARK_TASK = ":microbenchmark:connectedReleaseAndroidTest"
MICROBENCHMARK_TEST_PACKAGE = "com.appevol.agentsterm.microbenchmark.test"
MICROBENCHMARK_TEST_RUNNER = f"{MICROBENCHMARK_TEST_PACKAGE}/androidx.benchmark.junit4.AndroidBenchmarkRunner"
MICROBENCHMARK_BUILD = Path("android/benchmarks/micro/build")
MICROBENCHMARK_JUNIT_DIR = MICROBENCHMARK_BUILD / "outputs/androidTest-results/connected"
MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR = MICROBENCHMARK_BUILD / "outputs/connected_android_test_additional_output"
MICROBENCHMARK_ALLURE_DIR = Path("allure-results/android-microbenchmark")
MICROBENCHMARK_DIAGNOSTICS_SUITE = "android-microbenchmark"
MICROBENCHMARK_DEVICE_MEDIA_DIRS: Tuple[str, ...] = (
    "/sdcard/Android/media/com.appevol.agentsterm.microbenchmark.test",
)
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/microbenchmark")
EMULATOR_LOCK_NAME = "android-e2e"

BEST_EFFORT_ADB_COMMANDS: Tuple[Tuple[str, ...], ...] = (
    ("adb", "shell", "settings", "put", "global", "hide_error_dialogs", "1"),
    ("adb", "shell", "settings", "put", "secure", "anr_show_background", "0"),
    ("adb", "shell", "wm", "dismiss-keyguard"),
)

TRANSIENT_ADB_SYNC_MARKERS: Tuple[str, ...] = (
    "com.android.ddmlib.SyncException",
    "Error during Sync:",
    "AdbCommandRejectedException: device offline",
)


def prepare_device() -> None:
    """Suppress system dialogs and dismiss the keyguard on the connected device or emulator."""
    for cmd in BEST_EFFORT_ADB_COMMANDS:
        subprocess.run(list(cmd), check=False)


def wait_for_device(timeout_seconds: int = 60) -> None:
    """Wait for ADB to reconnect to the emulator after a transient transport drop."""
    subprocess.run(["adb", "wait-for-device"], check=False, timeout=timeout_seconds)


def is_transient_adb_sync_error(log_text: str) -> bool:
    """Return True when Gradle failed due to a transient ADB/UTP file-pull or offline transport drop."""
    return any(marker in log_text for marker in TRANSIENT_ADB_SYNC_MARKERS)


def _clean_previous_outputs(repo_root: Path) -> None:
    for rel in (
        MICROBENCHMARK_JUNIT_DIR,
        MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
        MICROBENCHMARK_ALLURE_DIR,
    ):
        target = repo_root / rel
        if target.is_dir():
            shutil.rmtree(target)


def build_gradle_command(
    *,
    suppress_emulator_error: bool = True,
    disable_profiling: bool = True,
    disable_utp_additional_test_output: bool = True,
    smoke: bool = False,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for running `:microbenchmark:connectedReleaseAndroidTest`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", MICROBENCHMARK_TASK, "--rerun"]
    if disable_utp_additional_test_output:
        cmd.append("-Pagentsterm.disableUtpAdditionalTestOutput=true")
        # Keep the test APK installed after UTP finishes so Android does not wipe
        # `/sdcard/Android/media/<test-package>` before post-run `adb pull` runs.
        cmd.append("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
    if suppress_emulator_error:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR")
    if disable_profiling:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.profiling.mode=None")
    if smoke:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.dryRunMode.enable=true")
    cmd.extend(extra_gradle_args)
    return cmd


def build_am_instrument_command(
    *,
    suppress_emulator_error: bool = True,
    disable_profiling: bool = True,
    smoke: bool = False,
    class_filter: Optional[str] = None,
) -> List[str]:
    """Build ``adb shell am instrument -w -r`` for a prebuilt ``:microbenchmark`` test APK."""
    args: dict[str, str] = {}
    if suppress_emulator_error:
        args["androidx.benchmark.suppressErrors"] = "EMULATOR"
    if disable_profiling:
        args["androidx.benchmark.profiling.mode"] = "None"
    if smoke:
        args["androidx.benchmark.dryRunMode.enable"] = "true"
    return build_instrument_command(
        MICROBENCHMARK_TEST_RUNNER,
        args=args,
        class_filter=class_filter,
    )


def install_microbenchmark_apk(*, test_apk: Path) -> None:
    """Clean-install and AOT-compile the prebuilt ``:microbenchmark:releaseAndroidTest`` APK."""
    install_prebuilt_apks(
        packages_to_uninstall=(MICROBENCHMARK_TEST_PACKAGE,),
        apk_paths=(test_apk,),
    )
    # Match the androidx.benchmark Gradle plugin's AOT compilation step so Jetpack Microbenchmark
    # does not fail with `ERRORS (not suppressed): NOT-AOT-COMPILED`.
    subprocess.run(
        ["adb", "shell", "cmd", "package", "compile", "-m", "speed", "-f", MICROBENCHMARK_TEST_PACKAGE],
        check=True,
        timeout=120,
    )


def _run_prebuilt_microbenchmark(
    *,
    test_apk: Path,
    suppress_emulator_error: bool,
    disable_profiling: bool,
    smoke: bool,
    class_filter: Optional[str],
    log_path: Path,
    junit_dir: Path,
    additional_output_dir: Path,
    allure_dir: Path,
    diagnostics_dir: Path,
    repo_root: Path,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> Tuple[int, Optional[EmulatorBaseline]]:
    baseline: Optional[EmulatorBaseline] = None
    try:
        wait_for_device()
        install_microbenchmark_apk(test_apk=test_apk)
    except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
        print(f"ERROR: Failed to install prebuilt microbenchmark APK: {exc}", file=sys.stderr)
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
            label="microbenchmark-install-failure",
            reason=f"Prebuilt microbenchmark APK install failed: {exc}",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_dir,
            gradle_log=log_path if log_path.is_file() else None,
            junit_dir=junit_dir,
        )
        return 1, baseline

    cmd = build_am_instrument_command(
        suppress_emulator_error=suppress_emulator_error,
        disable_profiling=disable_profiling,
        smoke=smoke,
        class_filter=class_filter,
    )
    exit_code = 1
    log_text = ""
    parsed = InstrumentationParseResult(
        cases={},
        durations_seconds={},
        in_flight=(),
        final_code=None,
        result_summary="",
    )
    validation_error: Optional[str] = None
    for attempt in (1, 2):
        prepare_device()
        clean_device_benchmark_outputs(MICROBENCHMARK_DEVICE_MEDIA_DIRS)
        baseline = safe_capture_baseline()
        _clean_previous_outputs(repo_root)
        exit_code, log_text, parsed = stream_instrument_command(cmd, log_path=log_path, cwd=repo_root)
        validation_error = validate_instrument_result(exit_code, parsed)
        if validation_error is None:
            break
        if attempt == 1 and is_transient_adb_sync_error(log_text):
            print(
                "Transient ADB sync/offline error during microbenchmark (prebuilt APK); "
                "capturing emulator diagnostics, waiting for device, and retrying once.",
                file=sys.stderr,
            )
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"attempt-{attempt}-transient-adb-drop",
                reason=f"Transient ADB sync/offline error on attempt {attempt} ({validation_error})",
                baseline=baseline,
                wait_fn=wait_for_device,
                device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_dir,
                gradle_log=log_path,
                junit_dir=junit_dir,
            )
            continue
        break

    if parsed.cases:
        write_junit_xml(parsed, junit_dir / "TEST-microbenchmark.xml", suite_name="microbenchmark")

    if validation_error is not None:
        print(f"ERROR: Prebuilt microbenchmark failed: {validation_error}", file=sys.stderr)
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
            label="microbenchmark-instrumentation-failure",
            reason=f"Prebuilt microbenchmark failed: {validation_error}",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_dir,
            gradle_log=log_path,
            junit_dir=junit_dir,
        )
        publish_junit_to_allure(
            junit_dir,
            allure_dir,
            parent_suite="Android Microbenchmarks",
            framework="android-junit",
            tags=("android-microbenchmark",),
        )
        return 1, baseline

    failed = [item for item in parsed.cases.values() if item.status in ("failed", "broken")]
    if failed and all(is_transient_perfetto_failure(item.detail) for item in failed):
        retry_cases: List[Case] = [item.case for item in failed]
        publish_junit_to_allure(
            junit_dir,
            allure_dir,
            parent_suite="Android Microbenchmarks",
            framework="android-junit",
            tags=("android-microbenchmark",),
            attempt=0,
        )
        original_dir = additional_output_dir / "original"
        if original_dir.is_dir():
            shutil.rmtree(original_dir)
        initial_pull = pull_benchmark_outputs(
            MICROBENCHMARK_DEVICE_MEDIA_DIRS,
            original_dir,
            wait_fn=wait_for_device,
        )
        if initial_pull.failed:
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                label="microbenchmark-initial-partial-pull-failure",
                reason=f"Failed to pull {len(initial_pull.failed)} initial partial microbenchmark output file(s)",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_dir,
                gradle_log=log_path,
                junit_dir=junit_dir,
            )
            return 1, baseline

        all_recovered = True
        for case_idx, case in enumerate(retry_cases, start=1):
            cls, method = case
            case_name = f"{cls}.{method}"
            case_cmd = build_am_instrument_command(
                suppress_emulator_error=suppress_emulator_error,
                disable_profiling=disable_profiling,
                smoke=smoke,
                class_filter=f"{cls}#{method}",
            )
            case_output_dir = additional_output_dir / f"recovered-{case_idx}"

            def _run_attempt(
                retry_attempt: int,
                *,
                _case: Case = case,
                _case_idx: int = case_idx,
                _case_name: str = case_name,
                _case_cmd: List[str] = case_cmd,
                _case_output_dir: Path = case_output_dir,
            ) -> Optional[str]:
                reset_perfetto_on_device(sleep_fn=sleep_fn)
                prepare_device()
                clean_device_benchmark_outputs(MICROBENCHMARK_DEVICE_MEDIA_DIRS)
                if junit_dir.is_dir():
                    shutil.rmtree(junit_dir)
                attempt_log = (
                    log_path.parent / f"{log_path.stem}-retry-{_case_idx}-attempt-{retry_attempt}{log_path.suffix}"
                )
                a_code, _a_log, a_parsed = stream_instrument_command(_case_cmd, log_path=attempt_log, cwd=repo_root)
                a_err = validate_instrument_result(a_code, a_parsed, expected_single_case=_case)
                if a_err is not None:
                    return None
                write_junit_xml(a_parsed, junit_dir / "TEST-microbenchmark.xml", suite_name="microbenchmark")
                publish_junit_to_allure(
                    junit_dir,
                    allure_dir,
                    parent_suite="Android Microbenchmarks",
                    framework="android-junit",
                    tags=("android-microbenchmark",),
                    attempt=retry_attempt,
                )
                status = a_parsed.cases[_case].status
                if status == "passed":
                    if _case_output_dir.is_dir():
                        shutil.rmtree(_case_output_dir)
                    pull_res = pull_benchmark_outputs(
                        MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                        _case_output_dir,
                        wait_fn=wait_for_device,
                    )
                    if pull_res.failed:
                        if _case_output_dir.is_dir():
                            shutil.rmtree(_case_output_dir)
                        return None
                return status

            if not retry_case(case_name, _run_attempt):
                if case_output_dir.is_dir():
                    shutil.rmtree(case_output_dir)
                all_recovered = False

        return (0 if all_recovered else 1), baseline

    if failed:
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
            label="microbenchmark-test-failure",
            reason=f"{len(failed)} prebuilt microbenchmark case(s) failed",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_dir,
            gradle_log=log_path,
            junit_dir=junit_dir,
        )
        publish_junit_to_allure(
            junit_dir,
            allure_dir,
            parent_suite="Android Microbenchmarks",
            framework="android-junit",
            tags=("android-microbenchmark",),
        )
        return 1, baseline

    code = 0
    if not smoke:
        pull_result = pull_benchmark_outputs(
            MICROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir,
            wait_fn=wait_for_device,
        )
        if pull_result.pulled:
            print(f"Pulled {len(pull_result.pulled)} Jetpack Microbenchmark output file(s) via adb pull.")
        if pull_result.failed:
            for remote_path, detail in pull_result.failed:
                print(f"ERROR: Failed to pull microbenchmark output {remote_path}: {detail}", file=sys.stderr)
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                label="adb-pull-failure",
                reason=f"Failed to pull {len(pull_result.failed)} microbenchmark output file(s) via adb pull",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_dir,
                gradle_log=log_path,
                junit_dir=junit_dir,
            )
            code = 1

    publish_junit_to_allure(
        junit_dir,
        allure_dir,
        parent_suite="Android Microbenchmarks",
        framework="android-junit",
        tags=("android-microbenchmark",),
    )
    return code, baseline


def run_android_microbenchmark(
    extra_gradle_args: Sequence[str] = (),
    *,
    suppress_emulator_error: bool = True,
    disable_profiling: bool = True,
    disable_utp_additional_test_output: bool = True,
    smoke: bool = False,
    test_apk: Optional[Path] = None,
    class_filter: Optional[str] = None,
    trace_dir: Optional[Path] = None,
    repo_root: Path = Path("."),
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Acquire the VM-wide emulator lock, run microbenchmarks, collect Perfetto traces, and verify JSON output."""
    if test_apk is not None and not test_apk.is_file():
        print(f"ERROR: Missing microbenchmark test APK: {test_apk}", file=sys.stderr)
        return 1

    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        junit_dir = repo_root / MICROBENCHMARK_JUNIT_DIR
        additional_output_dir = repo_root / MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR
        allure_dir = repo_root / MICROBENCHMARK_ALLURE_DIR
        diagnostics_dir = diagnostics_dir_for(repo_root, MICROBENCHMARK_DIAGNOSTICS_SUITE)
        clean_diagnostics_dir(diagnostics_dir)

        if test_apk is not None:
            log_path = repo_root / MICROBENCHMARK_BUILD / "ci-microbenchmark/am-instrument.log"
            code, baseline = _run_prebuilt_microbenchmark(
                test_apk=test_apk,
                suppress_emulator_error=suppress_emulator_error,
                disable_profiling=disable_profiling,
                smoke=smoke,
                class_filter=class_filter,
                log_path=log_path,
                junit_dir=junit_dir,
                additional_output_dir=additional_output_dir,
                allure_dir=allure_dir,
                diagnostics_dir=diagnostics_dir,
                repo_root=repo_root,
                sleep_fn=sleep_fn,
            )
            if not smoke:
                resolved_trace_dir = (
                    trace_dir
                    if trace_dir is not None
                    else resolve_app_trace_dir(APP_TRACE_DIR_ENV, DEFAULT_APP_TRACE_DIR, repo_root)
                )
                traces = collect_benchmark_traces(additional_output_dir, resolved_trace_dir)
                if traces:
                    print(
                        f"Collected {len(traces)} Jetpack Microbenchmark Perfetto trace(s) into {resolved_trace_dir}."
                    )
            if code != 0:
                return code
            if smoke:
                print("Microbenchmark smoke mode (dryRunMode=true) passed; skipping JSON output check.")
                return 0
            json_files = find_benchmark_json_files(additional_output_dir)
            if not json_files:
                capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                    label="missing-json",
                    reason="am instrument (prebuilt APK) exited 0 without producing *-benchmarkData.json",
                    baseline=baseline,
                    device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=additional_output_dir,
                    gradle_log=log_path,
                    junit_dir=junit_dir,
                )
                print(
                    f"ERROR: am instrument (prebuilt APK) succeeded but produced no *-benchmarkData.json under "
                    f"{additional_output_dir}",
                    file=sys.stderr,
                )
                return 1
            print(f"Collected {len(json_files)} Jetpack Microbenchmark JSON output file(s).")
            return 0

        cmd = build_gradle_command(
            suppress_emulator_error=suppress_emulator_error,
            disable_profiling=disable_profiling,
            disable_utp_additional_test_output=disable_utp_additional_test_output,
            smoke=smoke,
            extra_gradle_args=extra_gradle_args,
        )
        log_path = repo_root / MICROBENCHMARK_BUILD / "ci-microbenchmark/gradle.log"
        baseline = None
        code = 1
        log_text = ""
        for attempt in (1, 2):
            prepare_device()
            if disable_utp_additional_test_output:
                clean_device_benchmark_outputs(MICROBENCHMARK_DEVICE_MEDIA_DIRS)
            baseline = safe_capture_baseline()
            _clean_previous_outputs(repo_root)
            log_path.parent.mkdir(parents=True, exist_ok=True)
            code, log_text = stream_command(cmd, log_path=log_path, cwd=repo_root)
            if code == 0:
                break
            if attempt == 1 and is_transient_adb_sync_error(log_text):
                print(
                    "Transient ADB sync/offline error during microbenchmark output pull; "
                    "capturing emulator diagnostics, waiting for device, and retrying once.",
                    file=sys.stderr,
                )
                capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                    label=f"attempt-{attempt}-transient-adb-drop",
                    reason=f"Transient ADB sync/offline error on attempt {attempt} (exit {code})",
                    baseline=baseline,
                    wait_fn=wait_for_device,
                    device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=additional_output_dir,
                    gradle_log=log_path,
                    junit_dir=junit_dir,
                )
                continue
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"attempt-{attempt}-failure",
                reason=f"{MICROBENCHMARK_TASK} failed on attempt {attempt} (exit {code})",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_dir,
                gradle_log=log_path,
                junit_dir=junit_dir,
            )
            break

        outputs_and_allure_handled = False
        if code != 0:
            retry_cases = find_retryable_perfetto_failures(
                task_name=MICROBENCHMARK_TASK,
                log_text=log_text,
                code=code,
                junit_dir=junit_dir,
            )
            if retry_cases:
                code = retry_transient_perfetto_failures(
                    retry_cases=retry_cases,
                    phase_label="microbenchmark",
                    task_name=MICROBENCHMARK_TASK,
                    base_cmd=cmd,
                    log_path=log_path,
                    junit_dir=junit_dir,
                    additional_output_dir=additional_output_dir,
                    allure_dir=allure_dir,
                    parent_suite="Android Microbenchmarks",
                    framework="android-junit",
                    tags=("android-microbenchmark",),
                    disable_utp_additional_test_output=disable_utp_additional_test_output,
                    repo_root=repo_root,
                    stream_fn=stream_command,
                    prepare_device_fn=prepare_device,
                    clean_device_fn=lambda: clean_device_benchmark_outputs(MICROBENCHMARK_DEVICE_MEDIA_DIRS),
                    pull_fn=lambda dest: pull_benchmark_outputs(
                        MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                        dest,
                        wait_fn=wait_for_device,
                    ),
                    capture_diagnostics_fn=lambda label, reason, diag_log: capture_failure_diagnostics(
                        diagnostics_dir=diagnostics_dir,
                        suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                        label=label,
                        reason=reason,
                        baseline=baseline,
                        wait_timeout_seconds=15,
                        device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                        additional_output_dir=additional_output_dir,
                        gradle_log=diag_log,
                        junit_dir=junit_dir,
                    ),
                    reset_perfetto_fn=reset_perfetto_on_device,
                    sleep_fn=sleep_fn,
                )
                outputs_and_allure_handled = True

        if not outputs_and_allure_handled:
            if code == 0 and disable_utp_additional_test_output and not smoke:
                pull_result = pull_benchmark_outputs(
                    MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir,
                    wait_fn=wait_for_device,
                )
                if pull_result.pulled:
                    print(
                        f"Pulled {len(pull_result.pulled)} Jetpack Microbenchmark output file(s) via adb pull.",
                    )
                if pull_result.failed:
                    for remote_path, detail in pull_result.failed:
                        print(
                            f"ERROR: Failed to pull microbenchmark output {remote_path}: {detail}",
                            file=sys.stderr,
                        )
                    capture_failure_diagnostics(
                        diagnostics_dir=diagnostics_dir,
                        suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                        label="adb-pull-failure",
                        reason=f"Failed to pull {len(pull_result.failed)} microbenchmark output file(s) via adb pull",
                        baseline=baseline,
                        wait_timeout_seconds=15,
                        device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                        additional_output_dir=additional_output_dir,
                        gradle_log=log_path,
                        junit_dir=junit_dir,
                    )
                    code = 1
            publish_junit_to_allure(
                junit_dir,
                allure_dir,
                parent_suite="Android Microbenchmarks",
                framework="android-junit",
                tags=("android-microbenchmark",),
            )
        if not smoke:
            resolved_trace_dir = (
                trace_dir
                if trace_dir is not None
                else resolve_app_trace_dir(APP_TRACE_DIR_ENV, DEFAULT_APP_TRACE_DIR, repo_root)
            )
            traces = collect_benchmark_traces(
                additional_output_dir,
                resolved_trace_dir,
            )
            if traces:
                print(f"Collected {len(traces)} Jetpack Microbenchmark Perfetto trace(s) into {resolved_trace_dir}.")
        if code != 0:
            return code
        if smoke:
            print("Microbenchmark smoke mode (dryRunMode=true) passed; skipping JSON output check.")
            return 0
        json_files = find_benchmark_json_files(additional_output_dir)
        if not json_files:
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MICROBENCHMARK_DIAGNOSTICS_SUITE,
                label="missing-json",
                reason=f"{MICROBENCHMARK_TASK} exited 0 without producing *-benchmarkData.json",
                baseline=baseline,
                device_media_dirs=MICROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_dir,
                gradle_log=log_path,
                junit_dir=junit_dir,
            )
            print(
                f"ERROR: {MICROBENCHMARK_TASK} succeeded but produced no *-benchmarkData.json under "
                f"{additional_output_dir}",
                file=sys.stderr,
            )
            return 1
        print(f"Collected {len(json_files)} Jetpack Microbenchmark JSON output file(s).")
        return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--no-suppress-emulator",
        action="store_true",
        help="Do not pass androidx.benchmark.suppressErrors=EMULATOR (for physical devices).",
    )
    parser.add_argument(
        "--enable-profiling",
        action="store_true",
        help="Allow default Jetpack Benchmark profiling instead of passing profiling.mode=None.",
    )
    parser.add_argument(
        "--use-utp-output-pull",
        action="store_true",
        help="Let UTP pull additional test outputs via ddmlib instead of post-run native adb pull.",
    )
    parser.add_argument(
        "--test-apk",
        type=Path,
        default=None,
        help="Prebuilt :microbenchmark:releaseAndroidTest APK to run via `adb shell am instrument` (skips Gradle).",
    )
    parser.add_argument(
        "--class-filter",
        default=None,
        help="Comma-separated AndroidJUnitRunner class filter (used in prebuilt-APK mode).",
    )
    parser.add_argument(
        "--smoke",
        action="store_true",
        help=(
            "Run Jetpack Microbenchmark in single-iteration dryRunMode "
            "(verifies correctness without timing/JSON output)."
        ),
    )
    parser.add_argument(
        "--trace-dir",
        type=Path,
        default=None,
        help="Directory where collected Microbenchmark Perfetto traces are copied.",
    )
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    return run_android_microbenchmark(
        extra_gradle_args=extra,
        suppress_emulator_error=not args.no_suppress_emulator,
        disable_profiling=not args.enable_profiling,
        disable_utp_additional_test_output=not args.use_utp_output_pull,
        smoke=args.smoke,
        test_apk=args.test_apk,
        class_filter=args.class_filter,
        trace_dir=args.trace_dir,
    )
