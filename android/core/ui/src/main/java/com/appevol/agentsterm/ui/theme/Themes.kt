package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.terminal.model.TerminalThemePalette

private val MidnightColors =
    darkColorScheme(
        primary = AgentsTermBlueSoft,
        onPrimary = Color(0xFF07162B),
        primaryContainer = DarkPrimaryContainer,
        onPrimaryContainer = DarkOnPrimaryContainer,
        secondary = Color(0xFFB8A1FF),
        onSecondary = Color(0xFF1E103D),
        secondaryContainer = DarkSecondaryContainer,
        onSecondaryContainer = DarkOnSecondaryContainer,
        tertiary = AgentsTermEmerald,
        onTertiary = Color(0xFF04261B),
        background = DarkBackground,
        onBackground = DarkOnSurface,
        surface = DarkSurface,
        onSurface = DarkOnSurface,
        surfaceVariant = DarkSurfaceVariant,
        onSurfaceVariant = DarkOnSurfaceVariant,
        surfaceContainerLowest = DarkSurfaceContainerLowest,
        surfaceContainerLow = DarkSurfaceContainerLow,
        surfaceContainer = DarkSurfaceContainer,
        surfaceContainerHigh = DarkSurfaceContainerHigh,
        surfaceContainerHighest = DarkSurfaceContainerHighest,
        outline = DarkOutline,
        outlineVariant = DarkOutlineVariant,
        error = AgentsTermRed,
    )

private val DaylightColors =
    lightColorScheme(
        primary = LightPrimary,
        onPrimary = Color.White,
        primaryContainer = LightPrimaryContainer,
        onPrimaryContainer = LightOnPrimaryContainer,
        secondary = LightSecondary,
        onSecondary = Color.White,
        secondaryContainer = LightSecondaryContainer,
        onSecondaryContainer = LightOnSecondaryContainer,
        tertiary = LightTertiary,
        onTertiary = Color.White,
        background = LightBackground,
        onBackground = LightOnSurface,
        surface = LightSurface,
        onSurface = LightOnSurface,
        surfaceVariant = LightSurfaceVariant,
        onSurfaceVariant = LightOnSurfaceVariant,
        surfaceContainerLowest = LightSurfaceContainerLowest,
        surfaceContainerLow = LightSurfaceContainerLow,
        surfaceContainer = LightSurfaceContainer,
        surfaceContainerHigh = LightSurfaceContainerHigh,
        surfaceContainerHighest = LightSurfaceContainerHighest,
        outline = LightOutline,
        outlineVariant = LightOutlineVariant,
        error = LightError,
    )

// White content panes and menus on beige window chrome, with the pale-blue retro selection
// highlight.
private val RetroColors =
    lightColorScheme(
        primary = RetroBlue,
        onPrimary = Color.White,
        primaryContainer = RetroSelectionSoft,
        onPrimaryContainer = RetroNavy,
        inversePrimary = RetroBlue,
        secondary = RetroSelection,
        onSecondary = Color.White,
        secondaryContainer = RetroSelectionSoft,
        onSecondaryContainer = RetroNavy,
        tertiary = RetroGreen,
        onTertiary = Color.White,
        background = RetroBeige,
        onBackground = RetroInk,
        surface = RetroBeige,
        onSurface = RetroInk,
        surfaceVariant = RetroBeigeDeep,
        onSurfaceVariant = RetroInkMuted,
        // Raised surfaces stay beige instead of picking up a blue cast.
        surfaceTint = RetroBeige,
        // Snackbars look like pale-yellow tooltips.
        inverseSurface = RetroTooltip,
        inverseOnSurface = RetroInk,
        surfaceBright = Color.White,
        surfaceDim = RetroBeigeDeeper,
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = RetroBeigeLight,
        surfaceContainer = Color.White,
        surfaceContainerHigh = RetroBeigeDeep,
        surfaceContainerHighest = RetroBeigeDeeper,
        outline = RetroInputBorder,
        outlineVariant = RetroGroupBorder,
        error = RetroRed,
        onError = Color.White,
    )

// One hue throughout: accents are green, body text a pale mint, and the leading-glyph white-green
// marks what is selected or highlighted.
private val Hacking90sColors =
    darkColorScheme(
        primary = Hacking90sGreen,
        onPrimary = Hacking90sOnGreen,
        primaryContainer = Hacking90sGreenContainer,
        onPrimaryContainer = Hacking90sOnGreenContainer,
        inversePrimary = Hacking90sGreenDeep,
        secondary = Hacking90sGreenLight,
        onSecondary = Hacking90sOnGreen,
        secondaryContainer = Hacking90sGreenContainerDim,
        onSecondaryContainer = Hacking90sOnGreenContainer,
        tertiary = Hacking90sGlint,
        onTertiary = Hacking90sOnGreen,
        background = Hacking90sBackground,
        onBackground = Hacking90sPhosphor,
        surface = Hacking90sSurface,
        onSurface = Hacking90sPhosphor,
        surfaceVariant = Hacking90sSurfaceContainerHigh,
        onSurfaceVariant = Hacking90sPhosphorMuted,
        inverseSurface = Hacking90sPhosphor,
        inverseOnSurface = Hacking90sOnGreen,
        surfaceBright = Hacking90sSurfaceContainerHighest,
        surfaceDim = Hacking90sBackground,
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Hacking90sSurfaceContainerLow,
        surfaceContainer = Hacking90sSurfaceContainer,
        surfaceContainerHigh = Hacking90sSurfaceContainerHigh,
        surfaceContainerHighest = Hacking90sSurfaceContainerHighest,
        outline = Hacking90sOutline,
        outlineVariant = Hacking90sOutlineVariant,
        error = Hacking90sRed,
        onError = Color.Black,
    )

// Black ink on cream paper. The accent is a deep teal that reads on the paper; the pale teal and
// mustard are the flat fills of selected and highlighted things. Outlines are ink, faint ones too.
private val ComicColors =
    lightColorScheme(
        primary = ComicTealDeep,
        onPrimary = ComicPaperLight,
        primaryContainer = ComicTealPale,
        onPrimaryContainer = ComicInk,
        inversePrimary = ComicTeal,
        secondary = ComicTeal,
        onSecondary = ComicInk,
        secondaryContainer = ComicMustard,
        onSecondaryContainer = ComicInk,
        tertiary = ComicRed,
        onTertiary = ComicPaperLight,
        background = ComicPaper,
        onBackground = ComicInk,
        surface = ComicPaper,
        onSurface = ComicInk,
        surfaceVariant = ComicPaperDeep,
        onSurfaceVariant = ComicInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = ComicInk,
        inverseOnSurface = ComicPaperLight,
        surfaceBright = ComicPaperLight,
        surfaceDim = ComicPaperDeep,
        surfaceContainerLowest = ComicPaperLight,
        surfaceContainerLow = ComicPaperLight,
        surfaceContainer = ComicPaperLight,
        surfaceContainerHigh = ComicPaperDeep,
        surfaceContainerHighest = ComicPaperDeeper,
        outline = ComicInk,
        outlineVariant = ComicInkMuted,
        error = ComicRed,
        onError = ComicPaperLight,
    )

// Walnut ink on parchment. The accent is a deep verdigris; amber and the pale verdigris are the
// fills of pressed and selected things. Outlines are the dark brass of a frame's shadow side.
private val SteampunkColors =
    lightColorScheme(
        primary = SteamVerdigrisDeep,
        onPrimary = SteamParchmentLight,
        primaryContainer = SteamVerdigrisPale,
        onPrimaryContainer = SteamInk,
        inversePrimary = SteamVerdigris,
        secondary = SteamCopper,
        onSecondary = SteamParchmentLight,
        secondaryContainer = SteamAmber,
        onSecondaryContainer = SteamInk,
        tertiary = SteamRed,
        onTertiary = SteamParchmentLight,
        background = SteamParchment,
        onBackground = SteamInk,
        surface = SteamParchment,
        onSurface = SteamInk,
        surfaceVariant = SteamParchmentDeep,
        onSurfaceVariant = SteamInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = SteamInk,
        inverseOnSurface = SteamParchmentLight,
        surfaceBright = SteamParchmentLight,
        surfaceDim = SteamParchmentDeep,
        surfaceContainerLowest = SteamParchmentLight,
        surfaceContainerLow = SteamParchmentLight,
        surfaceContainer = SteamParchmentLight,
        surfaceContainerHigh = SteamParchmentDeep,
        surfaceContainerHighest = SteamParchmentDeeper,
        outline = SteamBrassDeep,
        outlineVariant = SteamInkFaint,
        error = SteamRed,
        onError = SteamParchmentLight,
    )

// Neo-Tokyo obsidian night with crisp electric cyan primary, hot neon magenta secondary,
// chamfered slate-violet panels, and ice-white lettering.
private val CyberpunkColors =
    darkColorScheme(
        primary = CyberpunkCyan,
        onPrimary = CyberpunkOnCyan,
        primaryContainer = CyberpunkPrimaryContainer,
        onPrimaryContainer = CyberpunkOnPrimaryContainer,
        inversePrimary = CyberpunkActionStart,
        secondary = CyberpunkMagenta,
        onSecondary = CyberpunkOnMagenta,
        secondaryContainer = CyberpunkSecondaryContainer,
        onSecondaryContainer = CyberpunkOnSecondaryContainer,
        tertiary = CyberpunkMint,
        onTertiary = CyberpunkOnMint,
        background = CyberpunkObsidian,
        onBackground = CyberpunkInk,
        surface = CyberpunkSurface,
        onSurface = CyberpunkInk,
        surfaceVariant = CyberpunkSurfaceContainerHigh,
        onSurfaceVariant = CyberpunkInkMuted,
        inverseSurface = CyberpunkInverseSurface,
        inverseOnSurface = CyberpunkOnInverseSurface,
        surfaceBright = CyberpunkSurfaceContainerHighest,
        surfaceDim = CyberpunkObsidian,
        surfaceContainerLowest = CyberpunkSurfaceLowest,
        surfaceContainerLow = CyberpunkSurfaceLow,
        surfaceContainer = CyberpunkSurfaceContainer,
        surfaceContainerHigh = CyberpunkSurfaceContainerHigh,
        surfaceContainerHighest = CyberpunkSurfaceContainerHighest,
        outline = CyberpunkOutline,
        outlineVariant = CyberpunkOutlineVariant,
        error = CyberpunkCrimson,
        onError = CyberpunkOnCrimson,
    )

// Warm snow on deep evergreen pine, with candlelight gold accents and holly crimson highlights.
private val ChristmasColors =
    darkColorScheme(
        primary = ChristmasGold,
        onPrimary = ChristmasOnGold,
        primaryContainer = ChristmasCrimsonContainer,
        onPrimaryContainer = ChristmasOnCrimsonContainer,
        inversePrimary = ChristmasRibbonRed,
        secondary = ChristmasHollyRed,
        onSecondary = ChristmasOnHollyRed,
        secondaryContainer = ChristmasPineContainer,
        onSecondaryContainer = ChristmasOnPineContainer,
        tertiary = ChristmasPineGreen,
        onTertiary = ChristmasOnPineGreen,
        background = ChristmasNight,
        onBackground = ChristmasSnow,
        surface = ChristmasSurface,
        onSurface = ChristmasSnow,
        surfaceVariant = ChristmasSurfaceContainerHigh,
        onSurfaceVariant = ChristmasSnowMuted,
        inverseSurface = ChristmasInverseSurface,
        inverseOnSurface = ChristmasOnInverseSurface,
        surfaceBright = ChristmasSurfaceContainerHighest,
        surfaceDim = ChristmasNight,
        surfaceContainerLowest = ChristmasSurfaceLowest,
        surfaceContainerLow = ChristmasSurfaceLow,
        surfaceContainer = ChristmasSurfaceContainer,
        surfaceContainerHigh = ChristmasSurfaceContainerHigh,
        surfaceContainerHighest = ChristmasSurfaceContainerHighest,
        outline = ChristmasOutline,
        outlineVariant = ChristmasOutlineVariant,
        error = ChristmasBerryRed,
        onError = ChristmasOnHollyRed,
    )

// Warm porcelain cream and clotted-cream linen, botanical sage primary, dusty English rose
// selection containers, antique teacup gold borders, and deep forest-espresso ink.
private val GardenTeaColors =
    lightColorScheme(
        primary = GardenTeaSage,
        onPrimary = GardenTeaOnSage,
        primaryContainer = GardenTeaRoseBlush,
        onPrimaryContainer = GardenTeaOnRoseBlush,
        inversePrimary = GardenTeaActionStart,
        secondary = GardenTeaRosewood,
        onSecondary = GardenTeaOnRosewood,
        secondaryContainer = GardenTeaRoseBlushChip,
        onSecondaryContainer = GardenTeaOnRoseBlush,
        tertiary = GardenTeaGold,
        onTertiary = GardenTeaOnGold,
        background = GardenTeaLinen,
        onBackground = GardenTeaInk,
        surface = GardenTeaSurface,
        onSurface = GardenTeaInk,
        surfaceVariant = GardenTeaBiscuit,
        onSurfaceVariant = GardenTeaInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = GardenTeaInverseSurface,
        inverseOnSurface = GardenTeaInverseOnSurface,
        surfaceBright = GardenTeaPorcelainLowest,
        surfaceDim = GardenTeaLinenDeep,
        surfaceContainerLowest = GardenTeaPorcelainLowest,
        surfaceContainerLow = GardenTeaPorcelainLow,
        surfaceContainer = GardenTeaPorcelain,
        surfaceContainerHigh = GardenTeaBiscuit,
        surfaceContainerHighest = GardenTeaLinenDeep,
        outline = GardenTeaOutline,
        outlineVariant = GardenTeaOutlineVariant,
        error = GardenTeaRosehipRed,
        onError = GardenTeaOnRosewood,
    )

// Sun-baked ivory plaster and warm alabaster stationery, deep peacock-emerald bars and primary,
// burnished Venetian terracotta actions, antique sunlit gold borders, and espresso-charcoal ink.
private val VacationColors =
    lightColorScheme(
        primary = VacationEmerald,
        onPrimary = VacationAlabasterLowest,
        primaryContainer = VacationTerracottaBlush,
        onPrimaryContainer = VacationOnTerracottaBlush,
        inversePrimary = VacationTerracotta,
        secondary = VacationTerracotta,
        onSecondary = VacationAlabasterLowest,
        secondaryContainer = VacationTerracottaBlush,
        onSecondaryContainer = VacationOnTerracottaBlush,
        tertiary = VacationGoldDeep,
        onTertiary = VacationAlabasterLowest,
        background = VacationPlaster,
        onBackground = VacationInk,
        surface = VacationSurface,
        onSurface = VacationInk,
        surfaceVariant = VacationSand,
        onSurfaceVariant = VacationInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = VacationInverseSurface,
        inverseOnSurface = VacationInverseOnSurface,
        surfaceBright = VacationAlabasterLowest,
        surfaceDim = VacationSandDeep,
        surfaceContainerLowest = VacationAlabasterLowest,
        surfaceContainerLow = VacationSandLow,
        surfaceContainer = VacationAlabaster,
        surfaceContainerHigh = VacationSand,
        surfaceContainerHighest = VacationSandDeep,
        outline = VacationOutline,
        outlineVariant = VacationOutlineVariant,
        error = VacationDanger,
        onError = VacationAlabasterLowest,
    )

// Moody chiaroscuro Renaissance gallery: smoked umber walls, matte walnut frames, antique gold
// leaf primary, Venetian crimson-velvet containers, copper verdigris, and candlelit parchment ink.
private val FeverMuseumColors =
    darkColorScheme(
        primary = FeverMuseumGold,
        onPrimary = FeverMuseumOnGold,
        primaryContainer = FeverMuseumCrimsonContainer,
        onPrimaryContainer = FeverMuseumOnCrimsonContainer,
        inversePrimary = FeverMuseumCrimson,
        secondary = FeverMuseumVermilion,
        onSecondary = FeverMuseumOnGold,
        secondaryContainer = FeverMuseumPlaqueBg,
        onSecondaryContainer = FeverMuseumPlaqueText,
        tertiary = FeverMuseumVerdigris,
        onTertiary = FeverMuseumOnGold,
        background = FeverMuseumObsidian,
        onBackground = FeverMuseumParchment,
        surface = FeverMuseumSurface,
        onSurface = FeverMuseumParchment,
        surfaceVariant = FeverMuseumSurfaceContainerHigh,
        onSurfaceVariant = FeverMuseumParchmentMuted,
        inverseSurface = FeverMuseumInverseSurface,
        inverseOnSurface = FeverMuseumInverseOnSurface,
        surfaceBright = FeverMuseumSurfaceContainerHighest,
        surfaceDim = FeverMuseumObsidian,
        surfaceContainerLowest = FeverMuseumSurfaceLowest,
        surfaceContainerLow = FeverMuseumSurfaceLow,
        surfaceContainer = FeverMuseumSurfaceContainer,
        surfaceContainerHigh = FeverMuseumSurfaceContainerHigh,
        surfaceContainerHighest = FeverMuseumSurfaceContainerHighest,
        outline = FeverMuseumOutline,
        outlineVariant = FeverMuseumOutlineVariant,
        error = FeverMuseumScarlet,
        onError = FeverMuseumOnGold,
    )

// Haussmann limestone architecture, Plaque-de-Rue enamel slate-navy bars, Left Bank café awning
// bordeaux-rouge primary actions, Seine bouquiniste green, and brushed champagne brass trim.
private val ParisColors =
    lightColorScheme(
        primary = ParisRouge,
        onPrimary = ParisIvoryLowest,
        primaryContainer = ParisRoseBlush,
        onPrimaryContainer = ParisOnRoseBlush,
        inversePrimary = ParisEnamelTop,
        secondary = ParisNavy,
        onSecondary = ParisOnNavy,
        secondaryContainer = ParisNavyContainer,
        onSecondaryContainer = ParisOnNavyContainer,
        tertiary = ParisBrassDeep,
        onTertiary = ParisIvoryLowest,
        background = ParisLimestone,
        onBackground = ParisInk,
        surface = ParisSurface,
        onSurface = ParisInk,
        surfaceVariant = ParisStone,
        onSurfaceVariant = ParisInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = ParisInverseSurface,
        inverseOnSurface = ParisInverseOnSurface,
        surfaceBright = ParisIvoryLowest,
        surfaceDim = ParisStoneDeep,
        surfaceContainerLowest = ParisIvoryLowest,
        surfaceContainerLow = ParisStoneLow,
        surfaceContainer = ParisIvory,
        surfaceContainerHigh = ParisStone,
        surfaceContainerHighest = ParisStoneDeep,
        outline = ParisOutline,
        outlineVariant = ParisOutlineVariant,
        error = ParisDanger,
        onError = ParisIvoryLowest,
    )

// Abyssal indigo and wisteria inspired by artem-kaseka/halftone-nature-theme (MIT).
private val HalftoneJellyfishDarkColors =
    darkColorScheme(
        primary = HalftoneJellyfishDarkPrimary,
        onPrimary = HalftoneJellyfishDarkOnPrimary,
        primaryContainer = HalftoneJellyfishDarkPrimaryContainer,
        onPrimaryContainer = HalftoneJellyfishDarkOnPrimaryContainer,
        inversePrimary = HalftoneJellyfishDarkActionStart,
        secondary = HalftoneJellyfishDarkSecondary,
        onSecondary = HalftoneJellyfishDarkOnSecondary,
        secondaryContainer = HalftoneJellyfishDarkSecondaryContainer,
        onSecondaryContainer = HalftoneJellyfishDarkOnSecondaryContainer,
        tertiary = HalftoneJellyfishDarkTertiary,
        onTertiary = HalftoneJellyfishDarkOnTertiary,
        background = HalftoneJellyfishDarkBg,
        onBackground = HalftoneJellyfishDarkInk,
        surface = HalftoneJellyfishDarkSurface,
        onSurface = HalftoneJellyfishDarkInk,
        surfaceVariant = HalftoneJellyfishDarkSurfaceContainerHigh,
        onSurfaceVariant = HalftoneJellyfishDarkInkMuted,
        inverseSurface = HalftoneJellyfishDarkInverseSurface,
        inverseOnSurface = HalftoneJellyfishDarkInverseOnSurface,
        surfaceBright = HalftoneJellyfishDarkSurfaceContainerHighest,
        surfaceDim = HalftoneJellyfishDarkBg,
        surfaceContainerLowest = HalftoneJellyfishDarkSurfaceLowest,
        surfaceContainerLow = HalftoneJellyfishDarkSurfaceLow,
        surfaceContainer = HalftoneJellyfishDarkSurfaceContainer,
        surfaceContainerHigh = HalftoneJellyfishDarkSurfaceContainerHigh,
        surfaceContainerHighest = HalftoneJellyfishDarkSurfaceContainerHighest,
        outline = HalftoneJellyfishDarkOutline,
        outlineVariant = HalftoneJellyfishDarkOutlineVariant,
        error = HalftoneJellyfishDarkDanger,
        onError = HalftoneJellyfishDarkOnDanger,
    )

// Porcelain white and deep violet inspired by artem-kaseka/halftone-nature-theme (MIT).
private val HalftoneJellyfishLightColors =
    lightColorScheme(
        primary = HalftoneJellyfishLightPrimary,
        onPrimary = HalftoneJellyfishLightOnPrimary,
        primaryContainer = HalftoneJellyfishLightPrimaryContainer,
        onPrimaryContainer = HalftoneJellyfishLightOnPrimaryContainer,
        inversePrimary = HalftoneJellyfishLightSecondary,
        secondary = HalftoneJellyfishLightSecondary,
        onSecondary = HalftoneJellyfishLightOnSecondary,
        secondaryContainer = HalftoneJellyfishLightSecondaryContainer,
        onSecondaryContainer = HalftoneJellyfishLightOnSecondaryContainer,
        tertiary = HalftoneJellyfishLightTertiary,
        onTertiary = HalftoneJellyfishLightOnTertiary,
        background = HalftoneJellyfishLightBg,
        onBackground = HalftoneJellyfishLightInk,
        surface = HalftoneJellyfishLightSurface,
        onSurface = HalftoneJellyfishLightInk,
        surfaceVariant = HalftoneJellyfishLightSurfaceContainerHigh,
        onSurfaceVariant = HalftoneJellyfishLightInkMuted,
        surfaceTint = Color.Transparent,
        inverseSurface = HalftoneJellyfishLightInverseSurface,
        inverseOnSurface = HalftoneJellyfishLightInverseOnSurface,
        surfaceBright = HalftoneJellyfishLightSurfaceLowest,
        surfaceDim = HalftoneJellyfishLightSurfaceContainerHighest,
        surfaceContainerLowest = HalftoneJellyfishLightSurfaceLowest,
        surfaceContainerLow = HalftoneJellyfishLightSurfaceLow,
        surfaceContainer = HalftoneJellyfishLightSurfaceContainer,
        surfaceContainerHigh = HalftoneJellyfishLightSurfaceContainerHigh,
        surfaceContainerHighest = HalftoneJellyfishLightSurfaceContainerHighest,
        outline = HalftoneJellyfishLightOutline,
        outlineVariant = HalftoneJellyfishLightOutlineVariant,
        error = HalftoneJellyfishLightDanger,
        onError = HalftoneJellyfishLightOnPrimary,
    )

private val MidnightSemantic =
    SemanticColors(
        info = AgentsTermBlue,
        success = AgentsTermEmerald,
        warning = AgentsTermAmber,
        onWarning = Color.Black,
        danger = AgentsTermRed,
        accent = AgentsTermPurple,
        idle = AgentsTermIdleSlate,
    )

private val DaylightSemantic =
    SemanticColors(
        info = LightInfo,
        success = LightSuccess,
        warning = LightWarning,
        onWarning = Color.White,
        danger = LightError,
        accent = LightAccent,
        idle = LightIdle,
    )

private val RetroSemantic =
    SemanticColors(
        info = RetroBlue,
        success = RetroGreen,
        warning = RetroOrange,
        onWarning = Color.White,
        danger = RetroRed,
        accent = RetroPurple,
        idle = RetroIdle,
    )

private val Hacking90sSemantic =
    SemanticColors(
        info = Hacking90sTeal,
        success = Hacking90sGreen,
        warning = Hacking90sAmber,
        onWarning = Color.Black,
        danger = Hacking90sRed,
        accent = Hacking90sLime,
        idle = Hacking90sPhosphorDim,
    )

// Finished is the blue of a comic's caption boxes rather than green.
private val ComicSemantic =
    SemanticColors(
        info = ComicGreen,
        success = ComicBlue,
        warning = ComicAmberInk,
        onWarning = ComicPaperLight,
        danger = ComicRed,
        accent = ComicPurple,
        idle = ComicInkFaint,
    )

// As in the comic theme, finished is blue: the check mark on a closed work order.
private val SteampunkSemantic =
    SemanticColors(
        info = SteamGreen,
        success = SteamBlue,
        warning = SteamAmberInk,
        onWarning = SteamParchmentLight,
        danger = SteamRed,
        accent = SteamPurple,
        idle = SteamInkFaint,
    )

private val CyberpunkSemantic =
    SemanticColors(
        info = CyberpunkCyan,
        success = CyberpunkMint,
        warning = CyberpunkYellow,
        onWarning = CyberpunkOnYellow,
        danger = CyberpunkCrimson,
        accent = CyberpunkMagenta,
        idle = CyberpunkInkFaint,
    )

private val ChristmasSemantic =
    SemanticColors(
        info = ChristmasIceBlue,
        success = ChristmasPineGreen,
        warning = ChristmasGold,
        onWarning = ChristmasOnGold,
        danger = ChristmasBerryRed,
        accent = ChristmasPlum,
        idle = ChristmasSnowFaint,
    )

private val GardenTeaSemantic =
    SemanticColors(
        info = GardenTeaDelphinium,
        success = GardenTeaBotanicalGreen,
        warning = GardenTeaEarlGreyAmber,
        onWarning = GardenTeaOnGold,
        danger = GardenTeaRosehipRed,
        accent = GardenTeaLavenderPlum,
        idle = GardenTeaInkFaint,
    )

private val VacationSemantic =
    SemanticColors(
        info = VacationInfo,
        success = VacationSuccess,
        warning = VacationWarning,
        onWarning = VacationAlabasterLowest,
        danger = VacationDanger,
        accent = VacationAccent,
        idle = VacationInkFaint,
    )

private val VacationTitleBarSemantic =
    SemanticColors(
        info = VacationBarInfo,
        success = VacationBarSuccess,
        warning = VacationBarWarning,
        onWarning = VacationInk,
        danger = VacationBarDanger,
        accent = VacationBarAccent,
        idle = VacationOnEmeraldMuted,
    )

private val FeverMuseumSemantic =
    SemanticColors(
        info = FeverMuseumUltramarine,
        success = FeverMuseumVerdigris,
        warning = FeverMuseumOchre,
        onWarning = FeverMuseumOnGold,
        danger = FeverMuseumScarlet,
        accent = FeverMuseumMulberry,
        idle = FeverMuseumParchmentFaint,
    )

private val FeverMuseumTitleBarSemantic =
    SemanticColors(
        info = FeverMuseumBarInfo,
        success = FeverMuseumBarSuccess,
        warning = FeverMuseumBarWarning,
        onWarning = FeverMuseumOnGold,
        danger = FeverMuseumBarDanger,
        accent = FeverMuseumBarAccent,
        idle = FeverMuseumOnOxbloodMuted,
    )

private val ParisSemantic =
    SemanticColors(
        info = ParisInfo,
        success = ParisSuccess,
        warning = ParisWarning,
        onWarning = ParisIvoryLowest,
        danger = ParisDanger,
        accent = ParisAccent,
        idle = ParisInkFaint,
    )

private val ParisTitleBarSemantic =
    SemanticColors(
        info = ParisBarInfo,
        success = ParisBarSuccess,
        warning = ParisBarWarning,
        onWarning = ParisInk,
        danger = ParisBarDanger,
        accent = ParisBarAccent,
        idle = ParisOnNavyMuted,
    )

private val HalftoneJellyfishDarkSemantic =
    SemanticColors(
        info = HalftoneJellyfishDarkInfo,
        success = HalftoneJellyfishDarkSuccess,
        warning = HalftoneJellyfishDarkWarning,
        onWarning = HalftoneJellyfishDarkOnWarning,
        danger = HalftoneJellyfishDarkDanger,
        accent = HalftoneJellyfishDarkAccent,
        idle = HalftoneJellyfishDarkInkFaint,
    )

private val HalftoneJellyfishLightSemantic =
    SemanticColors(
        info = HalftoneJellyfishLightInfo,
        success = HalftoneJellyfishLightSuccess,
        warning = HalftoneJellyfishLightWarning,
        onWarning = HalftoneJellyfishLightOnWarning,
        danger = HalftoneJellyfishLightDanger,
        accent = HalftoneJellyfishLightAccent,
        idle = HalftoneJellyfishLightInkFaint,
    )

private val GardenTeaTitleBarSemantic =
    SemanticColors(
        info = GardenTeaBarInfo,
        success = GardenTeaBarSuccess,
        warning = GardenTeaBarWarning,
        onWarning = GardenTeaInk,
        danger = GardenTeaBarDanger,
        accent = GardenTeaBarAccent,
        idle = GardenTeaOnBarMuted,
    )

private val RetroTitleBarSemantic =
    SemanticColors(
        info = RetroTitleInfo,
        success = RetroTitleSuccess,
        warning = RetroTitleWarning,
        onWarning = Color.Black,
        danger = RetroTitleDanger,
        accent = RetroTitleAccent,
        idle = RetroTitleIdle,
    )

// Chamfered 45° HUD corners across cards, sheets, dialogs, and controls.
private val CyberpunkShapes =
    Shapes(
        extraSmall = CutCornerShape(4.dp),
        small = CutCornerShape(6.dp),
        medium = CutCornerShape(8.dp),
        large = CutCornerShape(10.dp),
        extraLarge = CutCornerShape(12.dp),
    )

private val RoundedShapes =
    Shapes(
        small = RoundedCornerShape(10.dp),
        medium = RoundedCornerShape(14.dp),
        large = RoundedCornerShape(20.dp),
        extraLarge = RoundedCornerShape(26.dp),
    )

internal val RetroMaxCorner = 4.dp

// Retro windows are square with barely rounded controls; only the window's top corners are rounder.
private val RetroShapes =
    Shapes(
        extraSmall = RoundedCornerShape(2.dp),
        small = RoundedCornerShape(3.dp),
        medium = RoundedCornerShape(RetroMaxCorner),
        large = RoundedCornerShape(RetroMaxCorner),
        extraLarge = RoundedCornerShape(8.dp),
    )

// Panels are cut close to square, like the windows of a terminal UI, with just the edge taken off.
private val Hacking90sMaxCorner = 6.dp

private val Hacking90sShapes =
    Shapes(
        extraSmall = RoundedCornerShape(3.dp),
        small = RoundedCornerShape(4.dp),
        medium = RoundedCornerShape(Hacking90sMaxCorner),
        large = RoundedCornerShape(Hacking90sMaxCorner),
        extraLarge = RoundedCornerShape(Hacking90sMaxCorner),
    )

// Panels have soft, friendly corners, but are never a pill.
private val ComicMaxCorner = 12.dp

private val ComicShapes =
    Shapes(
        extraSmall = RoundedCornerShape(5.dp),
        small = RoundedCornerShape(8.dp),
        medium = RoundedCornerShape(ComicMaxCorner),
        large = RoundedCornerShape(ComicMaxCorner),
        extraLarge = RoundedCornerShape(ComicMaxCorner),
    )

private val HalftoneMaxCorner = 12.dp

// Slightly squared modern corners matching the square-tile halftone grid.
private val HalftoneShapes =
    Shapes(
        extraSmall = RoundedCornerShape(4.dp),
        small = RoundedCornerShape(6.dp),
        medium = RoundedCornerShape(8.dp),
        large = RoundedCornerShape(10.dp),
        extraLarge = RoundedCornerShape(HalftoneMaxCorner),
    )

/** Chrome for themes without a distinct title bar: bars are plain surfaces of the color scheme. */
private fun flatChrome(
    scheme: ColorScheme,
    semantic: SemanticColors,
    isDark: Boolean,
    titleBarDivider: Color? = null,
) =
    ChromeStyle(
        titleBar =
            BarStyle(
                background = SolidColor(scheme.surface),
                content = scheme.onSurface,
                mutedContent = scheme.onSurfaceVariant,
                semantic = semantic,
                bottomDivider = titleBarDivider,
            ),
        panelHeader =
            BarStyle(
                background = SolidColor(scheme.surfaceContainer),
                content = scheme.onSurface,
                mutedContent = scheme.onSurfaceVariant,
                semantic = semantic,
            ),
        panels = PanelStyle.Material,
        selectedRow = null,
        primaryAction = PrimaryActionStyle.Solid(fill = scheme.primary, content = scheme.onPrimary),
        maxCorner = Dp.Infinity,
        lightStatusBarIcons = isDark,
    )

private val RetroBar =
    BarStyle(
        background = Brush.verticalGradient(RetroTitleBarFallbackColors),
        bands = RetroTitleBarBands,
        content = Color.White,
        mutedContent = RetroOnTitleBarMuted,
        semantic = RetroTitleBarSemantic,
        titleShadow =
            Shadow(color = RetroTitleTextShadow, offset = Offset(2f, 2f), blurRadius = 1f),
    )

private val MidnightFlatChrome =
    flatChrome(
        MidnightColors,
        MidnightSemantic,
        isDark = true,
        titleBarDivider = DarkOutlineVariant,
    )

internal val MidnightTheme =
    AppThemeSpec(
        id = AppThemeId.MIDNIGHT,
        isDark = true,
        colorScheme = MidnightColors,
        colors = MidnightSemantic,
        chrome =
            MidnightFlatChrome.copy(
                panelHeader =
                    MidnightFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(DarkSurfaceContainerHigh, DarkSurfaceContainer),
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush = MidnightActionBrush,
                        content = Color.White,
                        fill = MidnightActionStart,
                        border = MidnightActionBorder.copy(alpha = 0.35f),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = RoundedShapes,
        terminalPalette = TerminalThemePalette.Midnight,
    )

private val DaylightFlatChrome =
    flatChrome(
        DaylightColors,
        DaylightSemantic,
        isDark = false,
        titleBarDivider = LightOutlineVariant,
    )

internal val DaylightTheme =
    AppThemeSpec(
        id = AppThemeId.DAYLIGHT,
        isDark = false,
        colorScheme = DaylightColors,
        colors = DaylightSemantic,
        chrome =
            DaylightFlatChrome.copy(
                panelHeader =
                    DaylightFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(DaylightHeaderTop, DaylightHeaderBottom),
                            ),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = RoundedShapes,
        terminalPalette = TerminalThemePalette.Daylight,
    )

// The drawer's header card, like a panel of the Explorer task pane.
private val RetroTaskHeader =
    BarStyle(
        background = Brush.verticalGradient(RetroTaskHeaderColors),
        bands = RetroTaskHeaderBands,
        content = RetroNavy,
        mutedContent = RetroTaskHeaderMuted,
        semantic =
            RetroSemantic.copy(
                info = RetroTaskInfo,
                success = RetroTaskSuccess,
                warning = RetroTaskWarning,
                danger = RetroTaskDanger,
                idle = RetroTaskIdle,
            ),
    )

internal val RetroDesktopTheme =
    AppThemeSpec(
        id = AppThemeId.RETRO_DESKTOP,
        isDark = false,
        colorScheme = RetroColors,
        colors = RetroSemantic,
        chrome =
            ChromeStyle(
                titleBar = RetroBar,
                panels = PanelStyle.Retro,
                // The retro look's blue selection bar, deeper and flatter than its title bars.
                selectedRow =
                    BarStyle(
                        background = SolidColor(RetroSelection),
                        bands = RetroSelectedRowBands,
                        content = Color.White,
                        mutedContent = RetroOnTitleBarMuted,
                        semantic = RetroTitleBarSemantic,
                    ),
                panelHeader = RetroTaskHeader,
                // The green of the Start button.
                primaryAction =
                    PrimaryActionStyle.Solid(fill = RetroStartGreen, content = Color.White),
                maxCorner = RetroMaxCorner,
                lightStatusBarIcons = true,
            ),
        // A plain sans-serif suits an old desktop, and every phone has the platform one.
        typography = appTypography(display = FontFamily.SansSerif, body = FontFamily.SansSerif),
        shapes = RetroShapes,
        fonts = FontStyle.SYSTEM,
        terminalPalette = TerminalThemePalette.Retro,
    )

private val Hacking90sFlatChrome =
    flatChrome(
        Hacking90sColors,
        Hacking90sSemantic,
        isDark = true,
        titleBarDivider = Hacking90sOutlineVariant,
    )

internal val Hacking90sTheme =
    AppThemeSpec(
        id = AppThemeId.HACKING_90S,
        isDark = true,
        colorScheme = Hacking90sColors,
        colors = Hacking90sSemantic,
        chrome =
            Hacking90sFlatChrome.copy(
                // Titles are the bright green, with a phosphor bloom.
                titleBar =
                    Hacking90sFlatChrome.titleBar.copy(
                        content = Hacking90sGreen,
                        titleShadow =
                            Shadow(
                                color = Hacking90sGreen.copy(alpha = 0.7f),
                                offset = Offset.Zero,
                                blurRadius = 14f,
                            ),
                    ),
                panelHeader = Hacking90sFlatChrome.panelHeader.copy(content = Hacking90sPhosphor),
                primaryAction =
                    PrimaryActionStyle.Glowing(
                        fill = Hacking90sActionFace,
                        content = Hacking90sGreen,
                        glow = Hacking90sGreen,
                    ),
                backdrop = Backdrop.CodeRain(Hacking90sGreen),
                maxCorner = Hacking90sMaxCorner,
            ),
        // An old green-screen terminal is monospaced, so everything is set in the terminal's own
        // font.
        typography = appTypography(display = MonoTextFontFamily, body = MonoTextFontFamily),
        shapes = Hacking90sShapes,
        fonts = FontStyle.MONO,
        terminalPalette = TerminalThemePalette.Hacking90s,
    )

internal val ComicInks =
    PanelInks(
        frame = PanelFrame.INK,
        ink = ComicInk,
        inkMuted = ComicInkMuted,
        outline = ComicInk,
        page = ComicPaper,
        panel = ComicPaperLight,
        panelDeep = ComicPaperDeep,
        action = ComicMustard,
        actionDeep = ComicMustardDeep,
        accent = ComicTealDeep,
        accentMid = ComicTeal,
        accentPale = ComicTealPale,
        finished = ComicBlue,
        danger = ComicRed,
        pop = ComicOrange,
        cardShade = ComicMustardDeep.copy(alpha = 0.42f),
        selectedCardShade = ComicTealDeep.copy(alpha = 0.3f),
        closedShade = ComicTeal.copy(alpha = 0.8f),
        settingsShade = ComicPurple.copy(alpha = 0.3f),
    )

// Ink on a light paper panel.
private val ComicPanelBar =
    BarStyle(
        background = SolidColor(ComicPaperLight),
        content = ComicInk,
        mutedContent = ComicInkMuted,
        semantic = ComicSemantic,
    )

internal val ComicTheme =
    AppThemeSpec(
        id = AppThemeId.COMIC,
        isDark = false,
        colorScheme = ComicColors,
        colors = ComicSemantic,
        chrome =
            ChromeStyle(
                // A teal sky with clouds in it, over an inked paper panel that holds the title.
                titleBar =
                    ComicPanelBar.copy(
                        background = Brush.verticalGradient(listOf(ComicSky, ComicPaper)),
                        sky =
                            SkyTrim(
                                sky = ComicTealDeep.copy(alpha = 0.3f),
                                cloud = ComicCloud,
                                ink = ComicInk,
                                panel = ComicPaperLight,
                            ),
                    ),
                panels = PanelStyle.Inked(ComicInks),
                // The selected tab is a panel washed in teal.
                selectedRow =
                    ComicPanelBar.copy(
                        background = SolidColor(ComicTealPale),
                        mutedContent = ComicInk.copy(alpha = 0.78f),
                    ),
                // On the VM's card a live connection is green, not the blue of a finished task.
                panelHeader =
                    ComicPanelBar.copy(semantic = ComicSemantic.copy(success = ComicGreen)),
                primaryAction = PrimaryActionStyle.Solid(fill = ComicMustard, content = ComicInk),
                maxCorner = ComicMaxCorner,
                lightStatusBarIcons = false,
                backdrop =
                    Backdrop.Paper(
                        PaperTexture(
                            sky = ComicTeal.copy(alpha = 0.55f),
                            warm = ComicMustard.copy(alpha = 0.5f),
                            stain = ComicPaperDeep.copy(alpha = 0.5f),
                        ),
                    ),
            ),
        typography = appTypography(display = ComicFontFamily, body = ComicFontFamily),
        shapes = ComicShapes,
        fonts = FontStyle.COMIC,
        terminalPalette = TerminalThemePalette.Comic,
    )

private val SteampunkInks =
    PanelInks(
        frame = PanelFrame.BRASS,
        ink = SteamInk,
        inkMuted = SteamInkMuted,
        outline = SteamBrassDeep,
        page = SteamParchment,
        panel = SteamParchmentLight,
        panelDeep = SteamParchmentDeep,
        action = SteamAmber,
        actionDeep = SteamAmberDeep,
        accent = SteamVerdigrisDeep,
        accentMid = SteamVerdigris,
        accentPale = SteamVerdigrisPale,
        finished = SteamBlue,
        danger = SteamRed,
        pop = SteamOrange,
        cardShade = SteamBrass.copy(alpha = 0.34f),
        selectedCardShade = SteamVerdigrisDeep.copy(alpha = 0.3f),
        closedShade = SteamVerdigris.copy(alpha = 0.55f),
        settingsShade = SteamPurple.copy(alpha = 0.26f),
    )

// Walnut ink on a parchment panel.
private val SteampunkPanelBar =
    BarStyle(
        background = SolidColor(SteamParchmentLight),
        content = SteamInk,
        mutedContent = SteamInkMuted,
        semantic = SteampunkSemantic,
    )

internal val SteampunkTheme =
    AppThemeSpec(
        id = AppThemeId.STEAMPUNK,
        isDark = false,
        colorScheme = SteampunkColors,
        colors = SteampunkSemantic,
        chrome =
            ChromeStyle(
                // An evening sky with an airship in it, over a brass-framed plate that holds the
                // title.
                titleBar =
                    SteampunkPanelBar.copy(
                        background = Brush.verticalGradient(listOf(SteamSkyDeep, SteamSky)),
                        sky =
                            SkyTrim(
                                sky = SteamSkyDeep,
                                cloud = SteamCloud,
                                ink = SteamInk,
                                panel = SteamParchmentLight,
                                frame = PanelFrame.BRASS,
                            ),
                    ),
                panels = PanelStyle.Inked(SteampunkInks),
                // The selected tab is a panel washed in verdigris.
                selectedRow =
                    SteampunkPanelBar.copy(
                        background = SolidColor(SteamVerdigrisPale),
                        mutedContent = SteamInk.copy(alpha = 0.78f),
                    ),
                // On the VM's card a live connection is green, not the blue of a finished task.
                panelHeader =
                    SteampunkPanelBar.copy(
                        semantic = SteampunkSemantic.copy(success = SteamGreen),
                    ),
                primaryAction = PrimaryActionStyle.Solid(fill = SteamAmber, content = SteamInk),
                maxCorner = ComicMaxCorner,
                lightStatusBarIcons = false,
                backdrop =
                    Backdrop.Gearwork(
                        GearworkTexture(
                            sky = SteamSky.copy(alpha = 0.5f),
                            metal = SteamBrass.copy(alpha = 0.3f),
                            stain = SteamParchmentDeep.copy(alpha = 0.55f),
                        ),
                    ),
            ),
        // The comic theme's hand lettering suits a workshop's labels too.
        typography = appTypography(display = ComicFontFamily, body = ComicFontFamily),
        shapes = ComicShapes,
        fonts = FontStyle.COMIC,
        terminalPalette = TerminalThemePalette.Steampunk,
    )

private val CyberpunkFlatChrome = flatChrome(CyberpunkColors, CyberpunkSemantic, isDark = true)

internal val CyberpunkTheme =
    AppThemeSpec(
        id = AppThemeId.CYBERPUNK,
        isDark = true,
        colorScheme = CyberpunkColors,
        colors = CyberpunkSemantic,
        chrome =
            CyberpunkFlatChrome.copy(
                titleBar =
                    CyberpunkFlatChrome.titleBar.copy(
                        background =
                            Brush.verticalGradient(listOf(CyberpunkBarTop, CyberpunkBarBottom)),
                        titleShadow =
                            Shadow(
                                color = CyberpunkNeonCyan.copy(alpha = 0.25f),
                                offset = Offset.Zero,
                                blurRadius = 8f,
                            ),
                        cyber =
                            CyberTrim(
                                primaryNeon = CyberpunkNeonCyan,
                                secondaryNeon = CyberpunkNeonMagenta,
                                tickAccent = CyberpunkYellow,
                            ),
                    ),
                panelHeader =
                    CyberpunkFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(CyberpunkHeaderTop, CyberpunkHeaderBottom),
                            ),
                        cyber =
                            CyberTrim(
                                primaryNeon = CyberpunkNeonCyan,
                                secondaryNeon = CyberpunkNeonMagenta,
                                tickAccent = CyberpunkYellow,
                                subtle = true,
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(CyberpunkActionStart, CyberpunkActionEnd),
                            ),
                        content = Color.White,
                        fill = CyberpunkActionStart,
                        border = CyberpunkActionEdge,
                    ),
                maxCorner = CyberpunkMaxCut,
                backdrop =
                    Backdrop.CyberCircuit(
                        CyberCircuitTexture(
                            trace = CyberpunkTrace,
                            primaryGlow = CyberpunkNeonCyan,
                            secondaryGlow = CyberpunkNeonMagenta,
                            tick = CyberpunkCyan,
                        ),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = CyberpunkShapes,
        terminalPalette = TerminalThemePalette.Cyberpunk,
    )

private val ChristmasFlatChrome = flatChrome(ChristmasColors, ChristmasSemantic, isDark = true)

private val ChristmasGarlandBulbs =
    listOf(ChristmasBulbGold, ChristmasBulbRed, ChristmasBulbGreen, ChristmasBulbIce)

internal val ChristmasTheme =
    AppThemeSpec(
        id = AppThemeId.CHRISTMAS,
        isDark = true,
        colorScheme = ChristmasColors,
        colors = ChristmasSemantic,
        chrome =
            ChristmasFlatChrome.copy(
                titleBar =
                    ChristmasFlatChrome.titleBar.copy(
                        background =
                            Brush.verticalGradient(listOf(ChristmasBarTop, ChristmasBarBottom)),
                        titleShadow =
                            Shadow(
                                color = ChristmasGold.copy(alpha = 0.28f),
                                offset = Offset.Zero,
                                blurRadius = 8f,
                            ),
                        garland =
                            GarlandTrim(
                                bulbs = ChristmasGarlandBulbs,
                                accentEdge = ChristmasGold.copy(alpha = 0.28f),
                            ),
                    ),
                panelHeader =
                    ChristmasFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(ChristmasHeaderTop, ChristmasHeaderBottom),
                            ),
                        garland =
                            GarlandTrim(
                                bulbs = ChristmasGarlandBulbs,
                                accentEdge = Color.Transparent,
                                subtle = true,
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(ChristmasRibbonRed, ChristmasRibbonDeep),
                            ),
                        content = Color.White,
                        fill = ChristmasRibbonRed,
                        border = ChristmasGold.copy(alpha = 0.55f),
                    ),
                backdrop =
                    Backdrop.Snowfall(
                        SnowfallTexture(
                            snow = ChristmasSnow,
                            warmGlow = ChristmasGlowGold,
                            coolGlow = ChristmasGlowPine,
                        ),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = RoundedShapes,
        terminalPalette = TerminalThemePalette.Christmas,
    )

private val GardenTeaFlatChrome = flatChrome(GardenTeaColors, GardenTeaSemantic, isDark = false)

internal val GardenTeaTheme =
    AppThemeSpec(
        id = AppThemeId.GARDEN_TEA,
        isDark = false,
        colorScheme = GardenTeaColors,
        colors = GardenTeaSemantic,
        chrome =
            GardenTeaFlatChrome.copy(
                titleBar =
                    BarStyle(
                        background =
                            Brush.verticalGradient(listOf(GardenTeaBarTop, GardenTeaBarBottom)),
                        content = GardenTeaOnBar,
                        mutedContent = GardenTeaOnBarMuted,
                        semantic = GardenTeaTitleBarSemantic,
                        botanical =
                            BotanicalTrim(
                                vine = GardenTeaGiltLight,
                                leaf = GardenTeaVineLeaf,
                                blossom = GardenTeaRosebud,
                                blossomLight = GardenTeaRosebudCream,
                                accentEdge = GardenTeaGilt,
                            ),
                    ),
                panelHeader =
                    BarStyle(
                        background =
                            Brush.verticalGradient(
                                listOf(GardenTeaPorcelain, GardenTeaPorcelainLow),
                            ),
                        content = GardenTeaInk,
                        mutedContent = GardenTeaInkMuted,
                        semantic = GardenTeaSemantic,
                        botanical =
                            BotanicalTrim(
                                vine = GardenTeaGilt,
                                leaf = GardenTeaFrameSage,
                                blossom = GardenTeaRosebud,
                                blossomLight = GardenTeaRosebudCream,
                                accentEdge = Color.Transparent,
                                headerWash = GardenTeaHeaderWash,
                                subtle = true,
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(GardenTeaActionStart, GardenTeaActionEnd),
                            ),
                        content = GardenTeaOnRosewood,
                        fill = GardenTeaActionStart,
                        border = GardenTeaGiltEdge,
                    ),
                lightStatusBarIcons = true,
                backdrop =
                    Backdrop.Botanical(
                        BotanicalTexture(
                            leaf = GardenTeaWatermarkLeaf,
                            blossom = GardenTeaWatermarkRose,
                            sunlight = GardenTeaSunlight,
                            sageMist = GardenTeaSageMist,
                        ),
                    ),
            ),
        typography = GardenTeaTypography,
        shapes = RoundedShapes,
        fonts = FontStyle.SERIF,
        terminalPalette = TerminalThemePalette.GardenTea,
    )

private val VacationFlatChrome = flatChrome(VacationColors, VacationSemantic, isDark = false)

internal val VacationTheme =
    AppThemeSpec(
        id = AppThemeId.VACATION,
        isDark = false,
        colorScheme = VacationColors,
        colors = VacationSemantic,
        chrome =
            VacationFlatChrome.copy(
                titleBar =
                    BarStyle(
                        background =
                            Brush.verticalGradient(
                                listOf(VacationEmeraldBarTop, VacationEmeraldBarBottom),
                            ),
                        content = VacationOnEmerald,
                        mutedContent = VacationOnEmeraldMuted,
                        semantic = VacationTitleBarSemantic,
                        vacation =
                            VacationTrim(
                                gold = VacationGold,
                                goldLight = VacationGoldLight,
                                lotus = VacationLotusIvory,
                                lotusShade = VacationLotusShade,
                            ),
                    ),
                panelHeader =
                    BarStyle(
                        background =
                            Brush.verticalGradient(listOf(VacationAlabaster, VacationSandLow)),
                        content = VacationInk,
                        mutedContent = VacationInkMuted,
                        semantic = VacationSemantic,
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(VacationTerracotta, VacationTerracottaDeep),
                            ),
                        content = VacationAlabasterLowest,
                        fill = VacationTerracotta,
                        border = VacationGold,
                    ),
                lightStatusBarIcons = true,
                backdrop =
                    Backdrop.Vacation(
                        VacationTexture(
                            leaf = VacationWallpaperLeaf,
                            lotusOutline = VacationWallpaperLotus,
                            plasterGlow = VacationPlasterGlow,
                            plasterShadow = VacationPlasterShadow,
                        ),
                    ),
            ),
        typography = GardenTeaTypography,
        shapes = RoundedShapes,
        fonts = FontStyle.SERIF,
        terminalPalette = TerminalThemePalette.Vacation,
    )

private val FeverMuseumFlatChrome =
    flatChrome(FeverMuseumColors, FeverMuseumSemantic, isDark = true)

internal val FeverMuseumTheme =
    AppThemeSpec(
        id = AppThemeId.FEVER_MUSEUM,
        isDark = true,
        colorScheme = FeverMuseumColors,
        colors = FeverMuseumSemantic,
        chrome =
            FeverMuseumFlatChrome.copy(
                titleBar =
                    BarStyle(
                        background =
                            Brush.verticalGradient(
                                listOf(FeverMuseumOxbloodTop, FeverMuseumOxbloodBottom),
                            ),
                        content = FeverMuseumOnOxblood,
                        mutedContent = FeverMuseumOnOxbloodMuted,
                        semantic = FeverMuseumTitleBarSemantic,
                        feverMuseum =
                            FeverMuseumTrim(
                                gold = FeverMuseumGold,
                                goldLight = FeverMuseumGoldLight,
                                goldDeep = FeverMuseumGoldDeep,
                                iris = FeverMuseumVerdigris,
                            ),
                    ),
                panelHeader =
                    BarStyle(
                        background =
                            Brush.verticalGradient(
                                listOf(FeverMuseumOxbloodTop, FeverMuseumOxbloodBottom),
                            ),
                        content = FeverMuseumOnOxblood,
                        mutedContent = FeverMuseumOnOxbloodMuted,
                        semantic = FeverMuseumTitleBarSemantic,
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.verticalGradient(
                                listOf(FeverMuseumCrimson, FeverMuseumCrimsonDeep),
                            ),
                        content = FeverMuseumOnCrimson,
                        fill = FeverMuseumCrimson,
                        border = FeverMuseumGold,
                    ),
                lightStatusBarIcons = true,
                backdrop =
                    Backdrop.FeverMuseum(
                        FeverMuseumTexture(
                            filigree = FeverMuseumFiligree,
                            craquelure = FeverMuseumCraquelure,
                            candleGlow = FeverMuseumCandleGlow,
                        ),
                    ),
            ),
        typography = GardenTeaTypography,
        shapes = RoundedShapes,
        fonts = FontStyle.SERIF,
        terminalPalette = TerminalThemePalette.FeverMuseum,
    )

private val ParisFlatChrome = flatChrome(ParisColors, ParisSemantic, isDark = false)

internal val ParisTheme =
    AppThemeSpec(
        id = AppThemeId.PARIS,
        isDark = false,
        colorScheme = ParisColors,
        colors = ParisSemantic,
        chrome =
            ParisFlatChrome.copy(
                titleBar =
                    BarStyle(
                        background =
                            Brush.verticalGradient(listOf(ParisEnamelTop, ParisEnamelBottom)),
                        content = ParisOnNavy,
                        mutedContent = ParisOnNavyMuted,
                        semantic = ParisTitleBarSemantic,
                        paris =
                            ParisTrim(
                                brass = ParisBrass,
                                brassLight = ParisBrassLight,
                                brassDeep = ParisBrassDeep,
                                slateLine = ParisZincSlate,
                            ),
                    ),
                panelHeader =
                    BarStyle(
                        background = Brush.verticalGradient(listOf(ParisIvory, ParisStoneLow)),
                        content = ParisInk,
                        mutedContent = ParisInkMuted,
                        semantic = ParisSemantic,
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush = Brush.horizontalGradient(listOf(ParisRouge, ParisRougeDeep)),
                        content = ParisIvoryLowest,
                        fill = ParisRouge,
                        border = ParisBrass,
                    ),
                lightStatusBarIcons = true,
                backdrop =
                    Backdrop.Paris(
                        ParisTexture(
                            filigree = ParisFiligreeLine,
                            stoneGlow = ParisLimestoneGlow,
                            stoneShadow = ParisLimestoneShadow,
                        ),
                    ),
            ),
        typography = GardenTeaTypography,
        shapes = RoundedShapes,
        fonts = FontStyle.SERIF,
        terminalPalette = TerminalThemePalette.Paris,
    )

private val HalftoneJellyfishDarkFlatChrome =
    flatChrome(HalftoneJellyfishDarkColors, HalftoneJellyfishDarkSemantic, isDark = true)

private const val HALFTONE_DARK_NUMERAL_FLIP = 62
private const val HALFTONE_LIGHT_NUMERAL_FLIP = 45

internal val HalftoneJellyfishDarkTheme =
    AppThemeSpec(
        id = AppThemeId.HALFTONE_JELLYFISH_DARK,
        isDark = true,
        colorScheme = HalftoneJellyfishDarkColors,
        colors = HalftoneJellyfishDarkSemantic,
        chrome =
            HalftoneJellyfishDarkFlatChrome.copy(
                titleBar =
                    HalftoneJellyfishDarkFlatChrome.titleBar.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(HalftoneJellyfishDarkBarTop, HalftoneJellyfishDarkBarBottom),
                            ),
                        halftone =
                            HalftoneTrim(
                                accent = HalftoneJellyfishDarkPrimary,
                                secondary = HalftoneJellyfishDarkSecondary,
                                divider = HalftoneJellyfishDarkBorderStrong,
                            ),
                    ),
                panelHeader =
                    HalftoneJellyfishDarkFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(
                                    HalftoneJellyfishDarkHeaderTop,
                                    HalftoneJellyfishDarkHeaderBottom,
                                ),
                            ),
                        halftone =
                            HalftoneTrim(
                                accent = HalftoneJellyfishDarkPrimary,
                                secondary = HalftoneJellyfishDarkSecondary,
                                divider = HalftoneJellyfishDarkBorder,
                                subtle = true,
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(
                                    HalftoneJellyfishDarkActionStart,
                                    HalftoneJellyfishDarkActionEnd,
                                ),
                            ),
                        content = Color.White,
                        fill = HalftoneJellyfishDarkActionStart,
                        border = HalftoneJellyfishDarkActionBorder.copy(alpha = 0.7f),
                    ),
                maxCorner = HalftoneMaxCorner,
                lightStatusBarIcons = true,
                backdrop =
                    Backdrop.HalftoneJellyfish(
                        HalftoneJellyfishTexture(
                            isDark = true,
                            tileRamp = HalftoneJellyfishDarkTileRamp,
                            numeralOnDarkTile = HalftoneJellyfishDarkNumeralOnDark,
                            numeralOnLightTile = HalftoneJellyfishDarkNumeralOnLight,
                            numeralFlipAt = HALFTONE_DARK_NUMERAL_FLIP,
                            glow = HalftoneJellyfishDarkGlow,
                            border = HalftoneJellyfishDarkBorder,
                            borderStrong = HalftoneJellyfishDarkBorderStrong,
                            elevatedSurface = HalftoneJellyfishDarkSurfaceContainer,
                            selectedChipBg = HalftoneJellyfishDarkSelectedChipBg,
                            selectedChipContent = HalftoneJellyfishDarkSelectedChipContent,
                            heroBackground = HalftoneJellyfishDarkSurfaceLow,
                            heroBadgeBg = HalftoneJellyfishDarkHeroBadgeBg,
                            heroBadgeText = HalftoneJellyfishDarkHeroBadgeText,
                            heroTitle = HalftoneJellyfishDarkInk,
                            heroSubtitle = HalftoneJellyfishDarkHeroSubtitle,
                        ),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = HalftoneShapes,
        terminalPalette = TerminalThemePalette.HalftoneJellyfishDark,
    )

private val HalftoneJellyfishLightFlatChrome =
    flatChrome(HalftoneJellyfishLightColors, HalftoneJellyfishLightSemantic, isDark = false)

internal val HalftoneJellyfishLightTheme =
    AppThemeSpec(
        id = AppThemeId.HALFTONE_JELLYFISH_LIGHT,
        isDark = false,
        colorScheme = HalftoneJellyfishLightColors,
        colors = HalftoneJellyfishLightSemantic,
        chrome =
            HalftoneJellyfishLightFlatChrome.copy(
                titleBar =
                    HalftoneJellyfishLightFlatChrome.titleBar.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(
                                    HalftoneJellyfishLightBarTop,
                                    HalftoneJellyfishLightBarBottom,
                                ),
                            ),
                        content = HalftoneJellyfishLightPrimary,
                        mutedContent = HalftoneJellyfishLightInkMuted,
                        halftone =
                            HalftoneTrim(
                                accent = HalftoneJellyfishLightSecondary,
                                secondary = HalftoneJellyfishLightPrimary,
                                divider = HalftoneJellyfishLightBorderStrong,
                            ),
                    ),
                panelHeader =
                    HalftoneJellyfishLightFlatChrome.panelHeader.copy(
                        background =
                            Brush.verticalGradient(
                                listOf(
                                    HalftoneJellyfishLightHeaderTop,
                                    HalftoneJellyfishLightHeaderBottom,
                                ),
                            ),
                        content = HalftoneJellyfishLightInk,
                        mutedContent = HalftoneJellyfishLightInkMuted,
                        halftone =
                            HalftoneTrim(
                                accent = HalftoneJellyfishLightSecondary,
                                secondary = HalftoneJellyfishLightPrimary,
                                divider = HalftoneJellyfishLightBorder,
                                subtle = true,
                            ),
                    ),
                primaryAction =
                    PrimaryActionStyle.Brushed(
                        brush =
                            Brush.horizontalGradient(
                                listOf(
                                    HalftoneJellyfishLightActionStart,
                                    HalftoneJellyfishLightActionEnd,
                                ),
                            ),
                        content = Color.White,
                        fill = HalftoneJellyfishLightActionStart,
                        border = HalftoneJellyfishLightActionBorder.copy(alpha = 0.55f),
                    ),
                maxCorner = HalftoneMaxCorner,
                lightStatusBarIcons = false,
                backdrop =
                    Backdrop.HalftoneJellyfish(
                        HalftoneJellyfishTexture(
                            isDark = false,
                            tileRamp = HalftoneJellyfishLightTileRamp,
                            numeralOnDarkTile = HalftoneJellyfishLightNumeralOnDark,
                            numeralOnLightTile = HalftoneJellyfishLightNumeralOnLight,
                            numeralFlipAt = HALFTONE_LIGHT_NUMERAL_FLIP,
                            glow = HalftoneJellyfishLightGlow,
                            border = HalftoneJellyfishLightBorder,
                            borderStrong = HalftoneJellyfishLightBorderStrong,
                            elevatedSurface = HalftoneJellyfishLightSurfaceLowest,
                            selectedChipBg = HalftoneJellyfishLightSelectedChipBg,
                            selectedChipContent = HalftoneJellyfishLightSelectedChipContent,
                            heroBackground = HalftoneJellyfishLightSurfaceLowest,
                            heroBadgeBg = HalftoneJellyfishLightHeroBadgeBg,
                            heroBadgeText = HalftoneJellyfishLightHeroBadgeText,
                            heroTitle = HalftoneJellyfishLightInk,
                            heroSubtitle = HalftoneJellyfishLightInkMuted,
                        ),
                    ),
            ),
        typography = AgentsTermTypography,
        shapes = HalftoneShapes,
        terminalPalette = TerminalThemePalette.HalftoneJellyfishLight,
    )

/** The spec for [id]. [systemInDarkTheme] only matters for [AppThemeId.SYSTEM]. */
internal fun appThemeSpec(id: AppThemeId, systemInDarkTheme: Boolean): AppThemeSpec =
    when (id) {
        AppThemeId.RETRO_DESKTOP -> RetroDesktopTheme
        AppThemeId.MIDNIGHT -> MidnightTheme
        AppThemeId.DAYLIGHT -> DaylightTheme
        AppThemeId.HACKING_90S -> Hacking90sTheme
        AppThemeId.COMIC -> ComicTheme
        AppThemeId.STEAMPUNK -> SteampunkTheme
        AppThemeId.CYBERPUNK -> CyberpunkTheme
        AppThemeId.CHRISTMAS -> ChristmasTheme
        AppThemeId.GARDEN_TEA -> GardenTeaTheme
        AppThemeId.VACATION -> VacationTheme
        AppThemeId.FEVER_MUSEUM -> FeverMuseumTheme
        AppThemeId.PARIS -> ParisTheme
        AppThemeId.HALFTONE_JELLYFISH_DARK -> HalftoneJellyfishDarkTheme
        AppThemeId.HALFTONE_JELLYFISH_LIGHT -> HalftoneJellyfishLightTheme
        AppThemeId.SYSTEM -> if (systemInDarkTheme) MidnightTheme else DaylightTheme
    }
