"""CI runner for Python unittest and Cargo suites with per-case isolated retries."""

from __future__ import annotations

import argparse
import os
import re
import subprocess
import sys
import tempfile
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence

from infra import REPO_ROOT
from infra.reporting.allure_model import read_results, write_result
from infra.retry import record_attempt, retry_case
from infra.runners.cargo_runner import (
    CARGO_DOCTEST_RE,
    CARGO_RUNNING_RE,
    CARGO_SUMMARY_RE,
    normalize_cargo_target,
    run_cargo_tests,
)

CARGO_COUNTS = re.compile(r"(\d+) passed; (\d+) failed; (\d+) ignored; (\d+) measured; (\d+) filtered out;")
CARGO_SELECTOR = re.compile(r"error: (?:doc)?test failed, to rerun pass `(--(?:bin|test) [\w-]+|--lib|--doc)`")


def _pythonpath_env() -> Dict[str, str]:
    env = dict(os.environ)
    repo_root_str = str(REPO_ROOT)
    parts = [p for p in env.get("PYTHONPATH", "").split(os.pathsep) if p]
    if repo_root_str not in parts:
        env["PYTHONPATH"] = os.pathsep.join([repo_root_str, *parts])
    return env


def run_python(cmd: List[str], folder: Path) -> int:
    complete = folder / "unittest-complete"
    complete.unlink(missing_ok=True)
    code = subprocess.run(
        [*cmd, "--completion-file", str(complete)],
        env=_pythonpath_env(),
        check=False,
    ).returncode
    if not complete.is_file():
        return 2
    complete.unlink()
    return code


def cargo_failed_targets(log: str, records: List[Dict[str, Any]]) -> Optional[Dict[str, List[str]]]:
    """Accept only completed libtest targets and ordinary Cargo test-failure diagnostics."""
    counts: Dict[str, Counter] = defaultdict(Counter)
    seen = set()
    for case in records:
        if case["historyId"] in seen:
            return None
        seen.add(case["historyId"])
        suite = next(label["value"] for label in case["labels"] if label["name"] == "suite")
        counts[suite][case["status"]] += 1
    selectors: Dict[str, List[str]] = {}
    target = None
    failed = None
    for line in log.splitlines():
        running = CARGO_RUNNING_RE.fullmatch(line)
        docs = CARGO_DOCTEST_RE.fullmatch(line)
        header = running or docs
        if header:
            if target or failed:
                return None
            target = normalize_cargo_target(header[1]) if running else f"Doc-tests ({header[1].strip()})"
        elif summary := CARGO_SUMMARY_RE.fullmatch(line):
            summary_counts = CARGO_COUNTS.search(line)
            if target is None or summary_counts is None:
                return None
            passed, failures, ignored, measured, _filtered = map(int, summary_counts.groups())
            if measured or (summary[1] == "FAILED") != bool(failures):
                return None
            observed = counts.pop(target, Counter())
            if (observed["passed"], observed["failed"], observed["skipped"]) != (passed, failures, ignored):
                return None
            failed = target if summary[1] == "FAILED" else None
            target = None
        elif target is None and line.startswith("error:"):
            selector = CARGO_SELECTOR.fullmatch(line)
            if selector and failed:
                selectors[failed] = selector[1].split()
                failed = None
            elif line != f"error: {len(selectors)} target{'s' if len(selectors) != 1 else ''} failed:":
                return None
    return None if target or failed or counts else selectors


def retry_results(
    failures: List[Dict[str, Any]],
    output: Path,
    execute: Callable[[Dict[str, Any], Path], Optional[int]],
    failure_code: int,
) -> int:
    def retry(result: Dict[str, Any], attempt: int) -> Optional[str]:
        with tempfile.TemporaryDirectory(dir=output.parent) as scratch:
            folder = Path(scratch)
            code = execute(result, folder)
            records = read_results(folder)
            if len(records) == 1 and records[0]["historyId"] == result["historyId"]:
                case = records[0]
                status = case["status"]
                expected_code = failure_code if status in ("failed", "broken") else 0
                if code == expected_code and status in ("passed", "failed", "broken"):
                    record_attempt(case, attempt)
                    write_result(output, case)
                    for attachment in folder.glob("*-attachment*"):
                        attachment.rename(output / attachment.name)
                    return status
            # Keep partial reports/fixture diagnostics with the raw shard artifact.
            # The Allure merger scans recursively, so use a separate file suffix.
            evidence = output / "invalid-attempts" / result["uuid"] / str(attempt)
            evidence.mkdir(parents=True)
            for path in folder.iterdir():
                path.rename(evidence / (path.name + ".raw"))
            print(f"Invalid isolated execution for {result['fullName']} (exit {code})", file=sys.stderr)
            return None

    recovered_all = True
    for result in failures:
        if not retry_case(result["fullName"], lambda attempt, case=result: retry(case, attempt)):
            recovered_all = False
    return 0 if recovered_all and failures else 1


def _parse_cargo_feature_flags(cmd: Sequence[str]) -> Optional[List[str]]:
    """Validate `cargo test [feature flags] --no-fail-fast -- --show-output` and return feature flags."""
    tail = ["--no-fail-fast", "--", "--show-output"]
    if len(cmd) < 2 + len(tail) or list(cmd[:2]) != ["cargo", "test"] or list(cmd[-len(tail) :]) != tail:
        return None
    middle = list(cmd[2 : -len(tail)])
    flags: List[str] = []
    idx = 0
    while idx < len(middle):
        tok = middle[idx]
        if tok in ("--all-features", "--no-default-features"):
            flags.append(tok)
            idx += 1
        elif tok in ("--features", "-F") and idx + 1 < len(middle):
            flags.extend([tok, middle[idx + 1]])
            idx += 2
        elif tok.startswith("--features="):
            flags.append(tok)
            idx += 1
        else:
            return None
    return flags


def add_unittest_arguments(parser: argparse.ArgumentParser) -> None:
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


def add_cargo_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--output", required=True, help="Allure results output directory")
    parser.add_argument("--parent-suite", default="Rust VM Daemon", help="Top-level Allure parentSuite label")
    parser.add_argument("--cwd", default=None, help="Working directory for cargo command")
    parser.add_argument("--log-file", default=None, help="Parse an existing cargo test log instead of running")
    parser.add_argument("--exit-code", type=int, default=0, help="Exit code to assume with --log-file")
    parser.add_argument("--tag", action="append", default=[], help="Extra Allure tag label (repeatable)")
    parser.add_argument("command", nargs=argparse.REMAINDER, help="Cargo command after `--`")


def _build_native_retries_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra native-retries",
        description="Run Python unittest or Cargo suite with per-case isolated retries",
    )
    subparsers = parser.add_subparsers(dest="subcommand", required=True)
    add_unittest_arguments(subparsers.add_parser("unittest", help="Run Python unittest discovery with retries"))
    add_cargo_arguments(subparsers.add_parser("cargo", help="Run Cargo test suite with retries"))
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    raw_argv = list(sys.argv[1:] if argv is None else argv)
    args = _build_native_retries_parser().parse_args(raw_argv)
    output = Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    if list(output.glob("*-result.json")):
        sys.exit("CI result directory must be empty before the suite starts")
    if args.subcommand == "unittest":
        warn_flags = [f"-W{option}" for option in sys.warnoptions]
        cmd = [sys.executable, *warn_flags, "-m", "infra", *raw_argv]
        code = run_python(cmd, output)
        if code != 1:
            return code
        prefix = f"[{args.variant}] " if args.variant else ""

        def isolated_python(case: Dict[str, Any], folder: Path) -> int:
            test_id = case["fullName"][len(prefix) :]
            return run_python([*cmd, "--test-id", test_id, "--output", str(folder)], folder)

        records = read_results(output)
        if len({case["historyId"] for case in records}) != len(records):
            print("Duplicate unittest case IDs prevent isolated recovery", file=sys.stderr)
            return 1
        failures = [case for case in records if case["status"] in ("failed", "broken")]
        return retry_results(failures, output, isolated_python, failure_code=1)
    if args.subcommand != "cargo":
        sys.exit("Expected unittest or cargo suite")
    cmd = args.command[1:] if args.command and args.command[0] == "--" else list(args.command)
    feature_flags = _parse_cargo_feature_flags(cmd)
    if feature_flags is None:
        sys.exit("Expected cargo test [feature flags] --no-fail-fast -- --show-output")
    code, log = run_cargo_tests(
        cmd,
        output,
        cwd=args.cwd,
        parent_suite=args.parent_suite,
        tags=args.tag,
    )
    records = read_results(output)
    selectors = cargo_failed_targets(log, records)
    if code == 0:
        return 0 if records and selectors == {} else 1
    if code != 101:
        return code
    failures = [case for case in records if case["status"] in ("failed", "broken")]
    by_target = {case["fullName"].split("::", 1)[0] for case in failures}
    if not selectors or by_target != selectors.keys():
        return code

    def run_rust(case: Dict[str, Any], folder: Path) -> Optional[int]:
        target, name = case["fullName"].split("::", 1)
        isolated = ["cargo", "test", *feature_flags, *selectors[target], "--", "--exact", name, "--show-output"]
        attempt_code, attempt_log = run_cargo_tests(
            isolated,
            folder,
            cwd=args.cwd,
            parent_suite=args.parent_suite,
            tags=args.tag,
        )
        failed = cargo_failed_targets(attempt_log, read_results(folder))
        return attempt_code if failed is not None and (attempt_code == 0 or target in failed) else None

    return retry_results(failures, output, run_rust, failure_code=101)
