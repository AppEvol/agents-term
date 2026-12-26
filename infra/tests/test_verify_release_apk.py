"""Unit tests for infra.release.verify_apk."""

from __future__ import annotations

import shutil
import stat
import tempfile
import textwrap
import unittest
import zipfile
from pathlib import Path

from infra.release import verify_apk as v

VALID_XMLTREE = """\
N: android=http://schemas.android.com/apk/res/android (line=2)
  E: manifest (line=2)
    A: package="com.appevol.agentsterm" (Raw: "com.appevol.agentsterm")
    E: application (line=19)
      A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=false
      E: profileable (line=29)
        A: http://schemas.android.com/apk/res/android:shell(0x010105a4)=true
      E: activity (line=33)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="com.appevol.agentsterm.MainActivity" (Raw: ".MainActivity")
        A: http://schemas.android.com/apk/res/android:exported(0x01010010)=true
        E: intent-filter (line=39)
          E: action (line=40)
            A: http://schemas.android.com/apk/res/android:name(0x01010003)="android.intent.action.MAIN" (Raw: "android.intent.action.MAIN")
      E: service (line=58)
        A: http://schemas.android.com/apk/res/android:name(0x01010003)="com.appevol.agentsterm.reminders.alarm.ReminderAlarmService"
        A: http://schemas.android.com/apk/res/android:exported(0x01010010)=false
"""

VALID_APKSIGNER_STDOUT = """\
Verifies
Verified using v1 scheme (JAR signing): false
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): true
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Verified using v4 scheme (APK Signature Scheme v4): false
Number of signers: 1
Signer #1 certificate DN: CN=AgentsTerm, O=AppEvol
Signer #1 certificate SHA-256 digest: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
"""

VALID_JARSIGNER_STDOUT = """\
sm     1234 Sat Dec 26 00:00:00 UTC 2026 base/manifest/AndroidManifest.xml

      X.509, CN=AgentsTerm, O=AppEvol
      [certificate is valid from 1/1/26 to 1/1/56]

jar verified.
"""


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


class VerifyReleaseApkTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-verify-apk-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.apk = self.tmp / "app-release.apk"
        self.aab = self.tmp / "app-release.aab"
        self.mapping = self.tmp / "mapping.txt"
        with zipfile.ZipFile(self.apk, "w") as zf:
            zf.writestr("assets/dexopt/baseline.prof", b"profile-bytes")
        self._write_aab(self.aab)
        self.mapping.write_text("com.appevol.agentsterm.MainActivity -> a.b:\n", encoding="utf-8")

    def _write_aab(self, path: Path, *, omit: tuple[str, ...] = ()) -> None:
        entries = {
            v.AAB_MANIFEST_ENTRY: b"manifest-pb",
            v.AAB_BASELINE_PROFILE_ENTRY: b"profile-bytes",
            v.AAB_PROGUARD_MAP_ENTRY: b"com.appevol.agentsterm.MainActivity -> a.b:\n",
            **dict.fromkeys(v.REQUIRED_AAB_NATIVE_LIBS, b"elf-bytes"),
        }
        with zipfile.ZipFile(path, "w") as zf:
            for name, payload in entries.items():
                if name not in omit:
                    zf.writestr(name, payload)

    def _make_fake_tool(self, name: str, stdout: str, returncode: int = 0) -> str:
        tool_path = self.tmp / name
        _write_executable(
            tool_path,
            textwrap.dedent(
                f"""\
                #!/usr/bin/env python3
                import sys
                sys.stdout.write({stdout!r})
                sys.exit({returncode})
                """
            ),
        )
        return str(tool_path)

    def test_parse_and_validate_valid_release_manifest(self) -> None:
        manifest = v.parse_manifest_xmltree(VALID_XMLTREE)
        self.assertEqual(manifest.package, "com.appevol.agentsterm")
        self.assertFalse(manifest.debuggable)
        self.assertEqual(len(manifest.activities), 1)
        self.assertEqual(manifest.activities[0].name, "com.appevol.agentsterm.MainActivity")
        self.assertTrue(manifest.activities[0].is_exported)
        self.assertEqual(v.validate_manifest(manifest, expected_package="com.appevol.agentsterm"), [])

    def test_validate_manifest_rejects_debuggable_in_both_aapt2_formats(self) -> None:
        for attr in (
            "A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=true",
            "A: android:debuggable(0x0101000f)=(type 0x12)0xffffffff",
        ):
            with self.subTest(attr=attr):
                xmltree = VALID_XMLTREE.replace(
                    "A: http://schemas.android.com/apk/res/android:debuggable(0x0101000f)=false",
                    attr,
                )
                manifest = v.parse_manifest_xmltree(xmltree)
                errors = v.validate_manifest(manifest, expected_package="com.appevol.agentsterm")
                self.assertTrue(any("debuggable=true" in err for err in errors), errors)

    def test_validate_manifest_rejects_debug_package_and_compose_or_test_activities(self) -> None:
        bad_xmltree = VALID_XMLTREE.replace(
            'package="com.appevol.agentsterm"', 'package="com.appevol.agentsterm.debug"'
        ) + textwrap.indent(
            """\
E: activity (line=90)
  A: android:name(0x01010003)="androidx.compose.ui.tooling.PreviewActivity"
  A: android:exported(0x01010010)=true
E: activity (line=95)
  A: android:name(0x01010003)="androidx.test.core.app.InstrumentationActivityInvoker$BootstrapActivity"
  A: android:exported(0x01010010)=false
E: activity (line=100)
  A: android:name(0x01010003)="com.thirdparty.SneakyActivity"
  E: intent-filter (line=102)
""",
            "      ",
        )
        manifest = v.parse_manifest_xmltree(bad_xmltree)
        errors = v.validate_manifest(manifest, expected_package="com.appevol.agentsterm")
        self.assertTrue(any("Expected package 'com.appevol.agentsterm'" in err for err in errors), errors)
        self.assertTrue(any("PreviewActivity" in err for err in errors), errors)
        self.assertTrue(any("BootstrapActivity" in err for err in errors), errors)
        self.assertTrue(any("SneakyActivity" in err for err in errors), errors)

    def test_validate_manifest_rejects_empty_manifest(self) -> None:
        manifest = v.parse_manifest_xmltree("")
        errors = v.validate_manifest(manifest, expected_package="com.appevol.agentsterm")
        self.assertTrue(any("Expected package" in err for err in errors), errors)
        self.assertTrue(any("no exported launcher activity" in err for err in errors), errors)

    def test_validate_manifest_rejects_media_projection_and_screen_recording_service(self) -> None:
        xmltree = VALID_XMLTREE.replace(
            "    E: application (line=19)\n",
            "    E: uses-permission (line=10)\n"
            '      A: android:name(0x01010003)="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION"\n'
            "    E: application (line=19)\n",
        ) + textwrap.indent(
            """\
E: service (line=70)
  A: android:name(0x01010003)=".debug.ScreenRecordingService"
  A: android:exported(0x01010010)=false
""",
            "      ",
        )
        manifest = v.parse_manifest_xmltree(xmltree)
        self.assertIn("android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION", manifest.permissions)
        self.assertIn("com.appevol.agentsterm.debug.ScreenRecordingService", manifest.services)
        errors = v.validate_manifest(manifest, expected_package="com.appevol.agentsterm")
        self.assertTrue(any("FOREGROUND_SERVICE_MEDIA_PROJECTION" in err for err in errors), errors)
        self.assertTrue(any("ScreenRecordingService" in err for err in errors), errors)

    def test_verify_signature_accepts_release_cert_and_rejects_debug_cert(self) -> None:
        ok_signer = self._make_fake_tool("apksigner-ok", VALID_APKSIGNER_STDOUT)
        summary = v.verify_signature(self.apk, ok_signer)
        self.assertIn("CN=AgentsTerm, O=AppEvol", summary)
        self.assertIn("0123456789abcdef", summary)

        debug_signer = self._make_fake_tool(
            "apksigner-debug",
            VALID_APKSIGNER_STDOUT.replace("CN=AgentsTerm, O=AppEvol", "CN=Android Debug, O=Android, C=US"),
        )
        with self.assertRaisesRegex(ValueError, "Android Debug certificate"):
            v.verify_signature(self.apk, debug_signer)
        allowed_debug_summary = v.verify_signature(self.apk, debug_signer, allow_debug_signer=True)
        self.assertIn("CN=Android Debug", allowed_debug_summary)

        v3_sdk_range_signer = self._make_fake_tool(
            "apksigner-v3-range",
            VALID_APKSIGNER_STDOUT.replace("Signer #1", "Signer (minSdkVersion=26, maxSdkVersion=2147483647)"),
        )
        v3_summary = v.verify_signature(self.apk, v3_sdk_range_signer)
        self.assertIn("CN=AgentsTerm, O=AppEvol", v3_summary)
        self.assertIn("0123456789abcdef", v3_summary)

        # Android SDK build-tools 37.0.0 prefixes signer lines with "V2 Signer:" / "V3 Signer:".
        bt37_stdout = (
            VALID_APKSIGNER_STDOUT.replace("Signer #1", "V2 Signer:")
            + "Source Stamp Signer certificate DN: CN=Android Debug, O=Stamp\n"
        )
        bt37_signer = self._make_fake_tool("apksigner-bt37", bt37_stdout)
        bt37_summary = v.verify_signature(self.apk, bt37_signer)
        self.assertIn("CN=AgentsTerm, O=AppEvol", bt37_summary)
        self.assertIn("0123456789abcdef", bt37_summary)

        v1_only_signer = self._make_fake_tool(
            "apksigner-v1",
            VALID_APKSIGNER_STDOUT.replace("v2): true", "v2): false").replace("v3): true", "v3): false"),
        )
        with self.assertRaisesRegex(ValueError, "Signature Scheme v2/v3"):
            v.verify_signature(self.apk, v1_only_signer)

        failing_signer = self._make_fake_tool("apksigner-fail", "DOES NOT VERIFY\n", returncode=1)
        with self.assertRaisesRegex(ValueError, "apksigner verification failed"):
            v.verify_signature(self.apk, failing_signer)

    def test_verify_aab_signature_and_contents(self) -> None:
        ok_jarsigner = self._make_fake_tool("jarsigner-ok", VALID_JARSIGNER_STDOUT)
        summary = v.verify_release_aab(
            self.aab,
            require_baseline_profile=True,
            require_proguard_map=True,
            jarsigner=ok_jarsigner,
        )
        self.assertTrue(any("Verified AAB contents" in line for line in summary), summary)
        self.assertTrue(any("Verified AAB Baseline Profile" in line for line in summary), summary)
        self.assertTrue(any("Verified AAB R8 mapping" in line for line in summary), summary)
        self.assertTrue(any("CN=AgentsTerm, O=AppEvol" in line for line in summary), summary)

        debug_jarsigner = self._make_fake_tool(
            "jarsigner-debug",
            VALID_JARSIGNER_STDOUT.replace("CN=AgentsTerm, O=AppEvol", "C=US, O=Android, CN=Android Debug"),
        )
        with self.assertRaisesRegex(ValueError, "Android Debug certificate"):
            v.verify_aab_signature(self.aab, debug_jarsigner)
        self.assertIn("CN=Android Debug", v.verify_aab_signature(self.aab, debug_jarsigner, allow_debug_signer=True))

        bad_jarsigner = self._make_fake_tool("jarsigner-bad", "jar is unsigned.\n", returncode=1)
        with self.assertRaisesRegex(ValueError, "jarsigner verification failed"):
            v.verify_aab_signature(self.aab, bad_jarsigner)

        for omitted in (
            v.AAB_BASELINE_PROFILE_ENTRY,
            v.AAB_PROGUARD_MAP_ENTRY,
            v.REQUIRED_AAB_NATIVE_LIBS[0],
        ):
            with self.subTest(omitted=omitted):
                broken_aab = self.tmp / "broken.aab"
                self._write_aab(broken_aab, omit=(omitted,))
                with self.assertRaisesRegex(ValueError, omitted):
                    v.verify_aab_contents(
                        broken_aab,
                        require_baseline_profile=True,
                        require_proguard_map=True,
                    )

    def test_main_end_to_end_verifies_all_checks(self) -> None:
        apksigner = self._make_fake_tool("apksigner", VALID_APKSIGNER_STDOUT)
        aapt2 = self._make_fake_tool("aapt2", VALID_XMLTREE)
        jarsigner = self._make_fake_tool("jarsigner", VALID_JARSIGNER_STDOUT)

        rc = v.main(
            [
                str(self.apk),
                "--aab",
                str(self.aab),
                "--require-baseline-profile",
                "--mapping-file",
                str(self.mapping),
                "--apksigner",
                apksigner,
                "--aapt2",
                aapt2,
                "--jarsigner",
                jarsigner,
            ]
        )
        self.assertEqual(rc, 0)

        # Missing mapping file fails.
        rc_no_mapping = v.main(
            [
                str(self.apk),
                "--aab",
                str(self.aab),
                "--require-baseline-profile",
                "--mapping-file",
                str(self.tmp / "missing-mapping.txt"),
                "--apksigner",
                apksigner,
                "--aapt2",
                aapt2,
                "--jarsigner",
                jarsigner,
            ]
        )
        self.assertEqual(rc_no_mapping, 1)


if __name__ == "__main__":
    unittest.main()
