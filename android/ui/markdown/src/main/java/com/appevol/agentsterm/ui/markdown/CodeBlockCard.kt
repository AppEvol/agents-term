package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.ui.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.delay

/** A fenced code block: language label, copy button, and code that scrolls sideways. */
@Composable
internal fun CodeBlockCard(language: String, code: String, leafKey: String = "") {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val activeSearchIdx = searchHighlight?.activeMatchIndexFor(leafKey) ?: -1
    val highlightedCode =
        if (searchHighlight == null) {
            null
        } else {
            remember(
                code,
                searchHighlight.matcher,
                activeSearchIdx,
                searchHighlight.matchBackground,
                searchHighlight.activeMatchBackground,
                searchHighlight.activeMatchContentColor,
                leafKey,
            ) {
                applyPlainTextSearchHighlight(code, searchHighlight, leafKey)
            }
        }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1800)
            copied = false
        }
    }

    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .background(
                            AppTheme.surfaces.floatingContainer.copy(alpha = 0.7f),
                        )
                        .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = language.ifBlank { "code" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = MarkdownMonoFont,
                )
                IconButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(code))
                        copied = true
                    },
                ) {
                    val iconPainters = LocalMarkdownIconPainters.current
                    val painter =
                        if (copied) {
                            iconPainters?.check ?: rememberVectorPainter(Icons.Rounded.Check)
                        } else {
                            iconPainters?.contentCopy ?: rememberVectorPainter(AppIcons.ContentCopy)
                        }
                    Icon(
                        painter = painter,
                        contentDescription = stringResource(R.string.action_copy_code),
                        modifier = Modifier.size(16.dp),
                        tint =
                            if (copied) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                    )
                }
            }
            val scrollState = rememberScrollState()
            val codeModifier =
                Modifier.fillMaxWidth()
                    .horizontalFadingEdges(scrollState)
                    .horizontalScroll(scrollState)
                    .padding(12.dp)
            if (highlightedCode != null) {
                Text(
                    text = highlightedCode,
                    fontFamily = MarkdownMonoFont,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = codeModifier,
                )
            } else {
                Text(
                    text = code,
                    fontFamily = MarkdownMonoFont,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = codeModifier,
                )
            }
        }
    }
}
