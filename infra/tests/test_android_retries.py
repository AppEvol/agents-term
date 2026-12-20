"""Android release gates must reject partial suites, serialize safely, and configure ADB tunnels."""

from __future__ import annotations

import fcntl
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from typing import Dict, Optional

from infra import REPO_ROOT
from infra.runners import android_retries

RUNNER_CMD = [sys.executable, "-m", "infra", "android-retries"]
E2E_RUNNER_CMD = [sys.executable, "-m", "infra", "android-e2e"]


def _wait_for_path(path: Path, timeout: float = 10.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.exists():
            return
        time.sleep(0.02)
    raise AssertionError(f"Timed out waiting for {path}")


def _write_sync_gradle(root: Path, suite: str) -> None:
    results_dir = (
        "android/app/build/test-results/testDebugUnitTest"
        if suite == "android-unit"
        else "android/app/build/outputs/androidTest-results/connected"
    )
    extra_output = (
        'print("Running tests on devices: test(AVD) - 15")\nprint("BUILD SUCCESSFUL in 1s")\n'
        if suite == "android-e2e"
        else ""
    )
    fake_gradle = root / "gradle"
    fake_gradle.write_text(
        f"""#!/usr/bin/env python3
import os, sys, time
from pathlib import Path

run_id = os.environ["RUN_ID"]
sync_dir = Path(os.environ["SYNC_DIR"])
events = sync_dir / "events.log"
with events.open("a", encoding="utf-8") as log:
    log.write(f"enter:{{run_id}}\\n")
(sync_dir / f"{{run_id}}-entered").write_text("ok", encoding="utf-8")

wait_for = os.environ.get("WAIT_FOR_FILE")
if wait_for:
    target = Path(wait_for)
    deadline = time.monotonic() + 10.0
    while not target.exists():
        if time.monotonic() >= deadline:
            print(f"Timed out waiting for {{target}}", file=sys.stderr)
            sys.exit(1)
        time.sleep(0.02)

path = Path({results_dir!r})
path.mkdir(parents=True, exist_ok=True)
(path / "TEST-Example.xml").write_text(
    '<testsuite tests="1"><testcase classname="Example" name="ok"/></testsuite>',
    encoding="utf-8",
)
{extra_output}
with events.open("a", encoding="utf-8") as log:
    log.write(f"exit:{{run_id}}\\n")
""",
        encoding="utf-8",
    )
    fake_gradle.chmod(0o755)


class AndroidTestRetryTest(unittest.TestCase):
    def _runner_env(self, root: Path, lock_dir: Path, extra: Optional[Dict[str, str]] = None) -> Dict[str, str]:
        existing_pythonpath = os.environ.get("PYTHONPATH", "")
        pythonpath = f"{REPO_ROOT}{os.pathsep}{existing_pythonpath}" if existing_pythonpath else str(REPO_ROOT)
        env = {
            **os.environ,
            "PATH": f"{root}:{os.environ['PATH']}",
            "PYTHONPATH": pythonpath,
            "AGENTSTERM_LOCK_DIR": str(lock_dir),
        }
        if extra:
            env.update(extra)
        return env

    def run_fixture(self, root: Path, lock_dir: Path, scenario: str) -> subprocess.CompletedProcess:
        fake_gradle = root / "gradle"
        fake_gradle.write_text(
            """#!/usr/bin/env python3
import os, sys
from pathlib import Path
scenario = os.environ["SCENARIO"]
retry = any("RunnerArguments.class=" in arg for arg in sys.argv)
name = "other" if retry and scenario == "wrong-case" else "flaky"
path = Path("android/app/build/outputs/androidTest-results/connected")
path.mkdir(parents=True)
failure = "" if retry else "<failure>original</failure>"
(path / "TEST-device.xml").write_text(
    '<testsuites tests="1">'
    f'<testsuite tests="1"><testcase classname="Example" name="{name}">{failure}</testcase></testsuite>'
    '</testsuites>'
)
if scenario != "no-device-run":
    print("Running tests on devices: test(AVD) - 15")
if not retry:
    print("Execution failed for task ':app:connectedDebugAndroidTest'.")
    print("> There were failing tests. See the report at: file:///test-report")
    if scenario != "crashed":
        print("BUILD FAILED in 1s")
    sys.exit(1)
print("BUILD SUCCESSFUL in 1s")
assert "-Pandroid.testInstrumentationRunnerArguments.class=Example#flaky" in sys.argv
assert "-Pandroid.testInstrumentationRunnerArguments.realVmDaemonPort=7591" in sys.argv
""",
            encoding="utf-8",
        )
        fake_gradle.chmod(0o755)
        return subprocess.run(
            [
                *RUNNER_CMD,
                "android-e2e",
                "-Pandroid.testInstrumentationRunnerArguments.realVmDaemonPort=7591",
            ],
            cwd=root,
            env=self._runner_env(root, lock_dir, {"SCENARIO": scenario}),
            capture_output=True,
            text=True,
        )

    def test_qualified_emulator_retries_and_incomplete_runs(self) -> None:
        for scenario, exit_code, count, attempts in (
            ("recovers", 0, 3, 2),
            ("wrong-case", 1, 1, 1),
            ("crashed", 1, 1, 0),
            ("no-device-run", 1, 1, 0),
        ):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                root = base / "checkout"
                root.mkdir()
                lock_dir = base / "locks"
                proc = self.run_fixture(root, lock_dir, scenario)
                self.assertEqual(proc.returncode, exit_code, proc.stdout + proc.stderr)
                raw = root / "android/app/build/ci-test-attempts/android-e2e"
                self.assertEqual(len(list(raw.glob("failure-*/attempt-*/results/TEST-device.xml"))), attempts)
                reports = [json.loads(p.read_text()) for p in root.glob("allure-results/android-e2e/*-result.json")]
                self.assertEqual(len(reports), count)
                self.assertEqual({r["fullName"] for r in reports}, {"Example.flaky"})
                self.assertEqual(sum(r["status"] == "failed" for r in reports), 1)

    def test_unit_runs_serialize_within_same_checkout(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "checkout"
            sync_dir = base / "sync"
            lock_dir = base / "locks"
            root.mkdir()
            sync_dir.mkdir()
            _write_sync_gradle(root, "android-unit")
            release = sync_dir / "release-first"

            env_first = self._runner_env(
                root,
                lock_dir,
                {"RUN_ID": "first", "SYNC_DIR": str(sync_dir), "WAIT_FOR_FILE": str(release)},
            )
            env_second = self._runner_env(
                root,
                lock_dir,
                {"RUN_ID": "second", "SYNC_DIR": str(sync_dir)},
            )

            with subprocess.Popen(
                [*RUNNER_CMD, "android-unit"],
                cwd=root,
                env=env_first,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as first:
                _wait_for_path(sync_dir / "first-entered")
                with subprocess.Popen(
                    [*RUNNER_CMD, "android-unit"],
                    cwd=root,
                    env=env_second,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                ) as second:
                    assert second.stderr is not None
                    notice = second.stderr.readline()
                    self.assertIn("waiting for lock", notice)
                    self.assertIn("in this checkout", notice)
                    self.assertFalse((sync_dir / "second-entered").exists())
                    release.write_text("go", encoding="utf-8")
                    out2, err2 = second.communicate(timeout=15)
                out1, err1 = first.communicate(timeout=15)

            self.assertEqual(first.returncode, 0, out1 + err1)
            self.assertEqual(second.returncode, 0, out2 + notice + err2)
            events = (sync_dir / "events.log").read_text(encoding="utf-8").splitlines()
            self.assertEqual(events, ["enter:first", "exit:first", "enter:second", "exit:second"])

    def test_unit_runs_in_different_checkouts_run_in_parallel(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root_a = base / "worktree-a"
            root_b = base / "worktree-b"
            sync_dir = base / "sync"
            lock_dir = base / "locks"
            for directory in (root_a, root_b, sync_dir):
                directory.mkdir()
            _write_sync_gradle(root_a, "android-unit")
            _write_sync_gradle(root_b, "android-unit")

            env_a = self._runner_env(
                root_a,
                lock_dir,
                {
                    "RUN_ID": "a",
                    "SYNC_DIR": str(sync_dir),
                    "WAIT_FOR_FILE": str(sync_dir / "b-entered"),
                },
            )
            env_b = self._runner_env(
                root_b,
                lock_dir,
                {
                    "RUN_ID": "b",
                    "SYNC_DIR": str(sync_dir),
                    "WAIT_FOR_FILE": str(sync_dir / "a-entered"),
                },
            )

            with subprocess.Popen(
                [*RUNNER_CMD, "android-unit"],
                cwd=root_a,
                env=env_a,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as proc_a:
                with subprocess.Popen(
                    [*RUNNER_CMD, "android-unit"],
                    cwd=root_b,
                    env=env_b,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                ) as proc_b:
                    out_b, err_b = proc_b.communicate(timeout=15)
                out_a, err_a = proc_a.communicate(timeout=15)

            self.assertEqual(proc_a.returncode, 0, out_a + err_a)
            self.assertEqual(proc_b.returncode, 0, out_b + err_b)
            self.assertNotIn("waiting for lock", err_a)
            self.assertNotIn("waiting for lock", err_b)

    def test_e2e_runs_serialize_across_different_checkouts_on_same_vm(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root_a = base / "worktree-a"
            root_b = base / "worktree-b"
            sync_dir = base / "sync"
            lock_dir = base / "locks"
            for directory in (root_a, root_b, sync_dir):
                directory.mkdir()
            _write_sync_gradle(root_a, "android-e2e")
            _write_sync_gradle(root_b, "android-e2e")
            release = sync_dir / "release-first"

            env_a = self._runner_env(
                root_a,
                lock_dir,
                {"RUN_ID": "first", "SYNC_DIR": str(sync_dir), "WAIT_FOR_FILE": str(release)},
            )
            env_b = self._runner_env(
                root_b,
                lock_dir,
                {"RUN_ID": "second", "SYNC_DIR": str(sync_dir)},
            )

            with subprocess.Popen(
                [*RUNNER_CMD, "android-e2e"],
                cwd=root_a,
                env=env_a,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as first:
                _wait_for_path(sync_dir / "first-entered")
                with subprocess.Popen(
                    [*RUNNER_CMD, "android-e2e"],
                    cwd=root_b,
                    env=env_b,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                ) as second:
                    assert second.stderr is not None
                    notice = second.stderr.readline()
                    self.assertIn("waiting for lock", notice)
                    self.assertIn("on this machine", notice)
                    self.assertFalse((sync_dir / "second-entered").exists())
                    release.write_text("go", encoding="utf-8")
                    out2, err2 = second.communicate(timeout=15)
                out1, err1 = first.communicate(timeout=15)

            self.assertEqual(first.returncode, 0, out1 + err1)
            self.assertEqual(second.returncode, 0, out2 + notice + err2)
            events = (sync_dir / "events.log").read_text(encoding="utf-8").splitlines()
            self.assertEqual(events, ["enter:first", "exit:first", "enter:second", "exit:second"])

    def test_lock_outside_build_survives_build_directory_deletion(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "checkout"
            sync_dir = base / "sync"
            lock_dir = base / "locks"
            build_dir = root / "android/app/build/ci-test-attempts"
            for directory in (root, sync_dir, build_dir):
                directory.mkdir(parents=True)
            _write_sync_gradle(root, "android-unit")

            prev_lock_dir = os.environ.get("AGENTSTERM_LOCK_DIR")
            os.environ["AGENTSTERM_LOCK_DIR"] = str(lock_dir)
            try:
                lock_path = android_retries.lock_path_for("android-unit", cwd=root)
            finally:
                if prev_lock_dir is None:
                    os.environ.pop("AGENTSTERM_LOCK_DIR", None)
                else:
                    os.environ["AGENTSTERM_LOCK_DIR"] = prev_lock_dir

            self.assertNotIn((root / "android/app/build").resolve(), lock_path.resolve().parents)

            with lock_path.open("a+", encoding="utf-8") as held:
                fcntl.flock(held, fcntl.LOCK_EX)
                # Simulating `gradle clean` while a lock is held must not break serialization.
                shutil.rmtree(root / "android/app/build")
                with subprocess.Popen(
                    [*RUNNER_CMD, "android-unit"],
                    cwd=root,
                    env=self._runner_env(root, lock_dir, {"RUN_ID": "after-clean", "SYNC_DIR": str(sync_dir)}),
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                ) as proc:
                    assert proc.stderr is not None
                    notice = proc.stderr.readline()
                    self.assertIn("waiting for lock", notice)
                    self.assertFalse((sync_dir / "after-clean-entered").exists())
                    fcntl.flock(held, fcntl.LOCK_UN)
                    out, err = proc.communicate(timeout=15)

            self.assertEqual(proc.returncode, 0, out + notice + err)
            events = (sync_dir / "events.log").read_text(encoding="utf-8").splitlines()
            self.assertEqual(events, ["enter:after-clean", "exit:after-clean"])

    def test_run_android_e2e_entrypoint_sets_up_adb_and_invokes_gradle(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "checkout"
            lock_dir = base / "locks"
            root.mkdir()
            adb_log = base / "adb.log"
            gradle_log = base / "gradle.log"

            fake_adb = root / "adb"
            fake_adb.write_text(
                f"""#!/usr/bin/env python3
import json, sys
with open({str(adb_log)!r}, "a", encoding="utf-8") as fh:
    fh.write(json.dumps(sys.argv[1:]) + "\\n")
if sys.argv[1:3] == ["shell", "wm"]:
    sys.exit(1)
""",
                encoding="utf-8",
            )
            fake_adb.chmod(0o755)

            fake_gradle = root / "gradle"
            fake_gradle.write_text(
                f"""#!/usr/bin/env python3
import json, sys
from pathlib import Path
with open({str(gradle_log)!r}, "w", encoding="utf-8") as fh:
    json.dump(sys.argv[1:], fh)
path = Path("android/app/build/outputs/androidTest-results/connected")
path.mkdir(parents=True, exist_ok=True)
(path / "TEST-E2e.xml").write_text(
    '<testsuite tests="1"><testcase classname="E2e" name="ok"/></testsuite>',
    encoding="utf-8",
)
print("Running tests on devices: test(AVD) - 15")
print("BUILD SUCCESSFUL in 1s")
""",
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)

            proc = subprocess.run(
                E2E_RUNNER_CMD,
                cwd=root,
                env=self._runner_env(root, lock_dir),
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
            adb_calls = [json.loads(line) for line in adb_log.read_text(encoding="utf-8").splitlines()]
            self.assertEqual(
                adb_calls[:2],
                [["reverse", "tcp:2222", "tcp:2222"], ["reverse", "tcp:7591", "tcp:7591"]],
            )
            self.assertIn(["shell", "wm", "dismiss-keyguard"], adb_calls)
            gradle_args = json.loads(gradle_log.read_text(encoding="utf-8"))
            self.assertIn(":app:connectedDebugAndroidTest", gradle_args)
            self.assertIn("--rerun", gradle_args)
            self.assertIn("-Pandroid.testInstrumentationRunnerArguments.realVmSshPort=2222", gradle_args)
            self.assertIn("-Pandroid.testInstrumentationRunnerArguments.realVmDaemonPort=7591", gradle_args)

    def _setup_multi_module_checkout(self, root: Path) -> None:
        (root / "settings.gradle.kts").write_text(
            """
include(":app")
project(":app").projectDir = file("android/app")
include(":core-data")
project(":core-data").projectDir = file("android/core/data")
include(":core-markdown")
project(":core-markdown").projectDir = file("android/core/markdown")
include(":core-testing")
project(":core-testing").projectDir = file("android/core/testing")
include(":microbenchmark")
project(":microbenchmark").projectDir = file("android/benchmarks/micro")
""".strip()
            + "\n",
            encoding="utf-8",
        )
        for rel in (
            "android/app/src/test/java/AppTest.kt",
            "android/core/data/src/test/java/DataTest.kt",
            "android/core/markdown/src/test/java/MarkdownTest.kt",
            "android/core/testing/src/test/java/TestingTest.kt",
        ):
            path = root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("class DummyTest\n", encoding="utf-8")
        (root / "android/core/testing/build.gradle.kts").write_text(
            "plugins {\n    alias(libs.plugins.kotlin.jvm)\n}\n",
            encoding="utf-8",
        )
        (root / "android/benchmarks/micro/src/androidTest/java").mkdir(parents=True, exist_ok=True)

    def test_multi_module_unit_discovers_only_testable_modules_and_retries_owning_module(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            root = base / "checkout"
            lock_dir = base / "locks"
            root.mkdir()
            self._setup_multi_module_checkout(root)

            targets = android_retries.resolve_targets("android-unit", repo_root=root)
            self.assertEqual(
                [t.task for t in targets],
                [
                    ":app:testDebugUnitTest",
                    ":core-data:testDebugUnitTest",
                    ":core-markdown:testDebugUnitTest",
                    ":core-testing:test",
                ],
            )

            calls_log = base / "gradle-calls.log"
            fake_gradle = root / "gradle"
            fake_gradle.write_text(
                f"""#!/usr/bin/env python3
import json, sys
from pathlib import Path

args = sys.argv[1:]
with open({str(calls_log)!r}, "a", encoding="utf-8") as fh:
    fh.write(json.dumps(args) + "\\n")

if "--tests" in args:
    idx = args.index("--tests")
    selected = args[idx + 1]
    if ":core-data:testDebugUnitTest" in args:
        assert selected == "com.appevol.agentsterm.data.DataTest.flakyData"
        out = Path("android/core/data/build/test-results/testDebugUnitTest")
        out.mkdir(parents=True, exist_ok=True)
        (out / "TEST-DataTest.xml").write_text(
            '<testsuite tests="1">'
            '<testcase classname="com.appevol.agentsterm.data.DataTest" name="flakyData"/>'
            '</testsuite>',
            encoding="utf-8",
        )
        sys.exit(0)
    if ":app:testDebugUnitTest" in args:
        assert selected == "com.appevol.agentsterm.AppTest.flakyApp"
        out = Path("android/app/build/test-results/testDebugUnitTest")
        out.mkdir(parents=True, exist_ok=True)
        (out / "TEST-AppTest.xml").write_text(
            '<testsuite tests="1">'
            '<testcase classname="com.appevol.agentsterm.AppTest" name="flakyApp"/>'
            '</testsuite>',
            encoding="utf-8",
        )
        sys.exit(0)
    raise AssertionError(f"Unexpected retry args: {{args}}")

app_out = Path("android/app/build/test-results/testDebugUnitTest")
app_out.mkdir(parents=True, exist_ok=True)
(app_out / "TEST-AppTest.xml").write_text(
    '<testsuite tests="2">'
    '<testcase classname="com.appevol.agentsterm.AppTest" name="okApp"/>'
    '<testcase classname="com.appevol.agentsterm.AppTest" name="flakyApp"><failure>boom</failure></testcase>'
    '</testsuite>',
    encoding="utf-8",
)
data_out = Path("android/core/data/build/test-results/testDebugUnitTest")
data_out.mkdir(parents=True, exist_ok=True)
(data_out / "TEST-DataTest.xml").write_text(
    '<testsuite tests="1">'
    '<testcase classname="com.appevol.agentsterm.data.DataTest" name="flakyData"><failure>flake</failure></testcase>'
    '</testsuite>',
    encoding="utf-8",
)
md_out = Path("android/core/markdown/build/test-results/testDebugUnitTest")
md_out.mkdir(parents=True, exist_ok=True)
(md_out / "TEST-MarkdownTest.xml").write_text(
    '<testsuite tests="1">'
    '<testcase classname="com.appevol.agentsterm.ui.markdown.MarkdownTest" name="okMd"/>'
    '</testsuite>',
    encoding="utf-8",
)
testing_out = Path("android/core/testing/build/test-results/test")
testing_out.mkdir(parents=True, exist_ok=True)
(testing_out / "TEST-TestingTest.xml").write_text(
    '<testsuite tests="1">'
    '<testcase classname="com.appevol.agentsterm.testing.TestingTest" name="okTesting"/>'
    '</testsuite>',
    encoding="utf-8",
)
print("1 test completed, 1 failed")
print("2 tests completed, 1 failed")
print("Execution failed for task ':core-data:testDebugUnitTest'.")
print("> There were failing tests. See the report at: file:///data-report")
print("Execution failed for task ':app:testDebugUnitTest'.")
print("> There were failing tests. See the report at: file:///app-report")
sys.exit(1)
""",
                encoding="utf-8",
            )
            fake_gradle.chmod(0o755)

            proc = subprocess.run(
                [*RUNNER_CMD, "android-unit"],
                cwd=root,
                env=self._runner_env(root, lock_dir),
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)

            calls = [json.loads(line) for line in calls_log.read_text(encoding="utf-8").splitlines()]
            # 1 original multi-module run + 2 retries for flakyApp + 2 retries for flakyData
            self.assertEqual(len(calls), 5)
            self.assertIn("--continue", calls[0])
            self.assertIn(":app:testDebugUnitTest", calls[0])
            self.assertIn(":core-data:testDebugUnitTest", calls[0])
            self.assertIn(":core-markdown:testDebugUnitTest", calls[0])
            self.assertIn(":core-testing:test", calls[0])
            self.assertNotIn(":microbenchmark:testDebugUnitTest", calls[0])
            self.assertNotIn("--rerun", calls[0])

            retry_calls = calls[1:]
            for call in retry_calls:
                self.assertNotIn("--continue", call)
                self.assertNotIn(":core-markdown:testDebugUnitTest", call)
                self.assertNotIn(":core-testing:test", call)
                self.assertIn("--rerun", call)

            reports = [
                json.loads(p.read_text(encoding="utf-8"))
                for p in root.glob("allure-results/android-unit/*-result.json")
            ]
            # 5 original cases + 2 retries for flakyApp + 2 retries for flakyData = 9
            self.assertEqual(len(reports), 9)
            self.assertEqual(
                {r["fullName"] for r in reports},
                {
                    "com.appevol.agentsterm.AppTest.okApp",
                    "com.appevol.agentsterm.AppTest.flakyApp",
                    "com.appevol.agentsterm.data.DataTest.flakyData",
                    "com.appevol.agentsterm.ui.markdown.MarkdownTest.okMd",
                    "com.appevol.agentsterm.testing.TestingTest.okTesting",
                },
            )

    def test_multi_module_unit_rejects_missing_module_or_compile_error(self) -> None:
        for scenario in ("missing-module", "compile-error"):
            with self.subTest(scenario=scenario), tempfile.TemporaryDirectory() as tmp:
                base = Path(tmp)
                root = base / "checkout"
                lock_dir = base / "locks"
                root.mkdir()
                self._setup_multi_module_checkout(root)

                fake_gradle = root / "gradle"
                fake_gradle.write_text(
                    f"""#!/usr/bin/env python3
import sys
from pathlib import Path

scenario = {scenario!r}
app_out = Path("android/app/build/test-results/testDebugUnitTest")
app_out.mkdir(parents=True, exist_ok=True)
if scenario == "missing-module":
    (app_out / "TEST-AppTest.xml").write_text(
        '<testsuite tests="1"><testcase classname="AppTest" name="ok"/></testsuite>',
        encoding="utf-8",
    )
    md_out = Path("android/core/markdown/build/test-results/testDebugUnitTest")
    md_out.mkdir(parents=True, exist_ok=True)
    (md_out / "TEST-MdTest.xml").write_text(
        '<testsuite tests="1"><testcase classname="MdTest" name="ok"/></testsuite>',
        encoding="utf-8",
    )
    sys.exit(0)

(app_out / "TEST-AppTest.xml").write_text(
    '<testsuite tests="1"><testcase classname="AppTest" name="fail"><failure>x</failure></testcase></testsuite>',
    encoding="utf-8",
)
print("1 test completed, 1 failed")
print("Execution failed for task ':app:testDebugUnitTest'.")
print("> There were failing tests. See the report at: file:///app-report")
print("Execution failed for task ':core-data:compileDebugUnitTestKotlin'.")
sys.exit(1)
""",
                    encoding="utf-8",
                )
                fake_gradle.chmod(0o755)

                proc = subprocess.run(
                    [*RUNNER_CMD, "android-unit"],
                    cwd=root,
                    env=self._runner_env(root, lock_dir),
                    capture_output=True,
                    text=True,
                    timeout=30,
                )
                self.assertEqual(proc.returncode, 1, proc.stdout + proc.stderr)
                self.assertIn("Incomplete original suite", proc.stderr)


if __name__ == "__main__":
    unittest.main()
