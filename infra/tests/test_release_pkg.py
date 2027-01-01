"""Unit tests for infra.release.* and infra.runners.{rust_fuzz,docker_vm}."""

from __future__ import annotations

import hashlib
import io
import json
import os
import shutil
import stat
import subprocess
import sys
import tempfile
import textwrap
import unittest
from contextlib import ExitStack, contextmanager, redirect_stderr, redirect_stdout
from pathlib import Path
from typing import Any, Dict, Generator, List, Optional, Tuple
from unittest import mock

from infra import REPO_ROOT
from infra.release import build_android, build_daemon, publish, version
from infra.runners import docker_vm, rust_fuzz


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


DEFAULT_DAEMON_BUILD_HASH = "0123456789abcdef0123456789abcdef01234567"


def _create_dist_files(workdir: Path, *, build_hash: str = DEFAULT_DAEMON_BUILD_HASH) -> None:
    dist = workdir / "dist"
    dist.mkdir(parents=True, exist_ok=True)
    (dist / "app-debug.apk").write_bytes(b"fake-apk")
    for name in (
        "agentsterm-daemon-linux-x86_64",
        "agentsterm-daemon-linux-aarch64",
    ):
        binary_bytes = f"fake-daemon-{name}\nAGENTSTERM_BUILD_HASH_V1:{build_hash}:END\n".encode()
        (dist / name).write_bytes(binary_bytes)
        digest = hashlib.sha256(binary_bytes).hexdigest()
        (dist / f"{name}.sha256").write_text(f"{digest}  {name}\n", encoding="utf-8")


def _repo_version_setting(key: str) -> str:
    """Read ``key=<value>`` from the repo-root VERSION file."""
    for line in (REPO_ROOT / "VERSION").read_text(encoding="utf-8").splitlines():
        name, sep, value = line.partition("=")
        if sep and name.strip() == key:
            return value.strip()
    raise AssertionError(f"VERSION has no {key}= line")


@contextmanager
def _chdir(path: Path) -> Generator[None, None, None]:
    prev = Path.cwd()
    os.chdir(path)
    try:
        yield
    finally:
        os.chdir(prev)


def _run_in_process(
    func: Any,
    argv: Optional[List[str]],
    *,
    cwd: Path,
    env: Dict[str, str],
) -> Tuple[int, str, str]:
    stdout_buf = io.StringIO()
    stderr_buf = io.StringIO()
    with ExitStack() as stack:
        stack.enter_context(mock.patch.dict(os.environ, env, clear=True))
        stack.enter_context(_chdir(cwd))
        stack.enter_context(redirect_stdout(stdout_buf))
        stack.enter_context(redirect_stderr(stderr_buf))
        rc = int(func(argv))
    return rc, stdout_buf.getvalue(), stderr_buf.getvalue()


class ReleaseVersionTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-version-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def _write_version_file(self, content: str) -> Path:
        path = self.tmp / "VERSION"
        path.write_text(content, encoding="utf-8")
        return path

    def test_read_app_major_minor_uses_repo_version_and_validates_format(self) -> None:
        repo_version = _repo_version_setting("version")
        self.assertRegex(repo_version, r"^[0-9]+\.[0-9]+$")
        self.assertEqual(version.read_app_major_minor(env={}), repo_version)
        self.assertEqual(version.read_app_major_minor(env={"APP_MAJOR_MINOR": "1.2"}), "1.2")

        bad_file = self.tmp / "BAD_VERSION"
        bad_file.write_text("version=0.4.0\nofficial_release=0.4\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Invalid version '0.4.0'"):
            version.read_app_major_minor(env={"VERSION_FILE": str(bad_file)})

        with self.assertRaisesRegex(ValueError, "Invalid APP_MAJOR_MINOR"):
            version.read_app_major_minor(env={"APP_MAJOR_MINOR": "1.2.3"})

    def test_read_version_file_parses_settings_and_rejects_malformed_files(self) -> None:
        good = self._write_version_file("# comment\n\nversion = 1.12\nofficial_release=1.9\n")
        for key, expected in (("version", "1.12"), ("official_release", "1.9")):
            with self.subTest(key=key):
                self.assertEqual(version.read_version_setting(key, version_file=good), expected)

        cases = {
            "old single-line format": ("0.4\n", "version", "has no 'version="),
            "missing official_release": ("version=0.4\n", "official_release", "has no 'official_release="),
            "duplicate key": ("version=0.4\nversion=0.5\n", "version", "more than once"),
            "commented out": ("# version=0.4\n", "version", "has no 'version="),
            "not major.minor": ("version=0.4\nofficial_release=v0.4\n", "official_release", "Invalid official_release"),
        }
        for label, (content, key, message) in cases.items():
            with self.subTest(label), self.assertRaisesRegex(ValueError, message):
                version.read_version_setting(key, version_file=self._write_version_file(content))

        with self.assertRaisesRegex(ValueError, "Unknown VERSION key"):
            version.read_version_setting("bogus", version_file=good)

        with self.assertRaises(FileNotFoundError):
            version.read_version_setting("version", version_file=self.tmp / "MISSING")

    def test_repo_version_file_is_valid(self) -> None:
        expected = _repo_version_setting("version") == _repo_version_setting("official_release")
        self.assertEqual(version.is_official_release_build(env={}), expected)

    def test_is_official_release_build_compares_the_two_settings(self) -> None:
        cases = {
            ("0.4", "0.4"): True,
            ("0.5", "0.4"): False,
            ("1.0", "0.9"): False,
            # Numeric, not lexical: 0.10 is after 0.9.
            ("0.10", "0.9"): False,
            ("0.10", "0.10"): True,
        }
        for (ver, official), expected in cases.items():
            with self.subTest(version=ver, official=official):
                path = self._write_version_file(f"version={ver}\nofficial_release={official}\n")
                self.assertEqual(version.is_official_release_build(env={}, version_file=path), expected)

        for ver, official in (("0.4", "0.5"), ("0.9", "0.10"), ("0.9", "1.0")):
            with self.subTest(version=ver, official=official, ahead=True):
                path = self._write_version_file(f"version={ver}\nofficial_release={official}\n")
                with self.assertRaisesRegex(ValueError, "is ahead of version"):
                    version.is_official_release_build(env={}, version_file=path)

        self.assertTrue(version.is_official_release_build(env={"APP_MAJOR_MINOR": "0.7", "OFFICIAL_RELEASE": "0.7"}))
        with self.assertRaisesRegex(ValueError, "Invalid OFFICIAL_RELEASE"):
            version.is_official_release_build(env={"APP_MAJOR_MINOR": "0.7", "OFFICIAL_RELEASE": "v0.7"})

    def test_is_official_release_main_stdout_and_github_output(self) -> None:
        vf = self._write_version_file("version=0.5\nofficial_release=0.5\n")
        gh_out = self.tmp / "github_output.txt"
        rc, out, err = _run_in_process(
            version.is_official_release_main,
            ["--github-output", "--version-file", str(vf)],
            cwd=self.tmp,
            env={"GITHUB_OUTPUT": str(gh_out)},
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(out.strip(), "true")
        self.assertEqual(gh_out.read_text(encoding="utf-8").splitlines(), ["official=true"])

        # Missing GITHUB_OUTPUT fails when --github-output is passed.
        rc_missing, _out, err_missing = _run_in_process(
            version.is_official_release_main,
            ["--github-output", "--version-file", str(vf)],
            cwd=self.tmp,
            env={},
        )
        self.assertEqual(rc_missing, 1)
        self.assertIn("GITHUB_OUTPUT is required", err_missing)

        # Ahead official_release fails cleanly with exit 1.
        ahead_vf = self._write_version_file("version=0.4\nofficial_release=0.5\n")
        rc_ahead, _out, err_ahead = _run_in_process(
            version.is_official_release_main,
            ["--version-file", str(ahead_vf)],
            cwd=self.tmp,
            env={},
        )
        self.assertEqual(rc_ahead, 1)
        self.assertIn("is ahead of version", err_ahead)

    def test_format_app_version_and_set_build_version_env_main(self) -> None:
        self.assertEqual(version.format_app_version("0.3", "101", "feedface9999"), "0.3.101-feedfac")

        for extra_env in ({}, {"PUBLISH_RELEASE": "true"}):
            with self.subTest(extra_env=extra_env):
                github_env = self.tmp / "github_env.txt"
                github_env.write_text("", encoding="utf-8")
                rc, _out, err = _run_in_process(
                    version.set_build_version_env_main,
                    [],
                    cwd=self.tmp,
                    env={
                        "APP_MAJOR_MINOR": "0.3",
                        "GITHUB_SHA": "feedface9999",
                        "GITHUB_RUN_NUMBER": "101",
                        "GITHUB_ENV": str(github_env),
                        **extra_env,
                    },
                )
                self.assertEqual(rc, 0, msg=err)
                self.assertEqual(
                    github_env.read_text(encoding="utf-8").splitlines(),
                    ["APP_VERSION_CODE=101", "APP_VERSION_NAME=0.3.101-feedfac"],
                )

        # Non-publishing builds skip per-run version env so Gradle keeps stable cache defaults.
        github_env_nonpub = self.tmp / "github_env_nonpub.txt"
        github_env_nonpub.write_text("", encoding="utf-8")
        rc_nonpub, out_nonpub, err_nonpub = _run_in_process(
            version.set_build_version_env_main,
            [],
            cwd=self.tmp,
            env={
                "APP_MAJOR_MINOR": "0.3",
                "PUBLISH_RELEASE": "false",
                "GITHUB_ENV": str(github_env_nonpub),
            },
        )
        self.assertEqual(rc_nonpub, 0, msg=err_nonpub)
        self.assertEqual(github_env_nonpub.read_text(encoding="utf-8"), "")
        self.assertIn("0.3", out_nonpub)

        github_env_missing = self.tmp / "github_env_missing.txt"
        github_env_missing.write_text("", encoding="utf-8")
        rc_missing, _out, err_missing = _run_in_process(
            version.set_build_version_env_main,
            [],
            cwd=self.tmp,
            env={"APP_MAJOR_MINOR": "0.3", "GITHUB_RUN_NUMBER": "101", "GITHUB_ENV": str(github_env_missing)},
        )
        self.assertEqual(rc_missing, 1)
        self.assertIn("GITHUB_SHA is required", err_missing)


class PublishReleasesTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-publish-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.log_file = self.tmp / "invocations.jsonl"
        self.signing_key_path = self.tmp / "release-signing.pem"
        self.signing_pub_path = self.tmp / "release-signing.pub"
        subprocess.run(
            [
                sys.executable,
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
        self.build_hash_script = self.tmp / "daemon_build_hash.py"
        self.build_hash_script.write_text(f"print({DEFAULT_DAEMON_BUILD_HASH!r})\n", encoding="utf-8")

    def _install_fake_gh(
        self,
        *,
        existing_tags: List[str],
        existing_release_views: List[str],
        existing_official_tags: Optional[List[str]] = None,
        latest_ref_exists: bool = True,
        official_ref_exists: Optional[bool] = None,
    ) -> None:
        official_set = set(existing_official_tags or [])
        releases_payload = [
            {
                "tag_name": tag,
                "draft": False,
                "assets": [{"name": "AgentsTerm-release.apk"}] if tag in official_set else [],
            }
            for tag in existing_tags
        ]
        releases_json = json.dumps(releases_payload)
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
                    endpoint = args[-1]
                    if "releases?per_page=100" in endpoint:
                        if "--paginate" in args and "--slurp" in args:
                            print(json.dumps([json.loads({releases_json!r})]))
                        else:
                            print({releases_json!r})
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
        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "OFFICIAL_RELEASE": "0.0",
            **extra,
        }
        for key in ("APP_MAJOR_MINOR", "VERSION_FILE"):
            if key not in extra:
                env.pop(key, None)
        return env

    def _publish(self, **extra: str) -> Tuple[int, str, str]:
        defaults = {
            "GITHUB_SHA": "1234567890abcdef1234567890abcdef12345678",
            "GITHUB_RUN_ID": "999",
            "GITHUB_REPOSITORY": "AppEvol/agents-term",
            "DAEMON_BUILD_HASH_SCRIPT": str(self.build_hash_script),
            "DAEMON_RELEASE_SIGNING_KEY": self.signing_key_pem,
            "RELEASE_SIGNING_PUBKEY_FILE": str(self.signing_pub_path),
        }
        defaults.update(extra)
        env = self._base_env(**defaults)
        return _run_in_process(publish.main, [], cwd=self.work, env=env)

    def test_compute_release_position_edge_cases(self) -> None:
        is_newest, is_newest_official, prev_tag = publish.compute_release_position(
            [
                ("latest", False),
                ("v0.3.285-aaaaaaa", False),
                ("v0.3.286-bbbbbbb-preview", False),
                ("v0.3.280-1111111", True),
            ],
            287,
        )
        self.assertTrue(is_newest)
        self.assertTrue(is_newest_official)
        self.assertEqual(prev_tag, "v0.3.285-aaaaaaa")

    def test_publish_newest_versioned_release_updates_latest(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["latest", "v0.3.285-aaaaaaa", "v0.3.286-bbbbbbb-preview", "v0.3.280-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.3", GITHUB_RUN_NUMBER="287")
        self.assertEqual(rc, 0, msg=err)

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
        self.assertTrue((self.work / "dist" / "AgentsTerm-debug.apk.sha256").is_file())
        self.assertTrue((self.work / "dist" / "AgentsTerm-v0.3.287-1234567-debug.apk").is_file())
        self.assertTrue((self.work / "dist" / "AgentsTerm-v0.3.287-1234567-debug.apk.sha256").is_file())
        expected_debug_sha = hashlib.sha256(b"fake-apk").hexdigest()
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-debug.apk.sha256").read_text(encoding="utf-8"),
            f"{expected_debug_sha}  AgentsTerm-debug.apk\n",
        )
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-v0.3.287-1234567-debug.apk.sha256").read_text(encoding="utf-8"),
            f"{expected_debug_sha}  AgentsTerm-v0.3.287-1234567-debug.apk\n",
        )
        self.assertIn("dist/AgentsTerm-debug.apk.sha256", create_call)
        self.assertIn("dist/AgentsTerm-v0.3.287-1234567-debug.apk.sha256", create_call)
        self.assertTrue((self.work / "dist" / "agentsterm-daemon-linux-x86_64.sha256.sig").is_file())
        self.assertTrue((self.work / "dist" / "agentsterm-daemon-linux-aarch64.sha256.sig").is_file())

        patch_call = next(c for c in calls if c[:1] == ["api"] and "-X" in c and "PATCH" in c)
        self.assertEqual(patch_call[1], "repos/AppEvol/agents-term/git/refs/tags/latest")

        upload_latest = next(c for c in calls if c[:3] == ["release", "upload", "latest"])
        self.assertIn("--clobber", upload_latest)
        self.assertIn("dist/AgentsTerm-debug.apk.sha256", upload_latest)
        self.assertIn("dist/agentsterm-daemon-linux-x86_64.sha256.sig", upload_latest)
        self.assertIn("dist/agentsterm-daemon-linux-aarch64.sha256.sig", upload_latest)
        edit_latest = next(c for c in calls if c[:3] == ["release", "edit", "latest"])
        self.assertIn("--latest=false", edit_latest)

    def test_publish_official_series_attaches_release_apk_and_creates_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(existing_tags=["latest", "v0.4.700-aaaaaaa"], existing_release_views=["latest"])
        github_output = self.tmp / "github-output.txt"

        rc, _out, err = self._publish(
            APP_MAJOR_MINOR="0.4",
            OFFICIAL_RELEASE="0.4",
            GITHUB_RUN_NUMBER="702",
            GITHUB_OUTPUT=str(github_output),
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(
            github_output.read_text(encoding="utf-8").splitlines(),
            ["is_newest_official=true", "release_tag=v0.4.702-1234567"],
        )

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:3] == ["release", "create", "v0.4.702-1234567"])
        self.assertIn("dist/AgentsTerm-debug.apk", create_call)
        self.assertIn("dist/AgentsTerm-debug.apk.sha256", create_call)
        self.assertIn("dist/AgentsTerm-release.apk", create_call)
        self.assertIn("dist/AgentsTerm-release.apk.sha256", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-release.apk", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-release.apk.sha256", create_call)
        self.assertIn("dist/AgentsTerm-release.aab", create_call)
        self.assertIn("dist/AgentsTerm-release.aab.sha256", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-release.aab", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-release.aab.sha256", create_call)
        self.assertIn("dist/AgentsTerm-v0.4.702-1234567-mapping.txt", create_call)
        self.assertIn(
            "releases/download/official/AgentsTerm-release.apk", create_call[create_call.index("--notes") + 1]
        )
        self.assertEqual((self.work / "dist" / "AgentsTerm-release.apk").read_bytes(), b"fake-release-apk")
        self.assertEqual((self.work / "dist" / "AgentsTerm-release.aab").read_bytes(), b"fake-release-aab")
        expected_rel_sha = hashlib.sha256(b"fake-release-apk").hexdigest()
        expected_aab_sha = hashlib.sha256(b"fake-release-aab").hexdigest()
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-release.apk.sha256").read_text(encoding="utf-8"),
            f"{expected_rel_sha}  AgentsTerm-release.apk\n",
        )
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-v0.4.702-1234567-release.apk.sha256").read_text(encoding="utf-8"),
            f"{expected_rel_sha}  AgentsTerm-v0.4.702-1234567-release.apk\n",
        )
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-release.aab.sha256").read_text(encoding="utf-8"),
            f"{expected_aab_sha}  AgentsTerm-release.aab\n",
        )
        self.assertEqual(
            (self.work / "dist" / "AgentsTerm-v0.4.702-1234567-release.aab.sha256").read_text(encoding="utf-8"),
            f"{expected_aab_sha}  AgentsTerm-v0.4.702-1234567-release.aab\n",
        )
        self.assertTrue((self.work / "dist" / "AgentsTerm-v0.4.702-1234567-mapping.txt").is_file())

        official_call = next(c for c in calls if c[:3] == ["release", "create", "official"])
        self.assertEqual(
            official_call[3:8],
            [
                "dist/AgentsTerm-release.apk",
                "dist/AgentsTerm-release.apk.sha256",
                "dist/AgentsTerm-release.aab",
                "dist/AgentsTerm-release.aab.sha256",
                "dist/official-release-tag.txt",
            ],
        )
        self.assertIn("--latest=false", official_call)
        self.assertEqual(official_call[official_call.index("--target") + 1], "1234567890abcdef1234567890abcdef12345678")
        official_notes = official_call[official_call.index("--notes") + 1]
        self.assertNotIn("Verified Android debug APK", official_notes)
        self.assertIn("AgentsTerm-release.apk", official_notes)
        self.assertIn("AgentsTerm-release.aab", official_notes)
        self.assertIn("official-release-tag.txt", official_notes)
        self.assertIn("Release APK E2E", official_notes)
        self.assertIn(".sha256.sig", official_notes)
        self.assertEqual(
            (self.work / "dist" / "official-release-tag.txt").read_text(encoding="utf-8"), "v0.4.702-1234567\n"
        )
        upload_latest = next(c for c in calls if c[:3] == ["release", "upload", "latest"])
        self.assertNotIn("dist/AgentsTerm-release.apk", upload_latest)
        self.assertNotIn("dist/AgentsTerm-release.aab", upload_latest)
        self.assertNotIn("dist/AgentsTerm-v0.4.702-1234567-mapping.txt", upload_latest)

    def test_publish_official_series_moves_existing_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.700-aaaaaaa"],
            existing_official_tags=["official", "v0.4.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=True,
        )

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc, 0, msg=err)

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
        self.assertIn("dist/AgentsTerm-release.apk.sha256", upload)
        self.assertIn("dist/AgentsTerm-release.aab", upload)
        self.assertIn("dist/AgentsTerm-release.aab.sha256", upload)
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

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertNotEqual(rc, 0)
        self.assertIn("dist/app-release.apk is missing", err)
        self.assertFalse([c for c in self._read_invocations() if c[:1] == ["release"]])

        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        rc_no_aab, _out, err_no_aab = self._publish(
            APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702"
        )
        self.assertNotEqual(rc_no_aab, 0)
        self.assertIn("dist/app-release.aab is missing", err_no_aab)
        self.assertFalse([c for c in self._read_invocations() if c[:1] == ["release"]])

        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        rc_no_mapping, _out, err_no_mapping = self._publish(
            APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702"
        )
        self.assertNotEqual(rc_no_mapping, 0)
        self.assertIn("dist/mapping.txt is missing", err_no_mapping)
        self.assertFalse([c for c in self._read_invocations() if c[:1] == ["release"]])

    def test_publish_out_of_order_official_build_does_not_move_official_alias(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.705-aaaaaaa"],
            existing_official_tags=["official", "v0.4.705-aaaaaaa"],
            existing_release_views=["latest", "official"],
        )

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.4", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc, 0, msg=err)

        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:3] == ["release", "create", "v0.4.702-1234567"])
        self.assertIn("dist/AgentsTerm-release.apk", create_call)
        self.assertIn("dist/AgentsTerm-release.aab", create_call)
        self.assertFalse([c for c in calls if c[:2] in (["release", "upload"], ["release", "edit"])])

    def test_publish_official_advances_official_even_when_newer_debug_build_exists(self) -> None:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")

        self._install_fake_gh(
            existing_tags=["latest", "v0.6.705-bbbbbbb"],
            existing_official_tags=[],
            existing_release_views=["latest"],
            official_ref_exists=False,
        )
        rc_create, _out, err = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc_create, 0, msg=err)

        calls = self._read_invocations()
        create_versioned = next(c for c in calls if c[:3] == ["release", "create", "v0.5.702-1234567"])
        self.assertIn("--latest=false", create_versioned)
        self.assertFalse(any(c[:3] == ["release", "upload", "latest"] for c in calls))
        create_official = next(c for c in calls if c[:3] == ["release", "create", "official"])
        self.assertEqual(
            create_official[3:8],
            [
                "dist/AgentsTerm-release.apk",
                "dist/AgentsTerm-release.apk.sha256",
                "dist/AgentsTerm-release.aab",
                "dist/AgentsTerm-release.aab.sha256",
                "dist/official-release-tag.txt",
            ],
        )
        self.assertIn("--latest=false", create_official)

        self.log_file.unlink()
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.6.705-bbbbbbb", "v0.5.700-aaaaaaa"],
            existing_official_tags=["official", "v0.5.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=True,
        )
        rc_advance, _out, err2 = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc_advance, 0, msg=err2)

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
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.5.700-aaaaaaa"],
            existing_official_tags=["official", "v0.5.700-aaaaaaa"],
            existing_release_views=["latest", "official"],
            official_ref_exists=False,
        )

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.5", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc, 0, msg=err)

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
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        self._install_fake_gh(
            existing_tags=["latest", "official", "v0.4.700-aaaaaaa"], existing_release_views=["latest", "official"]
        )

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc, 0, msg=err)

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
        rc, _out, err = self._publish(GITHUB_RUN_ID="1001", GITHUB_RUN_NUMBER="616")
        self.assertEqual(rc, 0, msg=err)

        expected_tag = f"v{repo_version}.616-1234567"
        calls = self._read_invocations()
        create_call = next(c for c in calls if c[:2] == ["release", "create"])
        self.assertEqual(create_call[2], expected_tag)
        self.assertIn("--latest", create_call)
        self.assertNotIn("--latest=false", create_call)
        self.assertEqual(create_call[create_call.index("--notes-start-tag") + 1], "v0.3.615-aaaaaaa")
        self.assertTrue((self.work / "dist" / f"AgentsTerm-{expected_tag}-debug.apk").is_file())

    def test_publish_paginates_releases_api_and_flattens_slurped_pages(self) -> None:
        slurped = json.dumps(
            [
                [{"tag_name": "v0.5.702-aaaaaaa", "draft": False, "assets": []}],
                [
                    {
                        "tag_name": "v0.5.710-bbbbbbb",
                        "draft": False,
                        "assets": [{"name": "AgentsTerm-release.apk"}],
                    },
                    {"tag_name": "v0.5.711-ccccccc", "draft": True, "assets": []},
                ],
            ]
        )
        self.assertEqual(
            publish._extract_existing_releases(slurped),
            [("v0.5.702-aaaaaaa", False), ("v0.5.710-bbbbbbb", True)],
        )

        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["latest", "v0.5.700-aaaaaaa"],
            existing_release_views=["latest"],
        )
        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.5", OFFICIAL_RELEASE="0.4", GITHUB_RUN_NUMBER="702")
        self.assertEqual(rc, 0, msg=err)
        api_call = next(c for c in self._read_invocations() if c[:1] == ["api"] and "releases?per_page=100" in c[-1])
        self.assertEqual(
            api_call[:4], ["api", "--paginate", "--slurp", "repos/AppEvol/agents-term/releases?per_page=100"]
        )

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
        rc, _out, err = _run_in_process(publish.main, [], cwd=self.work, env=env)
        self.assertNotEqual(rc, 0)
        self.assertIn("DAEMON_RELEASE_SIGNING_KEY", err)

    def test_publish_older_rerun_skips_rolling_latest(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["v0.3.290-fffffff", "v0.3.285-aaaaaaa", "v0.3.280-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        rc, _out, err = self._publish(
            APP_MAJOR_MINOR="0.3",
            GITHUB_SHA="abcdef1234567890abcdef1234567890abcdef12",
            GITHUB_RUN_ID="998",
            GITHUB_RUN_NUMBER="287",
        )
        self.assertEqual(rc, 0, msg=err)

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

        rc, _out, err = self._publish(APP_MAJOR_MINOR="0.3", GITHUB_RUN_ID="1000", GITHUB_RUN_NUMBER="287")
        self.assertEqual(rc, 0, msg=err)

        calls = self._read_invocations()
        self.assertFalse(any(c[:2] == ["release", "create"] for c in calls))
        self.assertTrue(any(c[:3] == ["release", "upload", "v0.3.287-1234567"] for c in calls))
        self.assertTrue(any(c[:3] == ["release", "edit", "v0.3.287-1234567"] for c in calls))

    def _run_publish_with_spy(
        self,
        *,
        hash_script_override: Optional[str] = None,
        hash_stdout: str = DEFAULT_DAEMON_BUILD_HASH,
        hash_rc: int = 0,
        hash_stderr: str = "",
    ) -> Tuple[int, str, str, List[List[str]]]:
        recorded: List[List[str]] = []

        def spy_run_cmd(
            cmd: Any,
            _env: Optional[Any],
        ) -> subprocess.CompletedProcess[str]:
            cmd_list = list(cmd)
            recorded.append(cmd_list)
            if len(cmd_list) >= 2 and cmd_list[1].endswith("daemon_build_hash.py"):
                return subprocess.CompletedProcess(cmd_list, hash_rc, f"{hash_stdout}\n", hash_stderr)
            if len(cmd_list) >= 3 and cmd_list[1].endswith("release_signing.py") and cmd_list[2] == "sign":
                return subprocess.CompletedProcess(cmd_list, 0, "", "")
            if cmd_list[:4] == ["api", "--paginate", "--slurp", "repos/AppEvol/agents-term/releases?per_page=100"]:
                return subprocess.CompletedProcess(cmd_list, 0, "[]", "")
            if cmd_list[:2] == ["gh", "api"] and "releases?per_page=100" in cmd_list[-1]:
                return subprocess.CompletedProcess(cmd_list, 0, "[[]]", "")
            if cmd_list[:3] == ["gh", "release", "view"]:
                return subprocess.CompletedProcess(cmd_list, 1, "", "not found")
            return subprocess.CompletedProcess(cmd_list, 0, "", "")

        env = self._base_env(
            APP_MAJOR_MINOR="0.3",
            GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
            GITHUB_RUN_ID="999",
            GITHUB_RUN_NUMBER="287",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
            RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
        )
        if hash_script_override is not None:
            env["DAEMON_BUILD_HASH_SCRIPT"] = hash_script_override
        else:
            env.pop("DAEMON_BUILD_HASH_SCRIPT", None)

        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with _chdir(self.work), redirect_stdout(stdout_buf), redirect_stderr(stderr_buf):
            rc = publish.publish_releases(env=env, run_cmd=spy_run_cmd)
        return rc, stdout_buf.getvalue(), stderr_buf.getvalue(), recorded

    def test_publish_verifies_daemon_binaries_before_signing_using_default_hash_script(self) -> None:
        _create_dist_files(self.work)
        rc, _out, err, recorded = self._run_publish_with_spy()
        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(recorded[0], [sys.executable, str(REPO_ROOT / "scripts" / "daemon_build_hash.py")])
        self.assertEqual(recorded[1][1], str(REPO_ROOT / "scripts" / "release_signing.py"))
        self.assertEqual(recorded[1][2], "sign")

    def test_publish_rejects_corrupted_daemon_binary_before_signing(self) -> None:
        self._install_fake_gh(existing_tags=[], existing_release_views=[])
        for target_name in ("agentsterm-daemon-linux-x86_64", "agentsterm-daemon-linux-aarch64"):
            with self.subTest(target_name=target_name):
                _create_dist_files(self.work)
                bin_path = self.work / "dist" / target_name
                bin_path.write_bytes(bin_path.read_bytes() + b"corrupted")

                rc, _out, err, recorded = self._run_publish_with_spy(hash_script_override=str(self.build_hash_script))
                self.assertEqual(rc, 1)
                self.assertIn("ERROR:", err)
                self.assertIn("checksum mismatch", err)
                self.assertIn(target_name, err)
                self.assertEqual(recorded, [])
                self.assertFalse((self.work / "dist" / "agentsterm-daemon-linux-x86_64.sha256.sig").exists())
                self.assertFalse((self.work / "dist" / "agentsterm-daemon-linux-aarch64.sha256.sig").exists())
                self.assertEqual(self._read_invocations(), [])

    def test_publish_rejects_malformed_or_missing_daemon_files_before_signing(self) -> None:
        cases = [
            ("missing_binary", "Missing daemon binary"),
            ("missing_checksum", "Missing daemon checksum file"),
            ("single_space", "Malformed daemon checksum file"),
            ("wrong_filename", "Malformed daemon checksum file"),
            ("extra_line", "Malformed daemon checksum file"),
            ("uppercase_hex", "Malformed daemon checksum file"),
            ("crlf", "Malformed daemon checksum file"),
        ]
        for case, expected_err in cases:
            with self.subTest(case=case):
                _create_dist_files(self.work)
                bin_path = self.work / "dist" / "agentsterm-daemon-linux-x86_64"
                sha_path = self.work / "dist" / "agentsterm-daemon-linux-x86_64.sha256"
                digest = hashlib.sha256(bin_path.read_bytes()).hexdigest()
                if case == "missing_binary":
                    bin_path.unlink()
                elif case == "missing_checksum":
                    sha_path.unlink()
                elif case == "single_space":
                    sha_path.write_text(f"{digest} agentsterm-daemon-linux-x86_64\n", encoding="utf-8")
                elif case == "wrong_filename":
                    sha_path.write_text(f"{digest}  agentsterm-daemon-linux-aarch64\n", encoding="utf-8")
                elif case == "extra_line":
                    sha_path.write_text(f"{digest}  agentsterm-daemon-linux-x86_64\nextra\n", encoding="utf-8")
                elif case == "uppercase_hex":
                    sha_path.write_text(f"{digest.upper()}  agentsterm-daemon-linux-x86_64\n", encoding="utf-8")
                elif case == "crlf":
                    sha_path.write_bytes(f"{digest}  agentsterm-daemon-linux-x86_64\r\n".encode())

                rc, _out, err, recorded = self._run_publish_with_spy(hash_script_override=str(self.build_hash_script))
                self.assertEqual(rc, 1)
                self.assertIn(expected_err, err)
                self.assertEqual(recorded, [])

    def test_publish_rejects_wrong_or_missing_build_hash_marker_before_signing(self) -> None:
        self._install_fake_gh(existing_tags=[], existing_release_views=[])
        stale_hash = "fedcba9876543210fedcba9876543210fedcba98"
        for target_name, content in (
            (
                "agentsterm-daemon-linux-x86_64",
                f"stale\nAGENTSTERM_BUILD_HASH_V1:{stale_hash}:END\n".encode(),
            ),
            (
                "agentsterm-daemon-linux-aarch64",
                b"binary-without-marker\n",
            ),
        ):
            with self.subTest(target_name=target_name):
                _create_dist_files(self.work)
                bin_path = self.work / "dist" / target_name
                bin_path.write_bytes(content)
                digest = hashlib.sha256(content).hexdigest()
                (self.work / "dist" / f"{target_name}.sha256").write_text(
                    f"{digest}  {target_name}\n",
                    encoding="utf-8",
                )

                rc, _out, err, recorded = self._run_publish_with_spy(hash_script_override=str(self.build_hash_script))
                self.assertEqual(rc, 1)
                self.assertIn("ERROR:", err)
                self.assertIn(f"AGENTSTERM_BUILD_HASH_V1:{DEFAULT_DAEMON_BUILD_HASH}:END", err)
                self.assertIn(target_name, err)
                self.assertEqual(len(recorded), 1)
                self.assertTrue(recorded[0][1].endswith("daemon_build_hash.py"))
                self.assertFalse((self.work / "dist" / "agentsterm-daemon-linux-x86_64.sha256.sig").exists())
                self.assertFalse((self.work / "dist" / "agentsterm-daemon-linux-aarch64.sha256.sig").exists())
                self.assertEqual(self._read_invocations(), [])

        # Script failure and malformed hash stdout also abort before signing.
        _create_dist_files(self.work)
        rc_fail, _out, err_fail, recorded_fail = self._run_publish_with_spy(
            hash_script_override=str(self.build_hash_script),
            hash_rc=2,
            hash_stderr="boom",
        )
        self.assertEqual(rc_fail, 1)
        self.assertIn("boom", err_fail)
        self.assertEqual(len(recorded_fail), 1)

        rc_bad, _out, err_bad, recorded_bad = self._run_publish_with_spy(
            hash_script_override=str(self.build_hash_script),
            hash_stdout="not-a-hash",
        )
        self.assertEqual(rc_bad, 1)
        self.assertIn("invalid build hash", err_bad)
        self.assertEqual(len(recorded_bad), 1)

    def test_is_transient_gh_error_classifies_retryable_vs_permanent_errors(self) -> None:
        transient_samples = [
            "HTTP 500 (https://api.github.com/repos/AppEvol/agents-term/releases/471074294)",
            "HTTP 502: Bad Gateway",
            "HTTP 503: Service Unavailable",
            "HTTP/2 504 Gateway Timeout",
            "HTTP 522: Connection timed out",
            "503 Service Unavailable",
            "status code: 502",
            'Post "https://uploads.github.com/releases/1/assets": read tcp 10.0.0.1:1234: connection reset by peer',
            'Get "https://api.github.com/repos/AppEvol/agents-term/releases": dial tcp: connect: connection refused',
            "write tcp 10.0.0.1:443: broken pipe",
            "net/http: request canceled while waiting for connection (Client.Timeout exceeded while awaiting headers)",
            "net/http: TLS handshake timeout",
            "context deadline exceeded",
            "read tcp 10.0.0.1:443: i/o timeout",
            "error connecting to api.github.com",
            "dial tcp: lookup api.github.com: temporary failure in name resolution",
            'Post "https://uploads.github.com/foo": unexpected EOF',
            "server closed idle connection",
            "stream error: stream ID 3; INTERNAL_ERROR; received from peer",
            'Get "https://api.github.com/repos/AppEvol/agents-term/releases": EOF',
        ]
        for sample in transient_samples:
            with self.subTest(transient=sample):
                self.assertTrue(publish._is_transient_gh_error(sample))

        permanent_samples = [
            "",
            "release not found",
            "HTTP 400: Bad Request",
            "HTTP 401: Bad credentials",
            "HTTP 403: Resource not accessible by integration",
            "HTTP 404: Not Found (https://api.github.com/repos/AppEvol/agents-term/releases/tags/v0.1.0)",
            "HTTP 409: Conflict",
            "HTTP 422: Validation Failed (already_exists)",
            "HTTP 422: message contained 500 and connection reset by peer",
            "reached eof in response schema comment",
        ]
        for sample in permanent_samples:
            with self.subTest(permanent=sample):
                self.assertFalse(publish._is_transient_gh_error(sample))

    def _run_official_publish_with_gh_failures(
        self,
        failures: Dict[Tuple[str, ...], List[Tuple[int, str]]],
        *,
        official_exists: bool = True,
        sleep_fn: Optional[Any] = None,
    ) -> Tuple[int, str, str, List[List[str]], List[float]]:
        _create_dist_files(self.work)
        (self.work / "dist" / "app-release.apk").write_bytes(b"fake-release-apk")
        (self.work / "dist" / "app-release.aab").write_bytes(b"fake-release-aab")
        (self.work / "dist" / "mapping.txt").write_text("com.appevol.agentsterm.MainActivity -> a:\n", encoding="utf-8")

        remaining = {prefix: list(seq) for prefix, seq in failures.items()}
        recorded: List[List[str]] = []
        sleeps: List[float] = []

        def fake_run_cmd(cmd: Any, _env: Optional[Any]) -> subprocess.CompletedProcess[str]:
            cmd_list = list(cmd)
            recorded.append(cmd_list)
            if len(cmd_list) >= 2 and cmd_list[1].endswith("daemon_build_hash.py"):
                return subprocess.CompletedProcess(cmd_list, 0, f"{DEFAULT_DAEMON_BUILD_HASH}\n", "")
            if len(cmd_list) >= 3 and cmd_list[1].endswith("release_signing.py") and cmd_list[2] == "sign":
                return subprocess.CompletedProcess(cmd_list, 0, "", "")

            for prefix, seq in remaining.items():
                if tuple(cmd_list[: len(prefix)]) == prefix and seq:
                    rc, stderr = seq.pop(0)
                    return subprocess.CompletedProcess(cmd_list, rc, "", stderr)

            if cmd_list[:4] == ["gh", "api", "--paginate", "--slurp"]:
                existing = [{"tag_name": "v0.4.700-aaaaaaa", "draft": False, "assets": []}]
                if official_exists:
                    existing.append(
                        {"tag_name": "official", "draft": False, "assets": [{"name": "AgentsTerm-release.apk"}]}
                    )
                return subprocess.CompletedProcess(cmd_list, 0, json.dumps([existing]), "")
            if cmd_list[:4] == ["gh", "release", "view", "official"]:
                return subprocess.CompletedProcess(
                    cmd_list, 0 if official_exists else 1, "", "" if official_exists else "release not found"
                )
            if cmd_list[:3] == ["gh", "release", "view"]:
                return subprocess.CompletedProcess(cmd_list, 1, "", "release not found")
            if cmd_list[:2] == ["gh", "api"] and cmd_list[-1].endswith("/git/ref/tags/official"):
                return subprocess.CompletedProcess(cmd_list, 0 if official_exists else 1, "", "")
            if cmd_list[:2] == ["gh", "api"] and cmd_list[-1].endswith("/git/ref/tags/latest"):
                return subprocess.CompletedProcess(cmd_list, 1, "", "")
            return subprocess.CompletedProcess(cmd_list, 0, "", "")

        env = self._base_env(
            APP_MAJOR_MINOR="0.4",
            OFFICIAL_RELEASE="0.4",
            GITHUB_SHA="1234567890abcdef1234567890abcdef12345678",
            GITHUB_RUN_ID="999",
            GITHUB_RUN_NUMBER="702",
            GITHUB_REPOSITORY="AppEvol/agents-term",
            DAEMON_BUILD_HASH_SCRIPT=str(self.build_hash_script),
            DAEMON_RELEASE_SIGNING_KEY=self.signing_key_pem,
            RELEASE_SIGNING_PUBKEY_FILE=str(self.signing_pub_path),
        )
        stdout_buf = io.StringIO()
        stderr_buf = io.StringIO()
        with _chdir(self.work), redirect_stdout(stdout_buf), redirect_stderr(stderr_buf):
            rc = publish.publish_releases(
                env=env,
                run_cmd=fake_run_cmd,
                sleep_fn=sleeps.append if sleep_fn is None else sleep_fn,
            )
        return rc, stdout_buf.getvalue(), stderr_buf.getvalue(), recorded, sleeps

    def test_publish_retries_transient_gh_5xx_and_network_errors_and_recovers(self) -> None:
        cases = [
            (
                "edit_official_http_500_then_502",
                ("gh", "release", "edit", "official"),
                [
                    (1, "HTTP 500 (https://api.github.com/repos/AppEvol/agents-term/releases/471074294)"),
                    (1, "HTTP 502: Bad Gateway"),
                ],
                True,
            ),
            (
                "upload_official_http_503_and_reset",
                ("gh", "release", "upload", "official"),
                [
                    (1, "HTTP 503: Service Unavailable"),
                    (1, 'Post "https://uploads.github.com/assets": connection reset by peer'),
                ],
                True,
            ),
            (
                "create_official_http_504",
                ("gh", "release", "create", "official"),
                [(1, "HTTP 504: Gateway Timeout")],
                False,
            ),
            (
                "view_official_probe_http_500",
                ("gh", "release", "view", "official"),
                [(1, "HTTP 500: Internal Server Error")],
                True,
            ),
            (
                "list_releases_timeout",
                ("gh", "api", "--paginate", "--slurp"),
                [(1, "net/http: TLS handshake timeout")],
                True,
            ),
        ]
        for label, prefix, failures, official_exists in cases:
            with self.subTest(label=label):
                rc, _out, err, recorded, sleeps = self._run_official_publish_with_gh_failures(
                    {prefix: failures},
                    official_exists=official_exists,
                )
                self.assertEqual(rc, 0, msg=err)
                attempts = [c for c in recorded if tuple(c[: len(prefix)]) == prefix]
                self.assertEqual(len(attempts), len(failures) + 1)
                self.assertEqual(len(sleeps), len(failures))
                for idx, delay in enumerate(sleeps):
                    base = min(publish._GH_MAX_DELAY_SECONDS, publish._GH_BASE_DELAY_SECONDS * (2**idx))
                    self.assertGreaterEqual(delay, base)
                    self.assertLessEqual(
                        delay, min(publish._GH_MAX_DELAY_SECONDS, base * (1 + publish._GH_JITTER_RATIO))
                    )
                self.assertIn("Transient GitHub error", err)

    def test_publish_exhausts_retries_on_persistent_gh_500_without_falling_back_to_create(self) -> None:
        edit_prefix = ("gh", "release", "edit", "official")
        persistent_500 = [
            (1, "HTTP 500 (https://api.github.com/repos/AppEvol/agents-term/releases/471074294)")
            for _ in range(publish._GH_MAX_ATTEMPTS)
        ]
        rc, _out, err, recorded, sleeps = self._run_official_publish_with_gh_failures(
            {edit_prefix: persistent_500},
            official_exists=True,
        )
        self.assertEqual(rc, 1)
        self.assertIn("HTTP 500", err)
        self.assertEqual(len([c for c in recorded if tuple(c[:4]) == edit_prefix]), publish._GH_MAX_ATTEMPTS)
        self.assertEqual(len(sleeps), publish._GH_MAX_ATTEMPTS - 1)

        view_prefix = ("gh", "release", "view", "official")
        rc_view, _out, err_view, recorded_view, sleeps_view = self._run_official_publish_with_gh_failures(
            {view_prefix: persistent_500},
            official_exists=True,
        )
        self.assertEqual(rc_view, 1)
        self.assertIn("HTTP 500", err_view)
        self.assertEqual(len([c for c in recorded_view if tuple(c[:4]) == view_prefix]), publish._GH_MAX_ATTEMPTS)
        self.assertEqual(len(sleeps_view), publish._GH_MAX_ATTEMPTS - 1)
        self.assertFalse(any(c[:4] == ["gh", "release", "create", "official"] for c in recorded_view))

    def test_publish_does_not_retry_permanent_4xx_errors_or_non_gh_commands(self) -> None:
        for err_msg in (
            "HTTP 400: Bad Request",
            "HTTP 401: Bad credentials",
            "HTTP 403: Forbidden",
            "HTTP 404: Not Found",
            "HTTP 422: Validation Failed",
        ):
            with self.subTest(err_msg=err_msg):
                edit_prefix = ("gh", "release", "edit", "official")
                rc, _out, err, recorded, sleeps = self._run_official_publish_with_gh_failures(
                    {edit_prefix: [(1, err_msg)]},
                    official_exists=True,
                )
                self.assertEqual(rc, 1)
                self.assertIn(err_msg, err)
                self.assertEqual(len([c for c in recorded if tuple(c[:4]) == edit_prefix]), 1)
                self.assertEqual(sleeps, [])

        # Non-gh local scripts are never retried even if their stderr contains "HTTP 500".
        _create_dist_files(self.work)
        rc_local, _out, err_local, recorded_local = self._run_publish_with_spy(
            hash_script_override=str(self.build_hash_script),
            hash_rc=1,
            hash_stderr="HTTP 500 from local fixture",
        )
        self.assertEqual(rc_local, 1)
        self.assertIn("HTTP 500 from local fixture", err_local)
        self.assertEqual(len(recorded_local), 1)


class BuildAndroidTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-build-android-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.log_file = self.tmp / "invocations.jsonl"

    def _base_env(self, **extra: str) -> Dict[str, str]:
        return {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "AGENTSTERM_LOCK_DIR": str(self.tmp / "locks"),
            **extra,
        }

    def _prepare_compose_guard(self) -> None:
        (self.work / "config").mkdir(parents=True, exist_ok=True)
        (self.work / "config" / "compose-stability-guard.json").write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "report_path": "android/app/build/compose_compiler/debug/app-composables.txt",
                    "min_guarded_composables": 1,
                    "guarded_package_prefixes": ["com.appevol.agentsterm.ui.chat."],
                    "allow_non_skippable": {},
                    "allow_unstable_params": {},
                }
            ),
            encoding="utf-8",
        )

    def _install_capturing_gradle(self, capture_file: Path) -> None:
        _write_executable(
            self.fake_bin / "gradle",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, sys
                from pathlib import Path
                if ":app:assembleDebug" in sys.argv or ":app:compileDebugKotlin" in sys.argv:
                    compose_dir = Path("android/app/build/compose_compiler/debug")
                    compose_dir.mkdir(parents=True, exist_ok=True)
                    (compose_dir / "app-composables.txt").write_text(
                        "restartable skippable fun com.appevol.agentsterm.ui.chat.SmokeRow(\\n  stable id: String\\n)\\n"
                    )
                if ":app:testDebugUnitTest" in sys.argv:
                    reports = Path("android/app/build/test-results/testDebugUnitTest")
                    reports.mkdir(parents=True, exist_ok=True)
                    (reports / "TEST-Smoke.xml").write_text(
                        '<testsuite tests="1"><testcase classname="Smoke" name="run"/></testsuite>'
                    )
                with open({str(capture_file)!r}, "a", encoding="utf-8") as fh:
                    fh.write(json.dumps({{
                        "args": sys.argv[1:],
                        "APP_VERSION_CODE": os.environ.get("APP_VERSION_CODE"),
                        "APP_VERSION_NAME": os.environ.get("APP_VERSION_NAME"),
                        "AGENTSTERM_DAEMON_RELEASE_BASE_URL": os.environ.get("AGENTSTERM_DAEMON_RELEASE_BASE_URL"),
                        "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": os.environ.get(
                            "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"
                        ),
                    }}) + "\\n")
                exit_code = int(os.environ.get("FAKE_GRADLE_EXIT_ON_FIRST", "0"))
                if exit_code and "lintAllDebug" in sys.argv:
                    sys.exit(exit_code)
                """
            ),
        )

    def _assert_stable_dev_env(self, captured: Dict[str, Any]) -> None:
        self.assertIsNone(captured["APP_VERSION_CODE"])
        self.assertIsNone(captured["APP_VERSION_NAME"])
        self.assertIsNone(captured["AGENTSTERM_DAEMON_RELEASE_BASE_URL"])
        self.assertIsNone(captured["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"])

    def _assert_release_pin_env(self, captured: Dict[str, Any]) -> None:
        self.assertEqual(captured["APP_VERSION_CODE"], "55")
        self.assertEqual(captured["APP_VERSION_NAME"], "0.3.55-1234567")
        self.assertEqual(
            captured["AGENTSTERM_DAEMON_RELEASE_BASE_URL"],
            "https://github.com/AppEvol/agents-term/releases/download/v0.3.55-1234567",
        )
        self.assertEqual(captured["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"], "v0.3.55-1234567")

    def test_build_android_unit_uses_stable_defaults_and_stamps_final_release_apk(self) -> None:
        self.assertEqual(
            build_android.GRADLE_BUILD_AND_UNIT_TASKS,
            (
                "lintAllDebug",
                ":app:assembleDebug",
                "buildHealthDebug",
                "-Pdependency.analysis.android.ignored.variants=release,releaseE2e,benchmark,benchmarkProfile",
                "-Pagentsterm.composeCompilerReports=true",
                "--stacktrace",
            ),
        )
        self.assertEqual(
            build_android.GRADLE_DEBUG_APK_TASKS,
            (":app:assembleDebug", "-Pagentsterm.composeCompilerReports=true", "--stacktrace"),
        )
        self.assertEqual(
            build_android.GRADLE_MICROBENCHMARK_HEALTH_TASKS,
            (":microbenchmark:projectHealth", "--stacktrace"),
        )
        self.assertEqual(
            build_android.GRADLE_UNIT_TEST_ARGS,
            ("-Pagentsterm.composeCompilerReports=true",),
        )
        capture_file = self.tmp / "gradle_capture.jsonl"
        self._prepare_compose_guard()
        self._install_capturing_gradle(capture_file)

        cases = [
            # Non-publishing builds drop per-run version/daemon overrides so Gradle keeps stable cache defaults.
            (
                "false",
                {
                    "APP_VERSION_CODE": "55",
                    "APP_VERSION_NAME": "0.3.55-stale",
                    "GITHUB_SHA_FULL": "1234567890abcdef",
                    "AGENTSTERM_DAEMON_RELEASE_BASE_URL": "https://example.invalid/stale",
                    "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": "v0.3.55-stale",
                },
            ),
            ("false", {}),
            ("true", {"APP_VERSION_CODE": "55", "GITHUB_SHA_FULL": "1234567890abcdef"}),
        ]
        for pub_rel, version_env in cases:
            with self.subTest(pub_rel=pub_rel, version_env=version_env):
                capture_file.write_text("", encoding="utf-8")
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    PUBLISH_RELEASE=pub_rel,
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                    **version_env,
                )
                for key in (
                    "APP_VERSION_CODE",
                    "APP_VERSION_NAME",
                    "GITHUB_SHA_FULL",
                    "AGENTSTERM_DAEMON_RELEASE_BASE_URL",
                    "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG",
                ):
                    if key not in version_env:
                        env.pop(key, None)
                rc, _out, err = _run_in_process(
                    build_android.build_android_unit_main,
                    [],
                    cwd=self.work,
                    env=env,
                )
                self.assertEqual(rc, 0, msg=err)
                invocations = [
                    json.loads(line) for line in capture_file.read_text(encoding="utf-8").splitlines() if line
                ]
                if pub_rel == "true":
                    self.assertEqual(len(invocations), 4)
                    self.assertEqual(
                        invocations[0]["args"],
                        [
                            *build_android.GRADLE_LINT_AND_HEALTH_TASKS[:-1],
                            *build_android.GRADLE_COMPOSE_REPORT_TASKS,
                        ],
                    )
                    self.assertEqual(invocations[1]["args"], list(build_android.GRADLE_MICROBENCHMARK_HEALTH_TASKS))
                    self.assertIn(":app:testDebugUnitTest", invocations[2]["args"])
                    self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[2]["args"])
                    self.assertEqual(invocations[3]["args"], list(build_android.GRADLE_DEBUG_APK_TASKS))
                    self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[3]["args"])
                    for captured in invocations[:3]:
                        self._assert_stable_dev_env(captured)
                    self._assert_release_pin_env(invocations[3])
                else:
                    self.assertEqual(len(invocations), 3)
                    self.assertEqual(invocations[0]["args"], list(build_android.GRADLE_BUILD_AND_UNIT_TASKS))
                    self.assertEqual(invocations[1]["args"], list(build_android.GRADLE_MICROBENCHMARK_HEALTH_TASKS))
                    self.assertIn(":app:testDebugUnitTest", invocations[2]["args"])
                    self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[2]["args"])
                    for captured in invocations:
                        self._assert_stable_dev_env(captured)

        # Publishing runs still require version code, commit SHA, and repository.
        for missing_key in ("APP_VERSION_CODE", "GITHUB_SHA_FULL", "GITHUB_REPOSITORY"):
            with self.subTest(missing_key=missing_key):
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    APP_VERSION_CODE="55",
                    GITHUB_SHA_FULL="1234567890abcdef",
                    PUBLISH_RELEASE="true",
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                )
                env.pop(missing_key, None)
                rc_missing, _out_m, err_m = _run_in_process(
                    build_android.build_android_unit_main,
                    [],
                    cwd=self.work,
                    env=env,
                )
                self.assertEqual(rc_missing, 1)
                self.assertIn(f"{missing_key} is required", err_m)

    def test_build_android_unit_skip_lint_mode(self) -> None:
        capture_file = self.tmp / "gradle_skip_lint.jsonl"
        self._prepare_compose_guard()
        self._install_capturing_gradle(capture_file)

        for pub_rel, extra_env in (
            (
                "false",
                {
                    "APP_VERSION_CODE": "55",
                    "APP_VERSION_NAME": "0.3.55-stale",
                    "AGENTSTERM_DAEMON_RELEASE_BASE_URL": "https://example.invalid/stale",
                    "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": "v0.3.55-stale",
                },
            ),
            ("true", {"APP_VERSION_CODE": "55", "GITHUB_SHA_FULL": "1234567890abcdef"}),
        ):
            with self.subTest(pub_rel=pub_rel):
                capture_file.write_text("", encoding="utf-8")
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    PUBLISH_RELEASE=pub_rel,
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                    **extra_env,
                )
                rc, _out, err = _run_in_process(
                    build_android.build_android_unit_main,
                    ["--skip-lint"],
                    cwd=self.work,
                    env=env,
                )
                self.assertEqual(rc, 0, msg=err)
                invocations = [
                    json.loads(line) for line in capture_file.read_text(encoding="utf-8").splitlines() if line
                ]
                for inv in invocations:
                    self.assertNotIn("lintAllDebug", inv["args"])
                    self.assertNotIn("buildHealthDebug", inv["args"])
                    self.assertNotIn(":microbenchmark:projectHealth", inv["args"])
                if pub_rel == "true":
                    self.assertEqual(len(invocations), 3)
                    self.assertEqual(invocations[0]["args"], list(build_android.GRADLE_COMPOSE_REPORT_TASKS))
                    self.assertIn(":app:testDebugUnitTest", invocations[1]["args"])
                    self.assertEqual(invocations[2]["args"], list(build_android.GRADLE_DEBUG_APK_TASKS))
                    self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[2]["args"])
                    self._assert_stable_dev_env(invocations[0])
                    self._assert_stable_dev_env(invocations[1])
                    self._assert_release_pin_env(invocations[2])
                else:
                    self.assertEqual(len(invocations), 2)
                    self.assertEqual(invocations[0]["args"], list(build_android.GRADLE_DEBUG_APK_TASKS))
                    self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[0]["args"])
                    self.assertIn(":app:testDebugUnitTest", invocations[1]["args"])
                    self._assert_stable_dev_env(invocations[0])
                    self._assert_stable_dev_env(invocations[1])

    def test_build_android_unit_apk_only_mode(self) -> None:
        capture_file = self.tmp / "gradle_apk_only.jsonl"
        self._install_capturing_gradle(capture_file)

        for pub_rel, extra_env in (
            ("true", {"APP_VERSION_CODE": "55", "GITHUB_SHA_FULL": "1234567890abcdef"}),
            (
                "false",
                {
                    "APP_VERSION_CODE": "55",
                    "APP_VERSION_NAME": "0.3.55-stale",
                    "AGENTSTERM_DAEMON_RELEASE_BASE_URL": "https://example.invalid/stale",
                    "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": "v0.3.55-stale",
                },
            ),
        ):
            with self.subTest(pub_rel=pub_rel):
                capture_file.write_text("", encoding="utf-8")
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    PUBLISH_RELEASE=pub_rel,
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                    **extra_env,
                )
                with mock.patch.object(
                    build_android.subprocess,
                    "run",
                    side_effect=AssertionError("unexpected subprocess.run in --apk-only mode"),
                ):
                    rc, _out, err = _run_in_process(
                        build_android.build_android_unit_main,
                        ["--apk-only"],
                        cwd=self.work,
                        env=env,
                    )
                self.assertEqual(rc, 0, msg=err)
                invocations = [
                    json.loads(line) for line in capture_file.read_text(encoding="utf-8").splitlines() if line
                ]
                self.assertEqual(len(invocations), 1)
                self.assertEqual(invocations[0]["args"], list(build_android.GRADLE_DEBUG_APK_TASKS))
                self.assertIn("-Pagentsterm.composeCompilerReports=true", invocations[0]["args"])
                if pub_rel == "true":
                    self._assert_release_pin_env(invocations[0])
                else:
                    self._assert_stable_dev_env(invocations[0])

        # --apk-only with PUBLISH_RELEASE=true still requires version/SHA/repo before invoking Gradle.
        capture_file.write_text("", encoding="utf-8")
        for missing_key in ("APP_VERSION_CODE", "GITHUB_SHA_FULL", "GITHUB_REPOSITORY"):
            with self.subTest(missing_key=missing_key):
                env = self._base_env(
                    APP_MAJOR_MINOR="0.3",
                    APP_VERSION_CODE="55",
                    GITHUB_SHA_FULL="1234567890abcdef",
                    PUBLISH_RELEASE="true",
                    GITHUB_REPOSITORY="AppEvol/agents-term",
                )
                env.pop(missing_key, None)
                rc_missing, _out_m, err_m = _run_in_process(
                    build_android.build_android_unit_main,
                    ["--apk-only"],
                    cwd=self.work,
                    env=env,
                )
                self.assertEqual(rc_missing, 1)
                self.assertIn(f"{missing_key} is required", err_m)
        self.assertEqual(capture_file.read_text(encoding="utf-8"), "")

        # Non-zero exit from Gradle is propagated directly.
        _write_executable(
            self.fake_bin / "gradle",
            "#!/usr/bin/env python3\nimport sys\nsys.exit(17)\n",
        )
        rc_fail, _out_f, _err_f = _run_in_process(
            build_android.build_android_unit_main,
            ["--apk-only"],
            cwd=self.work,
            env=self._base_env(APP_MAJOR_MINOR="0.3", PUBLISH_RELEASE="false"),
        )
        self.assertEqual(rc_fail, 17)

    def test_build_android_lint_main_uses_stable_dev_defaults(self) -> None:
        capture_file = self.tmp / "gradle_lint_capture.jsonl"
        self._install_capturing_gradle(capture_file)

        env = self._base_env(
            APP_VERSION_CODE="99",
            APP_VERSION_NAME="0.3.99-stale",
            AGENTSTERM_DAEMON_RELEASE_BASE_URL="https://example.invalid/stale",
            AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG="v0.3.99-stale",
        )
        rc, _out, err = _run_in_process(
            build_android.build_android_lint_main,
            [],
            cwd=self.work,
            env=env,
        )
        self.assertEqual(rc, 0, msg=err)
        invocations = [json.loads(line) for line in capture_file.read_text(encoding="utf-8").splitlines() if line]
        self.assertEqual(len(invocations), 2)
        self.assertEqual(invocations[0]["args"], list(build_android.GRADLE_LINT_AND_HEALTH_TASKS))
        self.assertEqual(invocations[1]["args"], list(build_android.GRADLE_MICROBENCHMARK_HEALTH_TASKS))
        for captured in invocations:
            self._assert_stable_dev_env(captured)

        capture_file.write_text("", encoding="utf-8")
        rc_fail, _out_f, _err_f = _run_in_process(
            build_android.build_android_lint_main,
            [],
            cwd=self.work,
            env={**env, "FAKE_GRADLE_EXIT_ON_FIRST": "7"},
        )
        self.assertEqual(rc_fail, 7)
        fail_invocations = [json.loads(line) for line in capture_file.read_text(encoding="utf-8").splitlines() if line]
        self.assertEqual(len(fail_invocations), 1)
        self.assertEqual(fail_invocations[0]["args"], list(build_android.GRADLE_LINT_AND_HEALTH_TASKS))

    def test_build_android_lint_main_retries_transient_http_429(self) -> None:
        state_file = self.tmp / "gradle_429_count.txt"
        _write_executable(
            self.fake_bin / "gradle",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import pathlib, sys
                state = pathlib.Path({str(state_file)!r})
                count = int(state.read_text()) + 1 if state.exists() else 1
                state.write_text(str(count))
                if count == 1:
                    sys.stderr.write("Could not GET resource: Received status code 429 from server: Too Many Requests\\n")
                    sys.exit(1)
                sys.exit(0)
                """
            ),
        )
        with mock.patch("infra.gradle_retry.time.sleep") as sleep_mock:
            rc, _out, err = _run_in_process(
                build_android.build_android_lint_main,
                [],
                cwd=self.work,
                env=self._base_env(),
            )
        self.assertEqual(rc, 0, msg=err)
        self.assertEqual(int(state_file.read_text(encoding="utf-8")), 3)  # 429, retry ok, microbenchmark health ok
        sleep_mock.assert_called_once()
        self.assertIn("HTTP 429", err)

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
        keystore_mode_capture = self.tmp / "captured-keystore-mode.txt"
        release_env_capture = self.tmp / "captured-release-env.json"
        _write_executable(
            self.fake_bin / "gradle",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, stat, sys, zipfile
                from pathlib import Path

                with open({str(self.log_file)!r}, "a", encoding="utf-8") as fh:
                    fh.write(json.dumps(sys.argv[1:]) + "\\n")
                Path({str(release_env_capture)!r}).write_text(
                    json.dumps({{
                        "APP_VERSION_CODE": os.environ.get("APP_VERSION_CODE"),
                        "APP_VERSION_NAME": os.environ.get("APP_VERSION_NAME"),
                        "AGENTSTERM_DAEMON_RELEASE_BASE_URL": os.environ.get("AGENTSTERM_DAEMON_RELEASE_BASE_URL"),
                        "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG": os.environ.get(
                            "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"
                        ),
                    }}),
                    encoding="utf-8",
                )
                keystore_path = Path(os.environ["KEYSTORE_PATH"])
                Path({str(keystore_capture)!r}).write_bytes(keystore_path.read_bytes())
                Path({str(keystore_mode_capture)!r}).write_text(
                    oct(stat.S_IMODE(keystore_path.stat().st_mode)), encoding="utf-8"
                )
                apk = Path({str(apk_path)!r})
                apk.parent.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(apk, "w") as zf:
                    if os.environ.get("FAKE_OMIT_BASELINE_PROF") != "1":
                        zf.writestr("assets/dexopt/baseline.prof", b"compiled-profile-bytes")
                aab = Path({str(self.work / "android/app/build/outputs/bundle/release/app-release.aab")!r})
                if os.environ.get("FAKE_OMIT_AAB") == "1":
                    if aab.exists():
                        aab.unlink()
                else:
                    aab.parent.mkdir(parents=True, exist_ok=True)
                    with zipfile.ZipFile(aab, "w") as zf:
                        zf.writestr("base/manifest/AndroidManifest.xml", b"manifest-pb")
                        zf.writestr("base/lib/arm64-v8a/libghostty_vt_jni.so", b"elf")
                        zf.writestr("base/lib/armeabi-v7a/libghostty_vt_jni.so", b"elf")
                        zf.writestr("base/lib/x86_64/libghostty_vt_jni.so", b"elf")
                        if os.environ.get("FAKE_OMIT_BASELINE_PROF") != "1":
                            zf.writestr(
                                "BUNDLE-METADATA/com.android.tools.build.profiles/baseline.prof",
                                b"compiled-profile-bytes",
                            )
                        zf.writestr(
                            "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map",
                            b"com.appevol.agentsterm.MainActivity -> a.b:\\n",
                        )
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
            self.fake_bin / "jarsigner",
            textwrap.dedent(
                """\
                #!/usr/bin/env python3
                import os
                dn = "C=US, O=Android, CN=Android Debug" if os.environ.get("FAKE_DEBUG_CERT") == "1" else "CN=AgentsTerm, O=AppEvol"
                print(f"      X.509, {dn}")
                print("jar verified.")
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
        env.pop("JAVA_HOME", None)

        rc, out, err = _run_in_process(build_android.build_release_apk_main, [], cwd=self.work, env=env)
        self.assertEqual(rc, 0, msg=err)
        invocations = [json.loads(line) for line in self.log_file.read_text(encoding="utf-8").splitlines() if line]
        self.assertEqual(len(invocations), 1)
        self.assertIn(":app:assembleRelease", invocations[0])
        self.assertIn(":app:bundleRelease", invocations[0])
        self.assertIn(f"-Pagentsterm.baselineProfileDir={profile_dir}", invocations[0])
        repo_version = _repo_version_setting("version")
        expected_version = f"{repo_version}.42-abcdef1"
        expected_tag = f"v{expected_version}"
        captured_release_env = json.loads(release_env_capture.read_text(encoding="utf-8"))
        self.assertEqual(captured_release_env["APP_VERSION_CODE"], "42")
        self.assertEqual(captured_release_env["APP_VERSION_NAME"], expected_version)
        self.assertEqual(
            captured_release_env["AGENTSTERM_DAEMON_RELEASE_BASE_URL"],
            f"https://github.com/AppEvol/agents-term/releases/download/{expected_tag}",
        )
        self.assertEqual(captured_release_env["AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG"], expected_tag)
        self.assertIn("Verified packaged Baseline Profile", out)
        self.assertIn("Verified release APK signature", out)
        self.assertIn("Verified hardened release manifest", out)
        self.assertIn("Verified R8 mapping file", out)
        self.assertIn("Verified AAB contents", out)
        self.assertIn("Verified AAB Baseline Profile", out)
        self.assertIn("Verified release AAB signature", out)
        self.assertEqual(keystore_capture.read_bytes(), b"fake-keystore")
        self.assertEqual(keystore_mode_capture.read_text(encoding="utf-8"), "0o600")
        self.assertFalse((runner_temp / "release-keystore.jks").exists())

        # Secret rotations with embedded spaces, tabs, CR, or LF must still decode cleanly.
        keystore_capture.unlink()
        rc_ws, _out_ws, err_ws = _run_in_process(
            build_android.build_release_apk_main,
            [],
            cwd=self.work,
            env={**env, "RELEASE_KEYSTORE_BASE64": "  ZmFr\tZS1r\r\nZXlz dG9yZQ== \r\n"},
        )
        self.assertEqual(rc_ws, 0, msg=err_ws)
        self.assertEqual(keystore_capture.read_bytes(), b"fake-keystore")
        self.assertFalse((runner_temp / "release-keystore.jks").exists())

        # Each failure mode must fail the release build loudly and still clean up the keystore.
        for extra_env, expected_err in (
            ({"FAKE_OMIT_BASELINE_PROF": "1"}, "missing assets/dexopt/baseline.prof"),
            ({"FAKE_DEBUG_CERT": "1"}, "Android Debug certificate"),
            ({"FAKE_DEBUGGABLE": "1"}, "debuggable=true"),
            ({"FAKE_OMIT_MAPPING": "1"}, "R8 mapping file is missing"),
            ({"FAKE_OMIT_AAB": "1"}, "Release AAB does not exist"),
        ):
            with self.subTest(extra_env=extra_env):
                rc_fail, _out_f, err_f = _run_in_process(
                    build_android.build_release_apk_main,
                    [],
                    cwd=self.work,
                    env={**env, **extra_env},
                )
                self.assertNotEqual(rc_fail, 0)
                self.assertIn(expected_err, err_f)
                self.assertFalse((runner_temp / "release-keystore.jks").exists())

        # Missing baseline-prof.txt fails before invoking gradle.
        empty_profile = self.work / "empty-profile"
        empty_profile.mkdir()
        rc_no_prof, _out_np, err_np = _run_in_process(
            build_android.build_release_apk_main,
            [],
            cwd=self.work,
            env={**env, "AGENTSTERM_BASELINE_PROFILE_DIR": str(empty_profile)},
        )
        self.assertEqual(rc_no_prof, 1)
        self.assertIn("Missing or empty", err_np)


class BuildDaemonTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-build-daemon-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.fake_repo = self.tmp / "repo"
        self.daemon_dir = self.fake_repo / "daemon"
        self.scripts_dir = self.fake_repo / "scripts"
        self.daemon_dir.mkdir(parents=True)
        self.scripts_dir.mkdir(parents=True)
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.cargo_log = self.tmp / "cargo_log.jsonl"
        self.expected_hash = "0123456789abcdef0123456789abcdef01234567"

        (self.scripts_dir / "daemon_build_hash.py").write_text(
            f"print({self.expected_hash!r})\n",
            encoding="utf-8",
        )

    def _install_fake_cargo(
        self,
        *,
        x86_hash: Optional[str] = None,
        x86_marker: Optional[str] = None,
        arm_marker: Optional[str] = None,
    ) -> None:
        x86_reported = self.expected_hash if x86_hash is None else x86_hash
        x86_m = f"AGENTSTERM_BUILD_HASH_V1:{self.expected_hash}:END" if x86_marker is None else x86_marker
        arm_m = f"AGENTSTERM_BUILD_HASH_V1:{self.expected_hash}:END" if arm_marker is None else arm_marker
        _write_executable(
            self.fake_bin / "cargo",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import json, os, stat, sys
                from pathlib import Path

                args = sys.argv[1:]
                targets = []
                idx = 0
                while idx < len(args):
                    if args[idx] == "--target" and idx + 1 < len(args):
                        targets.append(args[idx + 1])
                        idx += 2
                    else:
                        idx += 1
                with open({str(self.cargo_log)!r}, "a", encoding="utf-8") as fh:
                    fh.write(json.dumps({{
                        "args": args,
                        "cwd": os.getcwd(),
                        "aarch64_linker": os.environ.get("CARGO_TARGET_AARCH64_UNKNOWN_LINUX_MUSL_LINKER"),
                    }}) + "\\n")

                target_root = Path(os.environ.get("CARGO_TARGET_DIR") or "target")
                for target in targets:
                    out = target_root / target / "release" / "agentsterm-daemon"
                    out.parent.mkdir(parents=True, exist_ok=True)
                    if target.startswith("x86_64"):
                        content = (
                            "#!/usr/bin/env python3\\n"
                            f"# {x86_m!r}\\n"
                            f"print({x86_reported!r})\\n"
                        )
                    else:
                        content = f"#!/bin/sh\\n# {arm_m}\\n"
                    out.write_text(content, encoding="utf-8")
                    out.chmod(out.stat().st_mode | stat.S_IXUSR)
                """
            ),
        )

    def test_build_daemon_cross_compiles_checksums_and_verifies_markers(self) -> None:
        self._install_fake_cargo()
        env = {**os.environ, "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}"}
        rc, _out, err = _run_in_process(
            build_daemon.main,
            ["--repo-root", str(self.fake_repo)],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 0, msg=err)

        cargo_calls = [json.loads(line) for line in self.cargo_log.read_text(encoding="utf-8").splitlines() if line]
        self.assertEqual(len(cargo_calls), 1)
        self.assertEqual(
            cargo_calls[0]["args"],
            [
                "build",
                "--release",
                "--target",
                "x86_64-unknown-linux-musl",
                "--target",
                "aarch64-unknown-linux-musl",
            ],
        )
        self.assertEqual(cargo_calls[0]["aarch64_linker"], "rust-lld")

        dist_dir = self.fake_repo / "dist-daemon"
        for name in ("agentsterm-daemon-linux-x86_64", "agentsterm-daemon-linux-aarch64"):
            bin_path = dist_dir / name
            self.assertTrue(bin_path.is_file())
            self.assertEqual(stat.S_IMODE(bin_path.stat().st_mode), 0o755)
            expected_sha = hashlib.sha256(bin_path.read_bytes()).hexdigest()
            checksum_text = (dist_dir / f"{name}.sha256").read_text(encoding="utf-8")
            self.assertEqual(checksum_text, f"{expected_sha}  {name}\n")

    def test_build_daemon_fails_on_hash_mismatch_or_missing_marker(self) -> None:
        env = {**os.environ, "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}"}

        self._install_fake_cargo(x86_hash="deadbeef" * 5)
        rc, _out, err = _run_in_process(
            build_daemon.main,
            ["--repo-root", str(self.fake_repo)],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 1)
        self.assertIn("!= binary hash", err)

        self._install_fake_cargo(arm_marker="NO_MARKER_HERE")
        rc_arm, _out_arm, err_arm = _run_in_process(
            build_daemon.main,
            ["--repo-root", str(self.fake_repo)],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc_arm, 1)
        self.assertIn("embedded build hash marker", err_arm)
        self.assertIn("agentsterm-daemon-linux-aarch64", err_arm)

    def test_build_hash_inputs_tracks_python_build_daemon_module(self) -> None:
        inputs_file = REPO_ROOT / "daemon" / "build-hash-inputs.txt"
        lines = [line.strip() for line in inputs_file.read_text(encoding="utf-8").splitlines()]
        self.assertIn("../infra/release/build_daemon.py", lines)
        self.assertNotIn("../scripts/ci/build_rust_daemon.sh", lines)
        self.assertTrue((REPO_ROOT / "daemon" / "../infra/release/build_daemon.py").resolve().is_file())


class RustFuzzRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-rust-fuzz-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.fake_repo = self.tmp / "repo"
        self.fuzz_dir = self.fake_repo / "daemon" / "fuzz"
        self.fuzz_dir.mkdir(parents=True)
        (self.fuzz_dir / "Cargo.toml").write_text("[package]\nname = 'fuzz'\n", encoding="utf-8")
        for target in rust_fuzz.ALL_TARGETS:
            corpus = self.fuzz_dir / "corpus" / target
            corpus.mkdir(parents=True)
            (corpus / "seed1").write_bytes(b"seed-data")
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.cargo_log = self.tmp / "cargo_fuzz.jsonl"

    def _install_fake_cargo(
        self,
        *,
        fail_target: Optional[str] = None,
        barrier_dir: Optional[Path] = None,
        barrier_count: int = 0,
    ) -> None:
        _write_executable(
            self.fake_bin / "cargo",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import fcntl, json, os, sys, time
                from pathlib import Path

                args = sys.argv[1:]
                # If fuzz run, write a new corpus entry to prove scratch isolation.
                if len(args) >= 5 and args[1:3] == ["fuzz", "run"]:
                    target = args[3]
                    corpus_dir = Path(args[4])
                    (corpus_dir / "discovered-input").write_bytes(b"new-input")
                    barrier_dir_str = {str(barrier_dir) if barrier_dir else ""!r}
                    if barrier_dir_str and {barrier_count} > 1:
                        bdir = Path(barrier_dir_str)
                        (bdir / f"{{target}}.started").write_text("1", encoding="utf-8")
                        deadline = time.monotonic() + 5.0
                        while len(list(bdir.glob("*.started"))) < {barrier_count}:
                            if time.monotonic() > deadline:
                                print(f"barrier timeout waiting for {{target}}", file=sys.stderr)
                                sys.exit(99)
                            time.sleep(0.02)
                    print(f"stat:{{target}} done")
                with open({str(self.cargo_log)!r}, "a", encoding="utf-8") as fh:
                    fcntl.flock(fh, fcntl.LOCK_EX)
                    fh.write(json.dumps({{"args": args, "cwd": os.getcwd()}}) + "\\n")
                    fh.flush()
                    fcntl.flock(fh, fcntl.LOCK_UN)
                if len(args) >= 5 and args[1:3] == ["fuzz", "run"] and args[3] == {fail_target!r}:
                    crash_dir = Path("fuzz") / "artifacts" / args[3]
                    crash_dir.mkdir(parents=True, exist_ok=True)
                    (crash_dir / "crash-deadbeef").write_bytes(b"boom")
                    print(f"ERROR: AddressSanitizer crash in {{args[3]}}", file=sys.stderr)
                    sys.exit(77)
                """
            ),
        )

    def test_rust_fuzz_runs_clippy_build_and_isolated_corpus_targets(self) -> None:
        self._install_fake_cargo()
        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "RUST_FUZZ_NIGHTLY": "nightly-2026-12-01",
            "FUZZ_SECONDS_PER_TARGET": "7",
            "FUZZ_RSS_LIMIT_MB": "1024",
            "FUZZ_TIMEOUT_SECS": "5",
        }
        rc, out, err = _run_in_process(
            rust_fuzz.main,
            ["--repo-root", str(self.fake_repo), "protocol_wire", "stream_filters"],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertIn("All 2 fuzz targets completed cleanly (7s/target).", out)
        self.assertIn("stat:protocol_wire done", out)
        self.assertIn("stat:stream_filters done", out)

        calls = [json.loads(line) for line in self.cargo_log.read_text(encoding="utf-8").splitlines() if line]
        self.assertEqual(len(calls), 4)
        self.assertEqual(calls[0]["args"][:2], ["+nightly-2026-12-01", "clippy"])
        self.assertEqual(calls[1]["args"], ["+nightly-2026-12-01", "fuzz", "build"])

        run_calls = {c["args"][3]: c["args"] for c in calls[2:]}
        self.assertEqual(set(run_calls.keys()), {"protocol_wire", "stream_filters"})
        for target in ("protocol_wire", "stream_filters"):
            self.assertEqual(run_calls[target][:4], ["+nightly-2026-12-01", "fuzz", "run", target])
            self.assertIn("-max_total_time=7", run_calls[target])
            self.assertIn("-rss_limit_mb=1024", run_calls[target])
            self.assertIn("-timeout=5", run_calls[target])

        # Committed corpus must remain completely clean.
        self.assertFalse((self.fuzz_dir / "corpus" / "protocol_wire" / "discovered-input").exists())
        self.assertFalse((self.fuzz_dir / "corpus" / "stream_filters" / "discovered-input").exists())

    def test_rust_fuzz_runs_targets_concurrently_and_reports_failures(self) -> None:
        barrier_dir = self.tmp / "barrier"
        barrier_dir.mkdir()
        self._install_fake_cargo(barrier_dir=barrier_dir, barrier_count=2)
        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "FUZZ_CONCURRENCY": "2",
        }
        rc, out, err = _run_in_process(
            rust_fuzz.main,
            ["--repo-root", str(self.fake_repo), "protocol_wire", "stream_filters"],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertIn("concurrency=2", out)

        # Target failure returns non-zero, prints failure output to stderr, and preserves crash artifacts.
        self.cargo_log.unlink()
        self._install_fake_cargo(fail_target="stream_filters")
        rc_fail, _out_fail, err_fail = _run_in_process(
            rust_fuzz.main,
            ["--repo-root", str(self.fake_repo), "protocol_wire", "stream_filters"],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc_fail, 77)
        self.assertIn("AddressSanitizer crash in stream_filters", err_fail)
        self.assertIn("fuzzing failed for target(s): stream_filters", err_fail)
        self.assertTrue((self.fuzz_dir / "artifacts" / "stream_filters" / "crash-deadbeef").is_file())

    def test_rust_fuzz_concurrency_bounds_and_validation(self) -> None:
        with mock.patch("os.cpu_count", return_value=16):
            self.assertEqual(rust_fuzz.resolve_fuzz_concurrency({}, 9), 3)
            self.assertEqual(rust_fuzz.resolve_fuzz_concurrency({}, 2), 2)
            self.assertEqual(rust_fuzz.resolve_fuzz_concurrency({"FUZZ_CONCURRENCY": "4"}, 9), 4)
        with mock.patch("os.cpu_count", return_value=1):
            self.assertEqual(rust_fuzz.resolve_fuzz_concurrency({}, 9), 1)

        env = {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "FUZZ_CONCURRENCY": "0",
        }
        rc, _out, err = _run_in_process(
            rust_fuzz.main,
            ["--repo-root", str(self.fake_repo), "protocol_wire"],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 1)
        self.assertIn("invalid FUZZ_CONCURRENCY", err)

    def test_rust_fuzz_fails_on_missing_seed_corpus(self) -> None:
        self._install_fake_cargo()
        env = {**os.environ, "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}"}
        rc, _out, err = _run_in_process(
            rust_fuzz.main,
            ["--repo-root", str(self.fake_repo), "nonexistent_target"],
            cwd=self.fake_repo,
            env=env,
        )
        self.assertEqual(rc, 1)
        self.assertIn("missing seed corpus directory", err)


class DockerVmRunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-docker-vm-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()
        self.log_file = self.tmp / "docker.log"

    def _base_env(self, **extra: str) -> Dict[str, str]:
        return {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            **extra,
        }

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
        rc, out, err = _run_in_process(
            docker_vm.main,
            ["start"],
            cwd=self.work,
            env=self._base_env(GITHUB_OUTPUT=str(github_output)),
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertTrue(os.access(fake_binary, os.X_OK))
        self.assertEqual(out.strip(), "SNAPSHOT_DIR=/tmp/fake-snap")
        self.assertEqual(github_output.read_text(encoding="utf-8").strip(), "SNAPSHOT_DIR=/tmp/fake-snap")
        self.assertNotIn("--trace-dir", start_vm_args.read_text(encoding="utf-8"))

        # With E2E_TRACE_DIR set, the VM is told where to put the daemon's Perfetto traces.
        rc_trace, _out_t, err_t = _run_in_process(
            docker_vm.main,
            ["start", "--binary", str(fake_binary)],
            cwd=self.work,
            env=self._base_env(GITHUB_OUTPUT=str(github_output), E2E_TRACE_DIR="/tmp/fake traces"),
        )
        self.assertEqual(rc_trace, 0, msg=err_t)
        self.assertTrue(
            start_vm_args.read_text(encoding="utf-8").splitlines()[-1].endswith("--trace-dir /tmp/fake traces")
        )

        # Missing GITHUB_OUTPUT fails loudly.
        env_no_out = self._base_env()
        env_no_out.pop("GITHUB_OUTPUT", None)
        rc_no_out, _out_n, err_n = _run_in_process(docker_vm.main, ["start"], cwd=self.work, env=env_no_out)
        self.assertEqual(rc_no_out, 1)
        self.assertIn("GITHUB_OUTPUT is required", err_n)

    def test_start_docker_vm_rejects_malformed_or_injected_github_output(self) -> None:
        fake_binary = self.work / "dist-daemon" / "agentsterm-daemon-linux-x86_64"
        fake_binary.parent.mkdir(parents=True)
        fake_binary.write_bytes(b"fake")
        start_vm = self.work / "e2e" / "docker-vm" / "start_vm.sh"
        start_vm.parent.mkdir(parents=True)

        bad_payloads = [
            "",
            "not-a-key-value-line\n",
            "EVIL_KEY<<EOF\nfoo\nEOF\n",
            "UNKNOWN_KEY=123\n",
            "SNAPSHOT_DIR=/tmp/a\r\nSSH_PORT=2222\n",
            "SNAPSHOT_DIR=/tmp/a\nSNAPSHOT_DIR=/tmp/b\n",
        ]
        for idx, payload in enumerate(bad_payloads):
            with self.subTest(idx=idx, payload=payload):
                payload_file = self.tmp / f"payload_{idx}.bin"
                payload_file.write_bytes(payload.encode("utf-8"))
                start_vm.write_text(
                    f"#!/usr/bin/env bash\ncat '{payload_file}'\n",
                    encoding="utf-8",
                )
                github_output = self.tmp / f"bad_output_{idx}.txt"
                github_output.write_text("", encoding="utf-8")
                rc, _out, err = _run_in_process(
                    docker_vm.main,
                    ["start"],
                    cwd=self.work,
                    env=self._base_env(GITHUB_OUTPUT=str(github_output)),
                )
                self.assertEqual(rc, 1)
                self.assertIn("invalid Docker VM metadata", err)
                self.assertEqual(github_output.read_text(encoding="utf-8"), "")

    def test_stop_docker_vm_dumps_tail_logs_collects_traces_and_cleans_snapshot(self) -> None:
        _write_executable(
            self.fake_bin / "docker",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                echo "$@" >> "{self.log_file}"
                if [ "$1" = "logs" ]; then
                  for i in $(seq 1 60); do
                    echo "log-line-$i"
                  done
                fi
                """
            ),
        )
        snap = self.tmp / "agentsterm-vm-release.test123"
        snap.mkdir()
        (snap / "marker").write_text("x", encoding="utf-8")

        rc, out, err = _run_in_process(
            docker_vm.main,
            ["stop"],
            cwd=self.work,
            env=self._base_env(SNAPSHOT_DIR=str(snap)),
        )
        self.assertEqual(rc, 0, msg=err)
        self.assertFalse(snap.exists())
        out_lines = out.splitlines()
        self.assertEqual(len(out_lines), 50)
        self.assertEqual(out_lines[0], "log-line-11")
        self.assertEqual(out_lines[-1], "log-line-60")
        docker_log = self.log_file.read_text(encoding="utf-8")
        self.assertIn("logs agentsterm-ci-vm", docker_log)
        self.assertIn("rm -f agentsterm-ci-vm", docker_log)
        self.assertNotIn("cp ", docker_log)

        # Unsafe SNAPSHOT_DIR values must be refused without deleting anything.
        precious = self.tmp / "keep-me"
        precious.mkdir()
        (precious / "sentinel").write_text("alive", encoding="utf-8")
        symlink_snap = self.tmp / "agentsterm-vm-release.symlink"
        symlink_snap.symlink_to(precious)

        unsafe_dirs = [
            "/",
            tempfile.gettempdir(),
            str(precious),
            str(symlink_snap),
            "relative/agentsterm-vm-release.abc",
            f"{self.tmp}/../agentsterm-vm-release.abc",
        ]
        for bad_snap in unsafe_dirs:
            with self.subTest(bad_snap=bad_snap):
                rc_bad, _out_b, err_b = _run_in_process(
                    docker_vm.main,
                    ["stop"],
                    cwd=self.work,
                    env=self._base_env(SNAPSHOT_DIR=bad_snap),
                )
                self.assertEqual(rc_bad, 1)
                self.assertIn("Refusing to remove unsafe SNAPSHOT_DIR", err_b)
                self.assertTrue((precious / "sentinel").is_file())

        # With E2E_TRACE_DIR set, the daemon's traces are copied out of the stopped container
        # before it is removed.
        self.log_file.write_text("", encoding="utf-8")
        trace_dir = self.tmp / "vm traces"
        rc_trace, _out_t, err_t = _run_in_process(
            docker_vm.main,
            ["stop"],
            cwd=REPO_ROOT,
            env=self._base_env(E2E_TRACE_DIR=str(trace_dir)),
        )
        self.assertEqual(rc_trace, 0, msg=err_t)
        docker_log = self.log_file.read_text(encoding="utf-8")
        kill_idx = docker_log.index("kill agentsterm-ci-vm")
        copy_idx = docker_log.index(f"cp agentsterm-ci-vm:/var/tmp/agentsterm-traces/. {trace_dir}")
        self.assertLess(kill_idx, copy_idx)
        self.assertLess(copy_idx, docker_log.index("rm -f agentsterm-ci-vm"))


class VersionCodeOffsetTest(unittest.TestCase):
    def test_resolve_version_code_adds_non_negative_offset_and_validates_inputs(self) -> None:
        self.assertEqual(version.resolve_version_code("2", env={}), "2")
        self.assertEqual(version.resolve_version_code("2", env={"APP_VERSION_CODE_OFFSET": "1400"}), "1402")
        self.assertEqual(version.resolve_version_code("5", env={"APP_VERSION_CODE_OFFSET": "0"}), "5")
        with self.assertRaises(ValueError):
            version.resolve_version_code("0", env={})
        with self.assertRaises(ValueError):
            version.resolve_version_code("2", env={"APP_VERSION_CODE_OFFSET": "-1"})
        with self.assertRaises(ValueError):
            version.resolve_version_code("2", env={"APP_VERSION_CODE_OFFSET": "abc"})

    def test_main_release_workflow_sets_consistent_version_code_offset(self) -> None:
        main_rel = (REPO_ROOT / ".github" / "workflows" / "main_release.yml").read_text(encoding="utf-8")
        self.assertIn("APP_VERSION_CODE_OFFSET: '1400'", main_rel)
        self.assertIn("version_code_offset: '1400'", main_rel)


if __name__ == "__main__":
    unittest.main()
