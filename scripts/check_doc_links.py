#!/usr/bin/env python3
"""Fail when tracked Markdown files point at repository files that do not exist.

Checks every tracked ``*.md`` file except the historical ``docs/features_logs/``:
  1. Relative links and images (``[text](../path)``, ``[ref]: path``) resolve.
  2. Backticked repository paths (```daemon/src/main.rs```) that start with a real
     top-level directory resolve from the repository root.

Fenced code blocks are skipped. Backticked globs, placeholders, and elided paths
(``*``, ``<name>``, ``{a,b}``, ``...``) are skipped, as are paths git ignores
(build outputs). Only tracked files count, so a local leftover cannot hide a
broken path.

Usage:
  python3 scripts/check_doc_links.py
  python3 scripts/check_doc_links.py --root /path/to/repo
"""

from __future__ import annotations

import argparse
import posixpath
import re
import subprocess
import sys
from pathlib import Path
from typing import Iterator, List, Optional, Sequence, Set, Tuple
from urllib.parse import unquote

EXCLUDED_PREFIXES = ("docs/features_logs/",)
# Fixtures whose Markdown is renderer input, not documentation.
EXCLUDED_PARTS = ("/src/test/", "/src/androidTest/", "/fuzz/corpus/")

_FENCE_RE = re.compile(r"^\s*(?:>\s*)*(`{3,}|~{3,})(.*)$")
_CODE_SPAN_RE = re.compile(r"(?<!`)(`+)(?!`)(.+?)(?<!`)\1(?!`)")
_LINK_RE = re.compile(r"\]\(\s*(?:<([^>]*)>|([^)\s]+))")
_REFERENCE_RE = re.compile(r"^\s{0,3}\[[^\]^][^\]]*\]:\s*(?:<([^>]*)>|(\S+))")
_SCHEME_RE = re.compile(r"^(?:[A-Za-z][A-Za-z0-9+.-]*:|//)")
_REPO_PATH_RE = re.compile(r"^[A-Za-z0-9_.@+-]+(?:/[A-Za-z0-9_.@+-]+)*/?$")
_LINE_SUFFIX_RE = re.compile(r":\d+(?:-\d+)?$")


def _git(root: Path, *args: str, stdin: Optional[str] = None) -> List[str]:
    result = subprocess.run(["git", "-C", str(root), *args], check=False, input=stdin, capture_output=True, text=True)
    # `git check-ignore` exits 1 when no path is ignored.
    if result.returncode not in ((0, 1) if args[0] == "check-ignore" else (0,)):
        raise RuntimeError(f"git {args[0]} failed: {result.stderr.strip()}")
    return [entry for entry in result.stdout.split("\0") if entry]


def _with_parents(files: Sequence[str]) -> Set[str]:
    known = {"."}
    for name in files:
        while name and name not in known:
            known.add(name)
            name = posixpath.dirname(name)
    return known


def _prose_lines(text: str) -> Iterator[Tuple[int, str]]:
    fence = ""
    for number, line in enumerate(text.splitlines(), 1):
        match = _FENCE_RE.match(line)
        if match:
            marker, rest = match.groups()
            if not fence:
                fence = marker
                continue
            if marker.startswith(fence) and not rest.strip():
                fence = ""
                continue
        if not fence:
            yield number, line


def _link_targets(line: str) -> Iterator[str]:
    without_code = _CODE_SPAN_RE.sub("", line)
    for regex in (_LINK_RE, _REFERENCE_RE):
        for match in regex.finditer(without_code):
            yield match.group(1) or match.group(2) or ""


def check_doc_links(root: Path) -> Tuple[List[str], int]:
    """Return ``(errors, number of Markdown files checked)`` for the repository at ``root``."""
    tracked = [name for name in _git(root, "ls-files", "-z") if (root / name).exists()]
    known = _with_parents(tracked)
    top_level_dirs = {name.split("/", 1)[0] for name in tracked if "/" in name}
    docs = [
        name
        for name in tracked
        if name.endswith(".md")
        and not name.startswith(EXCLUDED_PREFIXES)
        and not any(part in f"/{name}" for part in EXCLUDED_PARTS)
    ]

    errors: List[str] = []
    missing_paths: List[Tuple[str, str]] = []
    for doc in docs:
        for number, line in _prose_lines((root / doc).read_text(encoding="utf-8")):
            for raw in _link_targets(line):
                target = unquote(raw.split("#", 1)[0].split("?", 1)[0])
                if not target or _SCHEME_RE.match(raw):
                    continue
                base = "" if target.startswith("/") else posixpath.dirname(doc)
                if posixpath.normpath(posixpath.join(base, target.lstrip("/"))) not in known:
                    errors.append(f"{doc}:{number}: broken link: {raw}")
            for match in _CODE_SPAN_RE.finditer(line):
                path = _LINE_SUFFIX_RE.sub("", match.group(2).strip())
                if "/" not in path or "..." in path or not _REPO_PATH_RE.match(path):
                    continue
                if path.split("/", 1)[0] in top_level_dirs and posixpath.normpath(path) not in known:
                    missing_paths.append((path, f"{doc}:{number}: path does not exist: {path}"))

    if missing_paths:
        names = "".join(f"{path}\0" for path in sorted({path for path, _ in missing_paths}))
        ignored = set(_git(root, "check-ignore", "-z", "--stdin", stdin=names))
        errors.extend(error for path, error in missing_paths if path not in ignored)
    return errors, len(docs)


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Check that Markdown docs point at files that exist.")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root directory (defaults to parent of scripts/).",
    )
    args = parser.parse_args(argv)

    errors, checked = check_doc_links(args.root.resolve())
    if errors:
        print(f"Doc link check FAILED ({len(errors)} finding(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print(f"Doc links OK ({checked} Markdown files).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
