package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import com.appevol.agentsterm.terminal.model.TerminalThemePalette

/** Status and accent colors that Material's color scheme has no slot for. */
@Immutable
data class SemanticColors(
    /** In progress, informational. */
    val info: Color,
    /** Finished, connected, copied. */
    val success: Color,
    /** Blocked, needs attention. */
    val warning: Color,
    /** Text and icons on a [warning]-filled control. */
    val onWarning: Color,
    /** Errors and destructive actions. */
    val danger: Color,
    /** Secondary accent, used for the model's thinking. */
    val accent: Color,
    /** Idle, disconnected. */
    val idle: Color,
)

/** Foreground colors that read on a filled bar (title bar or panel header). */
@Immutable
data class BarContentColors(
    val content: Color,
    val mutedContent: Color,
    val semantic: SemanticColors,
)

/** A filled band (title bar, panel header): its background and the colors that read on it. */
@Immutable
internal data class BarStyle(
    val background: Brush,
    val content: Color,
    val mutedContent: Color,
    val semantic: SemanticColors,
    /** Drawn instead of [background] where the bar is painted full size. See [BandedGradient]. */
    val bands: BandedGradient? = null,
    /** A drop shadow under the bar's title, for themes whose title bars have one. */
    val titleShadow: Shadow? = null,
    /**
     * When set, the bar is a comic sky with clouds in it, and its contents sit on an inked panel.
     * See Comic.kt.
     */
    val sky: SkyTrim? = null,
    /**
     * When set, the bar is trimmed with an evergreen garland of holly and fairy lights. See
     * Christmas.kt.
     */
    val garland: GarlandTrim? = null,
    /**
     * When set, the bar is trimmed with a gilded botanical vine and rosebuds (or corner flourishes
     * when [BotanicalTrim.subtle]). See GardenTea.kt.
     */
    val botanical: BotanicalTrim? = null,
    /**
     * When set, the bar is trimmed with a slim gilded lotus-scroll frieze over subtle lime-plaster
     * emerald mottling. See Vacation.kt.
     */
    val vacation: VacationTrim? = null,
    /**
     * When set, the bar is trimmed with an antique-gold baroque scrollwork frieze and a miniature
     * staring Renaissance eye over Venetian oxblood velvet. See FeverMuseum.kt.
     */
    val feverMuseum: FeverMuseumTrim? = null,
    /**
     * When set, the bar is framed like a Parisian enamel street sign (Plaque de Rue) with brushed
     * champagne-brass inner rules and wrought-iron corner scrollwork. See Paris.kt.
     */
    val paris: ParisTrim? = null,
    /**
     * When set, the bar is trimmed with a stepped neon cyan-to-magenta HUD divider line and micro
     * ticks (or a subtle glowing panel-header accent when [CyberTrim.subtle]). See Cyberpunk.kt.
     */
    val cyber: CyberTrim? = null,
    /**
     * When set, the bar is trimmed with square halftone pixel accents along its bottom rule (or a
     * subtle panel-header accent when [HalftoneTrim.subtle]). See HalftoneJellyfish.kt.
     */
    val halftone: HalftoneTrim? = null,
    /** When set, draws a crisp 1dp bottom rule along the bar edge. */
    val bottomDivider: Color? = null,
)

/**
 * Square halftone pixel trim along the bottom edge of a title bar, or a subtle header rule when
 * [subtle] is true. See HalftoneJellyfish.kt.
 */
@Immutable
internal data class HalftoneTrim(
    val accent: Color,
    val secondary: Color,
    val divider: Color,
    val subtle: Boolean = false,
)

/**
 * Stepped cyberpunk HUD neon bar trim along the bottom edge of a title bar, or a subtle cyber
 * divider wash inside a panel header when [subtle] is true. See Cyberpunk.kt.
 */
@Immutable
internal data class CyberTrim(
    val primaryNeon: Color,
    val secondaryNeon: Color,
    val tickAccent: Color,
    val subtle: Boolean = false,
)

/**
 * Gilded botanical vine with sage leaves and tiny rosebuds along the bottom edge of a title bar, or
 * a gentle sage header wash with corner flourishes when [subtle] is true. See GardenTea.kt.
 */
@Immutable
internal data class BotanicalTrim(
    val vine: Color,
    val leaf: Color,
    val blossom: Color,
    val blossomLight: Color,
    val accentEdge: Color,
    val headerWash: Color? = null,
    val subtle: Boolean = false,
)

/**
 * Slim gilded frieze of curling gold scrollwork and white lotus blossoms along a peacock-emerald
 * bar edge. See Vacation.kt.
 */
@Immutable
internal data class VacationTrim(
    val gold: Color,
    val goldLight: Color,
    val lotus: Color,
    val lotusShade: Color,
)

/**
 * Ornate tarnished-gold baroque scrollwork frieze with a staring Renaissance eye along an oxblood
 * velvet bar edge. See FeverMuseum.kt.
 */
@Immutable
internal data class FeverMuseumTrim(
    val gold: Color,
    val goldLight: Color,
    val goldDeep: Color,
    val iris: Color,
)

/**
 * Parisian Plaque-de-Rue enamel street-sign trim: brushed champagne-brass inner frame rules and
 * wrought-iron corner scrollwork along a deep enamel navy bar. See Paris.kt.
 */
@Immutable
internal data class ParisTrim(
    val brass: Color,
    val brassLight: Color,
    val brassDeep: Color,
    val slateLine: Color,
)

/**
 * An evergreen garland with holly and fairy lights in the colors of [bulbs], hung along a bar's
 * bottom edge over a thin [accentEdge] line, or along the top when [subtle]. See Christmas.kt.
 */
@Immutable
internal data class GarlandTrim(
    val bulbs: List<Color>,
    val accentEdge: Color,
    val subtle: Boolean = false,
)

/**
 * A [sky] with [cloud]s outlined in [ink], over a [panel] that holds a bar's contents. The panel is
 * framed the way [frame] says: a comic sky is shaded with halftone dots, a brass one has an airship
 * and a gear in it.
 */
@Immutable
internal data class SkyTrim(
    val sky: Color,
    val cloud: Color,
    val ink: Color,
    val panel: Color,
    val frame: PanelFrame = PanelFrame.INK,
)

/** What surrounds a hand-drawn panel. */
internal enum class PanelFrame {
    /** A bold ink outline over a hard drop shadow. */
    INK,

    /** A bevelled brass frame with a rivet in each corner, over a soft shadow. */
    BRASS,
}

/**
 * The colors of a theme whose panels and controls are drawn by hand instead of by Material: the
 * comic and steampunk themes. Theme primitives that lay themselves out for such a theme take every
 * color from here, so one layout serves them all.
 */
@Immutable
internal data class PanelInks(
    val frame: PanelFrame,
    /** Lettering, and the outlines of an inked panel. */
    val ink: Color,
    val inkMuted: Color,
    /** A thin line around a control too small for a whole frame. */
    val outline: Color,
    /** The page that panels sit on. */
    val page: Color,
    /** The face of a panel, and a darker one for chips on it. */
    val panel: Color,
    val panelDeep: Color,
    /** The fill of the button a screen expects you to press, and its shade. */
    val action: Color,
    val actionDeep: Color,
    /** What is selected or in progress: a deep tone for lettering, a mid one and a pale wash. */
    val accent: Color,
    val accentMid: Color,
    val accentPale: Color,
    /** The caption box of a finished task. */
    val finished: Color,
    val danger: Color,
    /** The strokes that burst out of something that has just popped onto the page. */
    val pop: Color,
    /** Shading on the edges of a tab's card, the selected one, and the drawer's bottom rows. */
    val cardShade: Color,
    val selectedCardShade: Color,
    val closedShade: Color,
    val settingsShade: Color,
)

/**
 * A workshop wall: parchment under faint [stain]s, with a wash of [sky] at the top and [metal]
 * gears turning in the bottom corners.
 */
@Immutable internal data class GearworkTexture(val sky: Color, val metal: Color, val stain: Color)

/**
 * A Neo-Tokyo obsidian backdrop: faint PCB circuit traces, HUD crosshairs, and subtle cyan/magenta
 * edge atmosphere along screen margins. See Cyberpunk.kt.
 */
@Immutable
internal data class CyberCircuitTexture(
    val trace: Color,
    val primaryGlow: Color,
    val secondaryGlow: Color,
    val tick: Color,
)

/**
 * A winter night backdrop: quiet snow crystals over subtle [warmGlow] and [coolGlow] lights. See
 * Christmas.kt.
 */
@Immutable
internal data class SnowfallTexture(
    val snow: Color,
    val warmGlow: Color,
    val coolGlow: Color,
)

/**
 * A sunlit English garden linen backdrop: whisper-soft botanical [leaf] line art, blush [blossom]
 * petals, warm [sunlight] glow, and soft [sageMist] washes. See GardenTea.kt.
 */
@Immutable
internal data class BotanicalTexture(
    val leaf: Color,
    val blossom: Color,
    val sunlight: Color,
    val sageMist: Color,
)

/**
 * Sun-baked ivory Venetian plaster backdrop with whisper-soft palm fronds and white lotus
 * silhouettes along outer margins. See Vacation.kt.
 */
@Immutable
internal data class VacationTexture(
    val leaf: Color,
    val lotusOutline: Color,
    val plasterGlow: Color,
    val plasterShadow: Color,
)

/**
 * Moody chiaroscuro dark museum gallery backdrop with faint baroque margin filigree, aged varnish
 * craquelure, and warm candlelight glow. See FeverMuseum.kt.
 */
@Immutable
internal data class FeverMuseumTexture(
    val filigree: Color,
    val craquelure: Color,
    val candleGlow: Color,
)

/**
 * Haussmann limestone backdrop with whisper-soft wrought-iron balcony scrollwork along outer page
 * margins and gentle morning stone washes. See Paris.kt.
 */
@Immutable
internal data class ParisTexture(
    val filigree: Color,
    val stoneGlow: Color,
    val stoneShadow: Color,
)

/**
 * Halftone jellyfish visual tokens shared across edge margin strips, the connect hero illustration,
 * and chrome framing. Both [tileRamp] lists run from low intensity (index 0) to high intensity.
 * [numeralFlipAt] is a 0..100 intensity threshold selecting between [numeralOnDarkTile] and
 * [numeralOnLightTile] so rotated tile numerals stay legible. See HalftoneJellyfish.kt.
 */
@Immutable
internal data class HalftoneJellyfishTexture(
    val isDark: Boolean,
    val tileRamp: List<Color>,
    val numeralOnDarkTile: Color,
    val numeralOnLightTile: Color,
    val numeralFlipAt: Int,
    val glow: Color,
    val border: Color,
    val borderStrong: Color,
    val elevatedSurface: Color,
    val selectedChipBg: Color,
    val selectedChipContent: Color,
    val heroBackground: Color,
    val heroBadgeBg: Color,
    val heroBadgeText: Color,
    val heroTitle: Color,
    val heroSubtitle: Color,
)

/**
 * Comic paper: halftone dots that crowd toward the corners, in [sky] at the top of the page and in
 * [warm] at the bottom, over faint [stain]s.
 */
@Immutable internal data class PaperTexture(val sky: Color, val warm: Color, val stain: Color)

/**
 * What a theme's screens are painted on, over its background color. Exactly one of these, so a new
 * kind of backdrop does not compile until `Modifier.screenBackdrop`,
 * [ChromeStyle.panesShowBackdrop], and [ThemedHeroCard] handle it. See Backdrop.kt.
 */
@Immutable
internal sealed interface Backdrop {
    /** The background color and nothing else. */
    data object Plain : Backdrop

    /** Faint columns of falling code in [color]. */
    data class CodeRain(val color: Color) : Backdrop

    /** An aged comic page. See Comic.kt. */
    data class Paper(val texture: PaperTexture) : Backdrop

    /** A workshop wall with gears in its corners. See Steampunk.kt. */
    data class Gearwork(val texture: GearworkTexture) : Backdrop

    /**
     * Faint margin PCB circuit traces and a Neo-Tokyo neon skyline connect hero. See Cyberpunk.kt.
     */
    data class CyberCircuit(val texture: CyberCircuitTexture) : Backdrop

    /** Quiet winter snowfall on screens and a festive night scene on the connect hero. */
    data class Snowfall(val texture: SnowfallTexture) : Backdrop

    /** Sunlit botanical linen watermarks on screens and an afternoon tea garden connect hero. */
    data class Botanical(val texture: BotanicalTexture) : Backdrop

    /** Sun-baked ivory plaster with vintage palm/lotus margins and arched resort connect hero. */
    data class Vacation(val texture: VacationTexture) : Backdrop

    /** Chiaroscuro museum gallery walls with baroque filigree and surreal Renaissance paintings. */
    data class FeverMuseum(val texture: FeverMuseumTexture) : Backdrop

    /** Haussmann limestone pages with wrought-iron scrollwork and an Eiffel Tower balcony hero. */
    data class Paris(val texture: ParisTexture) : Backdrop

    /** Drifting halftone numeral strips and a glowing jellyfish hero. See HalftoneJellyfish.kt. */
    data class HalftoneJellyfish(val texture: HalftoneJellyfishTexture) : Backdrop
}

/**
 * How a theme draws its panels, buttons, check boxes and other controls. The themed primitives in
 * `ui/theme` each handle every one of these, so a new one does not compile until they all draw it.
 */
@Immutable
internal sealed interface PanelStyle {
    /** Material 3 components, as they come. */
    data object Material : PanelStyle

    /**
     * Retro desktop: bevelled push buttons, check boxes instead of switches, tabs with orange caps.
     */
    data object Retro : PanelStyle

    /**
     * Drawn by hand in the colors of [inks], and framed the way [PanelInks.frame] says: flat inks
     * in bold black outlines with a hard drop shadow ([PanelFrame.INK], the comic theme), or
     * parchment faces in riveted brass frames ([PanelFrame.BRASS], the steampunk one).
     */
    data class Inked(val inks: PanelInks) : PanelStyle
}

/**
 * The app's main call to action, "New tab", and in themes that fill it specially, the buttons a
 * screen expects you to press. Every style has a flat [fill] and the [content] color that reads on
 * it. See `PrimaryActionButton` in Controls.kt.
 */
@Immutable
internal sealed interface PrimaryActionStyle {
    /**
     * The button's flat color. A style that fills the button with something else still has one, for
     * where only a flat color will do: a disabled button, a swatch in the theme picker.
     */
    val fill: Color

    /** Text and icons on the button. */
    val content: Color

    /** The one color that stands for this button in a small preview of the theme. */
    val swatch: Color
        get() =
            when (this) {
                is Solid -> fill
                is Glowing -> glow
                is Brushed -> fill
            }

    /** Filled with [fill]. */
    data class Solid(override val fill: Color, override val content: Color) : PrimaryActionStyle

    /** Filled with [fill], inside a border of [glow] that glows. */
    data class Glowing(
        override val fill: Color,
        override val content: Color,
        val glow: Color,
    ) : PrimaryActionStyle

    /**
     * Filled with [brush], and so is every button a screen expects you to press. A disabled one
     * falls back to [fill]. When [border] is set, a crisp hairline trim outlines the button.
     */
    data class Brushed(
        val brush: Brush,
        override val content: Color,
        override val fill: Color,
        val border: Color? = null,
    ) : PrimaryActionStyle
}

/**
 * The parts of a theme's look that go beyond colors and type. Where themes differ in kind rather
 * than in color, the choice is a sealed type ([backdrop], [panels], [primaryAction]) with exactly
 * one value, not a set of optional fields.
 */
@Immutable
internal data class ChromeStyle(
    /** Top app bars. Drawn behind the status bar too. */
    val titleBar: BarStyle,
    val panels: PanelStyle,
    /** The highlight behind the selected row of a list, or null to leave that to each list. */
    val selectedRow: BarStyle?,
    /** The header card of the tab drawer and sidebar. */
    val panelHeader: BarStyle,
    val primaryAction: PrimaryActionStyle,
    /** Corner radii are capped at this, so one value squares off the whole app. */
    val maxCorner: Dp,
    /** Whether the status bar icons should be light, to read on [titleBar]. */
    val lightStatusBarIcons: Boolean,
    val backdrop: Backdrop = Backdrop.Plain,
) {
    /**
     * Whether the theme's panes let [backdrop] show through them and through its inline bars.
     * Whatever floats over content is made opaque via `Color.solid()`.
     */
    val panesShowBackdrop: Boolean
        get() =
            when (backdrop) {
                Backdrop.Plain,
                is Backdrop.CodeRain,
                is Backdrop.Paper,
                is Backdrop.Gearwork -> false
                is Backdrop.CyberCircuit,
                is Backdrop.Snowfall,
                is Backdrop.Botanical,
                is Backdrop.Vacation,
                is Backdrop.FeverMuseum,
                is Backdrop.Paris,
                is Backdrop.HalftoneJellyfish -> true
            }
}

/** The fonts a theme sets its text in. Chat Markdown follows this too. */
internal enum class FontStyle {
    /** The app's own display and body fonts. */
    BRAND,

    /** The platform sans-serif. */
    SYSTEM,

    /** Monospaced throughout. */
    MONO,

    /** Hand lettering, like a comic. */
    COMIC,

    /** Classic serif titles and headings paired with readable sans-serif body text. */
    SERIF,
}

/**
 * Everything that defines one theme. Add a theme by building one of these in Themes.kt and adding
 * it to `appThemeSpec`.
 *
 * A theme that only differs in colors, type and shapes needs nothing else. One that looks different
 * in kind picks its [ChromeStyle.backdrop], [ChromeStyle.panels] and [ChromeStyle.primaryAction]
 * from the existing variants of [Backdrop], [PanelStyle] and [PrimaryActionStyle]. If none fits,
 * add a variant to the sealed type: the compiler then lists every place in `ui/theme` that has to
 * draw it. Do not add a nullable field to [ChromeStyle] for one theme's sake.
 */
@Immutable
internal data class AppThemeSpec(
    val id: AppThemeId,
    val isDark: Boolean,
    val colorScheme: ColorScheme,
    val colors: SemanticColors,
    val chrome: ChromeStyle,
    val typography: Typography,
    val shapes: Shapes,
    val fonts: FontStyle = FontStyle.BRAND,
    /** The terminal colors that go with this theme, or null for the stock dark or light ones. */
    val terminalPalette: TerminalThemePalette? = null,
)

internal val LocalAppThemeSpec = staticCompositionLocalOf { MidnightTheme }

/**
 * The current theme's semantic tokens and extras, alongside `MaterialTheme` for the standard color
 * scheme and type.
 */
object AppTheme {
    internal val spec: AppThemeSpec
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current

    val colors: SemanticColors
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.colors

    internal val chrome: ChromeStyle
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.chrome

    /** Foreground and semantic colors that read on the current theme's title bar. */
    val titleBar: BarContentColors
        @Composable
        @ReadOnlyComposable
        get() = LocalAppThemeSpec.current.chrome.titleBar.toContentColors()

    /** Whether status bar icons should be light to stay readable over the title bar. */
    val lightStatusBarIcons: Boolean
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.chrome.lightStatusBarIcons

    /** Whether the active theme is a dark palette (used for navigation bar icon contrast). */
    val isDark: Boolean
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.isDark

    /** Terminal ANSI palette paired with this theme, or null for the stock dark/light palette. */
    val terminalPalette: TerminalThemePalette?
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.terminalPalette

    /** Markdown body and heading font pairing (with real bold weights) for the current theme. */
    val markdownFonts: MarkdownFontTokens
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.fonts.toMarkdownFonts()

    /**
     * Semantic container colors for floating overlays, sidebars, and backdrop-aware inline bars.
     */
    val surfaces: SurfaceTokens
        @Composable @ReadOnlyComposable get() = currentSurfaceTokens()

    /** Semantic styling tokens for the chat composer, voice bar, and attachment button. */
    val composer: ComposerChrome
        @Composable @ReadOnlyComposable get() = currentComposerChrome()

    /** Semantic styling tokens for the chat feed's message bubble and inline cards. */
    val chat: ChatChrome
        @Composable @ReadOnlyComposable get() = currentChatChrome()

    /** Semantic styling tokens for the horizontal quick-tab strip. */
    val tabStrip: QuickTabStripChrome
        @Composable @ReadOnlyComposable get() = currentQuickTabStripChrome()

    /** Semantic styling tokens for non-row badges and icons inside the tab drawer. */
    val drawer: DrawerChrome
        @Composable @ReadOnlyComposable get() = currentDrawerChrome()
}

internal fun BarStyle.toContentColors(): BarContentColors =
    BarContentColors(content = content, mutedContent = mutedContent, semantic = semantic)

/** A corner radius capped by the current theme. Use this for custom rounded canvas/clip chrome. */
@Composable
@ReadOnlyComposable
fun themedCornerRadius(radius: Dp): Dp = radius.coerceAtMost(AppTheme.chrome.maxCorner)

/**
 * A themed corner shape whose radius the theme may cap. Chamfered 45° corners for Cyberpunk,
 * rounded corners for other themes. Use this instead of `RoundedCornerShape`.
 */
@Composable
@ReadOnlyComposable
fun themedCorner(radius: Dp): Shape {
    val capped = themedCornerRadius(radius)
    return if (AppTheme.chrome.backdrop is Backdrop.CyberCircuit) {
        CutCornerShape(capped.coerceAtMost(CyberpunkMaxCut))
    } else {
        RoundedCornerShape(capped)
    }
}

@Composable
@ReadOnlyComposable
fun themedCorner(topStart: Dp, topEnd: Dp, bottomEnd: Dp, bottomStart: Dp): Shape {
    val max = AppTheme.chrome.maxCorner
    return if (AppTheme.chrome.backdrop is Backdrop.CyberCircuit) {
        val cutMax = max.coerceAtMost(CyberpunkMaxCut)
        CutCornerShape(
            topStart = topStart.coerceAtMost(cutMax),
            topEnd = topEnd.coerceAtMost(cutMax),
            bottomEnd = bottomEnd.coerceAtMost(cutMax),
            bottomStart = bottomStart.coerceAtMost(cutMax),
        )
    } else {
        RoundedCornerShape(
            topStart = topStart.coerceAtMost(max),
            topEnd = topEnd.coerceAtMost(max),
            bottomEnd = bottomEnd.coerceAtMost(max),
            bottomStart = bottomStart.coerceAtMost(max),
        )
    }
}
