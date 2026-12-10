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
