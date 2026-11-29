"""Run Jetpack Microbenchmark instrumentation tests and emit Allure + JSON outputs."""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

from infra.ci.benchmarks import find_benchmark_json_files
from infra.process import acquire_file_lock, stream_command
from infra.reporters.junit_converter import convert_junit_xml

MICROBENCHMARK_TASK = ":microbenchmark:connectedReleaseAndroidTest"
MICROBENCHMARK_BUILD = Path("microbenchmark/build")
MICROBENCHMARK_JUNIT_DIR = MICROBENCHMARK_BUILD / "outputs/androidTest-results/connected"
MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR = MICROBENCHMARK_BUILD / "outputs/connected_android_test_additional_output"
MICROBENCHMARK_ALLURE_DIR = Path("allure-results/android-microbenchmark")
EMULATOR_LOCK_NAME = "android-e2e"

BEST_EFFORT_ADB_COMMANDS: Tuple[Tuple[str, ...], ...] = (
    ("adb", "shell", "settings", "put", "global", "hide_error_dialogs", "1"),
    ("adb", "shell", "settings", "put", "secure", "anr_show_background", "0"),
    ("adb", "shell", "wm", "dismiss-keyguard"),
)


def prepare_device() -> None:
    """Suppress system dialogs and dismiss the keyguard on the connected device or emulator."""
    for cmd in BEST_EFFORT_ADB_COMMANDS:
        subprocess.run(list(cmd), check=False)


def _clean_previous_outputs(repo_root: Path) -> None:
    for rel in (
        MICROBENCHMARK_JUNIT_DIR,
        MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR,
        MICROBENCHMARK_ALLURE_DIR,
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
            parent_suite="Android Microbenchmarks",
            framework="android-junit",
            tags=["android-microbenchmark"],
        )
    return count


def build_gradle_command(
    *,
    suppress_emulator_error: bool = True,
    extra_gradle_args: Sequence[str] = (),
) -> List[str]:
    """Build the Gradle command for running `:microbenchmark:connectedReleaseAndroidTest`."""
    cmd: List[str] = ["gradle", "--console=plain", "--stacktrace", MICROBENCHMARK_TASK, "--rerun"]
    if suppress_emulator_error:
        cmd.append("-Pandroid.testInstrumentationRunnerArguments.androidx.benchmark.suppressErrors=EMULATOR")
    cmd.extend(extra_gradle_args)
    return cmd


def run_android_microbenchmark(
    extra_gradle_args: Sequence[str] = (),
    *,
    suppress_emulator_error: bool = True,
    repo_root: Path = Path("."),
) -> int:
    """Acquire the VM-wide emulator lock, run microbenchmarks, emit Allure XML, and verify JSON output."""
    with acquire_file_lock(EMULATOR_LOCK_NAME, vm_wide=True):
        prepare_device()
        _clean_previous_outputs(repo_root)
        log_path = repo_root / MICROBENCHMARK_BUILD / "ci-microbenchmark/gradle.log"
        log_path.parent.mkdir(parents=True, exist_ok=True)
        cmd = build_gradle_command(
            suppress_emulator_error=suppress_emulator_error,
            extra_gradle_args=extra_gradle_args,
        )
        code, _ = stream_command(cmd, log_path=log_path, cwd=repo_root)
        _publish_allure_results(
            repo_root / MICROBENCHMARK_JUNIT_DIR,
            repo_root / MICROBENCHMARK_ALLURE_DIR,
        )
        if code != 0:
            return code
        json_files = find_benchmark_json_files(repo_root / MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR)
        if not json_files:
            print(
                f"ERROR: {MICROBENCHMARK_TASK} succeeded but produced no *-benchmarkData.json under "
                f"{repo_root / MICROBENCHMARK_ADDITIONAL_OUTPUT_DIR}",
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
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    return run_android_microbenchmark(
        extra_gradle_args=extra,
        suppress_emulator_error=not args.no_suppress_emulator,
    )
