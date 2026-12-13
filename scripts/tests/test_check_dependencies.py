"""Unit tests for scripts/check_dependencies.py and config/dependency-rules.json."""

from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path
from typing import Any, Dict

REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "scripts"))
import check_dependencies as checker  # noqa: E402


def _write(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")


def _minimal_valid_repo(root: Path) -> Dict[str, Any]:
    """Create a minimal synthetic repo layout covering all four rule sections."""
    _write(root / "daemon/src/sys/mod.rs", "pub fn ok() {}\n")
    _write(root / "daemon/src/server/mod.rs", "use crate::sys::ok;\npub fn serve() { ok(); }\n")

    _write(root / "android/core/trace/build.gradle.kts", "dependencies {}\n")
    _write(
        root / "android/core/data/build.gradle.kts",
        'dependencies { implementation(project(":core-trace")) }\n',
    )
    _write(
        root / "android/core/terminal/build.gradle.kts",
        'dependencies { implementation(project(":core-trace")) }\n',
    )
    _write(
        root / "android/core/terminal/src/main/java/com/appevol/agentsterm/terminal/TerminalFrame.kt",
        "package com.appevol.agentsterm.terminal\ndata class TerminalThemePalette(val bg: Int)\n",
    )
    _write(
        root / "android/app/build.gradle.kts",
        'dependencies { implementation(project(":core-data")); implementation(project(":core-terminal")) }\n',
    )
    _write(
        root / "android/app/src/main/java/com/appevol/agentsterm/ui/theme/Theme.kt",
        (
            "package com.appevol.agentsterm.ui.theme\n"
            "import com.appevol.agentsterm.R\n"
            "import com.appevol.agentsterm.terminal.TerminalThemePalette\n"
            "val p = TerminalThemePalette(0)\n"
        ),
    )
    _write(
        root / "android/app/src/main/java/com/appevol/agentsterm/terminal/PtySessionManager.kt",
        "package com.appevol.agentsterm.terminal\nclass PtySessionManager\n",
    )
    _write(
        root / "android/app/src/main/java/com/appevol/agentsterm/storage/Store.kt",
        "package com.appevol.agentsterm.storage\nclass Store\n",
    )

    _write(root / "infra/__init__.py", "ROOT = '.'\n")
    _write(root / "infra/policy/gate.py", "from infra import ROOT\n")
    _write(root / "infra/cli.py", "from infra.policy import gate\n")

    config: Dict[str, Any] = {
        "schema_version": 1,
        "rust_daemon": {
            "allowed": {"sys": [], "server": ["sys"]},
            "known_cycles": [],
            "allow_edges": {},
        },
        "android_gradle": {
            "allowed": {
                ":core-trace": [],
                ":core-data": [":core-trace"],
                ":core-terminal": [":core-trace"],
                ":app": [":core-data", ":core-terminal"],
            },
            "known_cycles": [],
            "allow_edges": {},
        },
        "android_app": {
            "allowed": {
                "ui/theme": [],
                "storage": [],
                "terminal": [],
            },
            "known_cycles": [],
            "allow_edges": {},
        },
        "python_infra": {
            "allowed": {
                "__init__": [],
                "policy": ["__init__"],
                "cli": ["policy"],
            },
            "known_cycles": [],
            "allow_edges": {},
        },
    }
    _write(root / "config/dependency-rules.json", json.dumps(config, indent=2) + "\n")
    return config


class DependencyRulesUnitTest(unittest.TestCase):
    def test_real_repository_passes(self) -> None:
        errors = checker.check_repository(REPO_ROOT, REPO_ROOT / "config/dependency-rules.json")
        self.assertEqual(errors, [])

    def test_minimal_synthetic_repo_passes(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _minimal_valid_repo(root)
            self.assertEqual(checker.check_repository(root, root / "config/dependency-rules.json"), [])

    def test_rust_detects_direct_and_grouped_imports_and_ignores_cfg_test(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _minimal_valid_repo(root)
            # Mid-file #[cfg(test)] and comments/raw strings must be ignored;
            # production code after #[cfg(test)] must still be scanned.
            _write(
                root / "daemon/src/sys/mod.rs",
                (
                    "// use crate::server::forbidden_comment;\n"
                    'const DOC: &str = r#"crate::server::in_string"#;\n'
                    "#[cfg(test)]\n"
                    "mod tests {\n"
                    "    use crate::server::allowed_in_tests;\n"
                    "}\n"
                    "pub fn prod_ok() {}\n"
                ),
            )
            self.assertEqual(checker.check_repository(root, root / "config/dependency-rules.json"), [])

            # Grouped `use crate::{server::foo};` in prod code must fail.
            _write(
                root / "daemon/src/sys/mod.rs",
                "use crate::{server::foo};\npub fn bad() {}\n",
            )
            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertEqual(len(errors), 1)
            self.assertIn("rust_daemon: forbidden dependency sys -> server", errors[0])

    def test_android_gradle_catches_reverse_core_dependency(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _minimal_valid_repo(root)
            _write(
                root / "android/core/trace/build.gradle.kts",
                'dependencies { // project(":core-data")\n implementation(project(":core-data")) }\n',
            )
            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertEqual(len(errors), 1)
            self.assertIn("android_gradle: forbidden dependency :core-trace -> :core-data", errors[0])

    def test_android_app_separates_core_terminal_from_app_terminal_and_catches_fq_ref(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _minimal_valid_repo(root)
            # Importing `:app`'s `PtySessionManager` from `ui/theme` must fail
            # (whereas `:core-terminal`'s `TerminalThemePalette` passed above).
            _write(
                root / "android/app/src/main/java/com/appevol/agentsterm/ui/theme/Theme.kt",
                (
                    "package com.appevol.agentsterm.ui.theme\n"
                    "val mgr = com.appevol.agentsterm.terminal.PtySessionManager()\n"
                ),
            )
            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertEqual(len(errors), 1)
            self.assertIn("android_app: forbidden dependency ui/theme -> terminal", errors[0])

    def test_android_gradle_discovers_feature_and_ui_modules_from_settings(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = _minimal_valid_repo(root)
            _write(
                root / "settings.gradle.kts",
                (
                    'project(":core-trace").projectDir = file("android/core/trace")\n'
                    'project(":core-data").projectDir = file("android/core/data")\n'
                    'project(":core-terminal").projectDir = file("android/core/terminal")\n'
                    'project(":ui-markdown").projectDir = file("android/ui/markdown")\n'
                    'project(":app").projectDir = file("android/app")\n'
                ),
            )
            _write(
                root / "android/ui/markdown/build.gradle.kts",
                'dependencies { implementation(project(":core-trace")) }\n',
            )
            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertEqual(len(errors), 1)
            self.assertIn("android_gradle: undeclared module/package ':ui-markdown'", errors[0])

            cfg["android_gradle"]["allowed"][":ui-markdown"] = [":core-trace"]
            _write(root / "config/dependency-rules.json", json.dumps(cfg, indent=2) + "\n")
            self.assertEqual(checker.check_repository(root, root / "config/dependency-rules.json"), [])

    def test_python_infra_catches_function_local_cycle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _minimal_valid_repo(root)
            _write(
                root / "infra/policy/gate.py",
                "def run():\n    from infra.cli import main\n    return main\n",
            )
            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertEqual(len(errors), 1)
            self.assertIn("python_infra: forbidden dependency policy -> cli", errors[0])

    def test_rejects_undeclared_module_and_stale_allow_edge(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = _minimal_valid_repo(root)
            _write(root / "daemon/src/mystery/mod.rs", "pub fn x() {}\n")
            cfg["rust_daemon"]["allow_edges"] = {"daemon/src/sys/mod.rs": ["server"]}
            _write(root / "config/dependency-rules.json", json.dumps(cfg, indent=2) + "\n")

            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            joined = "\n".join(errors)
            self.assertIn("undeclared module/package 'mystery'", joined)
            self.assertIn("stale allow_edges entry daemon/src/sys/mod.rs -> server", joined)

    def test_schema_rejects_undeclared_cycle_in_allowed_rules(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            cfg = _minimal_valid_repo(root)
            cfg["rust_daemon"]["allowed"]["sys"] = ["server"]
            _write(root / "config/dependency-rules.json", json.dumps(cfg, indent=2) + "\n")

            errors = checker.check_repository(root, root / "config/dependency-rules.json")
            self.assertTrue(any("undeclared dependency cycle" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
