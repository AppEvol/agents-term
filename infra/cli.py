"""Unified CLI for CI policy, release automation, test runners, and reporting."""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, Optional, Sequence, Tuple

from infra.github import wait_artifact_main
from infra.policy.change_check import main as change_check_main
from infra.policy.ci_gate import main as ci_gate_main
from infra.release.build_android import build_android_unit_main, build_release_apk_main
from infra.release.build_daemon import main as build_daemon_main
from infra.release.cleanup import main as cleanup_releases_main
from infra.release.publish import main as publish_releases_main
from infra.release.verify_apk import main as verify_release_apk_main
from infra.release.version import is_official_release_main, set_build_version_env_main
from infra.reporting.allure_cli import main as allure_cli_main
from infra.reporting.allure_model import parse_key_values
from infra.reporting.badges import generate_badges
from infra.reporting.benchmarks import main as benchmarks_main
from infra.reporting.ci_report import main as ci_report_main
from infra.reporting.ci_runtime import main as ci_runtime_main
from infra.reporting.ci_timing import main as ci_timing_main
from infra.reporting.daemon_traces import main as daemon_traces_main
from infra.reporting.junit_converter import convert_junit_xml
from infra.reporting.markdown import build_markdown_summary, write_summary_outputs
from infra.reporting.merger import merge_results
from infra.reporting.outcomes import OUTCOMES_FILENAME, write_run_outcomes
from infra.reporting.pages_site import main as stage_pages_site_main
from infra.reporting.sync_test_roi import main as sync_test_roi_main
from infra.runners.android_e2e import main as android_e2e_main
from infra.runners.android_macrobenchmark import main as android_macrobenchmark_main
from infra.runners.android_microbenchmark import main as android_microbenchmark_main
from infra.runners.android_release_e2e import main as android_release_e2e_main
from infra.runners.android_retries import main as android_retries_main
from infra.runners.cargo_runner import parse_cargo_test_output, run_cargo_tests
from infra.runners.docker_vm import main as docker_vm_main
from infra.runners.native_retries import main as native_retries_main
from infra.runners.rust_fuzz import main as rust_fuzz_main
from infra.runners.unittest_runner import run_unittest_suite

CommandHandler = Callable[[Sequence[str]], int]


def _add_unittest_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--start-dir", required=True, help="Directory to discover tests from")
    parser.add_argument("--pattern", default="test*.py", help="Filename pattern (default: test*.py)")
    parser.add_argument("--top-level-dir", default=None, help="Top-level project directory for imports")
    parser.add_argument("--output", required=True, help="Allure results output directory")
    parser.add_argument("--parent-suite", required=True, help="Top-level Allure parentSuite label")
    parser.add_argument("--suite", default=None, help="Override suite label (e.g., matrix label)")
    parser.add_argument("--variant", default=None, help="Unique matrix variant prefix for fullName/historyId")
    parser.add_argument("--param", action="append", default=[], help="Test parameter KEY=VALUE (repeatable)")
    parser.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    parser.add_argument("--verbosity", type=int, default=2, help="unittest verbosity (default: 2)")
    parser.add_argument("--test-id", help="Run a single fully qualified unittest method")
    parser.add_argument("--completion-file", help="Create this marker only after a complete unittest run")


def _run_unittest_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra unittest",
        description="Run Python unittest discovery and emit Allure JSON",
    )
    _add_unittest_arguments(parser)
    args = parser.parse_args(list(argv))
    params = [{"name": k, "value": v} for k, v in parse_key_values(args.param, "--param")]
    completion_file = Path(args.completion_file) if args.completion_file else None
    return run_unittest_suite(
        start_dir=args.start_dir,
        output_dir=Path(args.output),
        parent_suite=args.parent_suite,
        pattern=args.pattern,
        top_level_dir=args.top_level_dir,
        suite_override=args.suite,
        variant=args.variant,
        parameters=params,
        tags=args.tag,
        verbosity=args.verbosity,
        test_id=args.test_id,
        completion_file=completion_file,
    )


def _run_junit_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra junit",
        description="Convert JUnit XML files to Allure JSON",
    )
    parser.add_argument("--input", required=True, help="JUnit XML file or directory")
    parser.add_argument("--output", required=True, help="Allure results output directory")
    parser.add_argument("--parent-suite", required=True, help="Top-level Allure parentSuite label")
    parser.add_argument("--suite", default=None, help="Override suite label")
    parser.add_argument("--framework", default="junit4", help="Framework label (default: junit4)")
    parser.add_argument("--language", default="kotlin", help="Language label (default: kotlin)")
    parser.add_argument("--roborazzi-dir", default=None, help="Optional Roborazzi diff directory")
    parser.add_argument("--variant", default=None, help="Unique matrix variant prefix")
    parser.add_argument("--param", action="append", default=[], help="Test parameter KEY=VALUE (repeatable)")
    parser.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    args = parser.parse_args(list(argv))
    params = [{"name": k, "value": v} for k, v in parse_key_values(args.param, "--param")]
    roborazzi_dir = Path(args.roborazzi_dir) if args.roborazzi_dir else None
    count = convert_junit_xml(
        input_path=Path(args.input),
        output_dir=Path(args.output),
        parent_suite=args.parent_suite,
        framework=args.framework,
        language=args.language,
        roborazzi_dir=roborazzi_dir,
        suite_override=args.suite,
        variant=args.variant,
        parameters=params,
        tags=args.tag,
    )
    print(f"Converted {count} JUnit test result(s) into {args.output}")
    return 0


def _add_cargo_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--output", required=True, help="Allure results output directory")
    parser.add_argument("--parent-suite", default="Rust VM Daemon", help="Top-level Allure parentSuite label")
    parser.add_argument("--cwd", default=None, help="Working directory for cargo command")
    parser.add_argument("--log-file", default=None, help="Parse an existing cargo test log instead of running")
    parser.add_argument("--exit-code", type=int, default=0, help="Exit code to assume with --log-file")
    parser.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    parser.add_argument("command", nargs=argparse.REMAINDER, help="Cargo command after `--`")


def _run_cargo_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra cargo",
        description="Run cargo test (or parse log) and emit Allure JSON",
    )
    _add_cargo_arguments(parser)
    args = parser.parse_args(list(argv))
    output_dir = Path(args.output)
    if args.log_file:
        text = Path(args.log_file).read_text(encoding="utf-8", errors="replace")
        count = parse_cargo_test_output(
            output_text=text,
            output_dir=output_dir,
            parent_suite=args.parent_suite,
            exit_code=args.exit_code,
            tags=args.tag,
        )
        print(f"Parsed {count} Rust test result(s) into {output_dir}")
        return args.exit_code

    cmd = list(args.command)
    if cmd and cmd[0] == "--":
        cmd = cmd[1:]
    if not cmd:
        print("error: cargo subcommand requires -- <command...> or --log-file", file=sys.stderr)
        return 2

    code, _ = run_cargo_tests(
        cmd,
        output_dir,
        cwd=args.cwd,
        parent_suite=args.parent_suite,
        tags=args.tag,
    )
    return code


def _run_merge_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra merge",
        description="Merge Allure result directories and write metadata",
    )
    parser.add_argument("--input", action="append", required=True, help="Input directory (repeatable)")
    parser.add_argument("--output", required=True, help="Merged output directory")
    parser.add_argument("--env", action="append", default=[], help="environment.properties KEY=VALUE")
    parser.add_argument("--executor-name", default=None)
    parser.add_argument("--executor-type", default="github")
    parser.add_argument("--executor-url", default=None)
    parser.add_argument("--build-name", default=None)
    parser.add_argument("--build-url", default=None)
    parser.add_argument("--build-order", default=None)
    args = parser.parse_args(list(argv))
    env_pairs = parse_key_values(args.env, "--env")
    executor: Optional[Dict[str, Any]] = None
    if any((args.executor_name, args.executor_url, args.build_name, args.build_url, args.build_order)):
        executor = {
            "name": args.executor_name or "CI",
            "type": args.executor_type or "github",
            "url": args.executor_url,
            "buildName": args.build_name,
            "buildUrl": args.build_url,
            "buildOrder": args.build_order,
        }
    count = merge_results(
        input_dirs=[Path(p) for p in args.input],
        output_dir=Path(args.output),
        env_pairs=env_pairs,
        executor=executor,
    )
    print(f"Merged {count} Allure test result(s) into {args.output}")
    return 0


def _run_summary_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra summary",
        description="Render Markdown summary from merged Allure results",
    )
    parser.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    parser.add_argument("--artifact-name", default="allure-report", help="Uploaded artifact name")
    parser.add_argument("--report-url", default="", help="Workflow run URL")
    parser.add_argument("--dashboard-url", default="", help="Hosted Allure 3 GitHub Pages URL")
    parser.add_argument("--step-summary", default=os.environ.get("GITHUB_STEP_SUMMARY", ""))
    parser.add_argument("--github-output", default="")
    args = parser.parse_args(list(argv))
    markdown, count = build_markdown_summary(
        Path(args.results_dir),
        artifact_name=args.artifact_name,
        report_url=args.report_url or "",
        dashboard_url=args.dashboard_url or "",
    )
    sys.stdout.write(markdown)
    write_summary_outputs(
        markdown,
        count,
        step_summary=Path(args.step_summary) if args.step_summary else None,
        github_output=Path(args.github_output) if args.github_output else None,
    )
    return 0


def _run_badges_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra badges",
        description="Generate self-hosted SVG metric badges and metrics.json",
    )
    parser.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    parser.add_argument("--output-dir", required=True, help="Report output directory (writes badges/*.svg)")
    parser.add_argument("--commit", default="", help="Commit SHA associated with the run")
    parser.add_argument("--run-url", default="", help="Workflow run URL")
    parser.add_argument("--dashboard-url", default="", help="Hosted Allure 3 GitHub Pages URL")
    args = parser.parse_args(list(argv))
    metrics = generate_badges(
        Path(args.results_dir),
        Path(args.output_dir),
        commit_sha=args.commit or "",
        run_url=args.run_url or "",
        dashboard_url=args.dashboard_url or "",
    )
    print(f"Generated SVG badges and metrics.json ({metrics['passed']}/{metrics['total']} passed) in {args.output_dir}")
    return 0


def _run_ci_report_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra ci-report",
        description="Run the full CI Allure 3 merge, summary, HTML, and Pages pipeline",
    )
    parser.parse_args(list(argv))
    return ci_report_main()


def _run_outcomes_cmd(argv: Sequence[str]) -> int:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra outcomes",
        description="Extract compact per-run outcomes.json from merged Allure results",
    )
    parser.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    parser.add_argument("--output", required=True, help="Output file or directory for outcomes.json")
    args = parser.parse_args(list(argv))
    out_path = Path(args.output)
    if out_path.is_dir():
        out_path = out_path / OUTCOMES_FILENAME
    outcomes = write_run_outcomes(Path(args.results_dir), out_path, os.environ)
    print(
        f"Wrote {out_path} ({len(outcomes['tests'])} tests, "
        f"{len(outcomes['failures'])} unresolved failures, {len(outcomes['recovered'])} recovered)"
    )
    return 0


def _run_test_roi_cmd(argv: Sequence[str]) -> int:
    rest = list(argv)
    if rest and rest[0] == "--":
        rest = rest[1:]
    return int(sync_test_roi_main(rest))


COMMANDS: Dict[str, Tuple[str, CommandHandler]] = {
    # Policy & GitHub Actions plumbing
    "change-check": ("Detect daemon/test/docs changes and reuse verified cached binaries", change_check_main),
    "ci-gate": ("Enforce required CI workflow results for branch protection", ci_gate_main),
    "wait-artifact": ("Wait for a GitHub Actions artifact to appear in the run API", wait_artifact_main),
    # Release & build automation
    "is-official-release": ("Check whether VERSION designates an official release build", is_official_release_main),
    "set-build-version-env": ("Export APP_VERSION_CODE and APP_VERSION_NAME to GITHUB_ENV", set_build_version_env_main),
    "build-daemon": ("Build static Linux musl Rust daemon binaries and verify build hash", build_daemon_main),
    "build-android-unit": ("Run Android Lint, unit tests, and build debug/benchmark APKs", build_android_unit_main),
    "build-release-apk": ("Build, sign, and verify the official Android release APK", build_release_apk_main),
    "verify-release-apk": ("Verify an official signed Android release APK", verify_release_apk_main),
    "publish-releases": ("Publish versioned GitHub Release and update rolling aliases", publish_releases_main),
    "cleanup-releases": ("Prune old non-major CI GitHub Releases and git tags", cleanup_releases_main),
    # Test, fuzz, VM, and benchmark runners
    "unittest": ("Run Python unittest discovery and emit Allure JSON", _run_unittest_cmd),
    "junit": ("Convert JUnit XML files to Allure JSON", _run_junit_cmd),
    "cargo": ("Run cargo test (or parse log) and emit Allure JSON", _run_cargo_cmd),
    "native-retries": ("Run Python unittest or Cargo suite with per-case isolated retries", native_retries_main),
    "android-retries": ("Run Android Gradle unit/E2E suite with isolated retries and lock", android_retries_main),
    "android-e2e": ("Configure ADB tunnels, record Perfetto trace, and run Android E2E", android_e2e_main),
    "android-release-e2e": (
        "Run R8-minified, non-debuggable Release APK E2E verification on emulator",
        android_release_e2e_main,
    ),
    "android-microbenchmark": (
        "Run Android Jetpack Microbenchmarks on emulator or device",
        android_microbenchmark_main,
    ),
    "android-macrobenchmark": (
        "Run Android Jetpack Macrobenchmarks and extract Baseline Profile",
        android_macrobenchmark_main,
    ),
    "rust-fuzz": ("Build and run bounded libFuzzer + ASan daemon fuzz targets", rust_fuzz_main),
    "docker-vm": ("Start or stop the zero-dependency CI Docker E2E VM container", docker_vm_main),
    # Reporting, dashboards, and Pages staging
    "report": ("Generate (and optionally open) an Allure 3 HTML report", allure_cli_main),
    "merge": ("Merge Allure result directories and write metadata", _run_merge_cmd),
    "summary": ("Render Markdown summary from merged Allure results", _run_summary_cmd),
    "badges": ("Generate self-hosted SVG metric badges and metrics.json", _run_badges_cmd),
    "ci-report": ("Run the full CI Allure 3 merge, summary, HTML, and Pages pipeline", _run_ci_report_cmd),
    "outcomes": ("Extract compact per-run outcomes.json from merged Allure results", _run_outcomes_cmd),
    "process-benchmarks": ("Parse Jetpack Micro/Macrobenchmark JSON and write CI reports", benchmarks_main),
    "stage-pages-site": (
        "Stage unified GitHub Pages site bundle (Allure, benchmarks, ROI, viewer)",
        stage_pages_site_main,
    ),
    "stage-perfetto-traces": ("Stage daemon and Android Perfetto traces for GitHub Pages", daemon_traces_main),
    "test-roi": ("Sync CI test outcomes and build Test ROI ledger and HTML dashboard", _run_test_roi_cmd),
    "ci-runtime": ("Collect recent CI run times and render badge, JSON, and HTML dashboard", ci_runtime_main),
    "ci-timing": ("Report where a GitHub Actions CI run spent its time", ci_timing_main),
}


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra",
        description="Unified CI policy, release, runner, and reporting CLI for AgentsTerm",
    )
    subparsers = parser.add_subparsers(dest="subcommand", required=True)
    for name, (help_text, _handler) in COMMANDS.items():
        if name == "unittest":
            _add_unittest_arguments(subparsers.add_parser(name, help=help_text))
        elif name == "cargo":
            _add_cargo_arguments(subparsers.add_parser(name, help=help_text))
        else:
            subparsers.add_parser(name, help=help_text, add_help=False)
    return parser


def main(argv: Optional[Iterable[str]] = None) -> int:
    raw = list(sys.argv[1:] if argv is None else argv)
    if raw and raw[0] in COMMANDS:
        _, handler = COMMANDS[raw[0]]
        return int(handler(raw[1:]))
    parser = build_parser()
    parser.parse_args(raw)
    return 2
