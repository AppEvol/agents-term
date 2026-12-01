"""Capture Android Perfetto system/app traces over ADB and collect benchmark traces."""

from __future__ import annotations

import os
import shutil
import subprocess
import sys
import time
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

DEFAULT_DEBUG_PACKAGE = "com.aistudio.herdrmobile.k7x2qp.debug"
DEFAULT_BUFFER_KB = 24_576
DEFAULT_MAX_FILE_SIZE_BYTES = 32 * 1024 * 1024
REMOTE_TRACE_DIR = "/data/misc/perfetto-traces"
TRACE_EXTENSIONS: Tuple[str, ...] = (".perfetto-trace", ".pftrace")


def build_perfetto_config(
    package_name: str = DEFAULT_DEBUG_PACKAGE,
    *,
    buffer_kb: int = DEFAULT_BUFFER_KB,
    max_file_size_bytes: int = DEFAULT_MAX_FILE_SIZE_BYTES,
) -> str:
    """Return a bounded file-backed Perfetto text config capturing Android app + UI traces."""
    escaped_pkg = package_name.replace("\\", "\\\\").replace('"', '\\"')
    return f"""buffers: {{
  size_kb: {buffer_kb}
  fill_policy: RING_BUFFER
}}
buffers: {{
  size_kb: 2048
  fill_policy: RING_BUFFER
}}
data_sources: {{
  config {{
    name: "linux.process_stats"
    target_buffer: 1
    process_stats_config {{
      scan_all_processes_on_start: true
      proc_stats_poll_ms: 1000
    }}
  }}
}}
data_sources: {{
  config {{
    name: "linux.ftrace"
    target_buffer: 0
    ftrace_config {{
      ftrace_events: "sched/sched_waking"
      ftrace_events: "sched/sched_process_exit"
      ftrace_events: "sched/sched_process_free"
      ftrace_events: "task/task_newtask"
      ftrace_events: "task/task_rename"
      ftrace_events: "ftrace/print"
      compact_sched {{
        enabled: true
      }}
      atrace_categories: "gfx"
      atrace_categories: "input"
      atrace_categories: "view"
      atrace_categories: "wm"
      atrace_categories: "am"
      atrace_categories: "res"
      atrace_categories: "dalvik"
      atrace_categories: "binder_driver"
      atrace_apps: "{escaped_pkg}"
    }}
  }}
}}
data_sources: {{
  config {{
    name: "android.surfaceflinger.frametimeline"
    target_buffer: 0
  }}
}}
write_into_file: true
file_write_period_ms: 2500
max_file_size_bytes: {max_file_size_bytes}
flush_period_ms: 5000
data_source_stop_timeout_ms: 2500
"""


def _parse_background_pid(stdout: str) -> Optional[int]:
    for line in stdout.splitlines():
        token = line.strip()
        if token.isdigit():
            pid = int(token)
            if pid > 0:
                return pid
    return None


class AndroidPerfettoRecorder:
    """Best-effort context manager that records an Android Perfetto trace via ``adb shell perfetto``."""

    def __init__(
        self,
        output_path: Path,
        *,
        package_name: str = DEFAULT_DEBUG_PACKAGE,
        buffer_kb: int = DEFAULT_BUFFER_KB,
        max_file_size_bytes: int = DEFAULT_MAX_FILE_SIZE_BYTES,
        enabled: bool = True,
        stop_timeout_seconds: float = 15.0,
    ) -> None:
        self.output_path = output_path
        self.package_name = package_name
        self.buffer_kb = buffer_kb
        self.max_file_size_bytes = max_file_size_bytes
        self.enabled = enabled
        self.stop_timeout_seconds = stop_timeout_seconds
        self.remote_path = f"{REMOTE_TRACE_DIR}/{output_path.name}"
        self.pid: Optional[int] = None
        self.saved_path: Optional[Path] = None

    def __enter__(self) -> AndroidPerfettoRecorder:
        if not self.enabled:
            return self
        self.start()
        return self

    def __exit__(self, _exc_type: object, _exc: object, _tb: object) -> None:
        if self.pid is not None:
            self.stop_and_pull()

    def start(self) -> Optional[int]:
        """Start ``perfetto --background-wait`` on the connected Android device/emulator."""
        config = build_perfetto_config(
            self.package_name,
            buffer_kb=self.buffer_kb,
            max_file_size_bytes=self.max_file_size_bytes,
        )
        try:
            subprocess.run(["adb", "shell", "rm", "-f", self.remote_path], check=False, timeout=10)
            proc = subprocess.run(
                [
                    "adb",
                    "shell",
                    "perfetto",
                    "--background-wait",
                    "--txt",
                    "-c",
                    "-",
                    "-o",
                    self.remote_path,
                ],
                input=config,
                capture_output=True,
                text=True,
                check=False,
                timeout=20,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            print(f"Warning: failed to start Android Perfetto trace: {exc}", file=sys.stderr)
            return None

        pid = _parse_background_pid(proc.stdout) if proc.returncode == 0 else None
        if pid is None:
            detail = (proc.stderr or proc.stdout).strip()
            print(
                f"Warning: Android Perfetto trace did not start (exit {proc.returncode}): {detail}",
                file=sys.stderr,
            )
            return None

        self.pid = pid
        print(f"Started Android Perfetto trace (pid={pid}) -> {self.remote_path}")
        return pid

    def stop_and_pull(self) -> Optional[Path]:
        """Stop the background Perfetto session with SIGTERM, pull the trace, and clean up."""
        pid = self.pid
        self.pid = None
        if pid is None:
            return None

        try:
            subprocess.run(["adb", "shell", "kill", "-TERM", str(pid)], check=False, timeout=10)
            deadline = time.monotonic() + self.stop_timeout_seconds
            while time.monotonic() < deadline:
                probe = subprocess.run(
                    ["adb", "shell", "kill", "-0", str(pid)],
                    capture_output=True,
                    check=False,
                    timeout=5,
                )
                if probe.returncode != 0:
                    break
                time.sleep(0.25)

            self.output_path.parent.mkdir(parents=True, exist_ok=True)
            if self.output_path.exists():
                self.output_path.unlink()
            pull = subprocess.run(
                ["adb", "pull", self.remote_path, str(self.output_path)],
                capture_output=True,
                text=True,
                check=False,
                timeout=60,
            )
            if pull.returncode == 0 and self.output_path.is_file() and self.output_path.stat().st_size > 0:
                self.saved_path = self.output_path
                size = self.output_path.stat().st_size
                print(f"Saved Android Perfetto trace: {self.output_path} ({size} bytes)")
            else:
                size = self.output_path.stat().st_size if self.output_path.is_file() else -1
                if self.output_path.exists():
                    self.output_path.unlink()
                detail = (pull.stderr or pull.stdout).strip()
                print(
                    f"Warning: failed to pull Android Perfetto trace from {self.remote_path} "
                    f"(exit={pull.returncode}, bytes={size}): {detail}",
                    file=sys.stderr,
                )
        except (OSError, subprocess.TimeoutExpired) as exc:
            print(f"Warning: failed to stop/pull Android Perfetto trace: {exc}", file=sys.stderr)
        finally:
            try:
                subprocess.run(["adb", "shell", "rm", "-f", self.remote_path], check=False, timeout=10)
            except (OSError, subprocess.TimeoutExpired):
                pass
        return self.saved_path


def find_trace_files(search_dir: Path, extensions: Sequence[str] = TRACE_EXTENSIONS) -> List[Path]:
    """Return sorted non-empty Perfetto trace files under ``search_dir``."""
    if not search_dir.is_dir():
        return []
    found: List[Path] = []
    for path in sorted(search_dir.rglob("*")):
        if not path.is_file():
            continue
        if any(path.name.endswith(ext) for ext in extensions) and path.stat().st_size > 0:
            found.append(path)
    return found


def collect_benchmark_traces(additional_output_dir: Path, destination_dir: Path) -> List[Path]:
    """Copy Jetpack Benchmark Perfetto traces into ``destination_dir`` and return the copied paths."""
    sources = find_trace_files(additional_output_dir)
    if destination_dir.exists():
        shutil.rmtree(destination_dir)
    if not sources:
        return []
    destination_dir.mkdir(parents=True, exist_ok=True)
    copied: List[Path] = []
    seen_names: set[str] = set()
    for idx, src in enumerate(sources):
        name = src.name
        if name in seen_names:
            name = f"{idx}-{name}"
        seen_names.add(name)
        dst = destination_dir / name
        shutil.copyfile(src, dst)
        copied.append(dst)
    return copied


def resolve_app_trace_dir(env_var: str, default_rel: Path, repo_root: Path) -> Path:
    """Resolve the destination directory for Android app traces from environment or repo default."""
    raw = os.environ.get(env_var, "").strip()
    if raw:
        candidate = Path(raw)
        return candidate if candidate.is_absolute() else repo_root / candidate
    return repo_root / default_rel
