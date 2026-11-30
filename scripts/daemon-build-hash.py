#!/usr/bin/env python3
"""Compute the exact 40-char AGENTSTERM_BUILD_HASH produced by daemon-rs/build.rs.

Used by CI to verify whether the prebuilt Rust daemon binaries in the latest
GitHub Release already match the current source tree without compiling Rust.
"""

from __future__ import annotations

import hashlib
import os
import sys
from pathlib import Path
from typing import List, Tuple

BUILD_HASH_INPUTS_FILE = "build-hash-inputs.txt"


def _read_build_hash_inputs(manifest_dir: Path) -> List[str]:
    list_path = manifest_dir / BUILD_HASH_INPUTS_FILE
    lines = list_path.read_text(encoding="utf-8").splitlines()
    return [line.strip() for line in lines if line.strip() and not line.strip().startswith("#")]


def compute_build_hash(manifest_dir: Path) -> str:
    """Mirror daemon-rs/build.rs file collection, UTF-8 sorting, and SHA-256 framing."""
    manifest_dir = manifest_dir.resolve()
    entries: List[Tuple[str, Path]] = [(BUILD_HASH_INPUTS_FILE, manifest_dir / BUILD_HASH_INPUTS_FILE)]

    for rel in _read_build_hash_inputs(manifest_dir):
        p = manifest_dir / rel
        if p.is_file():
            entries.append((rel, p))

    src_dir = manifest_dir / "src"
    if src_dir.is_dir():
        for root, dirs, files in os.walk(src_dir):
            dirs.sort()
            files.sort()
            for name in files:
                p = Path(root) / name
                if p.is_file():
                    rel_str = p.relative_to(manifest_dir).as_posix()
                    entries.append((rel_str, p))

    entries.sort(key=lambda item: item[0].encode("utf-8"))

    hasher = hashlib.sha256()
    for rel_str, path in entries:
        hasher.update(rel_str.encode("utf-8"))
        hasher.update(b"\0")
        hasher.update(path.read_bytes())
        hasher.update(b"\0")

    return hasher.hexdigest()[:40]


def main(argv: List[str]) -> int:
    repo_root = Path(__file__).resolve().parent.parent
    manifest_dir = Path(argv[1]) if len(argv) > 1 else repo_root / "daemon-rs"
    print(compute_build_hash(manifest_dir))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
