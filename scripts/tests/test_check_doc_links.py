"""Unit tests for scripts/check_doc_links.py."""

from __future__ import annotations

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Dict, List

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import check_doc_links  # noqa: E402


class CheckDocLinksTest(unittest.TestCase):
    def _errors(self, files: Dict[str, str], untracked: Dict[str, str] | None = None) -> List[str]:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            self._write(root, {"src/main.rs": "", **files})
            subprocess.run(["git", "-C", str(root), "add", "-A"], check=True)
            self._write(root, untracked or {})
            return check_doc_links.check_doc_links(root)[0]

    @staticmethod
    def _write(root: Path, files: Dict[str, str]) -> None:
        for name, text in files.items():
            path = root / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")

    def test_accepts_existing_files_directories_anchors_and_urls(self) -> None:
        doc = (
            "[a](../src/main.rs) [b](../src/) [c](#section) [d](https://example.com/x.md)\n"
            "[e](guide.md#part) `src/main.rs:12` `src/` `src/main.rs`\n"
            "[ref]: ../src/main.rs\n"
        )
        self.assertEqual(self._errors({"docs/guide.md": doc}), [])

    def test_reports_broken_links_with_file_and_line(self) -> None:
        errors = self._errors({"docs/guide.md": "ok\n[`main`](../src/gone.rs#L4)\n![i](no.png)\n[ref]: nope.md\n"})
        self.assertEqual(
            errors,
            [
                "docs/guide.md:2: broken link: ../src/gone.rs#L4",
                "docs/guide.md:3: broken link: no.png",
                "docs/guide.md:4: broken link: nope.md",
            ],
        )

    def test_reports_missing_backticked_repository_paths(self) -> None:
        errors = self._errors({"README.md": "See `src/old.rs` and `src/olddir/`.\n"})
        self.assertEqual(
            errors,
            ["README.md:1: path does not exist: src/old.rs", "README.md:1: path does not exist: src/olddir/"],
        )

    def test_skips_patterns_other_roots_commands_and_fences(self) -> None:
        doc = (
            "`src/*.rs` `src/<name>.rs` `src/{a,b}.rs` `src/.../x.rs` `other/x.rs` `cat src/x.rs` `x.rs`\n"
            "```sh\n`src/gone.rs` [x](gone.md)\n```\n"
            "`[x](gone.md)`\n"
        )
        self.assertEqual(self._errors({"README.md": doc}), [])

    def test_checking_resumes_after_a_fence(self) -> None:
        errors = self._errors({"README.md": "````md\n```\n`src/a.rs`\n```\n````\n`src/b.rs`\n"})
        self.assertEqual(errors, ["README.md:6: path does not exist: src/b.rs"])

    def test_skips_git_ignored_build_outputs(self) -> None:
        self.assertEqual(self._errors({".gitignore": "build/\n", "README.md": "`src/build/out.so`\n"}), [])

    def test_untracked_files_do_not_satisfy_a_link(self) -> None:
        errors = self._errors({"README.md": "[x](src/new.rs)\n"}, untracked={"src/new.rs": ""})
        self.assertEqual(errors, ["README.md:1: broken link: src/new.rs"])

    def test_skips_feature_logs_and_renderer_fixtures(self) -> None:
        files = {
            "docs/features_logs/2026-01-05/a.md": "[x](gone.md)\n",
            "android/ui/src/test/resources/a.md": "[x](gone.md)\n",
        }
        self.assertEqual(self._errors(files), [])


if __name__ == "__main__":
    unittest.main()
