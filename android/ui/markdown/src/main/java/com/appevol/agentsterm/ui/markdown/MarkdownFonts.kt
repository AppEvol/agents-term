package com.appevol.agentsterm.ui.markdown

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.appevol.agentsterm.core.ui.R as CoreUiR

/*
 * Markdown needs a real bold. A family that lists one regular file under every weight (as the
 * app theme's families do) tells Android it already has a bold font, so nothing is drawn bolder.
 * This family pairs the regular file with a real heavier one. Italic has no file of its own:
 * Android slants the upright font.
 */

internal val MarkdownMonoFont =
    FontFamily(
        Font(CoreUiR.font.jetbrains_mono, FontWeight.Normal),
        Font(CoreUiR.font.jetbrains_mono_bold, FontWeight.SemiBold),
    )
