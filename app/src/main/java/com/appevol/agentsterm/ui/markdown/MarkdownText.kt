package com.appevol.agentsterm.ui.markdown

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.FontStyle

/** Standalone layout for the same upstream blocks the chat list renders individually. */
@Composable
fun MarkdownText(
    markdown: String,
    modifier: Modifier = Modifier,
    textColor: Color = MaterialTheme.colorScheme.onSurface,
    isStreaming: Boolean = false,
) {
    val blocks = rememberParsedMarkdownBlocks(markdown = markdown, isStreaming = isStreaming)
    val style = rememberMarkdownStyle(textColor)
    MarkdownSelectionContainer {
        Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(BlockSpacing)) {
            blocks.forEachIndexed { index, block -> UpstreamBlock(block, index == 0, style) }
        }
    }
}

/** Colors and type for one Markdown rendering. A value, so unchanged blocks skip recomposition. */
@Immutable
internal data class MarkdownStyle(
    val textColor: Color,
    val mutedColor: Color,
    val accentColor: Color,
    val codeBackground: Color,
    val outlineColor: Color,
    val headerBackground: Color,
    val body: TextStyle,
    val headings: List<TextStyle>,
    val inline: InlineTextStyle,
) {
    fun heading(level: Int): TextStyle = headings[(level - 1).coerceIn(0, headings.lastIndex)]
}

@Composable
internal fun rememberMarkdownStyle(textColor: Color): MarkdownStyle {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val linkHandler = rememberMarkdownLinkHandler()
    val fonts = AppTheme.spec.fonts
    return remember(colors, typography, textColor, linkHandler, fonts) {
        val (bodyFont, headingFont) = when (fonts) {
            FontStyle.BRAND -> MarkdownBodyFont to MarkdownHeadingFont

            // The system sans-serif has real bold weights of its own.
            FontStyle.SYSTEM -> FontFamily.SansSerif to FontFamily.SansSerif

            FontStyle.MONO -> MarkdownMonoFont to MarkdownMonoFont
        }
        // Monospaced letters are wider, so a slightly smaller size keeps a similar line length.
        val bodySize = if (fonts == FontStyle.MONO) 14.sp else typography.bodyLarge.fontSize
        val body = typography.bodyLarge.copy(fontFamily = bodyFont, fontSize = bodySize, lineHeight = 23.sp)
        val title = typography.titleLarge.copy(fontFamily = headingFont, fontWeight = FontWeight.SemiBold)
        MarkdownStyle(
            textColor = textColor,
            mutedColor = colors.onSurfaceVariant,
            accentColor = colors.primary,
            codeBackground = colors.surfaceContainerHighest,
            outlineColor = colors.outlineVariant,
            headerBackground = colors.surfaceContainerHigh,
            body = body,
            headings = listOf(
                title.copy(fontSize = 21.sp, lineHeight = 27.sp),
                title.copy(fontSize = 18.5.sp, lineHeight = 25.sp),
                title.copy(fontSize = 16.5.sp, lineHeight = 23.sp),
                body.copy(fontWeight = FontWeight.SemiBold),
            ),
            inline = InlineTextStyle(
                codeColor = colors.primary,
                linkColor = colors.primary,
                linkHandler = linkHandler,
            ),
        )
    }
}

/** Web links open in the browser; VM file links copy their path, since the phone can't open them. */
@Composable
private fun rememberMarkdownLinkHandler(): MarkdownLinkHandler {
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val resources = LocalResources.current
    return remember(uriHandler, clipboard, context, resources) {
        MarkdownLinkHandler { target, isWeb ->
            if (isWeb) {
                // No app can handle some URIs; that must not crash the chat.
                runCatching { uriHandler.openUri(target) }
            } else {
                clipboard.setText(AnnotatedString(target))
                Toast.makeText(context, resources.getString(R.string.markdown_path_copied, target), Toast.LENGTH_SHORT)
                    .show()
            }
        }
    }
}

private val BlockSpacing = 10.dp
