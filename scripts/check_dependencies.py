#!/usr/bin/env python3
"""Enforce declarative internal module and package dependency rules.

Checks four dependency graphs against ``config/dependency-rules.json``:
  1. Rust daemon modules (``daemon/src/`` production ``crate::*`` imports)
  2. Android Gradle module dependencies (``android/core/*`` and ``android/app``)
  3. Android ``:app`` Kotlin package layering (separating ``:core-*`` symbols)
  4. Python ``infra/`` package layering (via ``ast``)

Every rule set also verifies that:
  - Newly added top-level modules/packages are explicitly registered in the rules
  - The allowed graph contains no undeclared dependency cycles
  - Per-file ratchet ``allow_edges`` entries are still needed (stale entries fail)

Usage:
  python3 scripts/check_dependencies.py
  python3 scripts/check_dependencies.py --root /path/to/repo --config /path/to/rules.json
"""

from __future__ import annotations

import argparse
import ast
import json
import re
import sys
from collections import defaultdict
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Sequence, Set, Tuple

DEFAULT_CONFIG_REL = Path("config/dependency-rules.json")

_RUST_IDENT_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
_RUST_USE_CRATE_RE = re.compile(r"\buse\s+crate::")
_RUST_PATH_CRATE_RE = re.compile(r"\bcrate::([A-Za-z_][A-Za-z0-9_]*)")

_GRADLE_PROJECT_DEP_RE = re.compile(r'\bproject\(\s*"(:[^"]+)"\s*\)')
_SETTINGS_PROJECT_DIR_RE = re.compile(r'project\(\s*"(:[^"]+)"\s*\)\.projectDir\s*=\s*file\(\s*"([^"]+)"\s*\)')
_IGNORED_VARIANTS_FLAG_RE = re.compile(r"-Pdependency\.analysis\.android\.ignored\.variants=([A-Za-z0-9_,]+)")
_DEFAULT_IGNORED_NON_DEBUG_VARIANTS: Tuple[str, ...] = (
    "release",
    "releaseE2e",
    "benchmark",
    "benchmarkProfile",
)
_TEST_ONLY_ALLOWED_CONFIG_RE = re.compile(r"^test(?:Debug)?(?:Implementation|CompileOnly|RuntimeOnly)$")
_DEPENDENCY_CONFIG_SUFFIX_ALT = (
    "Implementation|Api|CompileOnlyApi|CompileOnly|RuntimeOnly|"
    "AnnotationProcessor|Ksp|LintChecks|LintPublish|CoreLibraryDesugaring|BaselineProfile"
)
_NON_FAIL_SEVERITY_RE = re.compile(r'\bseverity\s*\(\s*"(warn|ignore)"\s*\)')
_FAIL_SEVERITY_RE = re.compile(r'\bseverity\s*\(\s*"fail"\s*\)')

_KOTLIN_PACKAGE_RE = re.compile(r"^\s*package\s+([A-Za-z0-9_.]+)", re.M)
_KOTLIN_IMPORT_RE = re.compile(r"^\s*import\s+([A-Za-z0-9_.*]+)", re.M)
_KOTLIN_TOP_DECL_RE = re.compile(
    r"^(?:(?:public|internal|private|sealed|data|enum|value|abstract|open|annotation|inline|"
    r"suspend|const|override|expect|actual|tailrec|operator|infix|external)\s+)*"
    r"(?:class|interface|object|fun|val|var|typealias)\s+"
    r"(?:<[^>\n]+>\s+)?(?:[A-Za-z0-9_?.*<>]+\.)?([A-Za-z_][A-Za-z0-9_]*)",
    re.M,
)
_KOTLIN_FQ_PREFIX = "com.appevol.agentsterm."
_KOTLIN_FQ_RE = re.compile(r"\bcom\.appevol\.agentsterm\.([A-Za-z0-9_.]+)")


# ---------------------------------------------------------------------------
# Generic graph / rule validation
# ---------------------------------------------------------------------------


def _find_cycles(graph: Dict[str, List[str]]) -> List[Tuple[str, ...]]:
    """Return canonicalized elementary cycles present in ``graph``."""
    cycles: Set[Tuple[str, ...]] = set()
    nodes = sorted(graph.keys())

    def dfs(start: str, current: str, path: List[str], visited: Set[str]) -> None:
        for nxt in sorted(graph.get(current, ())):
            if nxt == start:
                cycles.add(tuple(path))
            elif nxt > start and nxt not in visited:
                visited.add(nxt)
                path.append(nxt)
                dfs(start, nxt, path, visited)
                path.pop()
                visited.remove(nxt)

    for node in nodes:
        dfs(node, node, [node], {node})
    return sorted(cycles)


def _canonical_cycle(cycle: Sequence[str]) -> Tuple[str, ...]:
    if not cycle:
        return ()
    min_idx = min(range(len(cycle)), key=lambda i: cycle[i])
    return tuple(cycle[min_idx:]) + tuple(cycle[:min_idx])


def _validate_section_schema(section_name: str, section: Dict[str, Any]) -> List[str]:
    errors: List[str] = []
    allowed = section.get("allowed")
    if not isinstance(allowed, dict):
        return [f"{section_name}: missing or invalid 'allowed' object"]

    known_nodes = set(allowed.keys())
    graph: Dict[str, List[str]] = {}
    for src, targets in allowed.items():
        if not isinstance(targets, list) or not all(isinstance(t, str) for t in targets):
            errors.append(f"{section_name}: 'allowed.{src}' must be a list of strings")
            continue
        for tgt in targets:
            if tgt not in known_nodes:
                errors.append(f"{section_name}: 'allowed.{src}' references undeclared module '{tgt}'")
        graph[src] = targets

    known_cycles_raw = section.get("known_cycles", [])
    if not isinstance(known_cycles_raw, list):
        errors.append(f"{section_name}: 'known_cycles' must be a list of cycles")
        known_cycles_raw = []
    known_cycles = {_canonical_cycle(c) for c in known_cycles_raw if isinstance(c, list) and len(c) >= 2}

    actual_cycles = set(_find_cycles(graph))
    for cyc in sorted(actual_cycles - known_cycles):
        errors.append(f"{section_name}: undeclared dependency cycle in allowed rules: {' -> '.join([*cyc, cyc[0]])}")
    for cyc in sorted(known_cycles - actual_cycles):
        errors.append(
            f"{section_name}: stale entry in 'known_cycles' (cycle no longer exists): {' -> '.join([*cyc, cyc[0]])}"
        )

    allow_edges = section.get("allow_edges", {})
    if not isinstance(allow_edges, dict):
        errors.append(f"{section_name}: 'allow_edges' must be an object mapping file -> list of targets")
    else:
        for rel_file, targets in allow_edges.items():
            if not isinstance(targets, list) or not all(isinstance(t, str) for t in targets):
                errors.append(f"{section_name}: 'allow_edges[{rel_file!r}]' must be a list of strings")
                continue
            for tgt in targets:
                if tgt not in known_nodes:
                    errors.append(f"{section_name}: 'allow_edges[{rel_file!r}]' references undeclared target '{tgt}'")

    test_only_modules = section.get("test_only_modules", [])
    if not isinstance(test_only_modules, list) or not all(isinstance(m, str) for m in test_only_modules):
        errors.append(f"{section_name}: 'test_only_modules' must be a list of strings")
    else:
        for mod in test_only_modules:
            if mod not in known_nodes:
                errors.append(f"{section_name}: 'test_only_modules' references undeclared module '{mod}'")
    return errors


def _check_observed_edges(
    section_name: str,
    section: Dict[str, Any],
    discovered_nodes: Set[str],
    observed_file_edges: Dict[str, Tuple[str, Set[str]]],
) -> List[str]:
    """Validate observed ``file -> (src_module, {targets})`` against ``allowed`` and ``allow_edges``."""
    errors: List[str] = []
    allowed: Dict[str, List[str]] = section["allowed"]
    ignored_nodes: Set[str] = set(section.get("ignored", ()))
    allow_edges: Dict[str, List[str]] = section.get("allow_edges", {})

    undeclared = sorted(discovered_nodes - set(allowed.keys()) - ignored_nodes)
    for mod in undeclared:
        errors.append(f"{section_name}: undeclared module/package '{mod}' — add it to config/dependency-rules.json")

    used_allow_edges: Dict[str, Set[str]] = defaultdict(set)

    for rel_file in sorted(observed_file_edges.keys()):
        src, targets = observed_file_edges[rel_file]
        if src in ignored_nodes or src not in allowed:
            continue
        allowed_set = set(allowed[src])
        ratchet_set = set(allow_edges.get(rel_file, ()))
        for tgt in sorted(targets):
            if tgt == src or tgt in ignored_nodes:
                continue
            if tgt in allowed_set:
                continue
            if tgt in ratchet_set:
                used_allow_edges[rel_file].add(tgt)
                continue
            errors.append(
                f"{section_name}: forbidden dependency {src} -> {tgt} in {rel_file} "
                f"(allowed from {src}: {sorted(allowed_set)})"
            )

    for rel_file, ratcheted_targets in sorted(allow_edges.items()):
        used = used_allow_edges.get(rel_file, set())
        for tgt in sorted(ratcheted_targets):
            if tgt not in used:
                errors.append(
                    f"{section_name}: stale allow_edges entry {rel_file} -> {tgt} "
                    f"(remove it from config/dependency-rules.json to tighten the ratchet)"
                )
    return errors


# ---------------------------------------------------------------------------
# Comment / string / cfg(test) stripping helpers
# ---------------------------------------------------------------------------


def _strip_c_style_comments_and_strings(text: str, *, nested_block_comments: bool = False) -> str:
    """Replace comments and string/char literals with spaces while preserving line structure."""
    out: List[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""

        # Line comment
        if ch == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue

        # Block comment
        if ch == "/" and nxt == "*":
            depth = 1
            i += 2
            while i < n and depth > 0:
                if nested_block_comments and text[i] == "/" and i + 1 < n and text[i + 1] == "*":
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

        # Kotlin triple-quoted raw string
        if not nested_block_comments and text[i : i + 3] == '"""':
            i += 3
            while i < n and text[i : i + 3] != '"""':
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            i = min(n, i + 3)
            out.append(" ")
            continue

        # Rust raw string r#"..."# / br#"..."#
        if nested_block_comments and (
            (ch == "r" and (nxt == '"' or nxt == "#"))
            or (ch == "b" and nxt == "r" and i + 2 < n and text[i + 2] in ('"', "#"))
        ):
            j = i + (2 if ch == "b" else 1)
            hashes = 0
            while j < n and text[j] == "#":
                hashes += 1
                j += 1
            if j < n and text[j] == '"':
                j += 1
                closer = '"' + ("#" * hashes)
                end_idx = text.find(closer, j)
                if end_idx == -1:
                    out.append(" ")
                    break
                out.append("\n" * text[j:end_idx].count("\n"))
                out.append(" ")
                i = end_idx + len(closer)
                continue

        # Normal double-quoted string
        if ch == '"':
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    if text[i] == "\n":
                        out.append("\n")
                    i += 1
            out.append(" ")
            continue

        # Character literal (avoid treating Rust lifetimes like `'a` as char literals)
        if ch == "'":
            if i + 2 < n and text[i + 1] == "\\" and i + 3 < n:
                end_q = text.find("'", i + 2)
                if end_q != -1 and end_q - i <= 10:
                    i = end_q + 1
                    out.append(" ")
                    continue
            elif i + 2 < n and text[i + 2] == "'" and text[i + 1] != "\n":
                i += 3
                out.append(" ")
                continue

        out.append(ch)
        i += 1
    return "".join(out)


def _strip_rust_cfg_test_items(code: str) -> str:
    """Remove items annotated with ``#[cfg(test)]`` from comment/string-stripped Rust code."""
    cfg_re = re.compile(r"#\[\s*cfg\s*\(\s*test\s*\)\s*\]")
    result: List[str] = []
    pos = 0
    n = len(code)
    while pos < n:
        m = cfg_re.search(code, pos)
        if not m:
            result.append(code[pos:])
            break
        result.append(code[pos : m.start()])
        i = m.end()
        # Skip any stacked attributes like `#[allow(...)]` or `#[test]`
        while True:
            while i < n and code[i].isspace():
                i += 1
            if i + 1 < n and code[i] == "#" and code[i + 1] == "[":
                bracket_depth = 0
                while i < n:
                    if code[i] == "[":
                        bracket_depth += 1
                    elif code[i] == "]":
                        bracket_depth -= 1
                        if bracket_depth == 0:
                            i += 1
                            break
                    i += 1
                continue
            break
        # Skip the annotated item: either up to matching `{...}` or terminating `;`
        brace_depth = 0
        seen_brace = False
        while i < n:
            ch = code[i]
            if ch == "{":
                brace_depth += 1
                seen_brace = True
            elif ch == "}":
                brace_depth -= 1
                if seen_brace and brace_depth == 0:
                    i += 1
                    break
            elif ch == ";" and not seen_brace:
                i += 1
                break
            i += 1
        pos = i
    return "".join(result)


def _extract_rust_crate_targets(raw_text: str) -> Set[str]:
    """Extract top-level ``crate::<module>`` targets referenced in production Rust code."""
    stripped = _strip_c_style_comments_and_strings(raw_text, nested_block_comments=True)
    prod = _strip_rust_cfg_test_items(stripped)
    targets: Set[str] = set()

    # 1. Direct `crate::<module>` references anywhere in code or `use crate::foo::...`
    for m in _RUST_PATH_CRATE_RE.finditer(prod):
        targets.add(m.group(1))

    # 2. Grouped `use crate::{foo::..., bar};`
    for m in _RUST_USE_CRATE_RE.finditer(prod):
        idx = m.end()
        while idx < len(prod) and prod[idx].isspace():
            idx += 1
        if idx < len(prod) and prod[idx] == "{":
            depth = 1
            idx += 1
            start = idx
            while idx < len(prod) and depth > 0:
                if prod[idx] == "{":
                    depth += 1
                elif prod[idx] == "}":
                    depth -= 1
                    if depth == 0:
                        break
                idx += 1
            group_body = prod[start:idx]
            # Split top-level comma-separated entries inside `{...}`
            entry_depth = 0
            token_start = 0
            for j, ch in enumerate(group_body):
                if ch == "{":
                    entry_depth += 1
                elif ch == "}":
                    entry_depth -= 1
                elif ch == "," and entry_depth == 0:
                    part = group_body[token_start:j].strip()
                    im = _RUST_IDENT_RE.match(part)
                    if im and im.group(0) != "self":
                        targets.add(im.group(0))
                    token_start = j + 1
            tail = group_body[token_start:].strip()
            im = _RUST_IDENT_RE.match(tail)
            if im and im.group(0) != "self":
                targets.add(im.group(0))

    return targets


# ---------------------------------------------------------------------------
# Per-ecosystem checkers
# ---------------------------------------------------------------------------


def check_rust_daemon(repo_root: Path, section: Dict[str, Any]) -> List[str]:
    src_root = repo_root / "daemon" / "src"
    if not src_root.is_dir():
        return [f"rust_daemon: missing directory {src_root}"]

    discovered: Set[str] = set()
    observed: Dict[str, Tuple[str, Set[str]]] = {}

    for rs_file in sorted(src_root.rglob("*.rs")):
        rel = rs_file.relative_to(src_root)
        # Skip dedicated test files
        if rs_file.name == "tests.rs" or rs_file.name.endswith("_tests.rs"):
            continue
        mod_name = rs_file.stem if len(rel.parts) == 1 else rel.parts[0]
        discovered.add(mod_name)
        rel_str = (Path("daemon/src") / rel).as_posix()
        targets = _extract_rust_crate_targets(rs_file.read_text(encoding="utf-8"))
        observed[rel_str] = (mod_name, targets)

    return _check_observed_edges("rust_daemon", section, discovered, observed)


def _discover_android_gradle_modules(repo_root: Path) -> Dict[str, Path]:
    """Discover Android Gradle modules via ``settings.gradle.kts`` (or directory fallback)."""
    module_dirs: Dict[str, Path] = {}
    settings_file = repo_root / "settings.gradle.kts"
    if settings_file.is_file():
        raw = _strip_comments_only(settings_file.read_text(encoding="utf-8"))
        for mod_name, rel_dir in _SETTINGS_PROJECT_DIR_RE.findall(raw):
            build_file = repo_root / rel_dir / "build.gradle.kts"
            if build_file.is_file():
                module_dirs[mod_name] = build_file
        if module_dirs:
            return module_dirs

    for group, prefix in (("core", ":core-"), ("ui", ":ui-"), ("feature", ":feature-")):
        group_dir = repo_root / "android" / group
        if group_dir.is_dir():
            for child in sorted(group_dir.iterdir()):
                build_file = child / "build.gradle.kts"
                if build_file.is_file():
                    module_dirs[f"{prefix}{child.name}"] = build_file
    app_build = repo_root / "android" / "app" / "build.gradle.kts"
    if app_build.is_file():
        module_dirs[":app"] = app_build
    return module_dirs


def _skip_kotlin_string(code: str, start: int) -> int:
    """Advance past a Kotlin double-quoted, triple-quoted, or char literal starting at ``start``."""
    n = len(code)
    if code[start : start + 3] == '"""':
        i = start + 3
        while i < n and code[i : i + 3] != '"""':
            i += 1
        return min(n, i + 3)
    if code[start] == '"':
        i = start + 1
        while i < n:
            if code[i] == "\\" and i + 1 < n:
                i += 2
            elif code[i] == '"':
                return i + 1
            else:
                i += 1
        return n
    if code[start] == "'":
        if start + 2 < n and code[start + 1] == "\\" and start + 3 < n:
            end_q = code.find("'", start + 2)
            if end_q != -1 and end_q - start <= 10:
                return end_q + 1
        elif start + 2 < n and code[start + 2] == "'" and code[start + 1] != "\n":
            return start + 3
    return start + 1


def _find_matching_brace(code: str, open_idx: int) -> int:
    """Return index of the ``}`` matching ``code[open_idx] == '{'`` (skipping string literals), or -1."""
    n = len(code)
    depth = 0
    i = open_idx
    while i < n:
        ch = code[i]
        if ch in ('"', "'"):
            i = _skip_kotlin_string(code, i)
            continue
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    return -1


def _extract_named_blocks(code: str, name: str) -> List[str]:
    """Extract inner bodies of top-level ``<name> { ... }`` blocks from comment-stripped Kotlin DSL."""
    blocks: List[str] = []
    pattern = re.compile(rf"\b{re.escape(name)}\s*\{{")
    n = len(code)
    i = 0
    while i < n:
        ch = code[i]
        if ch in ('"', "'"):
            i = _skip_kotlin_string(code, i)
            continue
        m = pattern.match(code, i)
        if m and (i == 0 or not (code[i - 1].isalnum() or code[i - 1] == "_")):
            open_idx = m.end() - 1
            close_idx = _find_matching_brace(code, open_idx)
            if close_idx == -1:
                break
            blocks.append(code[open_idx + 1 : close_idx])
            i = close_idx + 1
            continue
        i += 1
    return blocks


def _extract_ignored_variants(repo_root: Path) -> Tuple[str, ...]:
    """Return non-debug variants ignored by CI buildHealthDebug (defaults union build_android.py)."""
    variants: Set[str] = set(_DEFAULT_IGNORED_NON_DEBUG_VARIANTS)
    build_android = repo_root / "infra" / "release" / "build_android.py"
    if build_android.is_file():
        text = build_android.read_text(encoding="utf-8")
        for csv in _IGNORED_VARIANTS_FLAG_RE.findall(text):
            for entry in csv.split(","):
                cleaned = entry.strip()
                if cleaned:
                    variants.add(cleaned)
    return tuple(sorted(variants, key=lambda v: (-len(v), v)))


def _build_ignored_variant_config_re(ignored_variants: Sequence[str]) -> re.Pattern[str]:
    variant_alt = "|".join(re.escape(v) for v in ignored_variants)
    return re.compile(
        rf"(?:(?:testFixtures|androidTest|test)?(?:{variant_alt})(?:UnitTest|AndroidTest)?(?:{_DEPENDENCY_CONFIG_SUFFIX_ALT})"
        rf"|ksp(?:TestFixtures|AndroidTest|Test)?(?:{variant_alt})(?:UnitTest|AndroidTest)?)",
        re.IGNORECASE,
    )


def _find_enclosing_dependency_config(block_body: str, project_start: int) -> Optional[str]:
    """Walk backward from ``project(...)`` to extract the enclosing Gradle dependency configuration name."""
    depth = 0
    outer_open: Optional[int] = None
    i = project_start - 1
    while i >= 0:
        ch = block_body[i]
        if ch == ")":
            depth += 1
        elif ch == "(":
            if depth == 0:
                outer_open = i
                depth = -1
            elif depth > 0:
                depth -= 1
        elif ch in (";", "\n", "{") and depth == -1:
            break
        i -= 1

    if outer_open is None:
        return None
    prefix = block_body[:outer_open].rstrip()
    m_ident = re.search(r"([A-Za-z_][A-Za-z0-9_]*)$", prefix)
    if m_ident:
        ident = m_ident.group(1)
        if ident in ("add", "addProvider"):
            m_add_cfg = re.match(r'\s*"([^"]+)"\s*,', block_body[outer_open + 1 :])
            return m_add_cfg.group(1) if m_add_cfg else None
        if ident in ("testFixtures", "platform", "enforcedPlatform"):
            # Keep walking outward past helper wrappers like testImplementation(testFixtures(project(...))).
            return _find_enclosing_dependency_config(block_body, m_ident.start())
        return ident
    m_quoted = re.search(r'"([^"]+)"$', prefix)
    if m_quoted:
        return m_quoted.group(1)
    return None


def _check_dependency_analysis_policy(repo_root: Path) -> List[str]:
    """Verify root build.gradle.kts keeps dependencyAnalysis fail severity and no global ignored variants."""
    errors: List[str] = []
    root_build = repo_root / "build.gradle.kts"
    if not root_build.is_file():
        return ["android_gradle: missing root build.gradle.kts (cannot verify dependencyAnalysis policy)"]

    stripped = _strip_comments_only(root_build.read_text(encoding="utf-8"))
    analysis_blocks = _extract_named_blocks(stripped, "dependencyAnalysis")
    if not analysis_blocks:
        return ["android_gradle: root build.gradle.kts missing dependencyAnalysis { ... } block"]

    found_fail = False
    for analysis_body in analysis_blocks:
        for issues_body in _extract_named_blocks(analysis_body, "issues"):
            for non_fail in _NON_FAIL_SEVERITY_RE.finditer(issues_body):
                errors.append(
                    f"android_gradle: build.gradle.kts downgrades dependencyAnalysis severity to "
                    f'"{non_fail.group(1)}" inside issues {{ ... }}'
                )
            for all_body in _extract_named_blocks(issues_body, "all"):
                for on_any_body in _extract_named_blocks(all_body, "onAny"):
                    if _FAIL_SEVERITY_RE.search(on_any_body):
                        found_fail = True

    if not found_fail:
        errors.append(
            'android_gradle: build.gradle.kts must keep dependencyAnalysis issues.all.onAny { severity("fail") }'
        )

    # Verify buildHealthDebug only excludes :microbenchmark (which CI analyzes via :microbenchmark:projectHealth).
    bhd_match = re.search(r'tasks\.register\s*\(\s*"buildHealthDebug"\s*\)\s*\{', stripped)
    if not bhd_match:
        errors.append('android_gradle: root build.gradle.kts missing tasks.register("buildHealthDebug")')
    else:
        open_idx = bhd_match.end() - 1
        close_idx = _find_matching_brace(stripped, open_idx)
        if close_idx != -1:
            bhd_body = stripped[open_idx + 1 : close_idx]
            for excluded in re.findall(r'sub\.path\s*!=\s*"([^"]+)"', bhd_body):
                if excluded != ":microbenchmark":
                    errors.append(
                        f"android_gradle: buildHealthDebug excludes unexpected module '{excluded}' "
                        f"(only ':microbenchmark' is analyzed separately)"
                    )

    gradle_props = repo_root / "gradle.properties"
    if gradle_props.is_file():
        for line in gradle_props.read_text(encoding="utf-8").splitlines():
            clean = line.strip()
            if not clean or clean.startswith(("#", "!")):
                continue
            if clean.startswith("dependency.analysis.android.ignored.variants"):
                errors.append(
                    "android_gradle: gradle.properties must not set dependency.analysis.android.ignored.variants "
                    "globally (it would disable analysis for :microbenchmark and local buildHealth runs)"
                )
    return errors


def _check_ignored_variant_dependencies(
    repo_root: Path,
    module_dirs: Dict[str, Path],
    ignored_variants: Sequence[str],
) -> List[str]:
    """Fail if any non-:microbenchmark Android module declares dependencies on ignored variants."""
    if not ignored_variants:
        return []
    errors: List[str] = []
    cfg_re = _build_ignored_variant_config_re(ignored_variants)
    bare_call_re = re.compile(rf"(?<![A-Za-z0-9_])({cfg_re.pattern})\s*\(", re.IGNORECASE)
    quoted_cfg_re = re.compile(rf'"({cfg_re.pattern})"', re.IGNORECASE)

    for mod_name, build_file in sorted(module_dirs.items()):
        if mod_name == ":microbenchmark":
            continue
        rel_str = build_file.relative_to(repo_root).as_posix()
        raw_no_comments = _strip_comments_only(build_file.read_text(encoding="utf-8"))
        for dep_body in _extract_named_blocks(raw_no_comments, "dependencies"):
            found: Set[str] = set()
            dep_no_strings = _strip_c_style_comments_and_strings(dep_body, nested_block_comments=False)
            for m in bare_call_re.finditer(dep_no_strings):
                found.add(m.group(1))
            for m in quoted_cfg_re.finditer(dep_body):
                found.add(m.group(1))
            for cfg_name in sorted(found):
                errors.append(
                    f"android_gradle: forbidden ignored-variant dependency configuration '{cfg_name}' "
                    f"in {rel_str} (non-debug variants {list(ignored_variants)} are skipped by buildHealthDebug)"
                )
    return errors


def check_android_gradle(repo_root: Path, section: Dict[str, Any]) -> List[str]:
    module_dirs = _discover_android_gradle_modules(repo_root)
    test_only_modules: Set[str] = set(section.get("test_only_modules", ()))

    discovered = set(module_dirs.keys())
    observed: Dict[str, Tuple[str, Set[str]]] = {}
    errors: List[str] = []

    for mod_name, build_file in sorted(module_dirs.items()):
        # Strip comments only (strings hold `:core-*` / `:ui-*` / `:feature-*` names)
        raw_no_comments = _strip_comments_only(build_file.read_text(encoding="utf-8"))
        rel_str = build_file.relative_to(repo_root).as_posix()
        deps: Set[str] = set()
        if test_only_modules:
            for dep_body in _extract_named_blocks(raw_no_comments, "dependencies"):
                for m in _GRADLE_PROJECT_DEP_RE.finditer(dep_body):
                    target = m.group(1)
                    if target in test_only_modules:
                        cfg_name = _find_enclosing_dependency_config(dep_body, m.start())
                        if cfg_name is None or not _TEST_ONLY_ALLOWED_CONFIG_RE.match(cfg_name):
                            shown = cfg_name or "<unknown>"
                            errors.append(
                                f"android_gradle: test-only module '{target}' referenced via non-test "
                                f"configuration '{shown}' in {rel_str} (use testImplementation)"
                            )
                    else:
                        deps.add(target)
        else:
            deps = set(_GRADLE_PROJECT_DEP_RE.findall(raw_no_comments))
        observed[rel_str] = (mod_name, deps)

    errors.extend(_check_observed_edges("android_gradle", section, discovered, observed))
    errors.extend(_check_dependency_analysis_policy(repo_root))
    errors.extend(_check_ignored_variant_dependencies(repo_root, module_dirs, _extract_ignored_variants(repo_root)))
    return errors


def _strip_comments_only(text: str) -> str:
    """Strip ``//`` and ``/* ... */`` comments while preserving string literals."""
    out: List[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if ch == '"':
            out.append(ch)
            i += 1
            while i < n:
                out.append(text[i])
                if text[i] == "\\" and i + 1 < n:
                    out.append(text[i + 1])
                    i += 2
                elif text[i] == '"':
                    i += 1
                    break
                else:
                    i += 1
            continue
        if ch == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        if ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (text[i] == "*" and text[i + 1] == "/"):
                if text[i] == "\n":
                    out.append("\n")
                i += 1
            i = min(n, i + 2)
            out.append(" ")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _collect_android_core_symbols(repo_root: Path) -> Tuple[Set[str], Dict[str, Set[str]]]:
    """Collect packages and declared top-level symbols under all non-``:app`` Android library modules."""
    core_packages: Set[str] = set()
    core_symbols_by_pkg: Dict[str, Set[str]] = defaultdict(set)
    module_dirs = _discover_android_gradle_modules(repo_root)

    for mod_name, build_file in sorted(module_dirs.items()):
        if mod_name == ":app":
            continue
        src_dir = build_file.parent / "src" / "main"
        if not src_dir.is_dir():
            continue
        for kt_file in src_dir.rglob("*.kt"):
            raw = kt_file.read_text(encoding="utf-8")
            m_pkg = _KOTLIN_PACKAGE_RE.search(raw)
            if not m_pkg:
                continue
            pkg = m_pkg.group(1)
            if not pkg.startswith("com.appevol.agentsterm"):
                continue
            suffix = pkg[len("com.appevol.agentsterm") :].lstrip(".")
            if not suffix:
                continue
            core_packages.add(suffix)
            cleaned = _strip_c_style_comments_and_strings(raw, nested_block_comments=False)
            for dm in _KOTLIN_TOP_DECL_RE.finditer(cleaned):
                core_symbols_by_pkg[suffix].add(dm.group(1))
    return core_packages, core_symbols_by_pkg


def _kotlin_group_for_rel_path(rel: Path) -> str:
    parts = rel.parts[:-1]
    if not parts:
        return "(root)"
    if parts[0] == "ui" and len(parts) >= 2:
        return f"ui/{parts[1]}"
    return parts[0]


def _resolve_android_app_target(
    dotted_suffix: str,
    app_pkg_groups: Dict[str, str],
    core_packages: Set[str],
    core_symbols_by_pkg: Dict[str, Set[str]],
) -> Optional[str]:
    """Map ``com.appevol.agentsterm.<dotted_suffix>`` to an ``:app`` layer name, or None for ``:core-*``."""
    parts = dotted_suffix.split(".")
    # Check longest matching package prefix in `:app` first, then `:core-*`.
    # If both exist (e.g. `terminal`), check whether the imported symbol belongs to `:core-*`.
    matched_app_pkg = ""
    matched_app_group: Optional[str] = None
    matched_core_pkg = ""

    for prefix_len in range(len(parts), 0, -1):
        candidate = ".".join(parts[:prefix_len])
        if not matched_app_pkg and candidate in app_pkg_groups:
            matched_app_pkg = candidate
            matched_app_group = app_pkg_groups[candidate]
        if not matched_core_pkg and candidate in core_packages:
            matched_core_pkg = candidate

    # Android-generated resource/build-config classes (in `:app` or any library namespace,
    # e.g. `com.appevol.agentsterm.R` or `com.appevol.agentsterm.core.ui.R`) are not Kotlin layers.
    if parts and (parts[-1] in ("R", "BuildConfig") or (len(parts) >= 2 and parts[-2] == "R")):
        return None

    # Symbol immediately following the matched package prefix (if any)
    if matched_core_pkg and len(matched_core_pkg) >= len(matched_app_pkg):
        if len(matched_core_pkg) > len(matched_app_pkg) or not matched_app_pkg:
            # Pure library module package (e.g. `data`, `trace`, `ui.markdown`)
            return None
        core_depth = len(matched_core_pkg.split("."))
        sym = parts[core_depth] if core_depth < len(parts) else ""
        # Shared package (e.g. `terminal`, `storage`, `debug`): if symbol is declared in library, ignore
        if sym and sym in core_symbols_by_pkg.get(matched_core_pkg, set()):
            return None

    if matched_app_group is not None:
        return matched_app_group
    if matched_core_pkg:
        return None
    # Android-generated resource/build-config classes live in the root namespace (`com.appevol.agentsterm.R`
    # and `com.appevol.agentsterm.BuildConfig`) and are available to every package in `:app`.
    if parts and parts[0] in ("R", "BuildConfig"):
        return None
    # Actual Kotlin entrypoints directly under `com.appevol.agentsterm` (e.g. `MainActivity`).
    return "(root)"


def check_android_app(repo_root: Path, section: Dict[str, Any]) -> List[str]:
    app_src_root = repo_root / "android" / "app" / "src" / "main" / "java" / "com" / "appevol" / "agentsterm"
    if not app_src_root.is_dir():
        return [f"android_app: missing directory {app_src_root}"]

    core_packages, core_symbols_by_pkg = _collect_android_core_symbols(repo_root)

    kt_files = sorted(app_src_root.rglob("*.kt"))
    # Build mapping of dotted package suffix -> layer group name
    app_pkg_groups: Dict[str, str] = {}
    discovered: Set[str] = set()
    for kt_file in kt_files:
        rel = kt_file.relative_to(app_src_root)
        grp = _kotlin_group_for_rel_path(rel)
        discovered.add(grp)
        pkg_parts = rel.parts[:-1]
        if pkg_parts:
            app_pkg_groups[".".join(pkg_parts)] = grp

    observed: Dict[str, Tuple[str, Set[str]]] = {}
    for kt_file in kt_files:
        rel = kt_file.relative_to(app_src_root)
        src_grp = _kotlin_group_for_rel_path(rel)
        raw = kt_file.read_text(encoding="utf-8")
        cleaned = _strip_c_style_comments_and_strings(raw, nested_block_comments=False)

        targets: Set[str] = set()
        for m in _KOTLIN_IMPORT_RE.finditer(cleaned):
            imp = m.group(1)
            if not imp.startswith(_KOTLIN_FQ_PREFIX):
                continue
            suffix = imp[len(_KOTLIN_FQ_PREFIX) :]
            tgt = _resolve_android_app_target(suffix, app_pkg_groups, core_packages, core_symbols_by_pkg)
            if tgt is not None:
                targets.add(tgt)

        # Also catch fully-qualified references outside `package` / `import` lines
        body_lines = [line for line in cleaned.splitlines() if not line.lstrip().startswith(("package ", "import "))]
        for m in _KOTLIN_FQ_RE.finditer("\n".join(body_lines)):
            tgt = _resolve_android_app_target(m.group(1), app_pkg_groups, core_packages, core_symbols_by_pkg)
            if tgt is not None:
                targets.add(tgt)

        rel_str = (Path("android/app/src/main/java/com/appevol/agentsterm") / rel).as_posix()
        observed[rel_str] = (src_grp, targets)

    return _check_observed_edges("android_app", section, discovered, observed)


def check_python_infra(repo_root: Path, section: Dict[str, Any]) -> List[str]:
    infra_root = repo_root / "infra"
    if not infra_root.is_dir():
        return [f"python_infra: missing directory {infra_root}"]

    discovered: Set[str] = set()
    observed: Dict[str, Tuple[str, Set[str]]] = {}

    for py_file in sorted(infra_root.rglob("*.py")):
        rel = py_file.relative_to(infra_root)
        if "tests" in rel.parts or "__pycache__" in rel.parts:
            continue
        src_grp = rel.parts[0] if len(rel.parts) > 1 else py_file.stem
        discovered.add(src_grp)
        tree = ast.parse(py_file.read_text(encoding="utf-8"), filename=str(py_file))
        targets: Set[str] = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.ImportFrom) and node.module:
                if node.module == "infra":
                    targets.add("__init__")
                elif node.module.startswith("infra."):
                    targets.add(node.module.split(".")[1])
            elif isinstance(node, ast.Import):
                for alias in node.names:
                    if alias.name == "infra":
                        targets.add("__init__")
                    elif alias.name.startswith("infra."):
                        targets.add(alias.name.split(".")[1])
        rel_str = (Path("infra") / rel).as_posix()
        observed[rel_str] = (src_grp, targets)

    return _check_observed_edges("python_infra", section, discovered, observed)


# ---------------------------------------------------------------------------
# Entrypoint
# ---------------------------------------------------------------------------


def check_repository(repo_root: Path, config_path: Path) -> List[str]:
    try:
        config = json.loads(config_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return [f"Failed to read dependency rules config {config_path}: {exc}"]

    if not isinstance(config, dict) or config.get("schema_version") != 1:
        return [f"{config_path}: expected object with schema_version == 1"]

    checkers = (
        ("rust_daemon", check_rust_daemon),
        ("android_gradle", check_android_gradle),
        ("android_app", check_android_app),
        ("python_infra", check_python_infra),
    )

    errors: List[str] = []
    for section_name, fn in checkers:
        section = config.get(section_name)
        if not isinstance(section, dict):
            errors.append(f"{config_path}: missing section '{section_name}'")
            continue
        schema_errors = _validate_section_schema(section_name, section)
        if schema_errors:
            errors.extend(schema_errors)
            continue
        errors.extend(fn(repo_root, section))
    return errors


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Enforce internal dependency rules across the repo.")
    parser.add_argument(
        "--root",
        type=Path,
        default=Path(__file__).resolve().parents[1],
        help="Repository root directory (default: repo root)",
    )
    parser.add_argument(
        "--config",
        type=Path,
        default=None,
        help="Path to dependency-rules.json (default: <root>/config/dependency-rules.json)",
    )
    return parser


def main(argv: Optional[Iterable[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    repo_root = args.root.resolve()
    config_path = args.config.resolve() if args.config else repo_root / DEFAULT_CONFIG_REL
    errors = check_repository(repo_root, config_path)
    if errors:
        print(f"Dependency rule check FAILED ({len(errors)} violation(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print("All dependency rules passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
