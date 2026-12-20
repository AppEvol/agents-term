#!/usr/bin/env python3
"""Enforce sandboxed test I/O and Gradle input parity across Kotlin JVM unit tests.

Checks:
  1. No Kotlin unit test under ``android/**/src/test/**/*.kt`` performs unguarded filesystem
     or subprocess access directly (``File(...)``, ``File.createTempFile``, ``java.nio.file.*``,
     ``kotlin.io.path.*``, file streams/readers/writers, ``ProcessBuilder``,
     ``Runtime.getRuntime``, ``System.getProperty("user.dir"|"java.io.tmpdir")``, etc.).
     Tests must use ``:core-testing`` (``TestIo`` / ``TestSandbox``).
  2. Every entry in ``RepoTestInput`` in ``android/core/testing/.../TestIo.kt`` is accounted for
     and matched by a declared Gradle ``Test`` task ``inputs`` entry in ``build.gradle.kts``,
     ``android/app/build.gradle.kts``, or ``AgentsTermSdk.kt`` so cached ``testDebugUnitTest``
     runs always invalidate when external inputs change.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path
from typing import Dict, List, Sequence, Tuple

TEST_IO_REL = Path("android/core/testing/src/main/java/com/appevol/agentsterm/testing/TestIo.kt")
ROOT_BUILD_REL = Path("build.gradle.kts")
APP_BUILD_REL = Path("android/app/build.gradle.kts")
SDK_LOGIC_REL = Path("android/build-logic/src/main/kotlin/com/appevol/agentsterm/buildlogic/AgentsTermSdk.kt")

# Each RepoTestInput path maps to (file_rel, regex_pattern) pairs that must all match in
# whitespace-collapsed file contents (comments stripped).
GRADLE_INPUT_REQUIREMENTS: Dict[str, Tuple[Tuple[Path, str], ...]] = {
    "contracts/wire-v1": (
        (APP_BUILD_REL, r'test\.inputs\s*\.dir\(\s*rootProject\.file\(\s*"contracts"\s*\)\s*\)'),
        (SDK_LOGIC_REL, r"test\.inputs\.dir\(\s*contractsDir\s*\)"),
    ),
    "specs/tla": (
        (
            ROOT_BUILD_REL,
            r'project\(\s*":core-sync"\s*\).*?inputs\s*\.dir\(\s*rootProject\.file\(\s*"specs/tla"\s*\)\s*\)',
        ),
    ),
    "scripts/run-tla-checks.sh": (
        (
            ROOT_BUILD_REL,
            r'project\(\s*":core-sync"\s*\).*?inputs\s*\.file\(\s*rootProject\.file\(\s*"scripts/run-tla-checks\.sh"\s*\)\s*\)',
        ),
    ),
    "scripts/daemon_build_hash.py": (
        (
            ROOT_BUILD_REL,
            r'project\(\s*":app"\s*\).*?inputs\s*\.file\(\s*rootProject\.file\(\s*"scripts/daemon_build_hash\.py"\s*\)\s*\)',
        ),
    ),
    "android/app/src/test/snapshots": ((APP_BUILD_REL, r'test\.inputs\.dir\(\s*"src/test/snapshots"\s*\)'),),
    "android/ui/markdown/src/test/snapshots": (
        (
            SDK_LOGIC_REL,
            r'val\s+snapshotsDir\s*=\s*file\(\s*"src/test/snapshots"\s*\).*?test\.inputs\.dir\(\s*snapshotsDir\s*\)',
        ),
    ),
}

EXTRA_GRADLE_INVARIANTS: Tuple[Tuple[str, Path, str], ...] = (
    (
        "themeEncapsulationSourceDirs on :app",
        ROOT_BUILD_REL,
        r'project\(\s*":app"\s*\).*?themeEncapsulationSourceDirs\.forEach',
    ),
    (
        "themeEncapsulationSourceDirs on :core-testing",
        ROOT_BUILD_REL,
        r'project\(\s*":core-testing"\s*\).*?themeEncapsulationSourceDirs\.forEach',
    ),
    (
        "ghosttyHostLibFile on :feature-terminal",
        ROOT_BUILD_REL,
        r'project\(\s*":feature-terminal"\s*\).*?inputs\.file\(\s*ghosttyHostLibFile\s*\)',
    ),
    (
        "ghosttyHostLibFile on :app",
        ROOT_BUILD_REL,
        r'project\(\s*":app"\s*\).*?inputs\.file\(\s*ghosttyHostLibFile\s*\)',
    ),
)

# Patterns checked against comment-stripped text (preserving string literals for getProperty/getenv).
STRING_SENSITIVE_RULES: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    (
        'direct System.getProperty("user.dir"|"user.home"|"java.io.tmpdir") (use TestIo)',
        re.compile(r'\bSystem\.getProperty\s*\(\s*"(?:user\.dir|user\.home|java\.io\.tmpdir)"'),
    ),
    (
        'direct System.getenv("MARKDOWN_RENDER_DUMP") (use TestIo.writeOptionalDumpPng)',
        re.compile(r'\bSystem\.getenv\s*\(\s*"MARKDOWN_RENDER_DUMP"'),
    ),
)

# Patterns checked against comment- and string-stripped code.
CODE_RULES: Tuple[Tuple[str, re.Pattern[str]], ...] = (
    ("wildcard java.io import", re.compile(r"\bimport\s+java\.io\.\*")),
    ("aliased java.io.File import", re.compile(r"\bimport\s+java\.io\.File\s+as\b")),
    ("java.nio.file usage", re.compile(r"\bjava\.nio\.file\b")),
    ("kotlin.io.path usage", re.compile(r"\bkotlin\.io\.path\b")),
    ("Files.* usage", re.compile(r"\bFiles\.")),
    ("Paths.* usage", re.compile(r"\bPaths\.")),
    ("Path.of() usage", re.compile(r"\bPath\.of\s*\(")),
    (
        "raw file stream/reader/writer/channel usage",
        re.compile(r"\b(?:FileInputStream|FileOutputStream|FileReader|FileWriter|RandomAccessFile|FileChannel)\b"),
    ),
    ("okio FileSystem usage", re.compile(r"\bFileSystem\.")),
    ("raw ProcessBuilder usage", re.compile(r"\bProcessBuilder\b")),
    ("raw Runtime.getRuntime() usage", re.compile(r"\bRuntime\.getRuntime\b")),
    ("raw Runtime.exec() usage", re.compile(r"\.exec\s*\(")),
    ("raw java.io.File() constructor or static call", re.compile(r"\bjava\.io\.File\s*(?:\(|\.|::)")),
    (
        "raw File() constructor or static call (use TestSandbox / TestIo)",
        re.compile(r"(?<![A-Za-z0-9_])File\s*(?:\(|::|\.\s*(?:createTempFile|listRoots|separator|pathSeparator)\b)"),
    ),
)

_REPO_INPUT_ENUM_RE = re.compile(r"\benum\s+class\s+RepoTestInput\b[^{]*\{([^}]*)\}", re.S)
_REPO_INPUT_ENTRY_RE = re.compile(r'([A-Z0-9_]+)\s*\(\s*"([^"]+)"\s*\)')


def _strip_kotlin_comments(text: str, *, blank_strings: bool) -> str:
    """Strip Kotlin comments (and optionally string/char literals) while preserving line numbers."""
    out: List[str] = []
    i = 0
    n = len(text)
    while i < n:
        ch = text[i]
        nxt = text[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            while i < n and text[i] != "\n":
                i += 1
            continue
        if ch == "/" and nxt == "*":
            depth = 1
            i += 2
            while i < n and depth > 0:
                if text[i] == "/" and i + 1 < n and text[i + 1] == "*":
                    depth += 1
                    i += 2
                elif text[i] == "*" and i + 1 < n and text[i + 1] == "/":
                    depth -= 1
                    i += 2
                else:
                    if text[i] == "\n":
                        out.append("\n")
                    i += 1
            out.append(" ")
            continue
        if text[i : i + 3] == '"""':
            i += 3
            if not blank_strings:
                out.append('"""')
            while i < n and text[i : i + 3] != '"""':
                if text[i] == "\n":
                    out.append("\n")
                elif not blank_strings:
                    out.append(text[i])
                i += 1
            if i < n:
                i += 3
            out.append('""' if blank_strings else '"""')
            continue
        if ch in ('"', "'"):
            quote = ch
            i += 1
            if not blank_strings:
                out.append(quote)
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    if not blank_strings:
                        out.append(text[i : i + 2])
                    i += 2
                elif text[i] == quote:
                    i += 1
                    break
                else:
                    if text[i] == "\n":
                        out.append("\n")
                    elif not blank_strings:
                        out.append(text[i])
                    i += 1
            out.append(quote + quote if blank_strings else quote)
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _line_of(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def _scan_test_file(path: Path, rel_str: str) -> List[str]:
    raw = path.read_text(encoding="utf-8")
    no_comments = _strip_kotlin_comments(raw, blank_strings=False)
    code_only = _strip_kotlin_comments(raw, blank_strings=True)
    errors: List[str] = []
    for label, pattern in STRING_SENSITIVE_RULES:
        for match in pattern.finditer(no_comments):
            errors.append(f"{rel_str}:{_line_of(no_comments, match.start())}: forbidden {label}")
    for label, pattern in CODE_RULES:
        for match in pattern.finditer(code_only):
            # Ignore Kotlin function/class declarations such as `fun createTempFile(...)`.
            if label.startswith("raw File()") and code_only[match.start() : match.end()].startswith("File"):
                errors.append(f"{rel_str}:{_line_of(code_only, match.start())}: forbidden {label}")
            else:
                errors.append(f"{rel_str}:{_line_of(code_only, match.start())}: forbidden {label}")
    return errors


def _collapse_gradle(path: Path) -> str:
    stripped = _strip_kotlin_comments(path.read_text(encoding="utf-8"), blank_strings=False)
    return " ".join(stripped.split())


def check_gradle_input_parity(repo_root: Path) -> List[str]:
    errors: List[str] = []
    test_io_path = repo_root / TEST_IO_REL
    if not test_io_path.is_file():
        return [f"missing shared unit-test I/O wrapper: {TEST_IO_REL.as_posix()}"]

    test_io_text = _strip_kotlin_comments(test_io_path.read_text(encoding="utf-8"), blank_strings=False)
    enum_match = _REPO_INPUT_ENUM_RE.search(test_io_text)
    if not enum_match:
        return [f"{TEST_IO_REL.as_posix()}: could not find enum class RepoTestInput"]

    entries = _REPO_INPUT_ENTRY_RE.findall(enum_match.group(1))
    if not entries:
        return [f"{TEST_IO_REL.as_posix()}: RepoTestInput has no entries"]

    gradle_cache: Dict[Path, str] = {}

    def gradle_text(rel: Path) -> str:
        if rel not in gradle_cache:
            full = repo_root / rel
            gradle_cache[rel] = _collapse_gradle(full) if full.is_file() else ""
        return gradle_cache[rel]

    seen_paths = set()
    for name, rel_path in entries:
        seen_paths.add(rel_path)
        reqs = GRADLE_INPUT_REQUIREMENTS.get(rel_path)
        if reqs is None:
            errors.append(
                f"{TEST_IO_REL.as_posix()}: unverified RepoTestInput.{name}('{rel_path}') — "
                "declare its Gradle Test task input and add it to GRADLE_INPUT_REQUIREMENTS in "
                "scripts/check_unit_test_io.py"
            )
            continue
        for gradle_rel, pattern in reqs:
            text = gradle_text(gradle_rel)
            if not text:
                errors.append(f"missing Gradle file {gradle_rel.as_posix()} required for RepoTestInput.{name}")
            elif not re.search(pattern, text):
                errors.append(
                    f"Gradle input mismatch for RepoTestInput.{name}('{rel_path}'): "
                    f"expected pattern /{pattern}/ in {gradle_rel.as_posix()}"
                )

    for stale_path in sorted(set(GRADLE_INPUT_REQUIREMENTS.keys()) - seen_paths):
        errors.append(
            f"scripts/check_unit_test_io.py: stale GRADLE_INPUT_REQUIREMENTS entry '{stale_path}' "
            f"(not present in RepoTestInput in {TEST_IO_REL.as_posix()})"
        )

    for label, gradle_rel, pattern in EXTRA_GRADLE_INVARIANTS:
        text = gradle_text(gradle_rel)
        if not text:
            errors.append(f"missing Gradle file {gradle_rel.as_posix()} required for {label}")
        elif not re.search(pattern, text):
            errors.append(f"Gradle input invariant missing ({label}) in {gradle_rel.as_posix()}")

    return errors


def check_unit_test_io(repo_root: Path) -> List[str]:
    errors: List[str] = []
    android_dir = repo_root / "android"
    if not android_dir.is_dir():
        return [f"missing android/ directory under {repo_root}"]

    for kt_path in sorted(android_dir.rglob("*.kt")):
        rel = kt_path.relative_to(repo_root)
        parts = rel.parts
        if "build" in parts or ".gradle" in parts:
            continue
        if "src" not in parts:
            continue
        src_idx = parts.index("src")
        if src_idx + 1 >= len(parts) or parts[src_idx + 1] != "test":
            continue
        errors.extend(_scan_test_file(kt_path, rel.as_posix()))

    errors.extend(check_gradle_input_parity(repo_root))
    return errors


def main(argv: Sequence[str] | None = None) -> int:
    repo_root = Path(argv[0]).resolve() if argv else Path(__file__).resolve().parent.parent
    errors = check_unit_test_io(repo_root)
    if errors:
        print(f"Unit test I/O check FAILED ({len(errors)} finding(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
        return 1
    print("Unit test I/O checks passed.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
