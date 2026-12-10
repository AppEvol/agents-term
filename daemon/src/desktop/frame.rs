//! Turns framebuffer updates into the messages of `WS /api/desktop/stream`.
//!
//! Every binary message from the daemon is one tile: a 14-byte header followed by a JPEG image
//! of one rectangle of the screen. All header fields are big-endian.
//!
//! | Offset | Size | Field                                                   |
//! |--------|------|---------------------------------------------------------|
//! | 0      | 1    | Message kind, always [`TILE_MESSAGE`]                   |
//! | 1      | 1    | Flags: [`TILE_FLAG_LAST`] on the last tile of an update |
//! | 2      | 2    | Screen width                                            |
//! | 4      | 2    | Screen height                                           |
//! | 6      | 2    | Tile x                                                  |
//! | 8      | 2    | Tile y                                                  |
//! | 10     | 2    | Tile width                                              |
//! | 12     | 2    | Tile height                                             |
//!
//! The viewer answers the last tile of each update with the one-byte message [`ACK_MESSAGE`].
//! The daemon reads the next update from the display only after that, so a slow connection
//! gets fewer, larger updates instead of a growing backlog.
//!
//! A viewer that lets its user act on the desktop also sends input. Both messages are six
//! bytes, and the daemon passes them on to the display as they arrive:
//!
//! | Kind                | Byte 1                     | Bytes 2..6                       |
//! |---------------------|----------------------------|----------------------------------|
//! | [`POINTER_MESSAGE`] | Buttons held, bit 0 = left | x (2 bytes), y (2 bytes)         |
//! | [`KEY_MESSAGE`]     | 1 = pressed, 0 = released  | X11 keysym of the key (4 bytes)  |

use jpeg_encoder::{ColorType, Encoder, SamplingFactor};

use super::rfb::{Framebuffer, InputEvent, Rect};

pub(crate) const TILE_MESSAGE: u8 = 1;
pub(crate) const TILE_FLAG_LAST: u8 = 1;
pub(crate) const TILE_HEADER_BYTES: usize = 14;
pub(crate) const ACK_MESSAGE: u8 = 1;
pub(crate) const POINTER_MESSAGE: u8 = 2;
pub(crate) const KEY_MESSAGE: u8 = 3;

/// A message from the viewer.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum ViewerMessage {
    /// The last update has been shown.
    Ack,
    Input(InputEvent),
}

/// Reads a message from the viewer. `None` for anything else, which the stream skips.
pub(crate) fn parse_viewer_message(message: &[u8]) -> Option<ViewerMessage> {
    match *message {
        [ACK_MESSAGE] => Some(ViewerMessage::Ack),
        [POINTER_MESSAGE, buttons, x0, x1, y0, y1] => {
            Some(ViewerMessage::Input(InputEvent::Pointer {
                buttons,
                x: u16::from_be_bytes([x0, x1]),
                y: u16::from_be_bytes([y0, y1]),
            }))
        }
        [KEY_MESSAGE, down @ (0 | 1), k0, k1, k2, k3] => {
            Some(ViewerMessage::Input(InputEvent::Key {
                down: down == 1,
                keysym: u32::from_be_bytes([k0, k1, k2, k3]),
            }))
        }
        _ => None,
    }
}

/// An update is sent as at most this many tiles.
const MAX_TILES: usize = 6;
/// Joining two tiles may add this many unchanged pixels before it is not worth one fewer
/// image. A JPEG costs a few hundred bytes of headers, about what this many flat pixels cost.
const MERGE_SLACK_PIXELS: u32 = 16 * 1024;
/// Text stays readable and a full 1280x720 page is roughly 100 KiB.
const JPEG_QUALITY: u8 = 80;

/// Reduces the rectangles of an update to a few that do not waste much area.
///
/// Rectangles are joined while the join covers little more than the two did. If more than
/// [`MAX_TILES`] remain, the pair whose join wastes the least is joined until they fit.
pub(super) fn coalesce(dirty: &[Rect]) -> Vec<Rect> {
    let mut tiles: Vec<Rect> = Vec::new();
    for &rect in dirty {
        if rect.area() == 0 {
            continue;
        }
        let mut merged = rect;
        // A join can make the tile reach others it did not reach before.
        while let Some(index) = tiles
            .iter()
            .position(|&t| join_waste(merged, t) <= MERGE_SLACK_PIXELS)
        {
            merged = merged.union(tiles.swap_remove(index));
        }
        tiles.push(merged);
    }
    while tiles.len() > MAX_TILES {
        let mut best = (0, 1, u32::MAX);
        for a in 0..tiles.len() {
            for b in a + 1..tiles.len() {
                let waste = join_waste(tiles[a], tiles[b]);
                if waste < best.2 {
                    best = (a, b, waste);
                }
            }
        }
        let joined = tiles[best.0].union(tiles[best.1]);
        tiles.swap_remove(best.1);
        tiles[best.0] = joined;
    }
    tiles
}

/// Pixels in the join of two rectangles that neither of them covers. Overlap counts as zero.
fn join_waste(a: Rect, b: Rect) -> u32 {
    a.union(b).area().saturating_sub(a.area() + b.area())
}

fn tile_header(screen: (u16, u16), rect: Rect, last: bool) -> [u8; TILE_HEADER_BYTES] {
    let mut header = [0u8; TILE_HEADER_BYTES];
    header[0] = TILE_MESSAGE;
    header[1] = if last { TILE_FLAG_LAST } else { 0 };
    let fields = [screen.0, screen.1, rect.x, rect.y, rect.w, rect.h];
    for (index, value) in fields.into_iter().enumerate() {
        header[2 + 2 * index..4 + 2 * index].copy_from_slice(&value.to_be_bytes());
    }
    header
}

/// Encodes one rectangle of the screen as a tile message. `scratch` is reused between calls.
pub(super) fn encode_tile(
    framebuffer: &Framebuffer,
    rect: Rect,
    last: bool,
    scratch: &mut Vec<u8>,
) -> Result<Vec<u8>, String> {
    framebuffer.copy_rect(rect, scratch);
    let mut message = Vec::with_capacity(TILE_HEADER_BYTES + scratch.len() / 8);
    message.extend_from_slice(&tile_header(
        (framebuffer.width(), framebuffer.height()),
        rect,
        last,
    ));
    let mut encoder = Encoder::new(&mut message, JPEG_QUALITY);
    // Full colour resolution keeps coloured text and thin lines sharp.
    encoder.set_sampling_factor(SamplingFactor::R_4_4_4);
    encoder
        .encode(scratch, rect.w, rect.h, ColorType::Rgba)
        .map_err(|err| format!("JPEG encoding failed: {err}"))?;
    Ok(message)
}

/// Encodes the tiles of one update, in order. The last message carries [`TILE_FLAG_LAST`].
pub(super) fn encode_update(
    framebuffer: &Framebuffer,
    dirty: &[Rect],
) -> Result<Vec<Vec<u8>>, String> {
    let tiles = coalesce(dirty);
    let mut scratch = Vec::new();
    let mut messages = Vec::with_capacity(tiles.len());
    for (index, rect) in tiles.iter().enumerate() {
        let last = index + 1 == tiles.len();
        messages.push(encode_tile(framebuffer, *rect, last, &mut scratch)?);
    }
    Ok(messages)
}

#[cfg(test)]
mod tests {
    use super::*;
    use proptest::prelude::*;

    fn rect(x: u16, y: u16, w: u16, h: u16) -> Rect {
        Rect { x, y, w, h }
    }

    fn covers(outer: Rect, inner: Rect) -> bool {
        outer.union(inner) == outer
    }

    #[test]
    fn nearby_rectangles_become_one_tile_and_distant_ones_stay_apart() {
        // The scanlines of one shaped window, as Xvnc reports them.
        let scanlines: Vec<Rect> = (0..100)
            .map(|row| rect(50 + row % 7, 60 + row, 90, 1))
            .collect();
        assert_eq!(coalesce(&scanlines), vec![rect(50, 60, 96, 100)]);

        // A clock in one corner and a cursor in the other must not cost a full screen.
        let corners = [rect(0, 0, 40, 40), rect(1200, 680, 40, 40)];
        assert_eq!(coalesce(&corners), corners.to_vec());
    }

    /// The app parses the same bytes from the same file (`WireContractTest`), so the two
    /// sides cannot drift apart on the binary layout.
    #[test]
    fn stream_messages_match_the_shared_contract_fixture() {
        let hex = |bytes: &[u8]| bytes.iter().map(|b| format!("{b:02x}")).collect::<String>();
        let header = tile_header((300, 200), rect(16, 32, 64, 48), true);
        let actual = serde_json::json!({
            "tile": {
                "headerHex": hex(&header),
                "screenWidth": 300,
                "screenHeight": 200,
                "x": 16,
                "y": 32,
                "width": 64,
                "height": 48,
                "lastOfUpdate": true,
            },
            "ackHex": hex(&[ACK_MESSAGE]),
            "pointer": { "hex": "0201012c0002", "buttons": 1, "x": 300, "y": 2 },
            "key": { "hex": "0301010020ac", "down": true, "keysym": 0x0100_20AC },
        });
        // The input messages are written by the app, so here the daemon reads the fixture.
        let unhex = |hex: &str| -> Vec<u8> {
            (0..hex.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
                .collect()
        };
        assert_eq!(
            parse_viewer_message(&unhex("0201012c0002")),
            Some(ViewerMessage::Input(InputEvent::Pointer {
                buttons: 1,
                x: 300,
                y: 2
            }))
        );
        assert_eq!(
            parse_viewer_message(&unhex("0301010020ac")),
            Some(ViewerMessage::Input(InputEvent::Key {
                down: true,
                keysym: 0x0100_20AC
            }))
        );
        assert_eq!(
            parse_viewer_message(&[ACK_MESSAGE]),
            Some(ViewerMessage::Ack)
        );
        // Messages of the wrong length or with a state that is neither up nor down are not
        // guessed at.
        for bad in [
            &[][..],
            &[1, 0],
            &[2, 1, 0, 0, 0],
            &[3, 2, 0, 0, 0, 0x41],
            &[9],
        ] {
            assert_eq!(parse_viewer_message(bad), None, "{bad:?}");
        }
        let path = std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("../contracts/wire-v1/desktop_stream.json");
        if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
            let pretty = serde_json::to_string_pretty(&actual).unwrap();
            std::fs::write(&path, format!("{pretty}\n")).unwrap();
        }
        let expected: serde_json::Value =
            serde_json::from_str(&std::fs::read_to_string(&path).unwrap()).unwrap();
        assert_eq!(
            actual, expected,
            "run with UPDATE_CONTRACT_FIXTURES=1 to regenerate"
        );
    }

    #[test]
    fn a_tile_is_its_header_followed_by_a_jpeg_of_the_rectangle() {
        let framebuffer = solid_framebuffer(300, 200, [255, 0, 0]);
        let tile = rect(16, 32, 64, 48);
        let message = encode_tile(&framebuffer, tile, true, &mut Vec::new()).unwrap();
        assert_eq!(
            &message[..TILE_HEADER_BYTES],
            &tile_header((300, 200), tile, true)
        );
        // A JPEG stream starts with SOI and ends with EOI.
        assert_eq!(
            &message[TILE_HEADER_BYTES..TILE_HEADER_BYTES + 2],
            &[0xFF, 0xD8]
        );
        assert_eq!(&message[message.len() - 2..], &[0xFF, 0xD9]);
        assert_eq!(jpeg_size(&message[TILE_HEADER_BYTES..]), Some((64, 48)));
    }

    #[test]
    fn only_the_last_tile_of_an_update_is_flagged() {
        let framebuffer = solid_framebuffer(1280, 720, [0, 128, 255]);
        let messages =
            encode_update(&framebuffer, &[rect(0, 0, 40, 40), rect(1200, 680, 40, 40)]).unwrap();
        let flags: Vec<u8> = messages.iter().map(|m| m[1]).collect();
        assert_eq!(flags, vec![0, TILE_FLAG_LAST]);
        assert!(encode_update(&framebuffer, &[]).unwrap().is_empty());
    }

    /// Builds a framebuffer through the RFB client, the only way production code fills one.
    fn solid_framebuffer(width: u16, height: u16, rgb: [u8; 3]) -> Framebuffer {
        use crate::desktop::rfb::tests::{connect_scripted, server_hello, update_message};
        let runtime = tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap();
        runtime.block_on(async {
            let mut script = server_hello(width, height);
            script.extend(update_message(&[(rect(0, 0, width, height), rgb)]));
            let (mut client, mut framebuffer) = connect_scripted(script).await.unwrap();
            client.read_update(&mut framebuffer).await.unwrap();
            framebuffer
        })
    }

    /// Width and height from the first start-of-frame segment of a JPEG.
    fn jpeg_size(jpeg: &[u8]) -> Option<(u16, u16)> {
        let mut at = 2;
        while at + 9 <= jpeg.len() && jpeg[at] == 0xFF {
            let marker = jpeg[at + 1];
            let len = usize::from(u16::from_be_bytes([jpeg[at + 2], jpeg[at + 3]]));
            if (0xC0..=0xC2).contains(&marker) {
                let height = u16::from_be_bytes([jpeg[at + 5], jpeg[at + 6]]);
                let width = u16::from_be_bytes([jpeg[at + 7], jpeg[at + 8]]);
                return Some((width, height));
            }
            at += 2 + len;
        }
        None
    }

    proptest! {
        /// Every changed pixel is inside a tile, tiles stay on the screen, and there are never
        /// more than the limit.
        #[test]
        fn coalesced_tiles_cover_every_dirty_rectangle(
            raw in proptest::collection::vec((0u16..1280, 0u16..720, 1u16..400, 1u16..300), 0..60),
        ) {
            let screen = rect(0, 0, 1280, 720);
            let dirty: Vec<Rect> = raw
                .into_iter()
                .map(|(x, y, w, h)| rect(x, y, w.min(1280 - x), h.min(720 - y)))
                .collect();
            let tiles = coalesce(&dirty);
            prop_assert!(tiles.len() <= MAX_TILES);
            for tile in &tiles {
                prop_assert!(tile.area() > 0 && covers(screen, *tile));
            }
            for rect in &dirty {
                prop_assert!(tiles.iter().any(|tile| covers(*tile, *rect)), "{rect:?} is not covered");
            }
        }
    }
}
