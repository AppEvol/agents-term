"""Forward CI Docker VM ports into the Android emulator, record a Perfetto trace, and run E2E tests."""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

from infra.process import acquire_file_lock, stream_command
from infra.retry import retry_case
from infra.runners.android_benchmark_retries import Case, publish_junit_to_allure
from infra.runners.android_instrument import (
    InstrumentationParseResult,
    build_instrument_command,
    install_prebuilt_apks,
    stream_instrument_command,
    validate_instrument_result,
    write_junit_xml,
)
from infra.runners.android_microbenchmark import EMULATOR_LOCK_NAME, is_transient_adb_sync_error, wait_for_device
from infra.runners.android_perfetto import AndroidPerfettoRecorder, resolve_app_trace_dir
from infra.runners.android_retries import run_suite_locked
from infra.runners.emulator_diagnostics import (
    capture_failure_diagnostics,
    clean_diagnostics_dir,
    diagnostics_dir_for,
    safe_capture_baseline,
)

E2E_DIAGNOSTICS_SUITE = "android-e2e"
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/android-e2e")
TRACE_FILENAME = "android-e2e.pftrace"
DEBUG_APP_PACKAGE = "com.appevol.agentsterm.debug"
DEBUG_TEST_PACKAGE = "com.appevol.agentsterm.debug.test"
DEBUG_TEST_RUNNER = f"{DEBUG_TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"
E2E_ALLURE_DIR = Path("allure-results/android-e2e")
E2E_ATTEMPTS_DIR = Path("android/app/build/ci-test-attempts/android-e2e")

REQUIRED_ADB_COMMANDS: Tuple[Tuple[str, ...], ...] = (
    ("adb", "reverse", "tcp:2222", "tcp:2222"),
    ("adb", "reverse", "tcp:7591", "tcp:7591"),
)

# Prevent system crash/ANR dialogs and lock-screen overlays from stealing window focus.
BEST_EFFORT_ADB_COMMANDS: Tuple[Tuple[str, ...], ...] = (
    ("adb", "shell", "settings", "put", "global", "hide_error_dialogs", "1"),
    ("adb", "shell", "settings", "put", "secure", "anr_show_background", "0"),
    ("adb", "shell", "wm", "dismiss-keyguard"),
)

DEFAULT_INSTRUMENTATION_RUNNER_ARGS: Dict[str, str] = {
    "realVmSshHost": "127.0.0.1",
    "realVmSshPort": "2222",
    "realVmSshUser": "vmuser",
    "realVmSshPass": "agentsterm-e2e-pass",
    "realVmDaemonPort": "7591",
}

DEFAULT_INSTRUMENTATION_ARGS: Tuple[str, ...] = tuple(
    f"-Pandroid.testInstrumentationRunnerArguments.{key}={value}"
    for key, value in DEFAULT_INSTRUMENTATION_RUNNER_ARGS.items()
)


def prepare_emulator() -> None:
    """Configure ADB reverse tunnels and suppress system dialogs on the connected emulator."""
    for cmd in REQUIRED_ADB_COMMANDS:
        subprocess.run(list(cmd), check=True)
    for cmd in BEST_EFFORT_ADB_COMMANDS:
        subprocess.run(list(cmd), check=False)


def build_e2e_assemble_command(extra_gradle_args: Sequence[str] = ()) -> List[str]:
    """Build the Gradle command that assembles `:app:debug` and its `androidTest` APK."""
    return [
        "gradle",
        "--console=plain",
        "--stacktrace",
        ":app:assembleDebug",
        ":app:assembleDebugAndroidTest",
        *extra_gradle_args,
    ]


def build_e2e_am_instrument_command(
    *,
    class_filter: Optional[str] = None,
    not_class_filter: Optional[str] = None,
) -> List[str]:
    """Build ``adb shell am instrument -w -r`` for prebuilt `:app:debug` + `:app:debugAndroidTest` APKs."""
    return build_instrument_command(
        DEBUG_TEST_RUNNER,
        args=DEFAULT_INSTRUMENTATION_RUNNER_ARGS,
        class_filter=class_filter,
        not_class_filter=not_class_filter,
    )


def install_e2e_apks(*, app_apk: Path, test_apk: Path) -> None:
    """Clean-install prebuilt `:app:debug` and `:app:debugAndroidTest` APKs."""
    install_prebuilt_apks(
        packages_to_uninstall=(DEBUG_APP_PACKAGE, DEBUG_TEST_PACKAGE),
        apk_paths=(app_apk, test_apk),
    )


def _run_prebuilt_e2e_locked(
    *,
    app_apk: Path,
    test_apk: Path,
    class_filter: Optional[str],
    not_class_filter: Optional[str],
    repo_root: Path,
) -> bool:
    """Install prebuilt E2E APKs and execute tests via ``am instrument`` with isolated retries."""
    attempts_dir = repo_root / E2E_ATTEMPTS_DIR
    allure_dir = repo_root / E2E_ALLURE_DIR
    for path in (attempts_dir, allure_dir):
        if path.is_dir():
            shutil.rmtree(path)

    wait_for_device()
    install_e2e_apks(app_apk=app_apk, test_apk=test_apk)

    cmd = build_e2e_am_instrument_command(
        class_filter=class_filter,
        not_class_filter=not_class_filter,
    )
    initial_stage = attempts_dir / "initial"
    initial_results = initial_stage / "results"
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
        if initial_stage.is_dir():
            shutil.rmtree(initial_stage)
        exit_code, log_text, parsed = stream_instrument_command(
            cmd,
            log_path=initial_stage / "am-instrument.log",
            cwd=repo_root,
        )
        validation_error = validate_instrument_result(exit_code, parsed)
        if validation_error is None:
            break
        if attempt == 1 and is_transient_adb_sync_error(log_text):
            print(
                "Transient ADB sync/offline error during android-e2e (prebuilt APK); "
                "waiting for device and retrying once.",
                file=sys.stderr,
            )
            wait_for_device()
            continue
        break
    if parsed.cases:
        write_junit_xml(parsed, initial_results / "TEST-android-e2e.xml", suite_name="android-e2e")
        publish_junit_to_allure(
            initial_results,
            allure_dir,
            parent_suite="Android Instrumented E2E",
            framework="android-junit",
            tags=("android-e2e",),
            attempt=0,
        )
    if validation_error is not None:
        print(f"ERROR: Prebuilt android-e2e run invalid: {validation_error}", file=sys.stderr)
        return False

    failed_cases: List[Case] = [
        case for case, item in sorted(parsed.cases.items()) if item.status in ("failed", "broken")
    ]
    if not failed_cases:
        return True

    all_recovered = True
    for case_idx, case in enumerate(failed_cases, start=1):
        cls, method = case
        case_name = f"{cls}.{method}"
        case_cmd = build_e2e_am_instrument_command(class_filter=f"{cls}#{method}")

        def _run_attempt(
            attempt: int,
            *,
            _case: Case = case,
            _case_idx: int = case_idx,
            _case_cmd: List[str] = case_cmd,
        ) -> Optional[str]:
            stage = attempts_dir / f"retry-{_case_idx}-attempt-{attempt}"
            results_dir = stage / "results"
            a_code, _a_log, a_parsed = stream_instrument_command(
                _case_cmd,
                log_path=stage / "am-instrument.log",
                cwd=repo_root,
            )
            a_err = validate_instrument_result(a_code, a_parsed, expected_single_case=_case)
            if a_err is not None:
                return None
            write_junit_xml(a_parsed, results_dir / "TEST-android-e2e.xml", suite_name="android-e2e")
            publish_junit_to_allure(
                results_dir,
                allure_dir,
                parent_suite="Android Instrumented E2E",
                framework="android-junit",
                tags=("android-e2e",),
                attempt=attempt,
            )
            return a_parsed.cases[_case].status

        if not retry_case(case_name, _run_attempt):
            all_recovered = False
    return all_recovered


def run_android_e2e(
    extra_gradle_args: Sequence[str] = (),
    *,
    build_only: bool = False,
    app_apk: Optional[Path] = None,
    test_apk: Optional[Path] = None,
    class_filter: Optional[str] = None,
    not_class_filter: Optional[str] = None,
    record_perfetto: bool = True,
    trace_dir: Optional[Path] = None,
    trace_filename: str = TRACE_FILENAME,
    repo_root: Path = Path("."),
) -> int:
    """Prepare the emulator, record an Android Perfetto trace, and run the locked android-e2e suite."""
    if (app_apk is None) != (test_apk is None):
        print("ERROR: --app-apk and --test-apk must be provided together", file=sys.stderr)
        return 2
    use_prebuilt = app_apk is not None and test_apk is not None
    if build_only and use_prebuilt:
        print("ERROR: --build-only cannot be combined with --app-apk/--test-apk", file=sys.stderr)
        return 2
    if use_prebuilt:
        assert app_apk is not None and test_apk is not None
        for apk_path, label in ((app_apk, "debug app APK"), (test_apk, "debug androidTest APK")):
            if not apk_path.is_file():
                print(f"ERROR: Missing {label}: {apk_path}", file=sys.stderr)
                return 1

    if build_only:
        log_path = repo_root / "android/app/build/ci-android-e2e/gradle-assemble.log"
        log_path.parent.mkdir(parents=True, exist_ok=True)
        code, _ = stream_command(
            build_e2e_assemble_command(extra_gradle_args),
            log_path=log_path,
            cwd=repo_root,
        )
        return code

    diagnostics_dir = diagnostics_dir_for(repo_root, E2E_DIAGNOSTICS_SUITE)
    clean_diagnostics_dir(diagnostics_dir)
    gradle_args = [*DEFAULT_INSTRUMENTATION_ARGS, *extra_gradle_args]
    resolved_trace_dir = (
        trace_dir
        if trace_dir is not None
        else resolve_app_trace_dir(APP_TRACE_DIR_ENV, DEFAULT_APP_TRACE_DIR, repo_root)
    )
    try:
        prepare_emulator()
    except subprocess.CalledProcessError as exc:
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=E2E_DIAGNOSTICS_SUITE,
            label="prepare-failed",
            reason=f"prepare_emulator failed (exit {exc.returncode})",
            baseline=None,
            wait_timeout_seconds=15,
        )
        raise
    baseline = safe_capture_baseline()
    with AndroidPerfettoRecorder(
        output_path=resolved_trace_dir / trace_filename,
        enabled=record_perfetto,
    ):
        if use_prebuilt:
            assert app_apk is not None and test_apk is not None
            with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
                passed = _run_prebuilt_e2e_locked(
                    app_apk=app_apk,
                    test_apk=test_apk,
                    class_filter=class_filter,
                    not_class_filter=not_class_filter,
                    repo_root=repo_root,
                )
        else:
            passed = run_suite_locked("android-e2e", gradle_args)
    if passed:
        return 0
    capture_failure_diagnostics(
        diagnostics_dir=diagnostics_dir,
        suite=E2E_DIAGNOSTICS_SUITE,
        label="e2e-failure",
        reason="android-e2e suite failed",
        baseline=baseline,
        wait_timeout_seconds=15,
    )
    return 1


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--build-only",
        action="store_true",
        help="Assemble :app:debug and :app:debugAndroidTest APKs without touching the emulator.",
    )
    parser.add_argument(
        "--app-apk",
        type=Path,
        default=None,
        help="Prebuilt :app:debug APK to run via `adb shell am instrument` (skips Gradle).",
    )
    parser.add_argument(
        "--test-apk",
        type=Path,
        default=None,
        help="Prebuilt :app:debugAndroidTest APK to run via `adb shell am instrument` (skips Gradle).",
    )
    parser.add_argument(
        "--class-filter",
        default=None,
        help="Comma-separated AndroidJUnitRunner class filter (used in prebuilt-APK mode).",
    )
    parser.add_argument(
        "--not-class-filter",
        default=None,
        help="Comma-separated AndroidJUnitRunner notClass exclusion filter (used in prebuilt-APK mode).",
    )
    parser.add_argument(
        "--no-perfetto",
        action="store_true",
        help="Disable Android Perfetto trace recording during the E2E run.",
    )
    parser.add_argument(
        "--trace-dir",
        type=Path,
        default=None,
        help="Directory for the pulled Android Perfetto trace (defaults to APP_TRACE_DIR or app-traces/android-e2e).",
    )
    parser.add_argument(
        "--trace-filename",
        default=TRACE_FILENAME,
        help=f"Output Perfetto trace filename (default: {TRACE_FILENAME}).",
    )
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    try:
        return run_android_e2e(
            extra,
            build_only=args.build_only,
            app_apk=args.app_apk,
            test_apk=args.test_apk,
            class_filter=args.class_filter,
            not_class_filter=args.not_class_filter,
            record_perfetto=not args.no_perfetto,
            trace_dir=args.trace_dir,
            trace_filename=args.trace_filename,
        )
    except subprocess.CalledProcessError as exc:
        return exc.returncode or 1
