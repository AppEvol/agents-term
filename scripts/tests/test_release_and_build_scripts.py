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
        latest_ref_exists: bool = True,
    ) -> None:
        tags_text = "\n".join(existing_tags)
        views_json = json.dumps(existing_release_views)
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
                    if "releases?per_page=30" in endpoint:
                        print({tags_text!r})
                        sys.exit(0)
                    if endpoint.endswith("/git/ref/tags/latest"):
                        sys.exit(0 if {latest_ref_exists!r} else 1)
                    if endpoint.endswith("/git/refs/tags/latest"):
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
        return {
            **os.environ,
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            **extra,
        }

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
        repo_version = (REPO_ROOT / "VERSION").read_text(encoding="utf-8").strip()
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
        bad_file.write_text("0.4.0\n", encoding="utf-8")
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
        self.assertIn("Invalid APP_MAJOR_MINOR", bad_proc.stderr)

    def test_publish_reads_repo_version_and_transitions_across_minor_bump(self) -> None:
        _create_dist_files(self.work)
        self._install_fake_gh(
            existing_tags=["latest", "v0.3.615-aaaaaaa", "v0.3.613-1111111"],
            existing_release_views=["latest"],
            latest_ref_exists=True,
        )

        repo_version = (REPO_ROOT / "VERSION").read_text(encoding="utf-8").strip()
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

    def test_ci_workflow_restricts_contents_write_to_main_release_job(self) -> None:
        workflow = (REPO_ROOT / ".github" / "workflows" / "ci.yml").read_text(encoding="utf-8")
        self.assertNotIn("publish-branch-prerelease", workflow)
        self.assertFalse((CI_SCRIPTS / "publish_branch_prerelease.sh").exists())

        # Top-level default permissions must be read-only.
        jobs_header = workflow.index("\njobs:\n")
        self.assertIn("permissions:\n  contents: read\n", workflow[:jobs_header])

        # Split job blocks and verify only `publish-apk` requests `contents: write`,
        # and that it requires main + release-signing + freshly built daemon tests.
        job_sections: Dict[str, str] = {}
        current_job = None
        current_lines: List[str] = []
        for line in workflow[jobs_header + len("\njobs:\n") :].splitlines():
            if line.startswith("  ") and not line.startswith("   ") and line.endswith(":"):
                if current_job is not None:
                    job_sections[current_job] = "\n".join(current_lines)
                current_job = line.strip()[:-1]
                current_lines = []
            elif current_job is not None:
                current_lines.append(line)
        if current_job is not None:
            job_sections[current_job] = "\n".join(current_lines)

        contents_write_jobs = [name for name, body in job_sections.items() if "contents: write" in body]
        self.assertEqual(contents_write_jobs, ["publish-apk"])

        publish_apk = job_sections["publish-apk"]
        self.assertIn("github.ref == 'refs/heads/main'", publish_apk)
        self.assertIn("name: release-signing", publish_apk)
        self.assertIn("needs.rust-daemon-build-and-test.result == 'success'", publish_apk)
        self.assertNotIn("needs.rust-daemon-build-and-test.result == 'skipped'", publish_apk)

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
                    reports = Path("app/build/test-results/testDebugUnitTest")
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
        staged = self.work / "daemon-rs/target/x86_64-unknown-linux-musl/release/agentsterm-daemon"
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

    def test_start_docker_vm_writes_github_output(self) -> None:
        fake_binary = self.work / "dist-daemon" / "agentsterm-daemon-linux-x86_64"
        fake_binary.parent.mkdir(parents=True)
        fake_binary.write_bytes(b"fake")

        start_vm = self.work / "e2e" / "docker-vm" / "start_vm.sh"
        start_vm.parent.mkdir(parents=True)
        start_vm.write_text(
            "#!/usr/bin/env bash\necho 'SNAPSHOT_DIR=/tmp/fake-snap'\n",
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


if __name__ == "__main__":
    unittest.main()
