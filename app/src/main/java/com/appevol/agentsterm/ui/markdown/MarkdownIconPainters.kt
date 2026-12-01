package com.appevol.agentsterm.ui.markdown

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter

/**
 * Shared pre-remembered vector [Painter]s for Markdown UI icons so `LazyColumn` scroll recycling
 * reuses a single offscreen vector bitmap per icon instead of allocating and uploading a new
 * `VectorPainter` bitmap for every composed list item.
 *
 * Each painter must only be drawn at a single icon size (`checkBox`/`checkBoxOutlineBlank` at
 * 18.dp; `contentCopy`/`check` at 16.dp) so Compose's `VectorPainter` draw cache never invalidates
 * due to size changes.
 */
@Immutable
internal class MarkdownIconPainters(
    val checkBox: Painter,
    val checkBoxOutlineBlank: Painter,
    val contentCopy: Painter,
    val check: Painter,
)

/**
 * Shared [MarkdownIconPainters] hoisted by `ChatWorkspace` / `MarkdownText`. Callers fall back to
 * `rememberVectorPainter` when `null` so standalone previews and unit tests render identically.
 */
internal val LocalMarkdownIconPainters = staticCompositionLocalOf<MarkdownIconPainters?> { null }

@Composable
internal fun rememberMarkdownIconPainters(): MarkdownIconPainters {
    val checkBox = rememberVectorPainter(Icons.Rounded.CheckBox)
    val checkBoxOutlineBlank = rememberVectorPainter(Icons.Rounded.CheckBoxOutlineBlank)
    val contentCopy = rememberVectorPainter(Icons.Rounded.ContentCopy)
    val check = rememberVectorPainter(Icons.Rounded.Check)
    return remember(checkBox, checkBoxOutlineBlank, contentCopy, check) {
        MarkdownIconPainters(
            checkBox = checkBox,
            checkBoxOutlineBlank = checkBoxOutlineBlank,
            contentCopy = contentCopy,
            check = check,
        )
    }
}
