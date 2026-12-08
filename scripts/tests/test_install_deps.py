"""Behavioral security and functionality tests for install_deps.sh."""

from __future__ import annotations

import hashlib
import os
import re
import shutil
import stat
import subprocess
import tempfile
import textwrap
import unittest
import zipfile
from pathlib import Path
from typing import Dict

REPO_ROOT = Path(__file__).resolve().parents[2]
INSTALL_DEPS_SH = REPO_ROOT / "install_deps.sh"


def _write_executable(path: Path, content: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(content, encoding="utf-8")
    path.chmod(path.stat().st_mode | stat.S_IXUSR | stat.S_IXGRP | stat.S_IXOTH)


def _extract_const(script_text: str, name: str) -> str:
    match = re.search(rf'^{re.escape(name)}=(?:"([^"]+)"|([^\s#]+))$', script_text, re.MULTILINE)
    if not match:
        raise AssertionError(f"Missing constant {name} in install_deps.sh")
    return match.group(1) or match.group(2)


class InstallDepsTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-install-deps-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.script_text = INSTALL_DEPS_SH.read_text(encoding="utf-8")
        self.gradle_version = _extract_const(self.script_text, "GRADLE_VERSION")
        self.android_platform = _extract_const(self.script_text, "ANDROID_PLATFORM")
        self.android_build_tools = _extract_const(self.script_text, "ANDROID_BUILD_TOOLS")
        self.android_ndk = _extract_const(self.script_text, "ANDROID_NDK")
        self.rust_fuzz_nightly = _extract_const(self.script_text, "RUST_FUZZ_NIGHTLY")
        self.cargo_fuzz_version = _extract_const(self.script_text, "CARGO_FUZZ_VERSION")

    def tearDown(self) -> None:
        for path in self.tmp.rglob("*"):
            try:
                if path.is_dir() and not path.is_symlink():
                    path.chmod(0o755)
            except OSError:
                pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _seed_sdk_components(self, sdk_root: Path) -> None:
        for pkg in (self.android_platform, self.android_build_tools, self.android_ndk):
            (sdk_root / Path(*pkg.split(";"))).mkdir(parents=True, exist_ok=True)
        (sdk_root / "platform-tools").mkdir(parents=True, exist_ok=True)

    def _seed_fake_rust_tools(
        self,
        cargo_bin: Path,
        *,
        require_as_user: bool = False,
        root_exec_log: Path | None = None,
        as_user_log: Path | None = None,
    ) -> None:
        guard = ""
        if require_as_user and root_exec_log is not None:
            guard = textwrap.dedent(
                f"""\
                if [ "${{SIM_AS_USER:-0}}" != "1" ]; then
                  printf 'ROOT_EXEC:%s\\n' "$0" >> "{root_exec_log}"
                  exit 99
                fi
                """
            )
        log_line = f'printf "%s %s\\n" "$(basename "$0")" "$*" >> "{as_user_log}"\n' if as_user_log else ""

        _write_executable(
            cargo_bin / "rustup",
            "#!/usr/bin/env bash\nset -euo pipefail\n"
            + guard
            + log_line
            + textwrap.dedent(
                f"""\
                case "${{1:-}}" in
                  target)
                    if [ "${{2:-}}" = "list" ]; then
                      printf 'x86_64-unknown-linux-musl\\naarch64-unknown-linux-musl\\n'
                    fi
                    ;;
                  toolchain)
                    if [ "${{2:-}}" = "list" ]; then
                      printf '{self.rust_fuzz_nightly}-x86_64-unknown-linux-gnu\\n'
                    fi
                    ;;
                esac
                """
            ),
        )
        _write_executable(
            cargo_bin / "cargo",
            "#!/usr/bin/env bash\nset -euo pipefail\n" + guard + log_line + 'echo "cargo 1.100.0"\n',
        )
        _write_executable(
            cargo_bin / "rustc",
            "#!/usr/bin/env bash\nset -euo pipefail\n" + guard + log_line + 'echo "rustc 1.100.0"\n',
        )
        _write_executable(
            cargo_bin / "cargo-fuzz",
            "#!/usr/bin/env bash\nset -euo pipefail\n"
            + guard
            + log_line
            + f'echo "cargo-fuzz {self.cargo_fuzz_version}"\n',
        )

    def _populate_real_core_tools(self, bin_dir: Path, *, exclude: set[str] | None = None) -> None:
        skip = exclude or set()
        tools = (
            "awk",
            "basename",
            "bash",
            "cat",
            "chmod",
            "cut",
            "dirname",
            "env",
            "grep",
            "head",
            "id",
            "ln",
            "mkdir",
            "mktemp",
            "mv",
            "python3",
            "readlink",
            "rm",
            "sed",
            "sha256sum",
            "stat",
            "tar",
            "test",
            "tr",
            "uname",
            "unzip",
            "yes",
        )
        for tool in tools:
            if tool in skip:
                continue
            real = shutil.which(tool)
            if real is not None:
                dest = bin_dir / tool
                if not dest.exists():
                    dest.symlink_to(real)

    def _build_install_sandbox(self) -> Dict[str, Path]:
        sys_bin = self.tmp / "sys_bin"
        local_bin = self.tmp / "local_bin"
        gradle_root = self.tmp / "opt_gradle"
        legacy_sdk = self.tmp / "opt_android_sdk"
        profile_d = self.tmp / "etc_profile_d"
        profile_snippet = profile_d / "agentsterm-dev.sh"
        alice_home = self.tmp / "home_alice"
        root_home = self.tmp / "home_root"
        logs_dir = self.tmp / "logs"

        for d in (sys_bin, local_bin, gradle_root, profile_d, alice_home, root_home, logs_dir):
            d.mkdir(parents=True, exist_ok=True)

        self._populate_real_core_tools(sys_bin, exclude={"id", "uname"})

        # Non-x86/no-KVM uname so emulator install is skipped cleanly in sandbox tests.
        _write_executable(sys_bin / "uname", "#!/usr/bin/env bash\necho aarch64\n")

        for tool in ("git", "curl", "cc", "gh"):
            _write_executable(sys_bin / tool, "#!/usr/bin/env bash\nexit 0\n")

        _write_executable(sys_bin / "javac", "#!/usr/bin/env bash\necho 'javac 21.0.5'\n")

        gradle_bin = gradle_root / f"gradle-{self.gradle_version}" / "bin" / "gradle"
        _write_executable(gradle_bin, f"#!/usr/bin/env bash\necho 'Gradle {self.gradle_version}'\n")
        (local_bin / "gradle").symlink_to(gradle_bin)

        apt_log = logs_dir / "apt.log"
        _write_executable(
            sys_bin / "apt-get",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{apt_log}"
                """
            ),
        )

        usermod_log = logs_dir / "usermod.log"
        _write_executable(
            sys_bin / "usermod",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                printf '%s\\n' "$*" >> "{usermod_log}"
                """
            ),
        )

        _write_executable(
            sys_bin / "id",
            textwrap.dedent(
                """\
                #!/usr/bin/env bash
                case "${1:-}" in
                  -u) printf '%s\\n' "${SIM_EUID:-0}" ;;
                  -un) printf '%s\\n' "${SIM_USER:-root}" ;;
                  -nG) printf '%s\\n' "${SIM_GROUPS:-alice}" ;;
                  *) exit 1 ;;
                esac
                """
            ),
        )

        _write_executable(
            sys_bin / "getent",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                if [ "${{1:-}}" = "passwd" ]; then
                  case "${{2:-}}" in
                    alice) printf 'alice:x:1000:1000::%s:/bin/bash\\n' "{alice_home}"; exit 0 ;;
                    root) printf 'root:x:0:0::%s:/bin/bash\\n' "{root_home}"; exit 0 ;;
                  esac
                elif [ "${{1:-}}" = "group" ] && [ "${{2:-}}" = "docker" ]; then
                  printf 'docker:x:999:\\n'
                  exit 0
                fi
                exit 2
                """
            ),
        )

        sudo_log = logs_dir / "sudo.log"
        _write_executable(
            sys_bin / "sudo",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                target=""
                while [ $# -gt 0 ]; do
                  case "$1" in
                    -H) shift ;;
                    -u) target="$2"; shift 2 ;;
                    --) shift; break ;;
                    *) break ;;
                  esac
                done
                printf '%s:%s\\n' "$target" "$*" >> "{sudo_log}"
                exec env SIM_EUID=1000 SIM_USER="$target" SIM_AS_USER=1 HOME="{alice_home}" "$@"
                """
            ),
        )

        system_path = f"{local_bin}:{sys_bin}"
        patched = self.script_text
        replacements = {
            'SYSTEM_PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"': (
                f'SYSTEM_PATH="{system_path}"'
            ),
            "LOCAL_BIN_DIR=/usr/local/bin": f"LOCAL_BIN_DIR={local_bin}",
            "GRADLE_ROOT=/opt/gradle": f"GRADLE_ROOT={gradle_root}",
            "LEGACY_ANDROID_HOME=/opt/android-sdk": f"LEGACY_ANDROID_HOME={legacy_sdk}",
            "LEGACY_PROFILE_SNIPPET=/etc/profile.d/agentsterm-dev.sh": f"LEGACY_PROFILE_SNIPPET={profile_snippet}",
            "$(/usr/bin/id -u 2>/dev/null || id -u || true)": "$(id -u || true)",
        }
        for old, new in replacements.items():
            self.assertIn(old, patched, f"Expected pattern not found in install_deps.sh: {old}")
            patched = patched.replace(old, new, 1)

        sandbox_script = self.tmp / "install_deps.sh"
        _write_executable(sandbox_script, patched)

        return {
            "script": sandbox_script,
            "sys_bin": sys_bin,
            "local_bin": local_bin,
            "gradle_root": gradle_root,
            "legacy_sdk": legacy_sdk,
            "profile_snippet": profile_snippet,
            "alice_home": alice_home,
            "root_home": root_home,
            "apt_log": apt_log,
            "usermod_log": usermod_log,
            "sudo_log": sudo_log,
            "logs_dir": logs_dir,
        }

    def test_cli_rejects_invalid_and_conflicting_flags(self) -> None:
        for args in (
            ["--unknown"],
            ["--check", "--with-docker"],
            ["--with-docker", "--check"],
            ["--check", "--check"],
        ):
            proc = subprocess.run(
                [str(INSTALL_DEPS_SH), *args],
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(proc.returncode, 2, msg=f"args={args} stderr={proc.stderr}")
            self.assertIn("--with-docker", proc.stderr)
            self.assertIn("--check", proc.stderr)

    def test_install_requires_root(self) -> None:
        if os.geteuid() == 0:
            self.skipTest("already running as root")
        for args in ([], ["--with-docker"]):
            proc = subprocess.run(
                [str(INSTALL_DEPS_SH), *args],
                capture_output=True,
                text=True,
                timeout=10,
            )
            self.assertEqual(proc.returncode, 1, msg=f"args={args} stderr={proc.stderr}")
            self.assertIn("Installing needs root", proc.stderr)

    def test_check_reads_user_env_file_and_reports_cargo_path_and_docker_opt_in(self) -> None:
        fake_home = self.tmp / "check_home"
        fake_bin = self.tmp / "check_bin"
        custom_sdk = fake_home / "custom-sdk"
        cargo_bin = fake_home / ".cargo" / "bin"
        fake_home.mkdir()
        fake_bin.mkdir()
        cargo_bin.mkdir(parents=True)

        self._populate_real_core_tools(fake_bin, exclude={"uname"})
        _write_executable(fake_bin / "uname", "#!/usr/bin/env bash\necho aarch64\n")
        for tool in ("git", "curl", "cc", "gh"):
            _write_executable(fake_bin / tool, "#!/usr/bin/env bash\nexit 0\n")
        _write_executable(fake_bin / "javac", "#!/usr/bin/env bash\necho 'javac 21.0.5'\n")
        _write_executable(fake_bin / "gradle", f"#!/usr/bin/env bash\necho 'Gradle {self.gradle_version}'\n")
        _write_executable(
            fake_bin / "getent",
            f"#!/usr/bin/env bash\nprintf 'user:x:1000:1000::%s:/bin/bash\\n' '{fake_home}'\n",
        )

        self._seed_sdk_components(custom_sdk)
        self._seed_fake_rust_tools(cargo_bin)

        env_file = fake_home / ".config" / "agentsterm" / "dev-env.sh"
        env_file.parent.mkdir(parents=True)
        env_file.write_text(f"export ANDROID_HOME='{custom_sdk}'\n", encoding="utf-8")

        env = {
            "HOME": str(fake_home),
            "PATH": str(fake_bin),
        }
        proc = subprocess.run(
            [str(INSTALL_DEPS_SH), "--check"],
            env=env,
            capture_output=True,
            text=True,
            timeout=15,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertIn("All required dependencies are installed.", proc.stdout)
        self.assertIn(f"Rust tools are in {cargo_bin}, which is not on PATH in this shell", proc.stdout)
        self.assertIn(f"export ANDROID_HOME={custom_sdk}", proc.stdout)
        self.assertIn("--with-docker", proc.stdout)

    def test_rerun_never_executes_user_writable_binaries_as_root(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        sdk_home = alice_home / "Android" / "Sdk"
        sdk_bin = sdk_home / "cmdline-tools" / "latest" / "bin"
        root_exec_log = sb["logs_dir"] / "root_exec.log"
        as_user_log = sb["logs_dir"] / "as_user.log"

        self._seed_fake_rust_tools(
            cargo_bin,
            require_as_user=True,
            root_exec_log=root_exec_log,
            as_user_log=as_user_log,
        )

        # Plant trojanized binaries in an untrusted caller PATH directory AND in
        # ~/.cargo/bin to verify root's PATH sanitization blocks hijacking even
        # when caller PATH starts there (for example under `sudo -E`).
        untrusted_bin = self.tmp / "untrusted_bin"
        untrusted_bin.mkdir()
        for hijacked in ("apt-get", "curl", "javac", "gradle", "usermod", "id", "getent"):
            real_dir = sb["local_bin"] if hijacked == "gradle" else sb["sys_bin"]
            _write_executable(
                untrusted_bin / hijacked,
                f"#!/usr/bin/env bash\nprintf 'ROOT_EXEC:untrusted:%s\\n' \"$0\" >> '{root_exec_log}'\nexit 99\n",
            )
            _write_executable(
                cargo_bin / hijacked,
                textwrap.dedent(
                    f"""\
                    #!/usr/bin/env bash
                    if [ "${{SIM_AS_USER:-0}}" != "1" ]; then
                      printf 'ROOT_EXEC:cargo_bin:%s\\n' "$0" >> "{root_exec_log}"
                      exit 99
                    fi
                    exec "{real_dir}/{hijacked}" "$@"
                    """
                ),
            )

        # Existing sdkmanager inside user-writable SDK, but platform/build-tools/ndk
        # are missing so install_deps.sh must execute sdkmanager on re-run.
        _write_executable(
            sdk_bin / "sdkmanager",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                if [ "${{SIM_AS_USER:-0}}" != "1" ]; then
                  printf 'ROOT_EXEC:%s\\n' "$0" >> "{root_exec_log}"
                  exit 99
                fi
                printf 'sdkmanager %s\\n' "$*" >> "{as_user_log}"
                for arg in "$@"; do
                  case "$arg" in
                    --sdk_root=*|--licenses) ;;
                    *) mkdir -p "{sdk_home}/${{arg//;//}}" ;;
                  esac
                done
                """
            ),
        )

        env = {
            "HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "PATH": f"{untrusted_bin}:{cargo_bin}:{sb['sys_bin']}",
        }
        proc = subprocess.run(
            [str(sb["script"])],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertFalse(
            root_exec_log.exists(),
            msg=f"User-writable binary executed as root: {root_exec_log.read_text() if root_exec_log.exists() else ''}",
        )
        user_calls = as_user_log.read_text(encoding="utf-8")
        self.assertIn("sdkmanager --sdk_root=", user_calls)
        self.assertIn("--licenses", user_calls)
        self.assertIn(self.android_platform, user_calls)
        self.assertIn("rustup toolchain install", user_calls)

    def test_no_global_path_or_usr_local_bin_user_links_and_cleans_up_legacy(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        legacy_sdk = sb["legacy_sdk"]
        local_bin = sb["local_bin"]
        profile_snippet = sb["profile_snippet"]

        self._seed_fake_rust_tools(cargo_bin, require_as_user=True, root_exec_log=sb["logs_dir"] / "root_exec.log")
        self._seed_sdk_components(legacy_sdk)
        _write_executable(
            legacy_sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager",
            "#!/usr/bin/env bash\nexit 0\n",
        )

        # Pre-seed legacy /usr/local/bin symlinks pointing into ~/.cargo/bin, plus an
        # unrelated admin symlink that must not be touched.
        legacy_rust_tools = (
            "cargo",
            "rustc",
            "rustup",
            "rustfmt",
            "cargo-fmt",
            "cargo-clippy",
            "clippy-driver",
            "cargo-fuzz",
        )
        for tool in legacy_rust_tools:
            (local_bin / tool).symlink_to(cargo_bin / tool)
        (local_bin / "custom-admin-tool").symlink_to("/opt/custom/bin/custom-admin-tool")

        # Pre-seed legacy /etc/profile.d/agentsterm-dev.sh pointing to legacy_sdk.
        profile_snippet.write_text(
            f'# Written by install_deps.sh in the agents-term repository.\nexport ANDROID_HOME="{legacy_sdk}"\n',
            encoding="utf-8",
        )
        (alice_home / ".bashrc").write_text("# existing bashrc\n", encoding="utf-8")

        env = {
            "HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "PATH": str(sb["sys_bin"]),
        }
        # Run twice to verify legacy cleanup and idempotent shell profile wiring.
        for run_idx in (1, 2):
            proc = subprocess.run(
                [str(sb["script"])],
                env=env,
                capture_output=True,
                text=True,
                timeout=20,
            )
            self.assertEqual(proc.returncode, 0, msg=f"run={run_idx}\nstdout={proc.stdout}\nstderr={proc.stderr}")

        for tool in legacy_rust_tools:
            self.assertFalse((local_bin / tool).exists(), f"Legacy symlink {tool} should have been removed")
            self.assertFalse((local_bin / tool).is_symlink(), f"Legacy symlink {tool} should have been removed")

        # Unrelated admin symlink and root-owned gradle symlink stay intact.
        self.assertEqual(os.readlink(local_bin / "custom-admin-tool"), "/opt/custom/bin/custom-admin-tool")
        self.assertTrue(os.readlink(local_bin / "gradle").startswith(str(sb["gradle_root"])))

        # Legacy global /etc/profile.d snippet removed and not recreated.
        self.assertFalse(profile_snippet.exists())

        # User-scoped env file created with migrated SDK path and sourced once per rc file.
        user_env_file = alice_home / ".config" / "agentsterm" / "dev-env.sh"
        self.assertTrue(user_env_file.is_file())
        env_text = user_env_file.read_text(encoding="utf-8")
        self.assertIn(f"export ANDROID_HOME='{legacy_sdk}'", env_text)

        source_snippet = '. "$HOME/.config/agentsterm/dev-env.sh"'
        for rc_name in (".profile", ".bashrc"):
            rc_text = (alice_home / rc_name).read_text(encoding="utf-8")
            self.assertEqual(rc_text.count(source_snippet), 1, msg=f"{rc_name}:\n{rc_text}")

        # Verify sourcing dev-env.sh twice in POSIX sh sets ANDROID_HOME and avoids PATH duplicates.
        sh_probe = subprocess.run(
            [
                "sh",
                "-eu",
                "-c",
                '. "$1"; . "$1"; printf "%s\\n%s\\n" "$ANDROID_HOME" "$PATH"',
                "_",
                str(user_env_file),
            ],
            env={"HOME": str(alice_home), "PATH": "/usr/bin:/bin"},
            capture_output=True,
            text=True,
            timeout=10,
        )
        self.assertEqual(sh_probe.returncode, 0, msg=sh_probe.stderr)
        out_lines = sh_probe.stdout.splitlines()
        self.assertEqual(out_lines[0], str(legacy_sdk))
        path_parts = out_lines[1].split(":")
        self.assertEqual(path_parts.count(str(cargo_bin)), 1)
        self.assertEqual(path_parts.count(f"{legacy_sdk}/platform-tools"), 1)
        self.assertEqual(path_parts.count(f"{legacy_sdk}/emulator"), 1)

    def test_docker_group_requires_explicit_with_docker_flag(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        sdk_home = alice_home / "Android" / "Sdk"

        self._seed_fake_rust_tools(cargo_bin, require_as_user=True, root_exec_log=sb["logs_dir"] / "root_exec.log")
        self._seed_sdk_components(sdk_home)
        _write_executable(
            sdk_home / "cmdline-tools" / "latest" / "bin" / "sdkmanager",
            "#!/usr/bin/env bash\nexit 0\n",
        )

        env = {
            "HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "PATH": str(sb["sys_bin"]),
        }

        # Default install without --with-docker must not install docker.io or call usermod -aG docker.
        proc_default = subprocess.run(
            [str(sb["script"])],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc_default.returncode, 0, msg=f"stdout={proc_default.stdout}\nstderr={proc_default.stderr}")
        self.assertNotIn("docker.io", sb["apt_log"].read_text(encoding="utf-8"))
        self.assertFalse(sb["usermod_log"].exists())

        # Explicit --with-docker installs docker.io and adds target_user to the docker group.
        sb["apt_log"].unlink()
        proc_docker = subprocess.run(
            [str(sb["script"]), "--with-docker"],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc_docker.returncode, 0, msg=f"stdout={proc_docker.stdout}\nstderr={proc_docker.stderr}")
        self.assertIn("docker.io", sb["apt_log"].read_text(encoding="utf-8"))
        self.assertEqual(sb["usermod_log"].read_text(encoding="utf-8").strip(), "-aG docker alice")

    def test_refuses_non_writable_android_home_without_running_root_sdkmanager(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        root_exec_log = sb["logs_dir"] / "root_exec.log"

        self._seed_fake_rust_tools(cargo_bin, require_as_user=True, root_exec_log=root_exec_log)

        readonly_sdk = self.tmp / "readonly_sdk"
        _write_executable(
            readonly_sdk / "cmdline-tools" / "latest" / "bin" / "sdkmanager",
            f"#!/usr/bin/env bash\nprintf 'ROOT_EXEC:%s\\n' \"$0\" >> '{root_exec_log}'\nexit 99\n",
        )
        readonly_sdk.chmod(0o555)

        env = {
            "HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "ANDROID_HOME": str(readonly_sdk),
            "PATH": str(sb["sys_bin"]),
        }
        proc = subprocess.run(
            [str(sb["script"])],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc.returncode, 1, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertIn("not writable", proc.stderr)
        self.assertIn("Refusing", proc.stderr)
        self.assertFalse(root_exec_log.exists())

    def test_sudo_check_drops_privileges_before_running_user_tools(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        sdk_home = alice_home / "Android" / "Sdk"
        root_exec_log = sb["logs_dir"] / "root_exec.log"

        self._seed_fake_rust_tools(cargo_bin, require_as_user=True, root_exec_log=root_exec_log)
        self._seed_sdk_components(sdk_home)

        env = {
            "HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "PATH": f"{cargo_bin}:{sb['sys_bin']}",
        }
        proc = subprocess.run(
            [str(sb["script"]), "--check"],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertIn("All required dependencies are installed.", proc.stdout)
        self.assertFalse(root_exec_log.exists())
        self.assertIn("alice:env bash", sb["sudo_log"].read_text(encoding="utf-8"))

    def test_fresh_sdk_download_disables_curlrc_and_unpacks_and_runs_sdkmanager_as_user(self) -> None:
        sb = self._build_install_sandbox()
        alice_home = sb["alice_home"]
        cargo_bin = alice_home / ".cargo" / "bin"
        sdk_home = alice_home / "Android" / "Sdk"
        root_exec_log = sb["logs_dir"] / "root_exec.log"
        as_user_log = sb["logs_dir"] / "as_user.log"
        curl_log = sb["logs_dir"] / "curl.log"

        self._seed_fake_rust_tools(cargo_bin, require_as_user=True, root_exec_log=root_exec_log)

        # Build a fake commandlinetools zip whose sdkmanager enforces SIM_AS_USER=1.
        zip_path = self.tmp / "fake-cmdline-tools.zip"
        sdkmanager_src = textwrap.dedent(
            f"""\
            #!/usr/bin/env bash
            set -euo pipefail
            if [ "${{SIM_AS_USER:-0}}" != "1" ]; then
              printf 'ROOT_EXEC:%s\\n' "$0" >> "{root_exec_log}"
              exit 99
            fi
            printf 'sdkmanager %s\\n' "$*" >> "{as_user_log}"
            for arg in "$@"; do
              case "$arg" in
                --sdk_root=*|--licenses) ;;
                *) mkdir -p "{sdk_home}/${{arg//;//}}" ;;
              esac
            done
            """
        )
        sdkmanager_src_file = self.tmp / "sdkmanager.src"
        _write_executable(sdkmanager_src_file, sdkmanager_src)
        with zipfile.ZipFile(zip_path, "w") as zf:
            zf.write(sdkmanager_src_file, arcname="cmdline-tools/bin/sdkmanager")
        zip_sha = hashlib.sha256(zip_path.read_bytes()).hexdigest()

        # Patch the sandbox script's expected SHA-256 to match our fake zip.
        orig_sha = _extract_const(self.script_text, "ANDROID_CMDLINE_TOOLS_SHA256")
        sb["script"].write_text(
            sb["script"].read_text(encoding="utf-8").replace(orig_sha, zip_sha, 1),
            encoding="utf-8",
        )

        # Fake curl logs arguments and writes the fake zip to the -o target.
        _write_executable(
            sb["sys_bin"] / "curl",
            textwrap.dedent(
                f"""\
                #!/usr/bin/env bash
                set -euo pipefail
                printf '%s\\n' "$*" >> "{curl_log}"
                out=""
                while [ $# -gt 0 ]; do
                  if [ "$1" = "-o" ]; then out="$2"; shift 2; else shift; fi
                done
                cp "{zip_path}" "$out"
                """
            ),
        )
        # Ensure cp is available in sys_bin for fake curl.
        real_cp = shutil.which("cp")
        assert real_cp is not None
        (sb["sys_bin"] / "cp").symlink_to(real_cp)

        env = {
            "HOME": str(alice_home),
            "CURL_HOME": str(alice_home),
            "SUDO_USER": "alice",
            "SIM_EUID": "0",
            "SIM_USER": "root",
            "SIM_AS_USER": "0",
            "PATH": str(sb["sys_bin"]),
        }
        proc = subprocess.run(
            [str(sb["script"])],
            env=env,
            capture_output=True,
            text=True,
            timeout=20,
        )
        self.assertEqual(proc.returncode, 0, msg=f"stdout={proc.stdout}\nstderr={proc.stderr}")
        self.assertFalse(root_exec_log.exists())
        curl_args = curl_log.read_text(encoding="utf-8").strip()
        self.assertTrue(curl_args.startswith("-q "), f"curl must pass -q first to disable .curlrc: {curl_args}")
        self.assertTrue((sdk_home / "cmdline-tools" / "latest" / "bin" / "sdkmanager").is_file())
        self.assertIn(self.android_ndk, as_user_log.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
