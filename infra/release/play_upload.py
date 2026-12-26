"""Upload a signed Android App Bundle (.aab) to Google Play via Android Publisher API v3.

Uses only the Python standard library and the system ``openssl`` CLI (for RS256 OAuth2 service
account JWT signing) so CI runs with zero third-party pip or GitHub Action dependencies.
"""

from __future__ import annotations

import argparse
import base64
import binascii
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Mapping, Optional, Sequence, Tuple

DEFAULT_PACKAGE_NAME = "com.appevol.agentsterm"
DEFAULT_TRACK = "internal"
DEFAULT_API_BASE_URL = "https://androidpublisher.googleapis.com"
DEFAULT_TOKEN_URI = "https://oauth2.googleapis.com/token"
ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
JWT_GRANT_TYPE = "urn:ietf:params:oauth:grant-type:jwt-bearer"
JWT_LIFETIME_SECONDS = 3600
DEFAULT_HTTP_TIMEOUT_SECONDS = 300.0
DEFAULT_SERVICE_ACCOUNT_ENV = "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON"


@dataclass(frozen=True)
class ServiceAccountCredentials:
    """Validated Google Cloud service account key fields."""

    client_email: str
    private_key: str
    token_uri: str = DEFAULT_TOKEN_URI


@dataclass(frozen=True)
class PlayUploadResult:
    """Result returned after committing a Google Play edit."""

    package_name: str
    track: str
    status: str
    version_code: int
    release_name: str
    edit_id: str


@dataclass(frozen=True)
class ActivePlayRelease:
    """Release currently present on a Google Play track (any status)."""

    track: str
    release_name: str
    status: str
    version_codes: Tuple[int, ...]


class PlayApiError(RuntimeError):
    """Structured error returned by the Google OAuth2 or Android Publisher HTTP API."""

    def __init__(self, status: int, message: str, body: str = "") -> None:
        super().__init__(message)
        self.status = status
        self.body = body


def _b64url_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _validate_endpoint_url(url: str, *, label: str) -> str:
    parsed = urllib.parse.urlparse(url)
    host = (parsed.hostname or "").lower()
    if parsed.scheme == "https" and host:
        return url.rstrip("/")
    if parsed.scheme == "http" and host in ("127.0.0.1", "localhost", "::1"):
        return url.rstrip("/")
    raise ValueError(f"Refusing insecure {label} URL (HTTPS required): {url!r}")


def parse_service_account_json(raw: str) -> ServiceAccountCredentials:
    """Parse a raw or base64-encoded Google Cloud service account JSON string."""
    text = raw.strip()
    if not text:
        raise ValueError("Google Play service account JSON is empty")

    if not text.startswith("{"):
        compact = "".join(text.split())
        try:
            decoded = base64.b64decode(compact, validate=True).decode("utf-8")
        except (binascii.Error, UnicodeDecodeError) as exc:
            raise ValueError(f"Service account secret is neither valid JSON nor base64-encoded JSON: {exc}") from exc
        text = decoded.strip()

    try:
        payload = json.loads(text)
    except json.JSONDecodeError as exc:
        raise ValueError(f"Invalid Google Play service account JSON: {exc}") from exc

    if not isinstance(payload, dict):
        raise ValueError("Google Play service account JSON must be an object")

    client_email = str(payload.get("client_email") or "").strip()
    if not client_email or "@" not in client_email:
        raise ValueError("Service account JSON is missing a valid 'client_email'")

    private_key = str(payload.get("private_key") or "").strip()
    if "\\n" in private_key and "\n" not in private_key:
        private_key = private_key.replace("\\n", "\n")
    if "BEGIN" not in private_key or "PRIVATE KEY" not in private_key:
        raise ValueError("Service account JSON is missing a PEM 'private_key'")
    if not private_key.endswith("\n"):
        private_key += "\n"

    token_uri = str(payload.get("token_uri") or DEFAULT_TOKEN_URI).strip() or DEFAULT_TOKEN_URI
    _validate_endpoint_url(token_uri, label="OAuth token_uri")

    return ServiceAccountCredentials(
        client_email=client_email,
        private_key=private_key,
        token_uri=token_uri,
    )


def _write_secret_file(directory: Path, name: str, data: bytes) -> Path:
    path = directory / name
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, data)
    finally:
        os.close(fd)
    return path


def create_signed_jwt(
    creds: ServiceAccountCredentials,
    *,
    scope: str = ANDROID_PUBLISHER_SCOPE,
    now_epoch: Optional[int] = None,
    token_uri_override: Optional[str] = None,
) -> str:
    """Create an RS256-signed OAuth2 JWT assertion using the system ``openssl`` CLI."""
    issued_at = int(time.time()) if now_epoch is None else int(now_epoch)
    audience = _validate_endpoint_url(token_uri_override or creds.token_uri, label="OAuth token_uri")
    header = {"alg": "RS256", "typ": "JWT"}
    claims = {
        "iss": creds.client_email,
        "scope": scope,
        "aud": audience,
        "iat": issued_at,
        "exp": issued_at + JWT_LIFETIME_SECONDS,
    }
    header_b64 = _b64url_encode(json.dumps(header, separators=(",", ":")).encode("utf-8"))
    claims_b64 = _b64url_encode(json.dumps(claims, separators=(",", ":")).encode("utf-8"))
    signing_input = f"{header_b64}.{claims_b64}".encode("ascii")

    with tempfile.TemporaryDirectory(prefix="agentsterm-play-jwt-") as tmp_dir:
        key_path = _write_secret_file(Path(tmp_dir), "sa.pem", creds.private_key.encode("utf-8"))
        proc = subprocess.run(
            ["openssl", "dgst", "-sha256", "-sign", str(key_path)],
            input=signing_input,
            capture_output=True,
            check=False,
        )
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace").strip()
            raise RuntimeError(f"openssl RS256 JWT signing failed (rc={proc.returncode}): {err}")
        signature_b64 = _b64url_encode(proc.stdout)

    return f"{header_b64}.{claims_b64}.{signature_b64}"


def _http_request(
    method: str,
    url: str,
    *,
    headers: Mapping[str, str],
    body: Optional[bytes] = None,
    timeout: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
) -> Tuple[int, bytes]:
    req_headers = dict(headers)
    if body is not None and "Content-Length" not in req_headers:
        req_headers["Content-Length"] = str(len(body))
    req = urllib.request.Request(url, data=body, headers=req_headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return int(resp.status), resp.read()
    except urllib.error.HTTPError as exc:
        try:
            err_body = exc.read().decode("utf-8", errors="replace").strip()
        finally:
            exc.close()
        raise PlayApiError(
            int(exc.code),
            f"HTTP {exc.code} for {method} {url}: {err_body or exc.reason}",
            body=err_body,
        ) from exc
    except urllib.error.URLError as exc:
        raise RuntimeError(f"Network error for {method} {url}: {exc.reason}") from exc


def _parse_json_response(raw: bytes, *, context: str) -> Dict[str, Any]:
    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise RuntimeError(f"Invalid JSON response from {context}: {exc}") from exc
    if not isinstance(parsed, dict):
        raise RuntimeError(f"Expected JSON object from {context}")
    return parsed


def fetch_access_token(
    creds: ServiceAccountCredentials,
    *,
    token_uri_override: Optional[str] = None,
    timeout: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
) -> str:
    """Exchange a signed service-account JWT for an OAuth2 Bearer access token."""
    token_uri = _validate_endpoint_url(token_uri_override or creds.token_uri, label="OAuth token_uri")
    assertion = create_signed_jwt(creds, token_uri_override=token_uri)
    form_body = urllib.parse.urlencode(
        {
            "grant_type": JWT_GRANT_TYPE,
            "assertion": assertion,
        }
    ).encode("utf-8")
    _, raw = _http_request(
        "POST",
        token_uri,
        headers={"Content-Type": "application/x-www-form-urlencoded"},
        body=form_body,
        timeout=timeout,
    )
    payload = _parse_json_response(raw, context="OAuth2 token endpoint")
    token = str(payload.get("access_token") or "").strip()
    if not token:
        raise RuntimeError("OAuth2 token response did not include 'access_token'")
    return token


def _is_draft_app_error(err: PlayApiError) -> bool:
    if err.status != 400:
        return False
    lowered = f"{err} {err.body}".lower()
    return "draft app" in lowered or "status draft" in lowered or "status 'draft'" in lowered


def upload_aab_to_play(
    aab_path: Path,
    creds: ServiceAccountCredentials,
    *,
    package_name: str = DEFAULT_PACKAGE_NAME,
    track: str = DEFAULT_TRACK,
    status: str = "auto",
    release_name: Optional[str] = None,
    api_base_url: str = DEFAULT_API_BASE_URL,
    token_uri_override: Optional[str] = None,
    timeout: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
) -> PlayUploadResult:
    """Upload ``aab_path`` to Google Play and assign it to ``track``."""
    if not aab_path.is_file():
        raise ValueError(f"AAB file does not exist: {aab_path}")
    aab_bytes = aab_path.read_bytes()
    if not aab_bytes:
        raise ValueError(f"AAB file is empty: {aab_path}")
    if status not in ("auto", "completed", "draft"):
        raise ValueError(f"Unsupported Play release status {status!r} (expected auto, completed, or draft)")

    base_root = _validate_endpoint_url(api_base_url, label="Google Play API")
    quoted_pkg = urllib.parse.quote(package_name, safe="")
    quoted_track = urllib.parse.quote(track, safe="")
    edits_base = f"{base_root}/androidpublisher/v3/applications/{quoted_pkg}/edits"
    upload_base = f"{base_root}/upload/androidpublisher/v3/applications/{quoted_pkg}/edits"

    access_token = fetch_access_token(creds, token_uri_override=token_uri_override, timeout=timeout)
    auth_headers = {"Authorization": f"Bearer {access_token}"}

    _, edit_raw = _http_request(
        "POST",
        edits_base,
        headers={**auth_headers, "Content-Type": "application/json"},
        body=b"{}",
        timeout=timeout,
    )
    edit_id = str(_parse_json_response(edit_raw, context="Play edits.insert").get("id") or "").strip()
    if not edit_id:
        raise RuntimeError("Play edits.insert response did not include an edit 'id'")
    quoted_edit = urllib.parse.quote(edit_id, safe="")

    committed = False
    try:
        _, bundle_raw = _http_request(
            "POST",
            f"{upload_base}/{quoted_edit}/bundles?uploadType=media",
            headers={**auth_headers, "Content-Type": "application/octet-stream"},
            body=aab_bytes,
            timeout=timeout,
        )
        bundle_payload = _parse_json_response(bundle_raw, context="Play bundles.upload")
        raw_vc = bundle_payload.get("versionCode")
        if raw_vc is None:
            raise RuntimeError("Play bundles.upload response did not include 'versionCode'")
        version_code = int(raw_vc)

        effective_name = (release_name or "").strip() or f"build-{version_code}"
        requested_status = "completed" if status == "auto" else status

        def _update_track(release_status: str) -> None:
            track_body = json.dumps(
                {
                    "track": track,
                    "releases": [
                        {
                            "name": effective_name,
                            "versionCodes": [str(version_code)],
                            "status": release_status,
                        }
                    ],
                }
            ).encode("utf-8")
            _http_request(
                "PUT",
                f"{edits_base}/{quoted_edit}/tracks/{quoted_track}",
                headers={**auth_headers, "Content-Type": "application/json"},
                body=track_body,
                timeout=timeout,
            )

        effective_status = requested_status
        try:
            _update_track(requested_status)
        except PlayApiError as exc:
            if status == "auto" and _is_draft_app_error(exc):
                print(
                    "Google Play reports this app is still in draft state; "
                    f"retrying '{track}' track release with status='draft'.",
                    flush=True,
                )
                effective_status = "draft"
                _update_track("draft")
            else:
                raise

        _http_request(
            "POST",
            f"{edits_base}/{quoted_edit}:commit",
            headers=auth_headers,
            body=b"",
            timeout=timeout,
        )
        committed = True
        return PlayUploadResult(
            package_name=package_name,
            track=track,
            status=effective_status,
            version_code=version_code,
            release_name=effective_name,
            edit_id=edit_id,
        )
    finally:
        if not committed:
            try:
                _http_request(
                    "DELETE",
                    f"{edits_base}/{quoted_edit}",
                    headers=auth_headers,
                    body=None,
                    timeout=min(timeout, 30.0),
                )
            except (PlayApiError, RuntimeError):
                pass


def list_active_play_releases(
    creds: ServiceAccountCredentials,
    *,
    package_name: str = DEFAULT_PACKAGE_NAME,
    api_base_url: str = DEFAULT_API_BASE_URL,
    token_uri_override: Optional[str] = None,
    timeout: float = DEFAULT_HTTP_TIMEOUT_SECONDS,
) -> List[ActivePlayRelease]:
    """Query Google Play tracks and return all releases currently assigned to any track.

    Creates a temporary read-only edit, reads ``edits.tracks.list``, and deletes the edit
    in a ``finally`` block without committing any changes.
    """
    base_root = _validate_endpoint_url(api_base_url, label="Google Play API")
    quoted_pkg = urllib.parse.quote(package_name, safe="")
    edits_base = f"{base_root}/androidpublisher/v3/applications/{quoted_pkg}/edits"

    access_token = fetch_access_token(creds, token_uri_override=token_uri_override, timeout=timeout)
    auth_headers = {"Authorization": f"Bearer {access_token}"}

    _, edit_raw = _http_request(
        "POST",
        edits_base,
        headers={**auth_headers, "Content-Type": "application/json"},
        body=b"{}",
        timeout=timeout,
    )
    edit_id = str(_parse_json_response(edit_raw, context="Play edits.insert").get("id") or "").strip()
    if not edit_id:
        raise RuntimeError("Play edits.insert response did not include an edit 'id'")
    quoted_edit = urllib.parse.quote(edit_id, safe="")

    try:
        _, tracks_raw = _http_request(
            "GET",
            f"{edits_base}/{quoted_edit}/tracks",
            headers=auth_headers,
            body=None,
            timeout=timeout,
        )
        payload = _parse_json_response(tracks_raw, context="Play edits.tracks.list")
        tracks = payload.get("tracks")
        results: List[ActivePlayRelease] = []
        for entry in tracks if isinstance(tracks, list) else []:
            if not isinstance(entry, dict):
                continue
            track_name = str(entry.get("track") or "").strip()
            releases = entry.get("releases")
            for rel in releases if isinstance(releases, list) else []:
                if not isinstance(rel, dict):
                    continue
                rel_name = str(rel.get("name") or "").strip()
                rel_status = str(rel.get("status") or "").strip()
                raw_vcs = rel.get("versionCodes")
                version_codes: List[int] = []
                for vc in raw_vcs if isinstance(raw_vcs, list) else []:
                    try:
                        version_codes.append(int(str(vc).strip()))
                    except ValueError:
                        continue
                if version_codes or rel_name:
                    results.append(
                        ActivePlayRelease(
                            track=track_name,
                            release_name=rel_name,
                            status=rel_status,
                            version_codes=tuple(version_codes),
                        )
                    )
        return results
    finally:
        try:
            _http_request(
                "DELETE",
                f"{edits_base}/{quoted_edit}",
                headers=auth_headers,
                body=None,
                timeout=min(timeout, 30.0),
            )
        except (PlayApiError, RuntimeError):
            pass


def extract_protected_play_refs(
    releases: Sequence[ActivePlayRelease],
) -> Tuple[frozenset[str], frozenset[int]]:
    """Return ``(release_names, version_codes)`` referenced by active Google Play tracks."""
    names = frozenset(rel.release_name.strip() for rel in releases if rel.release_name.strip())
    version_codes = frozenset(vc for rel in releases for vc in rel.version_codes)
    return names, version_codes


def _append_step_summary(result: PlayUploadResult, env: Mapping[str, str]) -> None:
    summary_path = env.get("GITHUB_STEP_SUMMARY", "").strip()
    if not summary_path:
        return
    lines = [
        "### Google Play Upload",
        "",
        f"- **Package:** `{result.package_name}`",
        f"- **Track:** `{result.track}`",
        f"- **Release:** `{result.release_name}` (`versionCode={result.version_code}`)",
        f"- **Status:** `{result.status}`",
        "",
    ]
    with Path(summary_path).open("a", encoding="utf-8") as fh:
        fh.write("\n".join(lines))


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Upload a signed Android App Bundle (.aab) to Google Play (default: internal track)."
    )
    parser.add_argument(
        "--aab",
        type=Path,
        default=Path("dist/app-release.aab"),
        help="Path to the signed release .aab (default: dist/app-release.aab)",
    )
    parser.add_argument(
        "--package-name",
        default=DEFAULT_PACKAGE_NAME,
        help=f"Android applicationId (default: {DEFAULT_PACKAGE_NAME})",
    )
    parser.add_argument(
        "--track",
        default=DEFAULT_TRACK,
        help=f"Google Play track name (default: {DEFAULT_TRACK})",
    )
    parser.add_argument(
        "--status",
        choices=("auto", "completed", "draft"),
        default="auto",
        help="Release status ('auto' tries 'completed' and falls back to 'draft' on draft apps)",
    )
    parser.add_argument(
        "--release-name",
        default=None,
        help="Release name displayed in Play Console (defaults to RELEASE_TAG env or build-<versionCode>)",
    )
    parser.add_argument(
        "--service-account-env",
        default=DEFAULT_SERVICE_ACCOUNT_ENV,
        help=f"Environment variable holding service account JSON (default: {DEFAULT_SERVICE_ACCOUNT_ENV})",
    )
    parser.add_argument(
        "--service-account-file",
        type=Path,
        default=None,
        help="Optional path to service account JSON file (overrides --service-account-env)",
    )
    parser.add_argument(
        "--skip-if-unconfigured",
        action="store_true",
        help="Exit 0 with a notice if the service account secret is not set.",
    )
    parser.add_argument(
        "--api-base-url",
        default=DEFAULT_API_BASE_URL,
        help=argparse.SUPPRESS,
    )
    parser.add_argument(
        "--token-url",
        default=None,
        help=argparse.SUPPRESS,
    )
    parser.add_argument(
        "--timeout",
        type=float,
        default=DEFAULT_HTTP_TIMEOUT_SECONDS,
        help=f"HTTP timeout per request in seconds (default: {int(DEFAULT_HTTP_TIMEOUT_SECONDS)})",
    )
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_parser().parse_args(list(argv) if argv is not None else None)
    env = os.environ

    if args.service_account_file is not None:
        try:
            raw_json = args.service_account_file.read_text(encoding="utf-8")
        except OSError as exc:
            print(f"ERROR: Could not read service account file {args.service_account_file}: {exc}", file=sys.stderr)
            return 1
    else:
        raw_json = env.get(args.service_account_env, "")
        if not raw_json.strip():
            if args.skip_if_unconfigured:
                print(
                    f"Skipping Google Play '{args.track}' upload: {args.service_account_env} is not configured "
                    "in the release-signing GitHub Environment (see docs/development.md).",
                    flush=True,
                )
                return 0
            print(
                f"ERROR: {args.service_account_env} is required (configure it in the release-signing "
                "GitHub Environment or pass --service-account-file).",
                file=sys.stderr,
            )
            return 1

    release_name = args.release_name or env.get("RELEASE_TAG", "").strip() or None
    try:
        creds = parse_service_account_json(raw_json)
        result = upload_aab_to_play(
            args.aab,
            creds,
            package_name=args.package_name,
            track=args.track,
            status=args.status,
            release_name=release_name,
            api_base_url=args.api_base_url,
            token_uri_override=args.token_url,
            timeout=args.timeout,
        )
    except (ValueError, RuntimeError, OSError) as exc:
        print(f"ERROR: Google Play upload failed: {exc}", file=sys.stderr)
        return 1

    print(
        f"Uploaded {args.aab} to Google Play '{result.track}' track for {result.package_name} "
        f"(release={result.release_name}, versionCode={result.version_code}, status={result.status}, "
        f"editId={result.edit_id}).",
        flush=True,
    )
    _append_step_summary(result, env)
    return 0
