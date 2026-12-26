"""Unit tests for infra.release.cleanup and `python3 -m infra cleanup-releases`."""

from __future__ import annotations

import json
import os
import subprocess
import sys
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence

from infra import REPO_ROOT
from infra.release.cleanup import (
    ReleaseRecord,
    fetch_latest_release,
    fetch_official_release_tag,
    fetch_releases,
    format_bytes,
    is_major_release_tag,
    main,
    parse_github_timestamp,
    parse_release_record,
    plan_release_cleanup,
)
from infra.release.play_upload import ActivePlayRelease


def _make_release(
    *,
    release_id: int,
    tag_name: str,
    published_at: Optional[datetime],
    created_at: Optional[datetime] = None,
    draft: bool = False,
    prerelease: bool = False,
    asset_count: int = 2,
    total_asset_bytes: int = 40_000_000,
    has_official_apk: bool = False,
) -> ReleaseRecord:
    return ReleaseRecord(
        release_id=release_id,
        tag_name=tag_name,
        name=f"AgentsTerm {tag_name}",
        draft=draft,
        prerelease=prerelease,
        published_at=published_at,
        created_at=created_at or published_at,
        asset_count=asset_count,
        total_asset_bytes=total_asset_bytes,
        has_official_apk=has_official_apk,
    )


class CleanupReleasesUnitTest(unittest.TestCase):
    def test_is_major_release_tag(self) -> None:
        for tag in ("v0.3", "v0.4", "v1.0", "v10.20", "0.3", "0.4", "v0.3.0", "1.0.0"):
            with self.subTest(expected=True, tag=tag):
                self.assertTrue(is_major_release_tag(tag))

        for tag in (
            "latest",
            "v0.3.489-7a13c13",
            "v0.3.0-7a13c13",
            "v0.3.343-aca03fe-preview",
            "v0.3.1",
            "v0.3-rc1",
            "v0",
            "",
        ):
            with self.subTest(expected=False, tag=tag):
                self.assertFalse(is_major_release_tag(tag))

    def test_parse_github_timestamp(self) -> None:
        parsed = parse_github_timestamp("2026-11-28T18:25:10Z")
        self.assertEqual(parsed, datetime(2026, 11, 28, 18, 25, 10, tzinfo=timezone.utc))

        offset = parse_github_timestamp("2026-11-28T11:25:10-07:00")
        self.assertEqual(offset, datetime(2026, 11, 28, 18, 25, 10, tzinfo=timezone.utc))

        self.assertIsNone(parse_github_timestamp(None))
        self.assertIsNone(parse_github_timestamp(""))
        self.assertIsNone(parse_github_timestamp("not-a-timestamp"))

    def test_parse_release_record_and_format_bytes(self) -> None:
        record = parse_release_record(
            {
                "id": 42,
                "tag_name": "v0.3.100-abcdef1",
                "name": "AgentsTerm v0.3.100-abcdef1",
                "draft": False,
                "prerelease": True,
                "published_at": "2026-11-25T10:00:00Z",
                "created_at": "2026-11-25T09:59:00Z",
                "assets": [{"size": 1024}, {"size": 2048}],
            }
        )
        self.assertEqual(record.release_id, 42)
        self.assertEqual(record.tag_name, "v0.3.100-abcdef1")
        self.assertTrue(record.prerelease)
        self.assertEqual(record.asset_count, 2)
        self.assertEqual(record.total_asset_bytes, 3072)
        self.assertEqual(format_bytes(512), "512 B")
        self.assertEqual(format_bytes(3072), "3.0 KiB")
        self.assertEqual(format_bytes(45 * 1024 * 1024), "45.0 MiB")
        self.assertEqual(format_bytes(2 * 1024 * 1024 * 1024), "2.0 GiB")

    def test_plan_release_cleanup_protections_and_retention(self) -> None:
        now = datetime(2026, 11, 28, 18, 0, 0, tzinfo=timezone.utc)
        releases = [
            # Rolling alias older than 2 days -> MUST KEEP
            _make_release(release_id=1, tag_name="latest", published_at=now - timedelta(days=10)),
            # Current GitHub Latest older than 2 days (quiet repo) -> MUST KEEP
            _make_release(release_id=2, tag_name="v0.3.489-7a13c13", published_at=now - timedelta(days=5)),
            # Major/minor milestone releases older than 2 days -> MUST KEEP
            _make_release(release_id=3, tag_name="v0.3", published_at=now - timedelta(days=30)),
            _make_release(release_id=4, tag_name="0.4", published_at=now - timedelta(days=20)),
            _make_release(release_id=5, tag_name="v1.0.0", published_at=now - timedelta(days=15)),
            # Prebuilt native library pinned by the build -> MUST KEEP
            _make_release(release_id=11, tag_name="libghostty-vt-1.1.0-zig1", published_at=now - timedelta(days=90)),
            # Draft release -> MUST KEEP
            _make_release(release_id=6, tag_name="v0.3.999-draft11", published_at=None, draft=True),
            # Published 47h59m ago -> KEEP (within 48h)
            _make_release(
                release_id=7,
                tag_name="v0.3.480-aaaaaaa",
                published_at=now - timedelta(hours=47, minutes=59),
            ),
            # Published exactly 48h ago -> DELETE
            _make_release(
                release_id=8,
                tag_name="v0.3.470-bbbbbbb",
                published_at=now - timedelta(hours=48),
                total_asset_bytes=10_000_000,
            ),
            # Preview prerelease older than 48h -> DELETE
            _make_release(
                release_id=9,
                tag_name="v0.3.343-aca03fe-preview",
                published_at=now - timedelta(hours=72),
                prerelease=True,
                total_asset_bytes=20_000_000,
            ),
            # Missing timestamps on non-draft release -> KEEP defensively
            _make_release(release_id=10, tag_name="v0.3.100-ccccccc", published_at=None, created_at=None),
        ]

        plan = plan_release_cleanup(
            releases,
            now=now,
            retention_hours=48.0,
            latest_release_id=2,
            latest_release_tag="v0.3.489-7a13c13",
        )

        kept_tags = {d.release.tag_name for d in plan.kept}
        self.assertEqual(
            kept_tags,
            {
                "latest",
                "v0.3.489-7a13c13",
                "v0.3",
                "0.4",
                "v1.0.0",
                "v0.3.999-draft11",
                "v0.3.480-aaaaaaa",
                "v0.3.100-ccccccc",
                "libghostty-vt-1.1.0-zig1",
            },
        )
        self.assertTrue(all(d.reason for d in plan.kept))

        # Deleted list is sorted oldest first.
        delete_tags = [d.release.tag_name for d in plan.to_delete]
        self.assertEqual(delete_tags, ["v0.3.343-aca03fe-preview", "v0.3.470-bbbbbbb"])
        self.assertEqual(plan.bytes_to_reclaim, 30_000_000)

    def test_plan_keeps_official_releases_for_30_days_and_newest_per_series_forever(self) -> None:
        now = datetime(2026, 12, 20, 12, 0, 0, tzinfo=timezone.utc)
        ten_days_ago = now - timedelta(days=10)
        just_inside_window = now - timedelta(days=29, hours=23, minutes=59)
        exact_cutoff = now - timedelta(days=30)
        forty_days_ago = now - timedelta(days=40)

        def official(release_id: int, tag: str, published_at: datetime) -> ReleaseRecord:
            return _make_release(release_id=release_id, tag_name=tag, published_at=published_at, has_official_apk=True)

        releases = [
            _make_release(release_id=1, tag_name="official", published_at=forty_days_ago, has_official_apk=True),
            # Older v0.4 official builds past the 30-day window -> superseded ones deleted, newest kept forever.
            official(2, "v0.4.700-aaaaaaa", forty_days_ago),
            # Run numbers compare as numbers: 1002 is newer than 998.
            official(3, "v0.4.998-bbbbbbb", exact_cutoff),
            official(4, "v0.4.1002-ccccccc", forty_days_ago),
            # v0.5 official builds: older patches within 30 days MUST be kept even when a newer patch exists.
            official(5, "v0.5.1090-1111111", forty_days_ago),
            official(6, "v0.5.1095-2222222", just_inside_window),
            official(7, "v0.5.1100-ddddddd", ten_days_ago),
            official(8, "v0.5.1150-eeeeeee", ten_days_ago),
            # Non-official debug build older than 48h -> still deleted at 10 days.
            _make_release(release_id=9, tag_name="v0.5.1160-fffffff", published_at=ten_days_ago),
        ]
        plan = plan_release_cleanup(releases, now=now)

        kept = {d.release.tag_name for d in plan.kept}
        self.assertEqual(
            kept,
            {
                "official",
                "v0.4.1002-ccccccc",
                "v0.5.1095-2222222",
                "v0.5.1100-ddddddd",
                "v0.5.1150-eeeeeee",
            },
        )
        self.assertTrue(all(d.reason for d in plan.kept))
        self.assertEqual(
            [d.release.tag_name for d in plan.to_delete],
            [
                "v0.4.700-aaaaaaa",
                "v0.5.1090-1111111",
                "v0.4.998-bbbbbbb",
                "v0.5.1160-fffffff",
            ],
        )

        # Official retention is never shorter than general retention_hours.
        recent_official = official(10, "v0.5.1140-9999999", now - timedelta(hours=12))
        zero_day_plan = plan_release_cleanup(
            [recent_official, official(11, "v0.5.1150-eeeeeee", now - timedelta(hours=1))],
            now=now,
            retention_hours=48.0,
            official_retention_days=0.0,
        )
        self.assertEqual({d.release.tag_name for d in zero_day_plan.kept}, {"v0.5.1140-9999999", "v0.5.1150-eeeeeee"})
        self.assertEqual(zero_day_plan.to_delete, [])

    def test_plan_protects_pinned_official_release_tag_even_after_rollback(self) -> None:
        now = datetime(2026, 12, 20, 12, 0, 0, tzinfo=timezone.utc)
        old = now - timedelta(days=60)
        releases = [
            _make_release(release_id=1, tag_name="official", published_at=old, has_official_apk=True),
            _make_release(release_id=2, tag_name="v0.5.1000-aaaaaaa", published_at=old, has_official_apk=True),
            # Rolled-back target: older than 30 days AND superseded by newer broken v0.5.1020.
            _make_release(release_id=3, tag_name="v0.5.1010-bbbbbbb", published_at=old, has_official_apk=True),
            _make_release(release_id=4, tag_name="v0.5.1020-ccccccc", published_at=old, has_official_apk=True),
        ]

        plan = plan_release_cleanup(
            releases,
            now=now,
            official_release_tag="v0.5.1010-bbbbbbb",
        )

        kept_by_tag = {d.release.tag_name: d.reason for d in plan.kept}
        self.assertEqual(
            set(kept_by_tag),
            {"official", "v0.5.1010-bbbbbbb", "v0.5.1020-ccccccc"},
        )
        self.assertIn("official-release-tag.txt", kept_by_tag["v0.5.1010-bbbbbbb"])
        self.assertEqual([d.release.tag_name for d in plan.to_delete], ["v0.5.1000-aaaaaaa"])

    def test_fetch_official_release_tag_handles_valid_missing_and_error_responses(self) -> None:
        def fake_ok(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            self.assertEqual(
                list(cmd),
                [
                    "gh",
                    "release",
                    "download",
                    "official",
                    "--repo",
                    "AppEvol/agents-term",
                    "--pattern",
                    "official-release-tag.txt",
                    "--output",
                    "-",
                ],
            )
            return subprocess.CompletedProcess(list(cmd), 0, stdout="  v0.5.1010-bbbbbbb\r\n", stderr="")

        self.assertEqual(fetch_official_release_tag("AppEvol/agents-term", run_cmd=fake_ok), "v0.5.1010-bbbbbbb")

        for missing_err in (
            "release not found",
            "no assets match the file pattern",
            "gh: Not Found (HTTP 404)",
        ):
            with self.subTest(missing_err=missing_err):
                self.assertIsNone(
                    fetch_official_release_tag(
                        "AppEvol/agents-term",
                        run_cmd=lambda cmd, err=missing_err: subprocess.CompletedProcess(list(cmd), 1, "", err),
                    )
                )

        with self.assertRaises(RuntimeError):
            fetch_official_release_tag(
                "AppEvol/agents-term",
                run_cmd=lambda cmd: subprocess.CompletedProcess(
                    list(cmd), 1, "", "gh: Internal Server Error (HTTP 500)"
                ),
            )

    def test_parse_release_record_detects_official_apk_asset(self) -> None:
        debug_only = parse_release_record({"id": 1, "tag_name": "v0.4.1-abcdef0", "assets": [{"name": "x.apk"}]})
        self.assertFalse(debug_only.has_official_apk)
        official = parse_release_record(
            {
                "id": 2,
                "tag_name": "v0.4.2-abcdef0",
                "assets": [{"name": "AgentsTerm-debug.apk"}, {"name": "AgentsTerm-release.apk", "size": 5}],
            }
        )
        self.assertTrue(official.has_official_apk)

    def test_fetch_releases_flattens_slurped_pages(self) -> None:
        pages = [
            [{"id": 1, "tag_name": "v0.3.1-aaaaaaa", "assets": []}],
            [{"id": 2, "tag_name": "v0.3.2-bbbbbbb", "assets": [{"size": 100}]}],
        ]

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            self.assertEqual(cmd[:4], ["gh", "api", "--paginate", "--slurp"])
            return subprocess.CompletedProcess(list(cmd), 0, stdout=json.dumps(pages), stderr="")

        records = fetch_releases("AppEvol/agents-term", run_cmd=fake_run)
        self.assertEqual([r.tag_name for r in records], ["v0.3.1-aaaaaaa", "v0.3.2-bbbbbbb"])
        self.assertEqual(records[1].total_asset_bytes, 100)

    def test_fetch_latest_release_handles_404_and_propagates_other_errors(self) -> None:
        def fake_404(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            return subprocess.CompletedProcess(list(cmd), 1, stdout="", stderr="gh: Not Found (HTTP 404)")

        self.assertIsNone(fetch_latest_release("AppEvol/agents-term", run_cmd=fake_404))

        def fake_500(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            return subprocess.CompletedProcess(list(cmd), 1, stdout="", stderr="gh: Internal Server Error (HTTP 500)")

        with self.assertRaises(RuntimeError):
            fetch_latest_release("AppEvol/agents-term", run_cmd=fake_500)

    def test_main_deletes_old_releases_with_cleanup_tag_and_writes_summary(self) -> None:
        now = datetime(2026, 11, 28, 18, 0, 0, tzinfo=timezone.utc)
        api_releases: List[List[Dict[str, Any]]] = [
            [
                {
                    "id": 10,
                    "tag_name": "latest",
                    "published_at": "2026-11-20T00:00:00Z",
                    "assets": [{"size": 1000}],
                },
                {
                    "id": 11,
                    "tag_name": "v0.3.50-1111111",
                    "published_at": "2026-11-28T12:00:00Z",
                    "assets": [{"size": 2000}],
                },
                {
                    "id": 12,
                    "tag_name": "v0.3",
                    "published_at": "2026-11-01T00:00:00Z",
                    "assets": [{"size": 3000}],
                },
                {
                    "id": 13,
                    "tag_name": "v0.3.10-0000000",
                    "published_at": "2026-11-25T00:00:00Z",
                    "assets": [{"size": 4096}],
                },
            ]
        ]
        latest_payload = {"id": 11, "tag_name": "v0.3.50-1111111", "published_at": "2026-11-28T12:00:00Z", "assets": []}
        commands: List[List[str]] = []

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            commands.append(cmd_list)
            if cmd_list[:2] == ["gh", "api"] and "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[:2] == ["gh", "api"] and cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(latest_payload), stderr="")
            if cmd_list[:3] == ["gh", "release", "delete"]:
                return subprocess.CompletedProcess(cmd_list, 0, stdout="", stderr="")
            raise AssertionError(f"Unexpected command: {cmd_list}")

        with tempfile.TemporaryDirectory() as tmp:
            summary_file = Path(tmp) / "summary.md"
            rc = main(
                ["--repo", "AppEvol/agents-term", "--summary-file", str(summary_file)],
                now=now,
                run_cmd=fake_run,
            )
            self.assertEqual(rc, 0)
            delete_cmds = [c for c in commands if c[:3] == ["gh", "release", "delete"]]
            self.assertEqual(
                delete_cmds,
                [
                    [
                        "gh",
                        "release",
                        "delete",
                        "v0.3.10-0000000",
                        "--repo",
                        "AppEvol/agents-term",
                        "--yes",
                        "--cleanup-tag",
                    ]
                ],
            )
            summary = summary_file.read_text(encoding="utf-8")
            self.assertIn("4.0 KiB", summary)
            self.assertIn("v0.3", summary)
            self.assertIn("latest", summary)

    def test_main_dry_run_and_keep_tags_and_failure_return_code(self) -> None:
        now = datetime(2026, 11, 28, 18, 0, 0, tzinfo=timezone.utc)
        api_releases = [
            [{"id": 13, "tag_name": "v0.3.10-0000000", "published_at": "2026-11-25T00:00:00Z", "assets": []}]
        ]
        commands: List[List[str]] = []

        def fake_run_dry(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            commands.append(cmd_list)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 404 Not Found")
            raise AssertionError(f"Should not delete during dry run: {cmd_list}")

        rc_dry = main(["--repo", "AppEvol/agents-term", "--dry-run"], now=now, run_cmd=fake_run_dry)
        self.assertEqual(rc_dry, 0)
        self.assertFalse(any(c[:3] == ["gh", "release", "delete"] for c in commands))

        delete_cmds: List[List[str]] = []

        def fake_run_fail(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 404 Not Found")
            if cmd_list[:3] == ["gh", "release", "delete"]:
                delete_cmds.append(cmd_list)
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="permission denied")
            raise AssertionError(f"Unexpected command: {cmd_list}")

        rc_fail = main(["--repo", "AppEvol/agents-term", "--keep-tags"], now=now, run_cmd=fake_run_fail)
        self.assertEqual(rc_fail, 1)
        self.assertEqual(
            delete_cmds,
            [["gh", "release", "delete", "v0.3.10-0000000", "--repo", "AppEvol/agents-term", "--yes"]],
        )

    def test_main_reads_official_pinned_tag_and_official_retention_days(self) -> None:
        now = datetime(2026, 12, 20, 12, 0, 0, tzinfo=timezone.utc)
        api_releases: List[List[Dict[str, Any]]] = [
            [
                {
                    "id": 1,
                    "tag_name": "official",
                    "published_at": "2026-10-01T00:00:00Z",
                    "assets": [
                        {"name": "AgentsTerm-release.apk", "size": 1000},
                        {"name": "official-release-tag.txt", "size": 20},
                    ],
                },
                # 60d old, NOT pinned, NOT newest -> DELETE
                {
                    "id": 2,
                    "tag_name": "v0.5.1000-aaaaaaa",
                    "published_at": "2026-10-21T00:00:00Z",
                    "assets": [{"name": "AgentsTerm-release.apk", "size": 2048}],
                },
                # 60d old, rolled-back pinned target -> KEEP
                {
                    "id": 3,
                    "tag_name": "v0.5.1010-bbbbbbb",
                    "published_at": "2026-10-21T00:00:00Z",
                    "assets": [{"name": "AgentsTerm-release.apk", "size": 2048}],
                },
                # 10d old official release -> KEEP under default 30d window, DELETE under --official-retention-days 7
                {
                    "id": 4,
                    "tag_name": "v0.5.1015-ccccccc",
                    "published_at": "2026-12-10T00:00:00Z",
                    "assets": [{"name": "AgentsTerm-release.apk", "size": 2048}],
                },
                # Newest of v0.5 series -> KEEP forever
                {
                    "id": 5,
                    "tag_name": "v0.5.1020-ddddddd",
                    "published_at": "2026-12-15T00:00:00Z",
                    "assets": [{"name": "AgentsTerm-release.apk", "size": 2048}],
                },
            ]
        ]

        deleted_tags: List[str] = []

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 404 Not Found")
            if cmd_list[:3] == ["gh", "release", "download"]:
                return subprocess.CompletedProcess(cmd_list, 0, stdout="v0.5.1010-bbbbbbb\n", stderr="")
            if cmd_list[:3] == ["gh", "release", "delete"]:
                deleted_tags.append(cmd_list[3])
                return subprocess.CompletedProcess(cmd_list, 0, stdout="", stderr="")
            raise AssertionError(f"Unexpected command: {cmd_list}")

        with tempfile.TemporaryDirectory() as tmp:
            summary_file = Path(tmp) / "summary.md"
            rc = main(
                ["--repo", "AppEvol/agents-term", "--summary-file", str(summary_file)],
                now=now,
                run_cmd=fake_run,
            )
            self.assertEqual(rc, 0)
            self.assertEqual(deleted_tags, ["v0.5.1000-aaaaaaa"])
            summary = summary_file.read_text(encoding="utf-8")
            self.assertIn("Official release retention window:** 30d", summary)
            self.assertIn("v0.5.1010-bbbbbbb", summary)
            self.assertIn("pinned by official/official-release-tag.txt", summary)

        # CLI flag overrides default 30d window and deletes the 10d-old superseded official release,
        # while still protecting the 60d-old pinned target.
        deleted_tags.clear()
        rc_custom = main(
            ["--repo", "AppEvol/agents-term", "--official-retention-days", "7"],
            now=now,
            run_cmd=fake_run,
        )
        self.assertEqual(rc_custom, 0)
        self.assertEqual(deleted_tags, ["v0.5.1000-aaaaaaa", "v0.5.1015-ccccccc"])

        # Environment variable OFFICIAL_RETENTION_DAYS works when CLI flag is omitted.
        deleted_tags.clear()
        prev_env = os.environ.get("OFFICIAL_RETENTION_DAYS")
        try:
            os.environ["OFFICIAL_RETENTION_DAYS"] = "7"
            rc_env = main(["--repo", "AppEvol/agents-term"], now=now, run_cmd=fake_run)
            self.assertEqual(rc_env, 0)
            self.assertEqual(deleted_tags, ["v0.5.1000-aaaaaaa", "v0.5.1015-ccccccc"])

            os.environ["OFFICIAL_RETENTION_DAYS"] = "not-a-number"
            rc_bad_env = main(["--repo", "AppEvol/agents-term"], now=now, run_cmd=fake_run)
            self.assertEqual(rc_bad_env, 2)
        finally:
            if prev_env is None:
                os.environ.pop("OFFICIAL_RETENTION_DAYS", None)
            else:
                os.environ["OFFICIAL_RETENTION_DAYS"] = prev_env

        # Fail-safe: API error while reading official-release-tag.txt aborts with zero deletions.
        deleted_tags.clear()

        def fake_run_official_error(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 404 Not Found")
            if cmd_list[:3] == ["gh", "release", "download"]:
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 500 Internal Server Error")
            raise AssertionError(f"Must not delete when pinned official tag cannot be read: {cmd_list}")

        rc_err = main(["--repo", "AppEvol/agents-term"], now=now, run_cmd=fake_run_official_error)
        self.assertEqual(rc_err, 1)
        self.assertEqual(deleted_tags, [])

    def test_play_active_track_releases_are_protected_and_fail_safe(self) -> None:
        now = datetime(2026, 12, 26, 12, 0, 0, tzinfo=timezone.utc)
        releases = [
            # Old official release still live on Play beta track (matched by tag name) -> KEEP
            _make_release(
                release_id=10,
                tag_name="v0.8.1400-aaaaaaa",
                published_at=now - timedelta(days=90),
                has_official_apk=True,
            ),
            # Old official release renamed in Play Console (matched by versionCode 1410) -> KEEP
            _make_release(
                release_id=11,
                tag_name="v0.8.1410-bbbbbbb",
                published_at=now - timedelta(days=75),
                has_official_apk=True,
            ),
            # Old official release not on any Play track -> DELETE
            _make_release(
                release_id=12,
                tag_name="v0.8.1420-ccccccc",
                published_at=now - timedelta(days=60),
                has_official_apk=True,
            ),
            # Newest official release of 0.8 -> KEEP
            _make_release(
                release_id=13,
                tag_name="v0.8.1450-ddddddd",
                published_at=now - timedelta(days=1),
                has_official_apk=True,
            ),
            # Old non-official debug release -> DELETE even in Play-query fail-safe mode
            _make_release(
                release_id=14,
                tag_name="v0.8.1425-eeeeeee",
                published_at=now - timedelta(days=5),
                has_official_apk=False,
            ),
        ]

        plan = plan_release_cleanup(
            releases,
            now=now,
            protected_play_tags=("v0.8.1400-aaaaaaa",),
            protected_play_version_codes=(1410,),
        )
        kept = {d.release.tag_name: d.reason for d in plan.kept}
        deleted = {d.release.tag_name for d in plan.to_delete}
        self.assertEqual(kept["v0.8.1400-aaaaaaa"], "active Google Play release")
        self.assertEqual(kept["v0.8.1410-bbbbbbb"], "active Google Play versionCode 1410")
        self.assertEqual(deleted, {"v0.8.1420-ccccccc", "v0.8.1425-eeeeeee"})

        # End-to-end via main() with a mocked Play fetcher & fail-safe fallback on Play error.
        api_releases = [
            {
                "id": rel.release_id,
                "tag_name": rel.tag_name,
                "name": rel.name,
                "draft": False,
                "prerelease": False,
                "published_at": rel.published_at.strftime("%Y-%m-%dT%H:%M:%SZ") if rel.published_at else None,
                "created_at": rel.created_at.strftime("%Y-%m-%dT%H:%M:%SZ") if rel.created_at else None,
                "assets": [{"name": "AgentsTerm-release.apk", "size": 1024}] if rel.has_official_apk else [],
            }
            for rel in releases
        ]
        deleted_tags: List[str] = []

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_releases), stderr="")
            if cmd_list[-1].endswith("/releases/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="HTTP 404 Not Found")
            if cmd_list[:3] == ["gh", "release", "delete"]:
                deleted_tags.append(cmd_list[3])
                return subprocess.CompletedProcess(cmd_list, 0, stdout="", stderr="")
            raise AssertionError(f"Unexpected command: {cmd_list}")

        prev_sa = os.environ.get("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON")
        try:
            os.environ["GOOGLE_PLAY_SERVICE_ACCOUNT_JSON"] = '{"fake": true}'

            rc_ok = main(
                ["--repo", "AppEvol/agents-term"],
                now=now,
                run_cmd=fake_run,
                fetch_play_releases=lambda _sa, _pkg: [
                    ActivePlayRelease(
                        track="beta",
                        release_name="v0.8.1400-aaaaaaa",
                        status="completed",
                        version_codes=(1400,),
                    ),
                    ActivePlayRelease(
                        track="production",
                        release_name="0.8 Public Beta",
                        status="completed",
                        version_codes=(1410,),
                    ),
                ],
            )
            self.assertEqual(rc_ok, 0)
            self.assertEqual(deleted_tags, ["v0.8.1420-ccccccc", "v0.8.1425-eeeeeee"])

            # Transient Play API error preserves ALL official releases while still pruning old debug releases.
            deleted_tags.clear()

            def failing_play_fetch(_sa: str, _pkg: str) -> Sequence[ActivePlayRelease]:
                raise RuntimeError("Play API 503")

            rc_fail_safe = main(
                ["--repo", "AppEvol/agents-term"],
                now=now,
                run_cmd=fake_run,
                fetch_play_releases=failing_play_fetch,
            )
            self.assertEqual(rc_fail_safe, 0)
            self.assertEqual(deleted_tags, ["v0.8.1425-eeeeeee"])
        finally:
            if prev_sa is None:
                os.environ.pop("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON", None)
            else:
                os.environ["GOOGLE_PLAY_SERVICE_ACCOUNT_JSON"] = prev_sa

    def test_cli_help_and_missing_repo_validation(self) -> None:
        env = dict(os.environ)
        env.pop("GITHUB_REPOSITORY", None)
        env.pop("GH_REPO", None)
        proc = subprocess.run(
            [sys.executable, "-m", "infra", "cleanup-releases", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("--retention-hours", proc.stdout)
        self.assertIn("--official-retention-days", proc.stdout)

        proc_missing = subprocess.run(
            [sys.executable, "-m", "infra", "cleanup-releases"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc_missing.returncode, 2)
        self.assertIn("--repo or GITHUB_REPOSITORY is required", proc_missing.stderr)


if __name__ == "__main__":
    unittest.main()
