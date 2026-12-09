//! Pure, zero-dependency security boundary primitives shared across authentication, path
//! validation, and untrusted attachment sniffing.
//!
//! Kept free of external crate imports so Anneal (`specs/anneal/security_checks/`) verifies this
//! exact production module under `-Coverflow-checks=yes`.

/// Maximum byte length allowed for a tab identifier.
pub const MAX_TAB_ID_LEN: usize = 128;

/// Accumulates the bitwise XOR difference across all 32 bytes without early return.
///
/// Callers pass the returned byte through `core::hint::black_box(diff) == 0` when comparing
/// SHA-256 bearer token digests.
pub fn ct_diff_32(a: &[u8; 32], b: &[u8; 32]) -> u8 {
    let mut diff = 0u8;
    let mut i = 0usize;
    while i < 32 {
        diff |= a[i] ^ b[i];
        i += 1;
    }
    diff
}

/// Validates a tab identifier byte slice against path traversal and unsafe filename characters.
///
/// Accepts `1..=128` ASCII bytes drawn exclusively from `[A-Za-z0-9_.-]` with no leading `.`
/// and no consecutive `..` sequence.
pub fn is_safe_tab_id_bytes(bytes: &[u8]) -> bool {
    let len = bytes.len();
    if len == 0 || len > MAX_TAB_ID_LEN {
        return false;
    }
    if bytes[0] == b'.' {
        return false;
    }
    let mut i = 0usize;
    let mut prev_dot = false;
    while i < len {
        let b = bytes[i];
        let allowed = matches!(
            b,
            b'a'..=b'z' | b'A'..=b'Z' | b'0'..=b'9' | b'_' | b'-' | b'.'
        );
        if !allowed {
            return false;
        }
        if b == b'.' && prev_dot {
            return false;
        }
        prev_dot = b == b'.';
        i += 1;
    }
    true
}

/// Supported image formats identified from leading magic bytes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ImageKind {
    Png,
    Jpg,
    Gif,
    Webp,
    Bmp,
}

/// Identifies an uploaded image format solely from its leading magic bytes without panicking
/// on arbitrary or truncated byte slices.
pub fn sniff_image_kind(bytes: &[u8]) -> Option<ImageKind> {
    let len = bytes.len();
    if len >= 8
        && bytes[0] == 0x89
        && bytes[1] == b'P'
        && bytes[2] == b'N'
        && bytes[3] == b'G'
        && bytes[4] == b'\r'
        && bytes[5] == b'\n'
        && bytes[6] == 0x1a
        && bytes[7] == b'\n'
    {
        return Some(ImageKind::Png);
    }
    if len >= 3 && bytes[0] == 0xff && bytes[1] == 0xd8 && bytes[2] == 0xff {
        return Some(ImageKind::Jpg);
    }
    if len >= 6
        && bytes[0] == b'G'
        && bytes[1] == b'I'
        && bytes[2] == b'F'
        && bytes[3] == b'8'
        && (bytes[4] == b'7' || bytes[4] == b'9')
        && bytes[5] == b'a'
    {
        return Some(ImageKind::Gif);
    }
    if len >= 12
        && bytes[0] == b'R'
        && bytes[1] == b'I'
        && bytes[2] == b'F'
        && bytes[3] == b'F'
        && bytes[8] == b'W'
        && bytes[9] == b'E'
        && bytes[10] == b'B'
        && bytes[11] == b'P'
    {
        return Some(ImageKind::Webp);
    }
    if len >= 26 && bytes[0] == b'B' && bytes[1] == b'M' {
        return Some(ImageKind::Bmp);
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ct_diff_32_detects_every_byte_difference() {
        let a = [0x5au8; 32];
        assert_eq!(ct_diff_32(&a, &a), 0);
        for i in 0..32 {
            let mut b = a;
            b[i] ^= 1;
            assert_ne!(ct_diff_32(&a, &b), 0);
        }
    }

    #[test]
    fn is_safe_tab_id_bytes_enforces_bounds_and_traversal_guards() {
        assert!(is_safe_tab_id_bytes(b"tab_123-abc.def"));
        assert!(!is_safe_tab_id_bytes(b""));
        assert!(!is_safe_tab_id_bytes(b".hidden"));
        assert!(!is_safe_tab_id_bytes(b"a..b"));
        assert!(!is_safe_tab_id_bytes(b"a/b"));
        assert!(!is_safe_tab_id_bytes(&[b'a'; 129]));
        assert!(is_safe_tab_id_bytes(&[b'a'; 128]));
    }
}
