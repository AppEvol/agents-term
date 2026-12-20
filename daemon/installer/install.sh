#!/usr/bin/env sh
# Minimal POSIX bootstrapper for the static Rust AgentsTerm VM daemon.
# Downloads the prebuilt static musl binary from GitHub Releases, verifies its Ed25519
# signature (when openssl is available) and SHA-256 checksum (plus optional embedded
# build hash marker), atomically installs it into ~/.agents-term/bin/agentsterm-daemon,
# and delegates lifecycle management to `agentsterm-daemon install`.
#
# Zero runtime dependencies: no python3, no git, no bash required.
#
# Usage:
#   sh daemon/installer/install.sh [--port 7501] [--host IP] [--force-restart]
#
# Environment overrides:
#   AGENTSTERM_RELEASE_BASE_URL              HTTPS base URL hosting agentsterm-daemon-linux-<arch>{,.sha256,.sha256.sig}
#                                            (default: https://github.com/AppEvol/agents-term/releases/latest/download)
#   AGENTSTERM_EXPECTED_BUILD_HASH           optional 40-char hex build hash verified against the binary bytes before exec
#   AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE   set to 1 only for local loopback http:// tests
#   AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY   test-only Ed25519 SPKI base64 key (only with loopback HTTP test mode)
#   AGENTSTERM_HOME                          root directory (default: $HOME/.agents-term)
#   AGENTSTERM_BIN_DIR                       install directory (default: $AGENTSTERM_HOME/bin)
#   AGENTSTERM_HOST                          bind address override (default: Tailscale IPv4)
set -eu

DEFAULT_RELEASE_SIGNING_PUBKEY="MCowBQYDK2VwAyEADah3eJAGne++35PbLkymSWai0YY0IF2YcmzQnM9hvbk="
BASE_URL="${AGENTSTERM_RELEASE_BASE_URL:-https://github.com/AppEvol/agents-term/releases/latest/download}"
EXPECTED_BUILD_HASH="${AGENTSTERM_EXPECTED_BUILD_HASH:-}"
ALLOW_INSECURE_HTTP="${AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE:-0}"
TEST_SIGNING_PUBKEY="${AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY:-}"
APP_HOME="${AGENTSTERM_HOME:-$HOME/.agents-term}"
BIN_DIR="${AGENTSTERM_BIN_DIR:-$APP_HOME/bin}"
BIN_PATH="$BIN_DIR/agentsterm-daemon"

die() { code="$1"; shift; printf 'ERROR: %s\n' "$*" >&2; exit "$code"; }
log() { printf '>>> %s\n' "$*"; }

OS="$(uname -s)"
[ "$OS" = "Linux" ] || die 3 "Unsupported OS: $OS (AgentsTerm VM daemon currently supports Linux)."

RAW_ARCH="$(uname -m)"
case "$RAW_ARCH" in
  x86_64|amd64) ARCH="x86_64" ;;
  aarch64|arm64) ARCH="aarch64" ;;
  *) die 3 "Unsupported CPU architecture: $RAW_ARCH (supported: x86_64, aarch64)." ;;
esac

IS_LOOPBACK_HTTP=0
validate_release_url() {
  url="${1%/}"
  case "$url" in
    ""|-*|*[!A-Za-z0-9._:/\[\]+=-]*)
      die 3 "Invalid release base URL: $1"
      ;;
  esac
  case "$url" in
    https://?*)
      rest="${url#https://}"
      auth="${rest%%/*}"
      case "$auth" in
        ""|*@*) die 3 "Invalid HTTPS release base URL: $1" ;;
      esac
      ;;
    http://?*)
      [ "$ALLOW_INSECURE_HTTP" = "1" ] || \
        die 3 "Insecure HTTP release base URL rejected ($1): HTTPS is required (set AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE=1 only for local loopback tests)."
      rest="${url#http://}"
      auth="${rest%%/*}"
      case "$auth" in
        127.0.0.1|localhost|\[::1\]) ;;
        127.0.0.1:*|localhost:*|\[::1\]:*)
          port="${auth##*:}"
          case "$port" in
            ""|0|*[!0-9]*) die 3 "Invalid loopback HTTP release base URL: $1" ;;
          esac
          ;;
        *) die 3 "Insecure HTTP release base URL is only allowed for loopback hosts (127.0.0.1, [::1], localhost): $1" ;;
      esac
      IS_LOOPBACK_HTTP=1
      ;;
    *)
      die 3 "Unsupported release base URL ($1): HTTPS is required."
      ;;
  esac
}

validate_release_url "$BASE_URL"
BASE_URL="${BASE_URL%/}"

if [ -n "$EXPECTED_BUILD_HASH" ]; then
  EXPECTED_BUILD_HASH="$(printf '%s' "$EXPECTED_BUILD_HASH" | tr '[:upper:]' '[:lower:]')"
  case "$EXPECTED_BUILD_HASH" in
    *[!0-9a-f]*) die 3 "Invalid AGENTSTERM_EXPECTED_BUILD_HASH: must be 40 hex characters." ;;
  esac
  [ "${#EXPECTED_BUILD_HASH}" -eq 40 ] || die 3 "Invalid AGENTSTERM_EXPECTED_BUILD_HASH: must be 40 hex characters."
fi

PUBKEY_SPKI_B64="$DEFAULT_RELEASE_SIGNING_PUBKEY"
if [ -n "$TEST_SIGNING_PUBKEY" ]; then
  [ "$IS_LOOPBACK_HTTP" = "1" ] || \
    die 3 "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY is only permitted with a loopback HTTP AGENTSTERM_RELEASE_BASE_URL and AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE=1."
  PUBKEY_SPKI_B64="$(printf '%s' "$TEST_SIGNING_PUBKEY" | tr -d ' \t\r\n')"
  case "$PUBKEY_SPKI_B64" in
    ""|*[!A-Za-z0-9+/=]*) die 3 "Invalid AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY format." ;;
  esac
fi

ASSET="agentsterm-daemon-linux-${ARCH}"
BIN_URL="${BASE_URL}/${ASSET}"
SHA_URL="${BIN_URL}.sha256"
SIG_URL="${SHA_URL}.sig"

fetch() {
  url="$1"
  dest="$2"
  if command -v curl >/dev/null 2>&1; then
    case "$url" in
      https://*)
        curl -fsSL --proto =https --proto-redir =https --retry 3 -o "$dest" -- "$url"
        ;;
      *)
        curl -fsSL --proto =http,https --proto-redir =http,https --retry 3 -o "$dest" -- "$url"
        ;;
    esac
  elif command -v wget >/dev/null 2>&1; then
    case "$url" in
      https://*)
        if wget --help 2>&1 | grep -q -- '--https-only'; then
          wget -q --https-only -O "$dest" -- "$url"
        else
          printf 'WARNING: wget does not support --https-only; HTTPS-only redirects cannot be enforced.\n' >&2
          wget -qO "$dest" -- "$url"
        fi
        ;;
      *)
        wget -qO "$dest" -- "$url"
        ;;
    esac
  else
    die 3 "Neither 'curl' nor 'wget' is installed; install one of them to download the daemon binary."
  fi
}

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    die 3 "Neither 'sha256sum' nor 'shasum' is installed; cannot verify daemon binary checksum."
  fi
}

verify_checksum_signature() {
  sha_file="$1"
  if command -v openssl >/dev/null 2>&1; then
    fetch "$SIG_URL" "$TMP_DIR/checksum.sha256.sig" || \
      die 3 "Failed to download Ed25519 signature from $SIG_URL"
    printf '%s\n%s\n%s\n' '-----BEGIN PUBLIC KEY-----' "$PUBKEY_SPKI_B64" '-----END PUBLIC KEY-----' > "$TMP_DIR/release.pub.pem"
    { printf 'agentsterm-release-sha256-v1\n'; cat "$sha_file"; } > "$TMP_DIR/checksum.payload"
    tr -d ' \t\r\n' < "$TMP_DIR/checksum.sha256.sig" | openssl base64 -d -A > "$TMP_DIR/checksum.sig.bin" 2>/dev/null || \
      die 3 "Invalid base64 Ed25519 signature from $SIG_URL"
    openssl pkeyutl -verify -pubin -inkey "$TMP_DIR/release.pub.pem" -rawin \
      -in "$TMP_DIR/checksum.payload" -sigfile "$TMP_DIR/checksum.sig.bin" >/dev/null 2>&1 || \
      die 3 "Ed25519 signature verification failed for $SHA_URL"
  else
    printf 'WARNING: openssl CLI not found; skipping Ed25519 signature verification and relying on HTTPS + SHA-256.\n' >&2
  fi
}

verify_embedded_build_hash() {
  bin_file="$1"
  if [ -n "$EXPECTED_BUILD_HASH" ]; then
    marker="AGENTSTERM_BUILD_HASH_V1:${EXPECTED_BUILD_HASH}:END"
    LC_ALL=C grep -Fq -- "$marker" "$bin_file" || \
      die 3 "Binary build hash marker did not match expected build hash $EXPECTED_BUILD_HASH."
  fi
}

ORIG_UMASK="$(umask)"
umask 077
CURRENT_UID="$(id -u)"

ensure_private_dir() {
  d="$1"
  if [ -L "$d" ]; then
    die 3 "Refusing symlink for private directory: $d"
  fi
  if [ -e "$d" ] && [ ! -d "$d" ]; then
    die 3 "Private directory path is not a directory: $d"
  fi
  if [ ! -d "$d" ]; then
    mkdir -p "$d" || die 3 "Failed to create private directory: $d"
  fi
  if [ -L "$d" ] || [ ! -d "$d" ]; then
    die 3 "Private directory verification failed: $d"
  fi
  # shellcheck disable=SC2012 # POSIX fallback when stat is absent; only reads the numeric UID field
  owner_uid="$(stat -c '%u' "$d" 2>/dev/null || ls -ldn -- "$d" | awk '{print $3}')"
  if [ "$owner_uid" != "$CURRENT_UID" ]; then
    die 3 "Private directory $d is owned by uid ${owner_uid:-unknown}, expected $CURRENT_UID."
  fi
  chmod 700 "$d" || die 3 "Failed to set mode 0700 on private directory: $d"
}

ensure_private_dir "$APP_HOME"
ensure_private_dir "$APP_HOME/tmp"
ensure_private_dir "$BIN_DIR"
TMP_DIR="$(mktemp -d "$APP_HOME/tmp/agentsterm-dl.XXXXXX")"
STAGE_PATH=""
chmod 700 "$TMP_DIR" || die 3 "Failed to set mode 0700 on temporary directory: $TMP_DIR"
trap 'rm -rf "$TMP_DIR" ${STAGE_PATH:+"$STAGE_PATH"}' EXIT INT TERM

log "Checking latest AgentsTerm daemon (${ASSET})..."
fetch "$SHA_URL" "$TMP_DIR/checksum.sha256" || die 3 "Failed to download checksum from $SHA_URL"
verify_checksum_signature "$TMP_DIR/checksum.sha256"

SHA_LINES="$(awk 'NF {c++} END {print c+0}' "$TMP_DIR/checksum.sha256")"
[ "$SHA_LINES" -eq 1 ] || die 3 "Checksum file from $SHA_URL must contain exactly one entry."
EXPECTED_SHA="$(awk 'NF {print tolower($1); exit}' "$TMP_DIR/checksum.sha256")"
LISTED_ASSET="$(awk 'NF {sub(/^\*/, "", $2); print $2; exit}' "$TMP_DIR/checksum.sha256")"
case "$EXPECTED_SHA" in
  *[!0-9a-f]*|"") die 3 "Invalid SHA-256 checksum from $SHA_URL." ;;
esac
[ "${#EXPECTED_SHA}" -eq 64 ] || die 3 "Invalid SHA-256 checksum length from $SHA_URL."
if [ -n "$LISTED_ASSET" ] && [ "$LISTED_ASSET" != "$ASSET" ]; then
  die 3 "Checksum file asset '$LISTED_ASSET' does not match expected asset '$ASSET'."
fi

NEED_DOWNLOAD=1
if [ -x "$BIN_PATH" ]; then
  CURRENT_SHA="$(sha256_of "$BIN_PATH" || true)"
  if [ "$CURRENT_SHA" = "$EXPECTED_SHA" ]; then
    verify_embedded_build_hash "$BIN_PATH"
    log "Installed binary at $BIN_PATH already matches release SHA-256 (${EXPECTED_SHA%"${EXPECTED_SHA#????????????}"})."
    NEED_DOWNLOAD=0
  fi
fi

if [ "$NEED_DOWNLOAD" = 1 ]; then
  log "Downloading $BIN_URL ..."
  fetch "$BIN_URL" "$TMP_DIR/$ASSET" || die 3 "Failed to download daemon binary from $BIN_URL"
  chmod 600 "$TMP_DIR/$ASSET"
  ACTUAL_SHA="$(sha256_of "$TMP_DIR/$ASSET")"
  if [ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]; then
    die 3 "SHA-256 mismatch for $ASSET (expected $EXPECTED_SHA, got $ACTUAL_SHA)."
  fi
  verify_embedded_build_hash "$TMP_DIR/$ASSET"
  chmod 755 "$TMP_DIR/$ASSET"
  # Move into the same directory first then rename atomically to avoid ETXTBSY on a running binary.
  STAGE_PATH="$BIN_DIR/.agentsterm-daemon.tmp.$$"
  mv "$TMP_DIR/$ASSET" "$STAGE_PATH"
  mv -f "$STAGE_PATH" "$BIN_PATH"
  STAGE_PATH=""
  log "Installed verified binary at $BIN_PATH"
fi

rm -rf "$TMP_DIR"
trap - EXIT INT TERM
umask "$ORIG_UMASK"

exec "$BIN_PATH" install "$@"
