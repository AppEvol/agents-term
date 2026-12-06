"""Unit tests for CI release, build, and helper scripts under scripts/ci/."""

from __future__ import annotations

import json
import os
import shutil
import stat
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path
from typing import Dict, List

REPO_ROOT = Path(__file__).resolve().parents[2]
CI_SCRIPTS = REPO_ROOT / "scripts" / "ci"


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _create_dist_files(workdir: Path) -> None:
    dist = workdir / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    (dist / "app-debug.apk").write_bytes(b"fake-apk")
    for name in (
        "agentsterm-daemon-linux-x86_64",
        "agentsterm-daemon-linux-x86_64.sha256",
        "agentsterm-daemon-linux-aarch64",
        "agentsterm-daemon-linux-aarch64.sha256",
    ):
        (dist / name).write_bytes(b"fake-asset")


def _repo_version_setting(key: str) -> str:
    """Read ``key=<value>`` from the repo-root VERSION file."""
    for line in (REPO_ROOT / "VERSION").read_text(encoding="utf-8").splitlines():
        name, sep, value = line.partition("=")
        if sep and name.strip() == key:
            return value.strip()
    raise AssertionError(f"VERSION has no {key}= line")


class ReleaseAndBuildScriptsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-ci-scripts-"))
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.log_file = self.tmp / "invocations.jsonl"
        self.signing_key_path = self.tmp / "release-signing.pem"
        self.signing_pub_path = self.tmp / "release-signing.pub"
        subprocess.run(
            [
                "python3",
                str(REPO_ROOT / "scripts" / "release_signing.py"),
                "keygen",
                "--out",
                str(self.signing_key_path),
                "--pub-out",
                str(self.signing_pub_path),
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        self.signing_key_pem = self.signing_key_path.read_text(encoding="utf-8")

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _install_fake_gh(
        self,
        *,
        existing_tags: List[str],
        existing_release_views: List[str],
        existing_official_tags: List[str] | None = None,
        latest_ref_exists: bool = True,
        official_ref_exists: bool | None = None,
    ) -> None:
        official_set = set(existing_official_tags or [])
        releases_text = "\n".join(f"{tag}\t{'true' if tag in official_set else 'false'}" for tag in existing_tags)
        views_json = json.dumps(existing_release_views)
        has_official_ref = (
            ("official" in existing_release_views) if official_ref_exists is None else official_ref_exists
        )
        _write_executable(
            self.fake_bin / "gh",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, sys
                args = sys.argv[1:]
                with open({str(self.log_file)!r}, "a", encoding="utf-8") as fh:
                    fh.write(json.dumps(args) + "\\n")

                if args[:1] == ["api"] and len(args) >= 2:
                    endpoint = args[1]
                    if "releases?per_page=100" in endpoint:
                        if {releases_text!r}:
                            print({releases_text!r})
                        sys.exit(0)
                    if endpoint.endswith("/git/ref/tags/latest"):
                        sys.exit(0 if {latest_ref_exists!r} else 1)
                    if endpoint.endswith("/git/refs/tags/latest"):
                        sys.exit(0)
                    if endpoint.endswith("/git/ref/tags/official"):
                        sys.exit(0 if {has_official_ref!r} else 1)
                    if endpoint.endswith("/git/refs/tags/official"):
                        sys.exit(0)
                    if endpoint.endswith("/git/refs"):
                        sys.exit(0)

                if args[:2] == ["release", "view"] and len(args) >= 3:
                    tag = args[2]
                    sys.exit(0 if tag in {views_json} else 1)

                sys.exit(0)
                """
            ),
        )

    def _read_invocations(self) -> List[List[str]]:
        if not self.log_file.exists():
            return []
        return [json.loads(line) for line in self.log_file.read_text(encoding="utf-8").splitlines() if line]

    def _base_env(self, **extra: str) -> Dict[str, str]:
        # OFFICIAL_RELEASE defaults to a series no test publishes, so tests publish
        # debug-only releases unless they opt in.
        return {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "OFFICIAL_RELEASE": "0.0",
            **extra,
        }

    def _write_version_file(self, content: str) -> Path:
        path = self.tmp / "VERSION"
        path.write_text(content, encoding="utf-8")
        return path

    def _run_ci_script(self, name: str, *args: str, **env: str) -> subprocess.CompletedProcess:
        full_env = self._base_env(**env)
        for key in ("APP_MAJOR_MINOR", "OFFICIAL_RELEASE", "VERSION_FILE"):
            if key not in env:
                full_env.pop(key, None)
        return subprocess.run(
            [str(CI_SCRIPTS / name), *args],
            cwd=self.work,
            env=full_env,
            capture_output=True,
            text=True,
        )

    def test_publish_newest_versioned_release_updates_latest(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["latest", "v0.3.285-aaaaaaa", "v0.3.286-bbbbbbb-preview", "v0.3.280-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        proc = subprocess.run(
            [str(CI_SCRIPTS / "publish_versioned_releases.sh")],
            cwd=self.work,
            env=self._base_env(
                APP_MAJOR_MINOR="0.3",
                GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
                GITHUB_RUN_ID="999",
                GITHUB_RUN_NUMBER="287",
                GITHUB_REPOSITORY="AppEvol/agents-term",
                DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
                RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:2] == ["release", "create"])
        self.assertEqual(create_call[2], "v0.3.287-1234567")
        self.assertIn("--latest", create_call)
        self.assertNotIn("--latest=false", create_call)
        self.assertIn("--notes-start-tag", create_call)
        self.assertEqual(create_call[create_call.index("--notes-start-tag") + 1], "v0.3.285-aaaaaaa")
        self.assertIn("dist/agentsterm-daemon-linux-x86_64.sha256.sig", create_call)
        self.assertIn("dist/agentsterm-daemon-linux-aarch64.sha256.sig", create_call)
        self.assertTrue((self.work / "dist" / "AgentsTerm-debug.apk").is_file())
        self.assertTrue((self.work / "dist" / "AgentsTerm-v0.3.287-1234567-debug.apk").is_file())
        self.assertTrue((self.work / "dist" / "agentsterm-daemon-linux-x86_64.sha256.sig").is_file())
        self.assertTrue((self.work / "dist" / "agentsterm-daemon-linux-aarch64.sha256.sig").is_file())

        patch_call = next(c for c in calls if c[:1] == ["api"] and "-X" in c and "PATCH" in c)
        self.assertEqual(patch_call[1], "repos/AppEvol/agents-term/git/refs/tags/latest")

        upload_latest = next(c for c in calls if c[:3] == ["release", "upload", "latest"])
        self.assertIn("--clobber", upload_latest)
        self.assertIn("dist/agentsterm-daemon-linux-x86_64.sha256.sig", upload_latest)
        self.assertIn("dist/agentsterm-daemon-linux-aarch64.sha256.sig", upload_latest)
        edit_latest = next(c for c in calls if c[:3] == ["release", "edit", "latest"])
        self.assertIn("--latest=false", edit_latest)

    def test_read_app_major_minor_uses_repo_version_and_validates_format(self) -> None:
        repo_version = _repo_version_setting("version")
        self.assertRegex(repo_version, r"^[0-9]+\.[0-9]+$")

        env = self._base_env()
        env.pop("APP_MAJOR_MINOR", None)
        env.pop("VERSION_FILE", None)
        proc = subprocess.run(
            [str(CI_SCRIPTS / "read_app_major_minor.sh")],
            cwd=self.work,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(proc.stdout.strip(), repo_version)

        override = subprocess.run(
            [str(CI_SCRIPTS / "read_app_major_minor.sh")],
            cwd=self.work,
            env=self._base_env(APP_MAJOR_MINOR="1.2"),
            capture_output=True,
            text=True,
        )
        self.assertEqual(override.returncode, 0, msg=override.stderr)
        self.assertEqual(override.stdout.strip(), "1.2")

        bad_file = self.tmp / "BAD_VERSION"
        bad_file.write_text("version=0.4.0\nofficial_release=0.4\n", encoding="utf-8")
        bad_env = self._base_env(VERSION_FILE=str(bad_file))
        bad_env.pop("APP_MAJOR_MINOR", None)
        bad_proc = subprocess.run(
            [str(CI_SCRIPTS / "read_app_major_minor.sh")],
            cwd=self.work,
            env=bad_env,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(bad_proc.returncode, 0)
        self.assertIn("Invalid version '0.4.0'", bad_proc.stderr)

        bad_override = self._run_ci_script("read_app_major_minor.sh", APP_MAJOR_MINOR="1.2.3")
        self.assertNotEqual(bad_override.returncode, 0)
        self.assertIn("Invalid APP_MAJOR_MINOR", bad_override.stderr)

    def test_read_version_file_parses_settings_and_rejects_malformed_files(self) -> None:
        good = self._write_version_file("# comment\n\nversion = 1.12\nofficial_release=1.9\n")
        for key, expected in (("version", "1.12"), ("official_release", "1.9")):
            with self.subTest(key=key):
                proc = self._run_ci_script("read_version_file.sh", key, VERSION_FILE=str(good))
                self.assertEqual(proc.returncode, 0, msg=proc.stderr)
                self.assertEqual(proc.stdout.strip(), expected)

        cases = {
            "old single-line format": ("0.4\n", "version", "has no 'version="),
            "missing official_release": ("version=0.4\n", "official_release", "has no 'official_release="),
            "duplicate key": ("version=0.4\nversion=0.5\n", "version", "more than once"),
            "commented out": ("# version=0.4\n", "version", "has no 'version="),
            "not major.minor": ("version=0.4\nofficial_release=v0.4\n", "official_release", "Invalid official_release"),
        }
        for label, (content, key, message) in cases.items():
            with self.subTest(label):
                proc = self._run_ci_script(
                    "read_version_file.sh", key, VERSION_FILE=str(self._write_version_file(content))
                )
                self.assertNotEqual(proc.returncode, 0)
                self.assertIn(message, proc.stderr)

        unknown = self._run_ci_script("read_version_file.sh", "bogus", VERSION_FILE=str(good))
        self.assertNotEqual(unknown.returncode, 0)
        self.assertIn("Unknown VERSION key", unknown.stderr)

    def test_repo_version_file_is_valid(self) -> None:
        proc = self._run_ci_script("is_official_release_build.sh")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        expected = _repo_version_setting("version") == _repo_version_setting("official_release")
        self.assertEqual(proc.stdout.strip(), "true" if expected else "false")

    def test_is_official_release_build_compares_the_two_settings(self) -> None:
        cases = {
            ("0.4", "0.4"): "true",
            ("0.5", "0.4"): "false",
            ("1.0", "0.9"): "false",
            # Numeric, not lexical: 0.10 is after 0.9.
            ("0.10", "0.9"): "false",
            ("0.10", "0.10"): "true",
        }
        for (version, official), expected in cases.items():
            with self.subTest(version=version, official=official):
                path = self._write_version_file(f"version={version}\nofficial_release={official}\n")
                proc = self._run_ci_script("is_official_release_build.sh", VERSION_FILE=str(path))
                self.assertEqual(proc.returncode, 0, msg=proc.stderr)
                self.assertEqual(proc.stdout.strip(), expected)

        for version, official in (("0.4", "0.5"), ("0.9", "0.10"), ("0.9", "1.0")):
            with self.subTest(version=version, official=official, ahead=True):
                path = self._write_version_file(f"version={version}\nofficial_release={official}\n")
                proc = self._run_ci_script("is_official_release_build.sh", VERSION_FILE=str(path))
                self.assertNotEqual(proc.returncode, 0)
                self.assertIn("is ahead of version", proc.stderr)

        override = self._run_ci_script("is_official_release_build.sh", APP_MAJOR_MINOR="0.7", OFFICIAL_RELEASE="0.7")
        self.assertEqual(override.stdout.strip(), "true", msg=override.stderr)

    def _publish(self, **env: str) -> subprocess.CompletedProcess:
        return self._run_ci_script(
            "publish_versioned_releases.sh",
            GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
            GITHUB_RUN_ID="999",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
            RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
            **env,
        )

    def test_publish_official_series_attaches_release_apk_and_creates_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(existing_tags=["latest", "v0.4.700-aaaaaaa"], existing_release_views=["latest"])

        proc = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:3] == ["release", "create", "v0.4.702-1234567"])
        self.assertIn("dist/AgentsTerm-debug.apk", create_call)
        self.assertIn("dist/AgentsTerm-release.apk", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-release.apk", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-mapping.txt", create_call)
        self.assertIn(
            "releases/download/official/AgentsTerm-release.apk", create_call[create_call.index("--notes") + 1]
        )
        self.assertEqual((self.work / "dist" / "AgentsTerm-release.apk").read_bytes(), b"fake-release-apk")
        self.assertTrue((self.work / "dist" / "AgentsTerm-v0.4.702-1234567-mapping.txt").is_file())

        official_call = next(c for c in calls if c[:3] == ["release", "create", "official"])
        self.assertEqual(official_call[3:5], ["dist/AgentsTerm-release.apk", "dist/official-release-tag.txt"])
        self.assertIn("--latest=false", official_call)
        self.assertEqual(official_call[official_call.index("--target") + 1], "1234567890abcdef1234567890abcdef12345678")
        official_notes = official_call[official_call.index("--notes") + 1]
        self.assertNotIn("Verified Android debug APK", official_notes)
        self.assertIn("AgentsTerm-release.apk", official_notes)
        self.assertIn("official-release-tag.txt", official_notes)
        self.assertIn("Release APK E2E", official_notes)
        self.assertIn(".sha256.sig", official_notes)
        self.assertEqual(
            (self.work / "dist" / "official-release-tag.txt").read_text(encoding="utf-8"), "v0.4.702-1234567\n"
        )
        # The rolling latest alias keeps only the debug APK.
        upload_latest = next(c for c in calls if c[:3] == ["release", "upload", "latest"])
        self.assertNotIn("dist/AgentsTerm-release.apk", upload_latest)
        self.assertNotIn("dist/AgentsTerm-v0.4.702-1234567-mapping.txt", upload_latest)

    def test_publish_official_series_moves_existing_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.700-aaaaaaa"],
            existing_official_tags=["official", "v0.4.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=True,
        )

        proc = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        self.assertFalse([c for c in calls if c[:3] == ["release", "create", "official"]])
        ref_check_idx = next(
            i for i, c in enumerate(calls) if c[:2] == ["api", "repos/AppEvol/agents-term/git/ref/tags/official"]
        )
        patch_idx = next(
            i
            for i, c in enumerate(calls)
            if c[:2] == ["api", "repos/AppEvol/agents-term/git/refs/tags/official"] and "PATCH" in c
        )
        self.assertLess(ref_check_idx, patch_idx)
        upload = next(c for c in calls if c[:3] == ["release", "upload", "official"])
        self.assertIn("dist/official-release-tag.txt", upload)
        self.assertIn("--clobber", upload)
        edit = next(c for c in calls if c[:3] == ["release", "edit", "official"])
        self.assertEqual(edit[edit.index("--title") + 1], "AgentsTerm Official Release (v0.4.702-1234567)")
        self.assertIn("--latest=false", edit)
        edit_notes = edit[edit.index("--notes") + 1]
        self.assertNotIn("Verified Android debug APK", edit_notes)
        self.assertIn("official-release-tag.txt", edit_notes)
        self.assertIn("Release APK E2E", edit_notes)
        self.assertIn(".sha256.sig", edit_notes)

    def test_publish_official_series_fails_without_release_apk_or_mapping(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(existing_tags=["latest"], existing_release_views=["latest"])

        proc = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("dist/app-release.apk is missing", proc.stderr)
        self.assertFalse([c for c in self._read_invocations() if c[:1] == ["release"]])

        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        proc_no_mapping = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertNotEqual(proc_no_mapping.returncode, 0)
        self.assertIn("dist/mapping.txt is missing", proc_no_mapping.stderr)
        self.assertFalse([c for c in self._read_invocations() if c[:1] == ["release"]])

    def test_publish_out_of_order_official_build_does_not_move_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.705-aaaaaaa"],
            existing_official_tags=["official", "v0.4.705-aaaaaaa"],
            existing_release_views=["latest", "official"],
        )

        proc = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:3] == ["release", "create", "v0.4.702-1234567"])
        self.assertIn("dist/AgentsTerm-release.apk", create_call)
        self.assertFalse([c for c in calls if c[:2] in (["release", "upload"], ["release", "edit"])])

    def test_publish_official_advances_official_even_when_newer_debug_build_exists(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")

        # Case 1: first-time `official` creation when a newer 0.6 debug-only build already published.
        self._install_fake_gh(
            existing_tags=["latest", "v0.6.705-bbbbbbb"],
            existing_official_tags=[],
            existing_release_views=["latest"],
            official_ref_exists=False,
        )
        proc_create = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc_create.returncode, 0, msg=proc_create.stderr)

        calls = self._read_invocations()
        create_versioned = next(c for c in calls if c[:3] == ["release", "create", "v0.5.702-1234567"])
        self.assertIn("--latest=false", create_versioned)
        self.assertFalse(any(c[:3] == ["release", "upload", "latest"] for c in calls))
        create_official = next(c for c in calls if c[:3] == ["release", "create", "official"])
        self.assertEqual(create_official[3:5], ["dist/AgentsTerm-release.apk", "dist/official-release-tag.txt"])
        self.assertIn("--latest=false", create_official)

        # Case 2: advancing existing `official` from v0.5.700 -> v0.5.702 even when v0.6.705 debug exists.
        self.log_file.unlink()
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.6.705-bbbbbbb", "v0.5.700-aaaaaaa"],
            existing_official_tags=["official", "v0.5.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=True,
        )
        proc_advance = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc_advance.returncode, 0, msg=proc_advance.stderr)

        calls2 = self._read_invocations()
        self.assertFalse(any(c[:3] == ["release", "upload", "latest"] for c in calls2))
        self.assertTrue(
            any(c[:2] == ["api", "repos/AppEvol/agents-term/git/refs/tags/official"] and "PATCH" in c for c in calls2)
        )
        self.assertTrue(any(c[:3] == ["release", "upload", "official"] for c in calls2))
        self.assertTrue(any(c[:3] == ["release", "edit", "official"] for c in calls2))

    def test_publish_official_recreates_missing_official_git_tag(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.5.700-aaaaaaa"],
            existing_official_tags=["official", "v0.5.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=False,
        )

        proc = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        self.assertFalse(
            any(c[:2] == ["api", "repos/AppEvol/agents-term/git/refs/tags/official"] and "PATCH" in c for c in calls)
        )
        post_ref = next(c for c in calls if c[:2] == ["api", "repos/AppEvol/agents-term/git/refs"] and "POST" in c)
        self.assertIn("ref=refs/tags/official", post_ref)
        self.assertIn("sha=1234567890abcdef1234567890abcdef12345678", post_ref)
        self.assertTrue(any(c[:3] == ["release", "upload", "official"] for c in calls))
        self.assertTrue(any(c[:3] == ["release", "edit", "official"] for c in calls))

    def test_publish_non_official_series_stays_debug_only(self) -> None:
        _create_dist_files(self.work)
        # A stray release APK must not be published for a series that is not official.
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.700-aaaaaaa"], existing_release_views=["latest", "official"]
        )

        proc = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:3] == ["release", "create", "v0.5.702-1234567"])
        self.assertFalse([arg for arg in create_call if arg.endswith("-release.apk")])
        self.assertIn("releases/latest/download/AgentsTerm-debug.apk", create_call[create_call.index("--notes") + 1])
        self.assertFalse([c for c in calls if "official" in c[:3]])

    def test_publish_reads_repo_version_and_transitions_across_minor_bump(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["latest", "v0.3.615-aaaaaaa", "v0.3.613-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        repo_version = _repo_version_setting("version")
        env = self._base_env(
            GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
            GITHUB_RUN_ID="1001",
            GITHUB_RUN_NUMBER="616",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
            RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
        )
        env.pop("APP_MAJOR_MINOR", None)
        proc = subprocess.run(
            [str(CI_SCRIPTS / "publish_versioned_releases.sh")],
            cwd=self.work,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        expected_tag = f"v{repo_version}.616-1234567"
        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:2] == ["release", "create"])
        self.assertEqual(create_call[2], expected_tag)
        self.assertIn("--latest", create_call)
        self.assertNotIn("--latest=false", create_call)
        self.assertEqual(create_call[create_call.index("--notes-start-tag") + 1], "v0.3.615-aaaaaaa")
        self.assertTrue((self.work / "dist" / f"AgentsTerm-{expected_tag}-debug.apk").is_file())

    def test_publish_requires_matching_signing_key(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(existing_tags=[], existing_release_views=[])

        env = self._base_env(
            APP_MAJOR_MINOR="0.3",
            GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
            GITHUB_RUN_ID="999",
            GITHUB_RUN_NUMBER="287",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
        )
        env.pop("DAEMON_RELEASE_SIGNING_KEY", None)
        missing = subprocess.run(
            [str(CI_SCRIPTS / "publish_versioned_releases.sh")],
            cwd=self.work,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(missing.returncode, 0)
        self.assertIn("DAEMON_RELEASE_SIGNING_KEY", missing.stderr)

    def test_publish_older_rerun_skips_rolling_latest(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["v0.3.290-fffffff", "v0.3.285-aaaaaaa", "v0.3.280-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        proc = subprocess.run(
            [str(CI_SCRIPTS / "publish_versioned_releases.sh")],
            cwd=self.work,
            env=self._base_env(
                APP_MAJOR_MINOR="0.3",
                GITHUB_SHA="abcdef1234567890abcdef1234567890abcdef12",
                GITHUB_RUN_ID="998",
                GITHUB_RUN_NUMBER="287",
                GITHUB_REPOSITORY="AppEvol/agents-term",
                DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
                RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:2] == ["release", "create"])
        self.assertIn("--latest=false", create_call)
        self.assertEqual(create_call[create_call.index("--notes-start-tag") + 1], "v0.3.285-aaaaaaa")
        self.assertFalse(any(c[:3] == ["release", "upload", "latest"] for c in calls))
        self.assertFalse(any("-X" in c and "PATCH" in c for c in calls))

    def test_publish_existing_tag_uploads_and_edits(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["v0.3.287-1234567"],
            existing_release_views=["v0.3.287-1234567", "latest"],
        )

        proc = subprocess.run(
            [str(CI_SCRIPTS / "publish_versioned_releases.sh")],
            cwd=self.work,
            env=self._base_env(
                APP_MAJOR_MINOR="0.3",
                GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
                GITHUB_RUN_ID="1000",
                GITHUB_RUN_NUMBER="287",
                GITHUB_REPOSITORY="AppEvol/agents-term",
                DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
                RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)

        calls = self._read_invocations()
        self.assertFalse(any(c[:2] == ["release", "create"] for c in calls))
        self.assertTrue(any(c[:3] == ["release", "upload", "v0.3.287-1234567"] for c in calls))
        self.assertTrue(any(c[:3] == ["release", "edit", "v0.3.287-1234567"] for c in calls))

    def test_build_and_unit_test_sets_version_and_daemon_url(self) -> None:
        capture_file = self.tmp / "gradle_capture.json"
        _write_executable(
            self.fake_bin / "gradle",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, sys
                from pathlib import Path
                if ":app:testDebugUnitTest" in sys.argv:
                    reports = Path("android/app/build/test-results/testDebugUnitTest")
                    reports.mkdir(parents=True)
                    (reports / "TEST-Smoke.xml").write_text(
                        '<testsuite tests="1"><testcase classname="Smoke" name="run"/></testsuite>'
                    )
                with open({str(capture_file)!r}, "w", encoding="utf-8") as fh:
                    json.dump({{
                        "args": sys.argv[1:],
                        "APP_VERSION_NAME": os.environ.get("APP_VERSION_NAME"),
                        "AGENTSTERM_DAEMON_RELEASE_BASE_URL": os.environ.get("AGENTSTERM_DAEMON_RELEASE_BASE_URL"),
                        "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": os.environ.get(
                            "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"
                        ),
                    }}, fh)
                """
            ),
        )

        cases = [
            ("false", None, None),
            (
                "true",
                "https://github.com/AppEvol/agents-term/releases/download/v0.3.55-1234567",
                "v0.3.55-1234567",
            ),
        ]
        for pub_rel, expected_url, expected_tag in cases:
            with self.subTest(pub_rel=pub_rel):
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    APP_VERSION_CODE="55",
                    GITHUB_SHA_FULL="1234567890abcdef",
                    PUBLISH_RELEASE=pub_rel,
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                )
                env.pop("AGENTSTERM_DAEMON_RELEASE_BASE_URL", None)
                env.pop("AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG", None)
                proc = subprocess.run(
                    [str(CI_SCRIPTS / "build_and_unit_test.sh")],
                    cwd=self.work,
                    env=env,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(proc.returncode, 0, msg=proc.stderr)
                captured = json.loads(capture_file.read_text(encoding="utf-8"))
                self.assertEqual(captured["APP_VERSION_NAME"], "0.3.55-1234567")
                self.assertEqual(captured["AGENTSTERM_DAEMON_RELEASE_BASE_URL"], expected_url)
                self.assertEqual(captured["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"], expected_tag)
                self.assertIn(":app:testDebugUnitTest", captured["args"])

    def test_set_build_version_env_stage_and_stop_helpers(self) -> None:
        github_env = self.tmp / "github_env.txt"
        github_env.write_text("", encoding="utf-8")
        proc = subprocess.run(
            [str(CI_SCRIPTS / "set_build_version_env.sh")],
            env=self._base_env(
                APP_MAJOR_MINOR="0.3",
                GITHUB_SHA="feedface9999",
                GITHUB_RUN_NUMBER="101",
                GITHUB_ENV=str(github_env),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(
            github_env.read_text(encoding="utf-8").splitlines(),
            ["APP_VERSION_CODE=101", "APP_VERSION_NAME=0.3.101-feedfac"],
        )

        src = self.work / "dist-daemon" / "agentsterm-daemon-linux-x86_64"
        src.parent.mkdir(parents=True)
        src.write_bytes(b"binary")
        proc = subprocess.run(
            [str(CI_SCRIPTS / "stage_daemon_binary.sh")],
            cwd=self.work,
            env=self._base_env(),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        staged = self.work / "daemon/target/x86_64-unknown-linux-musl/release/agentsterm-daemon"
        self.assertEqual(staged.read_bytes(), b"binary")
        self.assertTrue(os.access(staged, os.X_OK))

        _write_executable(
            self.fake_bin / "docker",
            f'#!/usr/bin/env bash\necho "$@" >> "{self.log_file}"\n',
        )
        snap = self.tmp / "snapshot-dir"
        snap.mkdir()
        (snap / "marker").write_text("x", encoding="utf-8")
        proc = subprocess.run(
            [str(CI_SCRIPTS / "stop_docker_vm.sh")],
            env=self._base_env(SNAPSHOT_DIR=str(snap)),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertFalse(snap.exists())
        docker_log = self.log_file.read_text(encoding="utf-8")
        self.assertIn("logs agentsterm-ci-vm", docker_log)
        self.assertIn("rm -f agentsterm-ci-vm", docker_log)
        self.assertNotIn("cp ", docker_log)

        # With E2E_TRACE_DIR set, the daemon's traces are copied out of the stopped container
        # before it is removed.
        self.log_file.write_text("", encoding="utf-8")
        trace_dir = self.tmp / "vm traces"
        proc = subprocess.run(
            [str(CI_SCRIPTS / "stop_docker_vm.sh")],
            cwd=REPO_ROOT,
            env=self._base_env(E2E_TRACE_DIR=str(trace_dir)),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        docker_log = self.log_file.read_text(encoding="utf-8")
        kill = docker_log.index("kill agentsterm-ci-vm")
        copy = docker_log.index(f"cp agentsterm-ci-vm:/var/tmp/agentsterm-traces/. {trace_dir}")
        self.assertLess(kill, copy)
        self.assertLess(copy, docker_log.index("rm -f agentsterm-ci-vm"))

    def test_start_docker_vm_writes_github_output(self) -> None:
        fake_binary = self.work / "dist-daemon" / "agentsterm-daemon-linux-x86_64"
        fake_binary.parent.mkdir(parents=True)
        fake_binary.write_bytes(b"fake")

        start_vm = self.work / "e2e" / "docker-vm" / "start_vm.sh"
        start_vm.parent.mkdir(parents=True)
        start_vm_args = self.tmp / "start_vm_args.txt"
        start_vm.write_text(
            f"#!/usr/bin/env bash\necho \"$@\" >> '{start_vm_args}'\necho 'SNAPSHOT_DIR=/tmp/fake-snap'\n",
            encoding="utf-8",
        )

        github_output = self.tmp / "vm_output.txt"
        github_output.write_text("", encoding="utf-8")
        proc = subprocess.run(
            [str(CI_SCRIPTS / "start_docker_vm.sh")],
            cwd=self.work,
            env=self._base_env(GITHUB_OUTPUT=str(github_output)),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertTrue(os.access(fake_binary, os.X_OK))
        self.assertEqual(github_output.read_text(encoding="utf-8").strip(), "SNAPSHOT_DIR=/tmp/fake-snap")
        self.assertNotIn("--trace-dir", start_vm_args.read_text(encoding="utf-8"))

        # With E2E_TRACE_DIR set, the VM is told where to put the daemon's Perfetto traces.
        proc = subprocess.run(
            [str(CI_SCRIPTS / "start_docker_vm.sh")],
            cwd=self.work,
            env=self._base_env(GITHUB_OUTPUT=str(github_output), E2E_TRACE_DIR="/tmp/fake traces"),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertTrue(
            start_vm_args.read_text(encoding="utf-8").splitlines()[-1].endswith("--trace-dir /tmp/fake traces")
        )

    def test_wait_for_run_artifact_exponential_backoff_and_matching_id(self) -> None:
        responses_file = self.tmp / "artifact_responses.json"
        call_count_file = self.tmp / "gh_calls.txt"
        sleep_log = self.tmp / "sleeps.txt"

        _write_executable(
            self.fake_bin / "sleep",
            f'#!/usr/bin/env bash\necho "$1" >> "{sleep_log}"\n',
        )
        _write_executable(
            self.fake_bin / "gh",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, sys
                from pathlib import Path
                count_path = Path({str(call_count_file)!r})
                idx = int(count_path.read_text()) if count_path.exists() else 0
                count_path.write_text(str(idx + 1))
                responses = json.loads(Path({str(responses_file)!r}).read_text())
                item = responses[min(idx, len(responses) - 1)]
                if item is None:
                    sys.exit(1)
                print(json.dumps(item))
                """
            ),
        )

        # Case 1: visible immediately on attempt 1 -> zero sleeps.
        responses_file.write_text(
            json.dumps([{"artifacts": [{"id": 999, "name": "github-pages", "expired": False}]}]),
            encoding="utf-8",
        )
        proc = subprocess.run(
            [str(CI_SCRIPTS / "wait_for_run_artifact.sh")],
            cwd=self.work,
            env=self._base_env(
                GITHUB_REPOSITORY="AppEvol/agents-term",
                GITHUB_RUN_ID="12345",
                ARTIFACT_NAME="github-pages",
                EXPECTED_ARTIFACT_ID="999",
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertFalse(sleep_log.exists())
        self.assertEqual(call_count_file.read_text(encoding="utf-8"), "1")

        # Case 2: transient API failure, empty list, wrong/expired IDs -> exponential backoff until match.
        call_count_file.unlink()
        responses_file.write_text(
            json.dumps(
                [
                    None,
                    {"artifacts": []},
                    {"artifacts": [{"id": 111, "name": "github-pages", "expired": False}]},
                    {"artifacts": [{"id": 999, "name": "github-pages", "expired": True}]},
                    {"artifacts": [{"id": 999, "name": "github-pages", "expired": False}]},
                ]
            ),
            encoding="utf-8",
        )
        proc = subprocess.run(
            [str(CI_SCRIPTS / "wait_for_run_artifact.sh")],
            cwd=self.work,
            env=self._base_env(
                GITHUB_REPOSITORY="AppEvol/agents-term",
                GITHUB_RUN_ID="12345",
                ARTIFACT_NAME="github-pages",
                EXPECTED_ARTIFACT_ID="999",
                MAX_ATTEMPTS="6",
                INITIAL_DELAY_SECONDS="1",
                MAX_DELAY_SECONDS="4",
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(sleep_log.read_text(encoding="utf-8").splitlines(), ["1", "2", "4", "4"])
        self.assertEqual(call_count_file.read_text(encoding="utf-8"), "5")

        # Case 3: never appears -> fails clearly after MAX_ATTEMPTS.
        call_count_file.unlink()
        sleep_log.unlink()
        responses_file.write_text(json.dumps([{"artifacts": []}]), encoding="utf-8")
        proc = subprocess.run(
            [str(CI_SCRIPTS / "wait_for_run_artifact.sh")],
            cwd=self.work,
            env=self._base_env(
                GITHUB_REPOSITORY="AppEvol/agents-term",
                GITHUB_RUN_ID="12345",
                ARTIFACT_NAME="github-pages",
                EXPECTED_ARTIFACT_ID="999",
                MAX_ATTEMPTS="3",
                INITIAL_DELAY_SECONDS="1",
                MAX_DELAY_SECONDS="16",
            ),
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("after 3 attempts", proc.stderr)
        self.assertEqual(sleep_log.read_text(encoding="utf-8").splitlines(), ["1", "2"])

    def test_build_official_release_apk_passes_baseline_profile_and_verifies_apk(self) -> None:
        profile_dir = self.work / "baseline-profile"
        profile_dir.mkdir()
        (profile_dir / "baseline-prof.txt").write_text(
            "Lcom/appevol/agentsterm/MainActivity;\n",
            encoding="utf-8",
        )
        apk_path = self.work / "android/app/build/outputs/apk/release/app-release.apk"
        mapping_path = self.work / "android/app/build/outputs/mapping/release/mapping.txt"
        keystore_capture = self.tmp / "captured-keystore.bin"
        _write_executable(
            self.fake_bin / "gradle",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, sys, zipfile
                from pathlib import Path

                with open({str(self.log_file)!r}, "a", encoding="utf-8") as fh:
                    fh.write(json.dumps(sys.argv[1:]) + "\\n")
                keystore_path = Path(os.environ["KEYSTORE_PATH"])
                Path({str(keystore_capture)!r}).write_bytes(keystore_path.read_bytes())
                apk = Path({str(apk_path)!r})
                apk.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(apk, "w") as zf:
                    if os.environ.get("FAKE_OMIT_BASELINE_PROF") != "1":
                        zf.writestr("assets/dexopt/baseline.prof", b"compiled-profile-bytes")
                mapping = Path({str(mapping_path)!r})
                if os.environ.get("FAKE_OMIT_MAPPING") == "1":
                    if mapping.exists():
                        mapping.unlink()
                else:
                    mapping.parent.mkdir(parents=True, exist_ok=True)
                    mapping.write_text("com.appevol.agentsterm.MainActivity -> a.b:\\n", encoding="utf-8")
                """
            ),
        )
        _write_executable(
            self.fake_bin / "apksigner",
            textwrap.dedent(
                """\
                #!/usr/bin/env python3
                import os
                dn = "CN=Android Debug, O=Android, C=US" if os.environ.get("FAKE_DEBUG_CERT") == "1" else "CN=AgentsTerm, O=AppEvol"
                print("Verifies")
                print("Verified using v2 scheme (APK Signature Scheme v2): true")
                print(f"Signer #1 certificate DN: {dn}")
                print("Signer #1 certificate SHA-256 digest: deadbeef")
                """
            ),
        )
        _write_executable(
            self.fake_bin / "aapt2",
            textwrap.dedent(
                """\
                #!/usr/bin/env python3
                import os
                debuggable = "true" if os.environ.get("FAKE_DEBUGGABLE") == "1" else "false"
                print('N: android=http://schemas.android.com/apk/res/android (line=2)')
                print('  E: manifest (line=2)')
                print('    A: package="com.appevol.agentsterm" (Raw: "com.appevol.agentsterm")')
                print('    E: application (line=19)')
                print(f'      A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)={debuggable}')
                print('      E: activity (line=33)')
                print('        A: http://schemas.android.com/apk/res/android:name(0x01010003)="com.appevol.agentsterm.MainActivity"')
                print('        A: http://schemas.android.com/apk/res/android:exported(0x01010010)=true')
                """
            ),
        )
        runner_temp = self.tmp / "runner-temp"
        runner_temp.mkdir()
        env = self._base_env(
            APP_VERSION_CODE="42",
            GITHUB_SHA_FULL="abcdef1234567890",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            RUNNER_TEMP=str(runner_temp),
            RELEASE_KEYSTORE_BASE64="ZmFrZS1rZXlzdG9yZQ==",
            STORE_PASSWORD="store",
            KEY_PASSWORD="key",
            AGENTSTERM_BASELINE_PROFILE_DIR=str(profile_dir),
        )
        env.pop("ANDROID_HOME", None)
        env.pop("ANDROID_SDK_ROOT", None)
        proc = subprocess.run(
            [str(CI_SCRIPTS / "build_official_release_apk.sh")],
            cwd=self.work,
            env=env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        invocations = self._read_invocations()
        self.assertEqual(len(invocations), 1)
        self.assertIn(f"-Pagentsterm.baselineProfileDir={profile_dir}", invocations[0])
        self.assertIn("Verified packaged Baseline Profile", proc.stdout)
        self.assertIn("Verified release APK signature", proc.stdout)
        self.assertIn("Verified hardened release manifest", proc.stdout)
        self.assertIn("Verified R8 mapping file", proc.stdout)
        self.assertEqual(keystore_capture.read_bytes(), b"fake-keystore")
        self.assertFalse((runner_temp / "release-keystore.jks").exists())

        # Secret rotations with embedded spaces, tabs, CR, or LF must still decode cleanly.
        keystore_capture.unlink()
        proc_ws = subprocess.run(
            [str(CI_SCRIPTS / "build_official_release_apk.sh")],
            cwd=self.work,
            env={**env, "RELEASE_KEYSTORE_BASE64": "  ZmFr\tZS1r\r\nZXlz dG9yZQ== \r\n"},
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc_ws.returncode, 0, msg=proc_ws.stderr)
        self.assertEqual(keystore_capture.read_bytes(), b"fake-keystore")
        self.assertFalse((runner_temp / "release-keystore.jks").exists())

        # Each failure mode must fail the release build loudly.
        for extra_env, expected_err in (
            ({"FAKE_OMIT_BASELINE_PROF": "1"}, "missing assets/dexopt/baseline.prof"),
            ({"FAKE_DEBUG_CERT": "1"}, "Android Debug certificate"),
            ({"FAKE_DEBUGGABLE": "1"}, "debuggable=true"),
            ({"FAKE_OMIT_MAPPING": "1"}, "R8 mapping file is missing"),
        ):
            with self.subTest(extra_env=extra_env):
                proc_fail = subprocess.run(
                    [str(CI_SCRIPTS / "build_official_release_apk.sh")],
                    cwd=self.work,
                    env={**env, **extra_env},
                    capture_output=True,
                    text=True,
                )
                self.assertNotEqual(proc_fail.returncode, 0)
                self.assertIn(expected_err, proc_fail.stderr)


if __name__ == "__main__":
    unittest.main()
