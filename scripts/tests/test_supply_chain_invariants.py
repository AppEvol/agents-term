"""Supply-chain security invariant tests for CI workflows, actions, and tool installers."""

from __future__ import annotations

import re
import unittest
from pathlib import Path
from typing import Dict, List

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
ACTIONS_DIR = REPO_ROOT / ".github" / "actions"
GRADLE_WRAPPER_PROPS = REPO_ROOT / "gradle" / "wrapper" / "gradle-wrapper.properties"
INSTALL_DEPS_SH = REPO_ROOT / "install_deps.sh"
STATIC_CHECKS_SH = REPO_ROOT / "scripts" / "static-checks.sh"

SHA40_RE = re.compile(r"^[0-9a-f]{40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
USES_RE = re.compile(r"^\s*-?\s*uses:\s*([^\s#]+)(?:\s*(#.*))?$")

# Workflows that intentionally persist git credentials for `git push` operations.
CREDENTIALED_CHECKOUT_WORKFLOWS = {"cleanup-merged-branches.yml"}


def _top_level_permissions(text: str) -> Dict[str, str]:
    """Parse top-level `permissions:` mapping from a GitHub Actions workflow YAML."""
    perms: Dict[str, str] = {}
    in_perms = False
    for line in text.splitlines():
        if not in_perms:
            if line == "permissions:":
                in_perms = True
            elif line.startswith("permissions:"):
                val = line.split(":", 1)[1].strip()
                perms["*"] = val
                break
            continue
        if not line.strip() or line.lstrip().startswith("#"):
            continue
        if not line.startswith("  "):
            break
        key, _, val = line.strip().partition(":")
        perms[key.strip()] = val.strip()
    return perms


def _iter_yaml_steps_with_uses(path: Path) -> List[tuple[int, str, str, List[str]]]:
    """Return (line_no, uses_target, comment, following_step_lines) for every `uses:` step."""
    lines = path.read_text(encoding="utf-8").splitlines()
    results: List[tuple[int, str, str, List[str]]] = []
    for idx, line in enumerate(lines):
        m = USES_RE.match(line)
        if not m:
            continue
        uses_target = m.group(1)
        comment = (m.group(2) or "").strip()
        indent = len(line) - len(line.lstrip())
        block: List[str] = []
        for next_line in lines[idx + 1 :]:
            stripped = next_line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            next_indent = len(next_line) - len(next_line.lstrip())
            if next_indent < indent or (next_indent == indent and stripped.startswith("- ")):
                break
            if stripped.startswith(("- name:", "- uses:", "- run:")):
                break
            block.append(next_line)
        results.append((idx + 1, uses_target, comment, block))
    return results


class SupplyChainInvariantsTest(unittest.TestCase):
    def test_all_workflows_default_to_read_only_top_level_permissions(self) -> None:
        workflow_files = sorted(WORKFLOWS_DIR.glob("*.yml"))
        self.assertTrue(workflow_files, "Expected at least one workflow under .github/workflows/")
        for wf in workflow_files:
            perms = _top_level_permissions(wf.read_text(encoding="utf-8"))
            self.assertEqual(
                perms,
                {"contents": "read"},
                f"{wf.name} must declare least-privilege top-level `permissions: contents: read` (got {perms!r})",
            )

    def test_all_third_party_actions_pinned_to_full_commit_sha_with_version_comment(self) -> None:
        yaml_files = sorted(WORKFLOWS_DIR.glob("*.yml")) + sorted(ACTIONS_DIR.glob("*/action.yml"))
        self.assertTrue(yaml_files)
        for path in yaml_files:
            for line_no, target, comment, _block in _iter_yaml_steps_with_uses(path):
                if target.startswith("./"):
                    continue
                self.assertIn("@", target, f"{path}:{line_no} missing @ref in uses: {target}")
                _action, ref = target.rsplit("@", 1)
                self.assertRegex(
                    ref,
                    SHA40_RE,
                    f"{path}:{line_no} must pin {target} to a 40-char commit SHA, not {ref!r}",
                )
                self.assertRegex(
                    comment,
                    r"^#\s*v\d+\.\d+\.\d+",
                    f"{path}:{line_no} pinned action {target} must include a `# vX.Y.Z` comment",
                )

    def test_non_pushing_checkouts_disable_persist_credentials(self) -> None:
        for wf in sorted(WORKFLOWS_DIR.glob("*.yml")):
            if wf.name in CREDENTIALED_CHECKOUT_WORKFLOWS:
                continue
            for line_no, target, _comment, block in _iter_yaml_steps_with_uses(wf):
                if not target.startswith("actions/checkout@"):
                    continue
                block_text = "\n".join(block)
                self.assertIn(
                    "persist-credentials: false",
                    block_text,
                    f"{wf.name}:{line_no} actions/checkout must set `persist-credentials: false`",
                )

    def test_release_caches_do_not_use_broad_restore_keys(self) -> None:
        yaml_files = sorted(WORKFLOWS_DIR.glob("*.yml")) + sorted(ACTIONS_DIR.glob("*/action.yml"))
        self.assertTrue(yaml_files)

        # 1. Cargo cache used by rust-daemon-build-and-test must not have prefix restore-keys.
        cache_cargo = (ACTIONS_DIR / "cache-cargo" / "action.yml").read_text(encoding="utf-8")
        self.assertNotIn("restore-keys:", cache_cargo)

        # 2. Release-critical caches (libghostty-vt and non-fuzz daemon/target) across all
        #    workflows and composite actions must not use broad prefix restore-keys.
        for path in yaml_files:
            for line_no, target, _comment, block in _iter_yaml_steps_with_uses(path):
                if not target.startswith(("actions/cache@", "actions/cache/restore@")):
                    continue
                block_text = "\n".join(block)
                if "agentsterm-ghostty-vt" in block_text or "ghostty-vt-" in block_text:
                    self.assertNotIn(
                        "restore-keys:",
                        block_text,
                        f"{path}:{line_no} libghostty-vt cache must not use broad restore-keys",
                    )
                if "daemon/target" in block_text:
                    self.assertNotIn(
                        "restore-keys:",
                        block_text,
                        f"{path}:{line_no} daemon/target cargo cache must not use broad restore-keys",
                    )

    def test_only_warm_caches_writes_shared_caches(self) -> None:
        # The rolling Baseline Profile is handed from benchmark/release runs to later
        # builds, and rust-mutants owns a binary that no other workflow uses.
        other_writers = {
            ("_android-benchmarks.yml", "baseline-profile-v1-"),
            ("_release.yml", "baseline-profile-v1-"),
            ("rust-mutants.yml", "cargo-mutants-"),
        }
        writers = set()
        for path in sorted(WORKFLOWS_DIR.glob("*.yml")) + sorted(ACTIONS_DIR.glob("*/action.yml")):
            if path.name == "_warm-caches.yml":
                continue
            self.assertNotRegex(
                path.read_text(encoding="utf-8"), r"cache-write: '?true", f"{path} must not write caches"
            )
            for line_no, target, _comment, block in _iter_yaml_steps_with_uses(path):
                block_text = "\n".join(block)
                if target.startswith(("actions/cache@", "actions/cache/save@")):
                    m = re.search(r"key: ([a-z0-9-]+-)", block_text)
                    self.assertIsNotNone(m, f"{path}:{line_no} cache key must start with a literal prefix")
                    assert m is not None
                    writers.add((path.name, m.group(1)))
                elif target.startswith("Swatinem/rust-cache@"):
                    self.assertIn("save-if: ${{ inputs.cache-write == 'true' }}", block_text, f"{path}:{line_no}")
                elif target.startswith("gradle/actions/setup-gradle@"):
                    self.assertIn(
                        "cache-read-only: ${{ inputs.cache-write != 'true' }}", block_text, f"{path}:{line_no}"
                    )
        self.assertEqual(writers, other_writers)

    def test_warmed_caches_match_a_reader(self) -> None:
        # A cache is found only if both key and path match, so drift between the
        # writer and its readers would silently turn every restore into a miss.
        def cache_id(block: List[str]) -> tuple[str, str]:
            text = "\n".join(block)
            path_m = re.search(r"path: (?:\|\n)?(.*?)\n\s*key: (.*)", text, re.DOTALL)
            assert path_m is not None, text
            return " ".join(path_m.group(1).split()), path_m.group(2).strip()

        readers = {
            cache_id(block)
            for path in sorted(WORKFLOWS_DIR.glob("*.yml")) + sorted(ACTIONS_DIR.glob("*/action.yml"))
            if path.name != "_warm-caches.yml"
            for _line_no, target, _comment, block in _iter_yaml_steps_with_uses(path)
            if target.startswith("actions/cache/restore@")
        }
        reader_paths = {path for path, _key in readers}
        written = [
            cache_id(block)
            for _line_no, target, _comment, block in _iter_yaml_steps_with_uses(WORKFLOWS_DIR / "_warm-caches.yml")
            if target.startswith(("actions/cache@", "actions/cache/save@"))
        ]
        self.assertTrue(written)
        for path, key in written:
            if key.startswith("${{ steps."):  # Key comes from the composite action that restores it.
                self.assertIn(path, reader_paths)
            else:
                self.assertIn((path, key), readers)

    def test_setup_gradle_restores_before_gradle_module_cache(self) -> None:
        # setup-gradle skips its restore when ~/.gradle/caches already exists.
        setup_android = (ACTIONS_DIR / "setup-android" / "action.yml").read_text(encoding="utf-8")
        self.assertGreater(
            setup_android.index("path: ~/.gradle/caches/modules-2/files-2.1"),
            setup_android.index("gradle/actions/setup-gradle@"),
        )

    def test_allure_ci_cache_key_hashes_package_lock(self) -> None:
        workflow_texts = "\n".join(wf.read_text(encoding="utf-8") for wf in sorted(WORKFLOWS_DIR.glob("*.yml")))
        self.assertIn("infra/reporting/allure-cli/package-lock.json", workflow_texts)
        self.assertIn("infra/reporting/allure-cli/package.json", workflow_texts)

    def test_gradle_wrapper_and_install_deps_share_verified_sha256(self) -> None:
        props: Dict[str, str] = {}
        for line in GRADLE_WRAPPER_PROPS.read_text(encoding="utf-8").splitlines():
            if "=" in line and not line.lstrip().startswith("#"):
                k, v = line.split("=", 1)
                props[k.strip()] = v.strip()

        wrapper_sha = props.get("distributionSha256Sum", "")
        self.assertRegex(wrapper_sha, SHA256_RE, "gradle-wrapper.properties missing valid distributionSha256Sum")

        install_text = INSTALL_DEPS_SH.read_text(encoding="utf-8")
        m_ver = re.search(r"^GRADLE_VERSION=(.+)$", install_text, re.MULTILINE)
        m_sha = re.search(r"^GRADLE_SHA256=([0-9a-f]+)$", install_text, re.MULTILINE)
        self.assertIsNotNone(m_ver)
        self.assertIsNotNone(m_sha)
        assert m_ver is not None and m_sha is not None
        self.assertIn(f"gradle-{m_ver.group(1)}-bin.zip", props.get("distributionUrl", ""))
        self.assertEqual(m_sha.group(1), wrapper_sha)

        setup_android = (ACTIONS_DIR / "setup-android" / "action.yml").read_text(encoding="utf-8")
        m_ci_ver = re.search(r"^\s*gradle-version:\s*(\S+)\s*$", setup_android, re.MULTILINE)
        self.assertIsNotNone(m_ci_ver, "setup-android action missing gradle-version")
        assert m_ci_ver is not None
        self.assertEqual(
            m_ci_ver.group(1),
            m_ver.group(1),
            "setup-android action gradle-version must match install_deps.sh GRADLE_VERSION",
        )

    def test_tool_installers_pin_valid_sha256_and_avoid_unverified_downloads(self) -> None:
        install_text = INSTALL_DEPS_SH.read_text(encoding="utf-8")
        self.assertNotIn("https://sh.rustup.rs", install_text)
        self.assertNotIn("\nfetch() {", install_text)
        install_hashes = re.findall(r"^[A-Z0-9_]+SHA256[A-Z0-9_]*=([^\s#]+)$", install_text, re.MULTILINE)
        self.assertGreaterEqual(len(install_hashes), 4)
        for digest in install_hashes:
            self.assertRegex(digest, SHA256_RE)

        static_text = STATIC_CHECKS_SH.read_text(encoding="utf-8")
        self.assertNotIn("\nfetch() {", static_text)
        static_hashes = re.findall(r"^[A-Z0-9_]+SHA256[A-Z0-9_]*=([^\s#]+)$", static_text, re.MULTILINE)
        self.assertGreaterEqual(len(static_hashes), 10)
        for digest in static_hashes:
            self.assertRegex(digest, SHA256_RE)

    def test_install_deps_enforces_privilege_and_path_boundaries(self) -> None:
        install_text = INSTALL_DEPS_SH.read_text(encoding="utf-8")
        # Never hand ownership of SDK directories to a user after running root commands.
        self.assertNotIn("chown -R", install_text)
        # Never write global /etc/profile.d scripts pointing to user-writable SDK paths.
        self.assertNotRegex(install_text, r">\s*\"?\$(?:LEGACY_)?PROFILE_SNIPPET")
        # Never symlink user-writable ~/.cargo/bin tools into /usr/local/bin.
        self.assertNotRegex(install_text, r"ln\s+[^\n]*\.cargo/bin")
        # Never unconditionally add user-writable ~/.cargo/bin to root's PATH.
        self.assertNotIn('export PATH="$target_home/.cargo/bin:$PATH"', install_text)
        # Docker group membership must remain gated behind explicit --with-docker.
        self.assertIn("--with-docker", install_text)
        self.assertRegex(
            install_text,
            r"if \$with_docker;\s*then[\s\S]*?usermod -aG docker",
        )

    def test_branch_protection_required_checks_stay_top_level_in_batch_submit_queue(self) -> None:
        batch_text = (WORKFLOWS_DIR / "batch_submit_queue.yml").read_text(encoding="utf-8")
        # main branch protection requires these exact unprefixed check names; moving any
        # of them inside a reusable workflow would add a `<caller> / ` prefix and block merges.
        required_check_names = (
            "Static Checks (lint, formatting, import order, dead code)",
            "Daemon Change Check (reuse verified binaries when unchanged)",
            "Rust VM Daemon (format, clippy, tests, static musl binaries)",
            "Build APK & Unit Tests",
            "End-to-End Android Instrumented Tests",
            "All Required CI Checks",
        )
        for name in required_check_names:
            self.assertIn(f"    name: {name}\n", batch_text)

        # static-checks must remain ungated (no needs:) in batch_submit_queue.yml and main_release.yml.
        for wf_name in ("batch_submit_queue.yml", "main_release.yml"):
            wf_text = (WORKFLOWS_DIR / wf_name).read_text(encoding="utf-8")
            m = re.search(r"^  static-checks:\n(?P<body>(?:    .*\n|\n)*)", wf_text, re.MULTILINE)
            self.assertIsNotNone(m, f"Expected static-checks job in {wf_name}")
            assert m is not None
            self.assertNotIn("\n    needs:", m.group("body"), f"static-checks must stay ungated in {wf_name}")

    def test_batch_submit_queue_runs_only_static_checks_on_pull_request(self) -> None:
        batch_text = (WORKFLOWS_DIR / "batch_submit_queue.yml").read_text(encoding="utf-8")
        # Keep both triggers so GitHub registers skipped required checks on open PRs
        # and does not stall waiting for status checks before queueing.
        self.assertIn("\n  pull_request:\n", batch_text)
        self.assertIn("\n  merge_group:\n", batch_text)

        static_match = re.search(r"^  static-checks:\n(?P<body>(?:    .*\n|\n)*)", batch_text, re.MULTILINE)
        self.assertIsNotNone(static_match, "Expected static-checks job in batch_submit_queue.yml")
        assert static_match is not None
        self.assertNotIn("github.event_name != 'pull_request'", static_match.group("body"))

        for job_id in ("change-check", "allure-report", "ci-gate", "ci-timing-report"):
            job_match = re.search(rf"^  {re.escape(job_id)}:\n(?P<body>(?:    .*\n|\n)*)", batch_text, re.MULTILINE)
            self.assertIsNotNone(job_match, f"Expected {job_id} job in batch_submit_queue.yml")
            assert job_match is not None
            self.assertIn(
                "github.event_name != 'pull_request'",
                job_match.group("body"),
                f"{job_id} must skip on pull_request so only static-checks runs before merge_group",
            )

    def test_main_release_and_benchmarks_workflow_invariants(self) -> None:
        main_release = (WORKFLOWS_DIR / "main_release.yml").read_text(encoding="utf-8")
        release_match = re.search(r"^  release:\n(?P<body>(?:    .*\n|\n)*)", main_release, re.MULTILINE)
        self.assertIsNotNone(release_match, "Expected release job in main_release.yml")
        assert release_match is not None
        release_body = release_match.group("body")
        self.assertIn("always() &&", release_body)
        self.assertIn("!cancelled() &&", release_body)
        self.assertIn("needs.change-check.result == 'success'", release_body)
        self.assertIn("needs.change-check.outputs.publish_android_release == 'true'", release_body)
        self.assertIn("needs.ci-gate.result == 'success'", release_body)

        pkg_match = re.search(r"^  package-debug-apk:\n(?P<body>(?:    .*\n|\n)*)", main_release, re.MULTILINE)
        self.assertIsNotNone(pkg_match, "Expected package-debug-apk job in main_release.yml")
        assert pkg_match is not None
        pkg_body = pkg_match.group("body")
        self.assertIn("build-android-unit --apk-only", pkg_body)

        main_benchmarks = (WORKFLOWS_DIR / "main_benchmarks.yml").read_text(encoding="utf-8")
        self.assertIn("cancel-in-progress: true", main_benchmarks)
        self.assertIn("infra overlay-pages", main_benchmarks)

        release_reusable = (WORKFLOWS_DIR / "_release.yml").read_text(encoding="utf-8")
        # Reused baseline profiles must be saved and restored using the exact same path
        # as _android-benchmarks.yml so cache archives unpack where macrobenchmark-build looks.
        self.assertEqual(
            release_reusable.count("path: android/app/build/generated/ci-baseline-profile"),
            4,
        )
        self.assertIn(
            "AGENTSTERM_BASELINE_PROFILE_DIR: ${{ github.workspace }}/android/app/build/generated/ci-baseline-profile",
            release_reusable,
        )

    def test_docker_vm_base_images_are_pinned_by_sha256_digest(self) -> None:
        dockerfile = (REPO_ROOT / "e2e" / "docker-vm" / "Dockerfile").read_text(encoding="utf-8")
        from_lines = [line.strip() for line in dockerfile.splitlines() if line.strip().startswith("FROM ")]
        self.assertGreaterEqual(len(from_lines), 7)
        for line in from_lines:
            match = re.match(r"^FROM\s+(\S+)@sha256:[0-9a-f]{64}\s+AS\s+\S+$", line)
            self.assertIsNotNone(
                match,
                f"Docker E2E base image must pin a sha256 digest: {line!r}",
            )
            assert match is not None
            image_ref = match.group(1)
            self.assertIn(
                "/",
                image_ref,
                f"Docker E2E base image must specify an explicit registry host: {line!r}",
            )
            registry = image_ref.split("/", 1)[0]
            self.assertIn(
                ".",
                registry,
                f"Docker E2E base image must specify an explicit non-Docker-Hub registry host: {line!r}",
            )
            self.assertNotIn(
                "docker.io",
                registry.lower(),
                f"Docker E2E base image must not pull from Docker Hub directly: {line!r}",
            )

    def test_external_actions_use_consistent_sha_across_workflows_and_actions(self) -> None:
        yaml_files = sorted(WORKFLOWS_DIR.glob("*.yml")) + sorted(ACTIONS_DIR.glob("*/action.yml"))
        refs_by_action: Dict[str, Dict[str, List[str]]] = {}
        for path in yaml_files:
            rel = path.relative_to(REPO_ROOT).as_posix()
            for line_no, target, _comment, _block in _iter_yaml_steps_with_uses(path):
                if target.startswith("./"):
                    continue
                action, ref = target.rsplit("@", 1)
                refs_by_action.setdefault(action, {}).setdefault(ref, []).append(f"{rel}:{line_no}")
        inconsistent = {action: ref_map for action, ref_map in sorted(refs_by_action.items()) if len(ref_map) > 1}
        self.assertEqual(
            inconsistent,
            {},
            f"External GitHub Actions must pin a single consistent SHA across workflows and actions: {inconsistent}",
        )

    def test_emulator_kvm_setup_is_ci_guarded_and_never_world_writable(self) -> None:
        action_text = (ACTIONS_DIR / "run-android-emulator" / "action.yml").read_text(encoding="utf-8")
        self.assertNotIn("0666", action_text)
        self.assertIn('MODE="0660"', action_text)
        self.assertIn("GITHUB_ACTIONS", action_text)

    def test_app_build_gradle_escapes_string_build_config_fields_and_avoids_secrets_plugin(self) -> None:
        app_gradle = (REPO_ROOT / "android" / "app" / "build.gradle.kts").read_text(encoding="utf-8")
        self.assertNotIn("secrets-gradle-plugin", app_gradle)
        self.assertIn("fun quoteJavaStringLiteral(", app_gradle)
        self.assertNotRegex(
            app_gradle,
            r'buildConfigField\(\s*"String"[^)]*"\\"\$',
            "String buildConfigField values must use quoteJavaStringLiteral(...) instead of raw string interpolation",
        )


if __name__ == "__main__":
    unittest.main()
