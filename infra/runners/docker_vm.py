"""Start and stop the CI Docker E2E VM container.

Python port of:
- ``scripts/ci/start_docker_vm.sh``
- ``scripts/ci/stop_docker_vm.sh``
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Dict, List, Mapping, Optional, Sequence

DEFAULT_BINARY_PATH = "dist-daemon/agentsterm-daemon-linux-x86_64"
DEFAULT_CONTAINER_NAME = "agentsterm-ci-vm"
SNAPSHOT_DIR_PREFIX = "agentsterm-vm-release."
ALLOWED_VM_OUTPUT_KEYS = frozenset(
    {
        "CONTAINER_NAME",
        "SSH_PORT",
        "DAEMON_PORT",
        "SNAPSHOT_DIR",
        "BINARY_HASH",
        "BINARY_SHA256",
        "SIGNING_KEY_PATH",
        "SIGNING_PUBKEY",
    }
)


def parse_vm_metadata(raw_stdout: str) -> Dict[str, str]:
    """Parse and validate single-line KEY=VALUE metadata emitted by `e2e/docker-vm/start_vm.sh`."""
    trimmed = raw_stdout[:-1] if raw_stdout.endswith("\n") else raw_stdout
    if trimmed.endswith("\r"):
        trimmed = trimmed[:-1]
    if not trimmed:
        raise ValueError("start_vm.sh produced empty metadata output")

    parsed: Dict[str, str] = {}
    for line in trimmed.split("\n"):
        if not line:
            raise ValueError("start_vm.sh metadata contains an empty line")
        if any(ord(ch) < 0x20 or ch == "\x7f" for ch in line):
            raise ValueError(f"start_vm.sh metadata line contains control characters: {line!r}")
        if "=" not in line:
            raise ValueError(f"start_vm.sh metadata line is not KEY=VALUE: {line!r}")
        key, _, value = line.partition("=")
        if key not in ALLOWED_VM_OUTPUT_KEYS:
            raise ValueError(f"Unexpected start_vm.sh metadata key: {key!r}")
        if key in parsed:
            raise ValueError(f"Duplicate start_vm.sh metadata key: {key!r}")
        parsed[key] = value
    return parsed


def _allowed_temp_roots(environ: Mapping[str, str]) -> List[Path]:
    candidates: List[str] = [tempfile.gettempdir(), "/tmp"]
    for var in ("TMPDIR", "RUNNER_TEMP"):
        val = environ.get(var, "").strip()
        if val:
            candidates.append(val)
    roots: List[Path] = []
    for raw in candidates:
        p = Path(raw)
        if not p.is_absolute():
            continue
        try:
            resolved = p.resolve()
        except OSError:
            continue
        if resolved not in roots:
            roots.append(resolved)
    return roots


def resolve_safe_snapshot_dir(
    raw_path: str,
    *,
    environ: Optional[Mapping[str, str]] = None,
) -> Optional[Path]:
    """Return a validated snapshot directory path under a temp root, or None if unsafe."""
    if not raw_path or any(ord(ch) < 0x20 or ch == "\x7f" for ch in raw_path):
        return None
    path = Path(raw_path)
    if not path.is_absolute() or ".." in path.parts:
        return None
    if not path.name.startswith(SNAPSHOT_DIR_PREFIX):
        return None
    if path.is_symlink():
        return None

    env = os.environ if environ is None else environ
    roots = _allowed_temp_roots(env)
    try:
        resolved = path.resolve()
    except OSError:
        return None

    for root in roots:
        if resolved == root:
            continue
        try:
            rel = resolved.relative_to(root)
        except ValueError:
            continue
        if not rel.parts:
            continue
        # Ensure no symlink appears along the path under the temp root.
        cursor = root
        has_symlink = False
        for part in rel.parts:
            cursor = cursor / part
            if cursor.is_symlink():
                has_symlink = True
                break
        if has_symlink:
            return None
        return resolved
    return None


def start_docker_vm(
    *,
    binary_path: str = DEFAULT_BINARY_PATH,
    env: Optional[Mapping[str, str]] = None,
) -> int:
    """Start the CI Docker VM container and write its metadata to GITHUB_OUTPUT."""
    environ = dict(os.environ if env is None else env)
    github_output = environ.get("GITHUB_OUTPUT", "")
    if not github_output:
        print("ERROR: GITHUB_OUTPUT is required", file=sys.stderr)
        return 1

    Path(binary_path).chmod(0o755)
    cmd: List[str] = [
        "bash",
        "e2e/docker-vm/start_vm.sh",
        "--name",
        DEFAULT_CONTAINER_NAME,
        "--ssh-port",
        "2222",
        "--daemon-port",
        "7591",
        "--target",
        "vm-ubuntu-2404",
        "--binary",
        binary_path,
    ]
    trace_dir = environ.get("E2E_TRACE_DIR", "")
    if trace_dir:
        cmd.extend(["--trace-dir", trace_dir])

    proc = subprocess.run(cmd, stdout=subprocess.PIPE, env=environ, check=False)
    if proc.returncode != 0:
        return proc.returncode

    try:
        raw_stdout = proc.stdout.decode("utf-8")
        metadata = parse_vm_metadata(raw_stdout)
    except (UnicodeDecodeError, ValueError) as exc:
        print(f"ERROR: invalid Docker VM metadata: {exc}", file=sys.stderr)
        return 1

    payload = "".join(f"{key}={value}\n" for key, value in metadata.items())
    sys.stdout.write(payload)
    sys.stdout.flush()

    output_path = Path(github_output)
    output_path.parent.mkdir(parents=True, exist_ok=True)
    with output_path.open("a", encoding="utf-8") as fh:
        fh.write(payload)
    return 0


def stop_docker_vm(*, env: Optional[Mapping[str, str]] = None) -> int:
    """Dump tail container logs, collect optional traces, remove container, and clean SNAPSHOT_DIR."""
    environ = dict(os.environ if env is None else env)
    container_name = environ.get("CONTAINER_NAME") or DEFAULT_CONTAINER_NAME

    logs_proc = subprocess.run(
        ["docker", "logs", container_name],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        encoding="utf-8",
        errors="replace",
        env=environ,
        check=False,
    )
    lines = logs_proc.stdout.splitlines()
    if lines:
        sys.stdout.write("\n".join(lines[-50:]) + "\n")
        sys.stdout.flush()

    trace_dir = environ.get("E2E_TRACE_DIR", "")
    if trace_dir:
        subprocess.run(
            ["bash", "e2e/docker-vm/collect_traces.sh", container_name, trace_dir],
            env=environ,
            check=False,
        )

    subprocess.run(["docker", "rm", "-f", container_name], env=environ, check=False)

    snapshot_dir = environ.get("SNAPSHOT_DIR", "")
    if snapshot_dir:
        safe_snapshot_dir = resolve_safe_snapshot_dir(snapshot_dir, environ=environ)
        if safe_snapshot_dir is None:
            print(
                f"ERROR: Refusing to remove unsafe SNAPSHOT_DIR outside temp dir: {snapshot_dir!r}",
                file=sys.stderr,
            )
            return 1
        shutil.rmtree(safe_snapshot_dir, ignore_errors=True)

    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Start or stop the CI Docker E2E VM container.")
    subparsers = parser.add_subparsers(dest="action", required=True)

    p_start = subparsers.add_parser("start", help="Start the CI Docker VM and append metadata to GITHUB_OUTPUT.")
    p_start.add_argument(
        "--binary",
        default=DEFAULT_BINARY_PATH,
        help=f"Path to the static x86_64 daemon binary (default: {DEFAULT_BINARY_PATH}).",
    )

    subparsers.add_parser("stop", help="Dump logs, collect traces if configured, remove container and snapshot dir.")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    if args.action == "start":
        return start_docker_vm(binary_path=args.binary)
    return stop_docker_vm()
