package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class MathLayoutCacheTest {
    @Test
    fun reusesMeasuredBoxAcrossRepeatedLookupsAndEvictsOnClear() {
        val block =
            MarkdownParser.parse(
                    """\[
\boxed{
\begin{aligned}
i\hbar \frac{\partial \psi}{\partial t} &= \hat{H}\psi \\
E &= mc^2
\end{aligned}
}
\]""",
                )
                .single() as MdBlock.MathBlock

        val cache = MathLayoutCache()
        val first = cache.getOrMeasure(block, baseFontSizePx = 42f)
        val second = cache.getOrMeasure(block, baseFontSizePx = 42f)
        assertSame(first, second)
        assertTrue(first.width > 0f)
        assertTrue(first.height > 0f)

        val resized = cache.getOrMeasure(block, baseFontSizePx = 54f)
        assertNotSame(first, resized)
        assertTrue(resized.width > first.width)

        cache.clear()
        val afterClear = cache.getOrMeasure(block, baseFontSizePx = 42f)
        assertNotSame(first, afterClear)
    }
}
