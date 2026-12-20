"""Run a Gradle test task and verify each isolated retry against fresh JUnit XML."""

from __future__ import annotations

import argparse
import json
import re
import shutil
import sys
import xml.etree.ElementTree as ET
from contextlib import contextmanager
from dataclasses import dataclass
from functools import partial
from pathlib import Path
from typing import Dict, Generator, List, Optional, Sequence, Tuple

from infra.process import acquire_file_lock, stream_command
from infra.process import lock_path_for as process_lock_path_for
from infra.reporting.junit_converter import convert_junit_xml
from infra.retry import record_attempt, retry_case

Case = Tuple[str, str]
BUILD = Path("android/app/build")
PROJECT_DIR_RE = re.compile(r'project\(\s*"(:[^"]+)"\s*\)\.projectDir\s*=\s*file\(\s*"([^"]+)"\s*\)')
KOTLIN_JVM_PLUGIN_RE = re.compile(r'(?:id\(\s*"org\.jetbrains\.kotlin\.jvm"\s*\)|libs\.plugins\.kotlin\.jvm)\b')


@dataclass(frozen=True)
class ModuleTarget:
    module: str
    task: str
    results: Path
    report: Path
    goldens: Optional[Path] = None

    @property
    def slug(self) -> str:
        return self.module.lstrip(":").replace(":", "-")


@dataclass(frozen=True)
class Suite:
    task_name: str
    results_rel: str
    report_rel: str
    parent: str
    framework: str
    multi_module: bool = False
    vm_wide_lock: bool = False


SUITES = {
    "android-unit": Suite(
        "testDebugUnitTest",
        "build/test-results/testDebugUnitTest",
        "build/reports/tests/testDebugUnitTest",
        "Android Unit Tests",
        "junit4",
        multi_module=True,
    ),
    "android-e2e": Suite(
        "connectedDebugAndroidTest",
        "build/outputs/androidTest-results/connected",
        "build/reports/androidTests/connected",
        "Android Instrumented E2E",
        "android-junit",
        vm_wide_lock=True,
    ),
}


def _has_unit_tests(project_dir: Path) -> bool:
    test_dir = project_dir / "src" / "test"
    if not test_dir.is_dir():
        return False
    return any(test_dir.rglob("*.kt")) or any(test_dir.rglob("*.java"))


def _is_kotlin_jvm_module(project_dir: Path) -> bool:
    build_file = project_dir / "build.gradle.kts"
    if not build_file.is_file():
        return False
    return bool(KOTLIN_JVM_PLUGIN_RE.search(build_file.read_text(encoding="utf-8")))


def _target_for(
    suite: Suite,
    module: str,
    project_dir: Path,
    *,
    jvm_only: bool = False,
) -> ModuleTarget:
    task_name = "test" if jvm_only else suite.task_name
    results_rel = "build/test-results/test" if jvm_only else suite.results_rel
    report_rel = "build/reports/tests/test" if jvm_only else suite.report_rel
    goldens = project_dir / "build/outputs/roborazzi" if suite.framework == "junit4" and not jvm_only else None
    return ModuleTarget(
        module=module,
        task=f"{module}:{task_name}",
        results=project_dir / results_rel,
        report=project_dir / report_rel,
        goldens=goldens,
    )


def resolve_targets(tag: str, repo_root: Path = Path(".")) -> List[ModuleTarget]:
    suite = SUITES[tag]
    if not suite.multi_module:
        return [_target_for(suite, ":app", Path("android/app"))]

    settings_file = repo_root / "settings.gradle.kts"
    if settings_file.is_file():
        targets: List[ModuleTarget] = []
        for module, rel_dir in PROJECT_DIR_RE.findall(settings_file.read_text(encoding="utf-8")):
            project_dir = Path(rel_dir)
            full_dir = repo_root / project_dir
            if _has_unit_tests(full_dir):
                targets.append(_target_for(suite, module, project_dir, jvm_only=_is_kotlin_jvm_module(full_dir)))
        if targets:
            return targets
    return [_target_for(suite, ":app", Path("android/app"))]


def read_cases(results: Path) -> Dict[Case, str]:
    cases: Dict[Case, str] = {}
    if not results.is_dir():
        return cases
    for report in sorted(results.rglob("TEST-*.xml")):
        root = ET.parse(report).getroot()
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        tests = [test for suite in suites for test in suite.findall("testcase")]
        if root.tag not in ("testsuite", "testsuites") or int(root.attrib["tests"]) != len(tests):
            raise ValueError(f"Incomplete JUnit suite in {report}")
        if any(int(suite.attrib["tests"]) != len(suite.findall("testcase")) for suite in suites):
            raise ValueError(f"Incomplete JUnit suite in {report}")
        for test in tests:
            case = test.attrib["classname"], test.attrib["name"]
            if not all(case) or case in cases:
                raise ValueError(f"Ambiguous case {case} in {report}")
            status = "passed"
            for tag, outcome in (("failure", "failed"), ("error", "broken"), ("skipped", "skipped")):
                if test.find(tag) is not None:
                    status = outcome
                    break
            cases[case] = status
    return cases


def validate_run(
    suite: Suite,
    targets: Sequence[ModuleTarget],
    log: str,
    code: int,
    cases_by_task: Dict[str, Dict[Case, str]],
) -> None:
    total_cases = sum(len(task_cases) for task_cases in cases_by_task.values())
    failures_by_task = {
        task: sum(status in ("failed", "broken") for status in task_cases.values())
        for task, task_cases in cases_by_task.items()
    }
    total_failures = sum(failures_by_task.values())
    if not total_cases or bool(code) != bool(total_failures):
        raise ValueError(f"Gradle exit {code} disagrees with {total_cases} cases and {total_failures} failures")
    missing = [target.task for target in targets if not cases_by_task.get(target.task)]
    if missing:
        raise ValueError(f"Missing JUnit results for tasks: {', '.join(missing)}")
    expected_failed = [target.task for target in targets if failures_by_task.get(target.task, 0) > 0]
    if code:
        failed_in_log = re.findall(
            r"^Execution failed for task '([^']+)'(?: \(registered by plugin '[^']+'\))?\.$",
            log,
            re.MULTILINE,
        )
        notices = re.findall(r"^> There were failing tests\. See the report at:", log, re.MULTILINE)
        if (
            len(failed_in_log) != len(expected_failed)
            or set(failed_in_log) != set(expected_failed)
            or len(notices) != len(expected_failed)
        ):
            raise ValueError("Gradle failed outside test assertions")
    if suite.framework == "android-junit":
        device_runs = re.findall(r"^Running tests on devices: .+$", log, re.MULTILINE)
        if len(device_runs) != len(targets):
            raise ValueError(
                f"Emulator device run marker count {len(device_runs)} disagrees with {len(targets)} target(s)"
            )
        expected_footer = "BUILD FAILED" if code else "BUILD SUCCESSFUL"
        if not re.search(rf"^{expected_footer}\b", log, re.MULTILINE):
            raise ValueError(f"Gradle log missing '{expected_footer}' marker")
    elif code:
        counts = sorted(
            (int(done), int(failed))
            for done, failed in re.findall(r"^(\d+) tests? completed, (\d+) failed", log, re.MULTILINE)
        )
        expected_counts = sorted((len(cases_by_task[task]), failures_by_task[task]) for task in expected_failed)
        if counts != expected_counts:
            raise ValueError(
                f"Gradle's completed/failed counts {counts} disagree with the JUnit cases {expected_counts}"
            )


def publish(tag: str, stage: Path, attempt: int) -> None:
    suite = SUITES[tag]
    output = Path("allure-results") / tag
    converted = stage / "allure"
    for report in sorted((stage / "results").rglob("TEST-*.xml")):
        convert_junit_xml(
            input_path=report,
            output_dir=converted,
            parent_suite=suite.parent,
            framework=suite.framework,
            tags=[tag],
            roborazzi_dir=stage / "goldens",
        )
    output.mkdir(parents=True, exist_ok=True)
    for file in converted.iterdir():
        if attempt and file.name.endswith("-result.json"):
            payload = json.loads(file.read_text(encoding="utf-8"))
            record_attempt(payload, attempt)
            file.write_text(json.dumps(payload), encoding="utf-8")
        file.rename(output / file.name)
    converted.rmdir()


def _clean_outputs(targets: Sequence[ModuleTarget]) -> None:
    for target in targets:
        for path in (target.results, target.report, target.goldens):
            if path is not None and path.is_dir():
                shutil.rmtree(path)


def _archive_outputs(targets: Sequence[ModuleTarget], stage: Path) -> Dict[str, Path]:
    results_by_task: Dict[str, Path] = {}
    if len(targets) == 1:
        target = targets[0]
        if target.results.is_dir():
            target.results.rename(stage / "results")
        if target.report.is_dir():
            target.report.rename(stage / "html")
        if target.goldens is not None and target.goldens.is_dir():
            goldens_root = stage / "goldens"
            goldens_root.mkdir(parents=True, exist_ok=True)
            target.goldens.rename(goldens_root / target.slug)
        results_by_task[target.task] = stage / "results"
        return results_by_task

    results_root = stage / "results"
    html_root = stage / "html"
    results_root.mkdir(parents=True, exist_ok=True)
    html_root.mkdir(parents=True, exist_ok=True)
    for target in targets:
        dest_results = results_root / target.slug
        if target.results.is_dir():
            target.results.rename(dest_results)
        if target.report.is_dir():
            target.report.rename(html_root / target.slug)
        if target.goldens is not None and target.goldens.is_dir():
            goldens_root = stage / "goldens"
            goldens_root.mkdir(parents=True, exist_ok=True)
            target.goldens.rename(goldens_root / target.slug)
        results_by_task[target.task] = dest_results
    return results_by_task


def run_gradle(
    tag: str,
    args: Sequence[str],
    stage: Path,
    selected: Optional[Case],
    attempt: int,
    targets: Optional[Sequence[ModuleTarget]] = None,
) -> Tuple[Dict[Case, str], Dict[Case, ModuleTarget]]:
    suite = SUITES[tag]
    resolved_targets = list(targets) if targets is not None else resolve_targets(tag)
    # Force --rerun on isolated retries (attempt > 0 / selected case) and instrumented emulator
    # runs. On attempt 0 of android-unit, omit --rerun so Gradle's build cache can restore
    # TEST-*.xml for unchanged modules even after _clean_outputs removes prior outputs.
    force_rerun = bool(attempt) or selected is not None or tag != "android-unit"
    command: List[str] = ["gradle", "--console=plain", "--stacktrace"]
    if len(resolved_targets) > 1:
        command.append("--continue")
    for target in resolved_targets:
        command.append(target.task)
        if force_rerun:
            command.append("--rerun")
    command.extend(args)
    if selected:
        if len(resolved_targets) != 1:
            raise ValueError("Isolated retry requires a single module target")
        cls, method = selected
        if tag == "android-unit":
            command.extend(["--tests", f"{cls}.{method}"])
        else:
            command.append(f"-Pandroid.testInstrumentationRunnerArguments.class={cls}#{method}")

    stage.mkdir(parents=True)
    _clean_outputs(resolved_targets)

    log_path = stage / "gradle.log"
    code, log_text = stream_command(command, log_path=log_path)

    results_by_task = _archive_outputs(resolved_targets, stage)
    cases_by_task: Dict[str, Dict[Case, str]] = {}
    cases: Dict[Case, str] = {}
    case_targets: Dict[Case, ModuleTarget] = {}
    for target in resolved_targets:
        task_cases = read_cases(results_by_task[target.task])
        cases_by_task[target.task] = task_cases
        for case, status in task_cases.items():
            if case in cases:
                raise ValueError(f"Duplicate test case {case} across modules")
            cases[case] = status
            case_targets[case] = target

    if not attempt and cases:
        publish(tag, stage, attempt)
    validate_run(suite, resolved_targets, log_text, code, cases_by_task)
    if selected and list(cases) != [selected]:
        raise ValueError(f"Requested {selected} but Gradle ran {list(cases)}")
    if attempt:
        publish(tag, stage, attempt)
    return cases, case_targets


def run_isolated(
    tag: str,
    args: Sequence[str],
    folder: Path,
    case: Case,
    target: ModuleTarget,
    attempt: int,
) -> Optional[str]:
    try:
        cases, _ = run_gradle(
            tag,
            args,
            folder / f"attempt-{attempt}",
            case,
            attempt,
            targets=[target],
        )
        return cases[case]
    except (KeyError, ValueError, ET.ParseError) as exc:
        print(f"Invalid retry for {case}: {exc}", file=sys.stderr)
        return None


def lock_path_for(tag: str, cwd: Optional[Path] = None) -> Path:
    return process_lock_path_for(tag, vm_wide=SUITES[tag].vm_wide_lock, cwd=cwd)


@contextmanager
def acquire_suite_lock(tag: str) -> Generator[None, None, None]:
    # Gradle's own lock ends before we archive results or launch an isolated retry.
    # Keeping the lock file outside android/app/build ensures `gradle clean` cannot unlink a held lock.
    with acquire_file_lock(tag, vm_wide=SUITES[tag].vm_wide_lock):
        yield


def run_suite(tag: str, gradle_args: Sequence[str], folder: Path) -> bool:
    for old in (folder, Path("allure-results") / tag):
        if old.is_dir():
            shutil.rmtree(old)
    try:
        cases, case_targets = run_gradle(tag, gradle_args, folder / "original", None, 0)
    except (KeyError, ValueError, ET.ParseError) as exc:
        print(f"Incomplete original suite: {exc}", file=sys.stderr)
        return False
    passed = True
    failures = [(case, case_targets[case]) for case, status in cases.items() if status in ("failed", "broken")]
    for index, (case, target) in enumerate(failures, 1):
        callback = partial(run_isolated, tag, gradle_args, folder / f"failure-{index}", case, target)
        if not retry_case(".".join(case), callback):
            passed = False
    return passed


def run_suite_locked(tag: str, gradle_args: Sequence[str] = ()) -> bool:
    folder = BUILD / "ci-test-attempts" / tag
    with acquire_suite_lock(tag):
        return run_suite(tag, gradle_args, folder)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tag", choices=SUITES)
    parser.add_argument("gradle_args", nargs=argparse.REMAINDER)
    args = parser.parse_args(list(argv) if argv is not None else None)
    return 0 if run_suite_locked(args.tag, args.gradle_args) else 1
