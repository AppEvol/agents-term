package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatAutoScrollMathTest {

    private fun item(index: Int, offset: Int, size: Int): LazyListItemInfo =
        object : LazyListItemInfo {
            override val index: Int = index
            override val key: Any = "item_$index"
            override val offset: Int = offset
            override val size: Int = size
        }

    @Test
    fun estimateDistanceFromBottomCombinesTailOverflowAndMeasuredOffscreenItems() {
        // 20px of item 3 overflows plus measured footer (40px) and sentinel (17px) = 77px.
        val nearBottom =
            estimateDistanceFromBottomPx(
                visibleItems = listOf(item(2, 0, 400), item(3, 400, 220)),
                totalItemsCount = 6,
                viewportEndOffset = 600,
                afterContentPadding = 0,
                measuredItemSizesPx = mapOf(4 to 40, 5 to 17),
                sentinelEstimatePx = 17,
                fallbackItemPx = 64,
            )
        assertEquals(77, nearBottom)

        // 120px overflow + measured 100px + fallback 64px + sentinel 17px = 301px.
        val farFromBottom =
            estimateDistanceFromBottomPx(
                visibleItems = listOf(item(1, 0, 500), item(2, 500, 220)),
                totalItemsCount = 6,
                viewportEndOffset = 600,
                afterContentPadding = 0,
                measuredItemSizesPx = mapOf(3 to 100),
                sentinelEstimatePx = 17,
                fallbackItemPx = 64,
            )
        assertEquals(301, farFromBottom)
    }

    @Test
    fun estimateDistanceFromBottomReturnsZeroWhenAtBottomOrEmpty() {
        assertEquals(
            0,
            estimateDistanceFromBottomPx(
                visibleItems = emptyList(),
                totalItemsCount = 0,
                viewportEndOffset = 600,
                afterContentPadding = 0,
                measuredItemSizesPx = emptyMap(),
                sentinelEstimatePx = 17,
                fallbackItemPx = 64,
            ),
        )
        assertEquals(
            0,
            estimateDistanceFromBottomPx(
                visibleItems = listOf(item(0, 0, 580), item(1, 580, 17)),
                totalItemsCount = 2,
                viewportEndOffset = 600,
                afterContentPadding = 0,
                measuredItemSizesPx = emptyMap(),
                sentinelEstimatePx = 17,
                fallbackItemPx = 64,
            ),
        )
    }
}
