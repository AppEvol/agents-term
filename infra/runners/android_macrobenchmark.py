"""Run Jetpack Macrobenchmark instrumentation tests and emit Allure, JSON, baseline profiles, and Perfetto traces."""

from __future__ import annotations

import argparse
import shlex
import shutil
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence, Tuple

from infra.process import acquire_file_lock, stream_command
from infra.reporting.benchmarks import find_benchmark_json_files
from infra.retry import retry_case
from infra.runners.android_benchmark_outputs import (
    BENCHMARK_OUTPUT_SUFFIXES,
    BENCHMARK_PROFILE_SUFFIXES,
    clean_device_benchmark_outputs,
    pull_benchmark_outputs,
)
from infra.runners.android_benchmark_retries import (
    BenchmarkCaseResult,
    Case,
    find_retryable_perfetto_failures,
    is_transient_perfetto_failure,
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
    find_generated_profile_files,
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
MACROBENCHMARK_TEST_PACKAGE = "com.appevol.agentsterm.macrobenchmark"
MACROBENCHMARK_TEST_RUNNER = f"{MACROBENCHMARK_TEST_PACKAGE}/androidx.test.runner.AndroidJUnitRunner"

MACROBENCHMARK_BUILD = Path("android/benchmarks/macro/build")
MACROBENCHMARK_JUNIT_DIR = MACROBENCHMARK_BUILD / "outputs/androidTest-results/connected"
MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR = MACROBENCHMARK_BUILD / "outputs/connected_android_test_additional_output"
MACROBENCHMARK_ALLURE_DIR = Path("allure-results/android-macrobenchmark")
MACROBENCHMARK_DIAGNOSTICS_SUITE = "android-macrobenchmark"
MACROBENCHMARK_DEVICE_MEDIA_DIRS: Tuple[str, ...] = (f"/sdcard/Android/media/{MACROBENCHMARK_TEST_PACKAGE}",)
STAGED_BASELINE_PROFILE_DIR = Path("android/app/build/generated/ci-baseline-profile")
APP_TRACE_DIR_ENV = "APP_TRACE_DIR"
DEFAULT_APP_TRACE_DIR = Path("app-traces/macrobenchmark")
DEFAULT_SUPPRESSED_ERRORS = "EMULATOR,LOW-BATTERY"

_RUNNER_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.class="
_RUNNER_NOT_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.notClass="

_INSTR_STATUS_PREFIX = "INSTRUMENTATION_STATUS: "
_INSTR_STATUS_CODE_PREFIX = "INSTRUMENTATION_STATUS_CODE: "
_INSTR_RESULT_PREFIX = "INSTRUMENTATION_RESULT: "
_INSTR_CODE_PREFIX = "INSTRUMENTATION_CODE: "
_INSTR_TERMINAL_STATUS_MAP: Dict[int, str] = {
    0: "passed",
    -1: "broken",
    -2: "failed",
    -3: "skipped",
    -4: "skipped",
}


@dataclass(frozen=True)
class InstrumentationParseResult:
    """Parsed outcomes, durations, and runner metadata from ``am instrument -w -r``."""

    cases: Dict[Case, BenchmarkCaseResult]
    durations_seconds: Dict[Case, float]
    in_flight: Tuple[Case, ...]
    final_code: Optional[int]
    result_summary: str


def _remove_dir_if_exists(path: Path) -> None:
    if path.is_dir():
        shutil.rmtree(path)


def _clean_all_outputs(
    repo_root: Path,
    *,
    staged_profile_dir: Optional[Path],
    keep_allure: bool = False,
) -> None:
    targets: List[Path] = [
        MACROBENCHMARK_JUNIT_DIR,
        MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
    ]
    if not keep_allure:
        targets.append(MACROBENCHMARK_ALLURE_DIR)
    for rel in targets:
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
    class_filter: Optional[str] = None,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for generating unobfuscated profiles against `:app:benchmarkProfile`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", BASELINE_PROFILE_TASK, "--rerun"]
    if disable_utp_additional_test_output:
        cmd.append("-Pagentsterm.disableUtpAdditionalTestOutput=true")
        cmd.append("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
    if suppress_errors:
        cmd.append(f"-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors={suppress_errors}")
    resolved_class = class_filter.strip() if class_filter and class_filter.strip() else BASELINE_PROFILE_TEST_CLASS
    cmd.append(f"{_RUNNER_CLASS_ARG_PREFIX}{resolved_class}")
    cmd.extend(
        arg
        for arg in extra_gradle_args
        if not arg.startswith(_RUNNER_CLASS_ARG_PREFIX) and not arg.startswith(_RUNNER_NOT_CLASS_ARG_PREFIX)
    )
    return cmd


def build_gradle_command(
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    disable_utp_additional_test_output: bool = True,
    baseline_profile_dir: Optional[Path] = None,
    exclude_baseline_profile_generator: bool = True,
    smoke: bool = False,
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
    if smoke:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.agentsterm.benchmarkSmoke=true")
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.agentsterm.macrobenchmarkIterations=1")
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


class _InstrumentationStreamParser:
    """Incremental parser for ``adb shell am instrument -w -r`` stdout."""

    def __init__(self, *, clock_fn: Callable[[], float] = time.monotonic) -> None:
        self._clock_fn = clock_fn
        self._status_fields: Dict[str, str] = {}
        self._result_fields: Dict[str, str] = {}
        self._active_section: Optional[Tuple[Dict[str, str], str]] = None
        self._start_times: Dict[Case, float] = {}
        self.cases: Dict[Case, BenchmarkCaseResult] = {}
        self.durations_seconds: Dict[Case, float] = {}
        self.final_code: Optional[int] = None

    def _append_field(self, target: Dict[str, str], payload: str) -> None:
        if "=" in payload:
            key, _, value = payload.partition("=")
            target[key] = value
            self._active_section = (target, key)
        elif self._active_section is not None and self._active_section[0] is target:
            prev_key = self._active_section[1]
            target[prev_key] = f"{target[prev_key]}\n{payload}"

    def feed_line(self, raw_line: str) -> None:
        line = raw_line.rstrip("\r\n")
        if line.startswith(_INSTR_STATUS_PREFIX):
            self._append_field(self._status_fields, line[len(_INSTR_STATUS_PREFIX) :])
            return
        if line.startswith(_INSTR_STATUS_CODE_PREFIX):
            self._active_section = None
            raw_code = line[len(_INSTR_STATUS_CODE_PREFIX) :].strip()
            try:
                status_code = int(raw_code)
            except ValueError:
                self._status_fields = {}
                return
            cls = self._status_fields.get("class", "").strip()
            method = self._status_fields.get("test", "").strip()
            stack = self._status_fields.get("stack", "").strip()
            self._status_fields = {}
            if not cls or not method:
                return
            case: Case = (cls, method)
            now = self._clock_fn()
            if status_code == 1:
                self._start_times[case] = now
                return
            mapped_status = _INSTR_TERMINAL_STATUS_MAP.get(status_code)
            if mapped_status is None:
                return
            # AndroidJUnitRunner emits -1/-2 on failure and may follow with an extra status;
            # keep failure/error statuses and recorded durations authoritative over a trailing 0.
            existing = self.cases.get(case)
            if existing is not None and existing.status in ("failed", "broken") and mapped_status == "passed":
                self._start_times.pop(case, None)
                return
            started_at = self._start_times.pop(case, now)
            self.durations_seconds[case] = max(0.0, now - started_at)
            detail = stack if mapped_status in ("failed", "broken") else ""
            self.cases[case] = BenchmarkCaseResult(case=case, status=mapped_status, detail=detail)
            return
        if line.startswith(_INSTR_RESULT_PREFIX):
            self._append_field(self._result_fields, line[len(_INSTR_RESULT_PREFIX) :])
            return
        if line.startswith(_INSTR_CODE_PREFIX):
            self._active_section = None
            raw_code = line[len(_INSTR_CODE_PREFIX) :].strip()
            try:
                self.final_code = int(raw_code)
            except ValueError:
                self.final_code = None
            return
        if self._active_section is not None:
            target, prev_key = self._active_section
            target[prev_key] = f"{target[prev_key]}\n{line}"

    def finish(self) -> InstrumentationParseResult:
        summary_parts = [
            f"{key}={value.strip()}"
            for key, value in sorted(self._result_fields.items())
            if key in ("shortMsg", "longMsg", "Error") and value.strip()
        ]
        return InstrumentationParseResult(
            cases=dict(self.cases),
            durations_seconds=dict(self.durations_seconds),
            in_flight=tuple(sorted(self._start_times)),
            final_code=self.final_code,
            result_summary="; ".join(summary_parts),
        )


def parse_am_instrument_output(
    output_text: str,
    *,
    clock_fn: Callable[[], float] = time.monotonic,
) -> InstrumentationParseResult:
    """Parse ``adb shell am instrument -w -r`` text output into structured case results."""
    parser = _InstrumentationStreamParser(clock_fn=clock_fn)
    for line in output_text.splitlines():
        parser.feed_line(line)
    return parser.finish()


def extract_runner_filter_args(
    *,
    class_filter: Optional[str] = None,
    extra_gradle_args: Sequence[str] = (),
    exclude_baseline_profile_generator: bool = True,
) -> Tuple[Optional[str], Optional[str]]:
    """Resolve ``(class_filter, not_class_filter)`` from CLI flags and Gradle-style ``-P`` args."""
    resolved_class = class_filter.strip() if class_filter else ""
    resolved_not_class = ""
    for arg in extra_gradle_args:
        if arg.startswith(_RUNNER_CLASS_ARG_PREFIX):
            resolved_class = arg[len(_RUNNER_CLASS_ARG_PREFIX) :].strip()
        elif arg.startswith(_RUNNER_NOT_CLASS_ARG_PREFIX):
            resolved_not_class = arg[len(_RUNNER_NOT_CLASS_ARG_PREFIX) :].strip()
    if not resolved_class and not resolved_not_class and exclude_baseline_profile_generator:
        resolved_not_class = BASELINE_PROFILE_TEST_CLASS
    return (resolved_class or None), (resolved_not_class or None)


def build_am_instrument_command(
    *,
    suppress_errors: str = DEFAULT_SUPPRESSED_ERRORS,
    smoke: bool = False,
    class_filter: Optional[str] = None,
    not_class_filter: Optional[str] = None,
) -> List[str]:
    """Build the ``adb shell am instrument -w -r`` command for prebuilt macrobenchmark APKs."""
    # Quote `-e` argument values for the remote `/system/bin/sh` so `#` and `,` are passed verbatim.
    cmd: List[str] = ["adb", "shell", "am", "instrument", "-w", "-r"]
    if suppress_errors:
        cmd.extend(["-e", "androidx.benchmark.suppressErrors", shlex.quote(suppress_errors)])
    if smoke:
        cmd.extend(["-e", "agentsterm.benchmarkSmoke", "true"])
        cmd.extend(["-e", "agentsterm.macrobenchmarkIterations", "1"])
    if class_filter:
        cmd.extend(["-e", "class", shlex.quote(class_filter)])
    if not_class_filter:
        cmd.extend(["-e", "notClass", shlex.quote(not_class_filter)])
    cmd.append(MACROBENCHMARK_TEST_RUNNER)
    return cmd


def install_macrobenchmark_apks(*, app_apk: Path, test_apk: Path) -> None:
    """Clean-install prebuilt `:app:benchmark` and `:macrobenchmark:benchmark` APKs."""
    for pkg in (TARGET_APP_PACKAGE, MACROBENCHMARK_TEST_PACKAGE):
        _uninstall_target_package(pkg)
    subprocess.run(["adb", "install", "-r", "-t", "-g", str(app_apk)], check=True, timeout=120)
    subprocess.run(["adb", "install", "-r", "-t", "-g", str(test_apk)], check=True, timeout=120)


def write_junit_xml(
    result: InstrumentationParseResult,
    output_path: Path,
    *,
    suite_name: str = "macrobenchmark",
) -> None:
    """Write parsed ``am instrument`` case results as JUnit XML for Allure/retry reuse."""
    failures = sum(1 for item in result.cases.values() if item.status == "failed")
    errors = sum(1 for item in result.cases.values() if item.status == "broken")
    skipped = sum(1 for item in result.cases.values() if item.status == "skipped")
    total_time = sum(result.durations_seconds.values())
    suite_el = ET.Element(
        "testsuite",
        attrib={
            "name": suite_name,
            "tests": str(len(result.cases)),
            "failures": str(failures),
            "errors": str(errors),
            "skipped": str(skipped),
            "time": f"{total_time:.3f}",
        },
    )
    for case in sorted(result.cases):
        item = result.cases[case]
        duration = result.durations_seconds.get(case, 0.0)
        case_el = ET.SubElement(
            suite_el,
            "testcase",
            attrib={
                "classname": case[0],
                "name": case[1],
                "time": f"{duration:.3f}",
            },
        )
        if item.status == "failed":
            msg = item.detail.splitlines()[0] if item.detail else "Instrumentation test failed"
            fail_el = ET.SubElement(case_el, "failure", attrib={"message": msg})
            fail_el.text = item.detail
        elif item.status == "broken":
            msg = item.detail.splitlines()[0] if item.detail else "Instrumentation test error"
            err_el = ET.SubElement(case_el, "error", attrib={"message": msg})
            err_el.text = item.detail
        elif item.status == "skipped":
            ET.SubElement(case_el, "skipped")

    output_path.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite_el).write(output_path, encoding="utf-8", xml_declaration=True)


def _stream_instrument_command(
    cmd: Sequence[str],
    *,
    log_path: Path,
    cwd: Path,
    clock_fn: Callable[[], float] = time.monotonic,
) -> Tuple[int, str, InstrumentationParseResult]:
    log_path.parent.mkdir(parents=True, exist_ok=True)
    parser = _InstrumentationStreamParser(clock_fn=clock_fn)
    lines: List[str] = []
    with log_path.open("w", encoding="utf-8") as log_file, subprocess.Popen(
        list(cmd),
        cwd=str(cwd),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        bufsize=1,
    ) as proc:
        assert proc.stdout is not None
        for line in proc.stdout:
            sys.stdout.write(line)
            sys.stdout.flush()
            log_file.write(line)
            lines.append(line)
            parser.feed_line(line)
        exit_code = proc.wait()
    return exit_code, "".join(lines), parser.finish()


def _validate_instrument_result(
    exit_code: int,
    parsed: InstrumentationParseResult,
    *,
    expected_single_case: Optional[Case] = None,
) -> Optional[str]:
    if exit_code != 0:
        return f"am instrument exited {exit_code}"
    if parsed.final_code != -1:
        suffix = f" ({parsed.result_summary})" if parsed.result_summary else ""
        return f"am instrument terminated with INSTRUMENTATION_CODE={parsed.final_code}{suffix}"
    if parsed.in_flight:
        return f"am instrument did not finish in-flight test(s): {list(parsed.in_flight)}"
    if not parsed.cases:
        return "am instrument completed without reporting any test cases"
    if expected_single_case is not None and list(parsed.cases) != [expected_single_case]:
        return f"Requested {expected_single_case} but am instrument ran {list(parsed.cases)}"
    return None


def _run_prebuilt_phase(
    *,
    app_apk: Path,
    test_apk: Path,
    suppress_errors: str,
    class_filter: Optional[str],
    not_class_filter: Optional[str],
    log_path: Path,
    junit_subdir: Path,
    additional_output_subdir: Path,
    allure_dir: Path,
    diagnostics_dir: Path,
    repo_root: Path,
    smoke: bool = False,
    phase_name: str = "macrobenchmark",
    pull_suffixes: Sequence[str] = BENCHMARK_OUTPUT_SUFFIXES,
    stream_instrument_fn: Optional[Callable[..., Tuple[int, str, InstrumentationParseResult]]] = None,
    install_fn: Optional[Callable[..., None]] = None,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> Tuple[int, Optional[EmulatorBaseline]]:
    resolved_stream_fn = stream_instrument_fn if stream_instrument_fn is not None else _stream_instrument_command
    resolved_install_fn = install_fn if install_fn is not None else install_macrobenchmark_apks
    baseline: Optional[EmulatorBaseline] = None
    try:
        wait_for_device()
        resolved_install_fn(app_apk=app_apk, test_apk=test_apk)
    except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired) as exc:
        print(f"ERROR: Failed to install prebuilt macrobenchmark APKs: {exc}", file=sys.stderr)
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
            label="macrobenchmark-install-failure",
            reason=f"Prebuilt macrobenchmark APK install failed: {exc}",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_subdir,
            gradle_log=log_path if log_path.is_file() else None,
            junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
        )
        return 1, baseline

    cmd = build_am_instrument_command(
        suppress_errors=suppress_errors,
        smoke=smoke,
        class_filter=class_filter,
        not_class_filter=not_class_filter,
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
        clean_device_benchmark_outputs(MACROBENCHMARK_DEVICE_MEDIA_DIRS)
        baseline = safe_capture_baseline()
        _remove_dir_if_exists(junit_subdir)
        _remove_dir_if_exists(additional_output_subdir)
        exit_code, log_text, parsed = resolved_stream_fn(cmd, log_path=log_path, cwd=repo_root)
        validation_error = _validate_instrument_result(exit_code, parsed)
        if validation_error is None:
            break
        if attempt == 1 and is_transient_adb_sync_error(log_text):
            print(
                "Transient ADB sync/offline error during macrobenchmark (prebuilt APK); "
                "capturing emulator diagnostics, waiting for device, and retrying once.",
                file=sys.stderr,
            )
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label=f"macrobenchmark-attempt-{attempt}-transient-adb-drop",
                reason=f"Transient ADB sync/offline error during prebuilt macrobenchmark ({validation_error})",
                baseline=baseline,
                wait_fn=wait_for_device,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_subdir,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            continue
        break

    if parsed.cases:
        write_junit_xml(parsed, junit_subdir / "TEST-macrobenchmark.xml")

    if validation_error is not None:
        print(f"ERROR: Prebuilt macrobenchmark failed: {validation_error}", file=sys.stderr)
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
            label="macrobenchmark-instrumentation-failure",
            reason=f"Prebuilt macrobenchmark failed: {validation_error}",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_subdir,
            gradle_log=log_path,
            junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
        )
        publish_junit_to_allure(
            junit_subdir,
            allure_dir,
            parent_suite="Android Macrobenchmarks",
            framework="android-junit",
            tags=("android-macrobenchmark",),
        )
        return 1, baseline

    failed = [item for item in parsed.cases.values() if item.status in ("failed", "broken")]
    if failed and all(is_transient_perfetto_failure(item.detail) for item in failed):
        retry_cases = [item.case for item in failed]
        case_names = ", ".join(f"{cls}.{method}" for cls, method in retry_cases)
        print(
            f"Transient Perfetto failure in {len(retry_cases)} macrobenchmark case(s) ({case_names}); "
            "running isolated retries.",
            file=sys.stderr,
        )
        publish_junit_to_allure(
            junit_subdir,
            allure_dir,
            parent_suite="Android Macrobenchmarks",
            framework="android-junit",
            tags=("android-macrobenchmark",),
            attempt=0,
        )
        original_dir = additional_output_subdir / "original"
        _remove_dir_if_exists(original_dir)
        initial_pull = pull_benchmark_outputs(
            MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            original_dir,
            suffixes=pull_suffixes,
            wait_fn=wait_for_device,
        )
        if initial_pull.pulled:
            print(
                f"Pulled {len(initial_pull.pulled)} initial partial macrobenchmark output file(s) into {original_dir}.",
            )
        if initial_pull.failed:
            for remote_path, detail in initial_pull.failed:
                print(
                    f"ERROR: Failed to pull initial partial macrobenchmark output {remote_path}: {detail}",
                    file=sys.stderr,
                )
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label="macrobenchmark-initial-partial-pull-failure",
                reason=f"Failed to pull {len(initial_pull.failed)} initial partial macrobenchmark output file(s)",
                baseline=baseline,
                wait_timeout_seconds=15,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=additional_output_subdir,
                gradle_log=log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            return 1, baseline

        all_recovered = True
        for case_idx, case in enumerate(retry_cases, start=1):
            cls, method = case
            case_name = f"{cls}.{method}"
            case_cmd = build_am_instrument_command(
                suppress_errors=suppress_errors,
                smoke=smoke,
                class_filter=f"{cls}#{method}",
            )
            case_output_dir = additional_output_subdir / f"recovered-{case_idx}"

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
                clean_device_benchmark_outputs(MACROBENCHMARK_DEVICE_MEDIA_DIRS)
                _remove_dir_if_exists(junit_subdir)
                attempt_log = (
                    log_path.parent / f"{log_path.stem}-retry-{_case_idx}-attempt-{retry_attempt}{log_path.suffix}"
                )
                a_code, _a_log, a_parsed = resolved_stream_fn(_case_cmd, log_path=attempt_log, cwd=repo_root)
                a_err = _validate_instrument_result(a_code, a_parsed, expected_single_case=_case)
                if a_err is not None:
                    print(
                        f"Invalid isolated macrobenchmark retry for {_case_name} (attempt {retry_attempt}): {a_err}",
                        file=sys.stderr,
                    )
                    capture_failure_diagnostics(
                        diagnostics_dir=diagnostics_dir,
                        suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                        label=f"macrobenchmark-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-invalid",
                        reason=f"Invalid isolated retry for {_case_name} on attempt {retry_attempt}: {a_err}",
                        baseline=baseline,
                        wait_timeout_seconds=15,
                        device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                        additional_output_dir=additional_output_subdir,
                        gradle_log=attempt_log,
                        junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                    )
                    return None
                write_junit_xml(a_parsed, junit_subdir / "TEST-macrobenchmark.xml")
                publish_junit_to_allure(
                    junit_subdir,
                    allure_dir,
                    parent_suite="Android Macrobenchmarks",
                    framework="android-junit",
                    tags=("android-macrobenchmark",),
                    attempt=retry_attempt,
                )
                status = a_parsed.cases[_case].status
                if status == "passed":
                    _remove_dir_if_exists(_case_output_dir)
                    pull_result = pull_benchmark_outputs(
                        MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                        _case_output_dir,
                        suffixes=pull_suffixes,
                        wait_fn=wait_for_device,
                    )
                    if pull_result.failed:
                        for remote_path, detail in pull_result.failed:
                            print(
                                f"ERROR: Failed to pull recovered macrobenchmark output {remote_path}: {detail}",
                                file=sys.stderr,
                            )
                        capture_failure_diagnostics(
                            diagnostics_dir=diagnostics_dir,
                            suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                            label=f"macrobenchmark-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-pull-failure",
                            reason=f"Failed to pull recovered outputs for {_case_name} on attempt {retry_attempt}",
                            baseline=baseline,
                            wait_timeout_seconds=15,
                            device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                            additional_output_dir=additional_output_subdir,
                            gradle_log=attempt_log,
                            junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                        )
                        _remove_dir_if_exists(_case_output_dir)
                        return None
                else:
                    capture_failure_diagnostics(
                        diagnostics_dir=diagnostics_dir,
                        suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                        label=f"macrobenchmark-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-failure",
                        reason=f"Isolated retry {retry_attempt} failed for {_case_name} ({status})",
                        baseline=baseline,
                        wait_timeout_seconds=15,
                        device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                        additional_output_dir=additional_output_subdir,
                        gradle_log=attempt_log,
                        junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                    )
                return status

            if not retry_case(case_name, _run_attempt):
                _remove_dir_if_exists(case_output_dir)
                all_recovered = False

        return (0 if all_recovered else 1), baseline

    if failed:
        capture_failure_diagnostics(
            diagnostics_dir=diagnostics_dir,
            suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
            label="macrobenchmark-test-failure",
            reason=f"{len(failed)} prebuilt macrobenchmark case(s) failed",
            baseline=baseline,
            wait_timeout_seconds=15,
            device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
            additional_output_dir=additional_output_subdir,
            gradle_log=log_path,
            junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
        )
        publish_junit_to_allure(
            junit_subdir,
            allure_dir,
            parent_suite="Android Macrobenchmarks",
            framework="android-junit",
            tags=("android-macrobenchmark",),
        )
        return 1, baseline

    pull_result = pull_benchmark_outputs(
        MACROBENCHMARK_DEVICE_MEDIA_DIRS,
        additional_output_subdir,
        suffixes=pull_suffixes,
        wait_fn=wait_for_device,
    )
    if pull_result.pulled:
        print(f"Pulled {len(pull_result.pulled)} {phase_name} output file(s) via adb pull.")
    code = 0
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
    disable_utp_additional_test_output: bool = True,
    generate_baseline_profile: bool = True,
    profile_gen_only: bool = False,
    skip_profile_stage: bool = False,
    stage_profiles_from: Optional[Path] = None,
    keep_allure: bool = False,
    baseline_profile_dir: Optional[Path] = None,
    staged_profile_dir: Optional[Path] = None,
    smoke: bool = False,
    app_apk: Optional[Path] = None,
    test_apk: Optional[Path] = None,
    class_filter: Optional[str] = None,
    trace_dir: Optional[Path] = None,
    repo_root: Path = Path("."),
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Acquire the VM-wide emulator lock, generate unobfuscated baseline profiles, and run macrobenchmarks."""
    resolved_staged_dir = (
        staged_profile_dir if staged_profile_dir is not None else (repo_root / STAGED_BASELINE_PROFILE_DIR)
    )
    if stage_profiles_from is not None:
        if profile_gen_only or app_apk is not None or test_apk is not None or baseline_profile_dir is not None:
            print(
                "ERROR: --stage-profiles-from cannot be combined with emulator or APK flags",
                file=sys.stderr,
            )
            return 2
        try:
            staged = stage_baseline_profiles(
                stage_profiles_from,
                resolved_staged_dir,
                require_startup=True,
            )
        except ValueError as exc:
            print(f"ERROR: Invalid generated Baseline Profile: {exc}", file=sys.stderr)
            return 1
        print(
            f"Staged unobfuscated Baseline Profile ({staged.baseline_rule_count} baseline rules, "
            f"{staged.startup_rule_count} startup rules) -> {staged.output_dir}",
        )
        return 0
    if skip_profile_stage and not profile_gen_only:
        print("ERROR: --skip-profile-stage requires --profile-gen-only", file=sys.stderr)
        return 2
    if (app_apk is None) != (test_apk is None):
        print("ERROR: --app-apk and --test-apk must be provided together", file=sys.stderr)
        return 2
    if profile_gen_only and (not generate_baseline_profile or baseline_profile_dir is not None):
        print(
            "ERROR: --profile-gen-only cannot be combined with --skip-profile-gen or --baseline-profile-dir",
            file=sys.stderr,
        )
        return 2
    use_prebuilt_apks = app_apk is not None and test_apk is not None
    if use_prebuilt_apks and not profile_gen_only and generate_baseline_profile and baseline_profile_dir is None:
        print(
            "ERROR: --app-apk/--test-apk require --skip-profile-gen, --baseline-profile-dir, or --profile-gen-only",
            file=sys.stderr,
        )
        return 2
    if use_prebuilt_apks:
        assert app_apk is not None and test_apk is not None
        for apk_path, label in ((app_apk, "macrobenchmark app APK"), (test_apk, "macrobenchmark test APK")):
            if not apk_path.is_file():
                print(f"ERROR: Missing {label}: {apk_path}", file=sys.stderr)
                return 1

    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        diagnostics_dir = diagnostics_dir_for(repo_root, MACROBENCHMARK_DIAGNOSTICS_SUITE)
        clean_diagnostics_dir(diagnostics_dir)

        should_generate_profile = generate_baseline_profile and baseline_profile_dir is None
        _clean_all_outputs(
            repo_root,
            staged_profile_dir=resolved_staged_dir if (should_generate_profile and not skip_profile_stage) else None,
            keep_allure=keep_allure,
        )

        allure_dir = repo_root / MACROBENCHMARK_ALLURE_DIR
        active_profile_dir: Optional[Path] = baseline_profile_dir
        profile_log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/baseline-profile-gradle.log"
        benchmark_log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/gradle.log"

        baseline: Optional[EmulatorBaseline] = None
        if should_generate_profile:
            profile_output_dir = repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "baseline-profile-gen"
            resolved_profile_filter = (
                class_filter.strip() if class_filter and class_filter.strip() else BASELINE_PROFILE_TEST_CLASS
            )
            if use_prebuilt_apks:
                assert app_apk is not None and test_apk is not None
                profile_log_path = (
                    repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/baseline-profile-am-instrument.log"
                )
                code, baseline = _run_prebuilt_phase(
                    app_apk=app_apk,
                    test_apk=test_apk,
                    suppress_errors=suppress_errors,
                    class_filter=resolved_profile_filter,
                    not_class_filter=None,
                    log_path=profile_log_path,
                    junit_subdir=repo_root / MACROBENCHMARK_JUNIT_DIR / "benchmarkProfile",
                    additional_output_subdir=profile_output_dir,
                    allure_dir=allure_dir,
                    diagnostics_dir=diagnostics_dir,
                    repo_root=repo_root,
                    phase_name="baseline-profile-gen",
                    pull_suffixes=BENCHMARK_PROFILE_SUFFIXES,
                    sleep_fn=sleep_fn,
                )
            else:
                profile_cmd = build_baseline_profile_gradle_command(
                    suppress_errors=suppress_errors,
                    disable_utp_additional_test_output=disable_utp_additional_test_output,
                    class_filter=resolved_profile_filter,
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

            if skip_profile_stage:
                baseline_files, startup_files = find_generated_profile_files(profile_output_dir)
                if not baseline_files and not startup_files:
                    err_msg = (
                        f"No non-empty *-baseline-prof.txt or *-startup-prof.txt files found under {profile_output_dir}"
                    )
                    print(f"ERROR: Invalid generated Baseline Profile shard output: {err_msg}", file=sys.stderr)
                    capture_failure_diagnostics(
                        diagnostics_dir=diagnostics_dir,
                        suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                        label="missing-baseline-profile-shard-output",
                        reason=err_msg,
                        baseline=baseline,
                        wait_timeout_seconds=15,
                        device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                        additional_output_dir=profile_output_dir,
                        gradle_log=profile_log_path,
                        junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
                    )
                    return 1
                print(
                    f"Collected raw Baseline Profile shard outputs ({len(baseline_files)} baseline file(s), "
                    f"{len(startup_files)} startup file(s)) in {profile_output_dir}",
                )
                _uninstall_target_package()
                return 0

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
            if profile_gen_only:
                return 0

        benchmark_output_dir = repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR / "benchmark"
        if use_prebuilt_apks:
            assert app_apk is not None and test_apk is not None
            resolved_class, resolved_not_class = extract_runner_filter_args(
                class_filter=class_filter,
                extra_gradle_args=extra_gradle_args,
                exclude_baseline_profile_generator=True,
            )
            benchmark_log_path = repo_root / MACROBENCHMARK_BUILD / "ci-macrobenchmark/am-instrument.log"
            code, baseline = _run_prebuilt_phase(
                app_apk=app_apk,
                test_apk=test_apk,
                suppress_errors=suppress_errors,
                smoke=smoke,
                class_filter=resolved_class,
                not_class_filter=resolved_not_class,
                log_path=benchmark_log_path,
                junit_subdir=repo_root / MACROBENCHMARK_JUNIT_DIR / "benchmark",
                additional_output_subdir=benchmark_output_dir,
                allure_dir=allure_dir,
                diagnostics_dir=diagnostics_dir,
                repo_root=repo_root,
                sleep_fn=sleep_fn,
            )
        else:
            benchmark_cmd = build_gradle_command(
                suppress_errors=suppress_errors,
                disable_utp_additional_test_output=disable_utp_additional_test_output,
                baseline_profile_dir=active_profile_dir,
                exclude_baseline_profile_generator=True,
                smoke=smoke,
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
            runner_label = "am instrument (prebuilt APKs)" if use_prebuilt_apks else MACROBENCHMARK_TASK
            capture_failure_diagnostics(
                diagnostics_dir=diagnostics_dir,
                suite=MACROBENCHMARK_DIAGNOSTICS_SUITE,
                label="missing-json",
                reason=f"{runner_label} exited 0 without producing *-benchmarkData.json",
                baseline=baseline,
                device_media_dirs=MACROBENCHMARK_DEVICE_MEDIA_DIRS,
                additional_output_dir=repo_root / MACROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
                gradle_log=benchmark_log_path,
                junit_dir=repo_root / MACROBENCHMARK_JUNIT_DIR,
            )
            print(
                f"ERROR: {runner_label} succeeded but produced no *-benchmarkData.json under "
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
        "--profile-gen-only",
        action="store_true",
        help="Run Phase 1 Baseline Profile generation and staging only, then exit.",
    )
    parser.add_argument(
        "--skip-profile-stage",
        action="store_true",
        help="With --profile-gen-only, verify raw *-prof.txt outputs exist and exit without merging/staging.",
    )
    parser.add_argument(
        "--stage-profiles-from",
        type=Path,
        default=None,
        help="Merge, validate, and stage raw *-prof.txt files from this directory into --staged-profile-dir.",
    )
    parser.add_argument(
        "--keep-allure",
        action="store_true",
        help="Preserve existing allure-results/android-macrobenchmark files across split Phase 1 + Phase 2 runs.",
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
        "--app-apk",
        type=Path,
        default=None,
        help="Prebuilt :app:benchmark APK to install and test via `adb shell am instrument` (skips Gradle).",
    )
    parser.add_argument(
        "--test-apk",
        type=Path,
        default=None,
        help="Prebuilt :macrobenchmark:benchmark APK to install and test via `adb shell am instrument` (skips Gradle).",
    )
    parser.add_argument(
        "--class-filter",
        default=None,
        help="Comma-separated AndroidJUnitRunner class/method filter (used in prebuilt-APK mode).",
    )
    parser.add_argument(
        "--smoke",
        action="store_true",
        help="Run macrobenchmarks in single-iteration smoke mode (verifies harness/metrics without full measurement).",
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
        disable_utp_additional_test_output=not args.use_utp_output_pull,
        generate_baseline_profile=not args.skip_profile_gen,
        profile_gen_only=args.profile_gen_only,
        skip_profile_stage=args.skip_profile_stage,
        stage_profiles_from=args.stage_profiles_from,
        keep_allure=args.keep_allure,
        baseline_profile_dir=args.baseline_profile_dir,
        staged_profile_dir=args.staged_profile_dir,
        smoke=args.smoke,
        app_apk=args.app_apk,
        test_apk=args.test_apk,
        class_filter=args.class_filter,
        trace_dir=args.trace_dir,
    )
