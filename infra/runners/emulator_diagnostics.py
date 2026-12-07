"""Capture host and guest diagnostics when Android emulator CI runs drop offline or fail."""

from __future__ import annotations

import json
import re
import shutil
import subprocess
import sys
import time
from dataclasses import asdict, dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Dict, List, Optional, Sequence, Tuple

DEFAULT_TMP_DIR = Path("/tmp")
MAX_COPIED_LOG_BYTES = 2 * 1024 * 1024
MAX_DMESG_BYTES = 512 * 1024
MAX_HIGHLIGHT_LINES = 25
MAX_FAILURE_SNAPSHOTS = 12
LOGCAT_TAIL_LINES = "5000"
# UiAutomator logs every selector poll at debug level (about ten lines a second while a test
# waits), which pushes the lines that explain a failure out of a bounded logcat tail.
LOGCAT_NOISE_FILTERS: Tuple[str, ...] = ("UiDevice:S", "*:V")
LOGCAT_PERFETTO_FILTERS: Tuple[str, ...] = (
    "PerfettoCapture:V",
    "perfetto:V",
    "traced:V",
    "traced_probes:V",
)
_DEVICE_CLOCK_RE = re.compile(r"\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}")
_WINDOW_FOCUS_KEYS = ("mCurrentFocus", "mFocusedApp", "mFocusedWindow", "mInputMethodWindow", "imeLayeringTarget")

GUEST_PROCESS_RE = re.compile(r"\b(adbd|traced|traced_probes|perfetto|lmkd|mediaserver)\b")
CRASH_HIGHLIGHT_RE = re.compile(
    r"(adbd|oom|out of memory|lowmemorykiller|lmkd|sigsegv|sigabrt|sigbus|fatal exception|"
    r"goldfish_pipe|virtio|tombstone|service ['\"]?adbd['\"]?|traced|perfetto)",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class CommandCapture:
    ok: bool
    returncode: Optional[int]
    output: str
    error: Optional[str] = None


@dataclass(frozen=True)
class EmulatorBaseline:
    captured_at: str
    adb_version: str
    adb_devices: str
    host_adb_pids: Tuple[int, ...]
    host_qemu_pids: Tuple[int, ...]
    host_processes: str
    guest_adbd_pids: Tuple[int, ...]
    guest_processes: str
    guest_mem: str
    guest_disk: str


@dataclass(frozen=True)
class HostSnapshot:
    captured_at: str
    adb_state: str
    adb_devices: str
    host_adb_pids: Tuple[int, ...]
    host_qemu_pids: Tuple[int, ...]
    host_processes: str
    host_mem: str
    host_disk: str
    emu_crash_entries: Tuple[str, ...]
    copied_adb_logs: Tuple[str, ...]
    local_partial_outputs: Tuple[str, ...]


@dataclass(frozen=True)
class GuestSnapshot:
    captured_at: str
    reachable: bool
    guest_adbd_pids: Tuple[int, ...]
    guest_processes: str
    guest_mem: str
    guest_disk: str
    tombstones: str
    device_media_listing: str
    logcat_crash: str
    logcat_tail: str
    logcat_perfetto: str
    dmesg: str


def _utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _run_capture(cmd: Sequence[str], *, timeout: int = 10) -> CommandCapture:
    try:
        proc = subprocess.run(
            list(cmd),
            capture_output=True,
            text=True,
            errors="replace",
            timeout=timeout,
            check=False,
        )
    except FileNotFoundError:
        return CommandCapture(ok=False, returncode=None, output="", error=f"command not found: {cmd[0]}")
    except subprocess.TimeoutExpired:
        return CommandCapture(ok=False, returncode=None, output="", error=f"timed out after {timeout}s")
    except OSError as exc:
        return CommandCapture(ok=False, returncode=None, output="", error=str(exc))

    combined = proc.stdout
    if proc.stderr:
        combined = f"{combined}\n{proc.stderr}" if combined else proc.stderr
    return CommandCapture(
        ok=proc.returncode == 0,
        returncode=proc.returncode,
        output=combined.strip(),
        error=None if proc.returncode == 0 else f"exit {proc.returncode}",
    )


def _format_capture(cap: CommandCapture) -> str:
    if cap.output:
        if cap.error:
            return f"[{cap.error}]\n{cap.output}"
        return cap.output
    return f"[{cap.error or 'empty'}]"


def parse_pid_list(raw: str) -> Tuple[int, ...]:
    """Parse whitespace-separated PID integers from `pidof` output."""
    pids: List[int] = []
    for token in raw.split():
        if token.isdigit():
            pids.append(int(token))
    return tuple(sorted(set(pids)))


def parse_host_processes(ps_output: str) -> Tuple[Tuple[int, ...], Tuple[int, ...], str]:
    """Extract host `adb` and `qemu`/`emulator` PIDs and matching lines from `ps` output."""
    adb_pids: List[int] = []
    qemu_pids: List[int] = []
    matched: List[str] = []
    lines = ps_output.splitlines()
    if lines:
        matched.append(lines[0])
    for line in lines[1:]:
        parts = line.split(None, 5)
        if len(parts) < 5 or not parts[0].isdigit():
            continue
        pid = int(parts[0])
        comm = parts[4]
        args = parts[5] if len(parts) > 5 else comm
        is_adb = comm == "adb"
        is_qemu = comm.startswith("qemu-system") or comm == "emulator" or "qemu-system" in args
        if is_adb:
            adb_pids.append(pid)
            matched.append(line)
        elif is_qemu:
            qemu_pids.append(pid)
            matched.append(line)
    return tuple(sorted(set(adb_pids))), tuple(sorted(set(qemu_pids))), "\n".join(matched)


def _filter_guest_processes(ps_output: str) -> str:
    lines = ps_output.splitlines()
    if not lines:
        return ""
    matched = [lines[0]]
    for line in lines[1:]:
        if GUEST_PROCESS_RE.search(line):
            matched.append(line)
    return "\n".join(matched)


def _extract_highlights(*texts: str, limit: int = MAX_HIGHLIGHT_LINES) -> Tuple[str, ...]:
    hits: List[str] = []
    seen = set()
    for text in texts:
        for raw_line in text.splitlines():
            line = raw_line.strip()
            if not line or not CRASH_HIGHLIGHT_RE.search(line):
                continue
            if line in seen:
                continue
            seen.add(line)
            hits.append(line)
            if len(hits) >= limit:
                return tuple(hits)
    return tuple(hits)


def _copy_tail(src: Path, dst: Path, *, max_bytes: int = MAX_COPIED_LOG_BYTES) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    size = src.stat().st_size
    if size <= max_bytes:
        shutil.copy2(src, dst)
        return
    with src.open("rb") as inp, dst.open("wb") as out:
        inp.seek(size - max_bytes)
        out.write(f"[truncated: showing last {max_bytes} of {size} bytes]\n".encode())
        shutil.copyfileobj(inp, out)


def _describe_tree(root: Path) -> Tuple[str, ...]:
    if not root.exists():
        return ()
    entries: List[str] = []
    if root.is_file():
        return (f"{root.name} ({root.stat().st_size} bytes)",)
    for path in sorted(root.rglob("*")):
        if path.is_file():
            rel = path.relative_to(root)
            entries.append(f"{rel} ({path.stat().st_size} bytes)")
    return tuple(entries)


def _collect_emu_crash_entries(tmp_dir: Path) -> Tuple[str, ...]:
    entries: List[str] = []
    if not tmp_dir.is_dir():
        return ()
    for match in sorted(tmp_dir.glob("android-*/emu-crash-*")):
        if match.is_dir():
            for child in sorted(match.rglob("*")):
                if child.is_file():
                    entries.append(f"{child} ({child.stat().st_size} bytes)")
            if not any(match.rglob("*")):
                entries.append(f"{match} (empty dir)")
        elif match.is_file():
            entries.append(f"{match} ({match.stat().st_size} bytes)")
    return tuple(entries)


def _copy_host_adb_logs(tmp_dir: Path, bundle_dir: Path) -> Tuple[str, ...]:
    copied: List[str] = []
    if not tmp_dir.is_dir():
        return ()
    out_dir = bundle_dir / "host_adb_logs"
    for log_file in sorted(tmp_dir.glob("adb.*.log")):
        if not log_file.is_file():
            continue
        try:
            _copy_tail(log_file, out_dir / log_file.name)
            copied.append(f"{log_file.name} ({log_file.stat().st_size} bytes)")
        except OSError:
            continue
    return tuple(copied)


def _copy_local_artifacts(
    bundle_dir: Path,
    *,
    gradle_log: Optional[Path] = None,
    junit_dir: Optional[Path] = None,
) -> None:
    if gradle_log is not None and gradle_log.is_file():
        try:
            _copy_tail(gradle_log, bundle_dir / "gradle.log")
        except OSError:
            pass
    if junit_dir is not None and junit_dir.is_dir():
        utp_dir = bundle_dir / "utp_logs"
        for path in sorted(junit_dir.rglob("*")):
            if not path.is_file():
                continue
            if path.suffix == ".log" or path.name.startswith("TEST-"):
                rel = path.relative_to(junit_dir)
                try:
                    _copy_tail(path, utp_dir / rel)
                except OSError:
                    continue


def capture_baseline() -> EmulatorBaseline:
    """Capture a lightweight pre-run baseline of host ADB/QEMU and guest `adbd` state."""
    adb_version = _format_capture(_run_capture(["adb", "version"], timeout=5))
    adb_devices = _format_capture(_run_capture(["adb", "devices", "-l"], timeout=5))
    ps_cap = _run_capture(["ps", "-eo", "pid,ppid,etime,rss,comm,args"], timeout=5)
    host_adb_pids, host_qemu_pids, host_processes = parse_host_processes(ps_cap.output)

    pidof_cap = _run_capture(["adb", "shell", "pidof", "adbd"], timeout=5)
    guest_adbd_pids = parse_pid_list(pidof_cap.output) if pidof_cap.ok else ()
    guest_ps_cap = _run_capture(["adb", "shell", "ps", "-A", "-o", "PID,PPID,ETIME,RSS,ARGS"], timeout=5)
    guest_processes = _filter_guest_processes(guest_ps_cap.output) if guest_ps_cap.ok else _format_capture(guest_ps_cap)
    guest_mem = _format_capture(_run_capture(["adb", "shell", "free", "-m"], timeout=5))
    guest_disk = _format_capture(_run_capture(["adb", "shell", "df", "-h", "/data", "/sdcard"], timeout=5))

    return EmulatorBaseline(
        captured_at=_utc_now(),
        adb_version=adb_version,
        adb_devices=adb_devices,
        host_adb_pids=host_adb_pids,
        host_qemu_pids=host_qemu_pids,
        host_processes=host_processes,
        guest_adbd_pids=guest_adbd_pids,
        guest_processes=guest_processes,
        guest_mem=guest_mem,
        guest_disk=guest_disk,
    )


def capture_host_snapshot(
    bundle_dir: Path,
    *,
    additional_output_dir: Optional[Path] = None,
    gradle_log: Optional[Path] = None,
    junit_dir: Optional[Path] = None,
    tmp_dir: Path = DEFAULT_TMP_DIR,
) -> HostSnapshot:
    """Capture host-side ADB, QEMU, memory, disk, and local output state immediately after a failure."""
    bundle_dir.mkdir(parents=True, exist_ok=True)
    adb_state = _format_capture(_run_capture(["adb", "get-state"], timeout=5))
    adb_devices = _format_capture(_run_capture(["adb", "devices", "-l"], timeout=5))
    ps_cap = _run_capture(["ps", "-eo", "pid,ppid,etime,rss,comm,args"], timeout=5)
    host_adb_pids, host_qemu_pids, host_processes = parse_host_processes(ps_cap.output)
    host_mem = _format_capture(_run_capture(["free", "-m"], timeout=5))
    host_disk = _format_capture(_run_capture(["df", "-h"], timeout=5))
    emu_crash_entries = _collect_emu_crash_entries(tmp_dir)
    copied_adb_logs = _copy_host_adb_logs(tmp_dir, bundle_dir)
    local_partial_outputs = _describe_tree(additional_output_dir) if additional_output_dir is not None else ()
    _copy_local_artifacts(bundle_dir, gradle_log=gradle_log, junit_dir=junit_dir)

    snapshot = HostSnapshot(
        captured_at=_utc_now(),
        adb_state=adb_state,
        adb_devices=adb_devices,
        host_adb_pids=host_adb_pids,
        host_qemu_pids=host_qemu_pids,
        host_processes=host_processes,
        host_mem=host_mem,
        host_disk=host_disk,
        emu_crash_entries=emu_crash_entries,
        copied_adb_logs=copied_adb_logs,
        local_partial_outputs=local_partial_outputs,
    )

    host_sections = [
        f"captured_at: {snapshot.captured_at}",
        "",
        "== adb get-state ==",
        snapshot.adb_state,
        "",
        "== adb devices -l ==",
        snapshot.adb_devices,
        "",
        "== host adb/qemu processes ==",
        snapshot.host_processes or "(none)",
        "",
        "== host free -m ==",
        snapshot.host_mem,
        "",
        "== host df -h ==",
        snapshot.host_disk,
        "",
        "== local partial outputs ==",
        "\n".join(snapshot.local_partial_outputs) or "(none)",
        "",
        "== copied host adb logs ==",
        "\n".join(snapshot.copied_adb_logs) or "(none)",
    ]
    (bundle_dir / "host_state.txt").write_text("\n".join(host_sections) + "\n", encoding="utf-8")
    (bundle_dir / "emu_crash_db.txt").write_text(
        ("\n".join(snapshot.emu_crash_entries) or "(none)") + "\n",
        encoding="utf-8",
    )
    return snapshot


def _run_adb_shell_with_su_fallback(args: Sequence[str], *, timeout: int = 10) -> CommandCapture:
    """Run an `adb shell` command, falling back to `su 0` on userdebug images if permission is denied."""
    cap = _run_capture(["adb", "shell", *args], timeout=timeout)
    if cap.ok:
        return cap
    lowered = cap.output.lower()
    if "permission denied" in lowered or "operation not permitted" in lowered:
        su_cap = _run_capture(["adb", "shell", "su", "0", *args], timeout=timeout)
        if su_cap.ok:
            return su_cap
    return cap


def capture_guest_snapshot(
    bundle_dir: Path,
    *,
    device_media_dirs: Sequence[str] = (),
) -> GuestSnapshot:
    """Capture guest-side `adbd` PIDs, logcat, dmesg, memory, disk, and benchmark output sizes."""
    bundle_dir.mkdir(parents=True, exist_ok=True)
    state_cap = _run_capture(["adb", "get-state"], timeout=5)
    reachable = state_cap.ok and state_cap.output.strip() == "device"
    if not reachable:
        snapshot = GuestSnapshot(
            captured_at=_utc_now(),
            reachable=False,
            guest_adbd_pids=(),
            guest_processes=f"[device unreachable: {_format_capture(state_cap)}]",
            guest_mem="",
            guest_disk="",
            tombstones="",
            device_media_listing="",
            logcat_crash="",
            logcat_tail="",
            logcat_perfetto="",
            dmesg="",
        )
        (bundle_dir / "guest_state.txt").write_text(
            f"captured_at: {snapshot.captured_at}\nreachable: false\nstate: {_format_capture(state_cap)}\n",
            encoding="utf-8",
        )
        return snapshot

    pidof_cap = _run_capture(["adb", "shell", "pidof", "adbd"], timeout=5)
    guest_adbd_pids = parse_pid_list(pidof_cap.output) if pidof_cap.ok else ()
    guest_ps_cap = _run_capture(["adb", "shell", "ps", "-A", "-o", "PID,PPID,ETIME,RSS,ARGS"], timeout=10)
    guest_processes = _filter_guest_processes(guest_ps_cap.output) if guest_ps_cap.ok else _format_capture(guest_ps_cap)
    guest_mem = _format_capture(_run_capture(["adb", "shell", "free", "-m"], timeout=5))
    guest_disk = _format_capture(_run_capture(["adb", "shell", "df", "-h", "/data", "/sdcard"], timeout=5))
    tombstones = _format_capture(_run_adb_shell_with_su_fallback(["ls", "-la", "/data/tombstones"], timeout=5))

    media_sections: List[str] = []
    for media_dir in device_media_dirs:
        cap = _run_capture(["adb", "shell", "ls", "-laR", media_dir], timeout=10)
        media_sections.append(f"--- {media_dir} ---\n{_format_capture(cap)}")
    device_media_listing = "\n\n".join(media_sections)

    logcat_crash = _format_capture(_run_capture(["adb", "logcat", "-d", "-v", "threadtime", "-b", "crash"], timeout=15))
    logcat_tail = _format_capture(
        _run_capture(
            [
                "adb",
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "-b",
                "main,system,events",
                "-t",
                LOGCAT_TAIL_LINES,
                *LOGCAT_NOISE_FILTERS,
            ],
            timeout=15,
        )
    )
    logcat_perfetto = _format_capture(
        _run_capture(
            [
                "adb",
                "logcat",
                "-d",
                "-v",
                "threadtime",
                "-s",
                *LOGCAT_PERFETTO_FILTERS,
            ],
            timeout=15,
        )
    )
    dmesg_raw = _format_capture(_run_adb_shell_with_su_fallback(["dmesg"], timeout=15))
    if len(dmesg_raw.encode("utf-8", errors="replace")) > MAX_DMESG_BYTES:
        encoded = dmesg_raw.encode("utf-8", errors="replace")[-MAX_DMESG_BYTES:]
        dmesg = "[truncated to tail]\n" + encoded.decode("utf-8", errors="replace")
    else:
        dmesg = dmesg_raw

    snapshot = GuestSnapshot(
        captured_at=_utc_now(),
        reachable=True,
        guest_adbd_pids=guest_adbd_pids,
        guest_processes=guest_processes,
        guest_mem=guest_mem,
        guest_disk=guest_disk,
        tombstones=tombstones,
        device_media_listing=device_media_listing,
        logcat_crash=logcat_crash,
        logcat_tail=logcat_tail,
        logcat_perfetto=logcat_perfetto,
        dmesg=dmesg,
    )

    guest_sections = [
        f"captured_at: {snapshot.captured_at}",
        "reachable: true",
        f"guest_adbd_pids: {list(snapshot.guest_adbd_pids)}",
        "",
        "== guest key processes (adbd/traced/perfetto/lmkd) ==",
        snapshot.guest_processes or "(none)",
        "",
        "== guest free -m ==",
        snapshot.guest_mem,
        "",
        "== guest df -h /data /sdcard ==",
        snapshot.guest_disk,
        "",
        "== /data/tombstones ==",
        snapshot.tombstones,
        "",
        "== device media directories ==",
        snapshot.device_media_listing or "(none requested)",
    ]
    (bundle_dir / "guest_state.txt").write_text("\n".join(guest_sections) + "\n", encoding="utf-8")
    (bundle_dir / "logcat_crash.txt").write_text(snapshot.logcat_crash + "\n", encoding="utf-8")
    (bundle_dir / "logcat_tail.txt").write_text(snapshot.logcat_tail + "\n", encoding="utf-8")
    (bundle_dir / "logcat_perfetto.txt").write_text(snapshot.logcat_perfetto + "\n", encoding="utf-8")
    (bundle_dir / "dmesg.txt").write_text(snapshot.dmesg + "\n", encoding="utf-8")
    return snapshot


def _compare_pids(before: Optional[Tuple[int, ...]], after: Tuple[int, ...]) -> str:
    if before is None:
        return f"before=unknown after={list(after)}"
    changed = before != after
    return f"before={list(before)} after={list(after)} changed={str(changed).lower()}"


def build_summary(
    *,
    suite: str,
    label: str,
    reason: str,
    baseline: Optional[EmulatorBaseline],
    host: HostSnapshot,
    guest: GuestSnapshot,
    reconnect_seconds: Optional[float] = None,
) -> str:
    """Build a compact diagnostic summary suitable for stderr and `summary.txt`."""
    adbd_before = baseline.guest_adbd_pids if baseline is not None else None
    adb_before = baseline.host_adb_pids if baseline is not None else None
    qemu_before = baseline.host_qemu_pids if baseline is not None else None

    adbd_restarted: Optional[bool] = None
    if adbd_before and guest.guest_adbd_pids:
        adbd_restarted = adbd_before != guest.guest_adbd_pids

    lines: List[str] = [
        f"=== Emulator Diagnostics ({suite} / {label}) ===",
        f"timestamp: {host.captured_at}",
        f"reason: {reason}",
        f"adb_state_at_failure: {host.adb_state.splitlines()[0] if host.adb_state else 'unknown'}",
    ]
    if reconnect_seconds is not None:
        lines.append(f"reconnect_seconds: {reconnect_seconds:.2f}")
    qemu_alive = str(bool(host.host_qemu_pids)).lower()
    lines.extend(
        [
            f"host_adb_pids: {_compare_pids(adb_before, host.host_adb_pids)}",
            f"host_qemu_pids: {_compare_pids(qemu_before, host.host_qemu_pids)} alive={qemu_alive}",
            f"guest_reachable_after: {str(guest.reachable).lower()}",
            (
                f"guest_adbd_pids: {_compare_pids(adbd_before, guest.guest_adbd_pids)}"
                + (f" adbd_restarted={str(adbd_restarted).lower()}" if adbd_restarted is not None else "")
            ),
            f"local_partial_outputs: {len(host.local_partial_outputs)} file(s)",
        ]
    )
    for item in host.local_partial_outputs[:10]:
        lines.append(f"  local: {item}")

    if guest.device_media_listing:
        media_files = [
            line.strip()
            for line in guest.device_media_listing.splitlines()
            if ".perfetto-trace" in line or "benchmarkData.json" in line
        ]
        if media_files:
            lines.append(f"device_benchmark_files: {len(media_files)} entry(s)")
            for item in media_files[:10]:
                lines.append(f"  device: {item}")

    highlights = _extract_highlights(guest.logcat_crash, guest.logcat_perfetto, guest.dmesg, guest.logcat_tail)
    if highlights:
        lines.append(f"guest_highlights ({len(highlights)}):")
        for item in highlights[:12]:
            lines.append(f"  {item}")

    return "\n".join(lines) + "\n"


def write_bundle_metadata(
    bundle_dir: Path,
    *,
    suite: str,
    label: str,
    reason: str,
    baseline: Optional[EmulatorBaseline],
    host: HostSnapshot,
    guest: GuestSnapshot,
    reconnect_seconds: Optional[float] = None,
) -> str:
    """Write `summary.txt` and `metadata.json` for a completed diagnostic capture."""
    summary = build_summary(
        suite=suite,
        label=label,
        reason=reason,
        baseline=baseline,
        host=host,
        guest=guest,
        reconnect_seconds=reconnect_seconds,
    )
    (bundle_dir / "summary.txt").write_text(summary, encoding="utf-8")

    payload: Dict[str, object] = {
        "suite": suite,
        "label": label,
        "reason": reason,
        "reconnect_seconds": reconnect_seconds,
        "baseline": asdict(baseline) if baseline is not None else None,
        "host": {
            "captured_at": host.captured_at,
            "adb_state": host.adb_state,
            "host_adb_pids": list(host.host_adb_pids),
            "host_qemu_pids": list(host.host_qemu_pids),
            "emu_crash_entries": list(host.emu_crash_entries),
            "copied_adb_logs": list(host.copied_adb_logs),
            "local_partial_outputs": list(host.local_partial_outputs),
        },
        "guest": {
            "captured_at": guest.captured_at,
            "reachable": guest.reachable,
            "guest_adbd_pids": list(guest.guest_adbd_pids),
        },
    }
    (bundle_dir / "metadata.json").write_text(json.dumps(payload, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return summary


def wait_for_adb_device(timeout_seconds: int = 60) -> float:
    """Wait for `adb wait-for-device` and return elapsed wall-clock seconds."""
    start = time.monotonic()
    try:
        subprocess.run(["adb", "wait-for-device"], check=False, timeout=timeout_seconds)
    except (FileNotFoundError, subprocess.TimeoutExpired, OSError):
        pass
    return time.monotonic() - start


def capture_failure_diagnostics(
    *,
    diagnostics_dir: Path,
    suite: str,
    label: str,
    reason: str,
    baseline: Optional[EmulatorBaseline],
    wait_fn: Optional[Callable[[], None]] = None,
    wait_timeout_seconds: int = 0,
    device_media_dirs: Sequence[str] = (),
    additional_output_dir: Optional[Path] = None,
    gradle_log: Optional[Path] = None,
    junit_dir: Optional[Path] = None,
    tmp_dir: Path = DEFAULT_TMP_DIR,
) -> Optional[Path]:
    """Capture host + guest diagnostics, optionally waiting for ADB reconnect, and print summary to stderr."""
    bundle_dir = diagnostics_dir / label
    try:
        host = capture_host_snapshot(
            bundle_dir,
            additional_output_dir=additional_output_dir,
            gradle_log=gradle_log,
            junit_dir=junit_dir,
            tmp_dir=tmp_dir,
        )
        reconnect_seconds: Optional[float] = None
        if wait_fn is not None:
            start = time.monotonic()
            wait_fn()
            reconnect_seconds = time.monotonic() - start
        elif wait_timeout_seconds > 0 and host.adb_state.strip() != "device":
            reconnect_seconds = wait_for_adb_device(timeout_seconds=wait_timeout_seconds)
        guest = capture_guest_snapshot(bundle_dir, device_media_dirs=device_media_dirs)
        summary = write_bundle_metadata(
            bundle_dir,
            suite=suite,
            label=label,
            reason=reason,
            baseline=baseline,
            host=host,
            guest=guest,
            reconnect_seconds=reconnect_seconds,
        )
        sys.stderr.write(summary)
        sys.stderr.flush()
        return bundle_dir
    except OSError as exc:
        print(f"Warning: failed to capture emulator diagnostics ({suite}/{label}): {exc}", file=sys.stderr)
        return None


def device_clock_now() -> Optional[str]:
    """Return the device clock in the format ``adb logcat -t`` takes, or None when adb cannot answer."""
    cap = _run_capture(["adb", "shell", "date", "+%m-%d\\ %H:%M:%S.000"], timeout=5)
    stamp = cap.output.strip()
    return stamp if cap.ok and _DEVICE_CLOCK_RE.fullmatch(stamp) else None


def _snapshot_slug(text: str) -> str:
    return re.sub(r"[^A-Za-z0-9]+", "-", text).strip("-")[:60] or "failure"


def _capture_binary(cmd: Sequence[str], dest: Path, *, timeout: int) -> None:
    """Write a command's raw stdout to ``dest``; on failure write the reason next to it instead."""
    try:
        proc = subprocess.run(list(cmd), capture_output=True, timeout=timeout, check=False)
    except (OSError, subprocess.TimeoutExpired) as exc:
        dest.with_suffix(".error.txt").write_text(f"{type(exc).__name__}: {exc}\n", encoding="utf-8")
        return
    if proc.returncode == 0 and proc.stdout:
        dest.write_bytes(proc.stdout)
    else:
        stderr = proc.stderr.decode("utf-8", errors="replace")
        dest.with_suffix(".error.txt").write_text(f"exit {proc.returncode}\n{stderr}\n", encoding="utf-8")


def capture_device_failure_snapshot(
    diagnostics_dir: Path,
    *,
    test_id: str,
    label: str,
    logcat_since: Optional[str] = None,
    max_snapshots: int = MAX_FAILURE_SNAPSHOTS,
) -> Optional[Path]:
    """Save what the device shows at the moment one test step fails.

    `capture_failure_diagnostics` runs once after the whole suite and its retries, so by then the
    screen and the logcat tail belong to a later attempt. This saves a screenshot, the window and
    focus state, the UI hierarchy and the logcat of the failing test into
    ``<diagnostics_dir>/failure-snapshots/<nn>-<test>-<label>/``. It never raises, and it stops
    after ``max_snapshots`` bundles so retries cannot grow the artifact without bound.
    """
    try:
        root = diagnostics_dir / "failure-snapshots"
        root.mkdir(parents=True, exist_ok=True)
        index = sum(1 for child in root.iterdir() if child.is_dir()) + 1
        if index > max_snapshots:
            return None
        test_name = test_id.rsplit(".", 1)[-1]
        bundle = root / f"{index:02d}-{_snapshot_slug(test_name)}-{_snapshot_slug(label)}"
        bundle.mkdir()

        (bundle / "info.txt").write_text(
            f"captured_at: {_utc_now()}\ntest: {test_id}\nlabel: {label}\nlogcat_since: {logcat_since}\n",
            encoding="utf-8",
        )
        _capture_binary(["adb", "exec-out", "screencap", "-p"], bundle / "screenshot.png", timeout=20)
        windows = _run_capture(["adb", "shell", "dumpsys", "window", "windows"], timeout=15)
        focus_lines = [
            line.strip() for line in windows.output.splitlines() if any(key in line for key in _WINDOW_FOCUS_KEYS)
        ]
        (bundle / "window_focus.txt").write_text(
            "\n".join(focus_lines or [_format_capture(windows)]) + "\n", encoding="utf-8"
        )
        (bundle / "windows.txt").write_text(_format_capture(windows) + "\n", encoding="utf-8")
        activities = _run_capture(["adb", "shell", "dumpsys", "activity", "activities"], timeout=15)
        (bundle / "activities.txt").write_text(_format_capture(activities) + "\n", encoding="utf-8")
        hierarchy = _run_capture(
            ["adb", "exec-out", "uiautomator", "dump", "/dev/tty"],
            timeout=30,
        )
        (bundle / "ui_hierarchy.xml").write_text(_format_capture(hierarchy) + "\n", encoding="utf-8")
        logcat_range = logcat_since or LOGCAT_TAIL_LINES
        logcat_cmd = ["adb", "logcat", "-d", "-v", "threadtime", "-b", "main,system,events,crash", "-t", logcat_range]
        logcat = _run_capture([*logcat_cmd, *LOGCAT_NOISE_FILTERS], timeout=30)
        (bundle / "logcat.txt").write_text(_format_capture(logcat) + "\n", encoding="utf-8")
        return bundle
    except OSError as exc:
        print(f"Warning: failed to save a failure snapshot: {exc}", file=sys.stderr)
        return None


def clean_diagnostics_dir(diagnostics_dir: Path) -> None:
    """Remove any stale diagnostic bundles from a previous local run."""
    if diagnostics_dir.is_dir():
        shutil.rmtree(diagnostics_dir)


def diagnostics_dir_for(repo_root: Path, suite: str) -> Path:
    """Return the conventional diagnostic bundle root for ``suite``."""
    return repo_root / "emulator-diagnostics" / suite


def safe_capture_baseline() -> Optional[EmulatorBaseline]:
    """Best-effort wrapper around `capture_baseline` that never raises into the test runner."""
    try:
        return capture_baseline()
    except OSError as exc:
        print(f"Warning: failed to capture emulator baseline: {exc}", file=sys.stderr)
        return None
