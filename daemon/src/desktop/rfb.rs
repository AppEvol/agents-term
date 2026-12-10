//! The part of the RFB (VNC) protocol the daemon needs to read the screen of its own `Xvnc`
//! and to pass a viewer's taps and keys on to it.
//!
//! The client asks for one pixel format and for the `Raw` encoding only. The connection is a
//! local Unix socket, so compressing in `Xvnc` would cost more than it saves, and `Raw` keeps
//! the parser small. Protocol reference: <https://github.com/rfbproto/rfbproto>.

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadHalf, WriteHalf};

/// Bytes per pixel of the format the client asks for (red, green, blue, unused).
pub(super) const BYTES_PER_PIXEL: usize = 4;
/// Largest screen edge the client accepts. `Xvnc` itself stops at 16384.
pub(super) const MAX_SCREEN_EDGE: u16 = 4096;

const PROTOCOL_VERSION: &[u8; 12] = b"RFB 003.008\n";
const SECURITY_NONE: u8 = 1;
const ENCODING_RAW: i32 = 0;
const ENCODING_DESKTOP_SIZE: i32 = -223;
const MAX_REASON_BYTES: u32 = 4096;
const MAX_NAME_BYTES: u32 = 4096;

const CLIENT_SET_PIXEL_FORMAT: u8 = 0;
const CLIENT_SET_ENCODINGS: u8 = 2;
const CLIENT_UPDATE_REQUEST: u8 = 3;
const CLIENT_KEY_EVENT: u8 = 4;
const CLIENT_POINTER_EVENT: u8 = 5;
const SERVER_FRAMEBUFFER_UPDATE: u8 = 0;
const SERVER_SET_COLOUR_MAP: u8 = 1;
const SERVER_BELL: u8 = 2;
const SERVER_CUT_TEXT: u8 = 3;

#[derive(Debug, thiserror::Error)]
pub(super) enum RfbError {
    #[error("display connection failed: {0}")]
    Io(#[from] std::io::Error),
    #[error("display protocol error: {0}")]
    Protocol(String),
}

fn protocol_error<T>(message: impl Into<String>) -> Result<T, RfbError> {
    Err(RfbError::Protocol(message.into()))
}

/// A rectangle of the screen, in pixels.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) struct Rect {
    pub x: u16,
    pub y: u16,
    pub w: u16,
    pub h: u16,
}

impl Rect {
    pub(super) fn area(self) -> u32 {
        u32::from(self.w) * u32::from(self.h)
    }

    /// The smallest rectangle that covers both.
    pub(super) fn union(self, other: Rect) -> Rect {
        let x = self.x.min(other.x);
        let y = self.y.min(other.y);
        let right =
            (u32::from(self.x) + u32::from(self.w)).max(u32::from(other.x) + u32::from(other.w));
        let bottom =
            (u32::from(self.y) + u32::from(self.h)).max(u32::from(other.y) + u32::from(other.h));
        Rect {
            x,
            y,
            // Both rectangles fit a screen whose edges fit u16, so the union does too.
            w: (right - u32::from(x)) as u16,
            h: (bottom - u32::from(y)) as u16,
        }
    }
}

/// The client's copy of the screen: `width * height` pixels of red, green, blue, unused.
#[derive(Debug, Default)]
pub(super) struct Framebuffer {
    width: u16,
    height: u16,
    pixels: Vec<u8>,
}

impl Framebuffer {
    fn new(width: u16, height: u16) -> Result<Self, RfbError> {
        if width == 0 || height == 0 || width > MAX_SCREEN_EDGE || height > MAX_SCREEN_EDGE {
            return protocol_error(format!("unsupported screen size {width}x{height}"));
        }
        Ok(Self {
            width,
            height,
            pixels: vec![0; usize::from(width) * usize::from(height) * BYTES_PER_PIXEL],
        })
    }

    pub(super) fn width(&self) -> u16 {
        self.width
    }

    pub(super) fn height(&self) -> u16 {
        self.height
    }

    pub(super) fn bounds(&self) -> Rect {
        Rect {
            x: 0,
            y: 0,
            w: self.width,
            h: self.height,
        }
    }

    fn contains(&self, rect: Rect) -> bool {
        u32::from(rect.x) + u32::from(rect.w) <= u32::from(self.width)
            && u32::from(rect.y) + u32::from(rect.h) <= u32::from(self.height)
    }

    /// The pixels of one row of `rect`. `row` counts from the top of `rect`.
    fn row_mut(&mut self, rect: Rect, row: u16) -> &mut [u8] {
        let start = (usize::from(rect.y) + usize::from(row)) * usize::from(self.width)
            + usize::from(rect.x);
        &mut self.pixels[start * BYTES_PER_PIXEL..(start + usize::from(rect.w)) * BYTES_PER_PIXEL]
    }

    /// Copies the pixels of `rect` into `out` as one contiguous block. `rect` must lie inside
    /// the screen.
    pub(super) fn copy_rect(&self, rect: Rect, out: &mut Vec<u8>) {
        out.clear();
        if rect == self.bounds() {
            out.extend_from_slice(&self.pixels);
            return;
        }
        let stride = usize::from(self.width) * BYTES_PER_PIXEL;
        let len = usize::from(rect.w) * BYTES_PER_PIXEL;
        for row in 0..usize::from(rect.h) {
            let start =
                (usize::from(rect.y) + row) * stride + usize::from(rect.x) * BYTES_PER_PIXEL;
            out.extend_from_slice(&self.pixels[start..start + len]);
        }
    }
}

/// What one framebuffer update changed.
#[derive(Debug, Default, PartialEq, Eq)]
pub(super) struct Update {
    /// Rectangles with new pixels, in the order the server sent them.
    pub dirty: Vec<Rect>,
    /// The screen changed size. The framebuffer is blank and needs a full update.
    pub resized: bool,
}

/// The `FramebufferUpdateRequest` for the whole screen. An incremental request is answered once
/// something on the screen has changed; a full one is answered right away with the whole screen.
pub(super) fn update_request(framebuffer: &Framebuffer, incremental: bool) -> [u8; 10] {
    let mut message = [0u8; 10];
    message[0] = CLIENT_UPDATE_REQUEST;
    message[1] = u8::from(incremental);
    message[6..8].copy_from_slice(&framebuffer.width.to_be_bytes());
    message[8..10].copy_from_slice(&framebuffer.height.to_be_bytes());
    message
}

/// Something a viewer does on the screen.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum InputEvent {
    /// The pointer is at `x`, `y` with the buttons of `buttons` held down (bit 0 is the left
    /// button). A click is one event with the bit set and one without.
    Pointer { buttons: u8, x: u16, y: u16 },
    /// The key with the X11 keysym `keysym` went down or up.
    Key { down: bool, keysym: u32 },
}

impl InputEvent {
    /// The RFB `PointerEvent` or `KeyEvent` message for the event.
    pub(super) fn encode(self) -> Vec<u8> {
        match self {
            Self::Pointer { buttons, x, y } => {
                let mut message = vec![CLIENT_POINTER_EVENT, buttons];
                message.extend_from_slice(&x.to_be_bytes());
                message.extend_from_slice(&y.to_be_bytes());
                message
            }
            Self::Key { down, keysym } => {
                let mut message = vec![CLIENT_KEY_EVENT, u8::from(down), 0, 0];
                message.extend_from_slice(&keysym.to_be_bytes());
                message
            }
        }
    }
}

/// An RFB connection after the handshake.
pub(super) struct RfbClient<S> {
    stream: S,
}

impl<S: AsyncRead + AsyncWrite + Unpin> RfbClient<S> {
    /// Runs the handshake and returns the client with a blank framebuffer of the screen's size.
    pub(super) async fn connect(mut stream: S) -> Result<(Self, Framebuffer), RfbError> {
        let mut version = [0u8; 12];
        stream.read_exact(&mut version).await?;
        // 3.8 is from 2010 and every TigerVNC speaks it. Older servers answer the security
        // step differently, and nothing here needs to support them.
        if &version != PROTOCOL_VERSION {
            return protocol_error("the display server does not speak RFB 3.8");
        }
        stream.write_all(PROTOCOL_VERSION).await?;

        let type_count = stream.read_u8().await?;
        if type_count == 0 {
            let reason = read_reason(&mut stream).await?;
            return protocol_error(format!(
                "the display server refused the connection: {reason}"
            ));
        }
        let mut types = vec![0u8; usize::from(type_count)];
        stream.read_exact(&mut types).await?;
        if !types.contains(&SECURITY_NONE) {
            return protocol_error("the display server asks for a password");
        }
        stream.write_u8(SECURITY_NONE).await?;
        if stream.read_u32().await? != 0 {
            let reason = read_reason(&mut stream).await?;
            return protocol_error(format!(
                "the display server refused the connection: {reason}"
            ));
        }

        // ClientInit: shared, so other viewers stay connected.
        stream.write_u8(1).await?;
        let width = stream.read_u16().await?;
        let height = stream.read_u16().await?;
        let mut server_pixel_format = [0u8; 16];
        stream.read_exact(&mut server_pixel_format).await?;
        let name_len = stream.read_u32().await?;
        if name_len > MAX_NAME_BYTES {
            return protocol_error("the display name is too long");
        }
        skip(&mut stream, u64::from(name_len)).await?;
        let framebuffer = Framebuffer::new(width, height)?;

        let mut setup = Vec::with_capacity(32);
        // SetPixelFormat: 32 bits per pixel, depth 24, little-endian, true colour, with red in
        // the lowest byte. On the wire a pixel is then red, green, blue, unused.
        setup.extend_from_slice(&[CLIENT_SET_PIXEL_FORMAT, 0, 0, 0]);
        setup.extend_from_slice(&[32, 24, 0, 1]);
        for max in [255u16, 255, 255] {
            setup.extend_from_slice(&max.to_be_bytes());
        }
        setup.extend_from_slice(&[0, 8, 16, 0, 0, 0]);
        setup.extend_from_slice(&[CLIENT_SET_ENCODINGS, 0, 0, 2]);
        setup.extend_from_slice(&ENCODING_RAW.to_be_bytes());
        setup.extend_from_slice(&ENCODING_DESKTOP_SIZE.to_be_bytes());
        stream.write_all(&setup).await?;
        stream.flush().await?;
        Ok((Self { stream }, framebuffer))
    }

    /// Asks for the next update. See [`update_request`].
    #[cfg(test)]
    pub(super) async fn request_update(
        &mut self,
        framebuffer: &Framebuffer,
        incremental: bool,
    ) -> Result<(), RfbError> {
        self.stream
            .write_all(&update_request(framebuffer, incremental))
            .await?;
        self.stream.flush().await?;
        Ok(())
    }

    /// Separates reading from writing. Reading an update cannot be interrupted, and a viewer's
    /// input must not wait for the screen to change, so the two sides run independently.
    pub(super) fn into_split(self) -> (RfbClient<ReadHalf<S>>, WriteHalf<S>) {
        let (reader, writer) = tokio::io::split(self.stream);
        (RfbClient { stream: reader }, writer)
    }
}

impl<S: AsyncRead + Unpin> RfbClient<S> {
    /// Reads server messages until one framebuffer update has been applied to `framebuffer`.
    ///
    /// Not cancel-safe: dropping the future in the middle of a message leaves the stream out
    /// of step, so the connection has to be dropped with it.
    pub(super) async fn read_update(
        &mut self,
        framebuffer: &mut Framebuffer,
    ) -> Result<Update, RfbError> {
        loop {
            match self.stream.read_u8().await? {
                SERVER_FRAMEBUFFER_UPDATE => return self.read_rects(framebuffer).await,
                SERVER_SET_COLOUR_MAP => {
                    let mut header = [0u8; 5];
                    self.stream.read_exact(&mut header).await?;
                    let colours = u16::from_be_bytes([header[3], header[4]]);
                    skip(&mut self.stream, u64::from(colours) * 6).await?;
                }
                SERVER_BELL => {}
                SERVER_CUT_TEXT => {
                    let mut header = [0u8; 7];
                    self.stream.read_exact(&mut header).await?;
                    let len = u32::from_be_bytes([header[3], header[4], header[5], header[6]]);
                    skip(&mut self.stream, u64::from(len)).await?;
                }
                other => return protocol_error(format!("unknown message type {other}")),
            }
        }
    }

    async fn read_rects(&mut self, framebuffer: &mut Framebuffer) -> Result<Update, RfbError> {
        self.stream.read_u8().await?;
        let count = self.stream.read_u16().await?;
        let mut update = Update::default();
        for _ in 0..count {
            let mut header = [0u8; 12];
            self.stream.read_exact(&mut header).await?;
            let field = |i: usize| u16::from_be_bytes([header[i], header[i + 1]]);
            let rect = Rect {
                x: field(0),
                y: field(2),
                w: field(4),
                h: field(6),
            };
            match i32::from_be_bytes([header[8], header[9], header[10], header[11]]) {
                ENCODING_RAW => {
                    if !framebuffer.contains(rect) {
                        return protocol_error("an update lies outside the screen");
                    }
                    if rect.area() == 0 {
                        continue;
                    }
                    for row in 0..rect.h {
                        self.stream
                            .read_exact(framebuffer.row_mut(rect, row))
                            .await?;
                    }
                    update.dirty.push(rect);
                }
                ENCODING_DESKTOP_SIZE => {
                    *framebuffer = Framebuffer::new(rect.w, rect.h)?;
                    update.dirty.clear();
                    update.resized = true;
                }
                other => return protocol_error(format!("unknown encoding {other}")),
            }
        }
        Ok(update)
    }
}

async fn read_reason<S: AsyncRead + Unpin>(stream: &mut S) -> Result<String, RfbError> {
    let len = stream.read_u32().await?.min(MAX_REASON_BYTES);
    let mut reason = vec![0u8; len as usize];
    stream.read_exact(&mut reason).await?;
    Ok(String::from_utf8_lossy(&reason).into_owned())
}

async fn skip<S: AsyncRead + Unpin>(stream: &mut S, len: u64) -> Result<(), RfbError> {
    let skipped = tokio::io::copy(&mut stream.take(len), &mut tokio::io::sink()).await?;
    if skipped == len {
        Ok(())
    } else {
        Err(std::io::Error::from(std::io::ErrorKind::UnexpectedEof).into())
    }
}

#[cfg(test)]
pub(super) mod tests {
    use super::*;
    use proptest::prelude::*;
    use tokio::io::duplex;

    /// The bytes a server sends up to and including `ServerInit`.
    pub(in crate::desktop) fn server_hello(width: u16, height: u16) -> Vec<u8> {
        let mut bytes = PROTOCOL_VERSION.to_vec();
        bytes.extend_from_slice(&[1, SECURITY_NONE]);
        bytes.extend_from_slice(&0u32.to_be_bytes());
        bytes.extend_from_slice(&width.to_be_bytes());
        bytes.extend_from_slice(&height.to_be_bytes());
        bytes.extend_from_slice(&[0u8; 16]);
        bytes.extend_from_slice(&4u32.to_be_bytes());
        bytes.extend_from_slice(b"test");
        bytes
    }

    fn update_header(rects: u16) -> Vec<u8> {
        let mut bytes = vec![SERVER_FRAMEBUFFER_UPDATE, 0];
        bytes.extend_from_slice(&rects.to_be_bytes());
        bytes
    }

    fn rect_header(rect: Rect, encoding: i32) -> Vec<u8> {
        let mut bytes = Vec::new();
        for value in [rect.x, rect.y, rect.w, rect.h] {
            bytes.extend_from_slice(&value.to_be_bytes());
        }
        bytes.extend_from_slice(&encoding.to_be_bytes());
        bytes
    }

    /// A raw rectangle filled with one colour.
    pub(in crate::desktop) fn raw_rect(rect: Rect, rgb: [u8; 3]) -> Vec<u8> {
        let mut bytes = rect_header(rect, ENCODING_RAW);
        for _ in 0..rect.area() {
            bytes.extend_from_slice(&[rgb[0], rgb[1], rgb[2], 0]);
        }
        bytes
    }

    pub(in crate::desktop) fn update_message(rects: &[(Rect, [u8; 3])]) -> Vec<u8> {
        let mut bytes = update_header(rects.len() as u16);
        for (rect, rgb) in rects {
            bytes.extend(raw_rect(*rect, *rgb));
        }
        bytes
    }

    fn rect(x: u16, y: u16, w: u16, h: u16) -> Rect {
        Rect { x, y, w, h }
    }

    /// Connects a client to a server that sends `script` and then closes.
    pub(in crate::desktop) async fn connect_scripted(
        script: Vec<u8>,
    ) -> Result<(RfbClient<tokio::io::DuplexStream>, Framebuffer), RfbError> {
        let (client_end, mut server_end) = duplex(1 << 20);
        tokio::spawn(async move {
            server_end.write_all(&script).await.unwrap();
            server_end.shutdown().await.unwrap();
            // Keep reading so that the client's writes do not fail before it reads the script.
            let _ = tokio::io::copy(&mut server_end, &mut tokio::io::sink()).await;
        });
        RfbClient::connect(client_end).await
    }

    fn pixel(framebuffer: &Framebuffer, x: u16, y: u16) -> [u8; 3] {
        let mut out = Vec::new();
        framebuffer.copy_rect(rect(x, y, 1, 1), &mut out);
        [out[0], out[1], out[2]]
    }

    #[tokio::test]
    async fn handshake_asks_for_raw_rgbx_pixels_and_applies_updates() {
        let (client_end, mut server_end) = duplex(1 << 20);
        let server = tokio::spawn(async move {
            server_end.write_all(&server_hello(4, 3)).await.unwrap();
            let mut handshake = vec![0u8; 12 + 1 + 1 + 20 + 12];
            server_end.read_exact(&mut handshake).await.unwrap();
            let mut request = [0u8; 10];
            server_end.read_exact(&mut request).await.unwrap();
            let mut script = update_message(&[
                (rect(0, 0, 4, 3), [10, 20, 30]),
                (rect(1, 1, 2, 1), [200, 100, 50]),
            ]);
            // Messages a viewer has no use for must not disturb the stream.
            script.extend_from_slice(&[SERVER_BELL]);
            script.extend_from_slice(&[SERVER_CUT_TEXT, 0, 0, 0, 0, 0, 0, 3, b'a', b'b', b'c']);
            script.extend_from_slice(&[SERVER_SET_COLOUR_MAP, 0, 0, 0, 0, 1, 1, 2, 3, 4, 5, 6]);
            script.extend(update_message(&[(rect(3, 2, 1, 1), [1, 2, 3])]));
            server_end.write_all(&script).await.unwrap();
            (handshake, request)
        });

        let (mut client, mut framebuffer) = RfbClient::connect(client_end).await.unwrap();
        assert_eq!((framebuffer.width(), framebuffer.height()), (4, 3));
        client.request_update(&framebuffer, false).await.unwrap();

        let first = client.read_update(&mut framebuffer).await.unwrap();
        assert_eq!(first.dirty, vec![rect(0, 0, 4, 3), rect(1, 1, 2, 1)]);
        assert!(!first.resized);
        assert_eq!(pixel(&framebuffer, 0, 0), [10, 20, 30]);
        assert_eq!(pixel(&framebuffer, 1, 1), [200, 100, 50]);
        assert_eq!(pixel(&framebuffer, 2, 1), [200, 100, 50]);
        assert_eq!(pixel(&framebuffer, 3, 1), [10, 20, 30]);

        let second = client.read_update(&mut framebuffer).await.unwrap();
        assert_eq!(second.dirty, vec![rect(3, 2, 1, 1)]);
        assert_eq!(pixel(&framebuffer, 3, 2), [1, 2, 3]);

        let (handshake, request) = server.await.unwrap();
        assert_eq!(&handshake[..12], PROTOCOL_VERSION);
        assert_eq!(handshake[12], SECURITY_NONE);
        assert_eq!(handshake[13], 1, "the connection must be shared");
        // bits per pixel, depth, big-endian, true colour, maxima, shifts
        assert_eq!(
            &handshake[14 + 4..14 + 17],
            &[32, 24, 0, 1, 0, 255, 0, 255, 0, 255, 0, 8, 16]
        );
        assert_eq!(&handshake[34..38], &[CLIENT_SET_ENCODINGS, 0, 0, 2]);
        assert_eq!(&handshake[38..42], &ENCODING_RAW.to_be_bytes());
        assert_eq!(&handshake[42..46], &ENCODING_DESKTOP_SIZE.to_be_bytes());
        assert_eq!(request, [CLIENT_UPDATE_REQUEST, 0, 0, 0, 0, 0, 0, 4, 0, 3]);
    }

    #[tokio::test]
    async fn desktop_resize_replaces_the_framebuffer() {
        let mut script = server_hello(4, 3);
        script.extend(update_header(2));
        script.extend(raw_rect(rect(0, 0, 1, 1), [9, 9, 9]));
        script.extend(rect_header(rect(0, 0, 6, 2), ENCODING_DESKTOP_SIZE));
        script.extend(update_message(&[(rect(5, 1, 1, 1), [7, 8, 9])]));
        let (mut client, mut framebuffer) = connect_scripted(script).await.unwrap();

        let update = client.read_update(&mut framebuffer).await.unwrap();
        assert!(update.resized);
        assert!(
            update.dirty.is_empty(),
            "pixels from before the resize are gone"
        );
        assert_eq!((framebuffer.width(), framebuffer.height()), (6, 2));
        assert_eq!(pixel(&framebuffer, 0, 0), [0, 0, 0]);

        client.read_update(&mut framebuffer).await.unwrap();
        assert_eq!(pixel(&framebuffer, 5, 1), [7, 8, 9]);
    }

    #[tokio::test]
    async fn rejects_servers_and_updates_it_cannot_trust() {
        let mut password_only = PROTOCOL_VERSION.to_vec();
        password_only.extend_from_slice(&[1, 2]);
        let err = connect_scripted(password_only).await.err().unwrap();
        assert!(err.to_string().contains("password"), "{err}");

        let mut refused = PROTOCOL_VERSION.to_vec();
        refused.push(0);
        refused.extend_from_slice(&4u32.to_be_bytes());
        refused.extend_from_slice(b"busy");
        let err = connect_scripted(refused).await.err().unwrap();
        assert!(err.to_string().contains("busy"), "{err}");

        let err = connect_scripted(b"RFB 003.003\n".to_vec())
            .await
            .err()
            .unwrap();
        assert!(matches!(err, RfbError::Protocol(_)), "{err}");

        let err = connect_scripted(server_hello(0, 10)).await.err().unwrap();
        assert!(err.to_string().contains("screen size"), "{err}");

        // A rectangle that reaches past the right edge would write into the next row.
        let mut script = server_hello(4, 3);
        script.extend(update_message(&[(rect(3, 0, 2, 1), [1, 1, 1])]));
        let (mut client, mut framebuffer) = connect_scripted(script).await.unwrap();
        let err = client.read_update(&mut framebuffer).await.err().unwrap();
        assert!(err.to_string().contains("outside the screen"), "{err}");

        // A server that stops in the middle of a rectangle is an error, not a short update.
        let mut script = server_hello(4, 3);
        script.extend(update_header(1));
        script.extend(rect_header(rect(0, 0, 4, 3), ENCODING_RAW));
        script.extend_from_slice(&[0u8; 20]);
        let (mut client, mut framebuffer) = connect_scripted(script).await.unwrap();
        let err = client.read_update(&mut framebuffer).await.err().unwrap();
        assert!(matches!(err, RfbError::Io(_)), "{err}");
    }

    #[tokio::test]
    async fn split_client_reads_updates_while_the_other_half_writes_input() {
        let (client_end, mut server_end) = duplex(1 << 20);
        let server = tokio::spawn(async move {
            server_end.write_all(&server_hello(4, 3)).await.unwrap();
            let mut handshake = vec![0u8; 12 + 1 + 1 + 20 + 12];
            server_end.read_exact(&mut handshake).await.unwrap();
            // The update is sent only once the input has arrived, so the client must be able
            // to write while a read is pending.
            let mut input = [0u8; 6 + 8 + 8];
            server_end.read_exact(&mut input).await.unwrap();
            let update = update_message(&[(rect(0, 0, 4, 3), [5, 6, 7])]);
            server_end.write_all(&update).await.unwrap();
            input
        });

        let (client, mut framebuffer) = RfbClient::connect(client_end).await.unwrap();
        let (mut reader, mut writer) = client.into_split();
        let read = tokio::spawn(async move {
            reader.read_update(&mut framebuffer).await.unwrap();
            framebuffer
        });
        for event in [
            InputEvent::Pointer {
                buttons: 1,
                x: 300,
                y: 2,
            },
            InputEvent::Key {
                down: true,
                keysym: 0xFF0D,
            },
            InputEvent::Key {
                down: false,
                keysym: 0x0100_20AC,
            },
        ] {
            writer.write_all(&event.encode()).await.unwrap();
        }

        let input = server.await.unwrap();
        assert_eq!(&input[..6], &[CLIENT_POINTER_EVENT, 1, 1, 44, 0, 2]);
        assert_eq!(
            &input[6..14],
            &[CLIENT_KEY_EVENT, 1, 0, 0, 0, 0, 0xFF, 0x0D]
        );
        assert_eq!(&input[14..], &[CLIENT_KEY_EVENT, 0, 0, 0, 1, 0, 0x20, 0xAC]);
        assert_eq!(pixel(&read.await.unwrap(), 3, 2), [5, 6, 7]);
    }

    #[test]
    fn copy_rect_returns_the_rows_of_the_rectangle() {
        let mut framebuffer = Framebuffer::new(3, 2).unwrap();
        for (i, byte) in framebuffer.pixels.iter_mut().enumerate() {
            *byte = i as u8;
        }
        let mut out = Vec::new();
        framebuffer.copy_rect(rect(1, 0, 2, 2), &mut out);
        assert_eq!(
            out,
            vec![4, 5, 6, 7, 8, 9, 10, 11, 16, 17, 18, 19, 20, 21, 22, 23]
        );
        framebuffer.copy_rect(framebuffer.bounds(), &mut out);
        assert_eq!(out, framebuffer.pixels);
    }

    proptest! {
        /// Whatever the server sends after the handshake, the client returns an update or an
        /// error. It never panics, and it never holds more than one screen of pixels.
        #[test]
        fn arbitrary_server_bytes_never_panic(
            width in 1u16..40,
            height in 1u16..40,
            tail in proptest::collection::vec(any::<u8>(), 0..600),
        ) {
            let runtime = tokio::runtime::Builder::new_current_thread().build().unwrap();
            runtime.block_on(async move {
                let mut script = server_hello(width, height);
                script.extend(tail);
                let (mut client, mut framebuffer) = connect_scripted(script).await.unwrap();
                while let Ok(update) = client.read_update(&mut framebuffer).await {
                    let bounds = framebuffer.bounds();
                    assert!(bounds.w <= MAX_SCREEN_EDGE && bounds.h <= MAX_SCREEN_EDGE);
                    assert_eq!(
                        framebuffer.pixels.len(),
                        usize::from(bounds.w) * usize::from(bounds.h) * BYTES_PER_PIXEL
                    );
                    for rect in update.dirty {
                        assert!(framebuffer.contains(rect));
                    }
                }
            });
        }
    }
}
