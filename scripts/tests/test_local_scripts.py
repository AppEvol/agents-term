"""Unit tests for local-development scripts in scripts/."""

from __future__ import annotations

import base64
import fcntl
import hashlib
import os
import platform
import re
import shutil
import stat
import subprocess
import tempfile
import textwrap
import time
import unittest
from pathlib import Path
from typing import Dict, List, Optional

REPO_ROOT = Path(__file__).resolve().parents[2]
ENSURE_KEYSTORE = REPO_ROOT / "scripts" / "ensure-debug-keystore.sh"
INSTALL_SDK = REPO_ROOT / "scripts" / "install-android-sdk.sh"
BUILD_GHOSTTY_VT = REPO_ROOT / "scripts" / "build-libghostty-vt.sh"
STATIC_CHECKS = REPO_ROOT / "scripts" / "static-checks.sh"
RUN_ANNEAL_CHECKS = REPO_ROOT / "scripts" / "run-anneal-checks.sh"
RUN_MUTATION_TESTS = REPO_ROOT / "scripts" / "run-mutation-tests.sh"


def _write_executable(path: Path, content: str) -> None:
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _create_fake_ndk(path: Path, revision: str | None = None) -> Path:
    (path / "toolchains" / "llvm").mkdir(parents=True, exist_ok=True)
    if revision is not None:
        (path / "source.properties").write_text(
            f"Pkg.Desc = Android NDK\nPkg.Revision = {revision}\n",
            encoding="utf-8",
        )
    return path


class LocalScriptsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-local-scripts-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.work = self.tmp / "work"
        self.work.mkdir()
        self.fake_bin = self.tmp / "bin"
        self.fake_bin.mkdir()

    def _base_env(self, **extra: str) -> Dict[str, str]:
        env = {**os.environ, "PATH": f"{self.fake_bin}:{os.environ.get('PATH', '')}"}
        for key in (
            "DEBUG_KEYSTORE_BASE64",
            "ANDROID_PLATFORM",
            "ANDROID_BUILD_TOOLS",
            "ANDROID_NDK_PACKAGE",
            "ANDROID_NDK",
            "ANDROID_NDK_HOME",
            "ANDROID_NDK_ROOT",
            "ANDROID_NDK_VERSION",
            "GHOSTTY_VT_ANDROID_NDK_HOME",
        ):
            env.pop(key, None)
        env.update(extra)
        return env

    def test_ensure_debug_keystore_keeps_existing_file(self) -> None:
        keystore = self.work / "debug.keystore"
        keystore.write_bytes(b"existing-keystore")
        _write_executable(self.fake_bin / "keytool", "#!/usr/bin/env bash\nexit 99\n")

        proc = subprocess.run(
            [str(ENSURE_KEYSTORE)],
            cwd=self.work,
            env=self._base_env(DEBUG_KEYSTORE_BASE64=base64.b64encode(b"other").decode()),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(keystore.read_bytes(), b"existing-keystore")

    def test_ensure_debug_keystore_decodes_from_env_var(self) -> None:
        payload = b"secret-keystore-bytes"
        proc = subprocess.run(
            [str(ENSURE_KEYSTORE)],
            cwd=self.work,
            env=self._base_env(DEBUG_KEYSTORE_BASE64=base64.b64encode(payload).decode()),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual((self.work / "debug.keystore").read_bytes(), payload)

    def test_ensure_debug_keystore_decodes_from_base64_file(self) -> None:
        payload = b"file-keystore-bytes"
        (self.work / "debug.keystore.base64").write_text(base64.b64encode(payload).decode(), encoding="utf-8")

        proc = subprocess.run(
            [str(ENSURE_KEYSTORE)],
            cwd=self.work,
            env=self._base_env(),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual((self.work / "debug.keystore").read_bytes(), payload)

    def test_ensure_debug_keystore_generates_with_keytool(self) -> None:
        log = self.tmp / "keytool.log"
        _write_executable(
            self.fake_bin / "keytool",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\\n' "$*" > "{log}"
                touch debug.keystore
                """
            ),
        )

        proc = subprocess.run(
            [str(ENSURE_KEYSTORE)],
            cwd=self.work,
            env=self._base_env(),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertTrue((self.work / "debug.keystore").is_file())
        args = log.read_text(encoding="utf-8")
        self.assertIn("-genkeypair", args)
        self.assertIn("-keystore debug.keystore", args)
        self.assertIn("-alias androiddebugkey", args)

    def test_install_android_sdk_runs_sdkmanager(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        sdk_bin = sdk_root / "cmdline-tools" / "latest" / "bin"
        sdk_bin.mkdir(parents=True)
        log = self.tmp / "sdkmanager.log"
        _write_executable(
            sdk_bin / "sdkmanager",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{log}"
                """
            ),
        )

        proc = subprocess.run(
            [str(INSTALL_SDK)],
            env=self._base_env(ANDROID_HOME=str(sdk_root)),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        lines = log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lines), 2)
        self.assertEqual(lines[0], "--licenses")
        packages = lines[1].split()
        self.assertTrue(any(p.startswith("platforms;android-") for p in packages), packages)
        self.assertTrue(any(p.startswith("build-tools;") for p in packages), packages)
        self.assertTrue(any(p.startswith("ndk;") for p in packages), packages)

    def test_install_android_sdk_fails_without_android_home(self) -> None:
        env = self._base_env()
        env.pop("ANDROID_HOME", None)
        env.pop("ANDROID_SDK_ROOT", None)
        proc = subprocess.run([str(INSTALL_SDK)], env=env, capture_output=True, text=True)
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("ANDROID_HOME", proc.stderr)

    def test_install_android_sdk_ignores_preexported_android_ndk_path(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        sdk_bin = sdk_root / "cmdline-tools" / "latest" / "bin"
        sdk_bin.mkdir(parents=True)
        log = self.tmp / "sdkmanager.log"
        _write_executable(
            sdk_bin / "sdkmanager",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{log}"
                """
            ),
        )

        proc = subprocess.run(
            [str(INSTALL_SDK)],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                ANDROID_NDK="/usr/local/lib/android/sdk/ndk/27.3.13750724",
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        lines = log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lines), 2)
        self.assertEqual(lines[0], "--licenses")
        packages = lines[1].split()
        self.assertTrue(any(p.startswith("ndk;") for p in packages), packages)
        self.assertNotIn("27.3.13750724", lines[1])

    def test_install_android_sdk_respects_android_ndk_package_override(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        sdk_bin = sdk_root / "cmdline-tools" / "latest" / "bin"
        sdk_bin.mkdir(parents=True)
        log = self.tmp / "sdkmanager.log"
        _write_executable(
            sdk_bin / "sdkmanager",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{log}"
                """
            ),
        )

        proc = subprocess.run(
            [str(INSTALL_SDK)],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                ANDROID_NDK="/usr/local/lib/android/sdk/ndk/27.3.13750724",
                ANDROID_NDK_PACKAGE="ndk;29.1.00000000",
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        lines = log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lines), 2)
        self.assertEqual(lines[0], "--licenses")
        packages = lines[1].split()
        self.assertIn("ndk;29.1.00000000", packages)
        self.assertNotIn("27.3.13750724", lines[1])

    def test_build_libghostty_vt_prefers_pinned_sdk_ndk_over_older_env_ndk(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        ndk_27 = _create_fake_ndk(sdk_root / "ndk" / "27.3.13750724", "27.3.13750724")
        ndk_29 = _create_fake_ndk(sdk_root / "ndk" / "29.0.14206865", "29.0.14206865")

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--print-ndk-home"],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                ANDROID_NDK=str(ndk_27),
                ANDROID_NDK_HOME=str(ndk_27),
                ANDROID_NDK_ROOT=str(ndk_27),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(proc.stdout.strip(), str(ndk_29))

    def test_build_libghostty_vt_respects_explicit_ndk_override(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        _create_fake_ndk(sdk_root / "ndk" / "29.0.14206865", "29.0.14206865")
        custom_ndk = _create_fake_ndk(self.tmp / "custom-ndk", "29.0.14206865")

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--print-ndk-home"],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                GHOSTTY_VT_ANDROID_NDK_HOME=str(custom_ndk),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(proc.stdout.strip(), str(custom_ndk))

        bad_proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--print-ndk-home"],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                GHOSTTY_VT_ANDROID_NDK_HOME=str(self.tmp / "missing-ndk"),
            ),
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(bad_proc.returncode, 0)
        self.assertIn("GHOSTTY_VT_ANDROID_NDK_HOME", bad_proc.stderr)

    def test_build_libghostty_vt_ignores_older_env_ndk_when_newer_sdk_ndk_exists(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        ndk_27 = _create_fake_ndk(sdk_root / "ndk" / "27.3.13750724", "27.3.13750724")
        ndk_29_newer = _create_fake_ndk(sdk_root / "ndk" / "29.1.99999999", "29.1.99999999")

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--print-ndk-home"],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                ANDROID_NDK_HOME=str(ndk_27),
                ANDROID_NDK_ROOT=str(ndk_27),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(proc.stdout.strip(), str(ndk_29_newer))

    def test_build_libghostty_vt_uses_matching_major_env_ndk_when_sdk_lacks_pinned(self) -> None:
        sdk_root = self.tmp / "android-sdk"
        _create_fake_ndk(sdk_root / "ndk" / "27.3.13750724", "27.3.13750724")
        standalone_ndk_29 = _create_fake_ndk(self.tmp / "standalone-ndk-r29", "29.0.14206865")

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--print-ndk-home"],
            env=self._base_env(
                ANDROID_HOME=str(sdk_root),
                ANDROID_NDK_HOME=str(standalone_ndk_29),
            ),
            capture_output=True,
            text=True,
        )
        self.assertEqual(proc.returncode, 0, msg=proc.stderr)
        self.assertEqual(proc.stdout.strip(), str(standalone_ndk_29))

    def test_build_libghostty_vt_serializes_shared_cache_with_flock(self) -> None:
        if shutil.which("flock") is None:
            self.skipTest("flock not installed")

        machine = platform.machine()
        if machine == "x86_64":
            host_zig_target = "x86_64-linux-gnu"
        elif machine in ("aarch64", "arm64"):
            host_zig_target = "aarch64-linux-gnu"
        else:
            self.skipTest(f"unsupported host architecture: {machine}")

        cache_dir = self.tmp / "ghostty-cache"
        out_dir = self.tmp / "ghostty-out"
        prefix = cache_dir / "built-1.1.0" / f"{host_zig_target}-ReleaseFast"
        (prefix / "lib").mkdir(parents=True)
        (prefix / "include" / "ghostty").mkdir(parents=True)
        (prefix / "lib" / "libghostty-vt.a").write_bytes(b"fake-archive")
        (prefix / "include" / "ghostty" / "vt.h").write_text("// fake header\n", encoding="utf-8")

        fake_jdk = self.tmp / "fake-jdk"
        (fake_jdk / "include" / "linux").mkdir(parents=True)
        (fake_jdk / "include" / "jni.h").write_text("// fake jni\n", encoding="utf-8")

        _write_executable(
            self.fake_bin / "cc",
            textwrap.dedent(
                """\
                #!/usr/bin/env bash
                set -euo pipefail
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then
                    out="$2"
                    shift 2
                    continue
                  fi
                  shift
                done
                printf 'fake-so' > "$out"
                """
            ),
        )

        lock_path = cache_dir / ".lock"
        with lock_path.open("w", encoding="utf-8") as lock_file:
            fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
            with subprocess.Popen(
                [str(BUILD_GHOSTTY_VT), "--host-only"],
                env=self._base_env(
                    GHOSTTY_VT_CACHE_DIR=str(cache_dir),
                    GHOSTTY_VT_OUT_DIR=str(out_dir),
                    JAVA_HOME=str(fake_jdk),
                ),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as proc:
                try:
                    time.sleep(0.2)
                    self.assertIsNone(proc.poll(), "build-libghostty-vt.sh should block while cache lock is held")
                finally:
                    fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)
                stdout, stderr = proc.communicate(timeout=10)
                self.assertEqual(proc.returncode, 0, msg=f"stdout={stdout}\nstderr={stderr}")

        self.assertTrue((out_dir / "host" / "libghostty_vt_jni.so").is_file())
        self.assertEqual(cache_dir.stat().st_mode & 0o777, 0o700)

    def test_build_libghostty_vt_host_uses_hardening_flags_and_0700_cache(self) -> None:
        machine = platform.machine()
        if machine == "x86_64":
            host_zig_target = "x86_64-linux-gnu"
        elif machine in ("aarch64", "arm64"):
            host_zig_target = "aarch64-linux-gnu"
        else:
            self.skipTest(f"unsupported host architecture: {machine}")

        cache_dir = self.tmp / "ghostty-hardened-cache"
        out_dir = self.tmp / "ghostty-hardened-out"
        prefix = cache_dir / "built-1.1.0" / f"{host_zig_target}-ReleaseFast"
        (prefix / "lib").mkdir(parents=True)
        (prefix / "include" / "ghostty").mkdir(parents=True)
        (prefix / "lib" / "libghostty-vt.a").write_bytes(b"fake-archive")
        (prefix / "include" / "ghostty" / "vt.h").write_text("// fake header\n", encoding="utf-8")
        cache_dir.chmod(0o755)

        fake_jdk = self.tmp / "fake-jdk"
        (fake_jdk / "include" / "linux").mkdir(parents=True)
        (fake_jdk / "include" / "jni.h").write_text("// fake jni\n", encoding="utf-8")

        args_log = self.tmp / "cc-args.txt"
        _write_executable(
            self.fake_bin / "cc",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\\n' "$@" > "{args_log}"
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then
                    out="$2"
                    shift 2
                    continue
                  fi
                  shift
                done
                printf 'fake-so' > "$out"
                """
            ),
        )

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--host-only"],
            env=self._base_env(
                GHOSTTY_VT_CACHE_DIR=str(cache_dir),
                GHOSTTY_VT_OUT_DIR=str(out_dir),
                JAVA_HOME=str(fake_jdk),
            ),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertEqual(cache_dir.stat().st_mode & 0o777, 0o700)
        cc_args = args_log.read_text(encoding="utf-8").splitlines()
        self.assertIn("-fstack-protector-strong", cc_args)
        self.assertIn("-D_FORTIFY_SOURCE=2", cc_args)
        self.assertIn("-Wl,-z,relro,-z,now", cc_args)
        self.assertIn("-Wl,-z,noexecstack", cc_args)

    def _seed_fake_static_checks_venv(self, cache_dir: Path) -> None:
        script_text = STATIC_CHECKS.read_text(encoding="utf-8")
        versions: Dict[str, str] = {}
        for line in script_text.splitlines():
            for key in ("RUFF_VERSION", "TY_VERSION", "VULTURE_VERSION"):
                if line.startswith(f"{key}="):
                    versions[key] = line.split("=", 1)[1].strip()
        venv_bin = (
            cache_dir
            / f"venv-ruff{versions['RUFF_VERSION']}-ty{versions['TY_VERSION']}-vulture{versions['VULTURE_VERSION']}"
            / "bin"
        )
        venv_bin.mkdir(parents=True, exist_ok=True)
        for tool in ("ruff", "ty", "vulture"):
            _write_executable(venv_bin / tool, "#!/usr/bin/env bash\nexit 0\n")

    def test_static_checks_rejects_sha256_mismatch(self) -> None:
        cache_dir = self.tmp / "static-checks-cache"
        self._seed_fake_static_checks_venv(cache_dir)
        _write_executable(
            self.fake_bin / "curl",
            textwrap.dedent(
                """\
                #!/usr/bin/env bash
                set -euo pipefail
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; shift 2; else shift; fi
                done
                printf 'tampered-payload' > "$out"
                """
            ),
        )

        proc = subprocess.run(
            [str(STATIC_CHECKS), "--ensure-tools"],
            env=self._base_env(STATIC_CHECKS_CACHE=str(cache_dir)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("SHA-256 mismatch", proc.stderr)
        bin_dir = cache_dir / "bin"
        self.assertEqual(list(bin_dir.glob("*.jar*")), [])

    def test_static_checks_re_downloads_corrupted_cached_jar(self) -> None:
        cache_dir = self.tmp / "static-checks-corrupt-cache"
        self._seed_fake_static_checks_venv(cache_dir)
        script_text = STATIC_CHECKS.read_text(encoding="utf-8")
        ktfmt_version = next(
            line.split("=", 1)[1].strip() for line in script_text.splitlines() if line.startswith("KTFMT_VERSION=")
        )
        bin_dir = cache_dir / "bin"
        bin_dir.mkdir(parents=True, exist_ok=True)
        corrupt_jar = bin_dir / f"ktfmt-{ktfmt_version}-with-dependencies.jar"
        corrupt_jar.write_bytes(b"corrupted-cached-bytes")

        curl_log = self.tmp / "curl-urls.txt"
        _write_executable(
            self.fake_bin / "curl",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{curl_log}"
                exit 42
                """
            ),
        )

        proc = subprocess.run(
            [str(STATIC_CHECKS), "--ensure-tools"],
            env=self._base_env(STATIC_CHECKS_CACHE=str(cache_dir)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 42)
        self.assertIn("checksum mismatch", proc.stderr)
        self.assertFalse(corrupt_jar.exists())
        self.assertIn(f"ktfmt-{ktfmt_version}-with-dependencies.jar", curl_log.read_text(encoding="utf-8"))

    def test_static_checks_serializes_shared_cache_with_flock(self) -> None:
        if shutil.which("flock") is None:
            self.skipTest("flock not installed")

        cache_dir = self.tmp / "static-checks-lock-cache"
        self._seed_fake_static_checks_venv(cache_dir)
        _write_executable(self.fake_bin / "curl", "#!/usr/bin/env bash\nexit 42\n")

        lock_path = cache_dir / ".lock"
        with lock_path.open("w", encoding="utf-8") as lock_file:
            fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
            with subprocess.Popen(
                [str(STATIC_CHECKS), "--ensure-tools"],
                env=self._base_env(STATIC_CHECKS_CACHE=str(cache_dir)),
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            ) as proc:
                try:
                    time.sleep(0.2)
                    self.assertIsNone(proc.poll(), "static-checks.sh should block while cache lock is held")
                finally:
                    fcntl.flock(lock_file.fileno(), fcntl.LOCK_UN)
                _stdout, _stderr = proc.communicate(timeout=10)
                self.assertEqual(proc.returncode, 42)

    def _seed_fake_cargo_anneal(
        self,
        log_path: Path,
        *,
        skip_receipt: bool = False,
        fail_inspect: bool = False,
    ) -> str:
        script_text = RUN_ANNEAL_CHECKS.read_text(encoding="utf-8")
        version = next(
            line.split("=", 1)[1].strip().strip('"')
            for line in script_text.splitlines()
            if line.startswith("CARGO_ANNEAL_VERSION=")
        )
        _write_executable(
            self.fake_bin / "cargo-anneal",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                if [ "${{1:-}}" = "--version" ]; then
                  echo "cargo-anneal {version}"
                  exit 0
                fi
                printf '%s\\n' "$*" >> "{log_path}"
                case "${{1:-}}" in
                  setup)
                    exit 0
                    ;;
                  verify)
                    manifest=""
                    shift
                    while [ $# -gt 0 ]; do
                      if [ "$1" = "--batch" ]; then manifest="$2"; shift 2; else shift; fi
                    done
                    if [ "{1 if skip_receipt else 0}" = "0" ]; then
                      python3 - "$manifest" <<'PY'
import json, sys
from pathlib import Path
data = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
for unit in data["units"]:
    Path(unit["receipt_out"]).write_text(json.dumps({{"id": unit["id"]}}), encoding="utf-8")
PY
                    fi
                    exit 0
                    ;;
                  inspect)
                    if [ "{1 if fail_inspect else 0}" = "1" ]; then
                      echo "tainted receipt" >&2
                      exit 1
                    fi
                    exit 0
                    ;;
                  *)
                    exit 99
                    ;;
                esac
                """
            ),
        )
        return version

    def test_run_anneal_checks_verifies_batch_and_audits_all_receipts(self) -> None:
        log = self.tmp / "anneal.log"
        self._seed_fake_cargo_anneal(log)
        olean_cache = self.tmp / "olean-cache"

        proc = subprocess.run(
            [str(RUN_ANNEAL_CHECKS), "--jobs", "3"],
            env=self._base_env(ANNEAL_OLEAN_CACHE_DIR=str(olean_cache)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        calls = log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(calls[0], "setup --clear-old")
        self.assertIn("verify --batch ", calls[1])
        self.assertIn("--batch-jobs 3", calls[1])
        self.assertIn(f"--olean-cache-dir {olean_cache}", calls[1])
        inspect_calls = [line for line in calls if line.startswith("inspect ")]
        self.assertEqual(len(inspect_calls), 3)
        for uid, line in zip(("pty_ring_math", "store_page_plan", "security_checks"), inspect_calls):
            self.assertIn(f"{uid}.receipt.json", line)
            self.assertIn("--require-untainted", line)
            self.assertIn("--require-containment", line)
            self.assertIn("--allow-anneal-unstable=mir_ast,mir_semantics", line)

    def test_run_anneal_checks_unit_filter_and_unknown_unit_fail_closed(self) -> None:
        log = self.tmp / "anneal-unit.log"
        self._seed_fake_cargo_anneal(log)
        olean_cache = self.tmp / "olean-cache"

        ok_proc = subprocess.run(
            [str(RUN_ANNEAL_CHECKS), "--unit", "security_checks"],
            env=self._base_env(ANNEAL_OLEAN_CACHE_DIR=str(olean_cache)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(ok_proc.returncode, 0, msg=f"stdout={ok_proc.stdout}\nstderr={ok_proc.stderr}")
        inspect_calls = [line for line in log.read_text(encoding="utf-8").splitlines() if line.startswith("inspect ")]
        self.assertEqual(len(inspect_calls), 1)
        self.assertIn("security_checks.receipt.json", inspect_calls[0])

        log.unlink()
        bad_proc = subprocess.run(
            [str(RUN_ANNEAL_CHECKS), "--unit", "nonexistent_unit"],
            env=self._base_env(ANNEAL_OLEAN_CACHE_DIR=str(olean_cache)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(bad_proc.returncode, 0)
        self.assertIn("unknown Anneal unit", bad_proc.stderr)
        self.assertNotIn("verify ", log.read_text(encoding="utf-8"))

    def test_run_anneal_checks_fails_on_missing_receipt_or_inspect_failure(self) -> None:
        olean_cache = self.tmp / "olean-cache"

        log_missing = self.tmp / "anneal-missing.log"
        self._seed_fake_cargo_anneal(log_missing, skip_receipt=True)
        proc_missing = subprocess.run(
            [str(RUN_ANNEAL_CHECKS), "--unit", "pty_ring_math"],
            env=self._base_env(ANNEAL_OLEAN_CACHE_DIR=str(olean_cache)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(proc_missing.returncode, 0)
        self.assertIn("missing receipt", proc_missing.stderr)

        log_tainted = self.tmp / "anneal-tainted.log"
        self._seed_fake_cargo_anneal(log_tainted, fail_inspect=True)
        proc_tainted = subprocess.run(
            [str(RUN_ANNEAL_CHECKS), "--unit", "pty_ring_math"],
            env=self._base_env(ANNEAL_OLEAN_CACHE_DIR=str(olean_cache)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(proc_tainted.returncode, 0)
        self.assertIn("tainted receipt", proc_tainted.stderr)

    def test_run_mutation_tests_cleans_temp_dir_on_curl_or_tar_failure(self) -> None:
        if platform.machine() not in ("x86_64", "amd64"):
            self.skipTest("tarball download path is only used on x86_64")
        script_text = RUN_MUTATION_TESTS.read_text(encoding="utf-8")
        sha_key = (
            "CARGO_MUTANTS_SHA256_DARWIN_X86_64"
            if platform.system() == "Darwin"
            else "CARGO_MUTANTS_SHA256_LINUX_X86_64"
        )
        expected_sha = next(
            line.split("=", 1)[1].strip().strip('"')
            for line in script_text.splitlines()
            if line.startswith(f"{sha_key}=")
        )
        cache_dir = self.tmp / "mutants-cache"
        tmp_root = self.tmp / "mutants-tmp"
        tmp_root.mkdir()

        _write_executable(self.fake_bin / "curl", "#!/usr/bin/env bash\nexit 22\n")
        curl_proc = subprocess.run(
            [str(RUN_MUTATION_TESTS), "--ensure-tool"],
            env=self._base_env(CARGO_MUTANTS_CACHE=str(cache_dir), TMPDIR=str(tmp_root)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(curl_proc.returncode, 0)
        self.assertEqual(list(tmp_root.iterdir()), [], "tmp dir leaked after curl failure")

        _write_executable(
            self.fake_bin / "curl",
            textwrap.dedent(
                """\
                #!/usr/bin/env bash
                set -euo pipefail
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; shift 2; else shift; fi
                done
                printf 'valid-looking-archive' > "$out"
                """
            ),
        )
        _write_executable(
            self.fake_bin / "sha256sum",
            f'#!/usr/bin/env bash\nprintf \'%s  %s\\n\' "{expected_sha}" "$1"\n',
        )
        _write_executable(self.fake_bin / "tar", "#!/usr/bin/env bash\nexit 2\n")
        tar_proc = subprocess.run(
            [str(RUN_MUTATION_TESTS), "--ensure-tool"],
            env=self._base_env(CARGO_MUTANTS_CACHE=str(cache_dir), TMPDIR=str(tmp_root)),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(tar_proc.returncode, 0)
        self.assertEqual(list(tmp_root.iterdir()), [], "tmp dir leaked after tar failure")

    def test_build_libghostty_vt_cleans_stage_dir_on_tar_failure(self) -> None:
        machine = platform.machine()
        if machine == "x86_64":
            host_zig_target = "x86_64-linux-gnu"
            zig_sha_key = "ZIG_X86_64_SHA256"
        elif machine in ("aarch64", "arm64"):
            host_zig_target = "aarch64-linux-gnu"
            zig_sha_key = "ZIG_AARCH64_SHA256"
        else:
            self.skipTest(f"unsupported host architecture: {machine}")

        script_text = BUILD_GHOSTTY_VT.read_text(encoding="utf-8")
        zig_sha = next(
            line.split("=", 1)[1].strip().strip('"')
            for line in script_text.splitlines()
            if line.startswith(f"{zig_sha_key}=")
        )
        zig_ver = next(
            line.split("=", 1)[1].strip().strip('"')
            for line in script_text.splitlines()
            if line.startswith("ZIG_VERSION=")
        )
        cache_dir = self.tmp / "ghostty-stage-cleanup"
        downloads_dir = cache_dir / "downloads"
        downloads_dir.mkdir(parents=True)
        tarball_name = f"zig-{'x86_64' if host_zig_target.startswith('x86_64') else 'aarch64'}-linux-{zig_ver}.tar.xz"
        (downloads_dir / tarball_name).write_bytes(b"corrupt")
        _write_executable(
            self.fake_bin / "sha256sum",
            f'#!/usr/bin/env bash\nprintf \'%s  %s\\n\' "{zig_sha}" "$1"\n',
        )
        _write_executable(self.fake_bin / "tar", "#!/usr/bin/env bash\nexit 2\n")
        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--host-only"],
            env=self._base_env(
                GHOSTTY_VT_PREBUILT="0",
                GHOSTTY_VT_CACHE_DIR=str(cache_dir),
                GHOSTTY_VT_OUT_DIR=str(self.tmp / "out"),
            ),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertNotEqual(proc.returncode, 0)
        self.assertEqual(list(cache_dir.glob("zig-*.tmp.*")), [], "zig staging dir leaked after tar failure")

    def _run_ghostty_host_build_with_archive(self, archive: Optional[Path], sha256: str) -> subprocess.CompletedProcess:
        """Run a copy of the script pinned to ``sha256`` with ``curl`` serving ``archive`` (404 when None)."""
        script = self.tmp / "repo" / "scripts" / "build-libghostty-vt.sh"
        jni_src = self.tmp / "repo" / "android/feature/terminal/src/main/jni/ghostty_vt_jni.c"
        for path in (script, jni_src):
            path.parent.mkdir(parents=True, exist_ok=True)
        jni_src.write_text("// fake\n", encoding="utf-8")
        _write_executable(
            script,
            re.sub(
                r'^GHOSTTY_VT_PREBUILT_SHA256=".*"$',
                f'GHOSTTY_VT_PREBUILT_SHA256="{sha256}"',
                BUILD_GHOSTTY_VT.read_text(encoding="utf-8"),
                flags=re.MULTILINE,
            ),
        )
        serve = f'cp "{archive}" "$out"' if archive else "exit 22"
        _write_executable(
            self.fake_bin / "curl",
            "#!/usr/bin/env bash\n"
            f'printf "%s\\n" "${{@: -1}}" >> "{self.tmp}/curl.log"\n'
            'while [ $# -gt 0 ]; do if [ "$1" = "-o" ]; then out="$2"; fi; shift; done\n'
            f'case "$(cat "{self.tmp}/curl.log" | tail -n 1)" in *ziglang.org*) exit 22 ;; esac\n'
            f"{serve}\n",
        )
        _write_executable(
            self.fake_bin / "cc",
            '#!/usr/bin/env bash\nwhile [ $# -gt 0 ]; do if [ "$1" = "-o" ]; then echo so > "$2"; fi; shift; done\n',
        )
        jdk = self.tmp / "prebuilt-jdk"
        (jdk / "include").mkdir(parents=True, exist_ok=True)
        (jdk / "include" / "jni.h").write_text("", encoding="utf-8")
        return subprocess.run(
            [str(script), "--host-only"],
            env=self._base_env(
                GHOSTTY_VT_CACHE_DIR=str(self.tmp / "prebuilt-cache"),
                GHOSTTY_VT_OUT_DIR=str(self.tmp / "prebuilt-out"),
                JAVA_HOME=str(jdk),
            ),
            capture_output=True,
            text=True,
            timeout=15,
        )

    def test_build_libghostty_vt_uses_verified_prebuilt_archive(self) -> None:
        arch = {"x86_64": "x86_64", "aarch64": "aarch64", "arm64": "aarch64"}.get(platform.machine())
        if arch is None:
            self.skipTest(f"unsupported host architecture: {platform.machine()}")
        target = self.tmp / "tree" / f"{arch}-linux-gnu-ReleaseFast"
        (target / "lib").mkdir(parents=True)
        (target / "include" / "ghostty").mkdir(parents=True)
        (target / "lib" / "libghostty-vt.a").write_bytes(b"archive")
        (target / "include" / "ghostty" / "vt.h").write_text("", encoding="utf-8")
        archive = self.tmp / "prebuilt.tar.gz"
        subprocess.run(["tar", "-C", str(self.tmp / "tree"), "-czf", str(archive), "."], check=True)
        sha = hashlib.sha256(archive.read_bytes()).hexdigest()

        mismatch = self._run_ghostty_host_build_with_archive(archive, "0" * 64)
        self.assertNotEqual(mismatch.returncode, 0)
        self.assertIn("SHA-256 mismatch", mismatch.stderr)
        self.assertFalse((self.tmp / "prebuilt-out" / "host" / "libghostty_vt_jni.so").exists())

        ok = self._run_ghostty_host_build_with_archive(archive, sha)
        self.assertEqual(ok.returncode, 0, ok.stderr)
        self.assertTrue((self.tmp / "prebuilt-out" / "host" / "libghostty_vt_jni.so").is_file())
        self.assertNotIn("ziglang.org", (self.tmp / "curl.log").read_text(encoding="utf-8"))

    def test_build_libghostty_vt_falls_back_to_source_when_prebuilt_is_unavailable(self) -> None:
        proc = self._run_ghostty_host_build_with_archive(None, "0" * 64)
        self.assertNotEqual(proc.returncode, 0)  # The fake curl also refuses the Zig download.
        self.assertIn("building from source", proc.stderr)
        self.assertIn("ziglang.org", (self.tmp / "curl.log").read_text(encoding="utf-8"))

    def test_build_libghostty_vt_filters_and_deduplicates_android_abis(self) -> None:
        cache_dir = self.tmp / "ghostty-abis-cache"
        out_dir = self.tmp / "ghostty-abis-out"
        ndk = _create_fake_ndk(self.tmp / "ndk-r29", "29.0.14206865")
        clang_dir = ndk / "toolchains" / "llvm" / "prebuilt" / "linux-x86_64" / "bin"
        clang_dir.mkdir(parents=True, exist_ok=True)
        cc_log = self.tmp / "clang-calls.log"
        for prefix in ("aarch64-linux-android", "x86_64-linux-android", "armv7a-linux-androideabi"):
            _write_executable(
                clang_dir / f"{prefix}24-clang",
                textwrap.dedent(
                    f"""\
                    #!/usr/bin/env bash
                    set -euo pipefail
                    printf '%s\\n' "$(basename "$0")" >> "{cc_log}"
                    out=""
                    while [ $# -gt 0 ]; do
                      if [ "$1" = "-o" ]; then out="$2"; shift 2; else shift; fi
                    done
                    printf 'fake-android-so' > "$out"
                    """
                ),
            )
        for zig_target in ("aarch64-linux-android", "x86_64-linux-android", "arm-linux-androideabi"):
            prefix = cache_dir / "built-1.1.0" / f"{zig_target}-ReleaseSmall"
            (prefix / "lib").mkdir(parents=True)
            (prefix / "include" / "ghostty").mkdir(parents=True)
            (prefix / "lib" / "libghostty-vt.a").write_bytes(b"fake-archive")
            (prefix / "include" / "ghostty" / "vt.h").write_text("// fake header\n", encoding="utf-8")

        proc = subprocess.run(
            [str(BUILD_GHOSTTY_VT), "--android-only"],
            env=self._base_env(
                GHOSTTY_VT_CACHE_DIR=str(cache_dir),
                GHOSTTY_VT_OUT_DIR=str(out_dir),
                GHOSTTY_VT_ANDROID_NDK_HOME=str(ndk),
                GHOSTTY_VT_ANDROID_ABIS="x86_64,x86_64,arm64-v8a",
            ),
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertTrue((out_dir / "jniLibs" / "x86_64" / "libghostty_vt_jni.so").is_file())
        self.assertTrue((out_dir / "jniLibs" / "arm64-v8a" / "libghostty_vt_jni.so").is_file())
        self.assertFalse((out_dir / "jniLibs" / "armeabi-v7a" / "libghostty_vt_jni.so").exists())
        calls = cc_log.read_text(encoding="utf-8").splitlines()
        self.assertEqual(calls, ["x86_64-linux-android24-clang", "aarch64-linux-android24-clang"])

    def test_build_libghostty_vt_rejects_invalid_android_abis(self) -> None:
        ndk = _create_fake_ndk(self.tmp / "ndk-invalid-abi", "29.0.14206865")
        for bad_spec in ("mips64", "x86_64,", ",x86_64", "x86_64,,arm64-v8a", "x86_64, arm64-v8a"):
            with self.subTest(abis=bad_spec):
                proc = subprocess.run(
                    [str(BUILD_GHOSTTY_VT), "--android-only"],
                    env=self._base_env(
                        GHOSTTY_VT_CACHE_DIR=str(self.tmp / "cache"),
                        GHOSTTY_VT_OUT_DIR=str(self.tmp / "out"),
                        GHOSTTY_VT_ANDROID_NDK_HOME=str(ndk),
                        GHOSTTY_VT_ANDROID_ABIS=bad_spec,
                    ),
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                self.assertEqual(proc.returncode, 2, msg=f"abis={bad_spec!r} stderr={proc.stderr}")
                self.assertIn("GHOSTTY_VT_ANDROID_ABIS", proc.stderr)

    def _run_cache_warming_watch(self, *, conclusion: str, attempt: str, retried: str, open_issue: str) -> List[str]:
        """Run the warm-caches-watch.yml script with a fake `gh` and return the commands it ran."""
        workflow = (REPO_ROOT / ".github" / "workflows" / "warm-caches-watch.yml").read_text(encoding="utf-8")
        script = textwrap.dedent(workflow.split("        run: |\n", 1)[1])
        log = self.tmp / "gh.log"
        log.write_text("", encoding="utf-8")
        _write_executable(self.fake_bin / "sleep", "#!/usr/bin/env bash\n")
        _write_executable(
            self.fake_bin / "gh",
            "#!/usr/bin/env bash\n"
            f'echo "$1 $2 $3" >> "{log}"\n'
            f'case "$1 $2" in "run view") echo "{retried}" ;; "issue list") echo "{open_issue}" ;; esac\n',
        )
        env = self._base_env(CONCLUSION=conclusion, ATTEMPT=attempt, RUN_ID="7", RUN_URL="url", TITLE="t")
        subprocess.run(["bash", "-c", script], env=env, check=True, capture_output=True, text=True, timeout=15)
        return [line for line in log.read_text(encoding="utf-8").splitlines() if not line.startswith("issue list")]

    def test_cache_warming_watch_retries_then_reports(self) -> None:
        retry = ["run rerun 7", "run watch -i", "run view 7"]
        create, close = "issue create --title", "issue close 12"
        for conclusion, attempt, retried, open_issue, expected in (
            ("success", "1", "", "", []),
            ("success", "1", "", "12", [close]),
            ("failure", "1", "success", "", retry),
            ("failure", "1", "failure", "", [*retry, create]),
            ("failure", "1", "failure", "12", retry),
            ("failure", "2", "", "", [create]),
            ("cancelled", "1", "", "12", []),
        ):
            with self.subTest(conclusion=conclusion, attempt=attempt, retried=retried, open_issue=open_issue):
                ran = self._run_cache_warming_watch(
                    conclusion=conclusion, attempt=attempt, retried=retried, open_issue=open_issue
                )
                self.assertEqual(ran, expected)


if __name__ == "__main__":
    unittest.main()
