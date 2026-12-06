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
from pathlib import Path
from typing import List, Mapping, Optional, Sequence

DEFAULT_BINARY_PATH = "dist-daemon/agentsterm-daemon-linux-x86_64"
DEFAULT_CONTAINER_NAME = "agentsterm-ci-vm"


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

    proc = subprocess.run(cmd, stdout=subprocess.PIPE, text=True, env=environ, check=False)
    if proc.returncode != 0:
        return proc.returncode

    meta = proc.stdout.rstrip("\r\n")
    payload = f"{meta}\n"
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
        shutil.rmtree(snapshot_dir, ignore_errors=True)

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
