package com.appevol.agentsterm.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatAutoScrollStateTest {

    private fun assertRoundTrip(
        index: Int,
        offset: Int,
        canForward: Boolean,
        inProgress: Boolean,
    ) {
        val packed =
            packScrollSnapshot(
                firstVisibleItemIndex = index,
                firstVisibleItemScrollOffset = offset,
                canScrollForward = canForward,
                isScrollInProgress = inProgress,
            )
        assertEquals("index mismatch for ($index, $offset)", index, unpackScrollIndex(packed))
        assertEquals("offset mismatch for ($index, $offset)", offset, unpackScrollOffset(packed))
        assertEquals("canForward mismatch", canForward, unpackCanScrollForward(packed))
        assertEquals("inProgress mismatch", inProgress, unpackIsScrollInProgress(packed))
    }

    @Test
    fun packedScrollSnapshotRoundTripsAllFieldsAndFlags() {
        val indices = listOf(0, 1, 42, 10_000, 0x3FFF_FFFF)
        val offsets = listOf(0, 7, 1280, 65_535, 0x3FFF_FFFF)
        val flagPairs =
            listOf(
                false to false,
                true to false,
                false to true,
                true to true,
            )

        for (index in indices) {
            for (offset in offsets) {
                for ((canForward, inProgress) in flagPairs) {
                    assertRoundTrip(index, offset, canForward, inProgress)
                }
            }
        }
    }

    @Test
    fun packedScrollSnapshotClampsNegativeInputsToZero() {
        val packed =
            packScrollSnapshot(
                firstVisibleItemIndex = -5,
                firstVisibleItemScrollOffset = -12,
                canScrollForward = true,
                isScrollInProgress = false,
            )
        assertEquals(0, unpackScrollIndex(packed))
        assertEquals(0, unpackScrollOffset(packed))
        assertEquals(true, unpackCanScrollForward(packed))
        assertEquals(false, unpackIsScrollInProgress(packed))
    }
}
