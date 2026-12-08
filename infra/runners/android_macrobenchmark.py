"""Run Jetpack Macrobenchmark instrumentation tests and emit Allure, JSON, baseline profiles, and Perfetto traces."""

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
from infra.runners.android_benchmark_outputs import (
    BENCHMARK_OUTPUT_SUFFIXES,
    BENCHMARK_PROFILE_SUFFIXES,
    clean_device_benchmark_outputs,
    pull_benchmark_outputs,
)
from infra.runners.android_benchmark_retries import (
    find_retryable_perfetto_failures,
    publish_junit_to_allure,
    reset_perfetto_on_device,
    retry_transient_perfetto_failures,
)
from infra.runners.android_microbenchmark import (
    EMULATOR_LOCK_NAME,
    is_transient_adb_sync_error,
    prepare_device,
    wait_for_device,
)
from infra.runners.android_perfetto import collect_benchmark_traces, resolve_app_trace_dir
from infra.runners.baseline_profile import (
    StagedBaselineProfiles,
    stage_baseline_profiles,
)
from infra.runners.emulator_diagnostics import (
    EmulatorBaseline,
    capture_failure_diagnostics,
    clean_diagnostics_dir,
    diagnostics_dir_for,
    safe_capture_baseline,
)

BASELINE_PROFILE_TASK = ":macrobenchmark:connectedBenchmarkProfileAndroidTest"
BASELINE_PROFILE_TEST_CLASS = "com.appevol.agentsterm.macrobenchmark.BaselineProfileGenerator"
MACROBENCHMARK_TASK = ":macrobenchmark:connectedBenchmarkAndroidTest"
TARGET_APP_PACKAGE = "com.appevol.agentsterm"

MACROBENCHMARK_BUILD = Path("android/benchmarks/macro/build")
MACROBENCHMARK_JUNIT_DIR = MACROBENCHMARK_BUILD / "outputs/androidTest-results/connected"
MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR = MACROBENCHMARK_BUILD / "outputs/connected_android_test_additional_output"
MACROBENCHMARK_ALLURE_DIR = Path("allure-results/android-macrobenchmark")
MACROBENCHMARK_DIAGNOSTICS_SUITE = "android-macrobenchmark"
MACROBENCHMARK_DEVICE_MEDIA_DIRS: Tuple[str, ...] = ("/sdcard/Android/media/com.appevol.agentsterm.macrobenchmark",)
STAGED_BASELINE_PROFILE_DIR = Path("android/app/build/generated/ci-baseline-profile")
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/macrobenchmark")
DEFAULT_SUPPRESSED_ERRORS = "EMULATOR,LOW-BATTERY"

_RUNNER_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.class="
_RUNNER_NOT_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.notClass="


def _remove_dir_if_exists(path: Path) -> None:
    if path.is_dir():
        shutil.rmtree(path)


def _clean_all_outputs(repo_root: Path, *, staged_profile_dir: Optional[Path]) -> None:
    for rel in (
        MACROBENCHMARK_JUNIT_DIR,
        MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
        MACROBENCHMARK_ALLURE_DIR,
    ):
        _remove_dir_if_exists(repo_root / rel)
    if staged_profile_dir is not None:
        _remove_dir_if_exists(staged_profile_dir)


def _uninstall_target_package(package_name: str = TARGET_APP_PACKAGE) -> None:
    """Best-effort uninstall between unminified profile-gen and minified benchmark APKs."""
    try:
        subprocess.run(
            ["adb", "uninstall", package_name],
            capture_output=True,
            text=True,
            check=False,
            timeout=30,
        )
    except (OSError, subprocess.TimeoutExpired):
        pass


def build_baseline_profile_gradle_command(
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    disable_utp_additional_test_output: bool = True,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for generating unobfuscated profiles against `:app:benchmarkProfile`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", BASELINE_PROFILE_TASK, "--rerun"]
    if disable_utp_additional_test_output:
        cmd.append("-Pagentsterm.disableUtpAdditionalTestOutput=true")
        cmd.append("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
    if suppress_errors:
        cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors={suppress_errors}")
    cmd.append(f"{_RUNNER_CLASS_ARG_PREFIX}{BASELINE_PROFILE_TEST_CLASS}")
    cmd.extend(
        arg
        for arg in extra_gradle_args
        if not arg.startswith(_RUNNER_CLASS_ARG_PREFIX) and not arg.startswith(_RUNNER_NOT_CLASS_ARG_PREFIX)
    )
    return cmd


def build_gradle_command(
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    enable_full_tracing: bool = True,
    disable_utp_additional_test_output: bool = True,
    baseline_profile_dir: Optional[Path] = None,
    exclude_baseline_profile_generator: bool = True,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for running `:macrobenchmark:connectedBenchmarkAndroidTest`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", MACROBENCHMARK_TASK, "--rerun"]
    if disable_utp_additional_test_output:
        cmd.append("-Pagentsterm.disableUtpAdditionalTestOutput=true")
        # Keep the test APK installed after UTP finishes so Android does not wipe
        # `/sdcard/Android/media/<test-package>` before post-run `adb pull` runs.
        cmd.append("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
    if baseline_profile_dir is not None:
        cmd.append(f"-Pagentsterm.baselineProfileDir={baseline_profile_dir}")
    if suppress_errors:
        cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors={suppress_errors}")
    if enable_full_tracing:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.fullTracing.enable=true")
    has_explicit_class_filter = any(arg.startswith(_RUNNER_CLASS_ARG_PREFIX) for arg in extra_gradle_args)
    if exclude_baseline_profile_generator and not has_explicit_class_filter:
        cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.notClass={BASELINE_PROFILE_TEST_CLASS}")
    cmd.extend(extra_gradle_args)
    return cmd


def _run_gradle_phase(
    *,
    phase_name: str,
    task_name: str,
    cmd: Sequence[str],
    log_path: Path,
    junit_subdir: Path,
    additional_output_subdir: Path,
    allure_dir: Path,
    diagnostics_dir: Path,
    disable_utp_additional_test_output: bool,
    pull_suffixes: Sequence[str],
    repo_root: Path,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> Tuple[int, Optional[EmulatorBaseline]]:
    baseline: Optional[EmulatorBaseline] = None
    code = 1
    log_text = ""
    for attempt in (1, 2):
        prepare_device()
        if disable_utp_additional_test_output:
            clean_device_benchmark_outputs(MACROBENCHMARK_DEVICE_MEDIA_DIRS)
        baseline = safe_capture_baseline()
        _remove_dir_if_exists(junit_subdir)
        _remove_dir_if_exists(additional_output_subdir)
        log_path.parent.mkdir(parents=True, exist_ok=True)
        code, log_text = stream_command(cmd, log_path=log_path, cwd=repo_root)
        if code == 0:
            break
        if attempt == 1 and is_transient_adb_sync_error(log_text):
            print(
                f"Transient ADB sync/offline error during {phase_name}; "
                "capturing emulator diagnostics, waiting for device, and retrying once.",
                file=sys.stderr,
            )
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"{phase_name}-attempt-{attempt}-transient-adb-drop",
                reason=f"Transient ADB sync/offline error during {phase_name} on attempt {attempt} (exit {code})",
                baseline=baseline,
                wait_fn=wait_for_device,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_subdir,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            continue
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
            label=f"{phase_name}-attempt-{attempt}-failure",
            reason=f"{task_name} failed on attempt {attempt} (exit {code})",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_subdir,
            gradle_log=log_path,
            junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
        )
        break

    if code != 0:
        retry_cases = find_retryable_perfetto_failures(
            task_name=task_name,
            log_text=log_text,
            code=code,
            junit_dir=junit_subdir,
        )
        if retry_cases:
            code = retry_transient_perfetto_failures(
                retry_cases=retry_cases,
                phase_label=phase_name,
                task_name=task_name,
                base_cmd=cmd,
                log_path=log_path,
                junit_dir=junit_subdir,
                additional_output_dir=additional_output_subdir,
                allure_dir=allure_dir,
                parent_suite="Android Macrobenchmarks",
                framework="android-junit",
                tags=("android-macrobenchmark",),
                disable_utp_additional_test_output=disable_utp_additional_test_output,
                repo_root=repo_root,
                stream_fn=stream_command,
                prepare_device_fn=prepare_device,
                clean_device_fn=lambda: clean_device_benchmark_outputs(MACROBENCHMARK_DEVICE_MEDIA_DIRS),
                pull_fn=lambda dest: pull_benchmark_outputs(
                    MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                    dest,
                    suffixes=pull_suffixes,
                    wait_fn=wait_for_device,
                ),
                capture_diagnostics_fn=lambda label, reason, diag_log: capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                    label=label,
                    reason=reason,
                    baseline=baseline,
                    wait_timeout_seconds=15,
                    device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=additional_output_subdir,
                    gradle_log=diag_log,
                    junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                ),
                reset_perfetto_fn=reset_perfetto_on_device,
                sleep_fn=sleep_fn,
            )
            return code, baseline

        publish_junit_to_allure(
            junit_subdir,
            allure_dir,
            parent_suite="Android Macrobenchmarks",
            framework="android-junit",
            tags=("android-macrobenchmark",),
        )
        return code, baseline

    if disable_utp_additional_test_output:
        pull_result = pull_benchmark_outputs(
            MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_subdir,
            suffixes=pull_suffixes,
            wait_fn=wait_for_device,
        )
        if pull_result.pulled:
            print(
                f"Pulled {len(pull_result.pulled)} {phase_name} output file(s) via adb pull.",
            )
        if pull_result.failed:
            for remote_path, detail in pull_result.failed:
                print(
                    f"ERROR: Failed to pull {phase_name} output {remote_path}: {detail}",
                    file=sys.stderr,
                )
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"{phase_name}-adb-pull-failure",
                reason=f"Failed to pull {len(pull_result.failed)} {phase_name} output file(s) via adb pull",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_subdir,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            code = 1

    publish_junit_to_allure(
        junit_subdir,
        allure_dir,
        parent_suite="Android Macrobenchmarks",
        framework="android-junit",
        tags=("android-macrobenchmark",),
    )
    return code, baseline


def run_android_macrobenchmark(
    extra_gradle_args: Sequence[str] = (),
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    enable_full_tracing: bool = True,
    disable_utp_additional_test_output: bool = True,
    generate_baseline_profile: bool = True,
    baseline_profile_dir: Optional[Path] = None,
    staged_profile_dir: Optional[Path] = None,
    trace_dir: Optional[Path] = None,
    repo_root: Path = Path("."),
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Acquire the VM-wide emulator lock, generate unobfuscated baseline profiles, and run macrobenchmarks."""
    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        diagnostics_dir = diagnostics_dir_for(repo_root, MACROBENCHMARK_DIAGNOSTICS_SUITE)
        clean_diagnostics_dir(diagnostics_dir)

        should_generate_profile = generate_baseline_profile and baseline_profile_dir is None
        resolved_staged_dir = (
            staged_profile_dir if staged_profile_dir is not None else (repo_root / STAGED_BASELINE_PROFILE_DIR)
        )
        _clean_all_outputs(
            repo_root,
            staged_profile_dir=resolved_staged_dir if should_generate_profile else None,
        )

        allure_dir = repo_root / MACROBENCHMARK_ALLURE_DIR
        active_profile_dir: Optional[Path] = baseline_profile_dir
        profile_log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/baseline-profile-gradle.log"
        benchmark_log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/gradle.log"

        baseline: Optional[EmulatorBaseline] = None
        if should_generate_profile:
            profile_output_dir = repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "baseline-profile-gen"
            profile_cmd = build_baseline_profile_gradle_command(
                suppress_errors=suppress_errors,
                disable_utp_additional_test_output=disable_utp_additional_test_output,
                extra_gradle_args=extra_gradle_args,
            )
            code, baseline = _run_gradle_phase(
                phase_name="baseline-profile-gen",
                task_name=BASELINE_PROFILE_TASK,
                cmd=profile_cmd,
                log_path=profile_log_path,
                junit_subdir=repo_root / MACROBENCHMARK_JUNIT_DIR / "benchmarkProfile",
                additional_output_subdir=profile_output_dir,
                allure_dir=allure_dir,
                diagnostics_dir=diagnostics_dir,
                disable_utp_additional_test_output=disable_utp_additional_test_output,
                pull_suffixes=BENCHMARK_PROFILE_SUFFIXES,
                repo_root=repo_root,
                sleep_fn=sleep_fn,
            )
            if code != 0:
                return code

            try:
                staged: StagedBaselineProfiles = stage_baseline_profiles(
                    profile_output_dir,
                    resolved_staged_dir,
                    require_startup=True,
                )
            except ValueError as exc:
                print(f"ERROR: Invalid generated Baseline Profile: {exc}", file=sys.stderr)
                capture_failure_diagnostics(
                    diagnostics_dir=diagnostics_dir,
                    suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                    label="invalid-baseline-profile",
                    reason=f"Baseline Profile validation failed: {exc}",
                    baseline=baseline,
                    wait_timeout_seconds=15,
                    device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                    additional_output_dir=profile_output_dir,
                    gradle_log=profile_log_path,
                    junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                )
                return 1

            print(
                f"Staged unobfuscated Baseline Profile ({staged.baseline_rule_count} baseline rules, "
                f"{staged.startup_rule_count} startup rules) -> {staged.output_dir}",
            )
            active_profile_dir = staged.output_dir.resolve()
            _uninstall_target_package()

        benchmark_output_dir = repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "benchmark"
        benchmark_cmd = build_gradle_command(
            suppress_errors=suppress_errors,
            enable_full_tracing=enable_full_tracing,
            disable_utp_additional_test_output=disable_utp_additional_test_output,
            baseline_profile_dir=active_profile_dir,
            exclude_baseline_profile_generator=True,
            extra_gradle_args=extra_gradle_args,
        )
        code, baseline = _run_gradle_phase(
            phase_name="macrobenchmark",
            task_name=MACROBENCHMARK_TASK,
            cmd=benchmark_cmd,
            log_path=benchmark_log_path,
            junit_subdir=repo_root / MACROBENCHMARK_JUNIT_DIR / "benchmark",
            additional_output_subdir=benchmark_output_dir,
            allure_dir=allure_dir,
            diagnostics_dir=diagnostics_dir,
            disable_utp_additional_test_output=disable_utp_additional_test_output,
            pull_suffixes=BENCHMARK_OUTPUT_SUFFIXES,
            repo_root=repo_root,
            sleep_fn=sleep_fn,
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
                gradle_log=benchmark_log_path,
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
        "--skip-profile-gen",
        action="store_true",
        help="Skip Phase 1 unobfuscated Baseline Profile generation against :app:benchmarkProfile.",
    )
    parser.add_argument(
        "--baseline-profile-dir",
        type=Path,
        default=None,
        help="Existing directory containing baseline-prof.txt (skips Phase 1 generation).",
    )
    parser.add_argument(
        "--staged-profile-dir",
        type=Path,
        default=None,
        help="Destination directory for merged Phase 1 baseline-prof.txt and startup-prof.txt.",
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
        generate_baseline_profile=not args.skip_profile_gen,
        baseline_profile_dir=args.baseline_profile_dir,
        staged_profile_dir=args.staged_profile_dir,
        trace_dir=args.trace_dir,
    )
