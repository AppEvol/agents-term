"""End-to-end tests of the POSIX installer for the Rust daemon."""

from __future__ import annotations

import base64
import hashlib
import http.server
import os
import platform
import shutil
import socketserver
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
INSTALL_SCRIPT = Path(__file__).resolve().parent / "install.sh"
SIGNING_SCRIPT = REPO_ROOT / "scripts" / "release_signing.py"


def _host_arch() -> str:
    machine = platform.machine().lower()
    if machine in ("x86_64", "amd64"):
        return "x86_64"
    if machine in ("aarch64", "arm64"):
        return "aarch64"
    return machine


class _QuietHandler(http.server.SimpleHTTPRequestHandler):
    downloads = 0
    asset_name = ""

    def do_GET(self) -> None:
        if self.path.lstrip("/") == self.asset_name:
            type(self).downloads += 1
        super().do_GET()

    def log_message(self, format: str, *args: Any) -> None:
        pass


class InstallScriptTest(unittest.TestCase):
    def setUp(self) -> None:
        if platform.system() != "Linux":
            self.skipTest("daemon/installer/install.sh targets Linux")
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-install-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.home = self.tmp / "home"
        self.home.mkdir()
        self.release_dir = self.tmp / "release"
        self.release_dir.mkdir()
        self.asset_name = f"agentsterm-daemon-linux-{_host_arch()}"

        self.signing_key_path = self.tmp / "signing.pem"
        pub_proc = subprocess.run(
            [
                sys.executable,
                str(REPO_ROOT / "scripts" / "release_signing.py"),
                "keygen",
                "--out",
                str(self.signing_key_path),
                "--format",
                "spki-b64",
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        self.signing_pubkey = pub_proc.stdout.strip()

        handler_cls = type(
            "ReleaseHandler",
            (_QuietHandler,),
            {"downloads": 0, "asset_name": self.asset_name},
        )
        self.handler_cls = handler_cls

        def make_handler(*args: Any, **kwargs: Any) -> Any:
            return handler_cls(*args, directory=str(self.release_dir), **kwargs)

        self.httpd = socketserver.TCPServer(("127.0.0.1", 0), make_handler)
        self.addCleanup(self.httpd.server_close)
        self.addCleanup(self.httpd.shutdown)
        self.http_port = self.httpd.server_address[1]
        self.http_thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.http_thread.start()

        self.env = {
            **{k: v for k, v in os.environ.items() if not k.startswith("AGENTSTERM_")},
            "HOME": str(self.home),
            "AGENTSTERM_RELEASE_BASE_URL": f"http://127.0.0.1:{self.http_port}",
            "AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE": "1",
            "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY": self.signing_pubkey,
        }

    def publish_fake_binary(
        self,
        label: str,
        *,
        exit_code: int = 0,
        bad_sha: bool = False,
        bad_sig: bool = False,
        omit_sig: bool = False,
        build_hash: str = "a" * 40,
        sentinel_path: Path | None = None,
    ) -> None:
        sentinel_line = f'touch "{sentinel_path}"\n' if sentinel_path else ""
        body = (
            "#!/usr/bin/env sh\n"
            f"# AGENTSTERM_BUILD_HASH_V1:{build_hash}:END\n"
            f"{sentinel_line}"
            f'echo ">>> fake-daemon {label} args: $*"\n'
            f'if [ "{exit_code}" -ne 0 ]; then exit {exit_code}; fi\n'
            f'echo "agentsterm://connect?host=127.0.0.1&port=$3&token=tok_{label}"\n'
        ).encode()
        (self.release_dir / self.asset_name).write_bytes(body)
        sha = "0" * 64 if bad_sha else hashlib.sha256(body).hexdigest()
        sha_path = self.release_dir / f"{self.asset_name}.sha256"
        sig_path = self.release_dir / f"{self.asset_name}.sha256.sig"
        sha_path.write_text(f"{sha}  {self.asset_name}\n", encoding="utf-8")
        if omit_sig:
            if sig_path.exists():
                sig_path.unlink()
        elif bad_sig:
            sig_path.write_text(base64.b64encode(b"\x00" * 64).decode("ascii") + "\n", encoding="utf-8")
        else:
            subprocess.run(
                [
                    sys.executable,
                    str(SIGNING_SCRIPT),
                    "sign",
                    "--key-file",
                    str(self.signing_key_path),
                    str(sha_path),
                ],
                check=True,
                capture_output=True,
                text=True,
            )

    def run_install(self, *args: str, env_override: dict[str, str | None] | None = None) -> subprocess.CompletedProcess:
        env = dict(self.env)
        if env_override:
            for k, v in env_override.items():
                if v is None:
                    env.pop(k, None)
                else:
                    env[k] = v
        return subprocess.run(
            ["sh", str(INSTALL_SCRIPT), "--port", "7591", *args],
            env=env,
            capture_output=True,
            text=True,
            timeout=30,
        )

    def test_downloads_verifies_skips_when_current_and_upgrades(self) -> None:
        self.publish_fake_binary("v1")
        r1 = self.run_install()
        self.assertEqual(r1.returncode, 0, r1.stdout + r1.stderr)
        self.assertEqual(self.handler_cls.downloads, 1)
        self.assertIn("fake-daemon v1 args: install --port 7591", r1.stdout)
        self.assertIn("token=tok_v1", r1.stdout)

        # Second run with same checksum skips downloading the binary.
        r2 = self.run_install()
        self.assertEqual(r2.returncode, 0, r2.stdout + r2.stderr)
        self.assertEqual(self.handler_cls.downloads, 1)
        self.assertIn("already matches release SHA-256", r2.stdout)

        # Publishing v2 triggers download + atomic replacement.
        self.publish_fake_binary("v2")
        r3 = self.run_install("--force-restart")
        self.assertEqual(r3.returncode, 0, r3.stdout + r3.stderr)
        self.assertEqual(self.handler_cls.downloads, 2)
        self.assertIn("fake-daemon v2 args: install --port 7591 --force-restart", r3.stdout)

    def test_checksum_and_signature_mismatch_rejected_without_overwriting(self) -> None:
        self.publish_fake_binary("good")
        self.assertEqual(self.run_install().returncode, 0)
        installed = self.home / ".agents-term" / "bin" / "agentsterm-daemon"
        self.assertTrue(installed.is_file())
        self.assertEqual(os.stat(self.home / ".agents-term").st_mode & 0o777, 0o700)
        before = installed.read_bytes()

        self.publish_fake_binary("corrupt", bad_sha=True)
        bad = self.run_install()
        self.assertEqual(bad.returncode, 3)
        self.assertIn("SHA-256 mismatch", bad.stderr)
        self.assertEqual(installed.read_bytes(), before)

        if shutil.which("openssl"):
            self.publish_fake_binary("forged", bad_sig=True)
            bad_sig = self.run_install()
            self.assertEqual(bad_sig.returncode, 3)
            self.assertIn("Ed25519 signature verification failed", bad_sig.stderr)
            self.assertEqual(installed.read_bytes(), before)

            self.publish_fake_binary("unsigned", omit_sig=True)
            no_sig = self.run_install()
            self.assertEqual(no_sig.returncode, 3)
            self.assertEqual(installed.read_bytes(), before)

    def test_enforces_https_and_expected_build_hash_before_execution(self) -> None:
        self.publish_fake_binary("v1", build_hash="1" * 40)

        # Plain HTTP rejected without explicit test opt-in.
        no_opt = self.run_install(env_override={"AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE": None})
        self.assertEqual(no_opt.returncode, 3)
        self.assertIn("HTTPS is required", no_opt.stderr)

        # Non-loopback HTTP and userinfo tricks rejected even with opt-in.
        for bad_url in (
            "http://example.com/releases",
            "http://127.0.0.1:80@evil.example/releases",
            "http://127.0.0.1.evil.example/releases",
            "file:///tmp/releases",
        ):
            res = self.run_install(env_override={"AGENTSTERM_RELEASE_BASE_URL": bad_url})
            self.assertEqual(res.returncode, 3, f"expected {bad_url} to fail")

        # Expected build hash mismatch rejects BEFORE executing the downloaded binary.
        sentinel = self.tmp / "pwned"
        self.publish_fake_binary("wrong-hash", build_hash="2" * 40, sentinel_path=sentinel)
        mismatch = self.run_install(env_override={"AGENTSTERM_EXPECTED_BUILD_HASH": "1" * 40})
        self.assertEqual(mismatch.returncode, 3)
        self.assertIn("build hash marker did not match", mismatch.stderr)
        self.assertFalse(sentinel.exists(), "untrusted binary must never execute on hash mismatch")

        # Matching expected build hash succeeds.
        ok = self.run_install(env_override={"AGENTSTERM_EXPECTED_BUILD_HASH": "2" * 40})
        self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
        self.assertTrue(sentinel.exists())

    def test_respects_agentsterm_home_override(self) -> None:
        self.publish_fake_binary("custom")
        custom_home = self.tmp / "custom-agents-term"
        res = self.run_install(env_override={"AGENTSTERM_HOME": str(custom_home)})
        self.assertEqual(res.returncode, 0, res.stdout + res.stderr)
        self.assertTrue((custom_home / "bin" / "agentsterm-daemon").is_file())
        self.assertFalse((self.home / ".agents-term").exists())

    def test_propagates_daemon_install_exit_code(self) -> None:
        self.publish_fake_binary("unhealthy", exit_code=4)
        res = self.run_install()
        self.assertEqual(res.returncode, 4)

    def test_private_dirs_are_0700_and_reject_symlinks_wrong_owner_and_chmod_failure(self) -> None:
        self.publish_fake_binary("secure")

        # 1. Fresh install creates $APP_HOME, $APP_HOME/tmp, and $BIN_DIR with mode 0700.
        ok = self.run_install()
        self.assertEqual(ok.returncode, 0, ok.stdout + ok.stderr)
        app_home = self.home / ".agents-term"
        for sub in (app_home, app_home / "tmp", app_home / "bin"):
            self.assertEqual(os.lstat(sub).st_mode & 0o777, 0o700, f"expected 0700 on {sub}")

        # 2. Symlinked AGENTSTERM_HOME is rejected without writing into target.
        victim = self.tmp / "victim-dir"
        victim.mkdir()
        sym_home = self.tmp / "sym-home"
        sym_home.symlink_to(victim)
        sym_res = self.run_install(env_override={"AGENTSTERM_HOME": str(sym_home)})
        self.assertEqual(sym_res.returncode, 3)
        self.assertIn("Refusing symlink", sym_res.stderr)
        self.assertEqual(list(victim.iterdir()), [])

        # 3. Symlinked tmp subdir under AGENTSTERM_HOME is rejected.
        custom_home = self.tmp / "custom-sym-tmp"
        custom_home.mkdir(mode=0o700)
        (custom_home / "tmp").symlink_to(victim)
        sym_tmp_res = self.run_install(env_override={"AGENTSTERM_HOME": str(custom_home)})
        self.assertEqual(sym_tmp_res.returncode, 3)
        self.assertIn("Refusing symlink", sym_tmp_res.stderr)
        self.assertEqual(list(victim.iterdir()), [])

        # 4. Directory owned by another user (e.g. root-owned /etc when non-root) is rejected.
        if os.geteuid() != 0 and Path("/etc").is_dir() and os.stat("/etc").st_uid == 0:
            foreign_res = self.run_install(env_override={"AGENTSTERM_HOME": "/etc"})
            self.assertEqual(foreign_res.returncode, 3)
            self.assertIn("owned by uid", foreign_res.stderr)

        # 5. chmod failure is propagated rather than ignored.
        fake_bin = self.tmp / "fake-bin"
        fake_bin.mkdir()
        fake_chmod = fake_bin / "chmod"
        fake_chmod.write_text("#!/usr/bin/env sh\nexit 1\n", encoding="utf-8")
        fake_chmod.chmod(0o755)
        chmod_home = self.tmp / "chmod-fail-home"
        chmod_res = self.run_install(
            env_override={
                "AGENTSTERM_HOME": str(chmod_home),
                "PATH": f"{fake_bin}:{os.environ.get('PATH', '')}",
            }
        )
        self.assertEqual(chmod_res.returncode, 3)
        self.assertIn("Failed to set mode 0700", chmod_res.stderr)

    def test_cleans_up_stage_binary_when_final_rename_fails(self) -> None:
        self.publish_fake_binary("stage-fail")
        real_mv = shutil.which("mv")
        self.assertIsNotNone(real_mv)
        fake_bin = self.tmp / "fake-mv-bin"
        fake_bin.mkdir()
        fake_mv = fake_bin / "mv"
        fake_mv.write_text(
            f'#!/usr/bin/env sh\nif [ "$1" = "-f" ]; then\n  exit 1\nfi\nexec "{real_mv}" "$@"\n',
            encoding="utf-8",
        )
        fake_mv.chmod(0o755)
        stage_home = self.tmp / "stage-fail-home"
        res = self.run_install(
            env_override={
                "AGENTSTERM_HOME": str(stage_home),
                "PATH": f"{fake_bin}:{os.environ.get('PATH', '')}",
            }
        )
        self.assertNotEqual(res.returncode, 0)
        bin_dir = stage_home / "bin"
        leftovers = list(bin_dir.glob(".agentsterm-daemon.tmp.*"))
        self.assertEqual(leftovers, [], f"staging binary leaked: {leftovers}")

    def test_wget_fallback_enforces_https_only_when_supported(self) -> None:
        # Build a minimal PATH directory without curl so install.sh selects wget.
        no_curl_bin = self.tmp / "no-curl-bin"
        no_curl_bin.mkdir()
        for tool in (
            "sh",
            "uname",
            "id",
            "mkdir",
            "chmod",
            "stat",
            "ls",
            "awk",
            "mktemp",
            "rm",
            "grep",
            "tr",
            "cat",
        ):
            found = shutil.which(tool)
            if found:
                (no_curl_bin / tool).symlink_to(found)
        wget_log = self.tmp / "wget.args"
        fake_wget = no_curl_bin / "wget"
        fake_wget.write_text(
            "#!/usr/bin/env sh\n"
            'if [ "${1:-}" = "--help" ]; then\n'
            '  echo "  --https-only  go to HTTPS links only"\n'
            "  exit 0\n"
            "fi\n"
            f'printf "%s\\n" "$*" > "{wget_log}"\n'
            "exit 1\n",
            encoding="utf-8",
        )
        fake_wget.chmod(0o755)

        https_res = self.run_install(
            env_override={
                "AGENTSTERM_RELEASE_BASE_URL": "https://example.invalid/releases",
                "AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE": None,
                "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY": None,
                "PATH": str(no_curl_bin),
            }
        )
        self.assertEqual(https_res.returncode, 3)
        self.assertTrue(wget_log.is_file(), "expected fake wget to be invoked")
        self.assertIn("--https-only", wget_log.read_text(encoding="utf-8"))

        # BusyBox-style wget without --https-only emits a warning and still runs.
        wget_log.unlink()
        fake_wget.write_text(
            "#!/usr/bin/env sh\n"
            'if [ "${1:-}" = "--help" ]; then\n'
            '  echo "BusyBox wget"\n'
            "  exit 1\n"
            "fi\n"
            f'printf "%s\\n" "$*" > "{wget_log}"\n'
            "exit 1\n",
            encoding="utf-8",
        )
        fake_wget.chmod(0o755)
        bb_res = self.run_install(
            env_override={
                "AGENTSTERM_RELEASE_BASE_URL": "https://example.invalid/releases",
                "AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE": None,
                "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY": None,
                "PATH": str(no_curl_bin),
            }
        )
        self.assertEqual(bb_res.returncode, 3)
        self.assertIn("does not support --https-only", bb_res.stderr)
        self.assertNotIn("--https-only", wget_log.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
