#!/usr/bin/env python3
"""Guard hot Compose composables against stability/skippability regressions.

Parses the Compose Compiler ``*-composables.txt`` report emitted during
``:app:compileDebugKotlin`` and enforces ``config/compose-stability-guard.json``:
  1. Every restartable composable under ``guarded_package_prefixes`` must be
     ``skippable`` (unless explicitly allowlisted in ``allow_non_skippable``).
  2. Every parameter of every composable under ``guarded_package_prefixes`` must
     not be marked ``unstable`` (unless explicitly allowlisted with a reason in
     ``allow_unstable_params``).
  3. Allowlist entries are ratchets: stale entries that no longer match a
     finding fail the check so fixed exceptions are cleaned up.
  4. Every class declared in ``config/compose-stability.conf`` is verified to
     exist under ``android/**/src/main/`` and contain no mutable ``var``
     or ``MutableList``/``MutableMap``/``MutableSet`` properties.

Usage:
  python3 scripts/check_compose_stability.py
  python3 scripts/check_compose_stability.py --report path/to/app-composables.txt
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

DEFAULT_CONFIG_REL = Path("config/compose-stability-guard.json")

_HEADER_RE = re.compile(
    r"^(?P<mods>(?:(?:restartable|skippable|readonly|inline)\s+)*)"
    r"(?:scheme\([^)]*\)\s+)?"
    r"fun\s+(?P<fq_name>[^\s(]+)\("
)
_UNSTABLE_PARAM_RE = re.compile(r"^\s*unstable\s+(?P<name>[^:\s]+)\s*:\s*(?P<type>.+?)\s*$")
_CLASS_DECL_RE = re.compile(
    r"\b(?:data\s+class|sealed\s+interface|sealed\s+class|class|interface)\s+(?P<name>[A-Za-z_][A-Za-z0-9_]*)\b"
)
_MUTABLE_PROP_RE = re.compile(r"\bvar\s+[A-Za-z_][A-Za-z0-9_]*\b|\bMutable(?:List|Map|Set|Collection)\b")


@dataclass(frozen=True)
class ComposableEntry:
    fq_name: str
    restartable: bool
    skippable: bool
    unstable_params: Tuple[Tuple[str, str], ...]


def parse_composables_report(text: str) -> List[ComposableEntry]:
    """Parse Compose Compiler ``*-composables.txt`` into structured entries."""
    entries: List[ComposableEntry] = []
    current_fq: Optional[str] = None
    current_restartable = False
    current_skippable = False
    current_unstable: List[Tuple[str, str]] = []

    def flush() -> None:
        nonlocal current_fq, current_restartable, current_skippable, current_unstable
        if current_fq is not None:
            entries.append(
                ComposableEntry(
                    fq_name=current_fq,
                    restartable=current_restartable,
                    skippable=current_skippable,
                    unstable_params=tuple(current_unstable),
                )
            )
            current_fq = None
            current_restartable = False
            current_skippable = False
            current_unstable = []

    for line in text.splitlines():
        header = _HEADER_RE.match(line)
        if header:
            flush()
            mods = set(header.group("mods").split())
            current_fq = header.group("fq_name")
            current_restartable = "restartable" in mods
            current_skippable = "skippable" in mods
            continue
        if current_fq is None:
            continue
        if line.strip() == ")":
            flush()
            continue
        param = _UNSTABLE_PARAM_RE.match(line)
        if param:
            current_unstable.append((param.group("name"), param.group("type")))

    flush()
    return entries


def _extract_declaration_snippet(source: str, start_idx: int) -> str:
    """Extract primary constructor + body (up to matching brace) for a Kotlin type declaration."""
    length = len(source)
    i = start_idx
    paren_depth = 0
    brace_depth = 0
    seen_brace = False
    while i < length:
        ch = source[i]
        if ch == "(":
            paren_depth += 1
        elif ch == ")":
            paren_depth = max(0, paren_depth - 1)
        elif ch == "{" and paren_depth == 0:
            brace_depth += 1
            seen_brace = True
        elif ch == "}" and paren_depth == 0 and seen_brace:
            brace_depth -= 1
            if brace_depth == 0:
                return source[start_idx : i + 1]
        elif ch == "\n" and paren_depth == 0 and not seen_brace:
            rest = source[i + 1 :].lstrip()
            if not rest.startswith(("{", ":", "where", "(")):
                return source[start_idx:i]
        i += 1
    return source[start_idx:]


def _strip_kotlin_comments(text: str) -> str:
    """Strip Kotlin comments and blank string/char literal bodies while preserving line structure."""
    out: List[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        if ch == "/" and nxt == "*":
            depth = 1
            i += 2
            while i < n and depth > 0:
                if text[i] == "/" and i + 1 < n and text[i + 1] == "*":
                    depth += 1
                    i += 2
                elif text[i] == "*" and i + 1 < n and text[i + 1] == "/":
                    depth -= 1
                    i += 2
                else:
                    if text[i] == "\n":
                        out.append("\n")
                    i += 1
            out.append(" ")
            continue
        if text[i : i + 3] == '"""':
            i += 3
            while i < n and text[i : i + 3] != '"""':
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            i = min(n, i + 3)
            out.append('""')
            continue
        if ch in ('"', "'"):
            quote = ch
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == quote:
                    i += 1
                    break
                else:
                    if text[i] == "\n":
                        out.append("\n")
                    i += 1
            out.append(quote + quote)
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def verify_stability_conf(repo_root: Path, stability_conf_path: Path) -> List[str]:
    """Verify every class in ``compose-stability.conf`` exists and has no mutable properties."""
    if not stability_conf_path.is_file():
        return [f"missing stability config file: {stability_conf_path}"]

    declared_classes: List[str] = []
    for raw_line in stability_conf_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith(("//", "#")):
            continue
        declared_classes.append(line)

    if not declared_classes:
        return [f"{stability_conf_path}: contains no class declarations"]

    # Index Kotlin production sources under android/**/src/main/ by package -> source texts.
    pkg_sources: Dict[str, List[str]] = {}
    android_dir = repo_root / "android"
    if android_dir.is_dir():
        for kt_path in sorted(android_dir.rglob("*.kt")):
            parts = kt_path.relative_to(repo_root).parts
            if "build" in parts or "src" not in parts:
                continue
            src_idx = parts.index("src")
            if src_idx + 1 >= len(parts) or parts[src_idx + 1] != "main":
                continue
            content = kt_path.read_text(encoding="utf-8")
            pkg_match = re.search(r"^\s*package\s+([A-Za-z0-9_.]+)", content, re.M)
            if pkg_match:
                pkg_sources.setdefault(pkg_match.group(1), []).append(_strip_kotlin_comments(content))

    errors: List[str] = []
    for fq_class in declared_classes:
        if "*" in fq_class:
            errors.append(
                f"compose-stability.conf: wildcard entry {fq_class!r} is disallowed; "
                "list verified immutable classes explicitly"
            )
            continue
        if "." not in fq_class:
            errors.append(f"compose-stability.conf: invalid class name {fq_class!r}")
            continue
        pkg, cls_name = fq_class.rsplit(".", 1)
        sources = pkg_sources.get(pkg, [])
        found_snippets: List[str] = []
        for src in sources:
            for m in _CLASS_DECL_RE.finditer(src):
                if m.group("name") == cls_name:
                    found_snippets.append(_extract_declaration_snippet(src, m.start()))
        if not found_snippets:
            errors.append(f"compose-stability.conf: class {fq_class} not found in android/**/src/main/")
            continue
        for snippet in found_snippets:
            mut = _MUTABLE_PROP_RE.search(snippet)
            if mut:
                errors.append(
                    f"compose-stability.conf: class {fq_class} contains mutable declaration {mut.group(0)!r}; "
                    f"remove from stability config or make it immutable"
                )
    return errors


def check_compose_stability(
    repo_root: Path,
    config_path: Path,
    report_override: Optional[Path] = None,
) -> Tuple[List[str], Dict[str, int]]:
    """Run all Compose stability checks and return ``(errors, stats)``."""
    raw = json.loads(config_path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        return ["config root must be a JSON object"], {}
    if raw.get("schema_version") != 1:
        return [f"unsupported schema_version: {raw.get('schema_version')!r} (expected 1)"], {}

    prefixes = raw.get("guarded_package_prefixes")
    if not isinstance(prefixes, list) or not prefixes or not all(isinstance(p, str) for p in prefixes):
        return ["config must define non-empty string list 'guarded_package_prefixes'"], {}

    min_guarded = raw.get("min_guarded_composables", 1)
    if not isinstance(min_guarded, int) or isinstance(min_guarded, bool) or min_guarded < 1:
        return ["config 'min_guarded_composables' must be a positive integer"], {}

    allow_non_skippable: Dict[str, Any] = raw.get("allow_non_skippable", {})
    allow_unstable_params: Dict[str, Any] = raw.get("allow_unstable_params", {})
    if not isinstance(allow_non_skippable, dict) or not isinstance(allow_unstable_params, dict):
        return ["config 'allow_non_skippable' and 'allow_unstable_params' must be objects"], {}

    errors: List[str] = []

    stability_conf_rel = raw.get("stability_config_path")
    if isinstance(stability_conf_rel, str) and stability_conf_rel:
        errors.extend(verify_stability_conf(repo_root, repo_root / stability_conf_rel))

    report_paths: List[Path]
    if report_override is not None:
        report_paths = [report_override]
    else:
        rel_reports = raw.get("report_paths")
        if isinstance(rel_reports, list) and rel_reports and all(isinstance(p, str) and p for p in rel_reports):
            report_paths = [repo_root / p for p in rel_reports]
        else:
            rel_report = raw.get("report_path")
            if not isinstance(rel_report, str) or not rel_report:
                return ["config must specify 'report_paths' (or 'report_path') or pass --report"], {}
            report_paths = [repo_root / rel_report]

    missing_reports = [p for p in report_paths if not p.is_file()]
    if missing_reports:
        return [
            f"Compose compiler report not found at {p}. "
            f"Run `gradle :app:assembleDebug -Pagentsterm.composeCompilerReports=true` first."
            for p in missing_reports
        ], {}

    entries: List[ComposableEntry] = []
    for report_path in report_paths:
        entries.extend(parse_composables_report(report_path.read_text(encoding="utf-8")))
    guarded = [e for e in entries if any(e.fq_name.startswith(p) for p in prefixes)]
    if len(guarded) < min_guarded:
        joined = ", ".join(str(p) for p in report_paths)
        errors.append(
            f"expected at least {min_guarded} guarded composables across [{joined}], "
            f"but only found {len(guarded)} (incremental compile or wrong variant? "
            f"Re-run `gradle :app:assembleDebug -Pagentsterm.composeCompilerReports=true`)"
        )

    matched_non_skippable: Set[str] = set()
    matched_unstable: Set[Tuple[str, str]] = set()

    for entry in guarded:
        if entry.restartable and not entry.skippable:
            if entry.fq_name in allow_non_skippable:
                matched_non_skippable.add(entry.fq_name)
            else:
                errors.append(f"non-skippable restartable composable: {entry.fq_name}")
        allowed_for_fn = allow_unstable_params.get(entry.fq_name, {})
        if not isinstance(allowed_for_fn, dict):
            allowed_for_fn = {}
        for param_name, param_type in entry.unstable_params:
            if param_name in allowed_for_fn:
                matched_unstable.add((entry.fq_name, param_name))
            else:
                errors.append(
                    f"unstable parameter in hot composable {entry.fq_name}: "
                    f"`{param_name}: {param_type}` (mark type @Immutable/@Stable, "
                    f"add verified immutable :core-data type to compose-stability.conf, or refactor)"
                )

    for fq_name in sorted(allow_non_skippable.keys()):
        if fq_name not in matched_non_skippable:
            errors.append(f"stale allow_non_skippable entry: {fq_name} (remove it)")

    for fq_name, params in sorted(allow_unstable_params.items()):
        if not isinstance(params, dict):
            errors.append(f"invalid allow_unstable_params[{fq_name!r}]: must be an object")
            continue
        for param_name, reason in sorted(params.items()):
            if not isinstance(reason, str) or not reason.strip():
                errors.append(f"allow_unstable_params[{fq_name!r}][{param_name!r}] must include a non-empty reason")
            if (fq_name, param_name) not in matched_unstable:
                errors.append(f"stale allow_unstable_params entry: {fq_name}({param_name}) (remove it)")

    stats = {
        "total_composables": len(entries),
        "guarded_composables": len(guarded),
        "allowed_unstable_params": len(matched_unstable),
    }
    return errors, stats


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Verify Compose compiler stability and skippability for hot UI.")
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
        help="Path to compose-stability-guard.json (defaults to <root>/config/compose-stability-guard.json).",
    )
    parser.add_argument(
        "--report",
        type=Path,
        default=None,
        help="Optional override path to app-composables.txt.",
    )
    args = parser.parse_args(list(argv) if argv is not None else None)

    repo_root = args.root.resolve()
    config_path = (args.config if args.config is not None else repo_root / DEFAULT_CONFIG_REL).resolve()
    report_override = args.report.resolve() if args.report is not None else None

    errors, stats = check_compose_stability(repo_root, config_path, report_override=report_override)
    if errors:
        print(f"Compose stability check FAILED ({len(errors)} finding(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1

    print(
        f"Compose stability OK (guarded={stats['guarded_composables']}/{stats['total_composables']}, "
        f"allowlisted_unstable_params={stats['allowed_unstable_params']})."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
