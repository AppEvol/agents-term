package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf

/**
 * Cohesive per-tab holder for UI-derived Markdown render caches and link routing.
 *
 * Grouping [linkRouter], [inlineTextCache], [tableColumnWidthCache], [horizontalScrollStore],
 * [mathLayoutCache], and [codeHighlightCache] under one lifecycle-owned object ensures tab switches
 * and Chat ↔ PTY transitions preserve built inline spans, code chips, table column widths,
 * horizontal scroll offsets, math layouts, and syntax-highlighted code spans while tab eviction and
 * disposal release all cached state deterministically without process-global leaks.
 */
@Stable
class MarkdownRenderCache(
    val linkRouter: MarkdownLinkRouter = MarkdownLinkRouter(),
    val inlineTextCache: InlineTextCache = InlineTextCache(linkRouter = linkRouter),
    val tableColumnWidthCache: MarkdownTableColumnWidthCache = MarkdownTableColumnWidthCache(),
    val horizontalScrollStore: SharedHorizontalScrollStore = SharedHorizontalScrollStore(),
) {
    internal val mathLayoutCache: MathLayoutCache = MathLayoutCache()
    internal val codeHighlightCache: CodeHighlightCache = CodeHighlightCache()

    fun clear() {
        linkRouter.clear()
        inlineTextCache.clear()
        tableColumnWidthCache.clear()
        horizontalScrollStore.clear()
        mathLayoutCache.clear()
        codeHighlightCache.clear()
    }
}

/**
 * Active tab's [MarkdownRenderCache], provided by `ChatWorkspace` and standalone `MarkdownText`.
 *
 * Uses [compositionLocalOf] rather than `staticCompositionLocalOf` so tab switches only invalidate
 * scopes that read `LocalMarkdownRenderCache.current` instead of the entire chat feed subtree.
 */
val LocalMarkdownRenderCache = compositionLocalOf<MarkdownRenderCache?> { null }

/**
 * Attaches the current Compose [handler] to [router] for the active composition lifetime and
 * detaches it on dispose without clobbering a newer handler during overlapping transitions.
 */
@Composable
fun AttachMarkdownLinkHandler(
    router: MarkdownLinkRouter,
    handler: MarkdownLinkHandler = rememberMarkdownLinkHandler(),
) {
    DisposableEffect(router, handler) {
        router.attach(handler)
        onDispose { router.detach(handler) }
    }
}
