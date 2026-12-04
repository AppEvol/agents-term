package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.graphics.Color

// AgentsTerm Obsidian-Slate + Electric Cobalt & Emerald Palette
val AgentsTermBlue = Color(0xFF4F8CFF)
val AgentsTermBlueSoft = Color(0xFF8AB4F8)
val AgentsTermPurple = Color(0xFF9E7BFF)
val AgentsTermAmber = Color(0xFFF5A623)
val AgentsTermEmerald = Color(0xFF34D399)
val AgentsTermRed = Color(0xFFEF5350)
val AgentsTermIdleSlate = Color(0xFF7B8794)

// Dark surfaces
val DarkBackground = Color(0xFF0B0F17)
val DarkSurface = Color(0xFF111722)
val DarkSurfaceVariant = Color(0xFF1B2333)
val DarkSurfaceContainerLowest = Color(0xFF070A10)
val DarkSurfaceContainerLow = Color(0xFF111722)
val DarkSurfaceContainer = Color(0xFF171F2E)
val DarkSurfaceContainerHigh = Color(0xFF202A3D)
val DarkSurfaceContainerHighest = Color(0xFF2A364F)
val DarkOnSurface = Color(0xFFE8EEF8)
val DarkOnSurfaceVariant = Color(0xFF9AA8C2)
val DarkOutline = Color(0xFF364461)
val DarkOutlineVariant = Color(0xFF232D42)
val DarkPrimaryContainer = Color(0xFF1A3358)
val DarkOnPrimaryContainer = Color(0xFFD6E6FF)
val DarkSecondaryContainer = Color(0xFF2A1F4A)
val DarkOnSecondaryContainer = Color(0xFFE7DEFF)

// Light surfaces
val LightPrimary = Color(0xFF1D4ED8)
val LightPrimaryContainer = Color(0xFFDBEAFE)
val LightOnPrimaryContainer = Color(0xFF1E3A8A)
val LightSecondary = Color(0xFF6D28D9)
val LightSecondaryContainer = Color(0xFFEDE9FE)
val LightOnSecondaryContainer = Color(0xFF4C1D95)
val LightTertiary = Color(0xFF059669)
val LightBackground = Color(0xFFF6F8FC)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFEEF2F8)
val LightSurfaceContainerLowest = Color(0xFFF1F5F9)
val LightSurfaceContainerLow = Color(0xFFF8FAFC)
val LightSurfaceContainer = Color(0xFFEEF2F7)
val LightSurfaceContainerHigh = Color(0xFFE2E8F0)
val LightSurfaceContainerHighest = Color(0xFFD5DFEC)
val LightOnSurface = Color(0xFF0F172A)
val LightOnSurfaceVariant = Color(0xFF475569)
val LightOutline = Color(0xFFCBD5E1)
val LightOutlineVariant = Color(0xFFE2E8F0)
val LightError = Color(0xFFDC2626)

// Semantic colors tuned for the light palette, where the dark palette's pastels wash out.
val LightInfo = Color(0xFF1D4ED8)
val LightSuccess = Color(0xFF047857)
val LightWarning = Color(0xFFB45309)
val LightAccent = Color(0xFF6D28D9)
val LightIdle = Color(0xFF64748B)

// Retro Desktop palette: blue title bars over beige window chrome.
val RetroBlue = Color(0xFF0054E3)
val RetroNavy = Color(0xFF0A246A)
val RetroSelection = Color(0xFF316AC5)
val RetroSelectionSoft = Color(0xFFC1D2EE)
val RetroBeige = Color(0xFFECE9D8)
val RetroBeigeLight = Color(0xFFF7F5EC)
val RetroBeigeDeep = Color(0xFFE2DEC9)
val RetroBeigeDeeper = Color(0xFFD6D1BA)
val RetroBeigeShadow = Color(0xFFACA899)
val RetroGroupBorder = Color(0xFFD0D0BF)
val RetroInputBorder = Color(0xFF7F9DB9)
val RetroInk = Color(0xFF000000)
val RetroInkMuted = Color(0xFF4A473A)
val RetroInkDisabled = Color(0xFFACA899)
val RetroGroupTitle = Color(0xFF0046D5)
val RetroGreen = Color(0xFF1F7A16)
val RetroOrange = Color(0xFFB85C00)
val RetroRed = Color(0xFFC4210F)
val RetroPurple = Color(0xFF6B3FA0)
val RetroIdle = Color(0xFF7A7868)
val RetroTooltip = Color(0xFFFFFFE1)

// The Retro title bar: a bright highlight along the top edge, a long mid-blue body, and a dark lip
// along the bottom edge.
val RetroTitleBarBands =
    BandedGradient(
        0.00f to Color(0xFF0997FF),
        0.08f to Color(0xFF0053EE),
        0.40f to Color(0xFF0050EE),
        0.88f to Color(0xFF0066FF),
        0.93f to Color(0xFF0066FF),
        0.95f to Color(0xFF005BFF),
        0.96f to Color(0xFF003DD7),
        1.00f to Color(0xFF003DD7),
    )

// For thumbnails too small to show the bands.
val RetroTitleBarFallbackColors = listOf(Color(0xFF0053EE), Color(0xFF0066FF))
val RetroTitleTextShadow = Color(0xFF0F1089)
val RetroOnTitleBarMuted = Color(0xFFD6E4FF)

// Caption buttons (minimize, maximize) on the title bar.
val RetroCaptionButtonColors = listOf(Color(0xFF6BA5FF), Color(0xFF2A6CEC), Color(0xFF1A4BC4))

// The red close button, and the frame around a window.
val RetroCloseButtonColors = listOf(Color(0xFFF1A689), Color(0xFFD5462A), Color(0xFFB02A12))
val RetroWindowFrame = Color(0xFF0855DD)
val RetroWindowFrameEdge = Color(0xFF001EA0)

// Push buttons: a white-to-warm-grey face inside a navy border.
val RetroButtonBorder = Color(0xFF003C74)
val RetroButtonBorderDisabled = Color(0xFFC9C7BA)
val RetroButtonFaceBands =
    BandedGradient(0.00f to Color.White, 0.86f to Color(0xFFECEBE5), 1.00f to Color(0xFFD8D0C4))
val RetroButtonPressedBands =
    BandedGradient(
        0.00f to Color(0xFFCDCAC3),
        0.08f to Color(0xFFE3E3DB),
        0.94f to Color(0xFFE5E5DE),
        1.00f to Color(0xFFF2F2F1),
    )
val RetroButtonFaceDisabled = Color(0xFFF5F4EA)

// The ring inside the default button of a dialog.
val RetroDefaultRingColors = listOf(Color(0xFFCEE7FF), Color(0xFFBCD4F6), Color(0xFF89ADE4))

// Check boxes and radio buttons.
val RetroCheckBorder = Color(0xFF1D5281)
val RetroCheckBorderDisabled = Color(0xFFCAC8BB)
val RetroCheckFaceColors = listOf(Color(0xFFDCDCD7), Color.White)
val RetroCheckMark = Color(0xFF21A121)

// The Start button.
val RetroStartGreen = Color(0xFF3C923A)
val RetroStartBands =
    BandedGradient(
        0.00f to Color(0xFF7CC576),
        0.08f to Color(0xFF47A341),
        0.50f to Color(0xFF3C923A),
        0.90f to Color(0xFF2F7E2E),
        1.00f to Color(0xFF25681F),
    )
val RetroStartBorder = Color(0xFF1E5A1A)
val RetroStartTextShadow = Color(0xFF1B4D16)

// Tab controls: the selected tab wears an orange cap.
val RetroTabBorder = Color(0xFF91A7B4)
val RetroTabPageBorder = Color(0xFF919B9C)
val RetroTabPage = Color(0xFFFCFCFE)
val RetroTabFaceBands =
    BandedGradient(
        0.00f to Color.White,
        0.26f to Color(0xFFFAFAF9),
        0.95f to Color(0xFFF0F0EA),
        1.00f to Color(0xFFECEBE5),
    )
val RetroTabCapEdge = Color(0xFFE68B2C)
val RetroTabCap = Color(0xFFFFC73C)

// The Explorer task pane: a blue gutter holding pale panels with gradient headers.
val RetroTaskPaneColors = listOf(Color(0xFF7BA2E7), Color(0xFF6375D6))
val RetroTaskHeaderColors = listOf(Color.White, Color(0xFFC6D3F7))
val RetroTaskHeaderText = Color(0xFF215DC6)
val RetroTaskBody = Color(0xFFD6DFF7)

// The sky, clouds (x, y and radius as fractions of the size) and hills of the retro backdrop.
val RetroSkyColors = listOf(Color(0xFF1E5ACB), Color(0xFF3F86E6), Color(0xFF9CCBF7))
val RetroClouds =
    listOf(
        Triple(0.63f, 0.21f, 0.13f),
        Triple(0.71f, 0.25f, 0.17f),
        Triple(0.80f, 0.22f, 0.12f),
        Triple(0.31f, 0.31f, 0.09f),
        Triple(0.37f, 0.33f, 0.11f),
    )
val RetroFarHillColors = listOf(Color(0xFF6FB63A), Color(0xFF3E8A1E))
val RetroNearHillColors = listOf(Color(0xFF8ED04B), Color(0xFF4C9F22))

// The marquee progress bar's green blocks.
val RetroProgressBorder = Color(0xFF686868)
val RetroProgressBands =
    BandedGradient(
        0.00f to Color(0xFFACEDAD),
        0.14f to Color(0xFF7BE47D),
        0.28f to Color(0xFF4CDA50),
        0.42f to Color(0xFF2ED330),
        0.57f to Color(0xFF42D845),
        0.71f to Color(0xFF76E275),
        0.85f to Color(0xFF8FE791),
        1.00f to Color.White,
    )

// The tab drawer: white cards with a warm edge on the beige pane, pale green once finished, and a
// glossy blue bar under the selected one.
val RetroCardBorder = Color(0xFFC3BEA6)
val RetroCardFinished = Color(0xFFE5F1DA)
val RetroCardFinishedBorder = Color(0xFFA6C996)
val RetroWorkingChip = Color(0xFFD3E2FA)
val RetroSelectedRowBands =
    BandedGradient(
        0.00f to Color(0xFF5A9BF5),
        0.06f to Color(0xFF2E73EA),
        0.50f to Color(0xFF1A5EDD),
        1.00f to Color(0xFF0C47C0),
    )

// Status colors that stay readable on the blue title bar.
val RetroTitleInfo = Color(0xFFBFDCFF)
val RetroTitleSuccess = Color(0xFF9BF57A)
val RetroTitleWarning = Color(0xFFFFD75E)
val RetroTitleDanger = Color(0xFFFFB3A8)
val RetroTitleAccent = Color(0xFFE0CCFF)
val RetroTitleIdle = Color(0xFFC9D8F5)

// 90s Hacking: a green phosphor screen. Fully saturated green on pure black glows and blurs when
// read at length, so the accent is a softer green, text is a pale mint, and secondary text a
// grey-green.
val Hacking90sGreen = Color(0xFF3FE06C)
val Hacking90sPhosphor = Color(0xFFD3F5DA)
val Hacking90sPhosphorMuted = Color(0xFF86A891)
val Hacking90sPhosphorDim = Color(0xFF5C7A66)

// The white-hot leading glyph of a falling column.
val Hacking90sGlint = Color(0xFFEAFFEF)
val Hacking90sGreenLight = Color(0xFF86EFA5)
val Hacking90sOnGreen = Color(0xFF00210B)
val Hacking90sBackground = Color(0xFF050B07)
val Hacking90sSurface = Color(0xFF080F0A)
val Hacking90sSurfaceContainerLow = Color(0xFF0A130D)
val Hacking90sSurfaceContainer = Color(0xFF0D1811)
val Hacking90sSurfaceContainerHigh = Color(0xFF112017)
val Hacking90sSurfaceContainerHighest = Color(0xFF162A1D)
val Hacking90sOutline = Color(0xFF2C6B40)
val Hacking90sOutlineVariant = Color(0xFF1C3A26)
val Hacking90sGreenContainer = Color(0xFF0F4423)
val Hacking90sGreenContainerDim = Color(0xFF143320)
val Hacking90sOnGreenContainer = Color(0xFFC9F7D3)
val Hacking90sGreenDeep = Color(0xFF1B8A3E)

// "New tab" is a dark key with a lit green edge rather than a solid green block.
val Hacking90sActionFace = Color(0xFF0C2A17)

// Statuses keep their own hues, so a blocked or failed tab still stands out on a green screen.
val Hacking90sTeal = Color(0xFF2EE6C8)
val Hacking90sAmber = Color(0xFFFFB000)
val Hacking90sRed = Color(0xFFFF4D4D)
val Hacking90sLime = Color(0xFFB8FF3C)

// Comic: a bright page of a comic. Warm cream paper, black ink for every outline, and flat, sunny
// inks: mustard, sky teal, caption-box blue and a warm red.
val ComicPaper = Color(0xFFFAEFD8)
val ComicPaperLight = Color(0xFFFDF6E6)
val ComicPaperDeep = Color(0xFFEFDDB9)
val ComicPaperDeeper = Color(0xFFE0C898)
val ComicInk = Color(0xFF1C1A17)
val ComicInkMuted = Color(0xFF4F4A40)
val ComicInkFaint = Color(0xFF8A8170)
val ComicMustard = Color(0xFFF6BB3C)
val ComicMustardDeep = Color(0xFFDD8E1F)
val ComicTeal = Color(0xFF8FCFC4)
val ComicTealPale = Color(0xFFC4E4DA)
val ComicTealDeep = Color(0xFF1F6B5C)
val ComicRed = Color(0xFFD5452F)
val ComicBlue = Color(0xFF2456C4)
val ComicOrange = Color(0xFFE8892B)
val ComicPurple = Color(0xFF6B4BA3)
val ComicGreen = Color(0xFF2E9E5B)

// The sky behind the title bars, and the clouds in it.
val ComicSky = Color(0xFF9AD6CF)
val ComicCloud = Color(0xFFFFFBF0)

// Steampunk: a brass workshop under an open sky. Parchment panels in riveted brass frames, walnut
// ink, amber for the things you press and verdigris for the things that are selected.
val SteamParchment = Color(0xFFF1DDB0)
val SteamParchmentLight = Color(0xFFFAEBCB)
val SteamParchmentDeep = Color(0xFFE3C68E)
val SteamParchmentDeeper = Color(0xFFD0AC6C)
val SteamInk = Color(0xFF2B1A0E)
val SteamInkMuted = Color(0xFF4E3826)
val SteamInkFaint = Color(0xFF8C7355)
val SteamBrassLight = Color(0xFFF7D98A)
val SteamBrass = Color(0xFFC8922E)
val SteamBrassDeep = Color(0xFF7A4F16)
val SteamAmber = Color(0xFFF2B33A)
val SteamAmberDeep = Color(0xFFC97A14)
val SteamCopper = Color(0xFFB5622E)
val SteamVerdigris = Color(0xFF5FB3A8)
val SteamVerdigrisPale = Color(0xFFBFE0D2)
val SteamVerdigrisDeep = Color(0xFF165A56)
val SteamRed = Color(0xFFB93A26)
val SteamBlue = Color(0xFF2459B8)
val SteamOrange = Color(0xFFD9772A)
val SteamPurple = Color(0xFF6A4A9C)
val SteamGreen = Color(0xFF2E8B4E)

// The sky behind the title bars, and the clouds in it.
val SteamSky = Color(0xFF8EC3E6)
val SteamSkyDeep = Color(0xFF5E9FD0)
val SteamCloud = Color(0xFFFFF6E3)

// Night Glass: frosted panes over a night sky lit by violet and blue lights. The page and anything
// that floats over content are solid; the panes on the page are a pale lavender tint that lets the
// lights show through.
val GlassNight = Color(0xFF0B0A1C)
val GlassNightSurface = Color(0xFF100F26)
val GlassNightRaised = Color(0xFF16142F)
val GlassNightDeep = Color(0xFF07061A)
val GlassTint = Color(0xFFC9C2FF)
val GlassPane = GlassTint.copy(alpha = 0.07f)
val GlassPaneHigh = GlassTint.copy(alpha = 0.11f)
val GlassPaneHighest = GlassTint.copy(alpha = 0.16f)

// The lit edge of a pane. Solid, so a faded copy of it stays a faint line.
val GlassEdge = Color(0xFF3B3766)
val GlassEdgeBright = Color(0xFF6A64A8)

// Text is near white and secondary text a light lavender, so both read on a pane over a light.
val GlassText = Color(0xFFF1EEFF)
val GlassTextMuted = Color(0xFFC9C5EA)
val GlassTextFaint = Color(0xFF9A96BC)
val GlassViolet = Color(0xFFC3B5FF)
val GlassOnViolet = Color(0xFF1B0F4A)
val GlassVioletContainer = Color(0xFF34298A)
val GlassOnVioletContainer = Color(0xFFE9E4FF)
val GlassOrchid = Color(0xFFE0A8FF)
val GlassOnOrchid = Color(0xFF35104F)
val GlassOrchidContainer = Color(0xFF43266E)
val GlassOnOrchidContainer = Color(0xFFF3E1FF)
val GlassInverseSurface = Color(0xFFE6E1FF)
val GlassOnInverseSurface = Color(0xFF1A1838)

// The button a screen expects you to press runs from violet to blue, dark enough for white text.
val GlassActionViolet = Color(0xFF6D3BF5)
val GlassActionBlue = Color(0xFF3D63F0)

val GlassBlue = Color(0xFF8FB2FF)
val GlassGreen = Color(0xFF4ADE80)
val GlassOnGreen = Color(0xFF04261B)
val GlassAmber = Color(0xFFFBBF24)
val GlassRose = Color(0xFFFF7A8E)
val GlassOnRose = Color(0xFF3B0712)
val GlassLilac = Color(0xFFC4A1FF)

// The lights behind the panes.
val GlassGlowViolet = Color(0xFF7C4DFF)
val GlassGlowBlue = Color(0xFF3B5BFF)
val GlassGlowOrchid = Color(0xFFA64DFF)
