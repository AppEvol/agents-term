"""Unified CLI for CI automation, test runners, retries, Allure 3 reporting, and analytics."""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path
from typing import Any, Callable, Dict, Iterable, Optional, Sequence, Tuple

from infra.analytics.badges import generate_badges
from infra.analytics.outcomes import OUTCOMES_FILENAME, write_run_outcomes
from infra.ci.benchmarks import main as benchmarks_main
from infra.ci.ci_timing import main as ci_timing_main
from infra.ci.cleanup_releases import main as cleanup_releases_main
from infra.ci.daemon_traces import main as daemon_traces_main
from infra.ci.sync_test_roi import main as sync_test_roi_main
from infra.ci.verify_release_apk import main as verify_release_apk_main
from infra.reporters.allure_cli import main as allure_cli_main
from infra.reporters.allure_model import parse_key_values
from infra.reporters.ci_report import main as ci_report_main
from infra.reporters.junit_converter import convert_junit_xml
from infra.reporters.markdown import build_markdown_summary, write_summary_outputs
from infra.reporters.merger import merge_results
from infra.runners.android_e2e import main as android_e2e_main
from infra.runners.android_macrobenchmark import main as android_macrobenchmark_main
from infra.runners.android_microbenchmark import main as android_microbenchmark_main
from infra.runners.android_release_e2e import main as android_release_e2e_main
from infra.runners.android_retries import main as android_retries_main
from infra.runners.cargo_runner import parse_cargo_test_output, run_cargo_tests
from infra.runners.native_retries import main as native_retries_main
from infra.runners.unittest_runner import run_unittest_suite

DelegatedHandler = Callable[[Sequence[str]], int]

DELEGATED_SUBCOMMANDS: Dict[str, Tuple[str, DelegatedHandler]] = {
    "report": ("Generate (and optionally open) an Allure 3 HTML report", allure_cli_main),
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
    "process-benchmarks": ("Parse Jetpack Micro/Macrobenchmark JSON and write CI reports", benchmarks_main),
    "ci-timing": ("Report where a GitHub Actions CI run spent its time", ci_timing_main),
    "cleanup-releases": ("Prune old non-major CI GitHub Releases and git tags", cleanup_releases_main),
    "stage-daemon-traces": ("Stage daemon and Android Perfetto traces for GitHub Pages", daemon_traces_main),
    "test-roi": ("Sync CI test outcomes and build Test ROI ledger and HTML dashboard", sync_test_roi_main),
    "verify-release-apk": ("Verify an official signed Android release APK", verify_release_apk_main),
}


def _cmd_unittest(args: argparse.Namespace) -> int:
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


def _cmd_junit(args: argparse.Namespace) -> int:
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


def _cmd_cargo(args: argparse.Namespace) -> int:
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


def _cmd_merge(args: argparse.Namespace) -> int:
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


def _cmd_summary(args: argparse.Namespace) -> int:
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


def _cmd_badges(args: argparse.Namespace) -> int:
    metrics = generate_badges(
        Path(args.results_dir),
        Path(args.output_dir),
        commit_sha=args.commit or "",
        run_url=args.run_url or "",
        dashboard_url=args.dashboard_url or "",
    )
    print(f"Generated SVG badges and metrics.json ({metrics['passed']}/{metrics['total']} passed) in {args.output_dir}")
    return 0


def _cmd_ci_report(_args: argparse.Namespace) -> int:
    return ci_report_main()


def _cmd_outcomes(args: argparse.Namespace) -> int:
    out_path = Path(args.output)
    if out_path.is_dir():
        out_path = out_path / OUTCOMES_FILENAME
    outcomes = write_run_outcomes(Path(args.results_dir), out_path, os.environ)
    print(
        f"Wrote {out_path} ({len(outcomes['tests'])} tests, "
        f"{len(outcomes['failures'])} unresolved failures, {len(outcomes['recovered'])} recovered)"
    )
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra",
        description="Unified CI automation, test runner, retry, and Allure 3 reporting CLI for AgentsTerm",
    )
    subparsers = parser.add_subparsers(dest="subcommand", required=True)

    p_unit = subparsers.add_parser("unittest", help="Run Python unittest discovery and emit Allure JSON")
    p_unit.add_argument("--start-dir", required=True, help="Directory to discover tests from")
    p_unit.add_argument("--pattern", default="test*.py", help="Filename pattern (default: test*.py)")
    p_unit.add_argument("--top-level-dir", default=None, help="Top-level project directory for imports")
    p_unit.add_argument("--output", required=True, help="Allure results output directory")
    p_unit.add_argument("--parent-suite", required=True, help="Top-level Allure parentSuite label")
    p_unit.add_argument("--suite", default=None, help="Override suite label (e.g., matrix label)")
    p_unit.add_argument("--variant", default=None, help="Unique matrix variant prefix for fullName/historyId")
    p_unit.add_argument("--param", action="append", default=[], help="Test parameter KEY=VALUE (repeatable)")
    p_unit.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    p_unit.add_argument("--verbosity", type=int, default=2, help="unittest verbosity (default: 2)")
    p_unit.add_argument("--test-id", help="Run a single fully qualified unittest method")
    p_unit.add_argument("--completion-file", help="Create this marker only after a complete unittest run")
    p_unit.set_defaults(func=_cmd_unittest)

    p_junit = subparsers.add_parser("junit", help="Convert JUnit XML files to Allure JSON")
    p_junit.add_argument("--input", required=True, help="JUnit XML file or directory")
    p_junit.add_argument("--output", required=True, help="Allure results output directory")
    p_junit.add_argument("--parent-suite", required=True, help="Top-level Allure parentSuite label")
    p_junit.add_argument("--suite", default=None, help="Override suite label")
    p_junit.add_argument("--framework", default="junit4", help="Framework label (default: junit4)")
    p_junit.add_argument("--language", default="kotlin", help="Language label (default: kotlin)")
    p_junit.add_argument("--roborazzi-dir", default=None, help="Optional Roborazzi diff directory")
    p_junit.add_argument("--variant", default=None, help="Unique matrix variant prefix")
    p_junit.add_argument("--param", action="append", default=[], help="Test parameter KEY=VALUE (repeatable)")
    p_junit.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    p_junit.set_defaults(func=_cmd_junit)

    p_cargo = subparsers.add_parser("cargo", help="Run cargo test (or parse log) and emit Allure JSON")
    p_cargo.add_argument("--output", required=True, help="Allure results output directory")
    p_cargo.add_argument("--parent-suite", default="Rust VM Daemon", help="Top-level Allure parentSuite label")
    p_cargo.add_argument("--cwd", default=None, help="Working directory for cargo command")
    p_cargo.add_argument("--log-file", default=None, help="Parse an existing cargo test log instead of running")
    p_cargo.add_argument("--exit-code", type=int, default=0, help="Exit code to assume with --log-file")
    p_cargo.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    p_cargo.add_argument("command", nargs=argparse.REMAINDER, help="Cargo command after `--`")
    p_cargo.set_defaults(func=_cmd_cargo)

    p_merge = subparsers.add_parser("merge", help="Merge Allure result directories and write metadata")
    p_merge.add_argument("--input", action="append", required=True, help="Input directory (repeatable)")
    p_merge.add_argument("--output", required=True, help="Merged output directory")
    p_merge.add_argument("--env", action="append", default=[], help="environment.properties KEY=VALUE")
    p_merge.add_argument("--executor-name", default=None)
    p_merge.add_argument("--executor-type", default="github")
    p_merge.add_argument("--executor-url", default=None)
    p_merge.add_argument("--build-name", default=None)
    p_merge.add_argument("--build-url", default=None)
    p_merge.add_argument("--build-order", default=None)
    p_merge.set_defaults(func=_cmd_merge)

    p_summary = subparsers.add_parser("summary", help="Render Markdown summary from merged Allure results")
    p_summary.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    p_summary.add_argument("--artifact-name", default="allure-report", help="Uploaded artifact name")
    p_summary.add_argument("--report-url", default="", help="Workflow run URL")
    p_summary.add_argument("--dashboard-url", default="", help="Hosted Allure 3 GitHub Pages URL")
    p_summary.add_argument("--step-summary", default=os.environ.get("GITHUB_STEP_SUMMARY", ""))
    p_summary.add_argument("--github-output", default="")
    p_summary.set_defaults(func=_cmd_summary)

    p_badges = subparsers.add_parser("badges", help="Generate self-hosted SVG metric badges and metrics.json")
    p_badges.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    p_badges.add_argument("--output-dir", required=True, help="Report output directory (writes badges/*.svg)")
    p_badges.add_argument("--commit", default="", help="Commit SHA associated with the run")
    p_badges.add_argument("--run-url", default="", help="Workflow run URL")
    p_badges.add_argument("--dashboard-url", default="", help="Hosted Allure 3 GitHub Pages URL")
    p_badges.set_defaults(func=_cmd_badges)

    p_ci = subparsers.add_parser("ci-report", help="Run the full CI Allure 3 merge, summary, HTML, and Pages pipeline")
    p_ci.set_defaults(func=_cmd_ci_report)

    p_outcomes = subparsers.add_parser(
        "outcomes", help="Extract compact per-run outcomes.json from merged Allure results"
    )
    p_outcomes.add_argument("--results-dir", required=True, help="Merged Allure results directory")
    p_outcomes.add_argument("--output", required=True, help="Output file or directory for outcomes.json")
    p_outcomes.set_defaults(func=_cmd_outcomes)

    for name, (help_text, _handler) in DELEGATED_SUBCOMMANDS.items():
        subparsers.add_parser(name, help=help_text, add_help=False)

    return parser


def main(argv: Optional[Iterable[str]] = None) -> int:
    raw = list(sys.argv[1:] if argv is None else argv)
    if raw and raw[0] in DELEGATED_SUBCOMMANDS:
        subcommand = raw[0]
        _, handler = DELEGATED_SUBCOMMANDS[subcommand]
        rest = raw[1:]
        if subcommand == "test-roi" and rest and rest[0] == "--":
            rest = rest[1:]
        return int(handler(rest))
    parser = build_parser()
    args = parser.parse_args(raw)
    return int(args.func(args))
