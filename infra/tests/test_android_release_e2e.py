"""Unit tests for infra.runners.android_release_e2e and allow_debug_signer in verify_release_apk."""

from __future__ import annotations

import contextlib
import http.client
import io
import os
import shutil
import tempfile
import unittest
import urllib.error
import urllib.request
from pathlib import Path
from unittest import mock

from infra import gradle_retry
from infra.release import verify_apk as v
from infra.runners import android_release_e2e as r


class AndroidReleaseE2ERunnerTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-release-e2e-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def _write_valid_mapping(self, mapping_path: Path) -> None:
        mapping_path.parent.mkdir(parents=True, exist_ok=True)
        lines = ["# compiler: R8\n"]
        for kept in r.REQUIRED_KEPT_CLASSES:
            lines.append(f"{kept} -> {kept}:\n")
            lines.append("    1:1:void <init>() -> <init>\n")
        for idx, obf in enumerate(r.REQUIRED_OBFUSCATED_CLASSES):
            lines.append(f"{obf} -> a{idx}:\n")
        mapping_path.write_text("".join(lines), encoding="utf-8")

    def test_verify_r8_mapping_invariants_accepts_valid_mapping(self) -> None:
        mapping = self.tmp / "mapping.txt"
        self._write_valid_mapping(mapping)

        self.assertEqual(r.verify_r8_mapping_invariants(mapping), [])

    def test_verify_r8_mapping_invariants_flags_missing_keep_and_unobfuscated_class(self) -> None:
        mapping = self.tmp / "mapping.txt"
        lines = [
            "com.appevol.agentsterm.terminal.GhosttyVtNative -> x1:\n",
            "com.appevol.agentsterm.data.WsServerEvent$Snapshot -> x2:\n",
            "com.appevol.agentsterm.debug.AppStateReporter -> com.appevol.agentsterm.debug.AppStateReporter:\n",
        ]
        mapping.write_text("".join(lines), encoding="utf-8")

        errors = r.verify_r8_mapping_invariants(
            mapping,
            required_kept=(
                "com.appevol.agentsterm.terminal.GhosttyVtNative",
                "com.appevol.agentsterm.data.WsServerEvent$Snapshot",
                "com.appevol.agentsterm.data.WsServerEvent_SnapshotJsonAdapter",
            ),
            required_obfuscated=("com.appevol.agentsterm.debug.AppStateReporter",),
        )
        self.assertEqual(len(errors), 4, errors)
        self.assertTrue(any("GhosttyVtNative" in err for err in errors))
        self.assertTrue(any("WsServerEvent$Snapshot" in err for err in errors))
        self.assertTrue(any("WsServerEvent_SnapshotJsonAdapter" in err for err in errors))
        self.assertTrue(any("AppStateReporter" in err for err in errors))

    def test_mock_app_update_server_serves_official_tag_and_latest_redirect(self) -> None:
        with r.MockAppUpdateServer(port=0, official_tag="v9.8.7-abcdef0") as server:
            base = f"http://127.0.0.1:{server.port}"
            with urllib.request.urlopen(
                f"{base}/releases/download/official/official-release-tag.txt",
                timeout=5,
            ) as resp:
                self.assertEqual(resp.status, 200)
                self.assertEqual(resp.read().decode("utf-8").strip(), "v9.8.7-abcdef0")

            conn = http.client.HTTPConnection("127.0.0.1", server.port, timeout=5)
            try:
                conn.request("HEAD", "/releases/latest")
                head_resp = conn.getresponse()
                head_resp.read()
                self.assertEqual(head_resp.status, 302)
                self.assertEqual(head_resp.getheader("Location"), "/releases/tag/v9.8.7-abcdef0")
            finally:
                conn.close()

            with self.assertRaises(urllib.error.HTTPError) as not_found:
                urllib.request.urlopen(f"{base}/does-not-exist", timeout=5)
            try:
                self.assertEqual(not_found.exception.code, 404)
            finally:
                not_found.exception.close()

    def test_build_gradle_helper_and_unittest_commands(self) -> None:
        gradle_cmd = r.build_gradle_assemble_command(
            app_version_name="0.5.99-1234567",
            app_version_code=99,
            update_server_port=18123,
            extra_gradle_args=("--no-daemon",),
        )
        self.assertIn(":app:assembleReleaseE2e", gradle_cmd)
        self.assertIn(":release-e2e:assembleReleaseE2e", gradle_cmd)
        self.assertIn("-PappVersionName=0.5.99-1234567", gradle_cmd)
        self.assertIn("-PappVersionCode=99", gradle_cmd)
        self.assertIn(
            "-Pagentsterm.releaseE2eAppReleasesBaseUrl=http://127.0.0.1:18123/releases",
            gradle_cmd,
        )
        self.assertEqual(gradle_cmd[-1], "--no-daemon")

        helper_cmd = r.build_ui_helper_command(
            "com.appevol.agentsterm.releasee2e.ReleaseE2eUiHelperTest",
            "bootstrapOverRealSshAndEnableAppCli",
            extra_args={"sshPort": "2222"},
        )
        self.assertEqual(helper_cmd[:4], ["adb", "shell", "am", "instrument"])
        self.assertIn(
            "com.appevol.agentsterm.releasee2e.ReleaseE2eUiHelperTest#bootstrapOverRealSshAndEnableAppCli", helper_cmd
        )
        self.assertIn("2222", helper_cmd)
        self.assertEqual(helper_cmd[-1], r.HELPER_TEST_RUNNER)

        unittest_cmd = r.build_unittest_command(allure_dir=Path("allure-results/release-apk-e2e"))
        self.assertIn("unittest", unittest_cmd)
        self.assertIn("e2e/release-apk", unittest_cmd)
        self.assertNotIn("--top-level-dir", unittest_cmd)
        self.assertIn("--tag", unittest_cmd)
        self.assertIn("release-apk-e2e", unittest_cmd)

    def test_release_apk_e2e_suite_is_discoverable_by_unittest(self) -> None:
        suite_dir = Path(__file__).resolve().parents[2] / "e2e" / "release-apk"
        suite = unittest.TestLoader().discover(start_dir=str(suite_dir))
        self.assertGreaterEqual(suite.countTestCases(), 8)

    def test_verify_signature_allow_debug_signer_is_opt_in(self) -> None:
        debug_cert_stdout = (
            "Verifies\n"
            "Verified using v2 scheme (APK Signature Scheme v2): true\n"
            "Signer #1 certificate DN: CN=Android Debug, O=Android, C=US\n"
            "Signer #1 certificate SHA-256 digest: aabbcc\n"
        )
        apk = self.tmp / "app-releaseE2e.apk"
        apk.write_bytes(b"fake")
        fake_proc = mock.Mock(returncode=0, stdout=debug_cert_stdout, stderr="")
        with mock.patch("infra.release.verify_apk.subprocess.run", return_value=fake_proc):
            with self.assertRaises(ValueError):
                v.verify_signature(apk, "apksigner")
            summary = v.verify_signature(apk, "apksigner", allow_debug_signer=True)
            self.assertIn("CN=Android Debug", summary)
            self.assertIn("aabbcc", summary)

    def test_run_android_release_e2e_captures_diagnostics_on_suite_failure(self) -> None:
        (self.tmp / r.DEFAULT_APP_APK).parent.mkdir(parents=True, exist_ok=True)
        (self.tmp / r.DEFAULT_APP_APK).write_bytes(b"apk")
        (self.tmp / r.DEFAULT_MAPPING_FILE).parent.mkdir(parents=True, exist_ok=True)
        (self.tmp / r.DEFAULT_MAPPING_FILE).write_text("a -> b:\n", encoding="utf-8")
        (self.tmp / r.DEFAULT_HELPER_APK).parent.mkdir(parents=True, exist_ok=True)
        (self.tmp / r.DEFAULT_HELPER_APK).write_bytes(b"helper")
        (self.tmp / r.DEFAULT_DAEMON_BINARY).parent.mkdir(parents=True, exist_ok=True)
        (self.tmp / r.DEFAULT_DAEMON_BINARY).write_bytes(b"daemon")

        fake_fail = mock.Mock(returncode=1)
        with contextlib.ExitStack() as stack:
            lock_mock = stack.enter_context(mock.patch.object(r, "acquire_file_lock"))
            prep_mock = stack.enter_context(mock.patch.object(r, "prepare_emulator"))
            install_mock = stack.enter_context(mock.patch.object(r, "install_release_e2e_apks"))
            stack.enter_context(mock.patch.object(r, "safe_capture_baseline", return_value=None))
            diag_mock = stack.enter_context(mock.patch.object(r, "capture_failure_diagnostics"))
            perf_mock = stack.enter_context(mock.patch.object(r, "AndroidPerfettoRecorder"))
            run_mock = stack.enter_context(
                mock.patch("infra.runners.android_release_e2e.subprocess.run", return_value=fake_fail)
            )
            lock_mock.return_value.__enter__.return_value = None
            perf_mock.return_value.__enter__.return_value = None
            code = r.run_android_release_e2e(
                skip_build=True,
                record_perfetto=False,
                update_server_port=0,
                repo_root=self.tmp,
            )

        self.assertEqual(code, 1)
        prep_mock.assert_called_once()
        install_mock.assert_called_once()
        run_mock.assert_called_once()
        diag_mock.assert_called_once()
        env = run_mock.call_args.kwargs["env"]
        self.assertEqual(env["RELEASE_E2E_APK_PATH"], str((self.tmp / r.DEFAULT_APP_APK).resolve()))
        self.assertEqual(env["RELEASE_E2E_EXPECTED_UPDATE_TAG"], r.DEFAULT_MOCK_OFFICIAL_TAG)
        self.assertEqual(
            env["RELEASE_E2E_DIAGNOSTICS_DIR"],
            str((self.tmp / "emulator-diagnostics" / r.RELEASE_E2E_DIAGNOSTICS_SUITE).resolve()),
        )

    def test_run_android_release_e2e_build_only_skips_emulator_and_validates_outputs(self) -> None:
        self.assertEqual(r.run_android_release_e2e(build_only=True, skip_build=True, repo_root=self.tmp), 2)

        def fake_stream(cmd: list[str], **_kwargs: object) -> tuple[int, str]:
            self.assertIn(":app:assembleReleaseE2e", cmd)
            self.assertIn(":release-e2e:assembleReleaseE2e", cmd)
            for rel in (r.DEFAULT_APP_APK, r.DEFAULT_HELPER_APK):
                path = self.tmp / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"ok")
            self._write_valid_mapping(self.tmp / r.DEFAULT_MAPPING_FILE)
            return 0, "BUILD SUCCESSFUL"

        with mock.patch.object(r, "stream_command", side_effect=fake_stream) as stream_mock, mock.patch.object(
            r, "acquire_file_lock"
        ) as lock_mock, mock.patch.object(r, "prepare_emulator") as prep_mock:
            code = r.run_android_release_e2e(build_only=True, repo_root=self.tmp)

        self.assertEqual(code, 0)
        stream_mock.assert_called_once()
        lock_mock.assert_not_called()
        prep_mock.assert_not_called()

    def test_run_android_release_e2e_build_only_fails_fast_on_invalid_r8_mapping(self) -> None:
        def fake_stream(_cmd: list[str], **_kwargs: object) -> tuple[int, str]:
            for rel in (r.DEFAULT_APP_APK, r.DEFAULT_HELPER_APK):
                path = self.tmp / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"ok")
            mapping_path = self.tmp / r.DEFAULT_MAPPING_FILE
            mapping_path.parent.mkdir(parents=True, exist_ok=True)
            mapping_path.write_text(
                "com.appevol.agentsterm.terminal.GhosttyVtNative -> x1:\n",
                encoding="utf-8",
            )
            return 0, "BUILD SUCCESSFUL"

        stderr = io.StringIO()
        with mock.patch.object(r, "stream_command", side_effect=fake_stream) as stream_mock, mock.patch.object(
            r, "acquire_file_lock"
        ) as lock_mock, mock.patch.object(r, "prepare_emulator") as prep_mock, contextlib.redirect_stderr(stderr):
            code = r.run_android_release_e2e(build_only=True, repo_root=self.tmp)

        self.assertEqual(code, 1)
        self.assertIn("R8 mapping invariant failed", stderr.getvalue())
        self.assertIn("GhosttyVtNative", stderr.getvalue())
        stream_mock.assert_called_once()
        lock_mock.assert_not_called()
        prep_mock.assert_not_called()

    def test_run_android_release_e2e_skip_build_respects_artifact_overrides(self) -> None:
        custom_dir = self.tmp / "prebuilt"
        custom_dir.mkdir()
        custom_app = custom_dir / "custom-app.apk"
        custom_mapping = custom_dir / "custom-mapping.txt"
        custom_helper = custom_dir / "custom-helper.apk"
        custom_daemon = custom_dir / "agentsterm-daemon"
        custom_app.write_bytes(b"app")
        custom_mapping.write_text("a -> b:\n", encoding="utf-8")
        custom_helper.write_bytes(b"helper")
        custom_daemon.write_bytes(b"daemon")

        fake_ok = mock.Mock(returncode=0)
        prev_cwd = Path.cwd()
        try:
            os.chdir(self.tmp)
            with contextlib.ExitStack() as stack:
                lock_mock = stack.enter_context(mock.patch.object(r, "acquire_file_lock"))
                stream_mock = stack.enter_context(mock.patch.object(r, "stream_command"))
                prep_mock = stack.enter_context(mock.patch.object(r, "prepare_emulator"))
                install_mock = stack.enter_context(mock.patch.object(r, "install_release_e2e_apks"))
                stack.enter_context(mock.patch.object(r, "safe_capture_baseline", return_value=None))
                perf_mock = stack.enter_context(mock.patch.object(r, "AndroidPerfettoRecorder"))
                run_mock = stack.enter_context(
                    mock.patch("infra.runners.android_release_e2e.subprocess.run", return_value=fake_ok)
                )
                lock_mock.return_value.__enter__.return_value = None
                perf_mock.return_value.__enter__.return_value = None
                code = r.main(
                    [
                        "--skip-build",
                        "--app-apk",
                        str(custom_app),
                        "--mapping-file",
                        str(custom_mapping),
                        "--helper-apk",
                        str(custom_helper),
                        "--daemon-binary",
                        str(custom_daemon),
                        "--update-server-port",
                        "0",
                        "--no-perfetto",
                    ]
                )
        finally:
            os.chdir(prev_cwd)

        self.assertEqual(code, 0)
        stream_mock.assert_not_called()
        prep_mock.assert_called_once()
        install_mock.assert_called_once_with(app_apk=custom_app, helper_apk=custom_helper)
        env = run_mock.call_args.kwargs["env"]
        self.assertEqual(env["RELEASE_E2E_APK_PATH"], str(custom_app.resolve()))
        self.assertEqual(env["RELEASE_E2E_MAPPING_PATH"], str(custom_mapping.resolve()))
        self.assertEqual(env["RELEASE_E2E_DAEMON_BINARY"], str(custom_daemon.resolve()))

    def test_gradle_retry_classifies_http_429_and_bounds_backoff(self) -> None:
        self.assertTrue(
            gradle_retry.is_transient_gradle_http_429("> Received status code 429 from server: Too Many Requests")
        )
        self.assertTrue(gradle_retry.is_transient_gradle_http_429("HTTP/1.1 429 Too Many Requests"))
        self.assertTrue(gradle_retry.is_transient_gradle_http_429("Could not GET resource: HTTP 429"))
        self.assertTrue(
            gradle_retry.is_transient_gradle_http_429(
                "- Plugin Repositories (could not resolve plugin artifact "
                "'org.jetbrains.kotlin.jvm:org.jetbrains.kotlin.jvm.gradle.plugin:2.5.0')"
            )
        )
        self.assertFalse(gradle_retry.is_transient_gradle_http_429("Foo.kt:429: error: unresolved reference"))
        self.assertFalse(gradle_retry.is_transient_gradle_http_429("BUILD FAILED in 12s (exit 429)"))
        self.assertFalse(gradle_retry.is_transient_gradle_http_429("artifact-429-1.0.jar checksum mismatch"))

        self.assertEqual(
            gradle_retry.compute_backoff_seconds(
                1, base_delay=10.0, max_delay=60.0, jitter_ratio=0.25, rng=lambda: 0.0
            ),
            10.0,
        )
        self.assertEqual(
            gradle_retry.compute_backoff_seconds(
                2, base_delay=10.0, max_delay=60.0, jitter_ratio=0.25, rng=lambda: 1.0
            ),
            25.0,
        )
        self.assertEqual(
            gradle_retry.compute_backoff_seconds(
                10, base_delay=10.0, max_delay=60.0, jitter_ratio=0.25, rng=lambda: 1.0
            ),
            60.0,
        )

    def test_run_gradle_with_429_retry_retries_transient_429_only(self) -> None:
        sleeps: list[float] = []
        responses = iter(
            [
                (1, "> Received status code 429 from server: Too Many Requests"),
                (1, "HTTP 429"),
                (0, "BUILD SUCCESSFUL"),
            ]
        )

        def fake_runner(_cmd: object, **_kwargs: object) -> tuple[int, str]:
            return next(responses)

        stderr = io.StringIO()
        with contextlib.redirect_stderr(stderr):
            code, output = gradle_retry.run_gradle_with_429_retry(
                ["gradle", ":app:assembleReleaseE2e"],
                max_attempts=3,
                base_delay=5.0,
                max_delay=30.0,
                jitter_ratio=0.2,
                runner=fake_runner,
                sleep_fn=sleeps.append,
                rng=lambda: 0.5,
            )

        self.assertEqual(code, 0)
        self.assertEqual(output, "BUILD SUCCESSFUL")
        self.assertEqual(sleeps, [5.5, 11.0])
        self.assertIn("attempt 1/3", stderr.getvalue())
        self.assertIn("attempt 2/3", stderr.getvalue())

        # Non-429 failure fails fast without retrying or sleeping.
        non_429_sleeps: list[float] = []
        non_429_calls = 0

        def fail_compile(_cmd: object, **_kwargs: object) -> tuple[int, str]:
            nonlocal non_429_calls
            non_429_calls += 1
            return 1, "e: file:///Foo.kt:429:1 Unresolved reference"

        code2, _ = gradle_retry.run_gradle_with_429_retry(
            ["gradle", ":app:assembleReleaseE2e"],
            max_attempts=3,
            runner=fail_compile,
            sleep_fn=non_429_sleeps.append,
        )
        self.assertEqual(code2, 1)
        self.assertEqual(non_429_calls, 1)
        self.assertEqual(non_429_sleeps, [])

        with self.assertRaises(ValueError):
            gradle_retry.run_gradle_with_429_retry(["gradle"], max_attempts=0, runner=fail_compile)

    def test_run_gradle_with_429_retry_stops_when_attempts_exhausted(self) -> None:
        sleeps: list[float] = []
        calls = 0

        def always_429(_cmd: object, **_kwargs: object) -> tuple[int, str]:
            nonlocal calls
            calls += 1
            return 1, "Received status code 429 from server: Too Many Requests"

        with contextlib.redirect_stderr(io.StringIO()):
            code, _ = gradle_retry.run_gradle_with_429_retry(
                ["gradle", ":app:assembleReleaseE2e"],
                max_attempts=2,
                base_delay=4.0,
                max_delay=10.0,
                jitter_ratio=0.0,
                runner=always_429,
                sleep_fn=sleeps.append,
            )

        self.assertEqual(code, 1)
        self.assertEqual(calls, 2)
        self.assertEqual(sleeps, [4.0])

    def test_run_gradle_with_429_retry_default_attempts_and_backoff_schedule(self) -> None:
        self.assertEqual(gradle_retry.DEFAULT_MAX_ATTEMPTS, 5)
        self.assertEqual(gradle_retry.DEFAULT_BASE_DELAY_SECONDS, 15.0)
        self.assertEqual(gradle_retry.DEFAULT_MAX_DELAY_SECONDS, 120.0)

        for rng_value, expected_sleeps in (
            (0.0, [15.0, 30.0, 60.0, 120.0]),
            (1.0, [18.75, 37.5, 75.0, 120.0]),
        ):
            with self.subTest(rng_value=rng_value):
                sleeps: list[float] = []
                calls = 0

                def always_429(_cmd: object, **_kwargs: object) -> tuple[int, str]:
                    nonlocal calls
                    calls += 1
                    return 1, "Received status code 429 from server: Too Many Requests"

                with contextlib.redirect_stderr(io.StringIO()):
                    code, _ = gradle_retry.run_gradle_with_429_retry(
                        ["gradle", ":app:assembleReleaseE2e"],
                        runner=always_429,
                        sleep_fn=sleeps.append,
                        rng=lambda v=rng_value: v,
                    )

                self.assertEqual(code, 1)
                self.assertEqual(calls, 5)
                self.assertEqual(sleeps, expected_sleeps)

    def test_run_android_release_e2e_build_only_retries_on_http_429(self) -> None:
        attempts = 0

        def fake_stream(_cmd: list[str], **_kwargs: object) -> tuple[int, str]:
            nonlocal attempts
            attempts += 1
            if attempts == 1:
                return 1, "> Received status code 429 from server: Too Many Requests"
            for rel in (r.DEFAULT_APP_APK, r.DEFAULT_HELPER_APK):
                path = self.tmp / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_bytes(b"ok")
            self._write_valid_mapping(self.tmp / r.DEFAULT_MAPPING_FILE)
            return 0, "BUILD SUCCESSFUL"

        with mock.patch.object(r, "stream_command", side_effect=fake_stream) as stream_mock, mock.patch(
            "infra.gradle_retry.time.sleep"
        ) as sleep_mock, contextlib.redirect_stderr(io.StringIO()):
            code = r.run_android_release_e2e(build_only=True, repo_root=self.tmp)

        self.assertEqual(code, 0)
        self.assertEqual(stream_mock.call_count, 2)
        sleep_mock.assert_called_once()
