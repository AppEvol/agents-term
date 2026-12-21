"""Unit tests for infra.policy.cache_prune and `python3 -m infra prune-ci-caches`."""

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
from infra.policy.cache_prune import (
    MAIN_REF,
    CacheRecord,
    delete_cache_via_gh,
    fetch_caches,
    format_mib,
    main,
    parse_cache_record,
    plan_cache_pruning,
)

_MIB = 1024 * 1024


def _make_cache(
    cache_id: int,
    key: str,
    *,
    created_at: Optional[datetime],
    last_accessed_at: Optional[datetime] = None,
    ref: str = MAIN_REF,
    size_mib: int = 10,
) -> CacheRecord:
    return CacheRecord(
        cache_id=cache_id,
        key=key,
        ref=ref,
        size_in_bytes=size_mib * _MIB,
        created_at=created_at,
        last_accessed_at=last_accessed_at if last_accessed_at is not None else created_at,
    )


class CachePruneUnitTest(unittest.TestCase):
    def test_parse_cache_record_and_format_mib(self) -> None:
        record = parse_cache_record(
            {
                "id": 99,
                "key": "gradle-transforms-v1-abc",
                "ref": MAIN_REF,
                "size_in_bytes": 5 * _MIB,
                "created_at": "2026-12-20T10:00:00Z",
                "last_accessed_at": "2026-12-21T10:00:00Z",
            }
        )
        self.assertEqual(record.cache_id, 99)
        self.assertEqual(record.key, "gradle-transforms-v1-abc")
        self.assertEqual(record.ref, MAIN_REF)
        self.assertEqual(record.size_in_bytes, 5 * _MIB)
        self.assertEqual(record.created_at, datetime(2026, 12, 20, 10, 0, tzinfo=timezone.utc))
        self.assertEqual(record.last_accessed_at, datetime(2026, 12, 21, 10, 0, tzinfo=timezone.utc))
        self.assertEqual(format_mib(5 * _MIB), "5.0 MiB")
        self.assertEqual(format_mib(512 * 1024), "0.5 MiB")

    def test_protected_prefixes_never_deleted(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        very_old = now - timedelta(days=30)
        caches = [
            _make_cache(1, "android-sysimg-Linux-api35-google_apis-x86_64-v1", created_at=very_old, size_mib=1572),
            _make_cache(2, "robolectric-Linux-abc123", created_at=very_old, size_mib=382),
            _make_cache(3, "gradle-9.9.3", created_at=very_old, size_mib=129),
            _make_cache(4, "gradle-generated-gradle-jars-v1-abc", created_at=very_old, size_mib=38),
            _make_cache(5, "gradle-kotlin-dsl-v1-abc", created_at=very_old, size_mib=1),
            _make_cache(6, "static-checks-Linux-abc", created_at=very_old, size_mib=163),
            _make_cache(7, "allure3-Linux-node22-abc", created_at=very_old, size_mib=10),
            _make_cache(8, "tla-tools-Linux-abc", created_at=very_old, size_mib=2),
            _make_cache(9, "cargo-static-cargo-static-Linux-x64-abc", created_at=very_old, size_mib=104),
            _make_cache(10, "cargo-musl-cargo-musl-Linux-x64-abc", created_at=very_old, size_mib=167),
            _make_cache(11, "ghostty-vt-all-Linux-onlyhash", created_at=very_old, size_mib=466),
            _make_cache(12, "gradle-modules-v1-Linux-seed-onlyhash", created_at=very_old, size_mib=500),
            _make_cache(13, "gradle-modules-v1-Linux-otherhash", created_at=very_old, size_mib=500),
            _make_cache(14, "unknown-future-cache-v1-xyz", created_at=very_old, size_mib=5),
        ]

        plan = plan_cache_pruning(caches, now=now)
        self.assertEqual(plan.to_delete, [])
        self.assertEqual(len(plan.kept), len(caches))

    def test_rule1_always_deletes_legacy_gradle_dependencies_v1(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        fresh = now - timedelta(minutes=5)
        caches = [
            _make_cache(1, "gradle-dependencies-v1-Linux-abc", created_at=fresh, size_mib=400),
            _make_cache(
                2,
                "gradle-dependencies-v1-Linux-def",
                created_at=fresh,
                ref="refs/pull/42/merge",
                size_mib=400,
            ),
        ]
        plan = plan_cache_pruning(caches, now=now)
        self.assertEqual({d.cache.cache_id for d in plan.to_delete}, {1, 2})
        self.assertTrue(all(d.category == "gradle-dependencies-v1" for d in plan.to_delete))

    def test_rule2_deletes_legacy_ghostty_vt_all_only_when_built_exists(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        caches = [
            # Linux has both legacy and built -> delete legacy, keep built
            _make_cache(1, "ghostty-vt-all-Linux-h1", created_at=now - timedelta(days=2), size_mib=466),
            _make_cache(2, "ghostty-vt-built-all-Linux-h2", created_at=now - timedelta(hours=1), size_mib=210),
            # Equal timestamp tie-break still prefers built and deletes legacy
            _make_cache(3, "ghostty-vt-all-Linux-h3", created_at=now - timedelta(hours=1), size_mib=466),
            # Different OS without built -> must keep
            _make_cache(4, "ghostty-vt-all-macOS-h1", created_at=now - timedelta(days=5), size_mib=400),
        ]
        plan = plan_cache_pruning(caches, now=now)
        self.assertEqual({d.cache.cache_id for d in plan.to_delete}, {1, 3})
        self.assertEqual({d.cache.cache_id for d in plan.kept}, {2, 4})

    def test_rule2_protects_newest_ghostty_vt_even_if_built_is_older(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        caches = [
            _make_cache(1, "ghostty-vt-built-all-Linux-h1", created_at=now - timedelta(days=2), size_mib=210),
            _make_cache(2, "ghostty-vt-all-Linux-h2", created_at=now - timedelta(hours=1), size_mib=466),
        ]
        plan = plan_cache_pruning(caches, now=now)
        self.assertEqual(plan.to_delete, [])

    def test_rule3_deletes_gradle_modules_seed_when_exact_primary_exists(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        caches = [
            _make_cache(1, "gradle-modules-v1-Linux-seed-aaa", created_at=now - timedelta(hours=3), size_mib=450),
            _make_cache(2, "gradle-modules-v1-Linux-aaa", created_at=now - timedelta(hours=1), size_mib=460),
            # Different hash has no exact primary -> keep
            _make_cache(3, "gradle-modules-v1-Linux-seed-bbb", created_at=now - timedelta(days=2), size_mib=450),
            # Fresh non-main seed is preserved until stale
            _make_cache(
                4,
                "gradle-modules-v1-Linux-seed-aaa",
                created_at=now - timedelta(hours=2),
                ref="refs/heads/feature",
                size_mib=450,
            ),
            # Stale non-main seed whose exact primary exists on main -> deleted
            _make_cache(
                5,
                "gradle-modules-v1-Linux-seed-aaa",
                created_at=now - timedelta(hours=30),
                ref="refs/heads/feature",
                size_mib=450,
            ),
        ]
        plan = plan_cache_pruning(caches, now=now, stale_hours=24.0)
        self.assertEqual({d.cache.cache_id for d in plan.to_delete}, {1, 5})
        self.assertEqual({d.cache.cache_id for d in plan.kept}, {2, 3, 4})

    def test_rule4_gradle_home_groups_and_older_wf_hash_staleness(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        caches = [
            # Same (os, job, wf_hash): keep newest 1
            _make_cache(
                1,
                "gradle-home-v1|Linux-X64|android-build-and-unit[44a19b27]-1111",
                created_at=now - timedelta(hours=5),
                size_mib=60,
            ),
            _make_cache(
                2,
                "gradle-home-v1|Linux-X64|android-build-and-unit[44a19b27]-2222",
                created_at=now - timedelta(hours=1),
                size_mib=9,
            ),
            # Multiple wf_hash groups for baseline-profile-build:
            # older wf_hash [e699ae7f] unaccessed >= 24h -> delete
            _make_cache(
                3,
                "gradle-home-v1|Linux-X64|baseline-profile-build[e699ae7f]-3333",
                created_at=now - timedelta(days=3),
                last_accessed_at=now - timedelta(hours=25),
                size_mib=80,
            ),
            # newer wf_hash [44a19b27] even if unaccessed >= 24h -> keep (it's the newest group)
            _make_cache(
                4,
                "gradle-home-v1|Linux-X64|baseline-profile-build[44a19b27]-4444",
                created_at=now - timedelta(hours=26),
                last_accessed_at=now - timedelta(hours=26),
                size_mib=79,
            ),
            # Multiple wf_hash groups for macrobenchmark-build:
            # older wf_hash still recently accessed (< 24h) -> keep
            _make_cache(
                5,
                "gradle-home-v1|Linux-X64|macrobenchmark-build[e699ae7f]-5555",
                created_at=now - timedelta(days=2),
                last_accessed_at=now - timedelta(hours=2),
                size_mib=79,
            ),
            _make_cache(
                6,
                "gradle-home-v1|Linux-X64|macrobenchmark-build[44a19b27]-6666",
                created_at=now - timedelta(hours=1),
                size_mib=8,
            ),
            # Key without [wf-hash] still parsed cleanly
            _make_cache(
                7,
                "gradle-home-v1|Linux-X64|android-lint-aaaa",
                created_at=now - timedelta(hours=6),
                size_mib=27,
            ),
            _make_cache(
                8,
                "gradle-home-v1|Linux-X64|android-lint-bbbb",
                created_at=now - timedelta(hours=1),
                size_mib=27,
            ),
            # Non-main fresh -> keep; non-main stale -> delete
            _make_cache(
                9,
                "gradle-home-v1|Linux-X64|android-lint[44a19b27]-cccc",
                created_at=now - timedelta(hours=2),
                ref="refs/pull/7/merge",
                size_mib=27,
            ),
            _make_cache(
                10,
                "gradle-home-v1|Linux-X64|android-lint[44a19b27]-dddd",
                created_at=now - timedelta(hours=30),
                ref="refs/pull/7/merge",
                size_mib=27,
            ),
        ]

        plan = plan_cache_pruning(caches, now=now, keep_gradle_home=1, stale_hours=24.0)
        self.assertEqual({d.cache.cache_id for d in plan.to_delete}, {1, 3, 7, 10})
        self.assertEqual({d.cache.cache_id for d in plan.kept}, {2, 4, 5, 6, 8, 9})

        # keep_gradle_home=2 keeps id=1 as well (within newest 2 for its group)
        plan_keep2 = plan_cache_pruning(caches, now=now, keep_gradle_home=2, stale_hours=24.0)
        self.assertEqual({d.cache.cache_id for d in plan_keep2.to_delete}, {3, 10})

    def test_rules_5_6_7_transforms_baseline_profiles_and_small_caches(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        caches = [
            # Rule 5: transforms
            _make_cache(
                1,
                "gradle-transforms-v1-stale",
                created_at=now - timedelta(days=2),
                last_accessed_at=now - timedelta(hours=24),
            ),
            _make_cache(
                2,
                "gradle-transforms-v1-fresh",
                created_at=now - timedelta(days=2),
                last_accessed_at=now - timedelta(hours=23, minutes=59),
            ),
            _make_cache(3, "gradle-transforms-v1-notime", created_at=None, last_accessed_at=None),
            # Rule 6: baseline-profile-v1-* keep newest 2 on main
            _make_cache(4, "baseline-profile-v1-sha1-100", created_at=now - timedelta(hours=5), size_mib=1),
            _make_cache(5, "baseline-profile-v1-sha2-200", created_at=now - timedelta(hours=3), size_mib=1),
            _make_cache(6, "baseline-profile-v1-sha3-300", created_at=now - timedelta(hours=1), size_mib=1),
            _make_cache(
                7,
                "baseline-profile-v1-pr-fresh",
                created_at=now - timedelta(hours=1),
                ref="refs/pull/9/merge",
                size_mib=1,
            ),
            _make_cache(
                8,
                "baseline-profile-v1-pr-stale",
                created_at=now - timedelta(hours=25),
                ref="refs/pull/9/merge",
                size_mib=1,
            ),
            # Rule 7: groovy-dsl and instrumented-jars
            _make_cache(
                9,
                "gradle-groovy-dsl-v1-stale",
                created_at=now - timedelta(hours=30),
                last_accessed_at=now - timedelta(hours=25),
                size_mib=1,
            ),
            _make_cache(
                10,
                "gradle-groovy-dsl-v1-fresh",
                created_at=now - timedelta(hours=30),
                last_accessed_at=now - timedelta(hours=1),
                size_mib=1,
            ),
            _make_cache(
                11,
                "gradle-instrumented-jars-v1-stale",
                created_at=now - timedelta(hours=30),
                last_accessed_at=now - timedelta(hours=25),
                size_mib=1,
            ),
            _make_cache(
                12,
                "gradle-instrumented-jars-v1-fresh",
                created_at=now - timedelta(hours=30),
                last_accessed_at=now - timedelta(hours=1),
                size_mib=1,
            ),
        ]

        plan = plan_cache_pruning(caches, now=now, keep_baseline_profiles=2, stale_hours=24.0)
        self.assertEqual({d.cache.cache_id for d in plan.to_delete}, {1, 4, 8, 9, 11})
        self.assertEqual({d.cache.cache_id for d in plan.kept}, {2, 3, 5, 6, 7, 10, 12})

    def test_fetch_caches_flattens_slurped_pages(self) -> None:
        pages = [
            {
                "total_count": 2,
                "actions_caches": [{"id": 1, "key": "gradle-9.9.3", "ref": MAIN_REF, "size_in_bytes": 100}],
            },
            {
                "total_count": 2,
                "actions_caches": [{"id": 2, "key": "gradle-transforms-v1-a", "ref": MAIN_REF, "size_in_bytes": 200}],
            },
        ]

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            self.assertEqual(cmd[:4], ["gh", "api", "--paginate", "--slurp"])
            return subprocess.CompletedProcess(list(cmd), 0, stdout=json.dumps(pages), stderr="")

        records = fetch_caches("AppEvol/agents-term", run_cmd=fake_run)
        self.assertEqual([r.cache_id for r in records], [1, 2])
        self.assertEqual(records[1].size_in_bytes, 200)

    def test_delete_cache_handles_404_gracefully_and_raises_on_other_errors(self) -> None:
        def fake_404(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            self.assertEqual(
                list(cmd), ["gh", "api", "--method", "DELETE", "repos/AppEvol/agents-term/actions/caches/42"]
            )
            return subprocess.CompletedProcess(list(cmd), 1, stdout="", stderr="gh: Not Found (HTTP 404)")

        self.assertFalse(delete_cache_via_gh("AppEvol/agents-term", 42, run_cmd=fake_404))

        def fake_500(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            return subprocess.CompletedProcess(list(cmd), 1, stdout="", stderr="gh: Internal Server Error (HTTP 500)")

        with self.assertRaises(RuntimeError):
            delete_cache_via_gh("AppEvol/agents-term", 104041, run_cmd=fake_500)

    def test_main_deletes_handles_404_writes_summary_and_supports_dry_run(self) -> None:
        now = datetime(2026, 12, 21, 14, 0, tzinfo=timezone.utc)
        api_pages: List[Dict[str, Any]] = [
            {
                "total_count": 4,
                "actions_caches": [
                    {
                        "id": 1,
                        "key": "gradle-dependencies-v1-Linux-old",
                        "ref": MAIN_REF,
                        "size_in_bytes": 100 * _MIB,
                        "created_at": "2026-12-21T12:00:00Z",
                        "last_accessed_at": "2026-12-21T12:00:00Z",
                    },
                    {
                        "id": 2,
                        "key": "gradle-transforms-v1-evicted",
                        "ref": MAIN_REF,
                        "size_in_bytes": 200 * _MIB,
                        "created_at": "2026-12-19T10:00:00Z",
                        "last_accessed_at": "2026-12-19T10:00:00Z",
                    },
                    {
                        "id": 3,
                        "key": "android-sysimg-Linux-api35-google_apis-x86_64-v1",
                        "ref": MAIN_REF,
                        "size_in_bytes": 1500 * _MIB,
                        "created_at": "2026-12-01T00:00:00Z",
                        "last_accessed_at": "2026-12-01T00:00:00Z",
                    },
                ],
            }
        ]
        deleted_ids: List[int] = []

        def fake_run(cmd: Sequence[str]) -> subprocess.CompletedProcess:
            cmd_list = list(cmd)
            if "--slurp" in cmd_list:
                return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_pages), stderr="")
            if cmd_list[:4] == ["gh", "api", "--method", "DELETE"]:
                cache_id = int(cmd_list[-1].rsplit("/", 1)[1])
                deleted_ids.append(cache_id)
                if cache_id == 2:
                    return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="gh: Not Found (HTTP 404)")
                return subprocess.CompletedProcess(cmd_list, 0, stdout="", stderr="")
            raise AssertionError(f"Unexpected command: {cmd_list}")

        with tempfile.TemporaryDirectory() as tmp:
            summary = Path(tmp) / "summary.md"
            rc = main(["--repo", "AppEvol/agents-term", "--summary-file", str(summary)], now=now, run_cmd=fake_run)
            self.assertEqual(rc, 0)
            self.assertEqual(deleted_ids, [1, 2])
            md = summary.read_text(encoding="utf-8")
            self.assertIn("CI Cache Cleanup (Applied)", md)
            self.assertIn("100.0 MiB freed", md)
            self.assertIn("Skipped (already evicted / HTTP 404):** 1", md)
            self.assertIn("`gradle-dependencies-v1`", md)

            deleted_ids.clear()
            dry_summary = Path(tmp) / "dry_summary.md"
            rc_dry = main(
                ["--repo", "AppEvol/agents-term", "--dry-run", "--summary-file", str(dry_summary)],
                now=now,
                run_cmd=fake_run,
            )
            self.assertEqual(rc_dry, 0)
            self.assertEqual(deleted_ids, [])
            dry_md = dry_summary.read_text(encoding="utf-8")
            self.assertIn("CI Cache Cleanup (Dry run)", dry_md)
            self.assertIn("300.0 MiB to free", dry_md)

            def fake_run_fail(cmd: Sequence[str]) -> subprocess.CompletedProcess:
                cmd_list = list(cmd)
                if "--slurp" in cmd_list:
                    return subprocess.CompletedProcess(cmd_list, 0, stdout=json.dumps(api_pages), stderr="")
                if cmd_list[:4] == ["gh", "api", "--method", "DELETE"]:
                    return subprocess.CompletedProcess(cmd_list, 1, stdout="", stderr="gh: Forbidden (HTTP 403)")
                raise AssertionError(f"Unexpected command: {cmd_list}")

            fail_summary = Path(tmp) / "fail_summary.md"
            rc_fail = main(
                ["--repo", "AppEvol/agents-term", "--summary-file", str(fail_summary)],
                now=now,
                run_cmd=fake_run_fail,
            )
            self.assertEqual(rc_fail, 1)
            fail_md = fail_summary.read_text(encoding="utf-8")
            self.assertIn("Failed deletions:** 2", fail_md)
            self.assertIn("HTTP 403", fail_md)

    def test_cli_help_and_validation(self) -> None:
        env = dict(os.environ)
        env.pop("GITHUB_REPOSITORY", None)
        env.pop("GH_REPO", None)
        proc = subprocess.run(
            [sys.executable, "-m", "infra", "prune-ci-caches", "--help"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        for flag in ("--repo", "--dry-run", "--keep-gradle-home", "--keep-baseline-profiles", "--stale-hours"):
            self.assertIn(flag, proc.stdout)

        proc_missing = subprocess.run(
            [sys.executable, "-m", "infra", "prune-ci-caches"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc_missing.returncode, 2)
        self.assertIn("--repo or GITHUB_REPOSITORY is required", proc_missing.stderr)

        proc_bad = subprocess.run(
            [
                sys.executable,
                "-m",
                "infra",
                "prune-ci-caches",
                "--repo",
                "AppEvol/agents-term",
                "--keep-gradle-home",
                "0",
            ],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            env=env,
            check=False,
        )
        self.assertEqual(proc_bad.returncode, 2)
        self.assertIn("--keep-gradle-home must be >= 1", proc_bad.stderr)


if __name__ == "__main__":
    unittest.main()
