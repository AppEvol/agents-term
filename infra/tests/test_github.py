"""Unit tests for infra.github shared GitHub Actions helpers."""

from __future__ import annotations

import io
import json
import os
import shutil
import stat
import tempfile
import textwrap
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from typing import List, Optional
from unittest import mock

from infra.github import (
    append_step_summary,
    wait_artifact_main,
    wait_for_run_artifact,
    write_github_env,
    write_github_output,
)


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class GithubFileHelpersTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-github-test-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_write_github_output_single_and_multiline_append(self) -> None:
        out_file = self.tmp / "github_output.txt"
        write_github_output({"first": "alpha", "empty": ""}, path=out_file)
        write_github_output({"multi": "line1\nline2", "single": "beta"}, path=out_file)

        lines = out_file.read_text(encoding="utf-8").splitlines()
        self.assertEqual(lines[0], "first=alpha")
        self.assertEqual(lines[1], "empty=")
        self.assertTrue(lines[2].startswith("multi<<GH_EOF_"))
        delimiter = lines[2].split("<<", 1)[1]
        self.assertEqual(lines[3], "line1")
        self.assertEqual(lines[4], "line2")
        self.assertEqual(lines[5], delimiter)
        self.assertEqual(lines[6], "single=beta")

    def test_write_github_output_uses_env_and_validates(self) -> None:
        out_file = self.tmp / "nested" / "output.txt"
        with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": str(out_file)}, clear=False):
            write_github_output({"flag": "true"})
        self.assertEqual(out_file.read_text(encoding="utf-8"), "flag=true\n")

        with mock.patch.dict(os.environ, {"GITHUB_OUTPUT": ""}, clear=False), self.assertRaisesRegex(
            ValueError, "GITHUB_OUTPUT is required"
        ):
            write_github_output({"flag": "true"})

        for bad_key in ("", "bad=key", "bad\nkey"):
            with self.assertRaisesRegex(ValueError, "Invalid GitHub Actions key name"):
                write_github_output({bad_key: "v"}, path=out_file)

    def test_write_github_env_uses_env_and_explicit_path(self) -> None:
        env_file = self.tmp / "github_env.txt"
        with mock.patch.dict(os.environ, {"GITHUB_ENV": str(env_file)}, clear=False):
            write_github_env({"APP_VERSION_CODE": "42"})
        write_github_env({"NOTES": "a\nb"}, path=env_file)

        content = env_file.read_text(encoding="utf-8")
        self.assertIn("APP_VERSION_CODE=42\n", content)
        self.assertIn("NOTES<<GH_EOF_", content)
        self.assertIn("\na\nb\n", content)

        with mock.patch.dict(os.environ, {"GITHUB_ENV": ""}, clear=False), self.assertRaisesRegex(
            ValueError, "GITHUB_ENV is required"
        ):
            write_github_env({"KEY": "val"})

    def test_append_step_summary_behavior(self) -> None:
        summary_file = self.tmp / "summary.md"
        append_step_summary("### Heading", path=summary_file)
        append_step_summary("- item 1\n", path=summary_file)
        append_step_summary("", path=summary_file)
        self.assertEqual(summary_file.read_text(encoding="utf-8"), "### Heading\n- item 1\n")

        env_summary = self.tmp / "env_summary.md"
        with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(env_summary)}, clear=False):
            append_step_summary("from env")
        self.assertEqual(env_summary.read_text(encoding="utf-8"), "from env\n")

        with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": ""}, clear=False):
            append_step_summary("ignored when unset")


class WaitForRunArtifactTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-wait-artifact-"))
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_visible_immediately_with_zero_sleeps(self) -> None:
        endpoints: List[str] = []
        sleeps: List[float] = []

        def fake_fetch(endpoint: str) -> str:
            endpoints.append(endpoint)
            return json.dumps({"artifacts": [{"id": 999, "name": "github-pages", "expired": False}]})

        stdout = io.StringIO()
        with redirect_stdout(stdout):
            matched = wait_for_run_artifact(
                repository="AppEvol/agents-term",
                run_id="12345",
                artifact_name="github-pages",
                expected_artifact_id="999",
                sleep_fn=sleeps.append,
                api_fetch=fake_fetch,
            )

        self.assertEqual(matched, "999")
        self.assertEqual(sleeps, [])
        self.assertEqual(
            endpoints,
            ["repos/AppEvol/agents-term/actions/runs/12345/artifacts?name=github-pages&per_page=100"],
        )
        self.assertIn("id=999", stdout.getvalue())

    def test_exponential_backoff_and_filtering(self) -> None:
        responses: List[Optional[str]] = [
            None,
            "not-json",
            json.dumps([]),
            json.dumps({"artifacts": []}),
            json.dumps({"artifacts": [{"id": 111, "name": "github-pages", "expired": False}]}),
            json.dumps({"artifacts": [{"id": 999, "name": "other", "expired": False}]}),
            json.dumps({"artifacts": [{"id": 999, "name": "github-pages", "expired": True}]}),
            json.dumps({"artifacts": [{"id": 999, "name": "github-pages", "expired": False}]}),
        ]
        sleeps: List[float] = []
        call_index = 0

        def fake_fetch(_endpoint: str) -> Optional[str]:
            nonlocal call_index
            result = responses[min(call_index, len(responses) - 1)]
            call_index += 1
            return result

        with redirect_stdout(io.StringIO()):
            matched = wait_for_run_artifact(
                repository="AppEvol/agents-term",
                run_id="12345",
                artifact_name="github-pages",
                expected_artifact_id="999",
                max_attempts=8,
                initial_delay_seconds=1,
                max_delay_seconds=4,
                sleep_fn=sleeps.append,
                api_fetch=fake_fetch,
            )

        self.assertEqual(matched, "999")
        self.assertEqual(call_index, 8)
        self.assertEqual(sleeps, [1, 2, 4, 4, 4, 4, 4])

    def test_matches_any_id_when_expected_id_omitted(self) -> None:
        payload = json.dumps(
            {
                "artifacts": [
                    {"id": "", "name": "github-pages", "expired": False},
                    {"id": 555, "name": "github-pages", "expired": True},
                    {"id": 777, "name": "github-pages", "expired": False},
                ]
            }
        )
        with redirect_stdout(io.StringIO()):
            matched = wait_for_run_artifact(
                repository="AppEvol/agents-term",
                run_id="12345",
                artifact_name="github-pages",
                sleep_fn=lambda _s: None,
                api_fetch=lambda _ep: payload,
            )
        self.assertEqual(matched, "777")

    def test_raises_after_max_attempts(self) -> None:
        sleeps: List[float] = []
        with redirect_stdout(io.StringIO()), self.assertRaisesRegex(RuntimeError, r"id=999.*after 3 attempts"):
            wait_for_run_artifact(
                repository="AppEvol/agents-term",
                run_id="12345",
                artifact_name="github-pages",
                expected_artifact_id="999",
                max_attempts=3,
                initial_delay_seconds=1,
                max_delay_seconds=16,
                sleep_fn=sleeps.append,
                api_fetch=lambda _ep: json.dumps({"artifacts": []}),
            )
        self.assertEqual(sleeps, [1, 2])

    def test_validation_errors(self) -> None:
        with self.assertRaisesRegex(ValueError, "GITHUB_REPOSITORY"):
            wait_for_run_artifact(repository="", run_id="1", artifact_name="a")
        with self.assertRaisesRegex(ValueError, "GITHUB_RUN_ID"):
            wait_for_run_artifact(repository="o/r", run_id="", artifact_name="a")
        with self.assertRaisesRegex(ValueError, "ARTIFACT_NAME"):
            wait_for_run_artifact(repository="o/r", run_id="1", artifact_name="")
        with self.assertRaisesRegex(ValueError, "MAX_ATTEMPTS"):
            wait_for_run_artifact(repository="o/r", run_id="1", artifact_name="a", max_attempts=0)
        with self.assertRaisesRegex(ValueError, "non-negative"):
            wait_for_run_artifact(repository="o/r", run_id="1", artifact_name="a", initial_delay_seconds=-1)

    def test_wait_artifact_main_cli_and_env_with_fake_gh(self) -> None:
        responses_file = self.tmp / "responses.json"
        call_count_file = self.tmp / "calls.txt"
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
        responses_file.write_text(
            json.dumps(
                [
                    None,
                    {"artifacts": [{"id": 4242, "name": "github-pages", "expired": False}]},
                ]
            ),
            encoding="utf-8",
        )

        env = {
            "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}",
            "GITHUB_REPOSITORY": "AppEvol/agents-term",
            "GITHUB_RUN_ID": "888",
            "ARTIFACT_NAME": "github-pages",
            "EXPECTED_ARTIFACT_ID": "4242",
            "MAX_ATTEMPTS": "3",
            "INITIAL_DELAY_SECONDS": "0",
            "MAX_DELAY_SECONDS": "0",
        }
        stdout = io.StringIO()
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, env, clear=False), redirect_stdout(stdout), redirect_stderr(stderr):
            rc = wait_artifact_main([])
        self.assertEqual(rc, 0, msg=stderr.getvalue())
        self.assertEqual(call_count_file.read_text(encoding="utf-8"), "2")
        self.assertIn("id=4242", stdout.getvalue())

        # CLI flags override env vars and invalid MAX_ATTEMPTS returns 1.
        stderr = io.StringIO()
        with mock.patch.dict(os.environ, env, clear=False), redirect_stderr(stderr):
            rc = wait_artifact_main(["--max-attempts", "0"])
        self.assertEqual(rc, 1)
        self.assertIn("MAX_ATTEMPTS must be a positive integer", stderr.getvalue())

        # Missing required env var returns 1.
        stderr = io.StringIO()
        empty_env = {"GITHUB_REPOSITORY": "", "GITHUB_RUN_ID": "", "ARTIFACT_NAME": ""}
        with mock.patch.dict(os.environ, empty_env, clear=False), redirect_stderr(stderr):
            rc = wait_artifact_main([])
        self.assertEqual(rc, 1)
        self.assertIn("GITHUB_REPOSITORY is required", stderr.getvalue())


if __name__ == "__main__":
    unittest.main()
