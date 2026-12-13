"""Unit tests for scripts/check_file_sizes.py."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import check_file_sizes  # noqa: E402


def _write_lines(path: Path, count: int) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("".join(f"line {i}\n" for i in range(count)), encoding="utf-8")


class CheckFileSizesTest(unittest.TestCase):
    def _make_config(self, root: Path, rules: list) -> Path:
        cfg = root / "config" / "file-size-ratchets.json"
        cfg.parent.mkdir(parents=True, exist_ok=True)
        cfg.write_text(json.dumps({"schema_version": 1, "rules": rules}), encoding="utf-8")
        return cfg

    def test_passes_under_limit_and_within_ratchet(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_lines(root / "android/app/src/main/java/A.kt", 120)
            _write_lines(root / "android/app/src/test/java/HugeTest.kt", 5000)
            _write_lines(root / "daemon/src/big.rs", 2150)
            _write_lines(root / "daemon/src/big_tests.rs", 4000)
            cfg = self._make_config(
                root,
                [
                    {
                        "name": "android_kotlin",
                        "roots": ["android"],
                        "include_globs": ["**/src/main/**/*.kt"],
                        "exclude_globs": [],
                        "max_lines": 2000,
                        "tighten_slack": 50,
                        "ratchets": {},
                    },
                    {
                        "name": "rust_daemon",
                        "roots": ["daemon/src"],
                        "include_globs": ["**/*.rs"],
                        "exclude_globs": ["**/*tests*.rs"],
                        "max_lines": 2000,
                        "tighten_slack": 50,
                        "ratchets": {"daemon/src/big.rs": 2160},
                    },
                ],
            )
            errors, summary = check_file_sizes.check_file_sizes(root, cfg)
            self.assertEqual(errors, [])
            self.assertEqual(summary, {"android_kotlin": 1, "rust_daemon": 1})

    def test_fails_when_unratcheted_file_exceeds_limit(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_lines(root / "daemon/src/huge.rs", 2001)
            cfg = self._make_config(
                root,
                [
                    {
                        "name": "rust_daemon",
                        "roots": ["daemon/src"],
                        "include_globs": ["**/*.rs"],
                        "exclude_globs": [],
                        "max_lines": 2000,
                        "tighten_slack": 50,
                        "ratchets": {},
                    }
                ],
            )
            errors, _ = check_file_sizes.check_file_sizes(root, cfg)
            self.assertEqual(len(errors), 1)
            self.assertIn("daemon/src/huge.rs has 2001 lines", errors[0])

    def test_fails_when_ratcheted_file_grows(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_lines(root / "daemon/src/big.rs", 2201)
            cfg = self._make_config(
                root,
                [
                    {
                        "name": "rust_daemon",
                        "roots": ["daemon/src"],
                        "include_globs": ["**/*.rs"],
                        "exclude_globs": [],
                        "max_lines": 2000,
                        "tighten_slack": 50,
                        "ratchets": {"daemon/src/big.rs": 2200},
                    }
                ],
            )
            errors, _ = check_file_sizes.check_file_sizes(root, cfg)
            self.assertEqual(len(errors), 1)
            self.assertIn("grew to 2201 lines (ratchet cap: 2200)", errors[0])

    def test_fails_on_stale_or_loose_ratchets(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_lines(root / "daemon/src/shrunk.rs", 1900)
            _write_lines(root / "daemon/src/looser.rs", 2050)
            cfg = self._make_config(
                root,
                [
                    {
                        "name": "rust_daemon",
                        "roots": ["daemon/src"],
                        "include_globs": ["**/*.rs"],
                        "exclude_globs": [],
                        "max_lines": 2000,
                        "tighten_slack": 50,
                        "ratchets": {
                            "daemon/src/shrunk.rs": 2100,
                            "daemon/src/looser.rs": 2150,
                            "daemon/src/deleted.rs": 2200,
                        },
                    }
                ],
            )
            errors, _ = check_file_sizes.check_file_sizes(root, cfg)
            self.assertEqual(len(errors), 3)
            joined = "\n".join(errors)
            self.assertIn("stale ratchet for daemon/src/shrunk.rs", joined)
            self.assertIn("loose ratchet for daemon/src/looser.rs", joined)
            self.assertIn("stale ratchet for missing or excluded file daemon/src/deleted.rs", joined)

    def test_repo_config_is_valid_and_passes(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent.parent
        cfg = repo_root / "config" / "file-size-ratchets.json"
        errors, summary = check_file_sizes.check_file_sizes(repo_root, cfg)
        self.assertEqual(errors, [])
        self.assertGreater(summary.get("android_kotlin", 0), 50)
        self.assertGreater(summary.get("rust_daemon", 0), 30)


if __name__ == "__main__":
    unittest.main()
