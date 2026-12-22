//! Release checks: URLs, version tags, checksums, Ed25519 signatures and embedded build hashes.

use base64::Engine;
use ed25519_dalek::{Signature, VerifyingKey};
use regex::Regex;
use sha2::{Digest, Sha256};
use std::collections::HashSet;
use std::env;
use std::fs::{self, File};
use std::io::Read;
use std::path::Path;
use std::sync::OnceLock;

use crate::sys::install::env_is_one;

use super::staging::query_binary_hash;

const DEFAULT_GITHUB_RELEASES_BASE: &str = "https://github.com/AppEvol/agents-term/releases";
const ALLOW_INSECURE_HTTP_ENV: &str = "AGENTSTERM_ALLOW_INSECURE_HTTP_RELEASE";
pub(super) const TEST_SIGNING_PUBKEY_ENV: &str = "AGENTSTERM_TEST_RELEASE_SIGNING_PUBKEY";
const RELEASE_SIGNING_PUBKEY_PEM: &str = include_str!("../release_signing.pub");
pub(super) const RELEASE_SIGNATURE_DOMAIN_PREFIX: &[u8] = b"agentsterm-release-sha256-v1\n";
/// RFC 8410 DER SubjectPublicKeyInfo prefix for an Ed25519 public key (12 bytes + 32 raw bytes).
pub(super) const ED25519_SPKI_PREFIX: [u8; 12] = [
    0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00,
];

fn version_tag_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| {
        crate::sys::util::compile_static_regex(
            r"^v[0-9]+\.[0-9]+\.[0-9]+-[0-9a-f]{7,40}(-preview)?$",
        )
    })
}

pub fn validate_version_tag(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed == "latest" {
        return Ok("latest".to_string());
    }
    if version_tag_re().is_match(trimmed) {
        return Ok(trimmed.to_string());
    }
    Err(format!(
        "Invalid release version tag '{trimmed}': expected 'latest' or 'v<major>.<minor>.<run>-<sha>[-preview]'"
    ))
}

pub fn validate_build_hash(raw: &str) -> Result<String, String> {
    let normalized = raw.trim().to_ascii_lowercase();
    if normalized.len() == 40 && normalized.bytes().all(|b| b.is_ascii_hexdigit()) {
        Ok(normalized)
    } else {
        Err(format!(
            "Invalid build hash '{}': expected a 40-character hex SHA-1 hash",
            raw.trim()
        ))
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReleaseUrls {
    pub asset: &'static str,
    pub bin_url: String,
    pub sha_url: String,
    pub sig_url: String,
    pub is_custom_loopback_http: bool,
}

#[cfg(test)]
pub fn parse_sha256_file(raw: &str) -> Result<String, String> {
    parse_sha256_file_for_asset(raw, None)
}

pub fn parse_sha256_file_for_asset(
    raw: &str,
    expected_asset: Option<&str>,
) -> Result<String, String> {
    let mut non_empty = raw.lines().map(str::trim).filter(|l| !l.is_empty());
    let first_line = non_empty
        .next()
        .ok_or_else(|| "Checksum file is empty".to_string())?;
    if non_empty.next().is_some() {
        return Err("Checksum file must contain a single entry".to_string());
    }
    let mut parts = first_line.split_whitespace();
    let token = parts
        .next()
        .ok_or_else(|| "Checksum file is empty".to_string())?
        .to_ascii_lowercase();
    if token.len() != 64 || !token.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(format!("Invalid SHA-256 checksum format: '{token}'"));
    }
    if let Some(asset) = expected_asset {
        let listed_name = parts
            .next()
            .map(|name| name.trim_start_matches('*'))
            .ok_or_else(|| format!("Checksum file is missing expected asset filename '{asset}'"))?;
        if parts.next().is_some() {
            return Err("Checksum file contains unexpected extra fields".to_string());
        }
        if listed_name != asset {
            return Err(format!(
                "Checksum file asset '{listed_name}' does not match expected asset '{asset}'"
            ));
        }
    }
    Ok(token)
}

fn is_valid_loopback_authority(authority: &str) -> bool {
    if authority.is_empty()
        || authority.contains('@')
        || authority.contains('?')
        || authority.contains('#')
    {
        return false;
    }
    if let Some(rest) = authority.strip_prefix("[::1]") {
        if rest.is_empty() {
            return true;
        }
        return rest
            .strip_prefix(':')
            .and_then(|p| p.parse::<u16>().ok())
            .is_some_and(|p| p >= 1);
    }
    let (host, port_opt) = match authority.split_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (authority, None),
    };
    if host != "127.0.0.1" && host != "localhost" {
        return false;
    }
    match port_opt {
        None => true,
        Some(p) => p.parse::<u16>().ok().is_some_and(|port| port >= 1),
    }
}

pub fn validate_release_base_url(
    raw: &str,
    allow_insecure_http: bool,
) -> Result<(String, bool), String> {
    let trimmed = raw.trim().trim_end_matches('/');
    if trimmed.is_empty() {
        return Err("Release base URL is empty".to_string());
    }
    if trimmed.starts_with('-')
        || trimmed.contains('?')
        || trimmed.contains('#')
        || trimmed
            .bytes()
            .any(|b| b.is_ascii_whitespace() || b.is_ascii_control())
    {
        return Err(format!("Invalid release base URL '{trimmed}'"));
    }
    if let Some(rest) = trimmed.strip_prefix("https://") {
        let authority = rest.split('/').next().unwrap_or("");
        if authority.is_empty()
            || authority.contains('@')
            || authority.contains('?')
            || authority.contains('#')
        {
            return Err(format!("Invalid HTTPS release base URL '{trimmed}'"));
        }
        return Ok((trimmed.to_string(), false));
    }
    if let Some(rest) = trimmed.strip_prefix("http://") {
        if !allow_insecure_http {
            return Err(format!(
                "Insecure HTTP release base URL '{trimmed}' rejected: HTTPS is required \
                 (set {ALLOW_INSECURE_HTTP_ENV}=1 only for local loopback tests)"
            ));
        }
        let authority = rest.split('/').next().unwrap_or("");
        if !is_valid_loopback_authority(authority) {
            return Err(format!(
                "Insecure HTTP release base URL '{trimmed}' is only permitted for loopback hosts \
                 (127.0.0.1, [::1], localhost)"
            ));
        }
        return Ok((trimmed.to_string(), true));
    }
    Err(format!(
        "Unsupported release base URL '{trimmed}': only https:// URLs are allowed"
    ))
}

fn decode_hex_32(hex: &str) -> Result<[u8; 32], String> {
    if hex.len() != 64 || !hex.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("Invalid 64-character hex Ed25519 public key".to_string());
    }
    let mut out = [0u8; 32];
    for (idx, chunk) in hex.as_bytes().as_chunks::<2>().0.iter().enumerate() {
        let s = std::str::from_utf8(chunk).map_err(|_| "Invalid hex encoding".to_string())?;
        out[idx] = u8::from_str_radix(s, 16).map_err(|_| "Invalid hex byte".to_string())?;
    }
    Ok(out)
}

pub fn parse_ed25519_public_key(raw: &str) -> Result<VerifyingKey, String> {
    let body: String = raw
        .lines()
        .map(str::trim)
        .filter(|line| !line.is_empty() && !line.starts_with("-----"))
        .collect();
    if body.is_empty() {
        return Err("Ed25519 release signing public key is empty".to_string());
    }
    let raw_key: [u8; 32] = if body.len() == 64 && body.bytes().all(|b| b.is_ascii_hexdigit()) {
        decode_hex_32(&body)?
    } else {
        let decoded = base64::engine::general_purpose::STANDARD
            .decode(body.as_bytes())
            .map_err(|e| format!("Invalid base64 Ed25519 public key: {e}"))?;
        if decoded.len() == 44 {
            if decoded[..12] != ED25519_SPKI_PREFIX {
                return Err("Invalid Ed25519 SubjectPublicKeyInfo header".to_string());
            }
            let mut key = [0u8; 32];
            key.copy_from_slice(&decoded[12..44]);
            key
        } else if decoded.len() == 32 {
            let mut key = [0u8; 32];
            key.copy_from_slice(&decoded);
            key
        } else {
            return Err(format!(
                "Unexpected Ed25519 public key length: {} bytes (expected 32 raw or 44 SPKI)",
                decoded.len()
            ));
        }
    };
    VerifyingKey::from_bytes(&raw_key)
        .map_err(|e| format!("Invalid Ed25519 release signing public key: {e}"))
}

pub(super) fn resolve_release_verifying_key(
    is_custom_loopback_http: bool,
    test_pubkey_override: Option<&str>,
) -> Result<VerifyingKey, String> {
    if let Some(override_key) = test_pubkey_override
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if !is_custom_loopback_http {
            return Err(format!(
                "{TEST_SIGNING_PUBKEY_ENV} is only permitted with a loopback HTTP \
                 AGENTSTERM_RELEASE_BASE_URL and {ALLOW_INSECURE_HTTP_ENV}=1"
            ));
        }
        return parse_ed25519_public_key(override_key);
    }
    parse_ed25519_public_key(RELEASE_SIGNING_PUBKEY_PEM)
}

pub fn verify_sha256_signature(
    sha256_bytes: &[u8],
    sig_raw: &str,
    verifying_key: &VerifyingKey,
) -> Result<(), String> {
    let compact: String = sig_raw
        .chars()
        .filter(|c| !c.is_ascii_whitespace())
        .collect();
    if compact.is_empty() {
        return Err("Release signature file is empty".to_string());
    }
    let decoded = base64::engine::general_purpose::STANDARD
        .decode(compact.as_bytes())
        .map_err(|e| format!("Invalid base64 release signature: {e}"))?;
    let sig_bytes: [u8; 64] = decoded.try_into().map_err(|v: Vec<u8>| {
        format!(
            "Invalid Ed25519 signature length: {} bytes (expected 64)",
            v.len()
        )
    })?;
    let signature = Signature::from_bytes(&sig_bytes);
    let mut payload =
        Vec::with_capacity(RELEASE_SIGNATURE_DOMAIN_PREFIX.len() + sha256_bytes.len());
    payload.extend_from_slice(RELEASE_SIGNATURE_DOMAIN_PREFIX);
    payload.extend_from_slice(sha256_bytes);
    verifying_key
        .verify_strict(&payload, &signature)
        .map_err(|_| "Release checksum Ed25519 signature verification failed".to_string())
}

pub fn compute_file_sha256(path: &Path) -> Result<String, String> {
    let mut file =
        File::open(path).map_err(|e| format!("Failed to open {}: {e}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file
            .read(&mut buf)
            .map_err(|e| format!("Failed to read {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let digest = hasher.finalize();
    Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
}

pub fn release_asset_name() -> Result<&'static str, String> {
    if env::consts::OS != "linux" {
        return Err(format!(
            "Unsupported OS for daemon self-update: {}",
            env::consts::OS
        ));
    }
    match env::consts::ARCH {
        "x86_64" => Ok("agentsterm-daemon-linux-x86_64"),
        "aarch64" => Ok("agentsterm-daemon-linux-aarch64"),
        other => Err(format!(
            "Unsupported architecture for daemon self-update: {other}"
        )),
    }
}

pub fn resolve_release_urls(version: &str) -> Result<ReleaseUrls, String> {
    let validated = validate_version_tag(version)?;
    let asset = release_asset_name()?;
    let env_override = env::var("AGENTSTERM_RELEASE_BASE_URL")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let allow_insecure_http = env_is_one(ALLOW_INSECURE_HTTP_ENV);
    resolve_release_urls_with_base(
        &validated,
        asset,
        env_override.as_deref(),
        allow_insecure_http,
    )
}

pub(super) fn resolve_release_urls_with_base(
    validated_version: &str,
    asset: &'static str,
    env_base_override: Option<&str>,
    allow_insecure_http: bool,
) -> Result<ReleaseUrls, String> {
    let (base, is_custom_loopback_http) =
        match env_base_override.map(str::trim).filter(|s| !s.is_empty()) {
            Some(custom) => validate_release_base_url(custom, allow_insecure_http)?,
            None if validated_version == "latest" => (
                format!("{DEFAULT_GITHUB_RELEASES_BASE}/latest/download"),
                false,
            ),
            None => (
                format!("{DEFAULT_GITHUB_RELEASES_BASE}/download/{validated_version}"),
                false,
            ),
        };
    let bin_url = format!("{base}/{asset}");
    let sha_url = format!("{bin_url}.sha256");
    let sig_url = format!("{sha_url}.sig");
    Ok(ReleaseUrls {
        asset,
        bin_url,
        sha_url,
        sig_url,
        is_custom_loopback_http,
    })
}

/// Extracts the static `AGENTSTERM_BUILD_HASH_V1:<40-hex>:END` marker directly from raw binary
/// bytes without marking the file executable or running it.
pub fn extract_embedded_build_hash_from_bytes(bytes: &[u8]) -> Result<String, String> {
    // Build prefix dynamically so this parser does not emit the contiguous marker prefix into .rodata.
    let prefix = ["AGENTSTERM_BUILD_", "HASH_V1:"].concat();
    let prefix_bytes = prefix.as_bytes();
    let suffix_bytes = b":END";
    let total_len = prefix_bytes.len() + 40 + suffix_bytes.len();
    if bytes.len() < total_len {
        return Err("Binary does not contain an embedded build hash marker".to_string());
    }

    let mut found = HashSet::new();
    let mut offset = 0usize;
    while offset + total_len <= bytes.len() {
        let Some(rel) = bytes[offset..]
            .windows(prefix_bytes.len())
            .position(|w| w == prefix_bytes)
        else {
            break;
        };
        let start = offset + rel;
        let hash_start = start + prefix_bytes.len();
        let hash_end = hash_start + 40;
        let suffix_end = hash_end + suffix_bytes.len();
        if suffix_end <= bytes.len() && &bytes[hash_end..suffix_end] == suffix_bytes {
            let candidate = &bytes[hash_start..hash_end];
            if candidate.iter().all(u8::is_ascii_hexdigit) {
                if let Ok(s) = std::str::from_utf8(candidate) {
                    found.insert(s.to_ascii_lowercase());
                }
            }
        }
        offset = start + 1;
    }

    let mut found_iter = found.into_iter();
    match (found_iter.next(), found_iter.next()) {
        (None, _) => Err("Binary does not contain an embedded build hash marker".to_string()),
        (Some(hash), None) => Ok(hash),
        (Some(_), Some(_)) => {
            Err("Binary contains conflicting embedded build hash markers".to_string())
        }
    }
}

pub fn extract_embedded_build_hash(path: &Path) -> Result<String, String> {
    let bytes = fs::read(path)
        .map_err(|e| format!("Failed to read {} for verification: {e}", path.display()))?;
    extract_embedded_build_hash_from_bytes(&bytes)
}

pub(super) fn read_installed_binary_hash(path: &Path) -> Result<String, String> {
    if let Ok(hash) = extract_embedded_build_hash(path) {
        return Ok(hash);
    }
    query_binary_hash(path)
}
