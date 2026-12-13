#!/usr/bin/env python3
"""Enforce production source file line-count caps and per-file ratchets.

Reads declarative rules from ``config/file-size-ratchets.json`` and checks:
  1. Every matching production source file stays at or below ``max_lines``
     (unless listed with an explicit per-file cap in ``ratchets``).
  2. Every ratcheted file stays at or below its recorded line cap.
  3. No ratchet entry is stale (missing/excluded file, file now <= ``max_lines``,
     or ratchet looser than ``actual + tighten_slack``).

Usage:
  python3 scripts/check_file_sizes.py
  python3 scripts/check_file_sizes.py --root /path/to/repo --config /path/to/config.json
"""

from __future__ import annotations

import argparse
import fnmatch
import json
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

DEFAULT_CONFIG_REL = Path("config/file-size-ratchets.json")


def _matches_any_glob(rel_posix: str, globs: Sequence[str]) -> bool:
    for pattern in globs:
        if fnmatch.fnmatch(rel_posix, pattern):
            return True
        if pattern.startswith("**/") and fnmatch.fnmatch(rel_posix, pattern[3:]):
            return True
    return False


def _count_lines(path: Path) -> int:
    with path.open("rb") as handle:
        return sum(1 for _ in handle)


def _discover_files(
    repo_root: Path,
    roots: Sequence[str],
    include_globs: Sequence[str],
    exclude_globs: Sequence[str],
) -> List[Path]:
    discovered: Set[Path] = set()
    for root_rel in roots:
        root_dir = repo_root / root_rel
        if not root_dir.is_dir():
            continue
        for path in root_dir.rglob("*"):
            if not path.is_file():
                continue
            rel_posix = path.relative_to(repo_root).as_posix()
            parts = path.relative_to(repo_root).parts
            if "build" in parts or ".gradle" in parts or "target" in parts:
                continue
            if not _matches_any_glob(rel_posix, include_globs):
                continue
            if _matches_any_glob(rel_posix, exclude_globs):
                continue
            discovered.add(path)
    return sorted(discovered, key=lambda p: p.relative_to(repo_root).as_posix())


def _check_rule(repo_root: Path, rule: Dict[str, Any]) -> Tuple[List[str], int]:
    errors: List[str] = []
    name = rule.get("name")
    if not isinstance(name, str) or not name:
        return ["rule missing non-empty string 'name'"], 0

    roots = rule.get("roots")
    include_globs = rule.get("include_globs")
    exclude_globs = rule.get("exclude_globs", [])
    max_lines = rule.get("max_lines")
    tighten_slack = rule.get("tighten_slack", 50)
    ratchets = rule.get("ratchets", {})

    if not isinstance(roots, list) or not all(isinstance(r, str) for r in roots):
        errors.append(f"{name}: 'roots' must be a list of strings")
    if not isinstance(include_globs, list) or not all(isinstance(g, str) for g in include_globs):
        errors.append(f"{name}: 'include_globs' must be a list of strings")
    if not isinstance(exclude_globs, list) or not all(isinstance(g, str) for g in exclude_globs):
        errors.append(f"{name}: 'exclude_globs' must be a list of strings")
    if not isinstance(max_lines, int) or isinstance(max_lines, bool) or max_lines <= 0:
        errors.append(f"{name}: 'max_lines' must be a positive integer")
    if not isinstance(tighten_slack, int) or isinstance(tighten_slack, bool) or tighten_slack < 0:
        errors.append(f"{name}: 'tighten_slack' must be a non-negative integer")
    if not isinstance(ratchets, dict):
        errors.append(f"{name}: 'ratchets' must be an object mapping file -> max line count")
    if errors:
        return errors, 0

    assert isinstance(roots, list)
    assert isinstance(include_globs, list)
    assert isinstance(exclude_globs, list)
    assert isinstance(max_lines, int)
    assert isinstance(tighten_slack, int)
    assert isinstance(ratchets, dict)

    files = _discover_files(repo_root, roots, include_globs, exclude_globs)
    counts: Dict[str, int] = {}
    for path in files:
        rel_posix = path.relative_to(repo_root).as_posix()
        counts[rel_posix] = _count_lines(path)

    for rel_file, limit in sorted(ratchets.items()):
        if not isinstance(rel_file, str) or not isinstance(limit, int) or isinstance(limit, bool):
            errors.append(f"{name}: invalid ratchet entry {rel_file!r}: {limit!r}")
            continue
        if limit <= max_lines:
            errors.append(f"{name}: ratchet for {rel_file} ({limit}) is <= default max_lines ({max_lines}); remove it")
            continue
        if rel_file not in counts:
            errors.append(f"{name}: stale ratchet for missing or excluded file {rel_file}; remove it")
            continue
        actual = counts[rel_file]
        if actual <= max_lines:
            errors.append(
                f"{name}: stale ratchet for {rel_file} (now {actual} <= {max_lines} lines); remove it from ratchets"
            )
        elif actual > limit:
            errors.append(
                f"{name}: {rel_file} grew to {actual} lines (ratchet cap: {limit}); split or trim before merging"
            )
        elif limit - actual > tighten_slack:
            errors.append(
                f"{name}: loose ratchet for {rel_file} (actual {actual} lines vs cap {limit}, "
                f"slack > {tighten_slack}); tighten cap to {actual}"
            )

    for rel_file, actual in sorted(counts.items()):
        if rel_file in ratchets:
            continue
        if actual > max_lines:
            errors.append(
                f"{name}: {rel_file} has {actual} lines (limit: {max_lines}); split the file into smaller units"
            )

    return errors, len(counts)


def check_file_sizes(repo_root: Path, config_path: Path) -> Tuple[List[str], Dict[str, int]]:
    """Run all file-size checks and return ``(errors, checked_counts_by_rule)``."""
    raw = json.loads(config_path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        return ["config root must be a JSON object"], {}
    if raw.get("schema_version") != 1:
        return [f"unsupported schema_version: {raw.get('schema_version')!r} (expected 1)"], {}

    rules = raw.get("rules")
    if not isinstance(rules, list) or not rules:
        return ["config must contain a non-empty 'rules' list"], {}

    errors: List[str] = []
    summary: Dict[str, int] = {}
    seen_names: Set[str] = set()
    for rule in rules:
        if not isinstance(rule, dict):
            errors.append("each entry in 'rules' must be a JSON object")
            continue
        rule_name = rule.get("name")
        if isinstance(rule_name, str):
            if rule_name in seen_names:
                errors.append(f"duplicate rule name: {rule_name!r}")
                continue
            seen_names.add(rule_name)
        rule_errors, checked = _check_rule(repo_root, rule)
        errors.extend(rule_errors)
        if isinstance(rule_name, str):
            summary[rule_name] = checked
    return errors, summary


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Check production source file line counts against ratchets.")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root directory (defaults to parent of scripts/).",
    )
    parser.add_argument(
        "--config",
        type=Path,
        default=None,
        help="Path to file-size-ratchets.json (defaults to <root>/config/file-size-ratchets.json).",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    repo_root = args.root.resolve()
    config_path = (args.config if args.config is not None else repo_root / DEFAULT_CONFIG_REL).resolve()

    errors, summary = check_file_sizes(repo_root, config_path)
    if errors:
        print(f"File-size ratchet check FAILED ({len(errors)} finding(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    counts_str = ", ".join(f"{k}={v}" for k, v in sorted(summary.items()))
    print(f"File-size ratchets OK ({counts_str}).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
