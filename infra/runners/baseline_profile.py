"""Merge, validate, and stage CI-generated ART Baseline & Startup Profiles."""

from __future__ import annotations

import re
import shutil
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Set, Tuple

BASELINE_PROFILE_FILENAME = "baseline-prof.txt"
STARTUP_PROFILE_FILENAME = "startup-prof.txt"

BENCHMARK_HARNESS_PREFIX = "Lcom/appevol/agentsterm/benchmark/"
EXPECTED_APP_ACTIVITY_DESCRIPTOR = "Lcom/appevol/agentsterm/MainActivity;"

# Canonical ART Human Readable Format (HRF) flag order: Hot, Startup, Post-startup.
_FLAG_ORDER: Tuple[str, ...] = ("H", "S", "P")
_RULE_PREFIX_RE = re.compile(r"^([HSP]*)(L.+)$")
# Matches flat root-package R8-obfuscated class descriptors such as `La0;`, `Ls12;`, `La03$a;`.
_OBFUSCATED_ROOT_CLASS_RE = re.compile(r"^[HSP]*L[a-z][a-z0-9]{0,2}(?:\$[a-z0-9]+)?;")

DEFAULT_MIN_BASELINE_RULES = 100
DEFAULT_MIN_STARTUP_RULES = 10


@dataclass(frozen=True)
class StagedBaselineProfiles:
    """Validated baseline/startup profiles staged into a clean AGP source directory."""

    output_dir: Path
    baseline_path: Path
    startup_path: Optional[Path]
    baseline_rule_count: int
    startup_rule_count: int


def _parse_hrf_rule(line: str) -> Optional[Tuple[Set[str], str]]:
    stripped = line.strip()
    if not stripped or stripped.startswith("#"):
        return None
    match = _RULE_PREFIX_RE.match(stripped)
    if not match:
        return None
    flags_str, descriptor = match.groups()
    return set(flags_str), descriptor


def merge_hrf_rules(paths: Sequence[Path], *, drop_benchmark_harness: bool = True) -> List[str]:
    """Merge HRF rules from one or more profile files, combining H/S/P flags per descriptor."""
    merged: Dict[str, Set[str]] = {}
    for path in sorted(paths):
        for raw_line in path.read_text(encoding="utf-8", errors="replace").splitlines():
            parsed = _parse_hrf_rule(raw_line)
            if parsed is None:
                continue
            flags, descriptor = parsed
            if drop_benchmark_harness and BENCHMARK_HARNESS_PREFIX in descriptor:
                continue
            existing = merged.get(descriptor)
            if existing is None:
                merged[descriptor] = set(flags)
            else:
                existing.update(flags)

    result: List[str] = []
    for descriptor in sorted(merged):
        flags = merged[descriptor]
        prefix = "".join(flag for flag in _FLAG_ORDER if flag in flags)
        result.append(f"{prefix}{descriptor}")
    return result


def validate_profile_rules(
    rules: Sequence[str],
    *,
    kind: str,
    min_rules: int,
) -> None:
    """Validate that generated HRF profile rules are non-empty, unobfuscated, and harness-free."""
    if len(rules) < min_rules:
        raise ValueError(
            f"Generated {kind} profile has only {len(rules)} rule(s); expected at least {min_rules}.",
        )

    has_main_activity = any(EXPECTED_APP_ACTIVITY_DESCRIPTOR in rule for rule in rules)
    if not has_main_activity:
        raise ValueError(
            f"Generated {kind} profile does not contain expected unobfuscated descriptor "
            f"{EXPECTED_APP_ACTIVITY_DESCRIPTOR!r}.",
        )

    harness_rules = [rule for rule in rules if BENCHMARK_HARNESS_PREFIX in rule]
    if harness_rules:
        raise ValueError(
            f"Generated {kind} profile unexpectedly contains {len(harness_rules)} benchmark-only "
            f"harness rule(s), e.g. {harness_rules[0]!r}.",
        )

    obfuscated_rules = [rule for rule in rules if _OBFUSCATED_ROOT_CLASS_RE.match(rule)]
    if obfuscated_rules:
        sample = ", ".join(obfuscated_rules[:5])
        raise ValueError(
            f"Generated {kind} profile appears R8-obfuscated ({len(obfuscated_rules)} root-package "
            f"minified class rule(s), e.g. {sample}). BaselineProfileGenerator must run against an "
            f"unminified build variant.",
        )


def find_generated_profile_files(search_dir: Path) -> Tuple[List[Path], List[Path]]:
    """Return sorted ``(baseline_files, startup_files)`` discovered under ``search_dir``."""
    if not search_dir.is_dir():
        return [], []
    baseline_files: List[Path] = []
    startup_files: List[Path] = []
    for path in sorted(search_dir.rglob("*.txt")):
        if not path.is_file() or path.stat().st_size == 0:
            continue
        if path.name == BASELINE_PROFILE_FILENAME or path.name.endswith(f"-{BASELINE_PROFILE_FILENAME}"):
            baseline_files.append(path)
        elif path.name == STARTUP_PROFILE_FILENAME or path.name.endswith(f"-{STARTUP_PROFILE_FILENAME}"):
            startup_files.append(path)
    return baseline_files, startup_files


def stage_baseline_profiles(
    search_dir: Path,
    output_dir: Path,
    *,
    require_startup: bool = True,
    min_baseline_rules: int = DEFAULT_MIN_BASELINE_RULES,
    min_startup_rules: int = DEFAULT_MIN_STARTUP_RULES,
) -> StagedBaselineProfiles:
    """Merge, validate, and write ``baseline-prof.txt`` (and ``startup-prof.txt``) into ``output_dir``.

    ``output_dir`` is wiped and populated with only ``baseline-prof.txt`` and optional
    ``startup-prof.txt`` so AGP's ``baselineProfiles`` source directory can consume it directly.
    """
    baseline_files, startup_files = find_generated_profile_files(search_dir)
    if not baseline_files:
        raise ValueError(f"No non-empty *-baseline-prof.txt files found under {search_dir}")

    # `BaselineProfileRule.collect(includeInStartupProfile = true)` emits only `*-startup-prof.txt`,
    # while AGP's `MergeArtProfileTask` excludes `startup-prof.txt` from `baseline.prof`. Fold the
    # startup rules into `baseline-prof.txt` so ART AOT-compiles cold startup as well, while keeping
    # `startup-prof.txt` scoped solely to cold startup for R8 DEX layout optimization.
    baseline_rules = merge_hrf_rules([*baseline_files, *startup_files])
    validate_profile_rules(baseline_rules, kind="baseline", min_rules=min_baseline_rules)

    startup_rules: Optional[List[str]] = None
    if startup_files:
        startup_rules = merge_hrf_rules(startup_files)
        validate_profile_rules(startup_rules, kind="startup", min_rules=min_startup_rules)
    elif require_startup:
        raise ValueError(f"No non-empty *-startup-prof.txt files found under {search_dir}")

    if output_dir.exists():
        shutil.rmtree(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)

    baseline_path = output_dir / BASELINE_PROFILE_FILENAME
    baseline_path.write_text("\n".join(baseline_rules) + "\n", encoding="utf-8")

    startup_path: Optional[Path] = None
    if startup_rules is not None:
        startup_path = output_dir / STARTUP_PROFILE_FILENAME
        startup_path.write_text("\n".join(startup_rules) + "\n", encoding="utf-8")

    return StagedBaselineProfiles(
        output_dir=output_dir,
        baseline_path=baseline_path,
        startup_path=startup_path,
        baseline_rule_count=len(baseline_rules),
        startup_rule_count=len(startup_rules) if startup_rules is not None else 0,
    )
