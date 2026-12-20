"""Unit tests for scripts/check_compose_stability.py."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict, Optional

SCRIPTS_DIR = Path(__file__).resolve().parent.parent
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import check_compose_stability as checker  # noqa: E402


class CheckComposeStabilityTest(unittest.TestCase):
    def _write_fixture(
        self,
        root: Path,
        report_text: str,
        *,
        allow_non_skippable: Optional[Dict[str, Any]] = None,
        allow_unstable_params: Optional[Dict[str, Any]] = None,
        stability_conf_text: Optional[str] = None,
        min_guarded: int = 1,
    ) -> Path:
        report = root / "android/app/build/compose_compiler/debug/app-composables.txt"
        report.parent.mkdir(parents=True, exist_ok=True)
        report.write_text(report_text, encoding="utf-8")

        stability_rel = ""
        if stability_conf_text is not None:
            stability_rel = "config/compose-stability.conf"
            conf = root / stability_rel
            conf.parent.mkdir(parents=True, exist_ok=True)
            conf.write_text(stability_conf_text, encoding="utf-8")

        cfg = root / "config/compose-stability-guard.json"
        cfg.parent.mkdir(parents=True, exist_ok=True)
        cfg.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "report_path": "android/app/build/compose_compiler/debug/app-composables.txt",
                    "stability_config_path": stability_rel,
                    "min_guarded_composables": min_guarded,
                    "guarded_package_prefixes": [
                        "com.appevol.agentsterm.ui.chat.",
                        "com.appevol.agentsterm.ui.terminal.",
                    ],
                    "allow_non_skippable": allow_non_skippable or {},
                    "allow_unstable_params": allow_unstable_params or {},
                }
            ),
            encoding="utf-8",
        )
        return cfg

    def test_passes_clean_hot_composables_and_ignores_non_hot(self) -> None:
        report = """\
restartable skippable scheme("[androidx.compose.ui.UiComposable]") fun com.appevol.agentsterm.ui.chat.ChatBubble(
  stable message: ChatMessage
  stable modifier: Modifier? = @static <expression>
)
restartable fun com.appevol.agentsterm.ui.other.OtherScreen(
  unstable foo: SomeUnstable
)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = self._write_fixture(root, report)
            errors, stats = checker.check_compose_stability(root, cfg)
            self.assertEqual(errors, [])
            self.assertEqual(stats["guarded_composables"], 1)
            self.assertEqual(stats["total_composables"], 2)

    def test_fails_on_non_skippable_and_unstable_param(self) -> None:
        report = """\
restartable scheme("[androidx.compose.ui.UiComposable]") fun com.appevol.agentsterm.ui.chat.BadRow(
  unstable state: MutableStateHolder
)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = self._write_fixture(root, report)
            errors, _ = checker.check_compose_stability(root, cfg)
            self.assertEqual(len(errors), 2)
            joined = "\n".join(errors)
            self.assertIn("non-skippable restartable composable: com.appevol.agentsterm.ui.chat.BadRow", joined)
            self.assertIn("unstable parameter in hot composable com.appevol.agentsterm.ui.chat.BadRow", joined)

    def test_fails_on_stale_allowlist_entries(self) -> None:
        report = """\
restartable skippable fun com.appevol.agentsterm.ui.terminal.TerminalGridCanvas(
  stable resizeKey: String
)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = self._write_fixture(
                root,
                report,
                allow_non_skippable={"com.appevol.agentsterm.ui.terminal.TerminalGridCanvas": "old"},
                allow_unstable_params={
                    "com.appevol.agentsterm.ui.terminal.TerminalGridCanvas": {"resizeKey": "now a String"}
                },
            )
            errors, _ = checker.check_compose_stability(root, cfg)
            self.assertEqual(len(errors), 2)
            joined = "\n".join(errors)
            self.assertIn("stale allow_non_skippable entry", joined)
            self.assertIn("stale allow_unstable_params entry", joined)

    def test_verifies_stability_conf_rejects_mutable_and_wildcard_entries(self) -> None:
        report = """\
restartable skippable fun com.appevol.agentsterm.ui.chat.Row(
  stable item: GoodModel
)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            src = root / "android/core/data/src/main/java/com/appevol/agentsterm/data/Models.kt"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(
                "package com.appevol.agentsterm.data\n"
                "data class GoodModel(val id: String)\n"
                "data class MutableModel(var count: Int)\n"
                'data class UrlAndMutable(val url: String = "https://example.com", var count: Int = 0)\n'
                'data class ImmutableWithKeywordInString(val note: String = "var fake = 1")\n',
                encoding="utf-8",
            )
            cfg = self._write_fixture(
                root,
                report,
                stability_conf_text=(
                    "com.appevol.agentsterm.data.GoodModel\n"
                    "com.appevol.agentsterm.data.MutableModel\n"
                    "com.appevol.agentsterm.data.UrlAndMutable\n"
                    "com.appevol.agentsterm.data.ImmutableWithKeywordInString\n"
                    "com.appevol.agentsterm.data.MissingModel\n"
                    "com.appevol.agentsterm.data.*\n"
                ),
            )
            errors, _ = checker.check_compose_stability(root, cfg)
            joined = "\n".join(errors)
            self.assertIn("MutableModel", joined)
            self.assertIn("UrlAndMutable", joined)
            self.assertIn("MissingModel", joined)
            self.assertIn("wildcard entry", joined)
            self.assertNotIn("GoodModel", joined)
            self.assertNotIn("ImmutableWithKeywordInString", joined)

    def test_aggregates_multiple_report_paths(self) -> None:
        report_a = """\
restartable skippable fun com.appevol.agentsterm.ui.chat.Row(
  stable item: GoodModel
)
"""
        report_b = """\
restartable skippable fun com.appevol.agentsterm.ui.markdown.MarkdownText(
  stable markdown: String
)
"""
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            p_a = root / "android/app/build/compose_compiler/debug/app-composables.txt"
            p_b = root / "android/ui/markdown/build/compose_compiler/debug/ui-markdown-composables.txt"
            p_a.parent.mkdir(parents=True, exist_ok=True)
            p_b.parent.mkdir(parents=True, exist_ok=True)
            p_a.write_text(report_a, encoding="utf-8")
            p_b.write_text(report_b, encoding="utf-8")
            cfg = root / "config/compose-stability-guard.json"
            cfg.parent.mkdir(parents=True, exist_ok=True)
            cfg.write_text(
                json.dumps(
                    {
                        "schema_version": 1,
                        "report_paths": [
                            "android/app/build/compose_compiler/debug/app-composables.txt",
                            "android/ui/markdown/build/compose_compiler/debug/ui-markdown-composables.txt",
                        ],
                        "min_guarded_composables": 2,
                        "guarded_package_prefixes": [
                            "com.appevol.agentsterm.ui.chat.",
                            "com.appevol.agentsterm.ui.markdown.",
                        ],
                    }
                ),
                encoding="utf-8",
            )
            errors, stats = checker.check_compose_stability(root, cfg)
            self.assertEqual(errors, [])
            self.assertEqual(stats["guarded_composables"], 2)

    def test_repo_stability_conf_is_valid(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent.parent
        errors = checker.verify_stability_conf(repo_root, repo_root / "config/compose-stability.conf")
        self.assertEqual(errors, [])


if __name__ == "__main__":
    unittest.main()
