package com.appevol.agentsterm.desktop

import okio.ByteString

/**
 * Header of one message of `WS /api/desktop/stream`: a JPEG image of one rectangle of the VM's
 * screen. The image starts at [DESKTOP_TILE_HEADER_BYTES].
 *
 * The daemon documents the layout in `daemon/src/desktop/frame.rs`. All fields are big-endian.
 */
data class DesktopTile(
    val screenWidth: Int,
    val screenHeight: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
    /** The last tile of an update. The viewer shows the update and acknowledges it. */
    val isLastOfUpdate: Boolean,
)

const val DESKTOP_TILE_HEADER_BYTES = 14
internal const val TILE_MESSAGE: Byte = 1
private const val TILE_FLAG_LAST = 1

/** Sent after the last tile of an update has been shown. The daemon then sends the next one. */
val DESKTOP_STREAM_ACK: ByteString = ByteString.of(1)

private const val POINTER_MESSAGE: Byte = 2
private const val KEY_MESSAGE: Byte = 3

/** The left mouse button in the button mask of [desktopPointerMessage]. */
const val DESKTOP_BUTTON_LEFT = 1

/**
 * Tells the daemon where the pointer is on the screen and which buttons are held ([buttons] is a
 * mask, [DESKTOP_BUTTON_LEFT] for the left one). A click is one message with the button and one
 * without.
 */
fun desktopPointerMessage(buttons: Int, x: Int, y: Int): ByteString =
    ByteString.of(
        POINTER_MESSAGE,
        buttons.toByte(),
        (x shr 8).toByte(),
        x.toByte(),
        (y shr 8).toByte(),
        y.toByte(),
    )

/** Tells the daemon that the key with the X11 keysym [keysym] went down or up. */
fun desktopKeyMessage(down: Boolean, keysym: Int): ByteString =
    ByteString.of(
        KEY_MESSAGE,
        if (down) 1 else 0,
        (keysym ushr 24).toByte(),
        (keysym ushr 16).toByte(),
        (keysym ushr 8).toByte(),
        keysym.toByte(),
    )

/** Keys the desktop view offers next to text. [keysym] is the key's X11 keysym. */
enum class DesktopKey(val keysym: Int) {
    BACKSPACE(0xFF08),
    ENTER(0xFF0D),
}

private const val KEYSYM_TAB = 0xFF09
private const val KEYSYM_UNICODE = 0x01000000
private const val LATIN1_END = 0xFF

/**
 * The X11 keysym that types the character [codePoint], or null for a character that no key types.
 *
 * Latin-1 characters are their own keysyms. Every other character is its code point with
 * [KEYSYM_UNICODE] set, which the display server maps to a key on the fly.
 */
fun keysymForCodePoint(codePoint: Int): Int? =
    when {
        codePoint == '\n'.code -> DesktopKey.ENTER.keysym
        codePoint == '\t'.code -> KEYSYM_TAB
        codePoint < ' '.code || codePoint in 0x7F until 0xA0 -> null
        codePoint <= LATIN1_END -> codePoint
        else -> KEYSYM_UNICODE or codePoint
    }

/**
 * Reads the header of a stream message. Returns null for anything that is not a tile that fits its
 * screen, so a bad message can never draw outside the picture.
 */
fun parseDesktopTile(message: ByteString): DesktopTile? {
    if (message.size <= DESKTOP_TILE_HEADER_BYTES || message[0] != TILE_MESSAGE) return null
    fun u16(offset: Int): Int =
        ((message[offset].toInt() and 0xFF) shl 8) or (message[offset + 1].toInt() and 0xFF)
    val tile =
        DesktopTile(
            screenWidth = u16(2),
            screenHeight = u16(4),
            x = u16(6),
            y = u16(8),
            width = u16(10),
            height = u16(12),
            isLastOfUpdate = message[1].toInt() and TILE_FLAG_LAST != 0,
        )
    val fitsScreen =
        tile.width > 0 &&
            tile.height > 0 &&
            tile.x + tile.width <= tile.screenWidth &&
            tile.y + tile.height <= tile.screenHeight
    return tile.takeIf { fitsScreen }
}
