package com.appevol.agentsterm.ui.theme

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
import com.appevol.agentsterm.data.AppThemeId
import com.appevol.agentsterm.terminal.TerminalThemePalette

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

/** A filled band (title bar, panel header): its background and the colors that read on it. */
@Immutable
data class BarStyle(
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
)

/**
 * A [sky] with [cloud]s outlined in [ink], over a [panel] that holds a bar's contents. The panel is
 * framed the way [frame] says: a comic sky is shaded with halftone dots, a brass one has an airship
 * and a gear in it.
 */
@Immutable
data class SkyTrim(
    val sky: Color,
    val cloud: Color,
    val ink: Color,
    val panel: Color,
    val frame: PanelFrame = PanelFrame.INK,
)

/** What surrounds a hand-drawn panel. */
enum class PanelFrame {
    /** A bold ink outline over a hard drop shadow. */
    INK,

    /** A bevelled brass frame with a rivet in each corner, over a soft shadow. */
    BRASS,
}

/**
 * The colors of a theme whose panels and controls are drawn by hand instead of by Material: the
 * comic and steampunk themes. Screens that lay themselves out for such a theme take every color
 * from here, so one layout serves them all.
 */
@Immutable
data class PanelInks(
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
@Immutable data class GearworkTexture(val sky: Color, val metal: Color, val stain: Color)

/**
 * One soft light of a [GlowTexture]: [color] at [alpha] in its middle, fading to nothing at
 * [radius]. [x], [y] and [radius] are in screen widths, with [y] measured from the top.
 */
@Immutable
data class GlowOrb(
    val color: Color,
    val alpha: Float,
    val x: Float,
    val y: Float,
    val radius: Float,
)

/** A night sky: soft lights that show through a theme's see-through panels. See Glass.kt. */
@Immutable data class GlowTexture(val orbs: List<GlowOrb>)

/**
 * Comic paper: halftone dots that crowd toward the corners, in [sky] at the top of the page and in
 * [warm] at the bottom, over faint [stain]s.
 */
@Immutable data class PaperTexture(val sky: Color, val warm: Color, val stain: Color)

/** How a theme draws its buttons, check boxes and other controls. See Controls.kt. */
enum class ControlStyle {
    /** Material 3 components, as they come. */
    MATERIAL,

    /**
     * Retro desktop: bevelled push buttons, check boxes instead of switches, tabs with orange caps.
     */
    RETRO,

    /** Comic: flat inks in bold black outlines with a hard drop shadow. */
    COMIC,

    /** Steampunk: the comic controls, cast in brass. Parchment faces in riveted brass frames. */
    STEAMPUNK,
}

/** The parts of a theme's look that go beyond colors and type. */
@Immutable
data class ChromeStyle(
    /** Top app bars. Drawn behind the status bar too. */
    val titleBar: BarStyle,
    val controls: ControlStyle,
    /** The highlight behind the selected row of a list, or null to leave that to each list. */
    val selectedRow: BarStyle?,
    /** The header card of the tab drawer and sidebar. */
    val panelHeader: BarStyle,
    /** The main call to action, "New tab". */
    val primaryAction: Color,
    val onPrimaryAction: Color,
    /** Corner radii are capped at this, so one value squares off the whole app. */
    val maxCorner: Dp,
    /** Whether the status bar icons should be light, to read on [titleBar]. */
    val lightStatusBarIcons: Boolean,
    /** When set, the main call to action has a border of this color that glows. */
    val primaryActionGlow: Color? = null,
    /**
     * When set, screens have faint columns of falling code in this color behind them. See
     * Backdrop.kt.
     */
    val codeRain: Color? = null,
    /** When set, screens are printed on this paper. See Comic.kt. */
    val paper: PaperTexture? = null,
    /** When set, screens are a workshop wall with gears in its corners. See Steampunk.kt. */
    val gearwork: GearworkTexture? = null,
    /** Set by themes with hand-drawn panels ([ControlStyle.COMIC], [ControlStyle.STEAMPUNK]). */
    val inks: PanelInks? = null,
    /**
     * When set, screens are lit by these lights, and bars leave them showing. The theme's container
     * colors may then be see-through. See Glass.kt.
     */
    val glow: GlowTexture? = null,
    /** When set, the buttons a screen expects you to press are filled with this. */
    val primaryActionBrush: Brush? = null,
)

/** The fonts a theme sets its text in. Chat Markdown follows this too. */
enum class FontStyle {
    /** The app's own display and body fonts. */
    BRAND,

    /** The platform sans-serif. */
    SYSTEM,

    /** Monospaced throughout. */
    MONO,

    /** Hand lettering, like a comic. */
    COMIC,
}

/** Everything that defines one theme. Add a theme by building one of these in Themes.kt. */
@Immutable
data class AppThemeSpec(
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

/** The current theme's extras, alongside `MaterialTheme` for the standard color scheme and type. */
object AppTheme {
    val spec: AppThemeSpec
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current

    val colors: SemanticColors
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.colors

    val chrome: ChromeStyle
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.chrome

    /**
     * The inks of the current theme's hand-drawn panels. Only read it where [isInkedControls] is
     * true: other themes get the comic inks.
     */
    val inks: PanelInks
        @Composable @ReadOnlyComposable get() = LocalAppThemeSpec.current.chrome.inks ?: ComicInks
}

/** A rounded shape whose radius the theme may cap. Use this instead of `RoundedCornerShape`. */
@Composable
@ReadOnlyComposable
fun themedCorner(radius: Dp): Shape =
    RoundedCornerShape(radius.coerceAtMost(AppTheme.chrome.maxCorner))

@Composable
@ReadOnlyComposable
fun themedCorner(topStart: Dp, topEnd: Dp, bottomEnd: Dp, bottomStart: Dp): Shape {
    val max = AppTheme.chrome.maxCorner
    return RoundedCornerShape(
        topStart = topStart.coerceAtMost(max),
        topEnd = topEnd.coerceAtMost(max),
        bottomEnd = bottomEnd.coerceAtMost(max),
        bottomStart = bottomStart.coerceAtMost(max),
    )
}
