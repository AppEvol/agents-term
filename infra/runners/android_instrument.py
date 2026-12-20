"""Shared ``adb shell am instrument -w -r`` parser, runner, and JUnit XML writer for prebuilt Android test APKs."""

from __future__ import annotations

import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, List, Mapping, Optional, Sequence, Tuple

from infra.runners.android_benchmark_retries import BenchmarkCaseResult, Case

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


class InstrumentationStreamParser:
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
    parser = InstrumentationStreamParser(clock_fn=clock_fn)
    for line in output_text.splitlines():
        parser.feed_line(line)
    return parser.finish()


def build_instrument_command(
    runner: str,
    *,
    args: Optional[Mapping[str, str]] = None,
    class_filter: Optional[str] = None,
    not_class_filter: Optional[str] = None,
) -> List[str]:
    """Build an ``adb shell am instrument -w -r`` command with shell-quoted ``-e`` values."""
    cmd: List[str] = ["adb", "shell", "am", "instrument", "-w", "-r"]
    if args:
        for key, value in args.items():
            if value:
                cmd.extend(["-e", key, shlex.quote(value)])
    if class_filter:
        cmd.extend(["-e", "class", shlex.quote(class_filter)])
    if not_class_filter:
        cmd.extend(["-e", "notClass", shlex.quote(not_class_filter)])
    cmd.append(runner)
    return cmd


def uninstall_package_best_effort(package_name: str) -> None:
    """Best-effort ``adb uninstall`` that ignores missing packages and timeouts."""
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


def install_prebuilt_apks(*, packages_to_uninstall: Sequence[str], apk_paths: Sequence[Path]) -> None:
    """Clean-install one or more prebuilt APKs with runtime permissions granted."""
    for pkg in packages_to_uninstall:
        uninstall_package_best_effort(pkg)
    for apk_path in apk_paths:
        subprocess.run(["adb", "install", "-r", "-t", "-g", str(apk_path)], check=True, timeout=120)


def write_junit_xml(
    result: InstrumentationParseResult,
    output_path: Path,
    *,
    suite_name: str = "instrumentation",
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


def stream_instrument_command(
    cmd: Sequence[str],
    *,
    log_path: Path,
    cwd: Path,
    clock_fn: Callable[[], float] = time.monotonic,
) -> Tuple[int, str, InstrumentationParseResult]:
    """Stream an ``am instrument -w -r`` subprocess, logging stdout/stderr and parsing test outcomes."""
    log_path.parent.mkdir(parents=True, exist_ok=True)
    parser = InstrumentationStreamParser(clock_fn=clock_fn)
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


def validate_instrument_result(
    exit_code: int,
    parsed: InstrumentationParseResult,
    *,
    expected_single_case: Optional[Case] = None,
) -> Optional[str]:
    """Return an error string if ``am instrument`` crashed or finished incompletely, else None."""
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
