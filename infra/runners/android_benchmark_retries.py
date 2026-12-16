"""Targeted isolated retries for transient Perfetto tracing failures in Jetpack Benchmarks."""

from __future__ import annotations

import json
import re
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence, Tuple

from infra.reporting.junit_converter import convert_junit_xml
from infra.retry import record_attempt, retry_case
from infra.runners.android_benchmark_outputs import BenchmarkOutputPullResult

Case = Tuple[str, str]

TRANSIENT_PERFETTO_MARKERS: Tuple[str, ...] = (
    "Perfetto tracing failed to start",
    "Unable to start perfetto tracing",
    "Failed to stop perfetto",
)
PERFETTO_SETTLE_SECONDS = 2.0

_RUNNER_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.class="
_RUNNER_NOT_CLASS_ARG_PREFIX = "-Pandroid.testInstrumentationRunnerArguments.notClass="


@dataclass(frozen=True)
class BenchmarkCaseResult:
    """Parsed JUnit outcome and failure/error text for a single benchmark testcase."""

    case: Case
    status: str
    detail: str


def _extract_failure_detail(element: ET.Element) -> str:
    parts = [
        element.attrib.get("type", "").strip(),
        element.attrib.get("message", "").strip(),
        (element.text or "").strip(),
    ]
    return "\n".join(part for part in parts if part)


def is_transient_perfetto_failure(detail: str) -> bool:
    """Return True when a testcase failure/error matches a transient Perfetto tracing error."""
    lowered = detail.lower()
    return any(marker.lower() in lowered for marker in TRANSIENT_PERFETTO_MARKERS)


def read_benchmark_cases(junit_dir: Path) -> Dict[Case, BenchmarkCaseResult]:
    """Parse all ``TEST-*.xml`` reports under ``junit_dir`` and validate completeness."""
    cases: Dict[Case, BenchmarkCaseResult] = {}
    if not junit_dir.is_dir():
        return cases
    for report in sorted(junit_dir.rglob("TEST-*.xml")):
        root = ET.parse(report).getroot()
        if root.tag not in ("testsuite", "testsuites"):
            raise ValueError(f"Unexpected JUnit root <{root.tag}> in {report}")
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        tests = [test for suite in suites for test in suite.findall("testcase")]
        if int(root.attrib["tests"]) != len(tests):
            raise ValueError(f"Incomplete JUnit suite in {report}")
        if any(int(suite.attrib["tests"]) != len(suite.findall("testcase")) for suite in suites):
            raise ValueError(f"Incomplete JUnit suite in {report}")
        for test in tests:
            case: Case = (test.attrib.get("classname", ""), test.attrib.get("name", ""))
            if not all(case) or case in cases:
                raise ValueError(f"Ambiguous case {case} in {report}")
            status = "passed"
            detail = ""
            failure = test.find("failure")
            error = test.find("error")
            skipped = test.find("skipped")
            if failure is not None:
                status = "failed"
                detail = _extract_failure_detail(failure)
            elif error is not None:
                status = "broken"
                detail = _extract_failure_detail(error)
            elif skipped is not None:
                status = "skipped"
            cases[case] = BenchmarkCaseResult(case=case, status=status, detail=detail)
    return cases


def validate_benchmark_run(
    task_name: str,
    log_text: str,
    code: int,
    cases: Dict[Case, BenchmarkCaseResult],
) -> None:
    """Verify Gradle exit code, log markers, and JUnit XML agree with no failure outside test assertions."""
    total_cases = len(cases)
    total_failures = sum(1 for item in cases.values() if item.status in ("failed", "broken"))
    if not total_cases or bool(code) != bool(total_failures):
        raise ValueError(f"Gradle exit {code} disagrees with {total_cases} cases and {total_failures} failures")
    if code != 0:
        failed_in_log = re.findall(
            r"^Execution failed for task '([^']+)'(?: \(registered by plugin '[^']+'\))?\.$",
            log_text,
            re.MULTILINE,
        )
        notices = re.findall(r"^> There were failing tests\. See the report at:", log_text, re.MULTILINE)
        if failed_in_log != [task_name] or len(notices) != 1:
            raise ValueError("Gradle failed outside test assertions")
    device_runs = re.findall(r"^Running tests on devices: .+$", log_text, re.MULTILINE)
    if len(device_runs) != 1:
        raise ValueError(f"Emulator device run marker count {len(device_runs)} disagrees with 1 task")
    expected_footer = "BUILD FAILED" if code != 0 else "BUILD SUCCESSFUL"
    if not re.search(rf"^{expected_footer}\b", log_text, re.MULTILINE):
        raise ValueError(f"Gradle log missing '{expected_footer}' marker")


def find_retryable_perfetto_failures(
    *,
    task_name: str,
    log_text: str,
    code: int,
    junit_dir: Path,
) -> Optional[List[Case]]:
    """Return failed ``(cls, method)`` cases iff the run is valid and every failure is transient Perfetto."""
    if code == 0:
        return None
    try:
        cases = read_benchmark_cases(junit_dir)
        validate_benchmark_run(task_name, log_text, code, cases)
    except (KeyError, ValueError, ET.ParseError):
        return None

    failed = [item for item in cases.values() if item.status in ("failed", "broken")]
    if not failed:
        return None
    if all(is_transient_perfetto_failure(item.detail) for item in failed):
        return [item.case for item in failed]
    return None


def build_isolated_case_command(base_cmd: Sequence[str], case: Case) -> List[str]:
    """Return a Gradle command scoped to a single ``cls#method``, stripping prior class/notClass filters."""
    cls, method = case
    filtered = [
        arg
        for arg in base_cmd
        if not arg.startswith(_RUNNER_CLASS_ARG_PREFIX) and not arg.startswith(_RUNNER_NOT_CLASS_ARG_PREFIX)
    ]
    filtered.append(f"{_RUNNER_CLASS_ARG_PREFIX}{cls}#{method}")
    return filtered


def reset_perfetto_on_device(
    *,
    sleep_fn: Callable[[float], None] = time.sleep,
    settle_seconds: float = PERFETTO_SETTLE_SECONDS,
) -> None:
    """Best-effort kill lingering ``perfetto`` processes on the device and pause briefly to settle."""
    try:
        subprocess.run(
            ["adb", "shell", "pkill", "-f", "perfetto"],
            capture_output=True,
            text=True,
            check=False,
            timeout=10,
        )
    except (OSError, subprocess.TimeoutExpired):
        pass
    if settle_seconds > 0:
        sleep_fn(settle_seconds)


def publish_junit_to_allure(
    junit_dir: Path,
    allure_dir: Path,
    *,
    parent_suite: str,
    framework: str,
    tags: Sequence[str],
    attempt: int = 0,
) -> int:
    """Convert ``TEST-*.xml`` reports under ``junit_dir`` to Allure JSON, tagging isolated retry attempts."""
    if not junit_dir.is_dir():
        return 0
    reports = sorted(junit_dir.rglob("TEST-*.xml"))
    if not reports:
        return 0
    allure_dir.mkdir(parents=True, exist_ok=True)
    tag_list = list(tags)
    if attempt <= 0:
        count = 0
        for report in reports:
            count += convert_junit_xml(
                input_path=report,
                output_dir=allure_dir,
                parent_suite=parent_suite,
                framework=framework,
                tags=tag_list,
            )
        return count

    with tempfile.TemporaryDirectory(dir=allure_dir, prefix=f".retry-attempt-{attempt}-") as tmp:
        stage = Path(tmp)
        count = 0
        for report in reports:
            count += convert_junit_xml(
                input_path=report,
                output_dir=stage,
                parent_suite=parent_suite,
                framework=framework,
                tags=tag_list,
            )
        for item in sorted(stage.iterdir()):
            if item.name.endswith("-result.json"):
                payload = json.loads(item.read_text(encoding="utf-8"))
                record_attempt(payload, attempt)
                item.write_text(json.dumps(payload, indent=2, sort_keys=True), encoding="utf-8")
            item.rename(allure_dir / item.name)
        return count


def _remove_dir_if_exists(path: Path) -> None:
    if path.is_dir():
        shutil.rmtree(path)


def retry_transient_perfetto_failures(
    *,
    retry_cases: Sequence[Case],
    phase_label: str,
    task_name: str,
    base_cmd: Sequence[str],
    log_path: Path,
    junit_dir: Path,
    additional_output_dir: Path,
    allure_dir: Path,
    parent_suite: str,
    framework: str,
    tags: Sequence[str],
    disable_utp_additional_test_output: bool,
    repo_root: Path,
    stream_fn: Callable[..., Tuple[int, str]],
    prepare_device_fn: Callable[[], None],
    clean_device_fn: Callable[[], None],
    pull_fn: Callable[[Path], BenchmarkOutputPullResult],
    capture_diagnostics_fn: Callable[[str, str, Path], object],
    reset_perfetto_fn: Callable[..., None] = reset_perfetto_on_device,
    sleep_fn: Callable[[float], None] = time.sleep,
) -> int:
    """Publish attempt-0 Allure, pull partial outputs, and run isolated Perfetto retries via ``retry_case``."""
    case_names = ", ".join(f"{cls}.{method}" for cls, method in retry_cases)
    print(
        f"Transient Perfetto failure in {len(retry_cases)} {phase_label} case(s) ({case_names}); "
        "running isolated retries.",
        file=sys.stderr,
    )
    publish_junit_to_allure(
        junit_dir,
        allure_dir,
        parent_suite=parent_suite,
        framework=framework,
        tags=tags,
        attempt=0,
    )

    if disable_utp_additional_test_output:
        original_dir = additional_output_dir / "original"
        _remove_dir_if_exists(original_dir)
        initial_pull = pull_fn(original_dir)
        if initial_pull.pulled:
            print(
                f"Pulled {len(initial_pull.pulled)} initial partial {phase_label} output file(s) into {original_dir}.",
            )
        if initial_pull.failed:
            for remote_path, detail in initial_pull.failed:
                print(
                    f"ERROR: Failed to pull initial partial {phase_label} output {remote_path}: {detail}",
                    file=sys.stderr,
                )
            capture_diagnostics_fn(
                f"{phase_label}-initial-partial-pull-failure",
                f"Failed to pull {len(initial_pull.failed)} initial partial {phase_label} output file(s)",
                log_path,
            )
            return 1

    all_recovered = True
    for case_idx, case in enumerate(retry_cases, start=1):
        cls, method = case
        case_name = f"{cls}.{method}"
        case_cmd = build_isolated_case_command(base_cmd, case)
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
            reset_perfetto_fn(sleep_fn=sleep_fn)
            prepare_device_fn()
            if disable_utp_additional_test_output:
                clean_device_fn()
            _remove_dir_if_exists(junit_dir)
            attempt_log_path = (
                log_path.parent / f"{log_path.stem}-retry-{_case_idx}-attempt-{retry_attempt}{log_path.suffix}"
            )
            attempt_log_path.parent.mkdir(parents=True, exist_ok=True)
            attempt_code, attempt_log = stream_fn(_case_cmd, log_path=attempt_log_path, cwd=repo_root)
            try:
                attempt_cases = read_benchmark_cases(junit_dir)
                validate_benchmark_run(task_name, attempt_log, attempt_code, attempt_cases)
                if list(attempt_cases) != [_case]:
                    raise ValueError(f"Requested {_case} but Gradle ran {list(attempt_cases)}")
            except (KeyError, ValueError, ET.ParseError) as exc:
                print(
                    f"Invalid isolated {phase_label} retry for {_case_name} (attempt {retry_attempt}): {exc}",
                    file=sys.stderr,
                )
                capture_diagnostics_fn(
                    f"{phase_label}-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-invalid",
                    f"Invalid isolated retry for {_case_name} on attempt {retry_attempt}: {exc}",
                    attempt_log_path,
                )
                return None

            publish_junit_to_allure(
                junit_dir,
                allure_dir,
                parent_suite=parent_suite,
                framework=framework,
                tags=tags,
                attempt=retry_attempt,
            )

            status = attempt_cases[_case].status
            if status == "passed":
                if disable_utp_additional_test_output:
                    _remove_dir_if_exists(_case_output_dir)
                    pull_result = pull_fn(_case_output_dir)
                    if pull_result.failed:
                        for remote_path, detail in pull_result.failed:
                            print(
                                f"ERROR: Failed to pull recovered {phase_label} output {remote_path}: {detail}",
                                file=sys.stderr,
                            )
                        capture_diagnostics_fn(
                            f"{phase_label}-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-pull-failure",
                            f"Failed to pull recovered outputs for {_case_name} on attempt {retry_attempt}",
                            attempt_log_path,
                        )
                        _remove_dir_if_exists(_case_output_dir)
                        return None
            else:
                capture_diagnostics_fn(
                    f"{phase_label}-perfetto-retry-{_case_idx}-attempt-{retry_attempt}-failure",
                    f"Isolated retry {retry_attempt} failed for {_case_name} ({status})",
                    attempt_log_path,
                )
            return status

        if not retry_case(case_name, _run_attempt):
            _remove_dir_if_exists(case_output_dir)
            all_recovered = False

    return 0 if all_recovered else 1
