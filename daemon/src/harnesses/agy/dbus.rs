//! Minimal async D-Bus Unix-socket client for reading secrets from the
//! desktop Secret Service (`org.freedesktop.secrets`).
//!
//! Implements only the subset of the D-Bus v1 wire protocol needed for the
//! Secret Service lookup (`Hello`, `OpenSession`, `SearchItems`, `GetSecret`),
//! keeping the daemon free of `zbus` and its proc-macro dependency tree.

use std::ffi::OsString;
use std::fmt;
use std::io;
use std::os::unix::ffi::OsStringExt;
use std::path::{Path, PathBuf};
use tokio::io::{AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::UnixStream;

const DBUS_SERVICE: &str = "org.freedesktop.DBus";
const DBUS_PATH: &str = "/org/freedesktop/DBus";
const DBUS_INTERFACE: &str = "org.freedesktop.DBus";

const SECRET_SERVICE: &str = "org.freedesktop.secrets";
const SECRET_PATH: &str = "/org/freedesktop/secrets";
const SECRET_SERVICE_INTERFACE: &str = "org.freedesktop.Secret.Service";
const SECRET_ITEM_INTERFACE: &str = "org.freedesktop.Secret.Item";

const PROTOCOL_VERSION: u8 = 1;

const MSG_METHOD_CALL: u8 = 1;
const MSG_METHOD_RETURN: u8 = 2;
const MSG_ERROR: u8 = 3;
#[cfg(test)]
const MSG_SIGNAL: u8 = 4;

const FIELD_PATH: u8 = 1;
const FIELD_INTERFACE: u8 = 2;
const FIELD_MEMBER: u8 = 3;
const FIELD_ERROR_NAME: u8 = 4;
const FIELD_REPLY_SERIAL: u8 = 5;
const FIELD_DESTINATION: u8 = 6;
const FIELD_SIGNATURE: u8 = 8;

/// Upper bound on incoming header fields or message body size to guard against
/// unbounded allocation on malformed frames.
const MAX_FRAME_SECTION_BYTES: usize = 1024 * 1024;
const MAX_AUTH_LINE_BYTES: usize = 4096;
const MAX_TYPE_DEPTH: usize = 64;

#[derive(Debug)]
pub(crate) enum DbusError {
    Io(io::Error),
    NoBusAddress,
    AuthFailed(String),
    Protocol(String),
    RemoteError { name: String, message: String },
}

impl fmt::Display for DbusError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Io(err) => write!(f, "D-Bus I/O error: {err}"),
            Self::NoBusAddress => write!(f, "no D-Bus session bus address available"),
            Self::AuthFailed(msg) => write!(f, "D-Bus SASL authentication failed: {msg}"),
            Self::Protocol(msg) => write!(f, "D-Bus protocol error: {msg}"),
            Self::RemoteError { name, message } => {
                if message.is_empty() {
                    write!(f, "D-Bus error: {name}")
                } else {
                    write!(f, "D-Bus error {name}: {message}")
                }
            }
        }
    }
}

impl std::error::Error for DbusError {}

impl From<io::Error> for DbusError {
    fn from(err: io::Error) -> Self {
        Self::Io(err)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum BusAddress {
    Path(PathBuf),
    Abstract(Vec<u8>),
}

/// Discovers candidate session bus Unix socket addresses from
/// `DBUS_SESSION_BUS_ADDRESS` or falls back to `$XDG_RUNTIME_DIR/bus`.
pub(crate) fn discover_session_bus_addresses() -> Vec<BusAddress> {
    let env_addr = std::env::var("DBUS_SESSION_BUS_ADDRESS").ok();
    let xdg_runtime_dir = std::env::var("XDG_RUNTIME_DIR").ok();
    parse_bus_addresses(env_addr.as_deref(), xdg_runtime_dir.as_deref())
}

fn parse_bus_addresses(env_addr: Option<&str>, xdg_runtime_dir: Option<&str>) -> Vec<BusAddress> {
    if let Some(raw) = env_addr.map(str::trim).filter(|s| !s.is_empty()) {
        return raw
            .split(';')
            .filter_map(|entry| parse_single_address(entry.trim(), xdg_runtime_dir))
            .collect();
    }

    if let Some(xdg) = xdg_runtime_dir.map(str::trim).filter(|s| !s.is_empty()) {
        let candidate = Path::new(xdg).join("bus");
        if candidate.exists() {
            return vec![BusAddress::Path(candidate)];
        }
    }

    Vec::new()
}

fn parse_single_address(entry: &str, xdg_runtime_dir: Option<&str>) -> Option<BusAddress> {
    let (transport, rest) = entry.split_once(':')?;
    if transport != "unix" || rest.is_empty() {
        return None;
    }

    let mut path: Option<Vec<u8>> = None;
    let mut abstract_name: Option<Vec<u8>> = None;
    let mut runtime = false;

    for pair in rest.split(',') {
        if pair.is_empty() {
            continue;
        }
        let (key, value) = pair.split_once('=')?;
        match key {
            "path" => {
                let decoded = unescape_address_value(value)?;
                if decoded.is_empty() {
                    return None;
                }
                path = Some(decoded);
            }
            "abstract" => {
                let decoded = unescape_address_value(value)?;
                if decoded.is_empty() {
                    return None;
                }
                abstract_name = Some(decoded);
            }
            "runtime" if value == "yes" => {
                runtime = true;
            }
            _ => {}
        }
    }

    match (path, abstract_name, runtime) {
        (Some(bytes), None, false) => {
            Some(BusAddress::Path(PathBuf::from(OsString::from_vec(bytes))))
        }
        (None, Some(bytes), false) => Some(BusAddress::Abstract(bytes)),
        (None, None, true) => {
            let xdg = xdg_runtime_dir.map(str::trim).filter(|s| !s.is_empty())?;
            Some(BusAddress::Path(Path::new(xdg).join("bus")))
        }
        _ => None,
    }
}

/// Percent-unescapes a D-Bus address value (`%XX` hex byte sequences; `+` is literal).
fn unescape_address_value(input: &str) -> Option<Vec<u8>> {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' {
            if i + 2 >= bytes.len() {
                return None;
            }
            let hi = decode_hex_nibble(bytes[i + 1])?;
            let lo = decode_hex_nibble(bytes[i + 2])?;
            out.push((hi << 4) | lo);
            i += 3;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    Some(out)
}

fn decode_hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

async fn connect_address(addr: &BusAddress) -> Result<UnixStream, DbusError> {
    match addr {
        BusAddress::Path(path) => Ok(UnixStream::connect(path).await?),
        #[cfg(any(target_os = "linux", target_os = "android"))]
        BusAddress::Abstract(name) => {
            let name = name.clone();
            let std_stream = tokio::task::spawn_blocking(move || {
                use std::os::linux::net::SocketAddrExt;
                let sock_addr = std::os::unix::net::SocketAddr::from_abstract_name(&name)?;
                let stream = std::os::unix::net::UnixStream::connect_addr(&sock_addr)?;
                stream.set_nonblocking(true)?;
                Ok::<_, io::Error>(stream)
            })
            .await
            .map_err(|err| DbusError::Io(io::Error::other(err)))??;
            Ok(UnixStream::from_std(std_stream)?)
        }
        #[cfg(not(any(target_os = "linux", target_os = "android")))]
        BusAddress::Abstract(_) => Err(DbusError::Protocol(
            "abstract Unix sockets are only supported on Linux".to_string(),
        )),
    }
}

/// Encodes a numeric UID as decimal ASCII, then hex-encodes each ASCII byte
/// per the D-Bus SASL `EXTERNAL` specification (e.g. `1000` -> `"31303030"`).
fn encode_uid_hex(uid: u32) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let decimal = uid.to_string();
    let mut out = String::with_capacity(decimal.len() * 2);
    for b in decimal.bytes() {
        out.push(HEX[(b >> 4) as usize] as char);
        out.push(HEX[(b & 0x0f) as usize] as char);
    }
    out
}

async fn read_crlf_line(
    reader: &mut BufReader<UnixStream>,
    max_len: usize,
) -> Result<String, DbusError> {
    let mut buf = Vec::with_capacity(64);
    while buf.len() < max_len {
        let b = reader.read_u8().await?;
        buf.push(b);
        if buf.ends_with(b"\r\n") {
            buf.truncate(buf.len() - 2);
            return String::from_utf8(buf)
                .map_err(|_| DbusError::AuthFailed("non-UTF-8 SASL response".to_string()));
        }
    }
    Err(DbusError::AuthFailed(
        "SASL response exceeded maximum line length".to_string(),
    ))
}

async fn authenticate(stream: &mut BufReader<UnixStream>, uid: u32) -> Result<(), DbusError> {
    let hex_uid = encode_uid_hex(uid);
    let auth_cmd = format!("\0AUTH EXTERNAL {hex_uid}\r\n");
    stream.get_mut().write_all(auth_cmd.as_bytes()).await?;
    stream.get_mut().flush().await?;

    let reply = read_crlf_line(stream, MAX_AUTH_LINE_BYTES).await?;
    if !reply.starts_with("OK ") {
        return Err(DbusError::AuthFailed(reply));
    }

    stream.get_mut().write_all(b"BEGIN\r\n").await?;
    stream.get_mut().flush().await?;
    Ok(())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Endian {
    Little,
    Big,
}

impl Endian {
    fn from_byte(b: u8) -> Result<Self, DbusError> {
        match b {
            b'l' => Ok(Self::Little),
            b'B' => Ok(Self::Big),
            other => Err(DbusError::Protocol(format!(
                "invalid D-Bus endianness byte: 0x{other:02x}"
            ))),
        }
    }

    fn decode_u32(self, bytes: [u8; 4]) -> u32 {
        match self {
            Self::Little => u32::from_le_bytes(bytes),
            Self::Big => u32::from_be_bytes(bytes),
        }
    }
}

fn align_up(pos: usize, align: usize) -> Option<usize> {
    debug_assert!(align.is_power_of_two());
    let mask = align - 1;
    pos.checked_add(mask).map(|v| v & !mask)
}

fn validate_object_path(path: &str) -> Result<(), DbusError> {
    let valid = path == "/"
        || (path.starts_with('/')
            && !path.ends_with('/')
            && !path.contains("//")
            && path
                .bytes()
                .all(|b| b == b'/' || b.is_ascii_alphanumeric() || b == b'_'));
    if valid {
        Ok(())
    } else {
        Err(DbusError::Protocol(format!(
            "invalid D-Bus object path: {path:?}"
        )))
    }
}

struct Encoder {
    buf: Vec<u8>,
}

impl Encoder {
    fn new() -> Self {
        Self { buf: Vec::new() }
    }

    fn align_to(&mut self, align: usize) {
        let pad = (align - (self.buf.len() % align)) % align;
        self.buf.resize(self.buf.len().saturating_add(pad), 0);
    }

    fn write_u8(&mut self, v: u8) {
        self.buf.push(v);
    }

    fn write_u32(&mut self, v: u32) {
        self.align_to(4);
        self.buf.extend_from_slice(&v.to_le_bytes());
    }

    fn write_string(&mut self, s: &str) -> Result<(), DbusError> {
        if s.as_bytes().contains(&0) {
            return Err(DbusError::Protocol(
                "D-Bus string contains interior NUL byte".to_string(),
            ));
        }
        let len = u32::try_from(s.len())
            .map_err(|_| DbusError::Protocol("D-Bus string too long".to_string()))?;
        self.write_u32(len);
        self.buf.extend_from_slice(s.as_bytes());
        self.buf.push(0);
        Ok(())
    }

    fn write_object_path(&mut self, path: &str) -> Result<(), DbusError> {
        validate_object_path(path)?;
        self.write_string(path)
    }

    fn write_signature(&mut self, sig: &str) -> Result<(), DbusError> {
        let len = u8::try_from(sig.len())
            .map_err(|_| DbusError::Protocol("D-Bus signature too long".to_string()))?;
        self.write_u8(len);
        self.buf.extend_from_slice(sig.as_bytes());
        self.buf.push(0);
        Ok(())
    }

    fn write_variant_string(&mut self, s: &str) -> Result<(), DbusError> {
        self.write_signature("s")?;
        self.write_string(s)
    }

    /// Writes a `a{ss}` dictionary. Per the D-Bus wire spec, the 4-byte byte
    /// length is always followed by padding to the 8-byte dict-entry alignment,
    /// even when the dictionary is empty.
    fn write_string_dict(&mut self, entries: &[(&str, &str)]) -> Result<(), DbusError> {
        self.align_to(4);
        let len_pos = self.buf.len();
        self.buf.extend_from_slice(&0u32.to_le_bytes());
        self.align_to(8);
        let data_start = self.buf.len();
        for &(k, v) in entries {
            self.align_to(8);
            self.write_string(k)?;
            self.write_string(v)?;
        }
        let byte_len = u32::try_from(self.buf.len() - data_start)
            .map_err(|_| DbusError::Protocol("D-Bus dict too long".to_string()))?;
        self.buf[len_pos..len_pos + 4].copy_from_slice(&byte_len.to_le_bytes());
        Ok(())
    }

    fn write_header_field_object_path(&mut self, code: u8, path: &str) -> Result<(), DbusError> {
        self.align_to(8);
        self.write_u8(code);
        self.write_signature("o")?;
        self.write_object_path(path)
    }

    fn write_header_field_string(&mut self, code: u8, value: &str) -> Result<(), DbusError> {
        self.align_to(8);
        self.write_u8(code);
        self.write_signature("s")?;
        self.write_string(value)
    }

    fn write_header_field_signature(&mut self, code: u8, sig: &str) -> Result<(), DbusError> {
        self.align_to(8);
        self.write_u8(code);
        self.write_signature("g")?;
        self.write_signature(sig)
    }

    fn into_bytes(self) -> Vec<u8> {
        self.buf
    }
}

fn encode_method_call(
    serial: u32,
    destination: &str,
    path: &str,
    interface: &str,
    member: &str,
    signature: &str,
    body: &[u8],
) -> Result<Vec<u8>, DbusError> {
    if serial == 0 {
        return Err(DbusError::Protocol(
            "D-Bus message serial must be non-zero".to_string(),
        ));
    }
    let body_len = u32::try_from(body.len())
        .map_err(|_| DbusError::Protocol("D-Bus body too large".to_string()))?;

    // Header fields array starts at message offset 16 (already 8-byte aligned),
    // so relative offsets inside `fields` share the exact alignment modulo 8.
    let mut fields = Encoder::new();
    fields.write_header_field_object_path(FIELD_PATH, path)?;
    fields.write_header_field_string(FIELD_INTERFACE, interface)?;
    fields.write_header_field_string(FIELD_MEMBER, member)?;
    fields.write_header_field_string(FIELD_DESTINATION, destination)?;
    if !signature.is_empty() {
        fields.write_header_field_signature(FIELD_SIGNATURE, signature)?;
    }
    let fields_bytes = fields.into_bytes();
    let fields_len = u32::try_from(fields_bytes.len())
        .map_err(|_| DbusError::Protocol("D-Bus header fields too large".to_string()))?;

    let mut msg = Encoder::new();
    msg.write_u8(b'l');
    msg.write_u8(MSG_METHOD_CALL);
    msg.write_u8(0); // flags: expect reply
    msg.write_u8(PROTOCOL_VERSION);
    msg.write_u32(body_len);
    msg.write_u32(serial);
    msg.write_u32(fields_len);
    msg.buf.extend_from_slice(&fields_bytes);
    // Header is always padded to an 8-byte boundary, even when the body is empty.
    msg.align_to(8);
    msg.buf.extend_from_slice(body);
    Ok(msg.into_bytes())
}

struct Decoder<'a> {
    buf: &'a [u8],
    pos: usize,
    endian: Endian,
}

impl<'a> Decoder<'a> {
    fn new(buf: &'a [u8], endian: Endian) -> Self {
        Self {
            buf,
            pos: 0,
            endian,
        }
    }

    fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    fn align_to(&mut self, align: usize) -> Result<(), DbusError> {
        let target = align_up(self.pos, align)
            .ok_or_else(|| DbusError::Protocol("alignment offset overflow".to_string()))?;
        if target > self.buf.len() {
            return Err(DbusError::Protocol(
                "truncated D-Bus message during alignment".to_string(),
            ));
        }
        self.pos = target;
        Ok(())
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], DbusError> {
        let end = self
            .pos
            .checked_add(n)
            .ok_or_else(|| DbusError::Protocol("cursor overflow".to_string()))?;
        if end > self.buf.len() {
            return Err(DbusError::Protocol("truncated D-Bus message".to_string()));
        }
        let slice = &self.buf[self.pos..end];
        self.pos = end;
        Ok(slice)
    }

    fn read_u8(&mut self) -> Result<u8, DbusError> {
        Ok(self.take(1)?[0])
    }

    fn read_u32(&mut self) -> Result<u32, DbusError> {
        self.align_to(4)?;
        let bytes: [u8; 4] = self
            .take(4)?
            .try_into()
            .map_err(|_| DbusError::Protocol("truncated D-Bus u32".to_string()))?;
        Ok(self.endian.decode_u32(bytes))
    }

    fn read_string(&mut self) -> Result<String, DbusError> {
        let len = self.read_u32()? as usize;
        let bytes = self.take(len)?;
        let nul = self.read_u8()?;
        if nul != 0 {
            return Err(DbusError::Protocol(
                "D-Bus string missing NUL terminator".to_string(),
            ));
        }
        if bytes.contains(&0) {
            return Err(DbusError::Protocol(
                "D-Bus string contains interior NUL byte".to_string(),
            ));
        }
        let s = std::str::from_utf8(bytes)
            .map_err(|_| DbusError::Protocol("invalid UTF-8 in D-Bus string".to_string()))?;
        Ok(s.to_string())
    }

    fn read_object_path(&mut self) -> Result<String, DbusError> {
        let path = self.read_string()?;
        validate_object_path(&path)?;
        Ok(path)
    }

    fn read_signature(&mut self) -> Result<String, DbusError> {
        let len = self.read_u8()? as usize;
        let bytes = self.take(len)?;
        let nul = self.read_u8()?;
        if nul != 0 {
            return Err(DbusError::Protocol(
                "D-Bus signature missing NUL terminator".to_string(),
            ));
        }
        let sig = std::str::from_utf8(bytes)
            .map_err(|_| DbusError::Protocol("invalid UTF-8 in D-Bus signature".to_string()))?;
        Ok(sig.to_string())
    }

    fn read_byte_array(&mut self) -> Result<Vec<u8>, DbusError> {
        let len = self.read_u32()? as usize;
        Ok(self.take(len)?.to_vec())
    }

    fn read_object_path_array(&mut self) -> Result<Vec<String>, DbusError> {
        let byte_len = self.read_u32()? as usize;
        // Element alignment for `o` is 4; already 4-byte aligned after reading u32.
        let slice = self.take(byte_len)?;
        let mut sub = Decoder::new(slice, self.endian);
        let mut items = Vec::new();
        while sub.remaining() > 0 {
            items.push(sub.read_object_path()?);
        }
        Ok(items)
    }

    fn skip_variant(&mut self, depth: usize) -> Result<(), DbusError> {
        if depth > MAX_TYPE_DEPTH {
            return Err(DbusError::Protocol(
                "D-Bus variant nesting depth exceeded".to_string(),
            ));
        }
        let sig = self.read_signature()?;
        let bytes = sig.as_bytes();
        if bytes.is_empty() {
            return Err(DbusError::Protocol("empty variant signature".to_string()));
        }
        let end = self.skip_single_value(bytes, 0, depth + 1)?;
        if end != bytes.len() {
            return Err(DbusError::Protocol(format!(
                "variant signature must contain a single complete type: {sig:?}"
            )));
        }
        Ok(())
    }

    fn skip_single_value(
        &mut self,
        sig: &[u8],
        start: usize,
        depth: usize,
    ) -> Result<usize, DbusError> {
        if depth > MAX_TYPE_DEPTH {
            return Err(DbusError::Protocol(
                "D-Bus type nesting depth exceeded".to_string(),
            ));
        }
        let code = *sig
            .get(start)
            .ok_or_else(|| DbusError::Protocol("unexpected end of D-Bus signature".to_string()))?;
        match code {
            b'y' => {
                self.take(1)?;
                Ok(start + 1)
            }
            b'n' | b'q' => {
                self.align_to(2)?;
                self.take(2)?;
                Ok(start + 1)
            }
            b'b' | b'i' | b'u' | b'h' => {
                self.align_to(4)?;
                self.take(4)?;
                Ok(start + 1)
            }
            b'x' | b't' | b'd' => {
                self.align_to(8)?;
                self.take(8)?;
                Ok(start + 1)
            }
            b's' | b'o' => {
                let _ = self.read_string()?;
                Ok(start + 1)
            }
            b'g' => {
                let _ = self.read_signature()?;
                Ok(start + 1)
            }
            b'v' => {
                self.skip_variant(depth)?;
                Ok(start + 1)
            }
            b'a' => {
                let elem_code = *sig
                    .get(start + 1)
                    .ok_or_else(|| DbusError::Protocol("truncated array signature".to_string()))?;
                let elem_align = type_alignment(elem_code)?;
                let next_sig = parse_single_type_end(sig, start, depth)?;
                let byte_len = self.read_u32()? as usize;
                // Array length is always followed by element-alignment padding,
                // even when byte_len == 0.
                self.align_to(elem_align)?;
                self.take(byte_len)?;
                Ok(next_sig)
            }
            b'(' => {
                self.align_to(8)?;
                let mut idx = start + 1;
                if sig.get(idx) == Some(&b')') {
                    return Err(DbusError::Protocol("empty struct signature".to_string()));
                }
                while idx < sig.len() && sig[idx] != b')' {
                    idx = self.skip_single_value(sig, idx, depth + 1)?;
                }
                if sig.get(idx) != Some(&b')') {
                    return Err(DbusError::Protocol("unclosed struct signature".to_string()));
                }
                Ok(idx + 1)
            }
            b'{' => {
                self.align_to(8)?;
                let k_end = self.skip_single_value(sig, start + 1, depth + 1)?;
                let v_end = self.skip_single_value(sig, k_end, depth + 1)?;
                if sig.get(v_end) != Some(&b'}') {
                    return Err(DbusError::Protocol(
                        "unclosed dict entry signature".to_string(),
                    ));
                }
                Ok(v_end + 1)
            }
            other => Err(DbusError::Protocol(format!(
                "unsupported D-Bus signature byte: 0x{other:02x}"
            ))),
        }
    }
}

fn type_alignment(code: u8) -> Result<usize, DbusError> {
    match code {
        b'y' | b'g' | b'v' => Ok(1),
        b'n' | b'q' => Ok(2),
        b'b' | b'i' | b'u' | b'h' | b's' | b'o' | b'a' => Ok(4),
        b'x' | b't' | b'd' | b'(' | b'{' => Ok(8),
        other => Err(DbusError::Protocol(format!(
            "unknown D-Bus type byte: 0x{other:02x}"
        ))),
    }
}

fn is_basic_type(code: u8) -> bool {
    matches!(
        code,
        b'y' | b'b' | b'n' | b'q' | b'i' | b'u' | b'x' | b't' | b'd' | b'h' | b's' | b'o' | b'g'
    )
}

fn parse_single_type_end(sig: &[u8], start: usize, depth: usize) -> Result<usize, DbusError> {
    if depth > MAX_TYPE_DEPTH {
        return Err(DbusError::Protocol(
            "D-Bus signature nesting depth exceeded".to_string(),
        ));
    }
    let code = *sig
        .get(start)
        .ok_or_else(|| DbusError::Protocol("unexpected end of D-Bus signature".to_string()))?;
    match code {
        c if is_basic_type(c) || c == b'v' => Ok(start + 1),
        b'a' => {
            if sig.get(start + 1) == Some(&b'{') {
                let key_code = *sig.get(start + 2).ok_or_else(|| {
                    DbusError::Protocol("truncated dict entry signature".to_string())
                })?;
                if !is_basic_type(key_code) {
                    return Err(DbusError::Protocol(
                        "dict entry key must be a basic type".to_string(),
                    ));
                }
                let v_end = parse_single_type_end(sig, start + 3, depth + 1)?;
                if sig.get(v_end) != Some(&b'}') {
                    return Err(DbusError::Protocol(
                        "unclosed dict entry signature".to_string(),
                    ));
                }
                Ok(v_end + 1)
            } else {
                parse_single_type_end(sig, start + 1, depth + 1)
            }
        }
        b'(' => {
            let mut idx = start + 1;
            if sig.get(idx) == Some(&b')') {
                return Err(DbusError::Protocol("empty struct signature".to_string()));
            }
            while idx < sig.len() && sig[idx] != b')' {
                idx = parse_single_type_end(sig, idx, depth + 1)?;
            }
            if sig.get(idx) != Some(&b')') {
                return Err(DbusError::Protocol("unclosed struct signature".to_string()));
            }
            Ok(idx + 1)
        }
        other => Err(DbusError::Protocol(format!(
            "invalid D-Bus signature byte: 0x{other:02x}"
        ))),
    }
}

#[derive(Debug)]
struct DecodedMessage {
    msg_type: u8,
    endian: Endian,
    reply_serial: Option<u32>,
    error_name: Option<String>,
    body: Vec<u8>,
}

async fn read_message(reader: &mut BufReader<UnixStream>) -> Result<DecodedMessage, DbusError> {
    let mut fixed = [0u8; 16];
    reader.read_exact(&mut fixed).await?;

    let endian = Endian::from_byte(fixed[0])?;
    let msg_type = fixed[1];
    let version = fixed[3];
    if version != PROTOCOL_VERSION {
        return Err(DbusError::Protocol(format!(
            "unsupported D-Bus protocol version: {version}"
        )));
    }

    let body_len = endian.decode_u32([fixed[4], fixed[5], fixed[6], fixed[7]]) as usize;
    let fields_len = endian.decode_u32([fixed[12], fixed[13], fixed[14], fixed[15]]) as usize;

    if fields_len > MAX_FRAME_SECTION_BYTES || body_len > MAX_FRAME_SECTION_BYTES {
        return Err(DbusError::Protocol(format!(
            "D-Bus frame exceeds safety limit (fields={fields_len}, body={body_len})"
        )));
    }

    let padded_fields_len = align_up(fields_len, 8)
        .ok_or_else(|| DbusError::Protocol("header alignment overflow".to_string()))?;
    let mut fields_and_pad = vec![0u8; padded_fields_len];
    reader.read_exact(&mut fields_and_pad).await?;

    let mut body = vec![0u8; body_len];
    reader.read_exact(&mut body).await?;

    let (reply_serial, error_name) = parse_header_fields(&fields_and_pad[..fields_len], endian)?;

    Ok(DecodedMessage {
        msg_type,
        endian,
        reply_serial,
        error_name,
        body,
    })
}

fn parse_header_fields(
    fields_bytes: &[u8],
    endian: Endian,
) -> Result<(Option<u32>, Option<String>), DbusError> {
    let mut dec = Decoder::new(fields_bytes, endian);
    let mut reply_serial = None;
    let mut error_name = None;

    while dec.remaining() > 0 {
        dec.align_to(8)?;
        if dec.remaining() == 0 {
            return Err(DbusError::Protocol(
                "trailing padding inside D-Bus header fields array".to_string(),
            ));
        }
        let field_code = dec.read_u8()?;
        let sig = dec.read_signature()?;
        match (field_code, sig.as_str()) {
            (FIELD_REPLY_SERIAL, "u") => {
                reply_serial = Some(dec.read_u32()?);
            }
            (FIELD_ERROR_NAME, "s") => {
                error_name = Some(dec.read_string()?);
            }
            _ => {
                let sig_bytes = sig.as_bytes();
                if sig_bytes.is_empty() {
                    return Err(DbusError::Protocol(
                        "empty header field variant signature".to_string(),
                    ));
                }
                let end = dec.skip_single_value(sig_bytes, 0, 1)?;
                if end != sig_bytes.len() {
                    return Err(DbusError::Protocol(format!(
                        "invalid header field variant signature: {sig:?}"
                    )));
                }
            }
        }
    }

    Ok((reply_serial, error_name))
}

struct DbusConnection {
    stream: BufReader<UnixStream>,
    next_serial: u32,
}

impl DbusConnection {
    async fn connect(addresses: &[BusAddress]) -> Result<Self, DbusError> {
        if addresses.is_empty() {
            return Err(DbusError::NoBusAddress);
        }

        let mut last_err = None;
        for addr in addresses {
            match Self::connect_one(addr).await {
                Ok(conn) => return Ok(conn),
                Err(err) => last_err = Some(err),
            }
        }

        Err(last_err.unwrap_or(DbusError::NoBusAddress))
    }

    async fn connect_one(addr: &BusAddress) -> Result<Self, DbusError> {
        let unix_stream = connect_address(addr).await?;
        let mut stream = BufReader::new(unix_stream);
        // SAFETY: `geteuid` has no preconditions and always returns the process's
        // effective user ID.
        let uid = unsafe { libc::geteuid() };
        authenticate(&mut stream, uid).await?;
        Ok(Self {
            stream,
            next_serial: 1,
        })
    }

    async fn call(
        &mut self,
        destination: &str,
        path: &str,
        interface: &str,
        member: &str,
        signature: &str,
        body: &[u8],
    ) -> Result<DecodedMessage, DbusError> {
        let serial = self.next_serial;
        self.next_serial = self.next_serial.wrapping_add(1).max(1);

        let frame = encode_method_call(
            serial,
            destination,
            path,
            interface,
            member,
            signature,
            body,
        )?;
        self.stream.get_mut().write_all(&frame).await?;
        self.stream.get_mut().flush().await?;

        loop {
            let msg = read_message(&mut self.stream).await?;
            if msg.reply_serial != Some(serial) {
                continue;
            }
            match msg.msg_type {
                MSG_METHOD_RETURN => return Ok(msg),
                MSG_ERROR => {
                    let name = msg
                        .error_name
                        .unwrap_or_else(|| "org.freedesktop.DBus.Error.Failed".to_string());
                    let message = Decoder::new(&msg.body, msg.endian)
                        .read_string()
                        .unwrap_or_default();
                    return Err(DbusError::RemoteError { name, message });
                }
                _ => continue,
            }
        }
    }
}

fn decode_open_session_reply(body: &[u8], endian: Endian) -> Result<String, DbusError> {
    let mut dec = Decoder::new(body, endian);
    dec.skip_variant(0)?;
    dec.read_object_path()
}

fn decode_search_items_reply(
    body: &[u8],
    endian: Endian,
) -> Result<(Vec<String>, Vec<String>), DbusError> {
    let mut dec = Decoder::new(body, endian);
    let unlocked = dec.read_object_path_array()?;
    let locked = dec.read_object_path_array()?;
    Ok((unlocked, locked))
}

fn decode_get_secret_reply(body: &[u8], endian: Endian) -> Result<Vec<u8>, DbusError> {
    let mut dec = Decoder::new(body, endian);
    // Return type is struct `(oayays)`: align to 8 bytes before the struct.
    dec.align_to(8)?;
    let _session = dec.read_object_path()?;
    let _parameters = dec.read_byte_array()?;
    let secret = dec.read_byte_array()?;
    let _content_type = dec.read_string()?;
    Ok(secret)
}

async fn read_secret_from_addresses(
    addresses: &[BusAddress],
    attributes: &[(&str, &str)],
) -> Result<Option<String>, DbusError> {
    let mut conn = DbusConnection::connect(addresses).await?;

    // 1. Register on the message bus before calling other services.
    conn.call(DBUS_SERVICE, DBUS_PATH, DBUS_INTERFACE, "Hello", "", &[])
        .await?;

    // 2. Open a plain Secret Service session.
    let mut open_body = Encoder::new();
    open_body.write_string("plain")?;
    open_body.write_variant_string("")?;
    let open_reply = conn
        .call(
            SECRET_SERVICE,
            SECRET_PATH,
            SECRET_SERVICE_INTERFACE,
            "OpenSession",
            "sv",
            &open_body.into_bytes(),
        )
        .await?;
    let session_path = decode_open_session_reply(&open_reply.body, open_reply.endian)?;

    // 3. Search for matching keyring items (skip locked items to avoid desktop prompts).
    let mut search_body = Encoder::new();
    search_body.write_string_dict(attributes)?;
    let search_reply = conn
        .call(
            SECRET_SERVICE,
            SECRET_PATH,
            SECRET_SERVICE_INTERFACE,
            "SearchItems",
            "a{ss}",
            &search_body.into_bytes(),
        )
        .await?;
    let (unlocked, _locked) = decode_search_items_reply(&search_reply.body, search_reply.endian)?;
    let Some(item_path) = unlocked.first() else {
        return Ok(None);
    };

    // 4. Fetch the secret bytes from the first unlocked item.
    let mut get_body = Encoder::new();
    get_body.write_object_path(&session_path)?;
    let secret_reply = conn
        .call(
            SECRET_SERVICE,
            item_path,
            SECRET_ITEM_INTERFACE,
            "GetSecret",
            "o",
            &get_body.into_bytes(),
        )
        .await?;
    let secret_bytes = decode_get_secret_reply(&secret_reply.body, secret_reply.endian)?;
    Ok(String::from_utf8(secret_bytes).ok())
}

/// Reads the first unlocked secret matching `attributes` from the desktop
/// Secret Service (`org.freedesktop.secrets`) over the D-Bus session bus.
pub(crate) async fn read_secret(attributes: &[(&str, &str)]) -> Option<String> {
    let addresses = discover_session_bus_addresses();
    read_secret_from_addresses(&addresses, attributes)
        .await
        .ok()
        .flatten()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};
    use tokio::net::UnixListener;

    static TEST_COUNTER: AtomicU64 = AtomicU64::new(0);

    fn unique_temp_dir(prefix: &str) -> crate::sys::util::TempDirGuard {
        let id = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!(
            "agentsterm-dbus-{prefix}-{}-{id}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).expect("create temp dir");
        crate::sys::util::TempDirGuard::from_path(dir)
    }

    // ---- Address parsing & discovery ----

    #[test]
    fn parses_unix_path_and_abstract_addresses() {
        assert_eq!(
            parse_bus_addresses(Some("unix:path=/run/user/1000/bus,guid=deadbeef"), None),
            vec![BusAddress::Path(PathBuf::from("/run/user/1000/bus"))]
        );
        assert_eq!(
            parse_bus_addresses(Some("unix:abstract=/tmp/dbus-abc123,guid=1234"), None),
            vec![BusAddress::Abstract(b"/tmp/dbus-abc123".to_vec())]
        );
    }

    #[test]
    fn percent_unescapes_dbus_address_values() {
        assert_eq!(
            parse_bus_addresses(Some("unix:path=/tmp/my%20dir/sub%2Fbus+1"), None),
            vec![BusAddress::Path(PathBuf::from("/tmp/my dir/sub/bus+1"))]
        );
        assert_eq!(
            parse_bus_addresses(Some("unix:abstract=%2ftmp%2Fdbus%20sock"), None),
            vec![BusAddress::Abstract(b"/tmp/dbus sock".to_vec())]
        );
        // Truncated or non-hex percent escape is rejected.
        assert_eq!(
            parse_bus_addresses(Some("unix:path=/tmp/bad%2"), None),
            vec![]
        );
        assert_eq!(
            parse_bus_addresses(Some("unix:path=/tmp/bad%ZZ"), None),
            vec![]
        );
    }

    #[test]
    fn supports_semicolon_fallback_and_ignores_non_unix_transports() {
        let env = "tcp:host=127.0.0.1,port=1234;autolaunch:;unix:path=/first/bus;;unix:abstract=/second/bus";
        assert_eq!(
            parse_bus_addresses(Some(env), None),
            vec![
                BusAddress::Path(PathBuf::from("/first/bus")),
                BusAddress::Abstract(b"/second/bus".to_vec()),
            ]
        );
    }

    #[test]
    fn falls_back_to_xdg_runtime_dir_bus_when_env_unset_or_empty() {
        let dir = unique_temp_dir("xdg-fallback");
        let bus_path = dir.join("bus");

        // When socket does not exist yet, fallback yields nothing.
        assert_eq!(parse_bus_addresses(None, dir.to_str()), vec![]);
        assert_eq!(parse_bus_addresses(Some(""), dir.to_str()), vec![]);

        // Once $XDG_RUNTIME_DIR/bus exists, both unset and empty env fall back to it.
        std::fs::write(&bus_path, b"").expect("create placeholder bus file");
        assert_eq!(
            parse_bus_addresses(None, dir.to_str()),
            vec![BusAddress::Path(bus_path.clone())]
        );
        assert_eq!(
            parse_bus_addresses(Some("   "), dir.to_str()),
            vec![BusAddress::Path(bus_path.clone())]
        );
        // Explicit `unix:runtime=yes` also resolves via XDG_RUNTIME_DIR.
        assert_eq!(
            parse_bus_addresses(Some("unix:runtime=yes"), dir.to_str()),
            vec![BusAddress::Path(bus_path)]
        );

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn encodes_uid_as_hex_of_decimal_ascii() {
        assert_eq!(encode_uid_hex(0), "30");
        assert_eq!(encode_uid_hex(1000), "31303030");
        assert_eq!(encode_uid_hex(65534), "3635353334");
    }

    // ---- Wire encoding / decoding / alignment ----

    #[test]
    fn encodes_empty_and_populated_string_dicts_with_8_byte_alignment() {
        // Empty a{ss}: 4-byte length (0) + 4 bytes alignment padding to 8 = 8 bytes total.
        let mut empty = Encoder::new();
        empty.write_string_dict(&[]).expect("encode empty dict");
        assert_eq!(empty.into_bytes(), vec![0u8; 8]);

        // Two entries: verify length excludes initial 4-byte alignment pad and aligns 2nd entry to 8.
        let mut dict = Encoder::new();
        dict.write_string_dict(&[("service", "gemini"), ("username", "antigravity")])
            .expect("encode dict");
        let bytes = dict.into_bytes();
        let data_len = u32::from_le_bytes(bytes[0..4].try_into().unwrap()) as usize;
        assert_eq!(&bytes[4..8], &[0, 0, 0, 0]);
        assert_eq!(bytes.len(), 8 + data_len);

        let mut dec = Decoder::new(&bytes[8..], Endian::Little);
        assert_eq!(dec.read_string().unwrap(), "service");
        assert_eq!(dec.read_string().unwrap(), "gemini");
        dec.align_to(8).unwrap();
        assert_eq!(dec.read_string().unwrap(), "username");
        assert_eq!(dec.read_string().unwrap(), "antigravity");
        assert_eq!(dec.remaining(), 0);
    }

    #[test]
    fn method_call_header_always_pads_to_8_byte_boundary() {
        let frame =
            encode_method_call(1, DBUS_SERVICE, DBUS_PATH, DBUS_INTERFACE, "Hello", "", &[])
                .expect("encode Hello");
        assert_eq!(frame[0], b'l');
        assert_eq!(frame[1], MSG_METHOD_CALL);
        assert_eq!(frame[3], PROTOCOL_VERSION);
        let body_len = u32::from_le_bytes(frame[4..8].try_into().unwrap()) as usize;
        let serial = u32::from_le_bytes(frame[8..12].try_into().unwrap());
        let fields_len = u32::from_le_bytes(frame[12..16].try_into().unwrap()) as usize;
        assert_eq!(body_len, 0);
        assert_eq!(serial, 1);
        assert_eq!(frame.len() % 8, 0);
        assert_eq!(frame.len(), align_up(16 + fields_len, 8).unwrap());
    }

    /// Helper encoder supporting both little-endian and big-endian for test fixtures.
    struct TestWriter {
        buf: Vec<u8>,
        endian: Endian,
    }

    impl TestWriter {
        fn new(endian: Endian) -> Self {
            Self {
                buf: Vec::new(),
                endian,
            }
        }

        fn align(&mut self, align: usize) {
            let target = align_up(self.buf.len(), align).unwrap();
            self.buf.resize(target, 0);
        }

        fn u8(&mut self, v: u8) {
            self.buf.push(v);
        }

        fn u32(&mut self, v: u32) {
            self.align(4);
            match self.endian {
                Endian::Little => self.buf.extend_from_slice(&v.to_le_bytes()),
                Endian::Big => self.buf.extend_from_slice(&v.to_be_bytes()),
            }
        }

        fn u64(&mut self, v: u64) {
            self.align(8);
            match self.endian {
                Endian::Little => self.buf.extend_from_slice(&v.to_le_bytes()),
                Endian::Big => self.buf.extend_from_slice(&v.to_be_bytes()),
            }
        }

        fn string(&mut self, s: &str) {
            self.u32(s.len() as u32);
            self.buf.extend_from_slice(s.as_bytes());
            self.u8(0);
        }

        fn signature(&mut self, sig: &str) {
            self.u8(sig.len() as u8);
            self.buf.extend_from_slice(sig.as_bytes());
            self.u8(0);
        }

        fn byte_array(&mut self, data: &[u8]) {
            self.u32(data.len() as u32);
            self.buf.extend_from_slice(data);
        }

        fn object_path_array(&mut self, paths: &[&str]) {
            self.align(4);
            let len_pos = self.buf.len();
            self.u32(0);
            let start = self.buf.len();
            for p in paths {
                self.string(p);
            }
            let byte_len = (self.buf.len() - start) as u32;
            let encoded = match self.endian {
                Endian::Little => byte_len.to_le_bytes(),
                Endian::Big => byte_len.to_be_bytes(),
            };
            self.buf[len_pos..len_pos + 4].copy_from_slice(&encoded);
        }

        fn build_message(
            endian: Endian,
            msg_type: u8,
            serial: u32,
            reply_serial: Option<u32>,
            error_name: Option<&str>,
            signature: Option<&str>,
            body: &[u8],
        ) -> Vec<u8> {
            let mut fields = TestWriter::new(endian);
            if let Some(rs) = reply_serial {
                fields.align(8);
                fields.u8(FIELD_REPLY_SERIAL);
                fields.signature("u");
                fields.u32(rs);
            }
            if let Some(err) = error_name {
                fields.align(8);
                fields.u8(FIELD_ERROR_NAME);
                fields.signature("s");
                fields.string(err);
            }
            if let Some(sig) = signature {
                fields.align(8);
                fields.u8(FIELD_SIGNATURE);
                fields.signature("g");
                fields.signature(sig);
            }

            let mut msg = TestWriter::new(endian);
            msg.u8(match endian {
                Endian::Little => b'l',
                Endian::Big => b'B',
            });
            msg.u8(msg_type);
            msg.u8(0);
            msg.u8(PROTOCOL_VERSION);
            msg.u32(body.len() as u32);
            msg.u32(serial);
            msg.u32(fields.buf.len() as u32);
            msg.buf.extend_from_slice(&fields.buf);
            msg.align(8);
            msg.buf.extend_from_slice(body);
            msg.buf
        }
    }

    #[test]
    fn decodes_replies_in_both_little_and_big_endian() {
        for endian in [Endian::Little, Endian::Big] {
            // OpenSession reply `(v, o)` where variant holds a complex nested struct `(t, a{ss})`.
            let mut open = TestWriter::new(endian);
            open.signature("(ta{ss})");
            open.align(8);
            open.u64(0x1122_3344_5566_7788);
            // Empty a{ss} inside struct: 4-byte len 0 + 4-byte alignment padding to 8.
            open.u32(0);
            open.align(8);
            open.string("/org/freedesktop/secrets/session/s42");
            assert_eq!(
                decode_open_session_reply(&open.buf, endian).unwrap(),
                "/org/freedesktop/secrets/session/s42"
            );

            // OpenSession reply where variant holds byte array `ay` (e.g. DH or empty plain output).
            let mut open_ay = TestWriter::new(endian);
            open_ay.signature("ay");
            open_ay.byte_array(&[1, 2, 3]);
            open_ay.string("/org/freedesktop/secrets/session/s99");
            assert_eq!(
                decode_open_session_reply(&open_ay.buf, endian).unwrap(),
                "/org/freedesktop/secrets/session/s99"
            );

            // SearchItems reply `(ao, ao)` with unlocked and locked items, and empty unlocked.
            let mut search = TestWriter::new(endian);
            search.object_path_array(&["/org/freedesktop/secrets/collection/login/1"]);
            search.object_path_array(&["/org/freedesktop/secrets/collection/login/2"]);
            let (unlocked, locked) = decode_search_items_reply(&search.buf, endian).unwrap();
            assert_eq!(
                unlocked,
                vec!["/org/freedesktop/secrets/collection/login/1"]
            );
            assert_eq!(locked, vec!["/org/freedesktop/secrets/collection/login/2"]);

            let mut search_locked_only = TestWriter::new(endian);
            search_locked_only.object_path_array(&[]);
            search_locked_only.object_path_array(&["/org/freedesktop/secrets/collection/login/9"]);
            let (unlocked, locked) =
                decode_search_items_reply(&search_locked_only.buf, endian).unwrap();
            assert!(unlocked.is_empty());
            assert_eq!(locked.len(), 1);

            // GetSecret reply `(oayays)`.
            let mut secret = TestWriter::new(endian);
            secret.align(8);
            secret.string("/org/freedesktop/secrets/session/s42");
            secret.byte_array(&[]);
            secret.byte_array(b"{\"token\":{\"access_token\":\"secret-123\"}}");
            secret.string("text/plain");
            assert_eq!(
                decode_get_secret_reply(&secret.buf, endian).unwrap(),
                b"{\"token\":{\"access_token\":\"secret-123\"}}"
            );
        }
    }

    #[test]
    fn skips_nested_variants_and_rejects_excessive_depth() {
        // Valid nested variant: v -> v -> a{sv} (empty) followed by u32 sentinel.
        let mut w = TestWriter::new(Endian::Little);
        w.signature("v");
        w.signature("a{sv}");
        w.u32(0);
        w.align(8);
        w.u32(0xDEAD_BEEF);
        let mut dec = Decoder::new(&w.buf, Endian::Little);
        dec.skip_variant(0).unwrap();
        assert_eq!(dec.read_u32().unwrap(), 0xDEAD_BEEF);

        // Excessively deep nested variant must fail rather than stack-overflow.
        let mut deep = Vec::new();
        for _ in 0..80 {
            deep.extend_from_slice(&[1, b'v', 0]);
        }
        deep.extend_from_slice(&[1, b'y', 0, 42]);
        let mut dec = Decoder::new(&deep, Endian::Little);
        assert!(matches!(dec.skip_variant(0), Err(DbusError::Protocol(_))));
    }

    #[tokio::test]
    async fn rejects_oversized_frame_without_allocating() {
        let dir = unique_temp_dir("oversized");
        let sock_path = dir.join("bus");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let server = tokio::spawn(async move {
            let (mut sock, _) = listener.accept().await.unwrap();
            // Send a header claiming a 512 MiB body and immediately close.
            let mut hdr = [0u8; 16];
            hdr[0] = b'l';
            hdr[1] = MSG_METHOD_RETURN;
            hdr[3] = PROTOCOL_VERSION;
            hdr[4..8].copy_from_slice(&(512u32 * 1024 * 1024).to_le_bytes());
            hdr[8..12].copy_from_slice(&1u32.to_le_bytes());
            hdr[12..16].copy_from_slice(&0u32.to_le_bytes());
            let _ = sock.write_all(&hdr).await;
        });

        let client = UnixStream::connect(&sock_path).await.unwrap();
        let mut reader = BufReader::new(client);
        let err = read_message(&mut reader).await.unwrap_err();
        assert!(
            matches!(err, DbusError::Protocol(ref msg) if msg.contains("safety limit")),
            "unexpected error: {err:?}"
        );

        server.await.unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    // ---- End-to-end mock D-Bus Secret Service tests ----

    #[derive(Clone)]
    enum MockBehavior {
        HappyPath {
            endian: Endian,
            secret: Vec<u8>,
            interleave_signal: bool,
        },
        LockedOnly,
        OpenSessionError,
        RejectAuth,
    }

    async fn serve_mock_dbus(stream: UnixStream, behavior: MockBehavior) {
        let mut reader = BufReader::new(stream);
        let auth_line = read_crlf_line(&mut reader, MAX_AUTH_LINE_BYTES)
            .await
            .expect("read auth line");
        // Verify NUL prefix + AUTH EXTERNAL <hex uid>.
        let expected_uid = encode_uid_hex(unsafe { libc::geteuid() });
        assert_eq!(auth_line, format!("\0AUTH EXTERNAL {expected_uid}"));

        if matches!(behavior, MockBehavior::RejectAuth) {
            reader
                .get_mut()
                .write_all(b"REJECTED EXTERNAL\r\n")
                .await
                .unwrap();
            return;
        }

        reader
            .get_mut()
            .write_all(b"OK 0123456789abcdef0123456789abcdef\r\n")
            .await
            .unwrap();
        let begin_line = read_crlf_line(&mut reader, MAX_AUTH_LINE_BYTES)
            .await
            .expect("read BEGIN");
        assert_eq!(begin_line, "BEGIN");

        let mut next_server_serial = 100u32;
        loop {
            // Read incoming client method call.
            let mut fixed = [0u8; 16];
            if reader.read_exact(&mut fixed).await.is_err() {
                break;
            }
            let endian = Endian::from_byte(fixed[0]).unwrap();
            let body_len = endian.decode_u32([fixed[4], fixed[5], fixed[6], fixed[7]]) as usize;
            let client_serial = endian.decode_u32([fixed[8], fixed[9], fixed[10], fixed[11]]);
            let fields_len =
                endian.decode_u32([fixed[12], fixed[13], fixed[14], fixed[15]]) as usize;
            let padded_fields = align_up(fields_len, 8).unwrap();
            let mut fields_buf = vec![0u8; padded_fields];
            reader.read_exact(&mut fields_buf).await.unwrap();
            let mut body = vec![0u8; body_len];
            reader.read_exact(&mut body).await.unwrap();

            // Extract MEMBER and PATH from the client's header fields.
            let mut dec = Decoder::new(&fields_buf[..fields_len], endian);
            let mut member = String::new();
            let mut path = String::new();
            while dec.remaining() > 0 {
                dec.align_to(8).unwrap();
                let code = dec.read_u8().unwrap();
                let sig = dec.read_signature().unwrap();
                match (code, sig.as_str()) {
                    (FIELD_PATH, "o") => path = dec.read_object_path().unwrap(),
                    (FIELD_MEMBER, "s") => member = dec.read_string().unwrap(),
                    _ => {
                        dec.skip_single_value(sig.as_bytes(), 0, 1).unwrap();
                    }
                }
            }

            let reply_endian = match &behavior {
                MockBehavior::HappyPath { endian, .. } => *endian,
                _ => Endian::Little,
            };

            // Optionally inject an interleaved SIGNAL before replying.
            if matches!(
                behavior,
                MockBehavior::HappyPath {
                    interleave_signal: true,
                    ..
                }
            ) {
                let mut sig_body = TestWriter::new(reply_endian);
                sig_body.string(":1.42");
                let signal_frame = TestWriter::build_message(
                    reply_endian,
                    MSG_SIGNAL,
                    next_server_serial,
                    None,
                    None,
                    Some("s"),
                    &sig_body.buf,
                );
                next_server_serial += 1;
                reader.get_mut().write_all(&signal_frame).await.unwrap();
            }

            let reply_frame = match member.as_str() {
                "Hello" => {
                    assert_eq!(path, DBUS_PATH);
                    let mut b = TestWriter::new(reply_endian);
                    b.string(":1.42");
                    TestWriter::build_message(
                        reply_endian,
                        MSG_METHOD_RETURN,
                        next_server_serial,
                        Some(client_serial),
                        None,
                        Some("s"),
                        &b.buf,
                    )
                }
                "OpenSession" => {
                    assert_eq!(path, SECRET_PATH);
                    let mut req = Decoder::new(&body, endian);
                    assert_eq!(req.read_string().unwrap(), "plain");
                    assert_eq!(req.read_signature().unwrap(), "s");
                    assert_eq!(req.read_string().unwrap(), "");

                    if matches!(behavior, MockBehavior::OpenSessionError) {
                        let mut b = TestWriter::new(reply_endian);
                        b.string("The name org.freedesktop.secrets was not provided");
                        TestWriter::build_message(
                            reply_endian,
                            MSG_ERROR,
                            next_server_serial,
                            Some(client_serial),
                            Some("org.freedesktop.DBus.Error.ServiceUnknown"),
                            Some("s"),
                            &b.buf,
                        )
                    } else {
                        let mut b = TestWriter::new(reply_endian);
                        b.signature("s");
                        b.string("");
                        b.string("/org/freedesktop/secrets/session/s1");
                        TestWriter::build_message(
                            reply_endian,
                            MSG_METHOD_RETURN,
                            next_server_serial,
                            Some(client_serial),
                            None,
                            Some("vo"),
                            &b.buf,
                        )
                    }
                }
                "SearchItems" => {
                    assert_eq!(path, SECRET_PATH);
                    // Verify client encoded a{ss} properly.
                    let mut req = Decoder::new(&body, endian);
                    let dict_len = req.read_u32().unwrap() as usize;
                    req.align_to(8).unwrap();
                    let dict_slice = req.take(dict_len).unwrap();
                    let mut d = Decoder::new(dict_slice, endian);
                    let mut pairs = Vec::new();
                    while d.remaining() > 0 {
                        d.align_to(8).unwrap();
                        let k = d.read_string().unwrap();
                        let v = d.read_string().unwrap();
                        pairs.push((k, v));
                    }
                    assert_eq!(
                        pairs,
                        vec![
                            ("service".to_string(), "gemini".to_string()),
                            ("username".to_string(), "antigravity".to_string()),
                        ]
                    );

                    let mut b = TestWriter::new(reply_endian);
                    if matches!(behavior, MockBehavior::LockedOnly) {
                        b.object_path_array(&[]);
                        b.object_path_array(&["/org/freedesktop/secrets/collection/login/7"]);
                    } else {
                        b.object_path_array(&["/org/freedesktop/secrets/collection/login/1"]);
                        b.object_path_array(&[]);
                    }
                    TestWriter::build_message(
                        reply_endian,
                        MSG_METHOD_RETURN,
                        next_server_serial,
                        Some(client_serial),
                        None,
                        Some("aoao"),
                        &b.buf,
                    )
                }
                "GetSecret" => {
                    assert_eq!(path, "/org/freedesktop/secrets/collection/login/1");
                    let mut req = Decoder::new(&body, endian);
                    assert_eq!(
                        req.read_object_path().unwrap(),
                        "/org/freedesktop/secrets/session/s1"
                    );
                    let secret_bytes = match &behavior {
                        MockBehavior::HappyPath { secret, .. } => secret.as_slice(),
                        _ => b"",
                    };
                    let mut b = TestWriter::new(reply_endian);
                    b.align(8);
                    b.string("/org/freedesktop/secrets/session/s1");
                    b.byte_array(&[]);
                    b.byte_array(secret_bytes);
                    b.string("text/plain");
                    TestWriter::build_message(
                        reply_endian,
                        MSG_METHOD_RETURN,
                        next_server_serial,
                        Some(client_serial),
                        None,
                        Some("(oayays)"),
                        &b.buf,
                    )
                }
                other => panic!("unexpected D-Bus method call: {other}"),
            };

            next_server_serial += 1;
            reader.get_mut().write_all(&reply_frame).await.unwrap();
        }
    }

    #[tokio::test]
    async fn end_to_end_happy_path_with_interleaved_signals_and_fallback() {
        let dir = unique_temp_dir("e2e-happy");
        let dead_path = dir.join("does-not-exist");
        let sock_path = dir.join("bus");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let expected = r#"{"token":{"access_token":"tok-e2e"}}"#;
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(
                stream,
                MockBehavior::HappyPath {
                    endian: Endian::Little,
                    secret: expected.as_bytes().to_vec(),
                    interleave_signal: true,
                },
            )
            .await;
        });

        let addrs = vec![BusAddress::Path(dead_path), BusAddress::Path(sock_path)];
        let got = read_secret_from_addresses(
            &addrs,
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap();
        assert_eq!(got.as_deref(), Some(expected));

        server.await.unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn end_to_end_handles_big_endian_server_replies() {
        let dir = unique_temp_dir("e2e-be");
        let sock_path = dir.join("bus");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(
                stream,
                MockBehavior::HappyPath {
                    endian: Endian::Big,
                    secret: b"big-endian-secret".to_vec(),
                    interleave_signal: true,
                },
            )
            .await;
        });

        let got = read_secret_from_addresses(
            &[BusAddress::Path(sock_path)],
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap();
        assert_eq!(got.as_deref(), Some("big-endian-secret"));

        server.await.unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn end_to_end_skips_locked_only_items() {
        let dir = unique_temp_dir("e2e-locked");
        let sock_path = dir.join("bus");
        let listener = UnixListener::bind(&sock_path).unwrap();

        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(stream, MockBehavior::LockedOnly).await;
        });

        let got = read_secret_from_addresses(
            &[BusAddress::Path(sock_path)],
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap();
        assert_eq!(got, None);

        server.await.unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn end_to_end_propagates_remote_error_and_auth_failure() {
        let dir = unique_temp_dir("e2e-errors");

        // 1. Remote D-Bus ERROR reply on OpenSession.
        let sock_err = dir.join("bus-err");
        let listener = UnixListener::bind(&sock_err).unwrap();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(stream, MockBehavior::OpenSessionError).await;
        });
        let err = read_secret_from_addresses(
            &[BusAddress::Path(sock_err)],
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap_err();
        assert!(
            matches!(
                err,
                DbusError::RemoteError { ref name, ref message }
                    if name == "org.freedesktop.DBus.Error.ServiceUnknown"
                        && message.contains("org.freedesktop.secrets")
            ),
            "unexpected error: {err:?}"
        );
        server.await.unwrap();

        // 2. SASL REJECTED auth failure.
        let sock_auth = dir.join("bus-auth");
        let listener = UnixListener::bind(&sock_auth).unwrap();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(stream, MockBehavior::RejectAuth).await;
        });
        let err = read_secret_from_addresses(
            &[BusAddress::Path(sock_auth)],
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap_err();
        assert!(
            matches!(err, DbusError::AuthFailed(ref msg) if msg.contains("REJECTED")),
            "unexpected error: {err:?}"
        );
        server.await.unwrap();

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[tokio::test]
    async fn end_to_end_connects_over_linux_abstract_socket() {
        use std::os::linux::net::SocketAddrExt;

        let id = TEST_COUNTER.fetch_add(1, Ordering::Relaxed);
        let name = format!("agentsterm-dbus-test-{}-{id}", std::process::id()).into_bytes();
        let addr = std::os::unix::net::SocketAddr::from_abstract_name(&name).unwrap();
        let std_listener = std::os::unix::net::UnixListener::bind_addr(&addr).unwrap();
        std_listener.set_nonblocking(true).unwrap();
        let listener = UnixListener::from_std(std_listener).unwrap();

        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            serve_mock_dbus(
                stream,
                MockBehavior::HappyPath {
                    endian: Endian::Little,
                    secret: b"abstract-secret".to_vec(),
                    interleave_signal: false,
                },
            )
            .await;
        });

        let got = read_secret_from_addresses(
            &[BusAddress::Abstract(name)],
            &[("service", "gemini"), ("username", "antigravity")],
        )
        .await
        .unwrap();
        assert_eq!(got.as_deref(), Some("abstract-secret"));

        server.await.unwrap();
    }
}
