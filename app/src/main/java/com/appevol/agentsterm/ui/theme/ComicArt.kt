package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
 * The comic theme's pictures: the burst banner with the app's name on it, and the caped robot. Both
 * are drawn in code, as flat inks inside black outlines, so they stay sharp at any size.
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

private const val BANNER_TILT = -5f

/**
 * [text] lettered on a mustard burst that is tilted as if slapped onto the page. It is decoration:
 * screen readers skip it.
 */
@Composable
fun ComicBanner(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier
                .graphicsLayer { rotationZ = BANNER_TILT }
                .drawBehind {
                    val outline = Path()
                    BannerOutline.forEachIndexed { index, (x, y) ->
                        if (index == 0) outline.moveTo(x * size.width, y * size.height)
                        else outline.lineTo(x * size.width, y * size.height)
                    }
                    outline.close()
                    val shadow = ComicShadowOffset.toPx()
                    translate(shadow, shadow) { drawPath(outline, ComicInk) }
                    drawPath(outline, ComicMustard)
                    drawPath(
                        outline,
                        ComicInk,
                        style = Stroke(ComicInkWidth.toPx(), join = StrokeJoin.Miter),
                    )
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
            color = ComicInk,
            maxLines = 1,
            softWrap = false,
        )
    }
}

// The robot is drawn on a sheet this many units wide and tall, then scaled to fit.
private const val ROBOT_WIDTH = 124f
private const val ROBOT_HEIGHT = 130f
private const val ROBOT_INK_WIDTH = 2.1f

private val RobotShell = Color(0xFFFFFDF6)
private val RobotShade = Color(0xFFD5DFDC)
private val RobotMetal = Color(0xFFAEBBBC)
private val RobotVisor = Color(0xFF242932)
private val RobotEye = Color(0xFFFFD43B)
private val RobotCapeFold = Color(0xFF9E2B1C)

/** Where the robot's head turns on its neck. */
private val RobotNeck = Offset(60f, 76f)
private const val ROBOT_HEAD_TILT = -7f

/**
 * The theme's mascot: a small white robot with a visor, glowing eyes and a red cape flying out
 * behind it, waving. It keeps its proportions and fills the height it is given.
 */
@Composable
fun ComicRobot(modifier: Modifier = Modifier) {
    Canvas(modifier.aspectRatio(ROBOT_WIDTH / ROBOT_HEIGHT)) {
        val unit = size.height / ROBOT_HEIGHT
        scale(unit, pivot = Offset.Zero) { drawRobot() }
    }
}

private val RobotInk = Stroke(ROBOT_INK_WIDTH, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** Fills [path] with [fill] and outlines it in ink. */
private fun DrawScope.inked(path: Path, fill: Color) {
    drawPath(path, fill)
    drawPath(path, ComicInk, style = RobotInk)
}

private fun DrawScope.inkedOval(bounds: Rect, fill: Color) {
    drawOval(fill, bounds.topLeft, bounds.size)
    drawOval(ComicInk, bounds.topLeft, bounds.size, style = RobotInk)
}

private fun DrawScope.inkedCircle(center: Offset, radius: Float, fill: Color) =
    inkedOval(Rect(center, radius), fill)

private fun DrawScope.inkedRoundRect(bounds: Rect, corner: Float, fill: Color) {
    drawRoundRect(fill, bounds.topLeft, bounds.size, CornerRadius(corner))
    drawRoundRect(ComicInk, bounds.topLeft, bounds.size, CornerRadius(corner), style = RobotInk)
}

/** A limb: a fat line of [fill] through [points], outlined in ink. */
private fun DrawScope.limb(points: List<Offset>, width: Float, fill: Color = RobotShell) {
    val path = Path()
    points.forEachIndexed { index, point ->
        if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
    }
    val outer = Stroke(width + ROBOT_INK_WIDTH * 2, cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawPath(path, ComicInk, style = outer)
    drawPath(path, fill, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** Draws the robot on its [ROBOT_WIDTH] by [ROBOT_HEIGHT] sheet. */
private fun DrawScope.drawRobot() {
    drawCape()
    // The far arm hangs behind the body; the legs are short and end in round feet.
    limb(listOf(Offset(76f, 89f), Offset(85f, 101f)), width = 6.5f)
    inkedCircle(Offset(86f, 103f), 5.2f, RobotShell)
    limb(listOf(Offset(53f, 112f), Offset(52f, 121f)), width = 7f)
    limb(listOf(Offset(67f, 112f), Offset(68f, 121f)), width = 7f)
    inkedOval(Rect(43f, 119f, 58f, 128f), RobotMetal)
    inkedOval(Rect(62f, 119f, 77f, 128f), RobotMetal)
    drawBody()
    // The near arm waves.
    limb(listOf(Offset(44f, 88f), Offset(31f, 83f), Offset(24f, 70f)), width = 6.5f)
    inkedCircle(Offset(23f, 67f), 5.5f, RobotShell)
    rotate(ROBOT_HEAD_TILT, RobotNeck) { drawHead() }
    drawPopStrokes()
}

private fun DrawScope.drawCape() {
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
    inked(cape, ComicRed)
    val folds =
        Path().apply {
            moveTo(66f, 79f)
            cubicTo(82f, 76f, 96f, 71f, 108f, 63f)
            moveTo(72f, 90f)
            cubicTo(82f, 85f, 91f, 82f, 100f, 81f)
        }
    drawPath(folds, RobotCapeFold, style = Stroke(1.6f, cap = StrokeCap.Round))
}

private fun DrawScope.drawBody() {
    val body = Rect(44f, 79f, 76f, 115f)
    inkedRoundRect(body, 11f, RobotShell)
    // Shade down the far side, and a dial on the chest.
    val shade =
        Path().apply {
            addRoundRect(RoundRect(Rect(67f, 82f, 74.6f, 112f), CornerRadius(7f)))
        }
    drawPath(shade, RobotShade)
    inkedCircle(Offset(57f, 96f), 5f, ComicMustard)
    drawLine(ComicInk, Offset(57f, 96f), Offset(59.5f, 93.5f), 1.4f, StrokeCap.Round)
    drawLine(ComicInk, Offset(50f, 106f), Offset(64f, 106f), 1.4f, StrokeCap.Round)
    // The cape is knotted at the neck.
    inkedRoundRect(Rect(41f, 74f, 79f, 84f), 5f, ComicRed)
}

private fun DrawScope.drawHead() {
    // The antenna, with a bulb on its end.
    drawLine(ComicInk, Offset(60f, 24f), Offset(65f, 9f), ROBOT_INK_WIDTH, StrokeCap.Round)
    inkedCircle(Offset(65.5f, 7f), 4.2f, ComicMustard)
    // The ears are flat metal discs.
    for (x in listOf(28f, 92f)) {
        inkedCircle(Offset(x, 49f), 8.5f, RobotMetal)
        drawCircle(ComicInk, 3f, Offset(x, 49f))
    }
    val bounds = Rect(29f, 21f, 91f, 76f)
    val head = Path().apply { addOval(bounds) }
    drawPath(head, RobotShell)
    // A crescent of shade along the lower far side of the dome.
    val lit = Path().apply { addOval(bounds.translate(Offset(-5f, -5f))) }
    drawPath(Path.combine(PathOperation.Difference, head, lit), RobotShade)
    drawPath(head, ComicInk, style = RobotInk)
    // The visor, with two glowing eyes.
    inkedRoundRect(Rect(36f, 34f, 84f, 64f), 14f, RobotVisor)
    for (x in listOf(50f, 70f)) {
        drawOval(
            Brush.radialGradient(listOf(Color.White, RobotEye), Offset(x - 1.5f, 46f), 7f),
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
}

/** Short strokes bursting away from the waving hand. */
private fun DrawScope.drawPopStrokes() {
    val strokes =
        listOf(
            Offset(13f, 60f) to Offset(4f, 56f),
            Offset(15f, 52f) to Offset(8f, 44f),
            Offset(21f, 48f) to Offset(18f, 38f),
        )
    for ((from, to) in strokes) drawLine(ComicOrange, from, to, 2.6f, StrokeCap.Round)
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
 * A sky for the robot to fly in: teal fading to paper, shaded with halftone dots, with clouds in
 * it. The big cloud at the bottom right is the one the robot stands on.
 */
fun Modifier.comicSky(): Modifier = drawWithCache {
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
