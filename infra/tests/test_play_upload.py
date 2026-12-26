"""Unit tests for infra.release.play_upload (Google Play Internal Testing uploader)."""

from __future__ import annotations

import base64
import contextlib
import http.server
import io
import json
import os
import shutil
import subprocess
import tempfile
import threading
import unittest
import urllib.parse
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from unittest import mock

from infra.release import play_upload


def _b64url_decode(segment: str) -> bytes:
    padding = "=" * (-len(segment) % 4)
    return base64.urlsafe_b64decode(segment + padding)


class _MockPlayServer:
    """Local HTTP mock for Google OAuth2 token exchange and Android Publisher API v3."""

    def __init__(
        self,
        *,
        version_code: int = 1441,
        draft_app_mode: bool = False,
        fail_track_status: Optional[int] = None,
        tracks_response: Optional[Dict[str, Any]] = None,
    ) -> None:
        self.version_code = version_code
        self.draft_app_mode = draft_app_mode
        self.fail_track_status = fail_track_status
        self.tracks_response = tracks_response or {"tracks": []}
        self.requests: List[Tuple[str, str, Dict[str, str], bytes]] = []
        self.uploaded_aab_bytes: bytes = b""
        self.track_payloads: List[Dict[str, Any]] = []
        self.committed: bool = False
        self.deleted_edits: List[str] = []
        self.port: int = 0
        self._lock = threading.Lock()
        self._httpd: Optional[http.server.ThreadingHTTPServer] = None
        self._thread: Optional[threading.Thread] = None

    def start(self) -> str:
        owner = self

        class _Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: object) -> None:
                del format, args

            def _read_body(self) -> bytes:
                length = int(self.headers.get("Content-Length") or "0")
                return self.rfile.read(length) if length > 0 else b""

            def _send_json(self, code: int, payload: Dict[str, Any]) -> None:
                raw = json.dumps(payload).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

            def _record(self, method: str, body: bytes) -> None:
                headers = {k.lower(): v for k, v in self.headers.items()}
                with owner._lock:
                    owner.requests.append((method, self.path, headers, body))

            def do_POST(self) -> None:
                body = self._read_body()
                self._record("POST", body)
                if self.path == "/token":
                    form = urllib.parse.parse_qs(body.decode("utf-8"))
                    if form.get("grant_type") != [play_upload.JWT_GRANT_TYPE] or not form.get("assertion"):
                        self._send_json(400, {"error": "invalid_request"})
                        return
                    self._send_json(200, {"access_token": "mock-access-token", "token_type": "Bearer"})
                    return

                if self.headers.get("Authorization") != "Bearer mock-access-token":
                    self._send_json(401, {"error": {"message": "unauthorized"}})
                    return

                if self.path.endswith("/edits"):
                    self._send_json(200, {"id": "edit-42", "expiryTimeSeconds": "9999999999"})
                    return

                if "/edits/edit-42/bundles?uploadType=media" in self.path:
                    owner.uploaded_aab_bytes = body
                    self._send_json(200, {"versionCode": owner.version_code, "sha256": "abc"})
                    return

                if self.path.endswith("/edits/edit-42:commit"):
                    owner.committed = True
                    self._send_json(200, {"id": "edit-42"})
                    return

                self._send_json(404, {"error": {"message": f"unexpected POST {self.path}"}})

            def do_PUT(self) -> None:
                body = self._read_body()
                self._record("PUT", body)
                if self.headers.get("Authorization") != "Bearer mock-access-token":
                    self._send_json(401, {"error": {"message": "unauthorized"}})
                    return

                if "/edits/edit-42/tracks/" in self.path:
                    payload = json.loads(body.decode("utf-8"))
                    owner.track_payloads.append(payload)
                    if owner.fail_track_status is not None:
                        self._send_json(owner.fail_track_status, {"error": {"message": "simulated failure"}})
                        return
                    releases = payload.get("releases") or []
                    req_status = releases[0].get("status") if releases else ""
                    if owner.draft_app_mode and req_status == "completed":
                        self._send_json(
                            400,
                            {
                                "error": {
                                    "code": 400,
                                    "message": "Only releases with status draft may be created on draft app.",
                                }
                            },
                        )
                        return
                    self._send_json(200, payload)
                    return

                self._send_json(404, {"error": {"message": f"unexpected PUT {self.path}"}})

            def do_GET(self) -> None:
                self._record("GET", b"")
                if self.headers.get("Authorization") != "Bearer mock-access-token":
                    self._send_json(401, {"error": {"message": "unauthorized"}})
                    return

                if self.path.endswith("/edits/edit-42/tracks"):
                    if owner.fail_track_status is not None:
                        self._send_json(owner.fail_track_status, {"error": {"message": "simulated failure"}})
                        return
                    self._send_json(200, owner.tracks_response)
                    return

                self._send_json(404, {"error": {"message": f"unexpected GET {self.path}"}})

            def do_DELETE(self) -> None:
                self._record("DELETE", b"")
                if "/edits/" in self.path:
                    owner.deleted_edits.append(self.path.rsplit("/", 1)[-1])
                    self.send_response(204)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                self._send_json(404, {"error": {"message": f"unexpected DELETE {self.path}"}})

        self._httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self.port = int(self._httpd.server_address[1])
        self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
        self._thread.start()
        return f"http://127.0.0.1:{self.port}"

    def stop(self) -> None:
        if self._httpd is not None:
            self._httpd.shutdown()
            self._httpd.server_close()
            self._httpd = None
        if self._thread is not None:
            self._thread.join(timeout=5)
            self._thread = None

    def __enter__(self) -> _MockPlayServer:
        self.base_url = self.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.stop()


class PlayUploadTest(unittest.TestCase):
    private_pem: str
    public_pem: str
    key_tmp: Path

    @classmethod
    def setUpClass(cls) -> None:
        cls.key_tmp = Path(tempfile.mkdtemp(prefix="agentsterm-play-rsa-"))
        priv_path = cls.key_tmp / "rsa_priv.pem"
        pub_path = cls.key_tmp / "rsa_pub.pem"
        subprocess.run(
            ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(priv_path)],
            check=True,
            capture_output=True,
        )
        subprocess.run(
            ["openssl", "pkey", "-in", str(priv_path), "-pubout", "-out", str(pub_path)],
            check=True,
            capture_output=True,
        )
        cls.private_pem = priv_path.read_text(encoding="utf-8")
        cls.public_pem = pub_path.read_text(encoding="utf-8")

    @classmethod
    def tearDownClass(cls) -> None:
        shutil.rmtree(cls.key_tmp, ignore_errors=True)

    def setUp(self) -> None:
        self.tmp = Path(tempfile.mkdtemp(prefix="agentsterm-play-upload-test-"))
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)
        self.aab = self.tmp / "app-release.aab"
        self.aab.write_bytes(b"PK\x03\x04fake-aab-bytes")

    def _service_account_json(self, *, token_uri: str = play_upload.DEFAULT_TOKEN_URI) -> str:
        return json.dumps(
            {
                "type": "service_account",
                "client_email": "play-ci@example.iam.gserviceaccount.com",
                "private_key": self.private_pem,
                "token_uri": token_uri,
            }
        )

    def test_parse_service_account_json_accepts_raw_and_base64_and_rejects_invalid(self) -> None:
        raw = self._service_account_json()
        creds = play_upload.parse_service_account_json(raw)
        self.assertEqual(creds.client_email, "play-ci@example.iam.gserviceaccount.com")
        self.assertIn("BEGIN PRIVATE KEY", creds.private_key)

        b64 = base64.b64encode(raw.encode("utf-8")).decode("ascii")
        creds_b64 = play_upload.parse_service_account_json(f"  {b64[:40]}\n{b64[40:]}  ")
        self.assertEqual(creds_b64, creds)

        with self.assertRaisesRegex(ValueError, "HTTPS required"):
            play_upload.parse_service_account_json(self._service_account_json(token_uri="http://evil.example/token"))

        with self.assertRaisesRegex(ValueError, "client_email"):
            play_upload.parse_service_account_json(json.dumps({"private_key": self.private_pem}))

    def test_create_signed_jwt_verifies_with_openssl_public_key(self) -> None:
        creds = play_upload.parse_service_account_json(self._service_account_json())
        jwt = play_upload.create_signed_jwt(creds, now_epoch=1_700_000_000)
        parts = jwt.split(".")
        self.assertEqual(len(parts), 3)

        header = json.loads(_b64url_decode(parts[0]).decode("utf-8"))
        claims = json.loads(_b64url_decode(parts[1]).decode("utf-8"))
        self.assertEqual(header, {"alg": "RS256", "typ": "JWT"})
        self.assertEqual(claims["iss"], "play-ci@example.iam.gserviceaccount.com")
        self.assertEqual(claims["scope"], play_upload.ANDROID_PUBLISHER_SCOPE)
        self.assertEqual(claims["iat"], 1_700_000_000)
        self.assertEqual(claims["exp"], 1_700_003_600)

        sig_path = self.tmp / "jwt.sig"
        pub_path = self.tmp / "pub.pem"
        sig_path.write_bytes(_b64url_decode(parts[2]))
        pub_path.write_text(self.public_pem, encoding="utf-8")
        verify = subprocess.run(
            ["openssl", "dgst", "-sha256", "-verify", str(pub_path), "-signature", str(sig_path)],
            input=f"{parts[0]}.{parts[1]}".encode("ascii"),
            capture_output=True,
            check=False,
        )
        self.assertEqual(verify.returncode, 0, verify.stderr.decode("utf-8", errors="replace"))

    def test_upload_aab_to_play_internal_happy_path_and_step_summary(self) -> None:
        summary_file = self.tmp / "step-summary.md"
        with _MockPlayServer(version_code=1445) as server:
            sa_json = self._service_account_json(token_uri=f"{server.base_url}/token")
            out = io.StringIO()
            err = io.StringIO()
            with mock.patch.dict(
                os.environ,
                {
                    "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON": sa_json,
                    "RELEASE_TAG": "v0.8.1445-abcdef1",
                    "GITHUB_STEP_SUMMARY": str(summary_file),
                },
                clear=False,
            ), contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
                rc = play_upload.main(
                    [
                        "--aab",
                        str(self.aab),
                        "--track",
                        "internal",
                        "--status",
                        "auto",
                        "--api-base-url",
                        server.base_url,
                    ]
                )

            self.assertEqual(rc, 0, msg=err.getvalue())
            self.assertTrue(server.committed)
            self.assertEqual(server.deleted_edits, [])
            self.assertEqual(server.uploaded_aab_bytes, b"PK\x03\x04fake-aab-bytes")
            self.assertEqual(len(server.track_payloads), 1)
            self.assertEqual(
                server.track_payloads[0],
                {
                    "track": "internal",
                    "releases": [
                        {
                            "name": "v0.8.1445-abcdef1",
                            "versionCodes": ["1445"],
                            "status": "completed",
                        }
                    ],
                },
            )
            self.assertIn("versionCode=1445", out.getvalue())
            self.assertIn("status=completed", out.getvalue())
            summary_text = summary_file.read_text(encoding="utf-8")
            self.assertIn("v0.8.1445-abcdef1", summary_text)
            self.assertIn("`internal`", summary_text)

    def test_upload_auto_status_falls_back_to_draft_on_draft_app(self) -> None:
        with _MockPlayServer(version_code=1446, draft_app_mode=True) as server:
            creds = play_upload.parse_service_account_json(
                self._service_account_json(token_uri=f"{server.base_url}/token")
            )
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                result = play_upload.upload_aab_to_play(
                    self.aab,
                    creds,
                    track="internal",
                    status="auto",
                    release_name="v0.8.1446-1234567",
                    api_base_url=server.base_url,
                )

            self.assertEqual(result.status, "draft")
            self.assertTrue(server.committed)
            self.assertEqual([p["releases"][0]["status"] for p in server.track_payloads], ["completed", "draft"])
            self.assertIn("still in draft state", out.getvalue())

    def test_upload_deletes_uncommitted_edit_on_track_failure(self) -> None:
        with _MockPlayServer(version_code=1447, fail_track_status=500) as server:
            creds = play_upload.parse_service_account_json(
                self._service_account_json(token_uri=f"{server.base_url}/token")
            )
            with self.assertRaises(play_upload.PlayApiError):
                play_upload.upload_aab_to_play(
                    self.aab,
                    creds,
                    track="internal",
                    status="completed",
                    api_base_url=server.base_url,
                )
            self.assertFalse(server.committed)
            self.assertEqual(server.deleted_edits, ["edit-42"])

    def test_main_skip_if_unconfigured_vs_required(self) -> None:
        env = {k: v for k, v in os.environ.items() if k != "GOOGLE_PLAY_SERVICE_ACCOUNT_JSON"}
        out = io.StringIO()
        err = io.StringIO()
        with mock.patch.dict(os.environ, env, clear=True), contextlib.redirect_stdout(out), contextlib.redirect_stderr(
            err
        ):
            rc_skip = play_upload.main(["--aab", str(self.aab), "--skip-if-unconfigured"])
            rc_req = play_upload.main(["--aab", str(self.aab)])

        self.assertEqual(rc_skip, 0)
        self.assertIn("Skipping Google Play 'internal' upload", out.getvalue())
        self.assertEqual(rc_req, 1)
        self.assertIn("GOOGLE_PLAY_SERVICE_ACCOUNT_JSON is required", err.getvalue())

    def test_list_active_play_releases_reads_all_tracks_and_deletes_edit(self) -> None:
        tracks_payload = {
            "tracks": [
                {
                    "track": "internal",
                    "releases": [
                        {
                            "name": "v0.8.1445-abcdef1",
                            "status": "completed",
                            "versionCodes": ["1445"],
                        }
                    ],
                },
                {
                    "track": "beta",
                    "releases": [
                        {
                            "name": "v0.8.1440-1111111",
                            "status": "inProgress",
                            "versionCodes": ["1440", "1439"],
                        }
                    ],
                },
                {
                    "track": "production",
                    "releases": [
                        {
                            "name": "v0.8.1400-0000000",
                            "status": "completed",
                            "versionCodes": ["1400"],
                        }
                    ],
                },
            ]
        }
        with _MockPlayServer(tracks_response=tracks_payload) as server:
            creds = play_upload.parse_service_account_json(
                self._service_account_json(token_uri=f"{server.base_url}/token")
            )
            releases = play_upload.list_active_play_releases(creds, api_base_url=server.base_url)
            self.assertFalse(server.committed)
            self.assertEqual(server.deleted_edits, ["edit-42"])

        self.assertEqual(len(releases), 3)
        names, vcs = play_upload.extract_protected_play_refs(releases)
        self.assertEqual(names, frozenset({"v0.8.1445-abcdef1", "v0.8.1440-1111111", "v0.8.1400-0000000"}))
        self.assertEqual(vcs, frozenset({1445, 1440, 1439, 1400}))


if __name__ == "__main__":
    unittest.main()
