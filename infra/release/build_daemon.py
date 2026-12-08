"""Build static Linux musl Rust VM daemon binaries, checksums, and verify build hash.

Python port of ``scripts/ci/build_rust_daemon.sh``.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Dict, Optional, Sequence, Tuple

from infra import REPO_ROOT

TARGETS: Tuple[Tuple[str, str, Dict[str, str]], ...] = (
    ("x86_64-unknown-linux-musl", "agentsterm-daemon-linux-x86_64", {}),
    (
        "aarch64-unknown-linux-musl",
        "agentsterm-daemon-linux-aarch64",
        {"CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER": "rust-lld"},
    ),
)


def _sha256_file(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            chunk = fh.read(65536)
            if not chunk:
                break
            hasher.update(chunk)
    return hasher.hexdigest()


def build_daemon(
    *,
    repo_root: Path = REPO_ROOT,
    daemon_dir: Optional[Path] = None,
    dist_dir: Optional[Path] = None,
    build_hash_script: Optional[Path] = None,
) -> int:
    """Cross-compile static musl daemon binaries, write checksums, and verify build hash."""
    resolved_daemon_dir = daemon_dir if daemon_dir is not None else repo_root / "daemon"
    resolved_dist_dir = dist_dir if dist_dir is not None else repo_root / "dist-daemon"
    resolved_hash_script = (
        build_hash_script if build_hash_script is not None else repo_root / "scripts" / "daemon_build_hash.py"
    )

    # Build all musl targets in a single Cargo invocation so Cargo compiles shared host
    # build-scripts/proc-macros once and schedules both fat-LTO target builds concurrently
    # without target-dir lock contention or duplicated Cargo cache entries.
    env = dict(os.environ)
    cargo_cmd = ["cargo", "build", "--release"]
    for target, _dist_name, extra_env in TARGETS:
        env.update(extra_env)
        cargo_cmd.extend(["--target", target])

    proc = subprocess.run(
        cargo_cmd,
        cwd=str(resolved_daemon_dir),
        env=env,
        check=False,
    )
    if proc.returncode != 0:
        return proc.returncode

    target_dir_env = env.get("CARGO_TARGET_DIR", "").strip()
    if target_dir_env:
        target_root = Path(target_dir_env)
        if not target_root.is_absolute():
            target_root = resolved_daemon_dir / target_root
    else:
        target_root = resolved_daemon_dir / "target"

    resolved_dist_dir.mkdir(parents=True, exist_ok=True)
    dist_binaries: Dict[str, Path] = {}
    for target, dist_name, _extra_env in TARGETS:
        src = target_root / target / "release" / "agentsterm-daemon"
        dst = resolved_dist_dir / dist_name
        shutil.copy2(src, dst)
        dst.chmod(0o755)
        digest = _sha256_file(dst)
        checksum_path = resolved_dist_dir / f"{dist_name}.sha256"
        checksum_path.write_text(f"{digest}  {dist_name}\n", encoding="utf-8")
        dist_binaries[dist_name] = dst

    hash_proc = subprocess.run(
        [sys.executable, str(resolved_hash_script), str(resolved_daemon_dir)],
        capture_output=True,
        text=True,
        check=False,
    )
    if hash_proc.returncode != 0:
        detail = (hash_proc.stderr or hash_proc.stdout).strip()
        print(f"ERROR: failed to compute expected daemon build hash: {detail}", file=sys.stderr)
        return hash_proc.returncode

    expected_hash = hash_proc.stdout.strip()
    x86_bin = dist_binaries["agentsterm-daemon-linux-x86_64"]
    built_proc = subprocess.run(
        [str(x86_bin), "version", "--hash-only"],
        capture_output=True,
        text=True,
        check=False,
    )
    if built_proc.returncode != 0:
        detail = (built_proc.stderr or built_proc.stdout).strip()
        print(f"ERROR: {x86_bin} version --hash-only failed: {detail}", file=sys.stderr)
        return built_proc.returncode

    built_hash = built_proc.stdout.strip()
    if expected_hash != built_hash:
        print(
            f"ERROR: scripts/daemon_build_hash.py ({expected_hash}) != binary hash ({built_hash})",
            file=sys.stderr,
        )
        return 1

    marker_text = f"AGENTSTERM_BUILD_HASH_V1:{expected_hash}:END"
    marker_bytes = marker_text.encode("ascii")
    for dist_name in ("agentsterm-daemon-linux-x86_64", "agentsterm-daemon-linux-aarch64"):
        bin_path = dist_binaries[dist_name]
        if marker_bytes not in bin_path.read_bytes():
            print(f"ERROR: embedded build hash marker {marker_text} missing from {bin_path}", file=sys.stderr)
            return 1

    file_tool = shutil.which("file")
    if file_tool:
        subprocess.run(
            [
                file_tool,
                str(dist_binaries["agentsterm-daemon-linux-x86_64"]),
                str(dist_binaries["agentsterm-daemon-linux-aarch64"]),
            ],
            check=False,
        )

    for entry in sorted(resolved_dist_dir.iterdir()):
        size = entry.stat().st_size
        print(f"{entry.name}: {size} bytes")

    return 0


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Cross-compile static Linux musl Rust VM daemon binaries and verify build hash."
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=REPO_ROOT,
        help="Repository root directory (defaults to checkout root).",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)
    return build_daemon(repo_root=args.repo_root)
