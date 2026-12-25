package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
 * size. The comic theme has a burst banner and a caped white robot. The steampunk theme has a brass
 * nameplate, and a workshop and an automaton of its own in SteampunkHero.kt.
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

/** A plain plate. */
private val NameplateOutline = listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 1f)

private val NameplateBrush = Brush.verticalGradient(listOf(SteamBrassLight, SteamAmber, SteamBrass))

/** How far above the nameplate the pipe that it hangs from is. */
private val NameplateChain = 11.dp

private const val BANNER_TILT = -5f

/**
 * [text] lettered on the theme's banner: in the comic theme a mustard burst, tilted as if slapped
 * onto the page, and in the steampunk one a brass nameplate hanging on two chains. It is
 * decoration: screen readers skip it.
 */
@Composable
internal fun HeroBanner(text: String, inks: PanelInks, modifier: Modifier = Modifier) {
    val brass = inks.frame == PanelFrame.BRASS
    val points = if (brass) NameplateOutline else BannerOutline
    val fill = if (brass) NameplateBrush else SolidColor(inks.action)
    Box(
        modifier =
            modifier
                .graphicsLayer { rotationZ = if (brass) 0f else BANNER_TILT }
                .drawWithCache {
                    val w = size.width
                    val h = size.height
                    if (w <= 0f || h <= 0f) return@drawWithCache onDrawBehind {}
                    val outline = Path()
                    points.forEachIndexed { index, (x, y) ->
                        if (index == 0) outline.moveTo(x * w, y * h)
                        else outline.lineTo(x * w, y * h)
                    }
                    outline.close()
                    val shadow = ComicShadowOffset.toPx()
                    val stroke =
                        Stroke(
                            ComicInkWidth.toPx(),
                            join = if (brass) StrokeJoin.Round else StrokeJoin.Miter,
                        )
                    val rivetRadius = 2.dp.toPx()
                    val rivetLeft = Offset(8.dp.toPx(), h / 2)
                    val rivetRight = Offset(w - 8.dp.toPx(), h / 2)
                    val chain = NameplateChain.toPx()
                    val chainWidth = 1.5.dp.toPx()
                    onDrawBehind {
                        if (brass) {
                            for (x in floatArrayOf(w * 0.18f, w * 0.82f)) {
                                drawLine(inks.ink, Offset(x, -chain), Offset(x, 0f), chainWidth)
                            }
                        }
                        translate(if (brass) shadow / 2 else shadow, shadow) {
                            drawPath(outline, if (brass) PanelShadow else inks.ink)
                        }
                        drawPath(outline, fill)
                        drawPath(outline, inks.ink, style = stroke)
                        if (brass) {
                            // A rivet at each end.
                            drawRivet(rivetLeft, rivetRadius)
                            drawRivet(rivetRight, rivetRadius)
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

// The robot is drawn on a sheet this many units wide and tall, then scaled to fit.
private const val ROBOT_WIDTH = 124f
internal const val ROBOT_HEIGHT = 130f
private const val ROBOT_INK_WIDTH = 2.1f

/** What a robot is made of. */
internal class RobotLook(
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

internal val ComicRobotLook =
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

/** Where the robot's head turns on its neck. */
private val RobotNeck = Offset(60f, 76f)
private const val ROBOT_HEAD_TILT = -7f

/**
 * The theme's mascot. In the comic theme it is a small robot with a visor, glowing eyes and a red
 * cape flying out behind it, waving; in the steampunk one a brass automaton in a top hat, with a
 * furnace in its belly, a winding key in its back and a wrench in its hand. It keeps its
 * proportions and fills the height it is given.
 */
@Composable
internal fun MascotRobot(inks: PanelInks, modifier: Modifier = Modifier) {
    val brass = inks.frame == PanelFrame.BRASS
    Spacer(
        modifier.aspectRatio(ROBOT_WIDTH / ROBOT_HEIGHT).drawWithCache {
            if (size.height <= 0f) return@drawWithCache onDrawBehind {}
            val unit = size.height / ROBOT_HEIGHT
            if (brass) {
                val automaton = CachedAutomaton()
                onDrawBehind { scale(unit, pivot = Offset.Zero) { automaton.draw(this) } }
            } else {
                val sheet = buildRobotSheet(ComicRobotLook)
                onDrawBehind { scale(unit, pivot = Offset.Zero) { sheet.draw(this, inks) } }
            }
        },
    )
}

private val RobotInk = Stroke(ROBOT_INK_WIDTH, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val CapeFoldStroke = Stroke(1.6f, cap = StrokeCap.Round)
private val ArmInnerStroke = Stroke(6.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val ArmOuterStroke =
    Stroke(6.5f + ROBOT_INK_WIDTH * 2, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val LegInnerStroke = Stroke(7f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val LegOuterStroke =
    Stroke(7f + ROBOT_INK_WIDTH * 2, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val VisorGleamColor = Color.White.copy(alpha = 0.45f)

private val FarHandCenter = Offset(86f, 103f)
private val NearHandCenter = Offset(23f, 67f)
private val LeftFootBounds = Rect(43f, 119f, 58f, 128f)
private val RightFootBounds = Rect(62f, 119f, 77f, 128f)
private val BodyBounds = Rect(44f, 79f, 76f, 115f)
private val BodyCorner = CornerRadius(11f)
private val DialCenter = Offset(57f, 96f)
private val DialNeedleEnd = Offset(59.5f, 93.5f)
private val ChestLineStart = Offset(50f, 106f)
private val ChestLineEnd = Offset(64f, 106f)
private val NeckKnotBounds = Rect(41f, 74f, 79f, 84f)
private val NeckKnotCorner = CornerRadius(5f)
private val AntennaBase = Offset(60f, 24f)
private val AntennaTip = Offset(65f, 9f)
private val AntennaBulbCenter = Offset(65.5f, 7f)
private val LeftEarCenter = Offset(28f, 49f)
private val RightEarCenter = Offset(92f, 49f)
private val VisorBounds = Rect(36f, 34f, 84f, 64f)
private val VisorCorner = CornerRadius(14f)
private val EyeSize = Size(11f, 15.5f)
private val LeftEyeTopLeft = Offset(44.5f, 41f)
private val RightEyeTopLeft = Offset(64.5f, 41f)
private val LeftEyeGlint = Offset(48f, 45f)
private val RightEyeGlint = Offset(68f, 45f)
private val VisorGleamStart = Offset(42.5f, 41f)
private val VisorGleamEnd = Offset(47f, 37.5f)
private val Pop0Start = Offset(13f, 60f)
private val Pop0End = Offset(4f, 56f)
private val Pop1Start = Offset(15f, 52f)
private val Pop1End = Offset(8f, 44f)
private val Pop2Start = Offset(21f, 48f)
private val Pop2End = Offset(18f, 38f)

/** Prebuilt paths for [MascotRobot], grouped to keep constructors concise. */
internal class RobotPaths(
    val cape: Path,
    val capeFolds: Path,
    val farArm: Path,
    val leftLeg: Path,
    val rightLeg: Path,
    val nearArm: Path,
    val bodyShade: Path,
    val head: Path,
    val headShade: Path,
)

/** Prebuilt paths and brushes for [MascotRobot], reused across redraws without allocation. */
internal class CachedRobotSheet(
    private val look: RobotLook,
    private val paths: RobotPaths,
    private val leftEyeBrush: Brush,
    private val rightEyeBrush: Brush,
) {
    fun draw(scope: DrawScope, inks: PanelInks) {
        with(scope) {
            drawPath(paths.cape, look.cape)
            drawPath(paths.cape, inks.ink, style = RobotInk)
            drawPath(paths.capeFolds, look.capeFold, style = CapeFoldStroke)

            drawLimb(paths.farArm, ArmOuterStroke, ArmInnerStroke, inks.ink)
            drawInkedCircle(FarHandCenter, 5.2f, look.shell, inks.ink)
            drawLimb(paths.leftLeg, LegOuterStroke, LegInnerStroke, inks.ink)
            drawLimb(paths.rightLeg, LegOuterStroke, LegInnerStroke, inks.ink)
            drawInkedOval(LeftFootBounds, look.metal, inks.ink)
            drawInkedOval(RightFootBounds, look.metal, inks.ink)

            drawBody(inks.ink)
            drawLimb(paths.nearArm, ArmOuterStroke, ArmInnerStroke, inks.ink)
            drawInkedCircle(NearHandCenter, 5.5f, look.shell, inks.ink)
            rotate(ROBOT_HEAD_TILT, RobotNeck) { drawHead(inks.ink) }

            drawLine(inks.pop, Pop0Start, Pop0End, 2.6f, StrokeCap.Round)
            drawLine(inks.pop, Pop1Start, Pop1End, 2.6f, StrokeCap.Round)
            drawLine(inks.pop, Pop2Start, Pop2End, 2.6f, StrokeCap.Round)
        }
    }

    private fun DrawScope.drawBody(ink: Color) {
        drawInkedRoundRect(BodyBounds, BodyCorner, look.shell, ink)
        drawPath(paths.bodyShade, look.shade)
        drawInkedCircle(DialCenter, 5f, look.trim, ink)
        drawLine(ink, DialCenter, DialNeedleEnd, 1.4f, StrokeCap.Round)
        drawLine(ink, ChestLineStart, ChestLineEnd, 1.4f, StrokeCap.Round)
        drawInkedRoundRect(NeckKnotBounds, NeckKnotCorner, look.cape, ink)
    }

    private fun DrawScope.drawHead(ink: Color) {
        drawLine(ink, AntennaBase, AntennaTip, ROBOT_INK_WIDTH, StrokeCap.Round)
        drawInkedCircle(AntennaBulbCenter, 4.2f, look.trim, ink)
        drawInkedCircle(LeftEarCenter, 8.5f, look.metal, ink)
        drawCircle(ink, 3f, LeftEarCenter)
        drawInkedCircle(RightEarCenter, 8.5f, look.metal, ink)
        drawCircle(ink, 3f, RightEarCenter)

        drawPath(paths.head, look.shell)
        drawPath(paths.headShade, look.shade)
        drawPath(paths.head, ink, style = RobotInk)

        drawInkedRoundRect(VisorBounds, VisorCorner, look.visor, ink)
        drawOval(leftEyeBrush, LeftEyeTopLeft, EyeSize)
        drawCircle(Color.White, 1.7f, LeftEyeGlint)
        drawOval(rightEyeBrush, RightEyeTopLeft, EyeSize)
        drawCircle(Color.White, 1.7f, RightEyeGlint)
        drawLine(VisorGleamColor, VisorGleamStart, VisorGleamEnd, 1.6f, StrokeCap.Round)
    }

    private fun DrawScope.drawLimb(path: Path, outer: Stroke, inner: Stroke, ink: Color) {
        drawPath(path, ink, style = outer)
        drawPath(path, look.shell, style = inner)
    }

    private fun DrawScope.drawInkedOval(bounds: Rect, fill: Color, ink: Color) {
        drawOval(fill, bounds.topLeft, bounds.size)
        drawOval(ink, bounds.topLeft, bounds.size, style = RobotInk)
    }

    private fun DrawScope.drawInkedCircle(center: Offset, radius: Float, fill: Color, ink: Color) {
        drawCircle(fill, radius, center)
        drawCircle(ink, radius, center, style = RobotInk)
    }

    private fun DrawScope.drawInkedRoundRect(
        bounds: Rect,
        corner: CornerRadius,
        fill: Color,
        ink: Color,
    ) {
        drawRoundRect(fill, bounds.topLeft, bounds.size, corner)
        drawRoundRect(ink, bounds.topLeft, bounds.size, corner, style = RobotInk)
    }
}

private fun buildRobotCapePaths(): Pair<Path, Path> {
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
    val folds =
        Path().apply {
            moveTo(66f, 79f)
            cubicTo(82f, 76f, 96f, 71f, 108f, 63f)
            moveTo(72f, 90f)
            cubicTo(82f, 85f, 91f, 82f, 100f, 81f)
        }
    return cape to folds
}

private fun buildRobotPaths(): RobotPaths {
    val (cape, capeFolds) = buildRobotCapePaths()
    val headBounds = Rect(29f, 21f, 91f, 76f)
    val head = Path().apply { addOval(headBounds) }
    val lit = Path().apply { addOval(headBounds.translate(Offset(-5f, -5f))) }
    return RobotPaths(
        cape = cape,
        capeFolds = capeFolds,
        farArm =
            Path().apply {
                moveTo(76f, 89f)
                lineTo(85f, 101f)
            },
        leftLeg =
            Path().apply {
                moveTo(53f, 112f)
                lineTo(52f, 121f)
            },
        rightLeg =
            Path().apply {
                moveTo(67f, 112f)
                lineTo(68f, 121f)
            },
        nearArm =
            Path().apply {
                moveTo(44f, 88f)
                lineTo(31f, 83f)
                lineTo(24f, 70f)
            },
        bodyShade =
            Path().apply {
                addRoundRect(RoundRect(Rect(67f, 82f, 74.6f, 112f), CornerRadius(7f)))
            },
        head = head,
        headShade = Path.combine(PathOperation.Difference, head, lit),
    )
}

internal fun buildRobotSheet(look: RobotLook): CachedRobotSheet {
    return CachedRobotSheet(
        look = look,
        paths = buildRobotPaths(),
        leftEyeBrush = Brush.radialGradient(listOf(Color.White, look.eye), Offset(48.5f, 46f), 7f),
        rightEyeBrush = Brush.radialGradient(listOf(Color.White, look.eye), Offset(68.5f, 46f), 7f),
    )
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
 * The place the mascot is in. The comic robot flies in a teal sky that fades to paper, shaded with
 * halftone dots, and stands on the big cloud at the bottom right; the steampunk automaton is at
 * home in its workshop.
 */
internal fun Modifier.heroSky(inks: PanelInks): Modifier =
    when (inks.frame) {
        PanelFrame.BRASS -> steampunkWorkshop()
        PanelFrame.INK -> comicSky()
    }

private fun Modifier.comicSky(): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dots = halftonePath(this, w, h) { x, y -> 0.85f - 1.45f * y / h - 0.3f * x / w }
    val sky = Brush.verticalGradient(listOf(ComicSky, ComicPaperLight))
    onDrawBehind {
        drawRect(sky)
        drawPath(dots, ComicTealDeep.copy(alpha = 0.28f))
        for (cloud in HeroClouds) {
            drawCloud(Offset(w * cloud.x, h * cloud.y), h * cloud.unit, ComicCloud, ComicInk)
        }
    }
}
