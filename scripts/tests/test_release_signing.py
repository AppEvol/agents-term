"""Unit tests for scripts/release_signing.py and release public key consistency."""

from __future__ import annotations

import base64
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
SIGNING_SCRIPT = REPO_ROOT / "scripts" / "release_signing.py"
PUBKEY_FILE = REPO_ROOT / "daemon-rs" / "src" / "release_signing.pub"
INSTALL_SCRIPT = REPO_ROOT / "daemon-rs" / "installer" / "install.sh"


class ReleaseSigningTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-signing-test-"))

    def tearDown(self) -> None:
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_keygen_sign_verify_and_tamper_rejection(self) -> None:
        priv_path = self.tmp / "release.pem"
        pub_path = self.tmp / "release.pub"

        gen = subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "keygen",
                "--out",
                str(priv_path),
                "--pub-out",
                str(pub_path),
                "--format",
                "spki-b64",
            ],
            capture_output=True,
            text=True,
            check=True,
        )
        spki_b64 = gen.stdout.strip()
        self.assertEqual(len(spki_b64), 60)
        self.assertTrue(spki_b64.startswith("MCowBQYDK2VwAyEA"))
        self.assertEqual(priv_path.stat().st_mode & 0o777, 0o600)

        sha_file = self.tmp / "agentsterm-daemon-linux-x86_64.sha256"
        sha_file.write_text(f"{'a' * 64}  agentsterm-daemon-linux-x86_64\n", encoding="utf-8")

        sign = subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "sign",
                "--key-file",
                str(priv_path),
                "--expect-pubkey-file",
                str(pub_path),
                str(sha_file),
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(sign.returncode, 0, sign.stderr)
        sig_file = self.tmp / "agentsterm-daemon-linux-x86_64.sha256.sig"
        self.assertTrue(sig_file.is_file())
        self.assertEqual(len(base64.b64decode(sig_file.read_text(encoding="utf-8").strip())), 64)

        verify = subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "verify",
                "--pubkey-file",
                str(pub_path),
                str(sha_file),
            ],
            capture_output=True,
            text=True,
        )
        self.assertEqual(verify.returncode, 0, verify.stderr)

        # Tampered checksum must fail verification.
        sha_file.write_text(f"{'b' * 64}  agentsterm-daemon-linux-x86_64\n", encoding="utf-8")
        bad_verify = subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "verify",
                "--pubkey-file",
                str(pub_path),
                str(sha_file),
            ],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(bad_verify.returncode, 0)

        # Mismatched expected public key must refuse to sign.
        other_pub = self.tmp / "other.pub"
        subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "keygen",
                "--out",
                str(self.tmp / "other.pem"),
                "--pub-out",
                str(other_pub),
            ],
            capture_output=True,
            text=True,
            check=True,
        )
        mismatched = subprocess.run(
            [
                sys.executable,
                str(SIGNING_SCRIPT),
                "sign",
                "--key-file",
                str(priv_path),
                "--expect-pubkey-file",
                str(other_pub),
                str(sha_file),
            ],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(mismatched.returncode, 0)
        self.assertIn("does NOT match expected release public key", mismatched.stderr)

    def test_install_script_embedded_pubkey_matches_daemon_source_pubkey(self) -> None:
        expected = "".join(
            line.strip()
            for line in PUBKEY_FILE.read_text(encoding="utf-8").splitlines()
            if line.strip() and not line.strip().startswith("-----")
        )
        install_src = INSTALL_SCRIPT.read_text(encoding="utf-8")
        match = re.search(r'^DEFAULT_RELEASE_SIGNING_PUBKEY="([^"]+)"$', install_src, re.MULTILINE)
        self.assertIsNotNone(
            match,
            "DEFAULT_RELEASE_SIGNING_PUBKEY not found in daemon-rs/installer/install.sh",
        )
        assert match is not None
        self.assertEqual(
            match.group(1),
            expected,
            "daemon-rs/installer/install.sh public key must stay identical to daemon-rs/src/release_signing.pub",
        )


if __name__ == "__main__":
    unittest.main()
