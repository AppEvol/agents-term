"""Build and run coverage-guided Rust daemon fuzz targets under pinned nightly + libFuzzer/ASan.

Python port of ``scripts/ci/run_rust_fuzz.sh``.

Seed corpora are copied to a scratch directory so fuzzing never dirties the
committed corpus tree under ``daemon/fuzz/corpus/``. Crash reproducers (if any)
are written to ``daemon/fuzz/artifacts/<target>/`` for CI upload.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import os
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Mapping, Optional, Sequence, Tuple

from infra import REPO_ROOT

DEFAULT_RUST_FUZZ_NIGHTLY = "nightly-2026-11-20"
DEFAULT_FUZZ_SECONDS_PER_TARGET = "15"
DEFAULT_FUZZ_RSS_LIMIT_MB = "2048"
DEFAULT_FUZZ_TIMEOUT_SECS = "10"
# Cap default concurrency at 3 for RSS headroom (3 x 2 GiB rss_limit_mb on 16 GiB CI runners)
# while finishing 9 targets in 3 balanced waves (~45s vs ~140s sequential).
DEFAULT_MAX_FUZZ_CONCURRENCY = 3

ALL_TARGETS: Tuple[str, ...] = (
    "harness_codex_turn",
    "harness_agy_turn",
    "harness_claude_turn",
    "stream_filters",
    "update_verify_and_http",
    "protocol_wire",
    "pty_ring_and_proc",
    "artifacts_and_attachments",
    "security_boundaries",
)


@dataclass(frozen=True)
class _FuzzTargetResult:
    target: str
    returncode: int
    output: str


def resolve_fuzz_concurrency(environ: Mapping[str, str], target_count: int) -> int:
    """Resolve bounded worker count from FUZZ_CONCURRENCY or a safe RSS-aware default."""
    raw = (environ.get("FUZZ_CONCURRENCY") or "").strip()
    if raw:
        try:
            requested = int(raw)
        except ValueError as exc:
            raise ValueError(f"invalid FUZZ_CONCURRENCY={raw!r}: must be a positive integer") from exc
        if requested < 1:
            raise ValueError(f"invalid FUZZ_CONCURRENCY={raw!r}: must be >= 1")
    else:
        requested = min(DEFAULT_MAX_FUZZ_CONCURRENCY, max(1, os.cpu_count() or 1))
    return max(1, min(requested, max(1, target_count)))


def _run_single_fuzz_target(
    target: str,
    work_corpus: Path,
    *,
    daemon_dir: Path,
    nightly: str,
    seconds_per_target: str,
    rss_limit_mb: str,
    timeout_secs: str,
    environ: Dict[str, str],
) -> _FuzzTargetResult:
    proc = subprocess.run(
        [
            "cargo",
            f"+{nightly}",
            "fuzz",
            "run",
            target,
            str(work_corpus),
            "--",
            f"-max_total_time={seconds_per_target}",
            f"-rss_limit_mb={rss_limit_mb}",
            f"-timeout={timeout_secs}",
            "-verbosity=0",
            "-print_final_stats=1",
        ],
        cwd=str(daemon_dir),
        env=environ,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    return _FuzzTargetResult(target=target, returncode=proc.returncode, output=proc.stdout or "")


def run_rust_fuzz(
    targets: Optional[Sequence[str]] = None,
    *,
    repo_root: Path = REPO_ROOT,
    env: Optional[Mapping[str, str]] = None,
) -> int:
    """Run clippy, build fuzz targets with ASan, and fuzz each target in a scratch corpus."""
    environ = dict(os.environ if env is None else env)
    daemon_dir = repo_root / "daemon"
    fuzz_dir = daemon_dir / "fuzz"

    nightly = environ.get("RUST_FUZZ_NIGHTLY") or DEFAULT_RUST_FUZZ_NIGHTLY
    seconds_per_target = environ.get("FUZZ_SECONDS_PER_TARGET") or DEFAULT_FUZZ_SECONDS_PER_TARGET
    rss_limit_mb = environ.get("FUZZ_RSS_LIMIT_MB") or DEFAULT_FUZZ_RSS_LIMIT_MB
    timeout_secs = environ.get("FUZZ_TIMEOUT_SECS") or DEFAULT_FUZZ_TIMEOUT_SECS

    selected_targets = list(targets) if targets else list(ALL_TARGETS)
    try:
        max_workers = resolve_fuzz_concurrency(environ, len(selected_targets))
    except ValueError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    print(f"==> Clippy on daemon/fuzz ({nightly})", flush=True)
    clippy_proc = subprocess.run(
        [
            "cargo",
            f"+{nightly}",
            "clippy",
            "--manifest-path",
            str(fuzz_dir / "Cargo.toml"),
            "--all-targets",
            "--",
            "-D",
            "warnings",
        ],
        env=environ,
        check=False,
    )
    if clippy_proc.returncode != 0:
        return clippy_proc.returncode

    print(f"==> Building all fuzz targets with AddressSanitizer ({nightly})", flush=True)
    build_proc = subprocess.run(
        ["cargo", f"+{nightly}", "fuzz", "build"],
        cwd=str(daemon_dir),
        env=environ,
        check=False,
    )
    if build_proc.returncode != 0:
        return build_proc.returncode

    with tempfile.TemporaryDirectory(prefix="agentsterm-fuzz-corpus-") as scratch_root:
        scratch_path = Path(scratch_root)
        target_corpora: List[Tuple[str, Path]] = []
        for target in selected_targets:
            seed_dir = fuzz_dir / "corpus" / target
            if not seed_dir.is_dir():
                print(f"ERROR: missing seed corpus directory {seed_dir}", file=sys.stderr)
                return 1
            work_corpus = scratch_path / target
            shutil.copytree(seed_dir, work_corpus)
            target_corpora.append((target, work_corpus))

        print(
            f"==> Fuzzing {len(selected_targets)} target(s) for {seconds_per_target}s each (concurrency={max_workers})",
            flush=True,
        )
        failures: List[_FuzzTargetResult] = []
        with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as executor:
            futures = [
                executor.submit(
                    _run_single_fuzz_target,
                    target,
                    work_corpus,
                    daemon_dir=daemon_dir,
                    nightly=nightly,
                    seconds_per_target=seconds_per_target,
                    rss_limit_mb=rss_limit_mb,
                    timeout_secs=timeout_secs,
                    environ=environ,
                )
                for target, work_corpus in target_corpora
            ]
            for future in concurrent.futures.as_completed(futures):
                result = future.result()
                status = "OK" if result.returncode == 0 else f"FAILED (exit {result.returncode})"
                print(f"==> Finished fuzzing {result.target} ({seconds_per_target}s): {status}", flush=True)
                if result.output:
                    stream = sys.stdout if result.returncode == 0 else sys.stderr
                    stream.write(result.output)
                    if not result.output.endswith("\n"):
                        stream.write("\n")
                    stream.flush()
                if result.returncode != 0:
                    failures.append(result)

        if failures:
            failed_names = ", ".join(sorted(item.target for item in failures))
            print(f"ERROR: fuzzing failed for target(s): {failed_names}", file=sys.stderr)
            return failures[0].returncode

    print(
        f"All {len(selected_targets)} fuzz targets completed cleanly ({seconds_per_target}s/target).",
        flush=True,
    )
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Build and run coverage-guided daemon fuzz targets under nightly Rust + libFuzzer/ASan."
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=REPO_ROOT,
        help="Repository root directory (defaults to checkout root).",
    )
    parser.add_argument(
        "targets",
        nargs="*",
        help="Optional subset of fuzz targets to run (defaults to all targets).",
    )
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    return run_rust_fuzz(args.targets or None, repo_root=args.repo_root)
