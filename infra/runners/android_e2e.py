"""Forward CI Docker VM ports into the Android emulator, record a Perfetto trace, and run E2E tests."""

from __future__ import annotations

import argparse
import subprocess
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

from infra.process import stream_command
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

DEFAULT_INSTRUMENTATION_ARGS: Tuple[str, ...] = (
    "-Pandroid.testInstrumentationRunnerArguments.realVmSshHost=127.0.0.1",
    "-Pandroid.testInstrumentationRunnerArguments.realVmSshPort=2222",
    "-Pandroid.testInstrumentationRunnerArguments.realVmSshUser=vmuser",
    "-Pandroid.testInstrumentationRunnerArguments.realVmSshPass=agentsterm-e2e-pass",
    "-Pandroid.testInstrumentationRunnerArguments.realVmDaemonPort=7591",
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


def run_android_e2e(
    extra_gradle_args: Sequence[str] = (),
    *,
    build_only: bool = False,
    record_perfetto: bool = True,
    trace_dir: Optional[Path] = None,
    repo_root: Path = Path("."),
) -> int:
    """Prepare the emulator, record an Android Perfetto trace, and run the locked android-e2e suite."""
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
        output_path=resolved_trace_dir / TRACE_FILENAME,
        enabled=record_perfetto,
    ):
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
    args, extra = parser.parse_known_args(list(argv) if argv is not None else None)
    try:
        return run_android_e2e(
            extra,
            build_only=args.build_only,
            record_perfetto=not args.no_perfetto,
            trace_dir=args.trace_dir,
        )
    except subprocess.CalledProcessError as exc:
        return exc.returncode or 1
