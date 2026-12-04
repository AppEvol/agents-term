"""Run Jetpack Macrobenchmark instrumentation tests and emit Allure, JSON, and Perfetto trace outputs."""

from __future__ import annotations

import argparse
import shutil
import sys
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

from infra.ci.benchmarks import find_benchmark_json_files
from infra.process import acquire_file_lock, stream_command
from infra.reporters.junit_converter import convert_junit_xml
from infra.runners.android_benchmark_outputs import (
    clean_device_benchmark_outputs,
    pull_benchmark_outputs,
)
from infra.runners.android_microbenchmark import (
    EMULATOR_LOCK_NAME,
    is_transient_adb_sync_error,
    prepare_device,
    wait_for_device,
)
from infra.runners.android_perfetto import collect_benchmark_traces, resolve_app_trace_dir
from infra.runners.emulator_diagnostics import (
    EmulatorBaseline,
    capture_failure_diagnostics,
    clean_diagnostics_dir,
    diagnostics_dir_for,
    safe_capture_baseline,
)

MACROBENCHMARK_TASK = ":macrobenchmark:connectedBenchmarkAndroidTest"
MACROBENCHMARK_BUILD = Path("android/benchmarks/macro/build")
MACROBENCHMARK_JUNIT_DIR = MACROBENCHMARK_BUILD / "outputs/androidTest-results/connected"
MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR = MACROBENCHMARK_BUILD / "outputs/connected_android_test_additional_output"
MACROBENCHMARK_ALLURE_DIR = Path("allure-results/android-macrobenchmark")
MACROBENCHMARK_DIAGNOSTICS_SUITE = "android-macrobenchmark"
MACROBENCHMARK_DEVICE_MEDIA_DIRS: Tuple[str, ...] = ("/sdcard/Android/media/com.appevol.agentsterm.macrobenchmark",)
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/macrobenchmark")
DEFAULT_SUPPRESSED_ERRORS = "EMULATOR,LOW-BATTERY"


def _clean_previous_outputs(repo_root: Path) -> None:
    for rel in (
        MACROBENCHMARK_JUNIT_DIR,
        MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
        MACROBENCHMARK_ALLURE_DIR,
    ):
        target = repo_root / rel
        if target.is_dir():
            shutil.rmtree(target)


def _publish_allure_results(junit_dir: Path, allure_dir: Path) -> int:
    if not junit_dir.is_dir():
        return 0
    reports = sorted(junit_dir.rglob("TEST-*.xml"))
    if not reports:
        return 0
    allure_dir.mkdir(parents=True, exist_ok=True)
    count = 0
    for report in reports:
        count += convert_junit_xml(
            input_path=report,
            output_dir=allure_dir,
            parent_suite="Android Macrobenchmarks",
            framework="android-junit",
            tags=["android-macrobenchmark"],
        )
    return count


def build_gradle_command(
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    enable_full_tracing: bool = True,
    disable_utp_additional_test_output: bool = True,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for running `:macrobenchmark:connectedBenchmarkAndroidTest`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", MACROBENCHMARK_TASK, "--rerun"]
    if disable_utp_additional_test_output:
        cmd.append("-Pagentsterm.disableUtpAdditionalTestOutput=true")
        # Keep the test APK installed after UTP finishes so Android does not wipe
        # `/sdcard/Android/media/<test-package>` before post-run `adb pull` runs.
        cmd.append("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
    if suppress_errors:
        cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors={suppress_errors}")
    if enable_full_tracing:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.fullTracing.enable=true")
    cmd.extend(extra_gradle_args)
    return cmd


def run_android_macrobenchmark(
    extra_gradle_args: Sequence[str] = (),
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    enable_full_tracing: bool = True,
    disable_utp_additional_test_output: bool = True,
    trace_dir: Optional[Path] = None,
    repo_root: Path = Path("."),
) -> int:
    """Acquire the VM-wide emulator lock, run macrobenchmarks, collect Perfetto traces, and verify JSON output."""
    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        cmd = build_gradle_command(
            suppress_errors=suppress_errors,
            enable_full_tracing=enable_full_tracing,
            disable_utp_additional_test_output=disable_utp_additional_test_output,
            extra_gradle_args=extra_gradle_args,
        )
        log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/gradle.log"
        diagnostics_dir = diagnostics_dir_for(repo_root, MACROBENCHMARK_DIAGNOSTICS_SUITE)
        clean_diagnostics_dir(diagnostics_dir)
        baseline: Optional[EmulatorBaseline] = None
        code = 1
        for attempt in (1, 2):
            prepare_device()
            if disable_utp_additional_test_output:
                clean_device_benchmark_outputs(MACROBENCHMARK_DEVICE_MEDIA_DIRS)
            baseline = safe_capture_baseline()
            _clean_previous_outputs(repo_root)
            log_path.parent.mkdir(parents=True, exist_ok=True)
            code, log_text = stream_command(cmd, log_path=log_path, cwd=repo_root)
            if code == 0:
                break
            if attempt == 1 and is_transient_adb_sync_error(log_text):
                print(
                    "Transient ADB sync/offline error during macrobenchmark output pull; "
                    "capturing emulator diagnostics, waiting for device, and retrying once.",
                    file=sys.stderr,
                )
                capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                    label=f"attempt-{attempt}-transient-adb-drop",
                    reason=f"Transient ADB sync/offline error on attempt {attempt} (exit {code})",
                    baseline=baseline,
                    wait_fn=wait_for_device,
                    device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                    gradle_log=log_path,
                    junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                )
                continue
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"attempt-{attempt}-failure",
                reason=f"{MACROBENCHMARK_TASK} failed on attempt {attempt} (exit {code})",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            break
        if code == 0 and disable_utp_additional_test_output:
            pull_result = pull_benchmark_outputs(
                MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                wait_fn=wait_for_device,
            )
            if pull_result.pulled:
                print(
                    f"Pulled {len(pull_result.pulled)} Jetpack Macrobenchmark output file(s) via adb pull.",
                )
            if pull_result.failed:
                for remote_path, detail in pull_result.failed:
                    print(
                        f"ERROR: Failed to pull macrobenchmark output {remote_path}: {detail}",
                        file=sys.stderr,
                    )
                capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                    label="adb-pull-failure",
                    reason=f"Failed to pull {len(pull_result.failed)} macrobenchmark output file(s) via adb pull",
                    baseline=baseline,
                    wait_timeout_seconds=15,
                    device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                    gradle_log=log_path,
                    junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                )
                code = 1
        _publish_allure_results(
            repo_root / MACROBENCHMARK_JUNIT_DIR,
            repo_root / MACROBENCHMARK_ALLURE_DIR,
        )
        resolved_trace_dir = (
            trace_dir
            if trace_dir is not None
            else resolve_app_trace_dir(APP_TRACE_DIR_ENV, DEFAULT_APP_TRACE_DIR, repo_root)
        )
        traces = collect_benchmark_traces(
            repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
            resolved_trace_dir,
        )
        if traces:
            print(f"Collected {len(traces)} Jetpack Macrobenchmark Perfetto trace(s) into {resolved_trace_dir}.")
        if code != 0:
            return code
        json_files = find_benchmark_json_files(repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR)
        if not json_files:
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label="missing-json",
                reason=f"{MACROBENCHMARK_TASK} exited 0 without producing *-benchmarkData.json",
                baseline=baseline,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            print(
                f"ERROR: {MACROBENCHMARK_TASK} succeeded but produced no *-benchmarkData.json under "
                f"{repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR}",
                file=sys.stderr,
            )
            return 1
        print(f"Collected {len(json_files)} Jetpack Macrobenchmark JSON output file(s).")
        return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--no-suppress-emulator",
        action="store_true",
        help="Do not pass androidx.benchmark.suppressErrors (for clock-locked physical devices).",
    )
    parser.add_argument(
        "--suppress-errors",
        default=DEFAULT_SUPPRESSED_ERRORS,
        help="Comma-separated Jetpack Benchmark suppressErrors tokens (default: EMULATOR,LOW-BATTERY).",
    )
    parser.add_argument(
        "--no-full-tracing",
        action="store_true",
        help="Disable androidx.benchmark.fullTracing.enable (Compose / Perfetto SDK tracing).",
    )
    parser.add_argument(
        "--use-utp-output-pull",
        action="store_true",
        help="Let UTP pull additional test outputs via ddmlib instead of post-run native adb pull.",
    )
    parser.add_argument(
        "--trace-dir",
        type=Path,
        default=None,
        help="Directory where collected Macrobenchmark Perfetto traces are copied.",
    )
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    suppress_errors = "" if args.no_suppress_emulator else args.suppress_errors
    return run_android_macrobenchmark(
        extra_gradle_args=extra,
        suppress_errors=suppress_errors,
        enable_full_tracing=not args.no_full_tracing,
        disable_utp_additional_test_output=not args.use_utp_output_pull,
        trace_dir=args.trace_dir,
    )
