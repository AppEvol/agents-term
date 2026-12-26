"""Prune old CI GitHub Releases while preserving major releases and active links.

Keeps:
- Major/minor milestone releases (e.g., ``v0.3``, ``v0.4``, ``0.3``, ``v1.0``, ``v1.0.0``)
- The rolling ``latest`` alias release (reused by PR CI daemon binary caching)
- The rolling ``official`` alias release (the official app's update channel)
- The release tag pinned by ``official/official-release-tag.txt`` (protects rolled-back targets)
- Any release currently active on any Google Play track (internal/closed/open/production),
  matched by release tag or ``versionCode`` (and all official releases if the Play query fails)
- The newest official release build of each ``<major>.<minor>`` series (a release
  that carries ``AgentsTerm-release.apk``)
- All other official release builds within the official retention window (default: 30 days)
- The current GitHub Latest release (keeps ``/releases/latest`` redirects valid)
- Prebuilt native library releases (``libghostty-vt-*``), which source builds pin by checksum
- Draft releases (never auto-deleted)
- Non-official releases published within the configured retention window (default: 48 hours)

Everything else is deleted along with its git tag (unless ``--keep-tags`` is set).
"""

from __future__ import annotations

import argparse
import json
import math
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

from infra.release.play_upload import (
    DEFAULT_PACKAGE_NAME as DEFAULT_PLAY_PACKAGE_NAME,
)
from infra.release.play_upload import (
    DEFAULT_SERVICE_ACCOUNT_ENV as DEFAULT_PLAY_SERVICE_ACCOUNT_ENV,
)
from infra.release.play_upload import (
    ActivePlayRelease,
    extract_protected_play_refs,
    list_active_play_releases,
    parse_service_account_json,
)

DEFAULT_RETENTION_HOURS = 48.0
DEFAULT_OFFICIAL_RETENTION_DAYS = 30.0
OFFICIAL_RETENTION_DAYS_ENV = "OFFICIAL_RETENTION_DAYS"
ROLLING_LATEST_TAG = "latest"
ROLLING_OFFICIAL_TAG = "official"
OFFICIAL_APK_ASSET_NAME = "AgentsTerm-release.apk"
OFFICIAL_TAG_ASSET_NAME = "official-release-tag.txt"
PREBUILT_LIBRARY_TAG_PREFIX = "libghostty-vt-"
VERSIONED_RELEASE_TAG_RE = re.compile(r"^v(\d+)\.(\d+)\.(\d+)-[0-9a-f]+$")
MAJOR_RELEASE_TAG_RE = re.compile(r"^v?\d+\.\d+(?:\.0)?$")


@dataclass(frozen=True)
class ReleaseRecord:
    """Normalized metadata for a single GitHub Release."""

    release_id: int
    tag_name: str
    name: str
    draft: bool
    prerelease: bool
    published_at: Optional[datetime]
    created_at: Optional[datetime]
    asset_count: int
    total_asset_bytes: int
    has_official_apk: bool = False

    @property
    def effective_timestamp(self) -> Optional[datetime]:
        return self.published_at or self.created_at


@dataclass(frozen=True)
class CleanupDecision:
    """Classification of a single release with the policy reason."""

    release: ReleaseRecord
    reason: str


@dataclass(frozen=True)
class CleanupPlan:
    """Partition of repository releases into kept and deletable entries."""

    kept: List[CleanupDecision] = field(default_factory=list)
    to_delete: List[CleanupDecision] = field(default_factory=list)

    @property
    def assets_to_delete(self) -> int:
        return sum(d.release.asset_count for d in self.to_delete)

    @property
    def bytes_to_reclaim(self) -> int:
        return sum(d.release.total_asset_bytes for d in self.to_delete)


@dataclass(frozen=True)
class CleanupResult:
    """Outcome after executing (or dry-running) a CleanupPlan."""

    deleted: List[ReleaseRecord] = field(default_factory=list)
    failed: List[Tuple[ReleaseRecord, str]] = field(default_factory=list)

    @property
    def assets_deleted(self) -> int:
        return sum(r.asset_count for r in self.deleted)

    @property
    def bytes_reclaimed(self) -> int:
        return sum(r.total_asset_bytes for r in self.deleted)


CommandRunner = Callable[[Sequence[str]], subprocess.CompletedProcess]
DeleteFn = Callable[[str, str, bool], None]
PlayReleaseFetcher = Callable[[str, str], Sequence[ActivePlayRelease]]


def is_major_release_tag(tag_name: str) -> bool:
    """Return True for milestone tags like ``v0.3``, ``0.4``, ``v1.0``, or ``v0.3.0``."""
    return bool(MAJOR_RELEASE_TAG_RE.match(tag_name.strip()))


def parse_github_timestamp(raw: Optional[str]) -> Optional[datetime]:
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


def parse_release_record(payload: Dict[str, Any]) -> ReleaseRecord:
    """Convert a GitHub REST API release JSON object into a ReleaseRecord."""
    assets_raw = payload.get("assets")
    assets = assets_raw if isinstance(assets_raw, list) else []
    total_bytes = 0
    has_official_apk = False
    for asset in assets:
        if isinstance(asset, dict):
            has_official_apk = has_official_apk or asset.get("name") == OFFICIAL_APK_ASSET_NAME
            size = asset.get("size")
            if isinstance(size, int) and size > 0:
                total_bytes += size
    release_id = payload.get("id")
    return ReleaseRecord(
        release_id=release_id if isinstance(release_id, int) else 0,
        tag_name=str(payload.get("tag_name") or "").strip(),
        name=str(payload.get("name") or "").strip(),
        draft=bool(payload.get("draft", False)),
        prerelease=bool(payload.get("prerelease", False)),
        published_at=parse_github_timestamp(payload.get("published_at")),
        created_at=parse_github_timestamp(payload.get("created_at")),
        asset_count=len(assets),
        total_asset_bytes=total_bytes,
        has_official_apk=has_official_apk,
    )


def newest_official_release_tags(releases: Sequence[ReleaseRecord]) -> set[str]:
    """Return the tag of the newest official release build of each ``<major>.<minor>`` series."""
    newest: Dict[Tuple[int, int], Tuple[int, str]] = {}
    for release in releases:
        match = VERSIONED_RELEASE_TAG_RE.match(release.tag_name)
        if not release.has_official_apk or release.draft or match is None:
            continue
        series = (int(match.group(1)), int(match.group(2)))
        run_number = int(match.group(3))
        if series not in newest or run_number > newest[series][0]:
            newest[series] = (run_number, release.tag_name)
    return {tag for _, tag in newest.values()}


def format_bytes(num_bytes: int) -> str:
    """Format a byte count in human-readable binary units."""
    if num_bytes < 1024:
        return f"{num_bytes} B"
    value = float(num_bytes)
    for unit in ("KiB", "MiB", "GiB", "TiB"):
        value /= 1024.0
        if value < 1024.0 or unit == "TiB":
            return f"{value:.1f} {unit}"
    return f"{num_bytes} B"


def _format_hours(hours: float) -> str:
    if hours == int(hours):
        return f"{int(hours)}h"
    return f"{hours:.1f}h"


def _format_days(days: float) -> str:
    if days == int(days):
        return f"{int(days)}d"
    return f"{days:.1f}d"


def plan_release_cleanup(
    releases: Sequence[ReleaseRecord],
    *,
    now: datetime,
    retention_hours: float = DEFAULT_RETENTION_HOURS,
    official_retention_days: float = DEFAULT_OFFICIAL_RETENTION_DAYS,
    latest_release_id: Optional[int] = None,
    latest_release_tag: Optional[str] = None,
    official_release_tag: Optional[str] = None,
    protected_play_tags: Optional[Sequence[str]] = None,
    protected_play_version_codes: Optional[Sequence[int]] = None,
    protect_all_official_releases: bool = False,
) -> CleanupPlan:
    """Classify each release as ``keep`` or ``delete`` according to retention policy."""
    if not math.isfinite(retention_hours) or retention_hours < 0:
        raise ValueError(f"retention_hours must be finite and >= 0, got {retention_hours}")
    if not math.isfinite(official_retention_days) or official_retention_days < 0:
        raise ValueError(f"official_retention_days must be finite and >= 0, got {official_retention_days}")
    utc_now = now.replace(tzinfo=timezone.utc) if now.tzinfo is None else now.astimezone(timezone.utc)
    retention_delta = timedelta(hours=retention_hours)
    official_retention_delta = timedelta(days=official_retention_days)
    normalized_latest_tag = (latest_release_tag or "").strip()
    normalized_official_tag = (official_release_tag or "").strip()
    normalized_play_tags = frozenset(tag.strip() for tag in (protected_play_tags or ()) if tag and tag.strip())
    normalized_play_vcs = frozenset(int(vc) for vc in (protected_play_version_codes or ()))

    official_tags = newest_official_release_tags(releases)

    kept: List[CleanupDecision] = []
    to_delete: List[CleanupDecision] = []

    for release in releases:
        if release.draft:
            kept.append(CleanupDecision(release=release, reason="draft release"))
            continue
        if release.tag_name == ROLLING_LATEST_TAG:
            kept.append(CleanupDecision(release=release, reason="rolling latest alias"))
            continue
        if release.tag_name == ROLLING_OFFICIAL_TAG:
            kept.append(CleanupDecision(release=release, reason="rolling official alias"))
            continue
        if normalized_official_tag and release.tag_name == normalized_official_tag:
            kept.append(CleanupDecision(release=release, reason="pinned by official/official-release-tag.txt"))
            continue
        if normalized_play_tags and release.tag_name in normalized_play_tags:
            kept.append(CleanupDecision(release=release, reason="active Google Play release"))
            continue
        if normalized_play_vcs:
            tag_match = VERSIONED_RELEASE_TAG_RE.match(release.tag_name)
            if tag_match is not None:
                tag_vc = int(tag_match.group(3))
                if tag_vc in normalized_play_vcs:
                    kept.append(
                        CleanupDecision(
                            release=release,
                            reason=f"active Google Play versionCode {tag_vc}",
                        )
                    )
                    continue
        if protect_all_official_releases and release.has_official_apk:
            kept.append(
                CleanupDecision(
                    release=release,
                    reason="official release preserved (Google Play track query unavailable)",
                )
            )
            continue
        if release.tag_name in official_tags:
            kept.append(CleanupDecision(release=release, reason="newest official release build of its series"))
            continue
        if (latest_release_id is not None and release.release_id == latest_release_id) or (
            normalized_latest_tag and release.tag_name == normalized_latest_tag
        ):
            kept.append(CleanupDecision(release=release, reason="current GitHub Latest release"))
            continue
        if is_major_release_tag(release.tag_name):
            kept.append(CleanupDecision(release=release, reason="major/minor release"))
            continue
        if release.tag_name.startswith(PREBUILT_LIBRARY_TAG_PREFIX):
            kept.append(CleanupDecision(release=release, reason="prebuilt library pinned by the build"))
            continue
        if not release.tag_name:
            kept.append(CleanupDecision(release=release, reason="missing tag name"))
            continue

        timestamp = release.effective_timestamp
        if timestamp is None:
            kept.append(CleanupDecision(release=release, reason="missing publish timestamp"))
            continue

        age = utc_now - timestamp
        if release.has_official_apk and official_retention_delta >= retention_delta:
            if age < official_retention_delta:
                kept.append(
                    CleanupDecision(
                        release=release,
                        reason=f"within {_format_days(official_retention_days)} official retention window",
                    )
                )
                continue

            age_days = age.total_seconds() / 86400.0
            window_label = _format_days(official_retention_days)
            to_delete.append(
                CleanupDecision(
                    release=release,
                    reason=f"official release published {age_days:.1f}d ago (> {window_label})",
                )
            )
            continue

        if age < retention_delta:
            kept.append(
                CleanupDecision(
                    release=release,
                    reason=f"within {_format_hours(retention_hours)} retention window",
                )
            )
            continue

        age_hours = age.total_seconds() / 3600.0
        to_delete.append(
            CleanupDecision(
                release=release,
                reason=f"published {age_hours:.1f}h ago (> {_format_hours(retention_hours)})",
            )
        )

    # Delete oldest releases first for predictable progress logs.
    epoch = datetime(1970, 1, 1, tzinfo=timezone.utc)
    to_delete.sort(key=lambda d: (d.release.effective_timestamp or epoch, d.release.release_id))
    return CleanupPlan(kept=kept, to_delete=to_delete)


def _default_run_command(cmd: Sequence[str]) -> subprocess.CompletedProcess:
    return subprocess.run(list(cmd), capture_output=True, text=True, check=False)


def fetch_releases(repo: str, *, run_cmd: CommandRunner = _default_run_command) -> List[ReleaseRecord]:
    """Fetch all releases for ``owner/repo`` using ``gh api --paginate --slurp``."""
    proc = run_cmd(["gh", "api", "--paginate", "--slurp", f"repos/{repo}/releases?per_page=100"])
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"Failed to list GitHub releases for {repo}: {detail}")
    try:
        raw = json.loads(proc.stdout or "[]")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from GitHub releases API: {exc}") from exc

    items: List[Dict[str, Any]] = []
    if isinstance(raw, list):
        for entry in raw:
            if isinstance(entry, list):
                items.extend(item for item in entry if isinstance(item, dict))
            elif isinstance(entry, dict):
                items.append(entry)
    return [parse_release_record(item) for item in items]


def fetch_latest_release(repo: str, *, run_cmd: CommandRunner = _default_run_command) -> Optional[ReleaseRecord]:
    """Fetch GitHub's current Latest release, or ``None`` if none exists (HTTP 404)."""
    proc = run_cmd(["gh", "api", f"repos/{repo}/releases/latest"])
    if proc.returncode != 0:
        combined = f"{proc.stderr or ''}\n{proc.stdout or ''}"
        if "404" in combined or "Not Found" in combined:
            return None
        raise RuntimeError(f"Failed to fetch latest GitHub release for {repo}: {combined.strip()}")
    try:
        raw = json.loads(proc.stdout or "{}")
    except json.JSONDecodeError as exc:
        raise RuntimeError(f"Invalid JSON from GitHub latest release API: {exc}") from exc
    if not isinstance(raw, dict):
        return None
    return parse_release_record(raw)


def fetch_official_release_tag(
    repo: str,
    *,
    run_cmd: CommandRunner = _default_run_command,
) -> Optional[str]:
    """Read the pinned release tag from ``official/official-release-tag.txt``.

    Returns ``None`` when the ``official`` release or its ``official-release-tag.txt``
    asset does not exist. Raises ``RuntimeError`` on unexpected errors so cleanup fails
    safe instead of deleting an unverifiable pinned target.
    """
    proc = run_cmd(
        [
            "gh",
            "release",
            "download",
            ROLLING_OFFICIAL_TAG,
            "--repo",
            repo,
            "--pattern",
            OFFICIAL_TAG_ASSET_NAME,
            "--output",
            "-",
        ]
    )
    if proc.returncode != 0:
        combined = f"{proc.stderr or ''}\n{proc.stdout or ''}"
        lower = combined.lower()
        if "404" in lower or "not found" in lower or "no assets" in lower:
            return None
        raise RuntimeError(
            f"Failed to fetch {ROLLING_OFFICIAL_TAG}/{OFFICIAL_TAG_ASSET_NAME} for {repo}: {combined.strip()}"
        )
    for line in (proc.stdout or "").splitlines():
        tag = line.strip()
        if tag:
            return tag
    return None


def delete_release_via_gh(
    repo: str,
    tag_name: str,
    cleanup_tag: bool,
    *,
    run_cmd: CommandRunner = _default_run_command,
) -> None:
    """Delete a single GitHub release (and optionally its git tag) via ``gh``."""
    cmd = ["gh", "release", "delete", tag_name, "--repo", repo, "--yes"]
    if cleanup_tag:
        cmd.append("--cleanup-tag")
    proc = run_cmd(cmd)
    if proc.returncode != 0:
        detail = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(detail or f"gh release delete exited with code {proc.returncode}")


def execute_cleanup(
    plan: CleanupPlan,
    *,
    repo: str,
    delete_fn: DeleteFn = delete_release_via_gh,
    dry_run: bool = False,
    cleanup_tag: bool = True,
) -> CleanupResult:
    """Execute deletions planned by :func:`plan_release_cleanup`."""
    deleted: List[ReleaseRecord] = []
    failed: List[Tuple[ReleaseRecord, str]] = []

    for decision in plan.to_delete:
        rel = decision.release
        size_label = format_bytes(rel.total_asset_bytes)
        if dry_run:
            tag_note = " + git tag" if cleanup_tag else ""
            print(f"[dry-run] Would delete {rel.tag_name}{tag_note} ({size_label}) — {decision.reason}")
            continue
        print(f"Deleting {rel.tag_name} ({size_label}) — {decision.reason}")
        try:
            delete_fn(repo, rel.tag_name, cleanup_tag)
        except RuntimeError as exc:
            msg = str(exc)
            print(f"ERROR deleting {rel.tag_name}: {msg}", file=sys.stderr)
            failed.append((rel, msg))
        else:
            deleted.append(rel)

    return CleanupResult(deleted=deleted, failed=failed)


def build_summary_markdown(
    plan: CleanupPlan,
    result: CleanupResult,
    *,
    dry_run: bool,
    retention_hours: float,
    cleanup_tag: bool,
    official_retention_days: float = DEFAULT_OFFICIAL_RETENTION_DAYS,
) -> str:
    """Render a concise Markdown summary suitable for ``$GITHUB_STEP_SUMMARY``."""
    mode = "Dry run" if dry_run else "Applied"
    lines = [
        f"### Old Release Cleanup ({mode})",
        f"- **Retention window:** {_format_hours(retention_hours)}",
        f"- **Official release retention window:** {_format_days(official_retention_days)}",
        f"- **Cleanup git tags:** `{'true' if cleanup_tag else 'false'}`",
        f"- **Releases kept:** {len(plan.kept)}",
    ]
    if dry_run:
        lines.append(
            f"- **Releases eligible for deletion:** {len(plan.to_delete)} "
            f"({plan.assets_to_delete} assets, {format_bytes(plan.bytes_to_reclaim)})"
        )
    else:
        lines.append(
            f"- **Releases deleted:** {len(result.deleted)} "
            f"({result.assets_deleted} assets, {format_bytes(result.bytes_reclaimed)} reclaimed)"
        )
        if result.failed:
            lines.append(f"- **Failed deletions:** {len(result.failed)}")

    protected = [d for d in plan.kept if not d.reason.startswith("within ")]
    if protected:
        lines.append("")
        lines.append("#### Protected Releases Kept")
        for decision in protected:
            label = decision.release.tag_name or f"id={decision.release.release_id}"
            lines.append(f"- `{label}` — {decision.reason}")

    if result.failed:
        lines.append("")
        lines.append("#### Failed Deletions")
        for rel, err in result.failed:
            lines.append(f"- `{rel.tag_name}`: {err}")

    return "\n".join(lines) + "\n"


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Delete old non-major GitHub Releases past the retention window.",
    )
    parser.add_argument(
        "--repo",
        default=os.environ.get("GITHUB_REPOSITORY") or os.environ.get("GH_REPO") or "",
        help="GitHub repository in owner/name format (defaults to $GITHUB_REPOSITORY).",
    )
    parser.add_argument(
        "--retention-hours",
        type=float,
        default=DEFAULT_RETENTION_HOURS,
        help="Keep non-major debug releases published within this many hours (default: 48).",
    )
    parser.add_argument(
        "--official-retention-days",
        type=float,
        default=None,
        help=(
            "Keep older official releases (carrying AgentsTerm-release.apk) published within this "
            f"many days (default: {int(DEFAULT_OFFICIAL_RETENTION_DAYS)}, or ${OFFICIAL_RETENTION_DAYS_ENV})."
        ),
    )
    parser.add_argument(
        "--keep-tags",
        action="store_true",
        help="Keep git tags when deleting GitHub releases (by default, tags are deleted too).",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Print what would be kept/deleted without deleting anything.",
    )
    parser.add_argument(
        "--play-package-name",
        default=DEFAULT_PLAY_PACKAGE_NAME,
        help=(
            "Google Play Android package name to query for active track releases "
            f"(default: {DEFAULT_PLAY_PACKAGE_NAME})."
        ),
    )
    parser.add_argument(
        "--play-service-account-env",
        default=DEFAULT_PLAY_SERVICE_ACCOUNT_ENV,
        help=(
            "Environment variable holding Google Play service account JSON for active-track "
            f"protection (default: {DEFAULT_PLAY_SERVICE_ACCOUNT_ENV})."
        ),
    )
    parser.add_argument(
        "--summary-file",
        default=os.environ.get("GITHUB_STEP_SUMMARY", ""),
        help="Optional Markdown summary output file (defaults to $GITHUB_STEP_SUMMARY).",
    )
    return parser


def _default_fetch_play_releases(raw_service_account_json: str, package_name: str) -> Sequence[ActivePlayRelease]:
    creds = parse_service_account_json(raw_service_account_json)
    return list_active_play_releases(creds, package_name=package_name)


def main(
    argv: Optional[Sequence[str]] = None,
    *,
    now: Optional[datetime] = None,
    run_cmd: CommandRunner = _default_run_command,
    fetch_play_releases: PlayReleaseFetcher = _default_fetch_play_releases,
) -> int:
    parser = build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)

    repo = args.repo.strip()
    if not repo:
        print("ERROR: --repo or GITHUB_REPOSITORY is required.", file=sys.stderr)
        return 2
    if not math.isfinite(args.retention_hours) or args.retention_hours < 0:
        print("ERROR: --retention-hours must be >= 0.", file=sys.stderr)
        return 2

    if args.official_retention_days is not None:
        official_retention_days = args.official_retention_days
    else:
        raw_official_days = os.environ.get(OFFICIAL_RETENTION_DAYS_ENV, "").strip()
        if raw_official_days:
            try:
                official_retention_days = float(raw_official_days)
            except ValueError:
                print(
                    f"ERROR: {OFFICIAL_RETENTION_DAYS_ENV} must be a number, got {raw_official_days!r}.",
                    file=sys.stderr,
                )
                return 2
        else:
            official_retention_days = DEFAULT_OFFICIAL_RETENTION_DAYS

    if not math.isfinite(official_retention_days) or official_retention_days < 0:
        print("ERROR: --official-retention-days must be >= 0.", file=sys.stderr)
        return 2

    cleanup_tag = not args.keep_tags
    current_time = now or datetime.now(timezone.utc)

    try:
        releases = fetch_releases(repo, run_cmd=run_cmd)
        latest = fetch_latest_release(repo, run_cmd=run_cmd)
        has_official_release = any(r.tag_name == ROLLING_OFFICIAL_TAG and not r.draft for r in releases)
        official_release_tag = fetch_official_release_tag(repo, run_cmd=run_cmd) if has_official_release else None
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    protected_play_tags: frozenset[str] = frozenset()
    protected_play_version_codes: frozenset[int] = frozenset()
    protect_all_official_releases = False
    raw_play_sa = os.environ.get(args.play_service_account_env, "").strip()
    if raw_play_sa:
        try:
            active_play_releases = fetch_play_releases(raw_play_sa, args.play_package_name)
            protected_play_tags, protected_play_version_codes = extract_protected_play_refs(active_play_releases)
            print(
                f"Protecting {len(protected_play_tags)} Google Play release tag(s) and "
                f"{len(protected_play_version_codes)} versionCode(s) across active Play tracks."
            )
        except (ValueError, RuntimeError) as exc:
            protect_all_official_releases = True
            print(
                f"WARNING: Could not query Google Play active tracks ({exc}); "
                "preserving all official releases for this run.",
                file=sys.stderr,
            )

    plan = plan_release_cleanup(
        releases,
        now=current_time,
        retention_hours=args.retention_hours,
        official_retention_days=official_retention_days,
        latest_release_id=latest.release_id if latest else None,
        latest_release_tag=latest.tag_name if latest else None,
        official_release_tag=official_release_tag,
        protected_play_tags=tuple(sorted(protected_play_tags)),
        protected_play_version_codes=tuple(sorted(protected_play_version_codes)),
        protect_all_official_releases=protect_all_official_releases,
    )

    for decision in plan.kept:
        label = decision.release.tag_name or f"id={decision.release.release_id}"
        print(f"Keeping {label} — {decision.reason}")

    def _delete(target_repo: str, tag_name: str, should_cleanup_tag: bool) -> None:
        delete_release_via_gh(target_repo, tag_name, should_cleanup_tag, run_cmd=run_cmd)

    result = execute_cleanup(
        plan,
        repo=repo,
        delete_fn=_delete,
        dry_run=args.dry_run,
        cleanup_tag=cleanup_tag,
    )

    if args.dry_run:
        print(
            f"Dry run complete: keeping {len(plan.kept)} release(s); "
            f"{len(plan.to_delete)} release(s) eligible for deletion "
            f"({format_bytes(plan.bytes_to_reclaim)})."
        )
    else:
        print(
            f"Cleanup complete: kept {len(plan.kept)}, deleted {len(result.deleted)} "
            f"({format_bytes(result.bytes_reclaimed)} reclaimed), failed {len(result.failed)}."
        )

    if args.summary_file:
        summary_md = build_summary_markdown(
            plan,
            result,
            dry_run=args.dry_run,
            retention_hours=args.retention_hours,
            official_retention_days=official_retention_days,
            cleanup_tag=cleanup_tag,
        )
        summary_path = Path(args.summary_file)
        summary_path.parent.mkdir(parents=True, exist_ok=True)
        with summary_path.open("a", encoding="utf-8") as fh:
            fh.write(summary_md)

    return 1 if result.failed else 0
