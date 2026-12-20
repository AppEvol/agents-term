"""Tests for scripts/check_unit_test_io.py."""

from __future__ import annotations

import shutil
import tempfile
import unittest
from pathlib import Path

from scripts import check_unit_test_io


def _seed_valid_repo(root: Path) -> None:
    test_io = root / check_unit_test_io.TEST_IO_REL
    test_io.parent.mkdir(parents=True, exist_ok=True)
    test_io.write_text(
        """
package com.appevol.agentsterm.testing

enum class RepoTestInput(val repoRelativePath: String) {
    CONTRACTS_WIRE_V1("contracts/wire-v1"),
    TLA_SPECS("specs/tla"),
    TLA_RUNNER_SCRIPT("scripts/run-tla-checks.sh"),
    DAEMON_BUILD_HASH_SCRIPT("scripts/daemon_build_hash.py"),
    APP_SNAPSHOTS("android/app/src/test/snapshots"),
    UI_MARKDOWN_SNAPSHOTS("android/ui/markdown/src/test/snapshots"),
}
""".strip()
        + "\n",
        encoding="utf-8",
    )

    root_build = root / check_unit_test_io.ROOT_BUILD_REL
    root_build.parent.mkdir(parents=True, exist_ok=True)
    root_build.write_text(
        """
val ghosttyHostLibFile = project(":feature-terminal").layout.buildDirectory.file("ghostty-vt/host/libghostty_vt_jni.so")
val themeEncapsulationSourceDirs = emptyList<Pair<String, java.io.File>>()
project(":core-sync").tasks.withType<Test>().configureEach {
    inputs.dir(rootProject.file("specs/tla")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.file("scripts/run-tla-checks.sh")).withPathSensitivity(PathSensitivity.RELATIVE)
}
project(":feature-terminal").tasks.withType<Test>().configureEach {
    inputs.file(ghosttyHostLibFile).withPathSensitivity(PathSensitivity.NAME_ONLY)
}
project(":app").tasks.withType<Test>().configureEach {
    inputs.file(ghosttyHostLibFile).withPathSensitivity(PathSensitivity.NAME_ONLY)
    inputs.file(rootProject.file("scripts/daemon_build_hash.py")).withPathSensitivity(PathSensitivity.RELATIVE)
    themeEncapsulationSourceDirs.forEach { }
}
project(":core-testing").tasks.withType<Test>().configureEach {
    themeEncapsulationSourceDirs.forEach { }
}
""".strip()
        + "\n",
        encoding="utf-8",
    )

    app_build = root / check_unit_test_io.APP_BUILD_REL
    app_build.parent.mkdir(parents=True, exist_ok=True)
    app_build.write_text(
        """
test.inputs.dir("src/test/snapshots").withPathSensitivity(PathSensitivity.RELATIVE)
test.inputs.dir(rootProject.file("contracts")).withPathSensitivity(PathSensitivity.RELATIVE)
""".strip()
        + "\n",
        encoding="utf-8",
    )

    sdk_logic = root / check_unit_test_io.SDK_LOGIC_REL
    sdk_logic.parent.mkdir(parents=True, exist_ok=True)
    sdk_logic.write_text(
        """
val snapshotsDir = file("src/test/snapshots")
val contractsDir = rootProject.file("contracts")
test.inputs.dir(snapshotsDir).withPathSensitivity(PathSensitivity.RELATIVE)
test.inputs.dir(contractsDir).withPathSensitivity(PathSensitivity.RELATIVE)
""".strip()
        + "\n",
        encoding="utf-8",
    )


class CheckUnitTestIoTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-unit-io-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        _seed_valid_repo(self.tmp)

    def _write_test_kt(self, rel: str, content: str) -> None:
        path = self.tmp / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(content, encoding="utf-8")

    def test_valid_repo_and_type_only_file_import_pass(self) -> None:
        self._write_test_kt(
            "android/app/src/test/java/SampleTest.kt",
            """
import java.io.File
class SampleTest {
    // File("commented-out") and ProcessBuilder("ignored") are ignored in comments.
    val literal = "File(x) ProcessBuilder(y) System.getProperty(\\"user.dir\\")"
    fun helper(f: File): File = f
    fun exec(cmd: String): String = cmd
    fun call() = exec("ok")
}
""",
        )
        self.assertEqual(check_unit_test_io.check_unit_test_io(self.tmp), [])

    def test_flags_raw_filesystem_and_process_apis(self) -> None:
        cases = [
            ("File constructor", 'val f = File("/etc/passwd")'),
            ("qualified File constructor", 'val f = java.io.File("a")'),
            ("File.createTempFile", 'val f = File.createTempFile("a", "b")'),
            ("wildcard java.io import", "import java.io.*"),
            ("aliased File import", "import java.io.File as F"),
            ("java.nio.file import", "import java.nio.file.Files"),
            ("kotlin.io.path import", "import kotlin.io.path.createTempDirectory"),
            ("FileOutputStream", 'val s = FileOutputStream("out")'),
            ("ProcessBuilder", 'ProcessBuilder("sh").start()'),
            ("Runtime.getRuntime", "Runtime.getRuntime()"),
            ("user.dir property", 'System.getProperty("user.dir")'),
            ("user.home property", 'System.getProperty("user.home")'),
            ("java.io.tmpdir property", 'System.getProperty("java.io.tmpdir")'),
            ("MARKDOWN_RENDER_DUMP env", 'System.getenv("MARKDOWN_RENDER_DUMP")'),
            ("FileChannel", "FileChannel.open(p)"),
            ("okio FileSystem", "FileSystem.SYSTEM"),
        ]
        for label, snippet in cases:
            with self.subTest(label=label):
                self._write_test_kt("android/app/src/test/java/BadTest.kt", f"class Bad {{\n  {snippet}\n}}\n")
                errors = check_unit_test_io.check_unit_test_io(self.tmp)
                self.assertTrue(errors, f"expected violation for {label}")

    def test_flags_unverified_repo_input_and_missing_gradle_input(self) -> None:
        test_io = self.tmp / check_unit_test_io.TEST_IO_REL
        original = test_io.read_text(encoding="utf-8")
        test_io.write_text(
            original.replace("}\n", '    NEW_INPUT("docs/secret.md"),\n}\n'),
            encoding="utf-8",
        )
        errors = check_unit_test_io.check_unit_test_io(self.tmp)
        self.assertTrue(any("unverified RepoTestInput.NEW_INPUT" in e for e in errors), errors)

        test_io.write_text(original, encoding="utf-8")
        root_build = self.tmp / check_unit_test_io.ROOT_BUILD_REL
        root_build.write_text(
            root_build.read_text(encoding="utf-8").replace(
                'rootProject.file("specs/tla")', 'rootProject.file("other")'
            ),
            encoding="utf-8",
        )
        errors = check_unit_test_io.check_unit_test_io(self.tmp)
        self.assertTrue(any("RepoTestInput.TLA_SPECS" in e for e in errors), errors)

    def test_real_repo_passes(self) -> None:
        repo_root = Path(__file__).resolve().parent.parent.parent
        self.assertEqual(check_unit_test_io.check_unit_test_io(repo_root), [])


if __name__ == "__main__":
    unittest.main()
