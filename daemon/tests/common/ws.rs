//! Shared RFC 6455 WebSocket client (with `permessage-deflate`) for daemon integration tests.

use serde_json::Value;
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::os::unix::io::FromRawFd;
use std::time::{Duration, Instant};

pub struct TestWsClient {
    pub stream: TcpStream,
    negotiated_extensions: Option<String>,
    inflate: Option<flate2::Decompress>,
    pings_received: usize,
}

pub struct TestWsFrameMeta {
    pub frame: TestWsFrame,
    pub wire_len: usize,
    pub compressed: bool,
    pub close_code: Option<u16>,
}

pub enum TestWsFrame {
    Text(String),
    Binary(Vec<u8>),
    Close,
}

pub fn raw_deflate_message(input: &[u8]) -> Vec<u8> {
    let mut comp = flate2::Compress::new(flate2::Compression::fast(), false);
    let mut out = Vec::with_capacity(input.len() / 2 + 64);
    let mut offset = 0usize;
    let mut chunk = [0u8; 4096];
    while offset < input.len() {
        let before_in = comp.total_in() as usize;
        let before_out = comp.total_out() as usize;
        comp.compress(&input[offset..], &mut chunk, flate2::FlushCompress::None)
            .expect("deflate compress");
        offset += comp.total_in() as usize - before_in;
        out.extend_from_slice(&chunk[..(comp.total_out() as usize - before_out)]);
    }
    loop {
        let before_out = comp.total_out() as usize;
        let status = comp
            .compress(&[], &mut chunk, flate2::FlushCompress::Sync)
            .expect("deflate sync flush");
        let produced = comp.total_out() as usize - before_out;
        out.extend_from_slice(&chunk[..produced]);
        if produced == 0 && status == flate2::Status::Ok {
            break;
        }
        if out.ends_with(&[0x00, 0x00, 0xff, 0xff]) && produced < chunk.len() {
            break;
        }
    }
    if out.ends_with(&[0x00, 0x00, 0xff, 0xff]) {
        out.truncate(out.len() - 4);
    }
    out
}

impl TestWsClient {
    pub fn connect(port: u16, path_and_query: &str, token: Option<&str>) -> Result<Self, u16> {
        Self::connect_with_headers(port, path_and_query, token, &[])
    }

    pub fn connect_with_deflate(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
    ) -> Result<Self, u16> {
        Self::connect_with_headers(
            port,
            path_and_query,
            token,
            &[("Sec-WebSocket-Extensions", "permessage-deflate")],
        )
    }

    pub fn negotiated_extensions(&self) -> Option<&str> {
        self.negotiated_extensions.as_deref()
    }

    pub fn take_pings_received(&mut self) -> usize {
        std::mem::take(&mut self.pings_received)
    }

    pub fn connect_with_headers(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
        extra_headers: &[(&str, &str)],
    ) -> Result<Self, u16> {
        let stream = TcpStream::connect(("127.0.0.1", port)).expect("connect ws");
        Self::handshake_stream(stream, port, path_and_query, token, extra_headers)
    }

    pub fn connect_with_rcvbuf(
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
        rcvbuf_bytes: i32,
    ) -> Result<Self, u16> {
        let addr: SocketAddr = format!("127.0.0.1:{port}").parse().unwrap();
        // SAFETY: standard POSIX socket creation, SO_RCVBUF option before connect, and ownership transfer.
        let stream = unsafe {
            let fd = libc::socket(libc::AF_INET, libc::SOCK_STREAM, 0);
            assert!(fd >= 0, "socket() failed");
            let val: libc::c_int = rcvbuf_bytes;
            let rc = libc::setsockopt(
                fd,
                libc::SOL_SOCKET,
                libc::SO_RCVBUF,
                (&raw const val).cast::<libc::c_void>(),
                std::mem::size_of::<libc::c_int>() as libc::socklen_t,
            );
            assert_eq!(rc, 0, "setsockopt(SO_RCVBUF) failed");
            let sa = match addr {
                SocketAddr::V4(v4) => libc::sockaddr_in {
                    sin_family: libc::AF_INET as libc::sa_family_t,
                    sin_port: v4.port().to_be(),
                    sin_addr: libc::in_addr {
                        s_addr: u32::from_ne_bytes(v4.ip().octets()),
                    },
                    sin_zero: [0; 8],
                },
                SocketAddr::V6(_) => unreachable!(),
            };
            let rc = libc::connect(
                fd,
                (&raw const sa).cast::<libc::sockaddr>(),
                std::mem::size_of::<libc::sockaddr_in>() as libc::socklen_t,
            );
            assert_eq!(rc, 0, "connect() failed");
            TcpStream::from_raw_fd(fd)
        };
        Self::handshake_stream(stream, port, path_and_query, token, &[])
    }

    fn handshake_stream(
        mut stream: TcpStream,
        port: u16,
        path_and_query: &str,
        token: Option<&str>,
        extra_headers: &[(&str, &str)],
    ) -> Result<Self, u16> {
        stream
            .set_read_timeout(Some(Duration::from_secs(5)))
            .unwrap();
        let mut req = format!(
            "GET {path_and_query} HTTP/1.1\r\n\
             Host: 127.0.0.1:{port}\r\n\
             Upgrade: websocket\r\n\
             Connection: Upgrade\r\n\
             Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\
             Sec-WebSocket-Version: 13\r\n"
        );
        if let Some(tok) = token {
            req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
        }
        for (name, value) in extra_headers {
            req.push_str(&format!("{name}: {value}\r\n"));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        stream.flush().unwrap();

        let mut header_buf = Vec::new();
        let mut b = [0u8; 1];
        while !header_buf.ends_with(b"\r\n\r\n") {
            stream.read_exact(&mut b).unwrap();
            header_buf.push(b[0]);
        }
        let header_str = String::from_utf8_lossy(&header_buf);
        let status: u16 = header_str
            .lines()
            .next()
            .unwrap_or("")
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse().ok())
            .unwrap_or(0);
        if status != 101 {
            return Err(status);
        }
        let negotiated_extensions = header_str.lines().skip(1).find_map(|line| {
            let (name, value) = line.split_once(':')?;
            if name.trim().eq_ignore_ascii_case("sec-websocket-extensions") {
                Some(value.trim().to_string())
            } else {
                None
            }
        });
        let inflate = negotiated_extensions
            .as_deref()
            .filter(|ext| ext.contains("permessage-deflate"))
            .map(|_| flate2::Decompress::new(false));
        Ok(Self {
            stream,
            negotiated_extensions,
            inflate,
            pings_received: 0,
        })
    }

    pub fn send_raw_frame(&mut self, first_byte: u8, payload: &[u8]) {
        let mask = [0x12u8, 0x34, 0x56, 0x78];
        let mut out = Vec::with_capacity(14 + payload.len());
        out.push(first_byte);
        let len = payload.len();
        if len < 126 {
            out.push(0x80 | (len as u8));
        } else if len <= 65535 {
            out.push(0x80 | 126);
            out.extend_from_slice(&(len as u16).to_be_bytes());
        } else {
            out.push(0x80 | 127);
            out.extend_from_slice(&(len as u64).to_be_bytes());
        }
        out.extend_from_slice(&mask);
        for (i, byte) in payload.iter().enumerate() {
            out.push(byte ^ mask[i % 4]);
        }
        self.stream.write_all(&out).unwrap();
        self.stream.flush().unwrap();
    }

    pub fn send_frame(&mut self, opcode: u8, payload: &[u8]) {
        self.send_raw_frame(0x80 | opcode, payload);
    }

    pub fn send_compressed_text(&mut self, text: &str) {
        let compressed = raw_deflate_message(text.as_bytes());
        // FIN (0x80) | RSV1 (0x40) | OpCode::Text (0x1)
        self.send_raw_frame(0xC1, &compressed);
    }

    pub fn send_text(&mut self, text: &str) {
        self.send_frame(0x1, text.as_bytes());
    }

    pub fn send_binary(&mut self, data: &[u8]) {
        self.send_frame(0x2, data);
    }

    pub fn send_close(&mut self) {
        let _ = self.stream.write_all(&[0x88, 0x80, 0x12, 0x34, 0x56, 0x78]);
        let _ = self.stream.flush();
    }

    pub fn subscribe_tab(
        &mut self,
        tab_id: &str,
        sync_id: u64,
        stream_epoch: Option<&str>,
        after_seq: Option<u64>,
    ) -> Value {
        let mut payload = serde_json::json!({
            "type": "tab_subscribe",
            "tabId": tab_id,
            "syncId": sync_id,
        });
        if let Some(ep) = stream_epoch {
            payload["streamEpoch"] = serde_json::json!(ep);
        }
        if let Some(seq) = after_seq {
            payload["afterSeq"] = serde_json::json!(seq);
        }
        self.send_text(&payload.to_string());
        read_ws_event_of_type(self, "tab_sync")
    }

    pub fn unsubscribe_tab(&mut self, tab_id: Option<&str>) {
        let payload = match tab_id {
            Some(id) => serde_json::json!({ "type": "tab_unsubscribe", "tabId": id }),
            None => serde_json::json!({ "type": "tab_unsubscribe" }),
        };
        self.send_text(&payload.to_string());
    }

    pub fn read_frame(&mut self) -> Option<TestWsFrame> {
        self.read_frame_with_meta().map(|meta| meta.frame)
    }

    fn inflate_frame_payload(&mut self, mut payload: Vec<u8>) -> Vec<u8> {
        let inflate = self
            .inflate
            .as_mut()
            .expect("received RSV1 compressed frame without negotiated permessage-deflate");
        payload.extend_from_slice(&[0x00, 0x00, 0xff, 0xff]);
        let mut inflated = Vec::with_capacity(payload.len() * 4 + 64);
        let mut offset = 0usize;
        let mut chunk = [0u8; 8192];
        while offset < payload.len() {
            let before_in = inflate.total_in() as usize;
            let before_out = inflate.total_out() as usize;
            inflate
                .decompress(
                    &payload[offset..],
                    &mut chunk,
                    flate2::FlushDecompress::Sync,
                )
                .expect("inflate permessage-deflate frame");
            let consumed = inflate.total_in() as usize - before_in;
            let produced = inflate.total_out() as usize - before_out;
            offset += consumed;
            inflated.extend_from_slice(&chunk[..produced]);
            if consumed == 0 && produced == 0 {
                break;
            }
        }
        inflated
    }

    pub fn read_frame_with_meta(&mut self) -> Option<TestWsFrameMeta> {
        loop {
            let mut hdr = [0u8; 2];
            if self.stream.read_exact(&mut hdr).is_err() {
                return None;
            }
            let rsv1 = (hdr[0] & 0x40) != 0;
            let opcode = hdr[0] & 0x0F;
            let masked = (hdr[1] & 0x80) != 0;
            let mut len = (hdr[1] & 0x7F) as u64;
            if len == 126 {
                let mut ext = [0u8; 2];
                self.stream.read_exact(&mut ext).ok()?;
                len = u16::from_be_bytes(ext) as u64;
            } else if len == 127 {
                let mut ext = [0u8; 8];
                self.stream.read_exact(&mut ext).ok()?;
                len = u64::from_be_bytes(ext);
            }
            let mask_key = if masked {
                let mut m = [0u8; 4];
                self.stream.read_exact(&mut m).ok()?;
                Some(m)
            } else {
                None
            };
            let mut payload = vec![0u8; len as usize];
            if len > 0 {
                self.stream.read_exact(&mut payload).ok()?;
            }
            if let Some(m) = mask_key {
                for (i, byte) in payload.iter_mut().enumerate() {
                    *byte ^= m[i % 4];
                }
            }
            let wire_len = payload.len();
            if rsv1 && (opcode == 0x1 || opcode == 0x2) {
                payload = self.inflate_frame_payload(payload);
            }
            match opcode {
                0x1 => {
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Text(String::from_utf8_lossy(&payload).into_owned()),
                        wire_len,
                        compressed: rsv1,
                        close_code: None,
                    });
                }
                0x2 => {
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Binary(payload),
                        wire_len,
                        compressed: rsv1,
                        close_code: None,
                    });
                }
                0x8 => {
                    let close_code = if payload.len() >= 2 {
                        Some(u16::from_be_bytes([payload[0], payload[1]]))
                    } else {
                        None
                    };
                    return Some(TestWsFrameMeta {
                        frame: TestWsFrame::Close,
                        wire_len,
                        compressed: false,
                        close_code,
                    });
                }
                0x9 => {
                    self.pings_received += 1;
                    self.send_frame(0xA, &payload);
                }
                _ => continue,
            }
        }
    }
}

pub fn read_pty_until_contains(
    ws: &mut TestWsClient,
    last_seq: &mut u64,
    needle: &str,
    timeout: Duration,
) -> String {
    let deadline = Instant::now() + timeout;
    let mut text = String::new();
    while Instant::now() < deadline {
        ws.stream
            .set_read_timeout(Some(Duration::from_millis(250)))
            .unwrap();
        if let Some(TestWsFrame::Binary(frame)) = ws.read_frame() {
            assert!(frame.len() >= 8);
            let seq = u64::from_be_bytes(frame[..8].try_into().unwrap());
            let chunk = &frame[8..];
            *last_seq = (*last_seq).max(seq + chunk.len() as u64);
            text.push_str(&String::from_utf8_lossy(chunk));
            if text.contains(needle) {
                return text;
            }
        }
    }
    panic!("Timed out waiting for PTY output containing {needle:?}; got: {text:?}");
}

pub fn read_ws_event_of_type(ws: &mut TestWsClient, wanted: &str) -> Value {
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if let Some(TestWsFrame::Text(txt)) = ws.read_frame() {
            if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                if v.get("type").and_then(Value::as_str) == Some(wanted) {
                    return v;
                }
            }
        }
    }
    panic!("Timed out waiting for WS event of type '{wanted}'");
}
