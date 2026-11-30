"""Unit tests for infra.ci.cleanup_releases and scripts/ci/cleanup_old_releases.py."""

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
from infra.ci.cleanup_releases import (
    ReleaseRecord,
    build_summary_markdown,
    fetch_latest_release,
    fetch_releases,
    format_bytes,
    is_major_release_tag,
    main,
    parse_github_timestamp,
    parse_release_record,
    plan_release_cleanup,
)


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

        kept_tags = {d.release.tag_name: d.reason for d in plan.kept}
        self.assertEqual(kept_tags["latest"], "rolling latest alias")
        self.assertEqual(kept_tags["v0.3.489-7a13c13"], "current GitHub Latest release")
        self.assertEqual(kept_tags["v0.3"], "major/minor release")
        self.assertEqual(kept_tags["0.4"], "major/minor release")
        self.assertEqual(kept_tags["v1.0.0"], "major/minor release")
        self.assertEqual(kept_tags["v0.3.999-draft11"], "draft release")
        self.assertIn("within 48h", kept_tags["v0.3.480-aaaaaaa"])
        self.assertEqual(kept_tags["v0.3.100-ccccccc"], "missing publish timestamp")

        # Deleted list is sorted oldest first.
        delete_tags = [d.release.tag_name for d in plan.to_delete]
        self.assertEqual(delete_tags, ["v0.3.343-aca03fe-preview", "v0.3.470-bbbbbbb"])
        self.assertEqual(plan.bytes_to_reclaim, 30_000_000)

    def test_plan_keeps_official_alias_and_newest_official_build_of_each_series(self) -> None:
        now = datetime(2026, 12, 20, 12, 0, 0, tzinfo=timezone.utc)
        old = now - timedelta(days=10)

        def official(release_id: int, tag: str) -> ReleaseRecord:
            return _make_release(release_id=release_id, tag_name=tag, published_at=old, has_official_apk=True)

        releases = [
            _make_release(release_id=1, tag_name="official", published_at=old, has_official_apk=True),
            official(2, "v0.4.700-aaaaaaa"),
            # Run numbers compare as numbers: 1002 is newer than 998.
            official(3, "v0.4.998-bbbbbbb"),
            official(4, "v0.4.1002-ccccccc"),
            official(5, "v0.5.1100-ddddddd"),
            official(6, "v0.5.1150-eeeeeee"),
            _make_release(release_id=7, tag_name="v0.5.1160-fffffff", published_at=old),
        ]
        plan = plan_release_cleanup(releases, now=now)

        kept = {d.release.tag_name: d.reason for d in plan.kept}
        self.assertEqual(
            kept,
            {
                "official": "rolling official alias",
                "v0.4.1002-ccccccc": "newest official release build of its series",
                "v0.5.1150-eeeeeee": "newest official release build of its series",
            },
        )
        self.assertEqual(
            [d.release.tag_name for d in plan.to_delete],
            ["v0.4.700-aaaaaaa", "v0.4.998-bbbbbbb", "v0.5.1100-ddddddd", "v0.5.1160-fffffff"],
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
            self.assertIn("Old Release Cleanup (Applied)", summary)
            self.assertIn("**Releases deleted:** 1", summary)
            self.assertIn("4.0 KiB reclaimed", summary)
            self.assertIn("`v0.3`", summary)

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

    def test_thin_wrapper_help_and_missing_repo_validation(self) -> None:
        wrapper = REPO_ROOT / "scripts" / "ci" / "cleanup_old_releases.py"
        env = dict(os.environ)
        env.pop("GITHUB_REPOSITORY", None)
        env.pop("GH_REPO", None)
        proc = subprocess.run(
            [sys.executable, str(wrapper), "--help"],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("--retention-hours", proc.stdout)

        proc_missing = subprocess.run(
            [sys.executable, str(wrapper)],
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc_missing.returncode, 2)
        self.assertIn("--repo or GITHUB_REPOSITORY is required", proc_missing.stderr)

    def test_build_summary_markdown_dry_run(self) -> None:
        now = datetime(2026, 11, 28, 18, 0, 0, tzinfo=timezone.utc)
        plan = plan_release_cleanup(
            [
                _make_release(release_id=1, tag_name="v0.4", published_at=now - timedelta(days=10)),
                _make_release(
                    release_id=2,
                    tag_name="v0.3.1-abcdef0",
                    published_at=now - timedelta(days=3),
                    asset_count=4,
                    total_asset_bytes=2 * 1024 * 1024,
                ),
            ],
            now=now,
        )
        from infra.ci.cleanup_releases import CleanupResult

        md = build_summary_markdown(plan, CleanupResult(), dry_run=True, retention_hours=48.0, cleanup_tag=True)
        self.assertIn("Old Release Cleanup (Dry run)", md)
        self.assertIn("Releases eligible for deletion:** 1 (4 assets, 2.0 MiB)", md)
        self.assertIn("`v0.4`", md)


if __name__ == "__main__":
    unittest.main()
