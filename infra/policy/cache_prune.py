"""Prune redundant and stale GitHub Actions CI caches safely.

Deterministic pruning rules (in evaluation order):
0. Never delete protected cache prefixes (``android-sysimg-*``, ``robolectric-*``,
   ``gradle-9.*``, ``gradle-generated-*``, ``gradle-kotlin-dsl-*``,
   ``static-checks-*``, ``allure3-*``, ``tla-tools-*``, ``cargo-*``), never
   delete ``ghostty-vt-built-all-*`` or non-seed ``gradle-modules-v1-*``, and
   never delete the newest ``ghostty-vt-*`` or ``gradle-modules-v1-*`` cache.
1. Always delete legacy orphaned ``gradle-dependencies-v1-*`` caches.
2. Delete legacy ``ghostty-vt-all-<os>-*`` caches once a
   ``ghostty-vt-built-all-<os>-*`` cache exists on ``refs/heads/main``.
3. Delete ``gradle-modules-v1-<os>-seed-<hash>`` once the exact primary key
   ``gradle-modules-v1-<os>-<hash>`` exists on ``refs/heads/main``.
4. For ``gradle-home-v1|<os>|<job>[<wf-hash>]-<sha>`` on ``refs/heads/main``:
   - Keep only the newest ``keep_gradle_home`` entries per ``(os, job, wf_hash)``
     by ``created_at``.
   - When an ``(os, job)`` has multiple ``wf_hash`` groups, delete entries from
     older ``wf_hash`` groups whose ``last_accessed_at`` is older than
     ``stale_hours``.
   On non-``main`` refs, delete only entries whose ``last_accessed_at`` is older
   than ``stale_hours``.
5. Delete ``gradle-transforms-v1-*`` entries whose ``last_accessed_at`` is older
   than ``stale_hours``.
6. For ``baseline-profile-v1-*`` on ``refs/heads/main``, keep only the newest
   ``keep_baseline_profiles`` entries by ``created_at``. On non-``main`` refs,
   delete only entries whose ``last_accessed_at`` is older than ``stale_hours``.
7. Delete ``gradle-groovy-dsl-v1-*`` and ``gradle-instrumented-jars-v1-*``
   entries whose ``last_accessed_at`` is older than ``stale_hours``.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import sys
from collections import defaultdict
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence, Set, Tuple

from infra.github import append_step_summary

MAIN_REF = "refs/heads/main"
DEFAULT_KEEP_GRADLE_HOME = 1
DEFAULT_KEEP_BASELINE_PROFILES = 2
DEFAULT_STALE_HOURS = 24.0
_EPOCH_UTC = datetime(1970, 1, 1, tzinfo=timezone.utc)
_MIB = 1024.0 * 1024.0

PROTECTED_PREFIXES: Tuple[str, ...] = (
    "android-sysimg-",
    "robolectric-",
    "gradle-9.",
    "gradle-generated-",
    "gradle-kotlin-dsl-",
    "static-checks-",
    "allure3-",
    "tla-tools-",
    "cargo-",
)

GHOSTTY_VT_ALL_RE = re.compile(r"^ghostty-vt-all-([^-]+)-(.+)$")
GHOSTTY_VT_BUILT_ALL_RE = re.compile(r"^ghostty-vt-built-all-([^-]+)-(.+)$")
GRADLE_MODULES_SEED_RE = re.compile(r"^gradle-modules-v1-([^-]+)-seed-(.+)$")
GRADLE_MODULES_PRIMARY_RE = re.compile(r"^gradle-modules-v1-([^-]+)-(?!seed-)(.+)$")
GRADLE_HOME_RE = re.compile(r"^gradle-home-v1\|([^|]+)\|([^|\[\]]+)(?:\[([^\]]+)\])?-([0-9a-fA-F]+)$")
_NOT_FOUND_RE = re.compile(r"\b(?:HTTP\s+404|Not\s+Found)\b", re.IGNORECASE)

CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
DeleteCacheFn = Callable[[str, int], bool]


@dataclass(frozen=True)
class CacheRecord:
    """Normalized metadata for a single GitHub Actions cache entry."""

    cache_id: int
    key: str
    ref: str
    size_in_bytes: int
    created_at: Optional[datetime]
    last_accessed_at: Optional[datetime]

    @property
    def effective_access_time(self) -> Optional[datetime]:
        return self.last_accessed_at or self.created_at


@dataclass(frozen=True)
class CacheDecision:
    """Classification of a cache entry with its reporting category and policy reason."""

    cache: CacheRecord
    category: str
    reason: str


@dataclass(frozen=True)
class CachePrunePlan:
    """Partition of repository caches into kept and deletable entries."""

    kept: List[CacheDecision] = field(default_factory=list)
    to_delete: List[CacheDecision] = field(default_factory=list)

    @property
    def total_before(self) -> int:
        return len(self.kept) + len(self.to_delete)

    @property
    def bytes_before(self) -> int:
        return sum(d.cache.size_in_bytes for d in self.kept) + sum(d.cache.size_in_bytes for d in self.to_delete)

    @property
    def bytes_to_free(self) -> int:
        return sum(d.cache.size_in_bytes for d in self.to_delete)


@dataclass(frozen=True)
class CachePruneResult:
    """Outcome after executing (or dry-running) a CachePrunePlan."""

    deleted: List[CacheDecision] = field(default_factory=list)
    skipped_missing: List[CacheDecision] = field(default_factory=list)
    failed: List[Tuple[CacheDecision, str]] = field(default_factory=list)

    @property
    def bytes_freed(self) -> int:
        return sum(d.cache.size_in_bytes for d in self.deleted)


def format_mib(num_bytes: int) -> str:
    """Format a byte count in MiB with one decimal place."""
    return f"{num_bytes / _MIB:.1f} MiB"


def _parse_github_timestamp(raw: Any) -> Optional[datetime]:
    """Parse a GitHub ISO-8601 UTC timestamp into a timezone-aware UTC datetime."""
    if not raw or not isinstance(raw, str):
        return None
    text = raw.strip()
    if not text:
        return None
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return None
    if parsed.tzinfo is None:
        return parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc)


def parse_cache_record(payload: Dict[str, Any]) -> CacheRecord:
    """Convert a GitHub REST API Actions cache JSON object into a CacheRecord."""
    raw_id = payload.get("id")
    raw_size = payload.get("size_in_bytes")
    return CacheRecord(
        cache_id=raw_id if isinstance(raw_id, int) else 0,
        key=str(payload.get("key") or "").strip(),
        ref=str(payload.get("ref") or "").strip(),
        size_in_bytes=raw_size if isinstance(raw_size, int) and raw_size > 0 else 0,
        created_at=_parse_github_timestamp(payload.get("created_at")),
        last_accessed_at=_parse_github_timestamp(payload.get("last_accessed_at")),
    )


def _is_stale(cache: CacheRecord, now: datetime, stale_delta: timedelta) -> bool:
    timestamp = cache.effective_access_time
    if timestamp is None:
        return False
    return (now - timestamp) >= stale_delta


def _format_age_hours(cache: CacheRecord, now: datetime) -> str:
    timestamp = cache.effective_access_time
    if timestamp is None:
        return "unknown"
    return f"{(now - timestamp).total_seconds() / 3600.0:.1f}h"


def _created_sort_key(cache: CacheRecord) -> Tuple[datetime, int]:
    return (cache.created_at or _EPOCH_UTC, cache.cache_id)


def _protected_newest_ids(caches: Sequence[CacheRecord]) -> Set[int]:
    """Return cache IDs of the newest ``ghostty-vt-*`` and ``gradle-modules-v1-*`` entries."""
    protected: Set[int] = set()
    main_caches = [c for c in caches if c.ref == MAIN_REF]
    candidates = main_caches if main_caches else list(caches)

    ghostty = [c for c in candidates if c.key.startswith("ghostty-vt-")]
    if ghostty:
        newest_ghostty = max(
            ghostty,
            key=lambda c: (
                c.created_at or _EPOCH_UTC,
                1 if GHOSTTY_VT_BUILT_ALL_RE.match(c.key) else 0,
                c.cache_id,
            ),
        )
        protected.add(newest_ghostty.cache_id)

    modules = [c for c in candidates if c.key.startswith("gradle-modules-v1-")]
    if modules:
        newest_module = max(
            modules,
            key=lambda c: (
                c.created_at or _EPOCH_UTC,
                1 if GRADLE_MODULES_PRIMARY_RE.match(c.key) else 0,
                c.cache_id,
            ),
        )
        protected.add(newest_module.cache_id)

    return protected


def _classify_gradle_home_main(
    entries: Sequence[Tuple[CacheRecord, str, str, str]],
    *,
    now: datetime,
    keep_gradle_home: int,
    stale_delta: timedelta,
    stale_hours: float,
) -> Tuple[List[CacheDecision], List[CacheDecision]]:
    """Plan deletions for ``refs/heads/main`` ``gradle-home-v1`` caches."""
    kept: List[CacheDecision] = []
    to_delete: List[CacheDecision] = []

    by_group: Dict[Tuple[str, str, str], List[CacheRecord]] = defaultdict(list)
    by_job: Dict[Tuple[str, str], Dict[str, List[CacheRecord]]] = defaultdict(lambda: defaultdict(list))
    for cache, os_name, job, wf_hash in entries:
        by_group[(os_name, job, wf_hash)].append(cache)
        by_job[(os_name, job)][wf_hash].append(cache)

    # Identify active (newest) wf_hash per (os, job) when multiple wf_hash groups exist.
    older_wf_hashes: Set[Tuple[str, str, str]] = set()
    for (os_name, job), hash_groups in by_job.items():
        if len(hash_groups) <= 1:
            continue
        newest_wf_hash = max(
            hash_groups,
            key=lambda h: (
                max(_created_sort_key(c) for c in hash_groups[h]),
                h,
            ),
        )
        for wf_hash in hash_groups:
            if wf_hash != newest_wf_hash:
                older_wf_hashes.add((os_name, job, wf_hash))

    for (os_name, job, wf_hash), group in by_group.items():
        ranked = sorted(group, key=_created_sort_key, reverse=True)
        for idx, cache in enumerate(ranked):
            if idx >= keep_gradle_home:
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-home-v1",
                        reason=(
                            f"superseded in ({os_name}, {job}, {wf_hash or 'none'}), keeping newest {keep_gradle_home}"
                        ),
                    )
                )
            elif (os_name, job, wf_hash) in older_wf_hashes and _is_stale(cache, now, stale_delta):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-home-v1",
                        reason=(
                            f"older wf_hash group ({wf_hash or 'none'}) for ({os_name}, {job}) "
                            f"unaccessed for {_format_age_hours(cache, now)} (>= {stale_hours:g}h)"
                        ),
                    )
                )
            else:
                kept.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-home-v1",
                        reason=f"within newest {keep_gradle_home} for ({os_name}, {job}, {wf_hash or 'none'})",
                    )
                )

    return kept, to_delete


def plan_cache_pruning(
    caches: Sequence[CacheRecord],
    *,
    now: datetime,
    keep_gradle_home: int = DEFAULT_KEEP_GRADLE_HOME,
    keep_baseline_profiles: int = DEFAULT_KEEP_BASELINE_PROFILES,
    stale_hours: float = DEFAULT_STALE_HOURS,
) -> CachePrunePlan:
    """Classify each repository cache as kept or deletable under the pruning policy."""
    if keep_gradle_home < 1:
        raise ValueError(f"keep_gradle_home must be >= 1, got {keep_gradle_home}")
    if keep_baseline_profiles < 1:
        raise ValueError(f"keep_baseline_profiles must be >= 1, got {keep_baseline_profiles}")
    if not math.isfinite(stale_hours) or stale_hours < 0:
        raise ValueError(f"stale_hours must be finite and >= 0, got {stale_hours}")

    utc_now = now.replace(tzinfo=timezone.utc) if now.tzinfo is None else now.astimezone(timezone.utc)
    stale_delta = timedelta(hours=stale_hours)
    newest_protected_ids = _protected_newest_ids(caches)

    built_ghostty_oses: Set[str] = set()
    primary_module_keys: Set[str] = set()
    for cache in caches:
        if cache.ref != MAIN_REF:
            continue
        ghostty_built = GHOSTTY_VT_BUILT_ALL_RE.match(cache.key)
        if ghostty_built:
            built_ghostty_oses.add(ghostty_built.group(1))
        if GRADLE_MODULES_PRIMARY_RE.match(cache.key):
            primary_module_keys.add(cache.key)

    kept: List[CacheDecision] = []
    to_delete: List[CacheDecision] = []
    gradle_home_main: List[Tuple[CacheRecord, str, str, str]] = []
    baseline_profiles_main: List[CacheRecord] = []

    for cache in caches:
        key = cache.key
        is_main = cache.ref == MAIN_REF

        if key.startswith(PROTECTED_PREFIXES):
            kept.append(CacheDecision(cache=cache, category="protected", reason="protected cache prefix"))
            continue

        if cache.cache_id in newest_protected_ids:
            kept.append(CacheDecision(cache=cache, category="protected", reason="newest cache in protected family"))
            continue

        # Rule 1: Legacy orphaned gradle-dependencies-v1-* caches.
        if key.startswith("gradle-dependencies-v1-"):
            to_delete.append(
                CacheDecision(
                    cache=cache,
                    category="gradle-dependencies-v1",
                    reason="legacy orphaned gradle-dependencies-v1 cache",
                )
            )
            continue

        # Rule 2: Legacy ghostty-vt-all-* superseded by ghostty-vt-built-all-*.
        ghostty_all = GHOSTTY_VT_ALL_RE.match(key)
        if ghostty_all:
            os_name = ghostty_all.group(1)
            if os_name in built_ghostty_oses and (is_main or _is_stale(cache, utc_now, stale_delta)):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="ghostty-vt-all",
                        reason=f"superseded by ghostty-vt-built-all-{os_name}-*",
                    )
                )
            else:
                kept.append(
                    CacheDecision(
                        cache=cache,
                        category="ghostty-vt-all",
                        reason="no superseding ghostty-vt-built-all cache on main",
                    )
                )
            continue

        # Rule 3: gradle-modules-v1-<os>-seed-<hash> superseded by exact primary key.
        module_seed = GRADLE_MODULES_SEED_RE.match(key)
        if module_seed:
            os_name, digest = module_seed.group(1), module_seed.group(2)
            primary_key = f"gradle-modules-v1-{os_name}-{digest}"
            if primary_key in primary_module_keys and (is_main or _is_stale(cache, utc_now, stale_delta)):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-modules-seed",
                        reason=f"exact primary key {primary_key} exists on main",
                    )
                )
            else:
                kept.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-modules-seed",
                        reason=f"waiting for exact primary key {primary_key} on main",
                    )
                )
            continue

        # Rule 4: gradle-home-v1|<os>|<job>[<wf-hash>]-<sha>
        gradle_home = GRADLE_HOME_RE.match(key)
        if gradle_home:
            os_name, job, wf_hash, _sha = gradle_home.groups()
            if is_main:
                gradle_home_main.append((cache, os_name, job, wf_hash or ""))
            elif _is_stale(cache, utc_now, stale_delta):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-home-v1",
                        reason=(
                            f"non-main ref {cache.ref} unaccessed for "
                            f"{_format_age_hours(cache, utc_now)} (>= {stale_hours:g}h)"
                        ),
                    )
                )
            else:
                kept.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-home-v1",
                        reason=f"active non-main {cache.ref}",
                    )
                )
            continue

        # Rule 5: gradle-transforms-v1-* older than stale_hours.
        if key.startswith("gradle-transforms-v1-"):
            if _is_stale(cache, utc_now, stale_delta):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="gradle-transforms-v1",
                        reason=f"unaccessed for {_format_age_hours(cache, utc_now)} (>= {stale_hours:g}h)",
                    )
                )
            else:
                kept.append(CacheDecision(cache=cache, category="gradle-transforms-v1", reason="recently accessed"))
            continue

        # Rule 6: baseline-profile-v1-* keep newest N on main.
        if key.startswith("baseline-profile-v1-"):
            if is_main:
                baseline_profiles_main.append(cache)
            elif _is_stale(cache, utc_now, stale_delta):
                to_delete.append(
                    CacheDecision(
                        cache=cache,
                        category="baseline-profile-v1",
                        reason=(
                            f"non-main ref {cache.ref} unaccessed for "
                            f"{_format_age_hours(cache, utc_now)} (>= {stale_hours:g}h)"
                        ),
                    )
                )
            else:
                kept.append(
                    CacheDecision(cache=cache, category="baseline-profile-v1", reason=f"active non-main {cache.ref}")
                )
            continue

        # Rule 7: gradle-groovy-dsl-v1-* and gradle-instrumented-jars-v1-* older than stale_hours.
        for prefix, category in (
            ("gradle-groovy-dsl-v1-", "gradle-groovy-dsl-v1"),
            ("gradle-instrumented-jars-v1-", "gradle-instrumented-jars-v1"),
        ):
            if key.startswith(prefix):
                if _is_stale(cache, utc_now, stale_delta):
                    to_delete.append(
                        CacheDecision(
                            cache=cache,
                            category=category,
                            reason=f"unaccessed for {_format_age_hours(cache, utc_now)} (>= {stale_hours:g}h)",
                        )
                    )
                else:
                    kept.append(CacheDecision(cache=cache, category=category, reason="recently accessed"))
                break
        else:
            kept.append(CacheDecision(cache=cache, category="other", reason="unmanaged cache key"))

    gh_kept, gh_delete = _classify_gradle_home_main(
        gradle_home_main,
        now=utc_now,
        keep_gradle_home=keep_gradle_home,
        stale_delta=stale_delta,
        stale_hours=stale_hours,
    )
    kept.extend(gh_kept)
    to_delete.extend(gh_delete)

    ranked_profiles = sorted(baseline_profiles_main, key=_created_sort_key, reverse=True)
    for idx, cache in enumerate(ranked_profiles):
        if idx >= keep_baseline_profiles:
            to_delete.append(
                CacheDecision(
                    cache=cache,
                    category="baseline-profile-v1",
                    reason=f"superseded baseline profile, keeping newest {keep_baseline_profiles}",
                )
            )
        else:
            kept.append(
                CacheDecision(
                    cache=cache,
                    category="baseline-profile-v1",
                    reason=f"within newest {keep_baseline_profiles} baseline profiles",
                )
            )

    to_delete.sort(key=lambda d: (d.category, d.cache.effective_access_time or _EPOCH_UTC, d.cache.cache_id))
    return CachePrunePlan(kept=kept, to_delete=to_delete)


def _default_run_command(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def fetch_caches(repo: str, *, run_cmd: CommandRunner = _default_run_command) -> List[CacheRecord]:
    """Fetch all Actions caches for ``owner/repo`` using ``gh api --paginate --slurp``."""
    proc = run_cmd(["gh", "api", "--paginate", "--slurp", f"repos/{repo}/actions/caches?per_page=100"])
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"Failed to list Actions caches for {repo}: {detail}")
    try:
        raw = json.loads(proc.stdout or "[]")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from Actions caches API: {exc}") from exc

    items: List[Dict[str, Any]] = []
    if isinstance(raw, list):
        for page in raw:
            if isinstance(page, dict):
                page_caches = page.get("actions_caches")
                if isinstance(page_caches, list):
                    items.extend(entry for entry in page_caches if isinstance(entry, dict))
                elif "id" in page and "key" in page:
                    items.append(page)
    elif isinstance(raw, dict):
        page_caches = raw.get("actions_caches")
        if isinstance(page_caches, list):
            items.extend(entry for entry in page_caches if isinstance(entry, dict))

    return [parse_cache_record(item) for item in items]


def delete_cache_via_gh(
    repo: str,
    cache_id: int,
    *,
    run_cmd: CommandRunner = _default_run_command,
) -> bool:
    """Delete a single Actions cache by ID via ``gh api``.

    Returns ``True`` when deleted, ``False`` on HTTP 404 (race with LRU eviction).
    Raises ``RuntimeError`` on any other error.
    """
    proc = run_cmd(["gh", "api", "--method", "DELETE", f"repos/{repo}/actions/caches/{cache_id}"])
    if proc.returncode == 0:
        return True
    combined = f"{proc.stderr or ''}\n{proc.stdout or ''}".strip()
    if _NOT_FOUND_RE.search(combined):
        return False
    raise RuntimeError(combined or f"gh api DELETE exited with code {proc.returncode}")


def execute_cache_pruning(
    plan: CachePrunePlan,
    *,
    repo: str,
    delete_fn: DeleteCacheFn = delete_cache_via_gh,
    dry_run: bool = False,
) -> CachePruneResult:
    """Execute cache deletions planned by :func:`plan_cache_pruning`."""
    deleted: List[CacheDecision] = []
    skipped_missing: List[CacheDecision] = []
    failed: List[Tuple[CacheDecision, str]] = []

    for decision in plan.to_delete:
        cache = decision.cache
        size_label = format_mib(cache.size_in_bytes)
        if dry_run:
            print(
                f"[dry-run] Would delete [{decision.category}] id={cache.cache_id} "
                f"{cache.key} ({size_label}) — {decision.reason}"
            )
            continue
        print(f"Deleting [{decision.category}] id={cache.cache_id} {cache.key} ({size_label}) — {decision.reason}")
        try:
            was_deleted = delete_fn(repo, cache.cache_id)
        except RuntimeError as exc:
            msg = str(exc)
            print(f"ERROR deleting cache id={cache.cache_id} ({cache.key}): {msg}", file=sys.stderr)
            failed.append((decision, msg))
        else:
            if was_deleted:
                deleted.append(decision)
            else:
                print(f"Already evicted (HTTP 404): id={cache.cache_id} {cache.key}")
                skipped_missing.append(decision)

    return CachePruneResult(deleted=deleted, skipped_missing=skipped_missing, failed=failed)


def _category_totals(decisions: Sequence[CacheDecision]) -> List[Tuple[str, int, int]]:
    counts: Dict[str, int] = defaultdict(int)
    sizes: Dict[str, int] = defaultdict(int)
    for decision in decisions:
        counts[decision.category] += 1
        sizes[decision.category] += decision.cache.size_in_bytes
    return [(cat, counts[cat], sizes[cat]) for cat in sorted(counts)]


def build_summary_markdown(
    plan: CachePrunePlan,
    result: CachePruneResult,
    *,
    dry_run: bool,
    keep_gradle_home: int,
    keep_baseline_profiles: int,
    stale_hours: float,
) -> str:
    """Render a compact Markdown summary suitable for ``$GITHUB_STEP_SUMMARY``."""
    mode = "Dry run" if dry_run else "Applied"
    target_decisions = plan.to_delete if dry_run else result.deleted
    remaining_count = len(plan.kept) + len(result.failed) if not dry_run else plan.total_before
    remaining_bytes = (
        plan.bytes_before - result.bytes_freed - sum(d.cache.size_in_bytes for d in result.skipped_missing)
        if not dry_run
        else plan.bytes_before
    )
    action_label = "eligible for deletion" if dry_run else "deleted"
    size_label = "to free" if dry_run else "freed"

    lines = [
        f"### CI Cache Cleanup ({mode})",
        f"- **Policy:** `keep-gradle-home={keep_gradle_home}`, "
        f"`keep-baseline-profiles={keep_baseline_profiles}`, `stale-hours={stale_hours:g}`",
        f"- **Total before:** {plan.total_before} entries ({format_mib(plan.bytes_before)})",
        f"- **Entries {action_label}:** {len(target_decisions)} "
        f"({format_mib(sum(d.cache.size_in_bytes for d in target_decisions))} {size_label})",
    ]
    if not dry_run and result.skipped_missing:
        lines.append(f"- **Skipped (already evicted / HTTP 404):** {len(result.skipped_missing)}")
    if result.failed:
        lines.append(f"- **Failed deletions:** {len(result.failed)}")
    lines.append(f"- **Total remaining:** {remaining_count} entries ({format_mib(remaining_bytes)})")

    breakdown = _category_totals(target_decisions)
    if breakdown:
        lines.append("")
        lines.append("| Category | Entries | MiB |")
        lines.append("| --- | ---: | ---: |")
        for category, count, size in breakdown:
            lines.append(f"| `{category}` | {count} | {format_mib(size)} |")

    if result.failed:
        lines.append("")
        lines.append("#### Failed Deletions")
        for decision, err in result.failed:
            lines.append(f"- `id={decision.cache.cache_id}` `{decision.cache.key}`: {err}")

    return "\n".join(lines) + "\n"


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="python3 -m infra prune-ci-caches",
        description="Prune redundant and stale GitHub Actions CI caches safely.",
    )
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY") or os.environ.get("GH_REPO") or "",
        help="GitHub repository in owner/name format (defaults to $GITHUB_REPOSITORY).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Preview caches that would be deleted without deleting them.",
    )
    parser.add_argument(
        "--keep-gradle-home",
        type=int,
        default=DEFAULT_KEEP_GRADLE_HOME,
        help=(
            "Newest gradle-home-v1 entries to keep per (os, job, wf_hash) on main "
            f"(default: {DEFAULT_KEEP_GRADLE_HOME})."
        ),
    )
    parser.add_argument(
        "--keep-baseline-profiles",
        type=int,
        default=DEFAULT_KEEP_BASELINE_PROFILES,
        help=f"Newest baseline-profile-v1 entries to keep on main (default: {DEFAULT_KEEP_BASELINE_PROFILES}).",
    )
    parser.add_argument(
        "--stale-hours",
        type=float,
        default=DEFAULT_STALE_HOURS,
        help=f"Hours without access before stale/older-hash caches are pruned (default: {DEFAULT_STALE_HOURS:g}).",
    )
    parser.add_argument(
        "--summary-file",
        default=os.environ.get("GITHUB_STEP_SUMMARY", ""),
        help="Optional Markdown summary output file (defaults to $GITHUB_STEP_SUMMARY).",
    )
    return parser


def main(
    argv: Optional[Sequence[str]] = None,
    *,
    now: Optional[datetime] = None,
    run_cmd: CommandRunner = _default_run_command,
) -> int:
    parser = build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)

    repo = args.repo.strip()
    if not repo:
        print("ERROR: --repo or GITHUB_REPOSITORY is required.", file=sys.stderr)
        return 2
    if args.keep_gradle_home < 1:
        print("ERROR: --keep-gradle-home must be >= 1.", file=sys.stderr)
        return 2
    if args.keep_baseline_profiles < 1:
        print("ERROR: --keep-baseline-profiles must be >= 1.", file=sys.stderr)
        return 2
    if not math.isfinite(args.stale_hours) or args.stale_hours < 0:
        print("ERROR: --stale-hours must be finite and >= 0.", file=sys.stderr)
        return 2

    current_time = now or datetime.now(timezone.utc)
    try:
        caches = fetch_caches(repo, run_cmd=run_cmd)
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    plan = plan_cache_pruning(
        caches,
        now=current_time,
        keep_gradle_home=args.keep_gradle_home,
        keep_baseline_profiles=args.keep_baseline_profiles,
        stale_hours=args.stale_hours,
    )

    def _delete(target_repo: str, cache_id: int) -> bool:
        return delete_cache_via_gh(target_repo, cache_id, run_cmd=run_cmd)

    result = execute_cache_pruning(plan, repo=repo, delete_fn=_delete, dry_run=args.dry_run)

    target_decisions = plan.to_delete if args.dry_run else result.deleted
    breakdown = _category_totals(target_decisions)
    print(f"Total before: {plan.total_before} entries ({format_mib(plan.bytes_before)})")
    for category, count, size in breakdown:
        verb = "would delete" if args.dry_run else "deleted"
        print(f"  {category}: {verb} {count} ({format_mib(size)})")

    if args.dry_run:
        print(
            f"Dry run complete: {len(plan.to_delete)} eligible ({format_mib(plan.bytes_to_free)}), "
            f"{plan.total_before} remaining ({format_mib(plan.bytes_before)})."
        )
    else:
        remaining_count = len(plan.kept) + len(result.failed)
        remaining_bytes = (
            plan.bytes_before - result.bytes_freed - sum(d.cache.size_in_bytes for d in result.skipped_missing)
        )
        print(
            f"Cleanup complete: deleted {len(result.deleted)} ({format_mib(result.bytes_freed)} freed), "
            f"skipped_404={len(result.skipped_missing)}, failed={len(result.failed)}, "
            f"remaining={remaining_count} ({format_mib(remaining_bytes)})."
        )

    if args.summary_file:
        summary_md = build_summary_markdown(
            plan,
            result,
            dry_run=args.dry_run,
            keep_gradle_home=args.keep_gradle_home,
            keep_baseline_profiles=args.keep_baseline_profiles,
            stale_hours=args.stale_hours,
        )
        append_step_summary(summary_md, Path(args.summary_file))

    return 1 if result.failed else 0
