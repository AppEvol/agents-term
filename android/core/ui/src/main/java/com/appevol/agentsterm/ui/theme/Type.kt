package com.appevol.agentsterm.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.core.ui.R

private val DisplayFontFamily =
    FontFamily(
        Font(R.font.space_grotesk, FontWeight.Normal),
        Font(R.font.space_grotesk, FontWeight.Medium),
        Font(R.font.space_grotesk, FontWeight.SemiBold),
        Font(R.font.space_grotesk, FontWeight.Bold),
    )

private val BodyFontFamily =
    FontFamily(
        Font(R.font.plus_jakarta_sans, FontWeight.Normal),
        Font(R.font.plus_jakarta_sans, FontWeight.Medium),
        Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
        Font(R.font.plus_jakarta_sans, FontWeight.Bold),
    )

val MonoFontFamily =
    FontFamily(
        Font(R.font.jetbrains_mono, FontWeight.Normal),
        Font(R.font.jetbrains_mono, FontWeight.Medium),
        Font(R.font.jetbrains_mono, FontWeight.SemiBold),
    )

/** [MonoFontFamily] for whole screens of text: the heavier weights use the real bold file. */
internal val MonoTextFontFamily =
    FontFamily(
        Font(R.font.jetbrains_mono, FontWeight.Normal),
        Font(R.font.jetbrains_mono, FontWeight.Medium),
        Font(R.font.jetbrains_mono_bold, FontWeight.SemiBold),
        Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
    )

/** Comic Neue: hand-lettered, like the captions of a comic. */
internal val ComicFontFamily =
    FontFamily(
        Font(R.font.comic_neue, FontWeight.Normal),
        Font(R.font.comic_neue, FontWeight.Medium),
        Font(R.font.comic_neue_bold, FontWeight.SemiBold),
        Font(R.font.comic_neue_bold, FontWeight.Bold),
    )

internal val AgentsTermTypography =
    appTypography(display = DisplayFontFamily, body = BodyFontFamily)

/** Classic editorial serif display/title typography paired with clean sans-serif body text. */
internal val GardenTeaTypography = appTypography(display = FontFamily.Serif, body = BodyFontFamily)

private fun style(
    family: FontFamily,
    weight: FontWeight,
    size: TextUnit,
    lineHeight: TextUnit,
    letterSpacing: TextUnit = TextUnit.Unspecified,
) =
    TextStyle(
        fontFamily = family,
        fontWeight = weight,
        fontSize = size,
        lineHeight = lineHeight,
        letterSpacing = letterSpacing,
    )

/** The app's type scale, set in the given families. */
internal fun appTypography(display: FontFamily, body: FontFamily) =
    Typography(
        displayLarge = style(display, FontWeight.Bold, 36.sp, 42.sp, (-0.5).sp),
        headlineMedium = style(display, FontWeight.Bold, 26.sp, 32.sp, (-0.25).sp),
        headlineSmall = style(display, FontWeight.Bold, 22.sp, 28.sp, (-0.2).sp),
        titleLarge = style(display, FontWeight.SemiBold, 20.sp, 26.sp),
        titleMedium = style(display, FontWeight.SemiBold, 16.sp, 22.sp),
        titleSmall = style(body, FontWeight.SemiBold, 14.sp, 20.sp),
        bodyLarge = style(body, FontWeight.Normal, 15.5.sp, 23.sp),
        bodyMedium = style(body, FontWeight.Normal, 14.sp, 20.sp),
        bodySmall = style(body, FontWeight.Normal, 12.5.sp, 18.sp),
        labelLarge = style(body, FontWeight.SemiBold, 13.sp, 18.sp),
        labelMedium = style(body, FontWeight.Medium, 12.sp, 16.sp),
        labelSmall = style(body, FontWeight.Medium, 11.sp, 14.sp, 0.25.sp),
    )

/** Markdown body and heading font pairing with real bold weights for the current theme. */
@Immutable
data class MarkdownFontTokens(
    val body: FontFamily,
    val heading: FontFamily,
    /**
     * Explicit body font size when the font family needs scaling (e.g. monospaced 14.sp), or
     * [TextUnit.Unspecified].
     */
    val bodySize: TextUnit = TextUnit.Unspecified,
)

private val MarkdownBrandBodyFont =
    FontFamily(
        Font(R.font.plus_jakarta_sans, FontWeight.Normal),
        Font(R.font.plus_jakarta_sans_semibold, FontWeight.SemiBold),
    )

private val MarkdownBrandHeadingFont =
    FontFamily(
        Font(R.font.space_grotesk, FontWeight.Normal),
        Font(R.font.space_grotesk_semibold, FontWeight.SemiBold),
    )

private val MarkdownMonoTextFont =
    FontFamily(
        Font(R.font.jetbrains_mono, FontWeight.Normal),
        Font(R.font.jetbrains_mono_bold, FontWeight.SemiBold),
    )

private val BrandMarkdownFonts =
    MarkdownFontTokens(body = MarkdownBrandBodyFont, heading = MarkdownBrandHeadingFont)
private val SystemMarkdownFonts =
    MarkdownFontTokens(body = FontFamily.SansSerif, heading = FontFamily.SansSerif)
private val MonoMarkdownFonts =
    MarkdownFontTokens(
        body = MarkdownMonoTextFont,
        heading = MarkdownMonoTextFont,
        bodySize = 14.sp,
    )
private val ComicMarkdownFonts =
    MarkdownFontTokens(body = ComicFontFamily, heading = ComicFontFamily)
private val SerifMarkdownFonts =
    MarkdownFontTokens(body = MarkdownBrandBodyFont, heading = FontFamily.Serif)

internal fun FontStyle.toMarkdownFonts(): MarkdownFontTokens =
    when (this) {
        FontStyle.BRAND -> BrandMarkdownFonts
        FontStyle.SYSTEM -> SystemMarkdownFonts
        FontStyle.MONO -> MonoMarkdownFonts
        FontStyle.COMIC -> ComicMarkdownFonts
        FontStyle.SERIF -> SerifMarkdownFonts
    }
