package com.appevol.agentsterm.desktop

import com.appevol.agentsterm.pbt.forAll
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopTileTest {
    private fun message(
        kind: Int = 1,
        flags: Int = 0,
        screen: Pair<Int, Int> = 1280 to 720,
        rect: List<Int> = listOf(16, 8, 64, 48),
        image: ByteArray = byteArrayOf(0xFF.toByte(), 0xD8.toByte()),
    ): ByteString {
        val fields = listOf(screen.first, screen.second) + rect
        val header =
            byteArrayOf(kind.toByte(), flags.toByte()) +
                fields.flatMap { listOf((it shr 8).toByte(), it.toByte()) }
        return (header + image).toByteString()
    }

    @Test
    fun readsEveryFieldOfTheHeader() {
        assertEquals(
            DesktopTile(1280, 720, x = 16, y = 8, width = 64, height = 48, isLastOfUpdate = false),
            parseDesktopTile(message()),
        )
        // Values above 255 and 32767 prove that the fields are unsigned and big-endian.
        val large =
            parseDesktopTile(
                message(flags = 1, screen = 4096 to 40000, rect = listOf(300, 33000, 500, 7000)),
            )
        assertEquals(
            DesktopTile(4096, 40000, x = 300, y = 33000, 500, 7000, isLastOfUpdate = true),
            large,
        )
    }

    @Test
    fun rejectsMessagesThatAreNotATileInsideItsScreen() {
        assertNull("another message kind", parseDesktopTile(message(kind = 2)))
        assertNull("no image", parseDesktopTile(message(image = ByteArray(0))))
        assertNull("truncated header", parseDesktopTile(message().substring(0, 9)))
        assertNull("empty", parseDesktopTile(ByteString.EMPTY))
        assertNull("no width", parseDesktopTile(message(rect = listOf(0, 0, 0, 10))))
        assertNull(
            "past the right edge",
            parseDesktopTile(message(rect = listOf(1270, 0, 11, 10))),
        )
        assertNull(
            "past the bottom edge",
            parseDesktopTile(message(rect = listOf(0, 700, 10, 21))),
        )
    }

    @Test
    fun charactersMapToTheKeysymsTheDisplayServerExpects() {
        // Latin-1 is its own keysym, and everything above it carries the Unicode marker.
        assertEquals(0x41, keysymForCodePoint('A'.code))
        assertEquals(0x20, keysymForCodePoint(' '.code))
        assertEquals(0xE9, keysymForCodePoint('é'.code))
        assertEquals(0x010020AC, keysymForCodePoint('€'.code))
        assertEquals(0x0101F600, keysymForCodePoint("😀".codePointAt(0)))
        assertEquals(DesktopKey.ENTER.keysym, keysymForCodePoint('\n'.code))
        assertEquals(0xFF09, keysymForCodePoint('\t'.code))
        // Control characters have no key. Sent as they are, 0x08 would not be Backspace.
        for (control in listOf(0x00, 0x08, 0x1B, 0x7F, 0x9F)) {
            assertNull("U+%04X".format(control), keysymForCodePoint(control))
        }
    }

    @Test
    fun arbitraryBytesNeverThrowAndAcceptedTilesFitTheirScreen() {
        forAll(
            name = "desktop tile parser",
            generate = { rng ->
                ByteArray(rng.nextInt(0, 40)) { rng.nextInt(0, 256).toByte() }
                    .also { bytes ->
                        // Most random messages fail the kind check, which would test little.
                        if (bytes.isNotEmpty() && rng.nextInt(0, 4) != 0) bytes[0] = 1
                    }
                    .toByteString()
            },
        ) { bytes ->
            val tile = parseDesktopTile(bytes) ?: return@forAll
            assertTrue(tile.width > 0 && tile.height > 0)
            assertTrue(tile.x + tile.width <= tile.screenWidth)
            assertTrue(tile.y + tile.height <= tile.screenHeight)
        }
    }
}
