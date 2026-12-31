package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Vacation theme's drawer picture: stepping through the Connect hero's sunlit archway onto a
 * serene terracotta-and-sandstone resort veranda overlooking a peacock-emerald lotus reflection
 * pool framed by feathery curving palm fronds, veined lily pads, and layered white lotus blossoms.
 */

private const val VACATION_SEED = 2026
private const val TWO_PI = (2.0 * PI).toFloat()
private const val DEG = (PI / 180.0).toFloat()

// Colors sampled from expected_golden_themes/vacation/{01_connect,02_drawer,04_controls}.jpg.
private val SkyCream = Color(0xFFFFF2D2)
private val SkyPeach = Color(0xFFF6D69C)
private val SkyApricot = Color(0xFFE9B67C)
private val DistantHillSage = Color(0xFFA0B6A4)
private val DistantHillOlive = Color(0xFF7B9884)
private val SeaGlow = Color(0xFFA9C8BC)
private val SeaMid = Color(0xFF73A198)

private val SandstoneLight = Color(0xFFF5E7CC)
private val SandstoneMid = Color(0xFFE3C89E)
private val SandstoneShade = Color(0xFFC6A175)
private val SandstoneLine = Color(0xFF9E7B52)

private val TerracottaLight = Color(0xFFD27654)
private val TerracottaMid = Color(0xFFB84A2F)
private val TerracottaShade = Color(0xFF8C3420)

private val GoldLight = Color(0xFFDFB664)
private val GoldMid = Color(0xFFC6923A)
private val GoldShade = Color(0xFF9A6F26)

private val FoliageLight = Color(0xFF92AD7F)
private val FoliageMid = Color(0xFF5D8466)
private val FoliageJade = Color(0xFF346759)
private val FoliageDeep = Color(0xFF1E4C43)
private val FoliageInk = Color(0xFF234039)
private val TrunkLight = Color(0xFFB4946F)
private val TrunkShade = Color(0xFF7E6144)

private val PoolLight = Color(0xFF78AEA3)
private val PoolMid = Color(0xFF3C7D76)
private val PoolEmerald = Color(0xFF1D5A54)
private val PoolDeep = Color(0xFF14423E)

private val LotusWhite = Color(0xFFFFFBF1)
private val LotusIvory = Color(0xFFF5EBDA)
private val LotusShadow = Color(0xFFD9C9AE)
private val LotusBlush = Color(0xFFECD5C2)
private val LotusLine = Color(0xFF9F8456)
private val LotusHeartGold = Color(0xFFE2B34B)
private val LotusHeartDeep = Color(0xFFB97E22)

private fun strokeInk(width: Float) =
    Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun vWash(top: Float, bottom: Float, from: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom)

private fun DrawScope.fillAndStroke(
    path: Path,
    fill: Brush,
    line: Color,
    width: Float = 0.45f,
    alpha: Float = 1f,
) {
    drawPath(path, fill, alpha = alpha)
    drawPath(path, line, alpha = alpha, style = strokeInk(width))
}

private fun pointOnQuad(p0: Offset, p1: Offset, p2: Offset, t: Float): Offset {
    val u = 1f - t
    return Offset(
        u * u * p0.x + 2f * u * t * p1.x + t * t * p2.x,
        u * u * p0.y + 2f * u * t * p1.y + t * t * p2.y,
    )
}

private fun tangentOnQuad(p0: Offset, p1: Offset, p2: Offset, t: Float): Offset =
    Offset(
        2f * (1f - t) * (p1.x - p0.x) + 2f * t * (p2.x - p1.x),
        2f * (1f - t) * (p1.y - p0.y) + 2f * t * (p2.y - p1.y),
    )

private fun Path.addPointedPetal(
    base: Offset,
    angle: Float,
    length: Float,
    halfWidth: Float,
) {
    val ux = cos(angle)
    val uy = sin(angle)
    val nx = -uy
    val ny = ux
    moveTo(base.x, base.y)
    cubicTo(
        base.x + ux * length * 0.30f + nx * halfWidth * 1.15f,
        base.y + uy * length * 0.30f + ny * halfWidth * 1.15f,
        base.x + ux * length * 0.72f + nx * halfWidth * 0.72f,
        base.y + uy * length * 0.72f + ny * halfWidth * 0.72f,
        base.x + ux * length,
        base.y + uy * length,
    )
    cubicTo(
        base.x + ux * length * 0.72f - nx * halfWidth * 0.72f,
        base.y + uy * length * 0.72f - ny * halfWidth * 0.72f,
        base.x + ux * length * 0.30f - nx * halfWidth * 1.15f,
        base.y + uy * length * 0.30f - ny * halfWidth * 1.15f,
        base.x,
        base.y,
    )
    close()
}

/** Sunlit golden-apricot resort horizon, misty coastal hills, and a calm turquoise sea glimpse. */
private fun DrawScope.paintResortSky() {
    val sun = Offset(146f, 84f)
    drawCircle(
        Brush.radialGradient(
            0f to SkyCream,
            0.40f to SkyPeach.copy(alpha = 0.88f),
            0.76f to SkyApricot.copy(alpha = 0.34f),
            1f to SkyApricot.copy(alpha = 0f),
            center = sun,
            radius = 136f,
        ),
        radius = 136f,
        center = sun,
    )
    for (i in 0 until 3) {
        val beam =
            Path().apply {
                moveTo(96f + i * 24f, 16f)
                lineTo(114f + i * 26f, 16f)
                lineTo(156f + i * 32f, 126f)
                lineTo(118f + i * 28f, 126f)
                close()
            }
        drawPath(
            beam,
            Brush.verticalGradient(
                0f to Color.White.copy(alpha = 0f),
                0.28f to Color.White.copy(alpha = 0.28f),
                0.70f to Color.White.copy(alpha = 0.14f),
                1f to Color.Transparent,
                startY = 16f,
                endY = 126f,
            ),
        )
    }
    paintCoastalHorizon()
}

private fun DrawScope.paintCoastalHorizon() {
    val farHills =
        Path().apply {
            moveTo(-4f, 132f)
            cubicTo(46f, 92f, 94f, 102f, 128f, 114f)
            cubicTo(156f, 120f, 188f, 108f, 224f, 96f)
            cubicTo(250f, 88f, 276f, 106f, 296f, 130f)
            lineTo(296f, 158f)
            lineTo(-4f, 158f)
            close()
        }
    drawPath(farHills, vWash(92f, 146f, DistantHillSage.copy(alpha = 0.56f), DistantHillOlive))
    val sea =
        Path().apply {
            moveTo(-4f, 118f)
            quadraticTo(146f, 115f, 296f, 118f)
            lineTo(296f, 158f)
            lineTo(-4f, 158f)
            close()
        }
    drawPath(sea, vWash(116f, 146f, SeaGlow.copy(alpha = 0.72f), SeaMid.copy(alpha = 0.85f)))
    val glints = Path()
    val random = Random(VACATION_SEED)
    for (i in 0 until 22) {
        val x = 34f + random.nextFloat() * 224f
        val y = 120f + random.nextFloat() * 14f
        val len = 4f + random.nextFloat() * 9f
        glints.moveTo(x, y)
        glints.lineTo(x + len, y)
    }
    drawPath(glints, SkyCream, alpha = 0.45f, style = strokeInk(0.55f))
}

/** Soft rounded watercolor canopy clusters tucked behind the pavilion. */
private fun DrawScope.paintCanopyBackdrop() {
    val random = Random(VACATION_SEED + 1)
    val clusters =
        listOf(
            Offset(56f, 114f) to 26f,
            Offset(86f, 104f) to 22f,
            Offset(214f, 108f) to 26f,
            Offset(244f, 118f) to 24f,
            Offset(36f, 134f) to 22f,
            Offset(258f, 136f) to 20f,
        )
    for ((center, radius) in clusters) {
        for (layer in 0 until 3) {
            val leaves = Path()
            leaves.addOval(Rect(center - Offset(0f, layer * 3.5f), radius * 0.64f))
            for (i in 0 until 18) {
                val a = random.nextFloat() * TWO_PI
                val reach = radius * (0.35f + 0.55f * random.nextFloat())
                val at = center + Offset(cos(a) * reach, sin(a) * reach * 0.85f - layer * 3.5f)
                leaves.addOval(Rect(at, 4f + random.nextFloat() * 5f))
            }
            val color = lerp(FoliageJade, FoliageLight, 0.28f + layer * 0.30f)
            drawPath(leaves, color, alpha = 0.26f + layer * 0.06f)
        }
    }
}

/** One airy, feathery palm frond with slender separated drooping leaflets. */
private fun DrawScope.paintPalmFrond(
    origin: Offset,
    control: Offset,
    tip: Offset,
    leafletLength: Float,
    color: Color,
    highlight: Color,
    alpha: Float = 1f,
) {
    val leaflets = Path()
    val count = 17
    for (i in 1 until count) {
        val t = i / count.toFloat()
        val pos = pointOnQuad(origin, control, tip, t)
        val tan = tangentOnQuad(origin, control, tip, t)
        val angle = atan2(tan.y, tan.x)
        val envelope = sin(PI.toFloat() * t)
        val len = leafletLength * (0.42f + 0.68f * envelope)
        val halfW = (0.58f + 0.34f * envelope).coerceAtMost(0.95f)
        // Fan leaflets backward slightly along the rachis and droop gently under gravity.
        for (side in floatArrayOf(-1f, 1f)) {
            val spread = angle + side * (0.68f + 0.20f * (1f - t))
            val droopCtrl =
                Offset(
                    pos.x + cos(spread) * len * 0.56f,
                    pos.y + sin(spread) * len * 0.56f + len * 0.14f,
                )
            val end =
                Offset(
                    pos.x + cos(spread) * len,
                    pos.y + sin(spread) * len + len * 0.30f,
                )
            val nx = -sin(spread) * halfW
            val ny = cos(spread) * halfW
            leaflets.moveTo(pos.x, pos.y)
            leaflets.quadraticTo(droopCtrl.x + nx, droopCtrl.y + ny, end.x, end.y)
            leaflets.quadraticTo(droopCtrl.x - nx, droopCtrl.y - ny, pos.x, pos.y)
            leaflets.close()
        }
    }
    drawPath(leaflets, color, alpha = alpha)
    val spine =
        Path().apply {
            moveTo(origin.x, origin.y)
            quadraticTo(control.x, control.y, tip.x, tip.y)
        }
    drawPath(spine, highlight, alpha = alpha * 0.85f, style = strokeInk(0.75f))
}

/** A slender curving tropical palm tree with subtle bark ring striations. */
private fun DrawScope.paintPalmTree(
    base: Offset,
    bend: Offset,
    crown: Offset,
    baseWidth: Float,
    frondScale: Float,
    alpha: Float = 1f,
) {
    val segs = 12
    val leftPts = ArrayList<Offset>(segs + 1)
    val rightPts = ArrayList<Offset>(segs + 1)
    val rings = Path()
    for (i in 0..segs) {
        val t = i / segs.toFloat()
        val c = pointOnQuad(base, bend, crown, t)
        val tan = tangentOnQuad(base, bend, crown, t)
        val len = hypot(tan.x, tan.y).coerceAtLeast(1f)
        val nx = -tan.y / len
        val ny = tan.x / len
        val halfW = baseWidth * (1f - 0.64f * t) * 0.5f
        val left = Offset(c.x + nx * halfW, c.y + ny * halfW)
        val right = Offset(c.x - nx * halfW, c.y - ny * halfW)
        leftPts += left
        rightPts += right
        if (i in 1 until segs) {
            rings.moveTo(left.x, left.y)
            rings.lineTo(right.x, right.y)
        }
    }
    val trunk = Path().apply { moveTo(leftPts[0].x, leftPts[0].y) }
    for (i in 1..segs) trunk.lineTo(leftPts[i].x, leftPts[i].y)
    for (i in segs downTo 0) trunk.lineTo(rightPts[i].x, rightPts[i].y)
    trunk.close()
    fillAndStroke(
        trunk,
        Brush.horizontalGradient(
            listOf(TrunkLight, TrunkShade),
            startX = minOf(base.x, crown.x) - 8f,
            endX = maxOf(base.x, crown.x) + 8f,
        ),
        TrunkShade.copy(alpha = 0.55f),
        width = 0.35f,
        alpha = alpha,
    )
    drawPath(rings, TrunkShade, alpha = alpha * 0.35f, style = strokeInk(0.45f))
    paintPalmCrown(crown, frondScale, alpha)
}

private fun DrawScope.paintPalmCrown(crown: Offset, scale: Float, alpha: Float) {
    val angles = floatArrayOf(-2.52f, -2.02f, -1.46f, -0.86f, -0.32f, 0.22f, 2.86f)
    for (i in angles.indices) {
        val a = angles[i]
        val reach = (28f + (i % 3) * 5.5f) * scale
        val ctrl = Offset(crown.x + cos(a) * reach * 0.52f, crown.y + sin(a) * reach * 0.40f - 6f)
        val tip = Offset(crown.x + cos(a) * reach, crown.y + sin(a) * reach + 11f * scale)
        val color = lerp(FoliageDeep, FoliageLight, (i % 4) * 0.26f)
        paintPalmFrond(
            crown,
            ctrl,
            tip,
            leafletLength = 7.8f * scale,
            color = color,
            highlight = lerp(color, FoliageLight, 0.52f),
            alpha = alpha,
        )
    }
}

private fun DrawScope.paintMidgroundPalms() {
    paintPalmTree(Offset(46f, 146f), Offset(56f, 96f), Offset(76f, 54f), 5.6f, 1.06f, 0.88f)
    paintPalmTree(Offset(26f, 152f), Offset(32f, 114f), Offset(48f, 84f), 4.4f, 0.80f, 0.72f)
    paintPalmTree(Offset(246f, 146f), Offset(236f, 96f), Offset(216f, 56f), 5.6f, 1.04f, 0.88f)
    paintPalmTree(Offset(266f, 152f), Offset(258f, 116f), Offset(242f, 88f), 4.2f, 0.76f, 0.70f)
}

/** One arched opening inside the terracotta-and-sandstone colonnade with stepped pilasters. */
private fun DrawScope.paintColonnadeArch(
    centerX: Float,
    topY: Float,
    halfWidth: Float,
    springY: Float,
    floorY: Float,
    isCenter: Boolean,
) {
    val arch =
        Path().apply {
            moveTo(centerX - halfWidth, floorY)
            lineTo(centerX - halfWidth, springY)
            arcTo(
                Rect(centerX - halfWidth, topY, centerX + halfWidth, springY + halfWidth),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false,
            )
            lineTo(centerX + halfWidth, floorY)
            close()
        }
    drawPath(arch, vWash(topY, floorY, SkyCream, SkyApricot.copy(alpha = 0.90f)))
    val trim =
        Path().apply {
            moveTo(centerX - halfWidth - 2.0f, floorY)
            lineTo(centerX - halfWidth - 2.0f, springY)
            arcTo(
                Rect(
                    centerX - halfWidth - 2.0f,
                    topY - 2.0f,
                    centerX + halfWidth + 2.0f,
                    springY + halfWidth + 2.0f,
                ),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false,
            )
            lineTo(centerX + halfWidth + 2.0f, floorY)
        }
    drawPath(trim, SandstoneShade, style = strokeInk(3.0f))
    drawPath(trim, SandstoneLight, style = strokeInk(1.5f))
    drawPath(arch, SandstoneLine.copy(alpha = 0.72f), style = strokeInk(0.55f))
    // Carved pilaster capitals and plinths at the arch springing lines.
    for (side in floatArrayOf(-1f, 1f)) {
        val px = centerX + side * (halfWidth + 2.0f)
        drawRect(SandstoneLight, Offset(px - 2.8f, springY - 1.4f), Size(5.6f, 2.2f))
        drawLine(
            SandstoneLine,
            Offset(px - 2.8f, springY + 0.8f),
            Offset(px + 2.8f, springY + 0.8f),
            0.45f,
        )
        drawRect(SandstoneShade, Offset(px - 2.8f, floorY - 2.2f), Size(5.6f, 2.2f))
    }
    if (isCenter) {
        paintArchLantern(centerX, topY + 2f, springY - 1f)
        paintKeystoneShell(centerX, topY - 1.5f)
        paintSpandrelScrolls(centerX, topY + 1f)
    }
}

private fun DrawScope.paintSpandrelScrolls(centerX: Float, topY: Float) {
    val scrolls = Path()
    for (side in floatArrayOf(-1f, 1f)) {
        scrolls.moveTo(centerX + side * 6.5f, topY - 1.2f)
        scrolls.cubicTo(
            centerX + side * 12f,
            topY - 2.8f,
            centerX + side * 15f,
            topY + 1.8f,
            centerX + side * 12.6f,
            topY + 3.8f,
        )
    }
    drawPath(scrolls, GoldMid, alpha = 0.75f, style = strokeInk(0.75f))
}

private fun DrawScope.paintArchLantern(centerX: Float, topY: Float, lanternY: Float) {
    drawLine(GoldShade, Offset(centerX, topY), Offset(centerX, lanternY - 3.6f), 0.65f)
    drawCircle(
        Brush.radialGradient(
            listOf(SkyCream, SkyPeach.copy(alpha = 0.35f), Color.Transparent),
            center = Offset(centerX, lanternY),
            radius = 9f,
        ),
        radius = 9f,
        center = Offset(centerX, lanternY),
    )
    val lantern =
        Path().apply {
            moveTo(centerX - 2.1f, lanternY - 2.8f)
            lineTo(centerX + 2.1f, lanternY - 2.8f)
            lineTo(centerX + 1.5f, lanternY + 2.4f)
            lineTo(centerX - 1.5f, lanternY + 2.4f)
            close()
        }
    fillAndStroke(
        lantern,
        vWash(lanternY - 3f, lanternY + 3f, SkyCream, GoldLight),
        GoldShade,
        0.4f,
    )
}

/** Carved gilded shell/lotus keystone crest echoing the Connect hero archway. */
private fun DrawScope.paintKeystoneShell(centerX: Float, centerY: Float) {
    val crest =
        Path().apply {
            moveTo(centerX - 3.4f, centerY + 3.2f)
            lineTo(centerX - 5.2f, centerY - 2.2f)
            quadraticTo(centerX, centerY - 5.8f, centerX + 5.2f, centerY - 2.2f)
            lineTo(centerX + 3.4f, centerY + 3.2f)
            close()
        }
    fillAndStroke(crest, vWash(centerY - 5f, centerY + 3f, GoldLight, GoldMid), GoldShade, 0.45f)
    val ribs = Path()
    for (i in -2..2) {
        ribs.moveTo(centerX + i * 0.7f, centerY + 2.6f)
        ribs.lineTo(centerX + i * 1.7f, centerY - 2.6f)
    }
    drawPath(ribs, GoldShade, alpha = 0.55f, style = strokeInk(0.35f))
}

/** Graceful gently-curved terracotta barrel-tiled roof with gilded lotus finial. */
private fun DrawScope.paintPavilionRoof() {
    val roof =
        Path().apply {
            moveTo(108f, 65.5f)
            lineTo(184f, 65.5f)
            quadraticTo(194f, 77f, 211f, 83.2f)
            lineTo(81f, 83.2f)
            quadraticTo(98f, 77f, 108f, 65.5f)
            close()
        }
    fillAndStroke(roof, vWash(65f, 84f, TerracottaLight, TerracottaShade), TerracottaShade, 0.55f)
    val tileLines = Path()
    for (i in 1..15) {
        val t = i / 16f
        val topX = 108f + t * 76f
        val botX = 83f + t * 126f
        tileLines.moveTo(topX, 66f)
        tileLines.lineTo(botX, 83f)
    }
    drawPath(tileLines, TerracottaShade, alpha = 0.46f, style = strokeInk(0.5f))
    val eaves = Path()
    for (i in 0 until 16) {
        val x = 83f + i * 7.85f
        eaves.addOval(Rect(x + 0.4f, 81.8f, x + 7.2f, 85.4f))
    }
    drawPath(eaves, TerracottaMid)
    drawPath(eaves, TerracottaShade, alpha = 0.65f, style = strokeInk(0.4f))
    drawLine(GoldLight, Offset(108f, 65.5f), Offset(184f, 65.5f), 1.4f, StrokeCap.Round)
    val finial =
        Path().apply { addPointedPetal(Offset(146f, 65.6f), -PI.toFloat() * 0.5f, 6.2f, 2.2f) }
    fillAndStroke(finial, vWash(59f, 66f, GoldLight, GoldMid), GoldShade, 0.4f)
    drawRect(
        vWash(84.2f, 89f, SandstoneLight, SandstoneShade),
        Offset(87f, 84.2f),
        Size(118f, 4.4f),
    )
    drawLine(GoldMid, Offset(87f, 88.8f), Offset(205f, 88.8f), 0.7f)
}

private fun DrawScope.paintPavilionSteps() {
    drawRect(vWash(126f, 134f, SandstoneLight, SandstoneMid), Offset(82f, 126f), Size(128f, 8f))
    drawLine(GoldMid, Offset(82f, 126.2f), Offset(210f, 126.2f), 0.7f)
    drawRect(SandstoneShade, Offset(82f, 133f), Size(128f, 2f), alpha = 0.72f)
    for (step in 0..2) {
        val pad = step * 5f
        val y = 132.5f + step * 3.2f
        val w = 38f + pad * 2f
        drawRect(
            vWash(y, y + 3.4f, SandstoneLight, SandstoneShade),
            Offset(146f - w * 0.5f, y),
            Size(w, 3.4f),
        )
        drawLine(
            SandstoneLine.copy(alpha = 0.55f),
            Offset(146f - w * 0.5f, y + 3.2f),
            Offset(146f + w * 0.5f, y + 3.2f),
            0.5f,
        )
    }
    paintTerraceUrn(Offset(86f, 127f))
    paintTerraceUrn(Offset(206f, 127f))
    paintWhiteEgret(Offset(176f, 134.8f))
}

private fun DrawScope.paintTerraceUrn(base: Offset) {
    val urn =
        Path().apply {
            moveTo(base.x - 3.2f, base.y)
            lineTo(base.x - 2.0f, base.y - 2.8f)
            cubicTo(
                base.x - 5.6f,
                base.y - 5.4f,
                base.x - 5.4f,
                base.y - 10.6f,
                base.x - 3.8f,
                base.y - 12.2f,
            )
            lineTo(base.x + 3.8f, base.y - 12.2f)
            cubicTo(
                base.x + 5.4f,
                base.y - 10.6f,
                base.x + 5.6f,
                base.y - 5.4f,
                base.x + 2.0f,
                base.y - 2.8f,
            )
            lineTo(base.x + 3.2f, base.y)
            close()
        }
    fillAndStroke(
        urn,
        vWash(base.y - 12f, base.y, TerracottaLight, TerracottaShade),
        TerracottaShade,
        0.4f,
    )
    drawRect(TerracottaLight, Offset(base.x - 4.4f, base.y - 13.8f), Size(8.8f, 1.8f))
    val sprigs = Path()
    for (angle in floatArrayOf(-2.5f, -1.9f, -1.2f, -0.6f)) {
        sprigs.addPointedPetal(Offset(base.x, base.y - 13.6f), angle, 7.4f, 1.8f)
    }
    drawPath(sprigs, FoliageMid)
    drawCircle(LotusWhite, 1.4f, Offset(base.x, base.y - 16.4f))
    drawCircle(GoldMid, 0.55f, Offset(base.x, base.y - 16.4f))
}

/** A tiny serene white egret perched by the terrace steps overlooking the pool. */
private fun DrawScope.paintWhiteEgret(feet: Offset) {
    drawOval(SandstoneLine, Offset(feet.x - 4f, feet.y - 0.8f), Size(9f, 2f), alpha = 0.25f)
    drawLine(GoldShade, feet, Offset(feet.x, feet.y - 6f), 0.7f, StrokeCap.Round)
    drawLine(
        GoldShade,
        Offset(feet.x + 1.8f, feet.y),
        Offset(feet.x + 1.2f, feet.y - 5.8f),
        0.65f,
        StrokeCap.Round,
    )
    val body =
        Path().apply {
            moveTo(feet.x - 4.4f, feet.y - 6.6f)
            cubicTo(
                feet.x - 2f,
                feet.y - 11.4f,
                feet.x + 3.6f,
                feet.y - 10.6f,
                feet.x + 4.4f,
                feet.y - 6.8f,
            )
            quadraticTo(feet.x, feet.y - 4.6f, feet.x - 4.4f, feet.y - 6.6f)
            close()
        }
    fillAndStroke(body, vWash(feet.y - 11f, feet.y - 5f, LotusWhite, LotusShadow), LotusLine, 0.4f)
    val neck =
        Path().apply {
            moveTo(feet.x + 1.8f, feet.y - 9.4f)
            cubicTo(
                feet.x + 3.6f,
                feet.y - 12.6f,
                feet.x + 0.6f,
                feet.y - 15.2f,
                feet.x + 2.6f,
                feet.y - 16.4f,
            )
        }
    drawPath(neck, LotusLine.copy(alpha = 0.65f), style = strokeInk(2.6f))
    drawPath(neck, LotusWhite, style = strokeInk(1.8f))
    drawCircle(LotusWhite, 1.5f, Offset(feet.x + 2.8f, feet.y - 16.6f))
    drawCircle(LotusLine, 1.5f, Offset(feet.x + 2.8f, feet.y - 16.6f), 0.55f, strokeInk(0.35f))
    drawLine(
        GoldMid,
        Offset(feet.x + 4.0f, feet.y - 16.6f),
        Offset(feet.x + 7.4f, feet.y - 16.0f),
        0.7f,
        StrokeCap.Round,
    )
}

/** Graceful terracotta-and-sandstone arched colonnade pavilion on the lotus terrace. */
private fun DrawScope.paintResortPavilion() {
    val wall =
        Brush.horizontalGradient(
            listOf(SandstoneShade, SandstoneLight, SandstoneMid, SandstoneLight, SandstoneShade),
            startX = 90f,
            endX = 202f,
        )
    drawRect(wall, Offset(91f, 88f), Size(110f, 38f))
    drawRect(
        vWash(88f, 97f, SandstoneShade.copy(alpha = 0.42f), Color.Transparent),
        Offset(91f, 88f),
        Size(110f, 9f),
    )
    paintColonnadeArch(146f, 94f, 15.5f, 109.5f, 126f, isCenter = true)
    paintColonnadeArch(112.5f, 99f, 10.5f, 109.5f, 126f, isCenter = false)
    paintColonnadeArch(179.5f, 99f, 10.5f, 109.5f, 126f, isCenter = false)
    drawRect(
        SandstoneLine.copy(alpha = 0.35f),
        Offset(91f, 88f),
        Size(110f, 38f),
        style = strokeInk(0.45f),
    )
    paintPavilionRoof()
    paintPavilionSteps()
}

/** Serene peacock-emerald reflection pool bleeding past the vignette so no hard wall appears. */
private fun DrawScope.paintLotusPool() {
    val pool =
        Path().apply {
            moveTo(-6f, 146f)
            cubicTo(48f, 136f, 98f, 139f, 146f, 140f)
            cubicTo(194f, 139f, 244f, 136f, 298f, 146f)
            lineTo(298f, 234f)
            lineTo(-6f, 234f)
            close()
        }
    drawPath(
        pool,
        Brush.verticalGradient(
            0f to PoolLight,
            0.34f to PoolMid,
            0.72f to PoolEmerald,
            1f to PoolDeep,
            startY = 138f,
            endY = 228f,
        ),
    )
    val bank =
        Path().apply {
            moveTo(-2f, 145.5f)
            cubicTo(52f, 136f, 88f, 139f, 114f, 139.5f)
            moveTo(178f, 139.5f)
            cubicTo(204f, 139f, 240f, 136f, 294f, 145.5f)
        }
    drawPath(bank, GoldLight, alpha = 0.45f, style = strokeInk(1.1f))
    paintPoolReflections()
}

private fun DrawScope.paintPoolReflections() {
    val shimmer =
        Brush.radialGradient(
            0f to SkyCream.copy(alpha = 0.48f),
            0.5f to SkyPeach.copy(alpha = 0.24f),
            1f to Color.Transparent,
            center = Offset(146f, 166f),
            radius = 52f,
        )
    withTransform({ scale(0.75f, 1.3f, Offset(146f, 166f)) }) {
        drawCircle(shimmer, 52f, Offset(146f, 166f))
    }
    val random = Random(VACATION_SEED + 2)
    val goldRipples = Path()
    val mintRipples = Path()
    for (i in 0 until 26) {
        val t = i / 25f
        val y = 144f + t * 68f
        val spread = 16f + t * 34f
        val x = 146f + (random.nextFloat() - 0.5f) * spread * 2.2f
        val len = 8f + random.nextFloat() * (14f + t * 14f)
        val path = if (i % 3 == 0) goldRipples else mintRipples
        path.moveTo(x - len * 0.5f, y)
        path.lineTo(x + len * 0.5f, y)
    }
    drawPath(goldRipples, GoldLight, alpha = 0.42f, style = strokeInk(0.85f))
    drawPath(mintRipples, SkyCream, alpha = 0.22f, style = strokeInk(0.55f))
}

/** One floating notched lily pad with delicate radial leaf veins. */
private fun DrawScope.paintLilyPad(
    center: Offset,
    radiusX: Float,
    radiusY: Float,
    notchDeg: Float,
    shade: Float,
) {
    val pad =
        Path().apply {
            addArc(
                Rect(
                    center.x - radiusX,
                    center.y - radiusY,
                    center.x + radiusX,
                    center.y + radiusY,
                ),
                startAngleDegrees = notchDeg + 18f,
                sweepAngleDegrees = 324f,
            )
            lineTo(center.x, center.y)
            close()
        }
    drawOval(
        PoolDeep,
        Offset(center.x - radiusX + 1f, center.y - radiusY + 2f),
        Size(radiusX * 2f, radiusY * 2f),
        alpha = 0.34f,
    )
    fillAndStroke(
        pad,
        Brush.radialGradient(
            0f to lerp(FoliageMid, FoliageLight, 0.45f + shade * 0.25f),
            1f to lerp(FoliageDeep, FoliageJade, 0.55f),
            center = Offset(center.x - radiusX * 0.2f, center.y - radiusY * 0.2f),
            radius = radiusX * 1.2f,
        ),
        FoliageInk.copy(alpha = 0.55f),
        width = 0.45f,
    )
    val veins = Path()
    for (i in 0 until 7) {
        val a = (notchDeg + 46f + i * 44f) * DEG
        veins.moveTo(center.x, center.y)
        veins.lineTo(center.x + cos(a) * radiusX * 0.78f, center.y + sin(a) * radiusY * 0.78f)
    }
    drawPath(veins, FoliageLight, alpha = 0.34f, style = strokeInk(0.38f))
}

/** A layered painterly white lotus blossom with warm shadow outer petals and golden heart. */
private fun DrawScope.paintLotusBlossom(center: Offset, radius: Float, tiltDeg: Float = 0f) {
    withTransform({
        translate(center.x, center.y)
        rotate(tiltDeg, Offset.Zero)
    }) {
        drawOval(
            PoolDeep,
            Offset(-radius * 0.9f, radius * 0.08f),
            Size(radius * 1.8f, radius * 0.55f),
            alpha = 0.28f,
        )
        paintLotusRing(
            floatArrayOf(-2.85f, -2.35f, -1.57f, -0.78f, -0.28f),
            radius * 1.05f,
            radius * 0.30f,
            LotusShadow,
            LotusIvory,
        )
        paintLotusRing(
            floatArrayOf(-2.55f, -1.98f, -1.16f, -0.58f),
            radius * 0.88f,
            radius * 0.28f,
            LotusBlush,
            LotusWhite,
        )
        paintLotusRing(
            floatArrayOf(-2.22f, -1.57f, -0.92f),
            radius * 0.68f,
            radius * 0.25f,
            LotusIvory,
            LotusWhite,
        )
        drawCircle(
            Brush.radialGradient(
                listOf(LotusHeartGold, LotusHeartDeep.copy(alpha = 0.85f)),
                center = Offset(0f, -radius * 0.14f),
                radius = radius * 0.30f,
            ),
            radius = radius * 0.26f,
            center = Offset(0f, -radius * 0.14f),
        )
        for (i in -3..3) {
            val sx = i * radius * 0.08f
            val sy = -radius * (0.20f + (1f - abs(i) / 4f) * 0.14f)
            drawCircle(LotusWhite, radius * 0.045f, Offset(sx, sy), alpha = 0.85f)
        }
    }
}

private fun DrawScope.paintLotusRing(
    angles: FloatArray,
    length: Float,
    halfWidth: Float,
    baseColor: Color,
    tipColor: Color,
) {
    for (angle in angles) {
        val petal = Path().apply { addPointedPetal(Offset.Zero, angle, length, halfWidth) }
        val tip = Offset(cos(angle) * length, sin(angle) * length)
        fillAndStroke(
            petal,
            Brush.linearGradient(listOf(baseColor, tipColor), start = Offset.Zero, end = tip),
            LotusLine.copy(alpha = 0.60f),
            width = 0.38f,
        )
    }
}

private fun DrawScope.paintLotusBud(base: Offset, angleDeg: Float, length: Float) {
    val stem =
        Path().apply {
            moveTo(base.x - 1.4f, base.y + 12f)
            quadraticTo(base.x - 2f, base.y + 5f, base.x, base.y)
        }
    drawPath(stem, FoliageJade, style = strokeInk(1.1f))
    withTransform({
        translate(base.x, base.y)
        rotate(angleDeg, Offset.Zero)
    }) {
        val outer =
            Path().apply {
                addPointedPetal(Offset.Zero, -PI.toFloat() * 0.5f, length, length * 0.34f)
            }
        fillAndStroke(
            outer,
            vWash(-length, 0f, LotusWhite, LotusBlush),
            LotusLine.copy(alpha = 0.6f),
            0.38f,
        )
        val inner =
            Path().apply {
                addPointedPetal(Offset.Zero, -PI.toFloat() * 0.5f, length * 0.78f, length * 0.22f)
            }
        drawPath(inner, vWash(-length, 0f, LotusWhite, LotusIvory))
    }
}

private fun DrawScope.paintPondLotuses() {
    paintLilyPad(Offset(72f, 170f), 21f, 8.2f, 20f, 0.2f)
    paintLilyPad(Offset(108f, 188f), 24f, 9.2f, -35f, 0.5f)
    paintLilyPad(Offset(192f, 172f), 22f, 8.4f, 155f, 0.3f)
    paintLilyPad(Offset(224f, 192f), 25f, 9.5f, 130f, 0.6f)
    paintLilyPad(Offset(148f, 204f), 20f, 7.6f, 65f, 0.4f)
    paintLilyPad(Offset(76f, 204f), 19f, 7.2f, -20f, 0.1f)
    paintLotusBud(Offset(86f, 162f), -12f, 9.5f)
    paintLotusBud(Offset(212f, 166f), 14f, 10.2f)
    paintLotusBlossom(Offset(74f, 168f), 11.2f, -4f)
    paintLotusBlossom(Offset(112f, 186f), 13.6f, 3f)
    paintLotusBlossom(Offset(190f, 170f), 11.8f, 5f)
    paintLotusBlossom(Offset(220f, 190f), 14.0f, -4f)
    paintLotusBlossom(Offset(152f, 202f), 10.6f, 2f)
}

private fun DrawScope.paintBroadLeaf(base: Offset, angle: Float, length: Float, tint: Float) {
    val leaf = Path().apply { addPointedPetal(base, angle, length, length * 0.25f) }
    val fill = lerp(FoliageDeep, FoliageLight, tint)
    fillAndStroke(
        leaf,
        vWash(base.y - length, base.y, fill, FoliageDeep),
        FoliageInk.copy(alpha = 0.5f),
        0.4f,
    )
    val midrib =
        Path().apply {
            val ux = cos(angle)
            val uy = sin(angle)
            val nx = -uy
            val ny = ux
            moveTo(base.x, base.y)
            lineTo(base.x + ux * length * 0.90f, base.y + uy * length * 0.90f)
            for (k in 1..4) {
                val t = 0.20f + k * 0.15f
                val reach = length * 0.16f * sin(PI.toFloat() * t)
                val px = base.x + ux * length * t
                val py = base.y + uy * length * t
                moveTo(px, py)
                lineTo(px + ux * reach * 0.7f + nx * reach, py + uy * reach * 0.7f + ny * reach)
                moveTo(px, py)
                lineTo(px + ux * reach * 0.7f - nx * reach, py + uy * reach * 0.7f - ny * reach)
            }
        }
    drawPath(midrib, FoliageLight, alpha = 0.36f, style = strokeInk(0.4f))
}

/** Lush veined tropical leaves and arching corner palm fronds framing the reflection pool. */
private fun DrawScope.paintForegroundBotanicals() {
    paintBroadLeaf(Offset(28f, 212f), -1.32f, 44f, 0.50f)
    paintBroadLeaf(Offset(22f, 216f), -0.92f, 40f, 0.34f)
    paintBroadLeaf(Offset(32f, 220f), -0.48f, 34f, 0.62f)
    paintPalmFrond(
        Offset(16f, 206f),
        Offset(32f, 166f),
        Offset(62f, 148f),
        leafletLength = 10.5f,
        color = FoliageJade,
        highlight = FoliageLight,
        alpha = 0.88f,
    )
    paintBroadLeaf(Offset(264f, 212f), -1.82f, 44f, 0.50f)
    paintBroadLeaf(Offset(270f, 216f), -2.22f, 40f, 0.34f)
    paintBroadLeaf(Offset(260f, 220f), -2.66f, 34f, 0.62f)
    paintPalmFrond(
        Offset(276f, 206f),
        Offset(260f, 166f),
        Offset(230f, 148f),
        leafletLength = 10.5f,
        color = FoliageJade,
        highlight = FoliageLight,
        alpha = 0.88f,
    )
    paintLotusBlossom(Offset(42f, 206f), 11.4f, -8f)
    paintLotusBlossom(Offset(250f, 208f), 11.8f, 7f)
}

/** Delicate golden butterfly accents floating in open sunlit sky. */
private fun DrawScope.paintGildedButterfly(at: Offset, tiltDeg: Float, scale: Float) {
    withTransform({
        translate(at.x, at.y)
        rotate(tiltDeg, Offset.Zero)
        scale(scale, scale, Offset.Zero)
    }) {
        val wings = Path()
        for (side in intArrayOf(-1, 1)) {
            wings.addPointedPetal(Offset.Zero, -PI.toFloat() * 0.5f + side * 0.85f, 6.4f, 2.5f)
            wings.addPointedPetal(Offset.Zero, -PI.toFloat() * 0.5f + side * 1.9f, 4.4f, 1.9f)
        }
        fillAndStroke(wings, vWash(-6f, 3f, LotusWhite, GoldLight), GoldShade, 0.35f)
        drawLine(GoldShade, Offset(0f, -2.2f), Offset(0f, 2.4f), 0.7f, StrokeCap.Round)
    }
}

internal fun DrawScope.paintVacationResort() {
    paintResortSky()
    paintCanopyBackdrop()
    paintMidgroundPalms()
    paintLotusPool()
    vignette(Offset(146f, 128f), Size(146f, 106f), solid = 0.62f)
    paintResortPavilion()
    paintPondLotuses()
    paintForegroundBotanicals()
    paintGildedButterfly(Offset(102f, 44f), -18f, 0.90f)
    paintGildedButterfly(Offset(194f, 40f), 22f, 0.82f)
}

/**
 * A serene resort pavilion, curving palms, and emerald lotus reflection pool in the tab drawer's
 * free space, painted once per size. See [DrawerStillScene].
 */
@Composable
internal fun VacationDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        paintedDrawerScene(scene, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
            paintVacationResort()
        }
    }
}
