"""Shared harness for the multi-distro Linux Docker VM end-to-end test suite.

Provides:
- `DistroProfile` and `DISTRO_PROFILES` for the 7 supported Linux VM targets
- `MinimalWsClient` (stdlib-only RFC 6455 text WebSocket client with `permessage-deflate`)
- `build_rust_bootstrap_command` matching the production POSIX bootstrap script
- `BaseDockerVmTest` managing a Docker VM container, SSH/exec helpers, and REST API helpers
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.error
import urllib.parse
import urllib.request
import zlib
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
REPO_ROOT = SCRIPT_DIR.parents[1]
START_VM_SCRIPT = SCRIPT_DIR / "start_vm.sh"
COLLECT_TRACES_SCRIPT = SCRIPT_DIR / "collect_traces.sh"
PAIRING_URI_RE = re.compile(r"agentsterm://connect\?[^\s\"'`<>)\]]+", re.IGNORECASE)
ISO_TS_RE = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z \[(?:INFO|WARN|ERROR)\]")

# Minimal valid 1x1 transparent PNG for screenshot / debug-dump tests.
TINY_PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="


@dataclass(frozen=True)
class DistroProfile:
    target: str
    expect_no_git: bool
    expect_no_python: bool
    expect_no_curl: bool
    # True=must install @reboot, False=must fall back cleanly, None=either ok
    expect_cron: Optional[bool]
    expect_musl: bool
    # Whether the image has TigerVNC's Xvnc, which the virtual desktop needs.
    has_xvnc: bool = False


DISTRO_PROFILES: Dict[str, DistroProfile] = {
    "vm-ubuntu-2404": DistroProfile("vm-ubuntu-2404", True, True, False, True, False, has_xvnc=True),
    "vm-ubuntu-2204": DistroProfile("vm-ubuntu-2204", True, True, False, True, False),
    "vm-debian-12": DistroProfile("vm-debian-12", True, True, True, True, False, has_xvnc=True),
    "vm-almalinux-9": DistroProfile("vm-almalinux-9", True, False, False, True, False),
    "vm-fedora-41": DistroProfile("vm-fedora-41", True, True, False, False, False, has_xvnc=True),
    "vm-amazonlinux-2023": DistroProfile("vm-amazonlinux-2023", True, False, False, False, False),
    "vm-alpine-321": DistroProfile("vm-alpine-321", True, True, True, None, True, has_xvnc=True),
}

SELECTED_TARGET = os.environ.get("E2E_VM_TARGET", "").strip()
# Host folder that receives Perfetto traces of the daemons under test (set in CI).
TRACE_DIR = os.environ.get("E2E_TRACE_DIR", "").strip()


def selected_linux_target() -> str:
    if SELECTED_TARGET and SELECTED_TARGET in DISTRO_PROFILES:
        return SELECTED_TARGET
    return "vm-ubuntu-2404"


def free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


class MinimalWsClient:
    """Minimal RFC 6455 text WebSocket client using only Python stdlib."""

    def __init__(
        self,
        host: str,
        port: int,
        path: str,
        token: Optional[str] = None,
        permessage_deflate: bool = False,
    ) -> None:
        self.sock = socket.create_connection((host, port), timeout=15)
        self.sock.settimeout(15)
        key = base64.b64encode(os.urandom(16)).decode("ascii")
        headers = [
            f"GET {path} HTTP/1.1",
            f"Host: {host}:{port}",
            "Upgrade: websocket",
            "Connection: Upgrade",
            f"Sec-WebSocket-Key: {key}",
            "Sec-WebSocket-Version: 13",
        ]
        if permessage_deflate:
            headers.append("Sec-WebSocket-Extensions: permessage-deflate")
        if token is not None:
            headers.append(f"Authorization: Bearer {token}")
        req = "\r\n".join(headers) + "\r\n\r\n"
        self.sock.sendall(req.encode("ascii"))
        buf = b""
        while b"\r\n\r\n" not in buf:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("WebSocket handshake closed early")
            buf += chunk
        header_raw, self._buf = buf.split(b"\r\n\r\n", 1)
        header_lines = header_raw.decode("latin1").split("\r\n")
        status_line = header_lines[0]
        if "101" not in status_line:
            self.sock.close()
            raise ConnectionError(f"WebSocket handshake failed: {status_line}")
        expected_accept = base64.b64encode(
            hashlib.sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode("ascii")).digest()
        ).decode("ascii")
        if expected_accept.encode("ascii") not in header_raw:
            self.sock.close()
            raise ConnectionError("Invalid Sec-WebSocket-Accept")
        self.negotiated_extensions: Optional[str] = None
        for line in header_lines[1:]:
            if ":" in line:
                name, value = line.split(":", 1)
                if name.strip().lower() == "sec-websocket-extensions":
                    self.negotiated_extensions = value.strip()
                    break
        self._inflater = (
            zlib.decompressobj(-zlib.MAX_WBITS)
            if self.negotiated_extensions and "permessage-deflate" in self.negotiated_extensions
            else None
        )
        self.last_frame_compressed = False

    def _read_exact(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self.sock.recv(max(4096, n - len(self._buf)))
            if not chunk:
                raise ConnectionError("WebSocket closed")
            self._buf += chunk
        out = self._buf[:n]
        self._buf = self._buf[n:]
        return out

    def send_text(self, text: str) -> None:
        payload = text.encode("utf-8")
        mask = os.urandom(4)
        header = bytearray([0x81])
        length = len(payload)
        if length < 126:
            header.append(0x80 | length)
        elif length < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", length))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack("!Q", length))
        header.extend(mask)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def send_json(self, obj: Dict[str, Any]) -> None:
        self.send_text(json.dumps(obj))

    def recv_json(self, timeout: float = 15.0) -> Dict[str, Any]:
        self.sock.settimeout(timeout)
        while True:
            b0, b1 = self._read_exact(2)
            rsv1 = bool(b0 & 0x40)
            opcode = b0 & 0x0F
            masked = bool(b1 & 0x80)
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            mask = self._read_exact(4) if masked else None
            payload = self._read_exact(length)
            if mask:
                payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
            if opcode == 0x9:
                self._send_pong(payload)
                continue
            if opcode == 0xA:
                continue
            if opcode == 0x8:
                raise ConnectionError("WebSocket closed by server")
            if opcode == 0x1:
                self.last_frame_compressed = rsv1
                if rsv1:
                    if self._inflater is None:
                        raise ConnectionError("Received compressed frame without permessage-deflate")
                    payload = self._inflater.decompress(payload + b"\x00\x00\xff\xff")
                return json.loads(payload.decode("utf-8"))

    def send_binary(self, payload: bytes) -> None:
        """Sends one short binary message."""
        assert len(payload) < 126
        mask = os.urandom(4)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes([0x82, 0x80 | len(payload)]) + mask + masked)

    def recv_binary(self, timeout: float = 15.0) -> Optional[bytes]:
        """Returns the next binary message, or None when the server closes the connection.

        Raises `socket.timeout` when nothing arrives in time.
        """
        self.sock.settimeout(timeout)
        while True:
            b0, b1 = self._read_exact(2)
            opcode = b0 & 0x0F
            length = b1 & 0x7F
            if length == 126:
                length = struct.unpack("!H", self._read_exact(2))[0]
            elif length == 127:
                length = struct.unpack("!Q", self._read_exact(8))[0]
            payload = self._read_exact(length)
            if opcode == 0x9:
                self._send_pong(payload)
            elif opcode == 0x8:
                return None
            elif opcode == 0x2:
                return payload

    def recv_until(self, predicate: Any, timeout: float = 10.0) -> Dict[str, Any]:
        deadline = time.time() + timeout
        while time.time() < deadline:
            remaining = max(0.2, deadline - time.time())
            ev = self.recv_json(timeout=remaining)
            if predicate(ev):
                return ev
        raise AssertionError("Timed out waiting for matching WebSocket event")

    def _send_pong(self, payload: bytes) -> None:
        mask = os.urandom(4)
        header = bytearray([0x8A, 0x80 | len(payload)]) + bytearray(mask)
        masked = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
        self.sock.sendall(bytes(header) + masked)

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def _default_signing_pubkey_spki_b64() -> str:
    pub_file = REPO_ROOT / "daemon" / "src" / "release_signing.pub"
    return "".join(
        line.strip()
        for line in pub_file.read_text(encoding="utf-8").splitlines()
        if line.strip() and not line.strip().startswith("-----")
    )


def build_rust_bootstrap_command(
    daemon_port: int,
    release_base_url: str = "https://github.com/AppEvol/agents-term/releases/latest/download",
    env_override: Optional[Dict[str, str]] = None,
    expected_build_hash: str = "",
) -> str:
    """Matches the production POSIX bootstrap command from SshBootstrapModels.kt."""
    env_exports = ""
    if env_override:
        for k, v in env_override.items():
            env_exports += f'export {k}="{v}"\n'
    default_pubkey = _default_signing_pubkey_spki_b64()
    # Long embedded shell lines match the production bootstrap template verbatim.
    script = f"""[ -f "$HOME/.profile" ] && command . "$HOME/.profile" >/dev/null 2>&1 || true
set -eu
{env_exports}APP_HOME="${{AGENTSTERM_HOME:-$HOME/.agents-term}}"
export PATH="$APP_HOME/bin:$HOME/.local/bin:$HOME/.npm-global/bin:$HOME/.cargo/bin:/usr/local/bin:$PATH"
export FORCE_COLOR=0
DEFAULT_RELEASE_SIGNING_PUBKEY="{default_pubkey}"
BASE_URL="${{AGENTSTERM_RELEASE_BASE_URL:-{release_base_url}}}"
EXPECTED_BUILD_HASH="{expected_build_hash}"
ALLOW_INSECURE_HTTP="${{AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE:-0}}"
TEST_SIGNING_PUBKEY="${{AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY:-}}"
BIN_DIR="${{AGENTSTERM_BIN_DIR:-$APP_HOME/bin}}"
BIN_PATH="$BIN_DIR/agentsterm-daemon"
die() {{ code="$1"; shift; printf 'ERROR: %s\\n' "$*" >&2; exit "$code"; }}
OS=$(uname -s)
[ "$OS" = "Linux" ] || die 3 "Unsupported OS: $OS"
RAW_ARCH=$(uname -m)
case "$RAW_ARCH" in
  x86_64|amd64) ARCH="x86_64" ;;
  aarch64|arm64) ARCH="aarch64" ;;
  *) die 3 "Unsupported arch: $RAW_ARCH" ;;
esac
IS_LOOPBACK_HTTP=0
validate_release_url() {{
  url="${{1%/}}"
  case "$url" in
    ""|-*|*[!A-Za-z0-9._:/\\[\\]+=-]*) die 3 "Invalid release base URL: $1" ;;
  esac
  case "$url" in
    https://?*)
      rest="${{url#https://}}"
      auth="${{rest%%/*}}"
      case "$auth" in ""|*@*) die 3 "Invalid HTTPS release base URL: $1" ;; esac
      ;;
    http://?*)
      [ "$ALLOW_INSECURE_HTTP" = "1" ] || die 3 "Insecure HTTP release base URL rejected ($1): HTTPS is required."
      rest="${{url#http://}}"
      auth="${{rest%%/*}}"
      case "$auth" in
        127.0.0.1|localhost|\\[::1\\]) ;;
        127.0.0.1:*|localhost:*|\\[::1\\]:*)
          port="${{auth##*:}}"
          case "$port" in ""|0|*[!0-9]*) die 3 "Invalid loopback HTTP release base URL: $1" ;; esac
          ;;
        *) die 3 "Insecure HTTP release base URL is only allowed for loopback hosts: $1" ;;
      esac
      IS_LOOPBACK_HTTP=1
      ;;
    *) die 3 "Unsupported release base URL ($1): HTTPS is required." ;;
  esac
}}
validate_release_url "$BASE_URL"
BASE_URL="${{BASE_URL%/}}"
PUBKEY_SPKI_B64="$DEFAULT_RELEASE_SIGNING_PUBKEY"
if [ -n "$TEST_SIGNING_PUBKEY" ]; then
  [ "$IS_LOOPBACK_HTTP" = "1" ] || die 3 "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY is only allowed in loopback HTTP test mode."
  PUBKEY_SPKI_B64=$(printf '%s' "$TEST_SIGNING_PUBKEY" | tr -d ' \\t\\r\\n')
fi
ASSET="agentsterm-daemon-linux-$ARCH"
BIN_URL="$BASE_URL/$ASSET"
SHA_URL="$BIN_URL.sha256"
SIG_URL="$SHA_URL.sig"
fetch() {{
  if command -v curl >/dev/null 2>&1; then
    case "$1" in
      https://*) curl -fsSL --proto =https --proto-redir =https --retry 3 -o "$2" -- "$1" ;;
      *) curl -fsSL --proto =http,https --proto-redir =http,https --retry 3 -o "$2" -- "$1" ;;
    esac
  elif command -v wget >/dev/null 2>&1; then
    wget -qO "$2" -- "$1"
  else
    die 3 "Neither curl nor wget found."
  fi
}}
sha256_of() {{
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{{print $1}}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{{print $1}}'
  else
    die 3 "Neither sha256sum nor shasum found."
  fi
}}
verify_sig() {{
  if command -v openssl >/dev/null 2>&1; then
    fetch "$SIG_URL" "$TMP_DIR/checksum.sha256.sig" || die 3 "Failed to download Ed25519 signature from $SIG_URL"
    printf '%s\\n%s\\n%s\\n' '-----BEGIN PUBLIC KEY-----' "$PUBKEY_SPKI_B64" '-----END PUBLIC KEY-----' > "$TMP_DIR/release.pub.pem"
    {{ printf 'agentsterm-release-sha256-v1\\n'; cat "$1"; }} > "$TMP_DIR/checksum.payload"
    tr -d ' \\t\\r\\n' < "$TMP_DIR/checksum.sha256.sig" | openssl base64 -d -A > "$TMP_DIR/checksum.sig.bin" 2>/dev/null || die 3 "Invalid base64 Ed25519 signature"
    openssl pkeyutl -verify -pubin -inkey "$TMP_DIR/release.pub.pem" -rawin -in "$TMP_DIR/checksum.payload" -sigfile "$TMP_DIR/checksum.sig.bin" >/dev/null 2>&1 || die 3 "Ed25519 signature verification failed for $SHA_URL"
  fi
}}
verify_build_hash() {{
  if [ -n "$EXPECTED_BUILD_HASH" ]; then
    LC_ALL=C grep -Fq -- "AGENTSTERM_BUILD_HASH_V1:$EXPECTED_BUILD_HASH:END" "$1" || die 3 "Daemon binary build hash marker did not match expected hash $EXPECTED_BUILD_HASH."
  fi
}}
mkdir -p "$APP_HOME" "$APP_HOME/tmp" "$BIN_DIR"
chmod 700 "$APP_HOME" "$APP_HOME/tmp" 2>/dev/null || true
TMP_DIR=$(mktemp -d "$APP_HOME/tmp/agentsterm-dl.XXXXXX")
chmod 700 "$TMP_DIR" 2>/dev/null || true
trap 'rm -rf "$TMP_DIR"' EXIT INT TERM
fetch "$SHA_URL" "$TMP_DIR/checksum.sha256" || die 3 "Failed to download $SHA_URL"
verify_sig "$TMP_DIR/checksum.sha256"
EXPECTED_SHA=$(awk 'NF {{print tolower($1); exit}}' "$TMP_DIR/checksum.sha256")
[ -n "$EXPECTED_SHA" ] || die 3 "Empty checksum"
NEED_DL=1
if [ -x "$BIN_PATH" ]; then
  CURRENT_SHA=$(sha256_of "$BIN_PATH" || true)
  if [ "$CURRENT_SHA" = "$EXPECTED_SHA" ]; then
    verify_build_hash "$BIN_PATH"
    printf '>>> Installed binary already matches release SHA-256.\\n'
    NEED_DL=0
  fi
fi
if [ "$NEED_DL" = 1 ]; then
  fetch "$BIN_URL" "$TMP_DIR/$ASSET" || die 3 "Failed to download $BIN_URL"
  chmod 600 "$TMP_DIR/$ASSET"
  ACTUAL_SHA=$(sha256_of "$TMP_DIR/$ASSET")
  [ "$ACTUAL_SHA" = "$EXPECTED_SHA" ] || die 3 "SHA-256 mismatch"
  verify_build_hash "$TMP_DIR/$ASSET"
  chmod 755 "$TMP_DIR/$ASSET"
  mv "$TMP_DIR/$ASSET" "$BIN_DIR/.agentsterm-daemon.tmp.$$"
  mv -f "$BIN_DIR/.agentsterm-daemon.tmp.$$" "$BIN_PATH"
fi
rm -rf "$TMP_DIR"
trap - EXIT INT TERM
exec "$BIN_PATH" install --port {daemon_port}
"""  # noqa: E501 - embedded POSIX bootstrap script mirrors SshBootstrapModels.kt verbatim
    b64 = base64.b64encode(script.encode("utf-8")).decode("ascii")
    return f"printf '%s' '{b64}' | base64 -d | sh -s"


class BaseDockerVmTest(unittest.TestCase):
    docker_target: str = selected_linux_target()
    container_name: str = ""
    ssh_port: int = 0
    daemon_port: int = 0
    snapshot_dir: Optional[Path] = None
    binary_hash: str = ""
    signing_key_path: Optional[Path] = None
    signing_pubkey: str = ""
    key_dir: Optional[Path] = None
    key_path: Optional[Path] = None
    token: str = ""
    base_url: str = ""

    @classmethod
    def setUpClass(cls) -> None:
        cls.key_dir = Path(tempfile.mkdtemp(prefix="agentsterm-e2e-keys-"))
        cls.addClassCleanup(shutil.rmtree, cls.key_dir, ignore_errors=True)
        cls.key_path = cls.key_dir / "id_ed25519"
        subprocess.run(
            ["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(cls.key_path)],
            check=True,
        )
        cls.ssh_port = free_port()
        cls.daemon_port = free_port()
        cls.container_name = f"agentsterm-{cls.docker_target}-{os.getpid()}-{cls.__name__.lower()}"

        proc = subprocess.run(
            [
                "bash",
                str(START_VM_SCRIPT),
                "--name",
                cls.container_name,
                "--ssh-port",
                str(cls.ssh_port),
                "--daemon-port",
                str(cls.daemon_port),
                "--target",
                cls.docker_target,
                "--pubkey",
                str(cls.key_path) + ".pub",
                *(["--trace-dir", str(Path(TRACE_DIR) / cls.__name__)] if TRACE_DIR else []),
            ],
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            raise RuntimeError(
                f"start_vm.sh failed for target={cls.docker_target} (rc={proc.returncode}):\n"
                f"STDOUT:\n{proc.stdout}\nSTDERR:\n{proc.stderr}"
            )
        meta: Dict[str, str] = {}
        for line in proc.stdout.splitlines():
            if "=" in line:
                k, v = line.split("=", 1)
                meta[k.strip()] = v.strip()
        cls.snapshot_dir = Path(meta["SNAPSHOT_DIR"])
        cls.binary_hash = meta["BINARY_HASH"]
        cls.signing_key_path = Path(meta["SIGNING_KEY_PATH"])
        cls.signing_pubkey = meta["SIGNING_PUBKEY"]
        cls.base_url = f"http://127.0.0.1:{cls.daemon_port}"
        cls.token = ""

    @classmethod
    def tearDownClass(cls) -> None:
        if cls.container_name:
            if TRACE_DIR:
                subprocess.run(
                    ["bash", str(COLLECT_TRACES_SCRIPT), cls.container_name, str(Path(TRACE_DIR) / cls.__name__)],
                    capture_output=True,
                    check=False,
                )
            subprocess.run(["docker", "rm", "-f", cls.container_name], capture_output=True, check=False)
        if cls.snapshot_dir and cls.snapshot_dir.exists():
            shutil.rmtree(cls.snapshot_dir, ignore_errors=True)
        if cls.key_dir and cls.key_dir.exists():
            shutil.rmtree(cls.key_dir, ignore_errors=True)

    def profile(self) -> DistroProfile:
        return DISTRO_PROFILES[self.docker_target]

    def ensure_bootstrapped(self) -> None:
        if self.token:
            return
        res = self.ssh_exec(build_rust_bootstrap_command(self.daemon_port))
        self.assertEqual(res.returncode, 0, f"SSH bootstrap failed:\nSTDOUT:\n{res.stdout}\nSTDERR:\n{res.stderr}")
        match = PAIRING_URI_RE.search(res.stdout + "\n" + res.stderr)
        assert match is not None, f"No pairing URI in bootstrap output:\n{res.stdout}"
        parsed = urllib.parse.urlparse(match.group(0))
        params = urllib.parse.parse_qs(parsed.query)
        self.assertEqual(params.get("host", [""])[0], "127.0.0.1")
        self.assertEqual(params.get("port", [""])[0], str(self.daemon_port))
        token = params.get("token", [""])[0]
        self.assertTrue(len(token) >= 16)
        type(self).token = token

    def sign_sha256_text(self, sha256_text: str) -> str:
        assert self.signing_key_path is not None
        with tempfile.TemporaryDirectory(prefix="agentsterm-e2e-sign-") as td:
            sha_path = Path(td) / "checksum.sha256"
            sha_path.write_text(sha256_text, encoding="utf-8")
            subprocess.run(
                [
                    sys.executable,
                    str(REPO_ROOT / "scripts" / "release_signing.py"),
                    "sign",
                    "--key-file",
                    str(self.signing_key_path),
                    str(sha_path),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            return Path(str(sha_path) + ".sig").read_text(encoding="utf-8")

    def ssh_exec(self, command: str, timeout: int = 90) -> subprocess.CompletedProcess:
        return subprocess.run(
            [
                "ssh",
                "-i",
                str(self.key_path),
                "-o",
                "StrictHostKeyChecking=no",
                "-o",
                "UserKnownHostsFile=/dev/null",
                "-o",
                "BatchMode=yes",
                "-o",
                "ConnectTimeout=10",
                "-p",
                str(self.ssh_port),
                "vmuser@127.0.0.1",
                command,
            ],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )

    def docker_exec(self, command: str, user: str = "vmuser", timeout: int = 30) -> subprocess.CompletedProcess:
        return subprocess.run(
            ["docker", "exec", "-u", user, self.container_name, "sh", "-lc", command],
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )

    def api(self, method: str, path: str, body: Any = None, token: Optional[str] = "default") -> Tuple[int, Any]:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(self.base_url + path, data=data, method=method)
        if token == "default":
            token = self.token
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        if data is not None:
            req.add_header("Content-Type", "application/json")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.status, json.loads(resp.read() or b"null")
        except urllib.error.HTTPError as err:
            with err:
                raw = err.read()
                try:
                    payload = json.loads(raw or b"null")
                except ValueError:
                    payload = raw.decode("utf-8", "replace")
                return err.code, payload

    def api_bytes(
        self, method: str, path: str, body: Optional[bytes] = None, token: Optional[str] = "default"
    ) -> Tuple[int, str, bytes]:
        """Raw request for image uploads and downloads: returns status, content type and body."""
        req = urllib.request.Request(self.base_url + path, data=body, method=method)
        if token == "default":
            token = self.token
        if token:
            req.add_header("Authorization", f"Bearer {token}")
        if body is not None:
            req.add_header("Content-Type", "application/octet-stream")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.status, resp.headers.get("Content-Type", ""), resp.read()
        except urllib.error.HTTPError as err:
            with err:
                return err.code, err.headers.get("Content-Type", ""), err.read()

    def wait_for_daemon_healthy(self, token: Optional[str] = "default", timeout: float = 15.0) -> Dict[str, Any]:
        deadline = time.time() + timeout
        last_err = ""
        while time.time() < deadline:
            try:
                st, info = self.api("GET", "/api/info", token=token)
                if st == 200 and isinstance(info, dict):
                    return info
                last_err = f"status={st} body={info}"
            except OSError as exc:
                last_err = str(exc)
            time.sleep(0.2)
        raise AssertionError(f"Daemon did not become healthy within {timeout}s: {last_err}")

    def wait_for_tab_idle(
        self,
        tab_id: str,
        timeout: float = 20.0,
        allowed_statuses: Tuple[str, ...] = ("idle", "done"),
        min_messages: int = 1,
    ) -> Tuple[Dict[str, Any], List[Dict[str, Any]]]:
        deadline = time.time() + timeout
        last_state = None
        while time.time() < deadline:
            status, tab_data = self.api("GET", "/api/tabs")
            self.assertEqual(status, 200)
            tabs = tab_data["tabs"] if isinstance(tab_data, dict) else tab_data
            tab = next((t for t in tabs if t["id"] == tab_id), None)
            assert tab is not None, f"tab {tab_id} not found"
            last_state = tab["status"]
            if tab["status"] in allowed_statuses and not tab.get("queuedMessages"):
                m_status, msg_data = self.api("GET", f"/api/tabs/{tab_id}/messages")
                self.assertEqual(m_status, 200)
                messages = msg_data["messages"] if isinstance(msg_data, dict) else msg_data
                if len(messages) >= min_messages and messages[-1]["status"] != "streaming":
                    return tab, messages
            time.sleep(0.15)
        raise AssertionError(
            f"Tab {tab_id} did not reach {allowed_statuses} (last={last_state}, min_messages={min_messages}) "
            f"within {timeout}s"
        )
