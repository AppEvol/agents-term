"""Stage Jetpack Benchmark outputs off the device via native ``adb pull`` with per-file retry."""

from __future__ import annotations

import shlex
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, List, Optional, Sequence, Tuple

BENCHMARK_JSON_SUFFIX = "-benchmarkData.json"
BENCHMARK_PROFILE_SUFFIXES: Tuple[str, ...] = (
    "-baseline-prof.txt",
    "-startup-prof.txt",
)
BENCHMARK_TRACE_SUFFIXES: Tuple[str, ...] = (
    ".perfetto-trace",
    ".pftrace",
)
BENCHMARK_OUTPUT_SUFFIXES: Tuple[str, ...] = (
    BENCHMARK_JSON_SUFFIX,
    *BENCHMARK_PROFILE_SUFFIXES,
    *BENCHMARK_TRACE_SUFFIXES,
)

DEFAULT_PULL_ATTEMPTS = 3
DEFAULT_PULL_TIMEOUT_SECONDS = 120
DEFAULT_LIST_ATTEMPTS = 2
DEFAULT_SHELL_TIMEOUT_SECONDS = 20
# Pause before each retry. `adb wait-for-device` returns at once while the transport flaps between
# `device` and `offline`, so without a pause every attempt can land inside the same short drop.
RETRY_BACKOFF_SECONDS: Tuple[float, ...] = (2.0, 5.0, 10.0)


def _build_clean_shell_cmd(dirs: Sequence[str]) -> str:
    quoted = " ".join(shlex.quote(d) for d in dirs)
    return (
        f"for d in {quoted}; do "
        'if [ -d "$d" ]; then '
        'rm -rf "$d/additional_test_output" '
        '"$d"/*-benchmarkData.json '
        '"$d"/*.perfetto-trace '
        '"$d"/*.pftrace '
        '"$d"/*-baseline-prof*.txt '
        '"$d"/*-startup-prof*.txt; '
        "fi; done"
    )


def _build_list_shell_cmd(dirs: Sequence[str]) -> str:
    quoted = " ".join(shlex.quote(d) for d in dirs)
    return f'for d in {quoted}; do if [ -d "$d" ]; then find "$d" -maxdepth 2 -type f; fi; done'


@dataclass(frozen=True)
class BenchmarkOutputPullResult:
    """Outcome of pulling Jetpack Benchmark outputs from a connected Android device/emulator."""

    pulled: Tuple[Path, ...]
    failed: Tuple[Tuple[str, str], ...]


def _output_priority(remote_path: str) -> Tuple[int, str]:
    name = remote_path.rsplit("/", 1)[-1]
    if name.endswith(BENCHMARK_JSON_SUFFIX):
        return (0, remote_path)
    if name.endswith(BENCHMARK_PROFILE_SUFFIXES):
        return (1, remote_path)
    return (2, remote_path)


def _default_wait_for_device() -> None:
    subprocess.run(["adb", "wait-for-device"], check=False, timeout=60)


def _recover_before_retry(
    attempt: int,
    *,
    wait_fn: Callable[[], None],
    sleep_fn: Callable[[float], None],
) -> None:
    """Back off after failed ``attempt`` (1-based), then wait for the device to come back."""
    sleep_fn(RETRY_BACKOFF_SECONDS[min(attempt, len(RETRY_BACKOFF_SECONDS)) - 1])
    try:
        wait_fn()
    except (OSError, subprocess.TimeoutExpired):
        pass


def clean_device_benchmark_outputs(
    device_dirs: Sequence[str],
    *,
    timeout_seconds: int = DEFAULT_SHELL_TIMEOUT_SECONDS,
) -> None:
    """Best-effort removal of stale benchmark output files on the device before a run."""
    dirs = [d.rstrip("/") for d in device_dirs if d.strip()]
    if not dirs:
        return
    try:
        subprocess.run(
            ["adb", "shell", _build_clean_shell_cmd(dirs)],
            capture_output=True,
            text=True,
            check=False,
            timeout=timeout_seconds,
        )
    except (OSError, subprocess.TimeoutExpired):
        pass


def list_device_benchmark_outputs(
    device_dirs: Sequence[str],
    *,
    suffixes: Sequence[str] = BENCHMARK_OUTPUT_SUFFIXES,
    wait_fn: Optional[Callable[[], None]] = None,
    sleep_fn: Callable[[float], None] = time.sleep,
    max_attempts: int = DEFAULT_LIST_ATTEMPTS,
    timeout_seconds: int = DEFAULT_SHELL_TIMEOUT_SECONDS,
) -> Tuple[List[str], Optional[str]]:
    """Return prioritized device paths of benchmark outputs under ``device_dirs``."""
    dirs = [d.rstrip("/") for d in device_dirs if d.strip()]
    if not dirs:
        return [], None

    wait = wait_fn if wait_fn is not None else _default_wait_for_device
    attempts = max(1, max_attempts)
    last_error: Optional[str] = None

    for attempt in range(1, attempts + 1):
        try:
            proc = subprocess.run(
                ["adb", "shell", _build_list_shell_cmd(dirs)],
                capture_output=True,
                text=True,
                check=False,
                timeout=timeout_seconds,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            last_error = str(exc)
        else:
            if proc.returncode == 0:
                matched: List[str] = []
                seen: set[str] = set()
                for raw_line in proc.stdout.splitlines():
                    path = raw_line.strip()
                    if not path or path in seen:
                        continue
                    name = path.rsplit("/", 1)[-1]
                    if any(name.endswith(suffix) for suffix in suffixes):
                        seen.add(path)
                        matched.append(path)
                matched.sort(key=_output_priority)
                return matched, None
            last_error = (proc.stderr or proc.stdout).strip() or f"adb shell exited {proc.returncode}"

        if attempt < attempts:
            print(
                f"Transient ADB error listing benchmark outputs (attempt {attempt}/{attempts}): "
                f"{last_error}; waiting for device and retrying.",
                file=sys.stderr,
            )
            _recover_before_retry(attempt, wait_fn=wait, sleep_fn=sleep_fn)

    return [], last_error


def _pull_single_file(
    remote_path: str,
    local_path: Path,
    *,
    wait_fn: Callable[[], None],
    sleep_fn: Callable[[float], None],
    max_attempts: int,
    timeout_seconds: int,
) -> Optional[str]:
    attempts = max(1, max_attempts)
    last_error = "unknown error"

    for attempt in range(1, attempts + 1):
        if local_path.exists():
            local_path.unlink()
        try:
            proc = subprocess.run(
                ["adb", "pull", remote_path, str(local_path)],
                capture_output=True,
                text=True,
                check=False,
                timeout=timeout_seconds,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            last_error = str(exc)
        else:
            if proc.returncode == 0 and local_path.is_file() and local_path.stat().st_size > 0:
                return None
            size = local_path.stat().st_size if local_path.is_file() else -1
            detail = (proc.stderr or proc.stdout).strip()
            last_error = f"exit={proc.returncode}, bytes={size}" + (f": {detail}" if detail else "")

        if local_path.exists():
            local_path.unlink()

        if attempt < attempts:
            print(
                f"Transient ADB pull error for {remote_path} (attempt {attempt}/{attempts}): "
                f"{last_error}; waiting for device and retrying.",
                file=sys.stderr,
            )
            _recover_before_retry(attempt, wait_fn=wait_fn, sleep_fn=sleep_fn)

    return last_error


def pull_benchmark_outputs(
    device_dirs: Sequence[str],
    destination_dir: Path,
    *,
    suffixes: Sequence[str] = BENCHMARK_OUTPUT_SUFFIXES,
    wait_fn: Optional[Callable[[], None]] = None,
    sleep_fn: Callable[[float], None] = time.sleep,
    max_attempts: int = DEFAULT_PULL_ATTEMPTS,
    pull_timeout_seconds: int = DEFAULT_PULL_TIMEOUT_SECONDS,
) -> BenchmarkOutputPullResult:
    """Pull benchmark outputs from ``device_dirs`` into ``destination_dir`` using native ``adb pull``."""
    wait = wait_fn if wait_fn is not None else _default_wait_for_device
    remote_files, list_error = list_device_benchmark_outputs(
        device_dirs,
        suffixes=suffixes,
        wait_fn=wait,
        sleep_fn=sleep_fn,
    )
    if list_error is not None:
        return BenchmarkOutputPullResult(
            pulled=(),
            failed=((",".join(device_dirs), f"failed to list device outputs: {list_error}"),),
        )
    if not remote_files:
        return BenchmarkOutputPullResult(pulled=(), failed=())

    destination_dir.mkdir(parents=True, exist_ok=True)
    pulled: List[Path] = []
    failed: List[Tuple[str, str]] = []
    seen_names: set[str] = set()

    for idx, remote_path in enumerate(remote_files):
        name = remote_path.rsplit("/", 1)[-1]
        if name in seen_names:
            name = f"{idx}-{name}"
        seen_names.add(name)
        local_path = destination_dir / name
        error = _pull_single_file(
            remote_path,
            local_path,
            wait_fn=wait,
            sleep_fn=sleep_fn,
            max_attempts=max_attempts,
            timeout_seconds=pull_timeout_seconds,
        )
        if error is None:
            pulled.append(local_path)
        else:
            failed.append((remote_path, error))

    return BenchmarkOutputPullResult(pulled=tuple(pulled), failed=tuple(failed))
