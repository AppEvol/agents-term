"""Verify security and packaging invariants of an official Android release APK.

Checks run against the built ``app-release.apk``:
1. Valid APK Signature Scheme v2/v3 signature via ``apksigner`` (and not signed
   with the Android Debug certificate).
2. Hardened ``AndroidManifest.xml`` via ``aapt2 dump xmltree``:
   - ``package`` matches the production application ID (not ``.debug``)
   - ``android:debuggable`` is not ``true``
   - zero Compose preview / AndroidX test activities present
   - all exported activities belong to the app package (no exported library/test
     activities)
3. Optional packaged ART Baseline Profile (``assets/dexopt/baseline.prof``).
4. Optional non-empty R8 mapping file (``mapping.txt``).
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import List, Optional, Sequence, Tuple

BASELINE_PROFILE_ENTRY = "assets/dexopt/baseline.prof"
AAB_BASELINE_PROFILE_ENTRY = "BUNDLE-METADATA/com.android.tools.build.profiles/baseline.prof"
AAB_PROGUARD_MAP_ENTRY = "BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"
AAB_MANIFEST_ENTRY = "base/manifest/AndroidManifest.xml"
REQUIRED_AAB_NATIVE_LIBS = (
    "base/lib/arm64-v8a/libghostty_vt_jni.so",
    "base/lib/armeabi-v7a/libghostty_vt_jni.so",
    "base/lib/x86_64/libghostty_vt_jni.so",
)
DEFAULT_EXPECTED_PACKAGE = "com.appevol.agentsterm"

FORBIDDEN_ACTIVITY_NAMES = frozenset(
    {
        "androidx.compose.ui.tooling.PreviewActivity",
        "androidx.activity.ComponentActivity",
    }
)
FORBIDDEN_ACTIVITY_PREFIXES = (
    "androidx.test.",
    "androidx.compose.ui.test.",
    "androidx.compose.ui.tooling.",
)
FORBIDDEN_ACTIVITY_SUFFIXES = (
    "PreviewActivity",
    "TestActivity",
    "EmptyActivity",
    "BootstrapActivity",
)
FORBIDDEN_RELEASE_PERMISSIONS = frozenset(
    {
        "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
    }
)
FORBIDDEN_RELEASE_SERVICES = frozenset(
    {
        "com.appevol.agentsterm.debug.ScreenRecordingService",
    }
)

_ELEMENT_RE = re.compile(r"^(?P<indent>\s*)E:\s+(?P<name>[^\s(]+)")
_ATTR_RE = re.compile(
    r"^(?P<indent>\s*)A:\s+(?:(?:http://schemas\.android\.com/apk/res/android:|android:))?"
    r"(?P<name>[A-Za-z0-9_]+)(?:\([^)]*\))?=(?P<value>.+)$"
)
_QUOTED_STRING_RE = re.compile(r'^"([^"]*)"')
_V2_OR_V3_VERIFIED_RE = re.compile(
    r"Verified using v(?:2|3(?:\.[12])?) scheme \(APK Signature Scheme v(?:2|3(?:\.[12])?)\):\s*true\b"
)
_SIGNER_DN_RE = re.compile(
    r"^\s*(?:V[1-4](?:\.\d+)?\s+)?Signer(?:\s+(?:#\d+|\([^)]+\)))*:?\s+certificate DN:\s*(.+)$",
    re.MULTILINE,
)
_SIGNER_SHA256_RE = re.compile(
    r"^\s*(?:V[1-4](?:\.\d+)?\s+)?Signer(?:\s+(?:#\d+|\([^)]+\)))*:?\s+certificate SHA-256 digest:\s*([0-9a-fA-F]+)$",
    re.MULTILINE,
)
_JARSIGNER_X509_RE = re.compile(r"^\s*X\.509,\s*(.+)$", re.MULTILINE)


@dataclass(frozen=True)
class ManifestActivity:
    name: str
    exported: Optional[bool]
    has_intent_filter: bool

    @property
    def is_exported(self) -> bool:
        if self.exported is not None:
            return self.exported
        return self.has_intent_filter


@dataclass(frozen=True)
class ParsedManifest:
    package: str
    debuggable: bool
    activities: Tuple[ManifestActivity, ...]
    permissions: Tuple[str, ...] = ()
    services: Tuple[str, ...] = ()


def _version_sort_key(path: Path) -> Tuple[int, ...]:
    parts = re.findall(r"\d+", path.parent.name)
    return tuple(int(p) for p in parts)


def find_build_tool(name: str, explicit: Optional[str] = None) -> str:
    """Locate an Android SDK build-tool binary such as ``apksigner`` or ``aapt2``."""
    if explicit:
        return explicit

    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk_root = os.environ.get(env_var, "").strip()
        if not sdk_root:
            continue
        build_tools_dir = Path(sdk_root) / "build-tools"
        if not build_tools_dir.is_dir():
            continue
        candidates = [
            entry / name for entry in build_tools_dir.iterdir() if entry.is_dir() and os.access(entry / name, os.X_OK)
        ]
        if candidates:
            candidates.sort(key=_version_sort_key, reverse=True)
            return str(candidates[0])

    found = shutil.which(name)
    if found:
        return found

    raise RuntimeError(f"Could not locate Android build-tool '{name}' (set ANDROID_HOME or add build-tools to PATH)")


def find_jarsigner(explicit: Optional[str] = None) -> str:
    """Locate the JDK ``jarsigner`` binary used to verify signed Android App Bundles."""
    if explicit:
        return explicit

    java_home = os.environ.get("JAVA_HOME", "").strip()
    if java_home:
        candidate = Path(java_home) / "bin" / "jarsigner"
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)

    found = shutil.which("jarsigner")
    if found:
        return found

    raise RuntimeError("Could not locate JDK 'jarsigner' (set JAVA_HOME or add JDK bin to PATH)")


def _parse_bool_attr(raw_value: str) -> Optional[bool]:
    value = raw_value.strip()
    if value.endswith("0xffffffff") or value == "true" or value == "(type 0x12)0x1":
        return True
    if value.endswith("0x0") or value == "false":
        return False
    return None


def _parse_string_attr(raw_value: str) -> str:
    match = _QUOTED_STRING_RE.match(raw_value.strip())
    if match:
        return match.group(1)
    return raw_value.strip().strip('"')


def parse_manifest_xmltree(xmltree_output: str) -> ParsedManifest:
    """Parse ``aapt2 dump xmltree <apk> --file AndroidManifest.xml`` output."""
    package = ""
    debuggable = False
    activities: List[ManifestActivity] = []
    permissions: List[str] = []
    services: List[str] = []

    stack: List[Tuple[int, str]] = []
    current_activity_indent: Optional[int] = None
    current_activity_name = ""
    current_activity_exported: Optional[bool] = None
    current_activity_has_intent_filter = False
    current_permission_indent: Optional[int] = None
    current_service_indent: Optional[int] = None

    def flush_activity() -> None:
        nonlocal current_activity_indent, current_activity_name
        nonlocal current_activity_exported, current_activity_has_intent_filter
        if current_activity_indent is None:
            return
        name = current_activity_name
        if name.startswith(".") and package:
            name = f"{package}{name}"
        activities.append(
            ManifestActivity(
                name=name,
                exported=current_activity_exported,
                has_intent_filter=current_activity_has_intent_filter,
            )
        )
        current_activity_indent = None
        current_activity_name = ""
        current_activity_exported = None
        current_activity_has_intent_filter = False

    for line in xmltree_output.splitlines():
        elem_match = _ELEMENT_RE.match(line)
        if elem_match:
            indent = len(elem_match.group("indent"))
            elem_name = elem_match.group("name")
            if current_activity_indent is not None and indent <= current_activity_indent:
                flush_activity()
            if current_permission_indent is not None and indent <= current_permission_indent:
                current_permission_indent = None
            if current_service_indent is not None and indent <= current_service_indent:
                current_service_indent = None
            while stack and stack[-1][0] >= indent:
                stack.pop()
            parent = stack[-1][1] if stack else ""
            stack.append((indent, elem_name))
            if parent == "manifest" and elem_name == "uses-permission":
                current_permission_indent = indent
            elif parent == "application" and elem_name == "service":
                current_service_indent = indent
            elif parent == "application" and elem_name in ("activity", "activity-alias"):
                current_activity_indent = indent
                current_activity_name = ""
                current_activity_exported = None
                current_activity_has_intent_filter = False
            elif current_activity_indent is not None and elem_name == "intent-filter":
                current_activity_has_intent_filter = True
            continue

        attr_match = _ATTR_RE.match(line)
        if not attr_match or not stack:
            continue
        attr_indent = len(attr_match.group("indent"))
        while stack and stack[-1][0] >= attr_indent:
            if current_activity_indent is not None and stack[-1][0] == current_activity_indent:
                flush_activity()
            if current_permission_indent is not None and stack[-1][0] == current_permission_indent:
                current_permission_indent = None
            if current_service_indent is not None and stack[-1][0] == current_service_indent:
                current_service_indent = None
            stack.pop()
        if not stack:
            continue
        owner_indent, owner_elem = stack[-1]
        attr_name = attr_match.group("name")
        raw_value = attr_match.group("value")

        if owner_elem == "manifest" and attr_name == "package":
            package = _parse_string_attr(raw_value)
        elif owner_elem == "application" and attr_name == "debuggable":
            parsed = _parse_bool_attr(raw_value)
            if parsed is not None:
                debuggable = parsed
        elif current_permission_indent is not None and owner_indent == current_permission_indent:
            if attr_name == "name":
                perm_name = _parse_string_attr(raw_value)
                if perm_name:
                    permissions.append(perm_name)
        elif current_service_indent is not None and owner_indent == current_service_indent:
            if attr_name == "name":
                service_name = _parse_string_attr(raw_value)
                if service_name.startswith(".") and package:
                    service_name = f"{package}{service_name}"
                if service_name:
                    services.append(service_name)
        elif current_activity_indent is not None and owner_indent == current_activity_indent:
            if attr_name == "name":
                current_activity_name = _parse_string_attr(raw_value)
            elif attr_name == "exported":
                current_activity_exported = _parse_bool_attr(raw_value)

    flush_activity()
    return ParsedManifest(
        package=package,
        debuggable=debuggable,
        activities=tuple(activities),
        permissions=tuple(permissions),
        services=tuple(services),
    )


def validate_manifest(manifest: ParsedManifest, *, expected_package: str) -> List[str]:
    """Validate parsed manifest invariants; return a list of human-readable errors."""
    errors: List[str] = []

    if manifest.package != expected_package:
        errors.append(f"Expected package '{expected_package}', found '{manifest.package or '<missing>'}'")

    if manifest.debuggable:
        errors.append("Manifest has android:debuggable=true; official release APKs must not be debuggable")

    exported_activities: List[str] = []
    allowed_prefix = f"{expected_package}."
    for activity in manifest.activities:
        name = activity.name
        if (
            name in FORBIDDEN_ACTIVITY_NAMES
            or name.startswith(FORBIDDEN_ACTIVITY_PREFIXES)
            or name.endswith(FORBIDDEN_ACTIVITY_SUFFIXES)
        ):
            errors.append(f"Manifest contains forbidden debug/test/preview activity: {name}")
            continue

        if activity.is_exported:
            exported_activities.append(name)
            if not name.startswith(allowed_prefix):
                errors.append(
                    f"Manifest exports unexpected activity outside '{expected_package}': {name or '<unnamed>'}"
                )

    if not exported_activities:
        errors.append("Manifest has no exported launcher activity (failed to parse manifest or missing MainActivity)")

    for perm in manifest.permissions:
        if perm in FORBIDDEN_RELEASE_PERMISSIONS:
            errors.append(
                f"Manifest declares debug-only permission '{perm}'; official Play release builds must omit it"
            )

    for service in manifest.services:
        if service in FORBIDDEN_RELEASE_SERVICES:
            errors.append(
                f"Manifest registers debug-only service '{service}'; official Play release builds must omit it"
            )

    return errors


def verify_baseline_profile(apk_path: Path) -> int:
    """Ensure ``assets/dexopt/baseline.prof`` is packaged and non-empty."""
    with zipfile.ZipFile(apk_path) as zf:
        try:
            info = zf.getinfo(BASELINE_PROFILE_ENTRY)
        except KeyError as exc:
            raise ValueError(f"{apk_path} is missing {BASELINE_PROFILE_ENTRY}") from exc
        if info.file_size <= 0:
            raise ValueError(f"{apk_path} has empty {BASELINE_PROFILE_ENTRY}")
        return info.file_size


def verify_signature(apk_path: Path, apksigner: str, *, allow_debug_signer: bool = False) -> str:
    """Verify the APK signature via ``apksigner`` and reject Android Debug certificates by default."""
    proc = subprocess.run(
        [apksigner, "verify", "--verbose", "--print-certs", str(apk_path)],
        capture_output=True,
        text=True,
        check=False,
    )
    combined = f"{proc.stdout}\n{proc.stderr}".strip()
    if proc.returncode != 0:
        raise ValueError(f"apksigner verification failed for {apk_path}:\n{combined}")

    if not _V2_OR_V3_VERIFIED_RE.search(proc.stdout):
        raise ValueError(f"APK {apk_path} is not verified with APK Signature Scheme v2/v3:\n{proc.stdout}")

    dns = [match.group(1).strip() for match in _SIGNER_DN_RE.finditer(proc.stdout)]
    if not dns:
        raise ValueError(f"apksigner did not report a signer certificate DN for {apk_path}:\n{combined}")

    if not allow_debug_signer:
        for dn in dns:
            if "cn=android debug" in dn.lower():
                raise ValueError(f"APK {apk_path} is signed with an Android Debug certificate ({dn})")

    sha256_match = _SIGNER_SHA256_RE.search(proc.stdout)
    digest_suffix = f" (SHA-256: {sha256_match.group(1)})" if sha256_match else ""
    return f"{dns[0]}{digest_suffix}"


def verify_manifest(apk_path: Path, aapt2: str, *, expected_package: str) -> ParsedManifest:
    """Dump and validate ``AndroidManifest.xml`` from ``apk_path`` via ``aapt2``."""
    proc = subprocess.run(
        [aapt2, "dump", "xmltree", str(apk_path), "--file", "AndroidManifest.xml"],
        capture_output=True,
        text=True,
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or proc.stdout.strip()
        raise ValueError(f"aapt2 failed to inspect {apk_path}: {detail}")

    manifest = parse_manifest_xmltree(proc.stdout)
    errors = validate_manifest(manifest, expected_package=expected_package)
    if errors:
        raise ValueError("Release manifest verification failed:\n  - " + "\n  - ".join(errors))
    return manifest


def verify_mapping_file(mapping_path: Path) -> int:
    """Verify the R8 mapping file exists and is non-empty."""
    if not mapping_path.is_file():
        raise ValueError(f"R8 mapping file is missing: {mapping_path}")
    size = mapping_path.stat().st_size
    if size <= 0:
        raise ValueError(f"R8 mapping file is empty: {mapping_path}")
    return size


def verify_aab_signature(aab_path: Path, jarsigner: str, *, allow_debug_signer: bool = False) -> str:
    """Verify the AAB JAR signature via ``jarsigner`` and reject Android Debug certificates by default."""
    proc = subprocess.run(
        [jarsigner, "-verify", "-verbose", "-certs", str(aab_path)],
        capture_output=True,
        text=True,
        check=False,
    )
    combined = f"{proc.stdout}\n{proc.stderr}".strip()
    if proc.returncode != 0 or "jar verified." not in proc.stdout:
        raise ValueError(f"jarsigner verification failed for {aab_path}:\n{combined}")

    dns: List[str] = []
    for match in _JARSIGNER_X509_RE.finditer(proc.stdout):
        dn = match.group(1).strip()
        if dn and dn not in dns:
            dns.append(dn)
    if not dns:
        raise ValueError(f"jarsigner did not report a signer certificate DN for {aab_path}:\n{combined}")

    if not allow_debug_signer:
        for dn in dns:
            if "cn=android debug" in dn.lower():
                raise ValueError(f"AAB {aab_path} is signed with an Android Debug certificate ({dn})")

    return dns[0]


def verify_aab_contents(
    aab_path: Path,
    *,
    require_baseline_profile: bool = False,
    require_proguard_map: bool = False,
) -> List[str]:
    """Verify required manifest, native ABIs, Baseline Profile, and R8 map inside ``aab_path``."""
    summary: List[str] = []
    with zipfile.ZipFile(aab_path) as zf:

        def _require_non_empty(entry: str) -> int:
            try:
                info = zf.getinfo(entry)
            except KeyError as exc:
                raise ValueError(f"{aab_path} is missing {entry}") from exc
            if info.file_size <= 0:
                raise ValueError(f"{aab_path} has empty {entry}")
            return info.file_size

        _require_non_empty(AAB_MANIFEST_ENTRY)
        for native_lib in REQUIRED_AAB_NATIVE_LIBS:
            _require_non_empty(native_lib)
        summary.append(
            f"Verified AAB contents: {AAB_MANIFEST_ENTRY} and {len(REQUIRED_AAB_NATIVE_LIBS)} native ABI libraries"
        )

        if require_baseline_profile:
            profile_size = _require_non_empty(AAB_BASELINE_PROFILE_ENTRY)
            summary.append(f"Verified AAB Baseline Profile: {AAB_BASELINE_PROFILE_ENTRY} ({profile_size} bytes)")

        if require_proguard_map:
            map_size = _require_non_empty(AAB_PROGUARD_MAP_ENTRY)
            summary.append(f"Verified AAB R8 mapping: {AAB_PROGUARD_MAP_ENTRY} ({map_size} bytes)")

    return summary


def verify_release_aab(
    aab_path: Path,
    *,
    require_baseline_profile: bool = False,
    require_proguard_map: bool = False,
    allow_debug_signer: bool = False,
    jarsigner: Optional[str] = None,
) -> List[str]:
    """Run all release AAB verification checks and return human-readable status lines."""
    if not aab_path.is_file():
        raise ValueError(f"Release AAB does not exist: {aab_path}")

    summary = verify_aab_contents(
        aab_path,
        require_baseline_profile=require_baseline_profile,
        require_proguard_map=require_proguard_map,
    )
    jarsigner_bin = find_jarsigner(explicit=jarsigner)
    signer_summary = verify_aab_signature(aab_path, jarsigner_bin, allow_debug_signer=allow_debug_signer)
    summary.append(f"Verified release AAB signature: {signer_summary}")
    return summary


def verify_release_apk(
    apk_path: Path,
    *,
    expected_package: str = DEFAULT_EXPECTED_PACKAGE,
    require_baseline_profile: bool = False,
    allow_debug_signer: bool = False,
    mapping_file: Optional[Path] = None,
    aab_path: Optional[Path] = None,
    apksigner: Optional[str] = None,
    aapt2: Optional[str] = None,
    jarsigner: Optional[str] = None,
) -> List[str]:
    """Run all release APK (and optional AAB) verification checks and return status lines."""
    if not apk_path.is_file():
        raise ValueError(f"Release APK does not exist: {apk_path}")

    summary: List[str] = []

    if require_baseline_profile:
        profile_size = verify_baseline_profile(apk_path)
        summary.append(f"Verified packaged Baseline Profile: {BASELINE_PROFILE_ENTRY} ({profile_size} bytes)")

    apksigner_bin = find_build_tool("apksigner", explicit=apksigner)
    signer_summary = verify_signature(apk_path, apksigner_bin, allow_debug_signer=allow_debug_signer)
    summary.append(f"Verified release APK signature: {signer_summary}")

    aapt2_bin = find_build_tool("aapt2", explicit=aapt2)
    manifest = verify_manifest(apk_path, aapt2_bin, expected_package=expected_package)
    exported = [a.name for a in manifest.activities if a.is_exported]
    summary.append(
        f"Verified hardened release manifest: package={manifest.package}, "
        f"debuggable=false, exported_activities={exported}"
    )

    if mapping_file is not None:
        mapping_size = verify_mapping_file(mapping_file)
        summary.append(f"Verified R8 mapping file: {mapping_file} ({mapping_size} bytes)")

    if aab_path is not None:
        summary.extend(
            verify_release_aab(
                aab_path,
                require_baseline_profile=require_baseline_profile,
                require_proguard_map=mapping_file is not None,
                allow_debug_signer=allow_debug_signer,
                jarsigner=jarsigner,
            )
        )

    return summary


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "Verify signature, hardened manifest, baseline profile, and R8 mapping of a release APK (and optional AAB)."
        )
    )
    parser.add_argument("apk", type=Path, help="Path to the built release APK")
    parser.add_argument(
        "--aab",
        type=Path,
        default=None,
        help="Optional path to the built release AAB to verify signature, ABIs, baseline profile, and R8 map.",
    )
    parser.add_argument(
        "--expected-package",
        default=DEFAULT_EXPECTED_PACKAGE,
        help=f"Expected Android applicationId (default: {DEFAULT_EXPECTED_PACKAGE})",
    )
    parser.add_argument(
        "--require-baseline-profile",
        action="store_true",
        help=f"Fail if {BASELINE_PROFILE_ENTRY} (or {AAB_BASELINE_PROFILE_ENTRY} for --aab) is missing or empty",
    )
    parser.add_argument(
        "--allow-debug-signer",
        action="store_true",
        help="Allow an Android Debug signing certificate (for PR releaseE2e test builds only).",
    )
    parser.add_argument(
        "--mapping-file",
        type=Path,
        default=None,
        help="Optional path to R8 mapping.txt to verify exists and is non-empty",
    )
    parser.add_argument("--apksigner", default=None, help="Explicit path to apksigner binary")
    parser.add_argument("--aapt2", default=None, help="Explicit path to aapt2 binary")
    parser.add_argument("--jarsigner", default=None, help="Explicit path to jarsigner binary")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        lines = verify_release_apk(
            args.apk,
            expected_package=args.expected_package,
            require_baseline_profile=args.require_baseline_profile,
            allow_debug_signer=args.allow_debug_signer,
            mapping_file=args.mapping_file,
            aab_path=args.aab,
            apksigner=args.apksigner,
            aapt2=args.aapt2,
            jarsigner=args.jarsigner,
        )
    except (RuntimeError, ValueError, zipfile.BadZipFile) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1

    for line in lines:
        print(line)
    return 0
