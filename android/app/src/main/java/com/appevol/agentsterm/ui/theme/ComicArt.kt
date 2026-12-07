package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontStyle as TextFontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * The pictures of the hand-drawn themes: the banner with the app's name on it, the robot, and the
 * sky it flies in. They are drawn in code, as flat inks inside outlines, so they stay sharp at any
 * size. The comic theme has a burst banner and a caped white robot; the steampunk theme has a brass
 * ribbon and the same robot in goggles and a scarf.
 */

/** The outline of the banner, as points across a unit square: a ribbon with torn, jagged ends. */
private val BannerOutline =
    listOf(
        0.045f to 0.30f,
        0.000f to 0.04f,
        0.110f to 0.17f,
        0.500f to 0.07f,
        0.875f to 0.00f,
        0.925f to 0.15f,
        1.000f to 0.03f,
        0.960f to 0.38f,
        1.000f to 0.56f,
        0.945f to 0.67f,
        0.985f to 0.98f,
        0.870f to 0.83f,
        0.500f to 0.93f,
        0.125f to 1.00f,
        0.085f to 0.84f,
        0.000f to 0.96f,
        0.040f to 0.63f,
        0.000f to 0.46f,
    )

/** A ribbon with a notch cut into each end. */
private val RibbonOutline =
    listOf(
        0.00f to 0.08f,
        1.00f to 0.08f,
        0.94f to 0.50f,
        1.00f to 0.92f,
        0.00f to 0.92f,
        0.06f to 0.50f,
    )

private val RibbonBrush = Brush.verticalGradient(listOf(SteamBrassLight, SteamAmber, SteamBrass))

private const val BANNER_TILT = -5f

/**
 * [text] lettered on the theme's banner, tilted as if slapped onto the page: a mustard burst in the
 * comic theme, a brass ribbon in the steampunk one. It is decoration: screen readers skip it.
 */
@Composable
internal fun HeroBanner(text: String, inks: PanelInks, modifier: Modifier = Modifier) {
    val brass = inks.frame == PanelFrame.BRASS
    val points = if (brass) RibbonOutline else BannerOutline
    val fill = if (brass) RibbonBrush else SolidColor(inks.action)
    Box(
        modifier =
            modifier
                .graphicsLayer { rotationZ = BANNER_TILT }
                .drawBehind {
                    val outline = Path()
                    points.forEachIndexed { index, (x, y) ->
                        if (index == 0) outline.moveTo(x * size.width, y * size.height)
                        else outline.lineTo(x * size.width, y * size.height)
                    }
                    outline.close()
                    val shadow = ComicShadowOffset.toPx()
                    translate(shadow, shadow) { drawPath(outline, inks.ink) }
                    drawPath(outline, fill)
                    drawPath(
                        outline,
                        inks.ink,
                        style = Stroke(ComicInkWidth.toPx(), join = StrokeJoin.Miter),
                    )
                    if (brass) {
                        // The ribbon is pinned up with a rivet at each end.
                        val inset = size.width * 0.1f
                        for (x in listOf(inset, size.width - inset)) {
                            drawRivet(Offset(x, size.height / 2), 2.dp.toPx())
                        }
                    }
                }
                .padding(horizontal = 18.dp, vertical = 7.dp)
                .clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            fontStyle = TextFontStyle.Italic,
            letterSpacing = 0.5.sp,
            color = inks.ink,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to
 * [ThemedHeroCard].
 */
@Composable
fun HeroBanner(text: String, modifier: Modifier = Modifier) {
    HeroBanner(text = text, inks = AppTheme.inks, modifier = modifier)
}

// The robot is drawn on a sheet this many units wide and tall, then scaled to fit.
private const val ROBOT_WIDTH = 124f
private const val ROBOT_HEIGHT = 130f
private const val ROBOT_INK_WIDTH = 2.1f

/** What a robot is made of. */
private class RobotLook(
    val shell: Color,
    val shade: Color,
    val metal: Color,
    val visor: Color,
    val eye: Color,
    val cape: Color,
    val capeFold: Color,
    /** The dial on its chest and the bulb on its antenna. */
    val trim: Color,
)

private val ComicRobotLook =
    RobotLook(
        shell = Color(0xFFFFFDF6),
        shade = Color(0xFFD5DFDC),
        metal = Color(0xFFAEBBBC),
        visor = Color(0xFF242932),
        eye = Color(0xFFFFD43B),
        cape = ComicRed,
        capeFold = Color(0xFF9E2B1C),
        trim = ComicMustard,
    )

// The same robot, built in a workshop: a cream shell with brass fittings and a red scarf.
private val SteampunkRobotLook =
    RobotLook(
        shell = Color(0xFFFFF3D6),
        shade = Color(0xFFE2C48C),
        metal = SteamBrass,
        visor = Color(0xFF2A1D14),
        eye = Color(0xFFFFC42E),
        cape = SteamRed,
        capeFold = Color(0xFF7E2416),
        trim = SteamBrassLight,
    )

/** Where the robot's head turns on its neck. */
private val RobotNeck = Offset(60f, 76f)
private const val ROBOT_HEAD_TILT = -7f

/**
 * The theme's mascot: a small robot with a visor, glowing eyes and a red cape flying out behind it,
 * waving. It keeps its proportions and fills the height it is given.
 */
@Composable
internal fun MascotRobot(inks: PanelInks, modifier: Modifier = Modifier) {
    val brass = inks.frame == PanelFrame.BRASS
    val look = if (brass) SteampunkRobotLook else ComicRobotLook
    Canvas(modifier.aspectRatio(ROBOT_WIDTH / ROBOT_HEIGHT)) {
        val unit = size.height / ROBOT_HEIGHT
        scale(unit, pivot = Offset.Zero) { RobotSheet(this, look, inks, goggles = brass).draw() }
    }
}

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to
 * [ThemedHeroCard] and [DrawerBackdropMascot].
 */
@Composable
fun MascotRobot(modifier: Modifier = Modifier) {
    MascotRobot(inks = AppTheme.inks, modifier = modifier)
}

private val RobotInk = Stroke(ROBOT_INK_WIDTH, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** Draws a robot with a [look] on its [ROBOT_WIDTH] by [ROBOT_HEIGHT] sheet. */
private class RobotSheet(
    scope: DrawScope,
    private val look: RobotLook,
    /** The theme's inks: the robot is outlined in the same ink as the panels around it. */
    private val inks: PanelInks,
    /** Whether the robot wears brass goggles pushed up on its head. */
    private val goggles: Boolean,
) : DrawScope by scope {

    /** Fills [path] with [fill] and outlines it in ink. */
    private fun inked(path: Path, fill: Color) {
        drawPath(path, fill)
        drawPath(path, inks.ink, style = RobotInk)
    }

    private fun inkedOval(bounds: Rect, fill: Color) {
        drawOval(fill, bounds.topLeft, bounds.size)
        drawOval(inks.ink, bounds.topLeft, bounds.size, style = RobotInk)
    }

    private fun inkedCircle(center: Offset, radius: Float, fill: Color) =
        inkedOval(Rect(center, radius), fill)

    private fun inkedRoundRect(bounds: Rect, corner: Float, fill: Color) {
        drawRoundRect(fill, bounds.topLeft, bounds.size, CornerRadius(corner))
        drawRoundRect(inks.ink, bounds.topLeft, bounds.size, CornerRadius(corner), style = RobotInk)
    }

    /** A limb: a fat line of [fill] through [points], outlined in ink. */
    private fun limb(points: List<Offset>, width: Float, fill: Color = look.shell) {
        val path = Path()
        points.forEachIndexed { index, point ->
            if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
        }
        val outer =
            Stroke(width + ROBOT_INK_WIDTH * 2, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawPath(path, inks.ink, style = outer)
        drawPath(path, fill, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    fun draw() {
        drawCape()
        // The far arm hangs behind the body; the legs are short and end in round feet.
        limb(listOf(Offset(76f, 89f), Offset(85f, 101f)), width = 6.5f)
        inkedCircle(Offset(86f, 103f), 5.2f, look.shell)
        limb(listOf(Offset(53f, 112f), Offset(52f, 121f)), width = 7f)
        limb(listOf(Offset(67f, 112f), Offset(68f, 121f)), width = 7f)
        inkedOval(Rect(43f, 119f, 58f, 128f), look.metal)
        inkedOval(Rect(62f, 119f, 77f, 128f), look.metal)
        drawBody()
        // The near arm waves.
        limb(listOf(Offset(44f, 88f), Offset(31f, 83f), Offset(24f, 70f)), width = 6.5f)
        inkedCircle(Offset(23f, 67f), 5.5f, look.shell)
        rotate(ROBOT_HEAD_TILT, RobotNeck) { this@RobotSheet.drawHead() }
        drawPopStrokes()
    }

    private fun drawCape() {
        val cape =
            Path().apply {
                moveTo(50f, 77f)
                cubicTo(70f, 68f, 96f, 60f, 121f, 49f)
                cubicTo(111f, 61f, 113f, 70f, 122f, 79f)
                cubicTo(107f, 78f, 100f, 87f, 103f, 100f)
                cubicTo(90f, 91f, 79f, 96f, 72f, 108f)
                cubicTo(68f, 97f, 61f, 88f, 50f, 84f)
                close()
            }
        inked(cape, look.cape)
        val folds =
            Path().apply {
                moveTo(66f, 79f)
                cubicTo(82f, 76f, 96f, 71f, 108f, 63f)
                moveTo(72f, 90f)
                cubicTo(82f, 85f, 91f, 82f, 100f, 81f)
            }
        drawPath(folds, look.capeFold, style = Stroke(1.6f, cap = StrokeCap.Round))
    }

    private fun drawBody() {
        val body = Rect(44f, 79f, 76f, 115f)
        inkedRoundRect(body, 11f, look.shell)
        // Shade down the far side, and a dial on the chest.
        val shade =
            Path().apply {
                addRoundRect(RoundRect(Rect(67f, 82f, 74.6f, 112f), CornerRadius(7f)))
            }
        drawPath(shade, look.shade)
        inkedCircle(Offset(57f, 96f), 5f, look.trim)
        drawLine(inks.ink, Offset(57f, 96f), Offset(59.5f, 93.5f), 1.4f, StrokeCap.Round)
        drawLine(inks.ink, Offset(50f, 106f), Offset(64f, 106f), 1.4f, StrokeCap.Round)
        // The cape is knotted at the neck.
        inkedRoundRect(Rect(41f, 74f, 79f, 84f), 5f, look.cape)
    }

    private fun drawHead() {
        // The antenna, with a bulb on its end.
        drawLine(inks.ink, Offset(60f, 24f), Offset(65f, 9f), ROBOT_INK_WIDTH, StrokeCap.Round)
        inkedCircle(Offset(65.5f, 7f), 4.2f, look.trim)
        // The ears are flat metal discs.
        for (x in listOf(28f, 92f)) {
            inkedCircle(Offset(x, 49f), 8.5f, look.metal)
            drawCircle(inks.ink, 3f, Offset(x, 49f))
        }
        val bounds = Rect(29f, 21f, 91f, 76f)
        val head = Path().apply { addOval(bounds) }
        drawPath(head, look.shell)
        // A crescent of shade along the lower far side of the dome.
        val lit = Path().apply { addOval(bounds.translate(Offset(-5f, -5f))) }
        drawPath(Path.combine(PathOperation.Difference, head, lit), look.shade)
        drawPath(head, inks.ink, style = RobotInk)
        // The visor, with two glowing eyes.
        inkedRoundRect(Rect(36f, 34f, 84f, 64f), 14f, look.visor)
        for (x in listOf(50f, 70f)) {
            drawOval(
                Brush.radialGradient(listOf(Color.White, look.eye), Offset(x - 1.5f, 46f), 7f),
                Offset(x - 5.5f, 41f),
                Size(11f, 15.5f),
            )
            drawCircle(Color.White, 1.7f, Offset(x - 2f, 45f))
        }
        drawLine(
            Color.White.copy(alpha = 0.45f),
            Offset(42.5f, 41f),
            Offset(47f, 37.5f),
            1.6f,
            StrokeCap.Round,
        )
        if (goggles) drawGoggles()
    }

    /** Short strokes bursting away from the waving hand. */
    private fun drawPopStrokes() {
        val strokes =
            listOf(
                Offset(13f, 60f) to Offset(4f, 56f),
                Offset(15f, 52f) to Offset(8f, 44f),
                Offset(21f, 48f) to Offset(18f, 38f),
            )
        for ((from, to) in strokes) drawLine(inks.pop, from, to, 2.6f, StrokeCap.Round)
    }

    /** Goggles pushed up onto the dome: two brass rims with dark lenses, on a leather strap. */
    private fun drawGoggles() {
        val strap =
            Path().apply {
                moveTo(31f, 38f)
                cubicTo(44f, 22f, 76f, 22f, 89f, 38f)
            }
        drawPath(strap, look.capeFold, style = Stroke(4.2f, cap = StrokeCap.Round))
        for (x in listOf(49f, 71f)) {
            inkedCircle(Offset(x, 27f), 8f, look.metal)
            inkedCircle(Offset(x, 27f), 4.8f, look.visor)
            drawCircle(Color.White.copy(alpha = 0.6f), 1.3f, Offset(x - 1.8f, 25.2f))
        }
        inkedRoundRect(Rect(56.5f, 24.5f, 63.5f, 29.5f), 1.5f, look.metal)
    }
}

/** A cloud in the hero's sky: where the middle of its base is, as a fraction, and its size. */
private class HeroCloud(val x: Float, val y: Float, val unit: Float)

private val HeroClouds =
    listOf(
        HeroCloud(0.56f, 0.30f, 0.13f),
        HeroCloud(0.80f, 1.02f, 0.44f),
        HeroCloud(1.00f, 0.70f, 0.24f),
    )

/**
 * A sky for the robot to fly in, with clouds in it. The big cloud at the bottom right is the one
 * the robot stands on. The comic sky is teal fading to paper, shaded with halftone dots; the
 * steampunk one is blue, with an airship crossing it and gears turning in the corner.
 */
internal fun Modifier.heroSky(inks: PanelInks): Modifier =
    when (inks.frame) {
        PanelFrame.BRASS -> steampunkSky()
        PanelFrame.INK -> comicSky()
    }

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to
 * [ThemedHeroCard].
 */
@Composable @ReadOnlyComposable fun Modifier.heroSky(): Modifier = heroSky(AppTheme.inks)

private fun Modifier.comicSky(): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dots = halftonePath(this, w, h) { x, y -> 0.9f - y / h - 0.35f * x / w }
    val sky = Brush.verticalGradient(listOf(ComicSky, ComicPaperLight))
    onDrawBehind {
        drawRect(sky)
        drawPath(dots, ComicTealDeep.copy(alpha = 0.28f))
        for (cloud in HeroClouds) {
            drawCloud(Offset(w * cloud.x, h * cloud.y), h * cloud.unit, ComicCloud, ComicInk)
        }
    }
}

private fun Modifier.steampunkSky(): Modifier = drawBehind {
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(SteamSkyDeep, SteamSky, SteamParchmentLight)))
    // The gears hang off the top right corner, behind the robot.
    drawGear(Offset(w * 0.93f, h * 0.02f), h * 0.36f, 14, SteamInk, turn = 0.15f)
    drawGear(Offset(w * 0.72f, h * 0.06f), h * 0.17f, 10, SteamInk, turn = 0.4f)
    for (cloud in HeroClouds) {
        drawCloud(Offset(w * cloud.x, h * cloud.y), h * cloud.unit, SteamCloud, SteamInk)
    }
    // A small airship in the distance, in the gap between the banner, the title and the robot.
    drawAirship(Offset(w * 0.43f, h * 0.3f), h * 0.34f, SteamInk)
}
