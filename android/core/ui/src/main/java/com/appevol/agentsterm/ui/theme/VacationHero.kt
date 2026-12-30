package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Vacation theme's Connect hero: a sunlit sandstone resort archway framing golden sunrise
 * palms, flanked by gilded filigree scrollwork, lush emerald-jade lily pads, broad tropical
 * leaves, and layered creamy-ivory lotus blossoms. Static brushwork is baked once per size into
 * an ImageBitmap; only subtle floating golden pollen motes animate inside the draw phase.
 */

private const val MOTE_FPS = 30f
private const val SCENE_W = 100f
private const val SCENE_H = 100f
private const val SCENE_MAX_WIDTH_FRAC = 0.35f
private const val ARCH_CX = 54f
private const val ARCH_SPRING_Y = 39f
private const val ARCH_INNER_R = 23.2f
private const val FLOOR_Y = 81.5f
private const val FOLIAGE_SEED = 2026

// Palette sampled from expected_golden_themes/vacation/01_connect.jpg.
private val HeroHaloWarm = Color(0xFFEBD3AE)
private val HeroHaloSoft = Color(0xFFF4E6CC)
private val HeroSkyCore = Color(0xFFFFF4CC)
private val HeroSkyGold = Color(0xFFF9E1A7)
private val HeroSkyApricot = Color(0xFFEFBF80)
private val HeroSkyPeach = Color(0xFFE1A064)
private val HeroSkyRay = Color(0xFFFFF9E0)
private val HeroStoneLight = Color(0xFFFAE8C5)
private val HeroStoneMid = Color(0xFFE8CD9F)
private val HeroStoneShade = Color(0xFFC99F6A)
private val HeroStoneDeep = Color(0xFFA67B49)
private val HeroStoneInk = Color(0xFF8A6538)
private val HeroGoldLight = Color(0xFFF4DCA0)
private val HeroGoldMid = Color(0xFFD2A14E)
private val HeroGoldDeep = Color(0xFF9F7538)
private val HeroPalmFar = Color(0xFFD99D5F)
private val HeroPalmFarDeep = Color(0xFFC7844B)
private val HeroPalmDark = Color(0xFF637647)
private val HeroPalmMid = Color(0xFF88975E)
private val HeroPalmLight = Color(0xFFB3B87B)
private val HeroPalmBark = Color(0xFF98734A)
private val HeroPalmBarkLight = Color(0xFFC59E6B)
private val HeroShadowEmerald = Color(0xFF3A5B4C)
private val HeroPadDeep = Color(0xFF3E6354)
private val HeroPadMid = Color(0xFF6E8E6F)
private val HeroPadLight = Color(0xFF9CB28C)
private val HeroPadVein = Color(0xFFC9D4B2)
private val HeroLeafDark = Color(0xFF637A4D)
private val HeroLeafMid = Color(0xFF899D66)
private val HeroLeafLight = Color(0xFFB7C088)
private val HeroLeafLine = Color(0xFF495E3C)
private val HeroLotusTip = Color(0xFFFFFBF2)
private val HeroLotusBody = Color(0xFFF4E8D0)
private val HeroLotusShade = Color(0xFFD4B990)
private val HeroLotusFold = Color(0xFFB2956C)
private val HeroLotusInk = Color(0xFF9A805B)
private val HeroStamenCore = Color(0xFFD69A32)
private val HeroStamenBright = Color(0xFFF4CC66)
private val HeroStamenDeep = Color(0xFF9C6D24)

private data class FrondSpec(
    val start: Offset,
    val ctrl: Offset,
    val tip: Offset,
    val width: Float,
    val leaflets: Int,
    val color: Color,
    val tipColor: Color,
    val alpha: Float = 1f,
)

private data class LotusSpec(
    val center: Offset,
    val radius: Float,
    val tiltDeg: Float,
    val squashY: Float,
    val open: Boolean,
    val stemTo: Offset,
)

private data class MoteSpec(
    val x: Float,
    val y: Float,
    val r: Float,
    val speed: Float,
    val sway: Float,
    val phase: Float,
)

private val SunMotes =
    arrayOf(
        MoteSpec(42f, 34f, 0.52f, 0.14f, 1.3f, 0.0f),
        MoteSpec(53f, 56f, 0.62f, 0.11f, 1.8f, 0.22f),
        MoteSpec(46f, 68f, 0.45f, 0.16f, 1.1f, 0.41f),
        MoteSpec(60f, 44f, 0.50f, 0.12f, 1.5f, 0.63f),
        MoteSpec(57f, 62f, 0.40f, 0.18f, 0.9f, 0.78f),
        MoteSpec(49f, 26f, 0.42f, 0.13f, 1.2f, 0.91f),
    )

private fun roundStroke(width: Float) =
    Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun archPath(radius: Float, bottomY: Float = 88f, closed: Boolean = false): Path =
    Path().apply {
        moveTo(ARCH_CX - radius, bottomY)
        lineTo(ARCH_CX - radius, ARCH_SPRING_Y)
        arcTo(Rect(Offset(ARCH_CX, ARCH_SPRING_Y), radius), 180f, 180f, false)
        lineTo(ARCH_CX + radius, bottomY)
        if (closed) close()
    }

private fun quadPoint(a: Offset, c: Offset, b: Offset, t: Float): Offset {
    val u = 1f - t
    return Offset(
        u * u * a.x + 2f * u * t * c.x + t * t * b.x,
        u * u * a.y + 2f * u * t * c.y + t * t * b.y,
    )
}

private fun quadTangent(a: Offset, c: Offset, b: Offset, t: Float): Offset =
    Offset(
        2f * (1f - t) * (c.x - a.x) + 2f * t * (b.x - c.x),
        2f * (1f - t) * (c.y - a.y) + 2f * t * (b.y - c.y),
    )

private fun Path.addPointedBlade(base: Offset, dx: Float, dy: Float, len: Float, w: Float) {
    val norm = hypot(dx, dy).coerceAtLeast(0.001f)
    val ux = dx / norm
    val uy = dy / norm
    val tx = base.x + ux * len
    val ty = base.y + uy * len
    moveTo(base.x, base.y)
    quadraticTo(base.x + ux * len * 0.42f - uy * w, base.y + uy * len * 0.42f + ux * w, tx, ty)
    quadraticTo(
        base.x + ux * len * 0.46f + uy * w * 0.72f,
        base.y + uy * len * 0.46f - ux * w * 0.72f,
        base.x,
        base.y,
    )
    close()
}

private fun Path.addCuppedShape(origin: Offset, angle: Float, len: Float, hw: Float, bulge: Float) {
    val ux = cos(angle)
    val uy = sin(angle)
    val px = -uy
    val py = ux
    val tx = origin.x + ux * len
    val ty = origin.y + uy * len
    moveTo(origin.x, origin.y)
    cubicTo(
        origin.x + ux * len * 0.27f + px * hw * bulge,
        origin.y + uy * len * 0.27f + py * hw * bulge,
        origin.x + ux * len * 0.70f + px * hw * 0.85f,
        origin.y + uy * len * 0.70f + py * hw * 0.85f,
        tx,
        ty,
    )
    cubicTo(
        origin.x + ux * len * 0.70f - px * hw * 0.85f,
        origin.y + uy * len * 0.70f - py * hw * 0.85f,
        origin.x + ux * len * 0.27f - px * hw * bulge,
        origin.y + uy * len * 0.27f - py * hw * bulge,
        origin.x,
        origin.y,
    )
    close()
}

private fun DrawScope.softGlow(center: Offset, radius: Float, color: Color, mid: Float = 0.5f) {
    drawCircle(
        Brush.radialGradient(
            0f to color,
            mid to color.copy(alpha = color.alpha * 0.48f),
            1f to Color.Transparent,
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
}

/** Soft watercolor wash behind the arch, feathering seamlessly into card alabaster. */
private fun DrawScope.paintWatercolorHalo() {
    softGlow(Offset(55f, 44f), 46f, HeroHaloWarm.copy(alpha = 0.24f), 0.58f)
    softGlow(Offset(32f, 34f), 26f, HeroHaloSoft.copy(alpha = 0.34f), 0.58f)
    softGlow(Offset(79f, 25f), 28f, HeroHaloWarm.copy(alpha = 0.30f), 0.58f)
    softGlow(Offset(86f, 58f), 26f, HeroHaloWarm.copy(alpha = 0.36f), 0.58f)
    softGlow(Offset(28f, 70f), 22f, HeroHaloSoft.copy(alpha = 0.28f), 0.58f)
    softGlow(Offset(92f, 84f), 24f, HeroShadowEmerald.copy(alpha = 0.16f), 0.58f)
    // Recessed emerald shadow pocket behind right lotuses so creamy petals pop cleanly.
    softGlow(Offset(89f, 76f), 22f, HeroShadowEmerald.copy(alpha = 0.42f), 0.55f)
}

/** Luminous sunrise sky, gossamer light beams, misty clouds, and layered palms inside the arch. */
private fun DrawScope.paintArchVista() {
    clipPath(archPath(ARCH_INNER_R, FLOOR_Y + 4f, closed = true)) {
        drawRect(
            Brush.verticalGradient(
                0f to HeroSkyApricot,
                0.36f to HeroSkyGold,
                0.68f to HeroSkyCore,
                1f to HeroSkyPeach,
                startY = 14f,
                endY = FLOOR_Y + 3f,
            ),
            topLeft = Offset(ARCH_CX - ARCH_INNER_R - 1f, 14f),
            size = Size(ARCH_INNER_R * 2f + 2f, FLOOR_Y - 10f),
        )
        softGlow(Offset(ARCH_CX - 1f, 53f), 27f, HeroSkyCore, 0.48f)
        paintAtmosphereCloudsAndRays()
        paintDistantPalms()
        paintHeroPalm()
        paintLowerArchPalms()
        drawRect(
            Brush.verticalGradient(
                listOf(Color.Transparent, HeroSkyGold.copy(0.46f), HeroSkyPeach.copy(0.26f)),
                startY = 67f,
                endY = FLOOR_Y + 2f,
            ),
            topLeft = Offset(ARCH_CX - ARCH_INNER_R, 67f),
            size = Size(ARCH_INNER_R * 2f, FLOOR_Y - 64f),
        )
    }
}

private fun DrawScope.paintAtmosphereCloudsAndRays() {
    val puffs =
        arrayOf(
            Offset(39f, 24f) to 9.5f,
            Offset(46f, 20f) to 7.8f,
            Offset(67f, 26f) to 8.4f,
            Offset(63f, 67f) to 11.2f,
            Offset(72f, 61f) to 9.0f,
            Offset(40f, 60f) to 8.5f,
        )
    for ((center, radius) in puffs) softGlow(center, radius, HeroSkyApricot.copy(alpha = 0.34f))
    for (i in 0 until 4) {
        val sx = 46f + i * 3.8f
        val beam =
            Path().apply {
                moveTo(sx, 17f)
                lineTo(sx + 2.6f, 17f)
                lineTo(sx + 12f + i * 2f, FLOOR_Y + 2f)
                lineTo(sx + 4.5f + i * 2f, FLOOR_Y + 2f)
                close()
            }
        val rayBrush =
            Brush.verticalGradient(
                listOf(Color.Transparent, HeroSkyRay.copy(0.22f), Color.Transparent),
                startY = 17f,
                endY = FLOOR_Y,
            )
        drawPath(beam, rayBrush)
    }
}

private fun DrawScope.paintPalmFrond(spec: FrondSpec) {
    val stem =
        Path().apply {
            moveTo(spec.start.x, spec.start.y)
            quadraticTo(spec.ctrl.x, spec.ctrl.y, spec.tip.x, spec.tip.y)
        }
    drawPath(stem, spec.color.copy(alpha = spec.alpha * 0.9f), style = roundStroke(0.55f))
    val blades = Path()
    for (i in 1..spec.leaflets) {
        val t = i / (spec.leaflets + 1f)
        val pt = quadPoint(spec.start, spec.ctrl, spec.tip, t)
        val tan = quadTangent(spec.start, spec.ctrl, spec.tip, t)
        val len = spec.width * (0.42f + 0.65f * sin(PI.toFloat() * (0.12f + t * 0.82f)))
        val baseAngle = atan2(tan.y, tan.x)
        for (side in intArrayOf(-1, 1)) {
            val spread = if (side == 1) 0.95f else -0.78f
            val a = baseAngle + spread * (1f - t * 0.32f) + 0.12f
            blades.addPointedBlade(pt, cos(a), sin(a), len, len * 0.105f)
        }
    }
    drawPath(
        blades,
        Brush.linearGradient(
            listOf(spec.color.copy(spec.alpha), spec.tipColor.copy(spec.alpha)),
            start = spec.start,
            end = spec.tip,
        ),
    )
}

private fun DrawScope.paintDistantPalms() {
    val crown = Offset(39f, 34f)
    val trunk =
        Path().apply {
            moveTo(31f, 64f)
            quadraticTo(35f, 48f, crown.x, crown.y)
        }
    drawPath(trunk, HeroPalmFarDeep.copy(alpha = 0.55f), style = roundStroke(1.9f))
    val rays =
        arrayOf(
            Offset(30f, 31f),
            Offset(31f, 25f),
            Offset(37f, 21f),
            Offset(44f, 23f),
            Offset(48f, 30f),
            Offset(47f, 37f),
            Offset(41f, 41f),
            Offset(32f, 39f),
        )
    for (tip in rays) {
        val ctrl = Offset((crown.x + tip.x) * 0.5f, minOf(crown.y, tip.y) - 3.6f)
        paintPalmFrond(FrondSpec(crown, ctrl, tip, 4.6f, 11, HeroPalmFarDeep, HeroPalmFar, 0.62f))
    }
}

private val HeroPalmCrown = Offset(67.5f, 27.5f)
private val HeroPalmFronds =
    arrayOf(
        FrondSpec(
            HeroPalmCrown,
            Offset(58f, 18f),
            Offset(51f, 25f),
            6.1f,
            14,
            HeroPalmDark,
            HeroPalmLight,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(56f, 24f),
            Offset(49f, 36f),
            6.5f,
            15,
            HeroPalmMid,
            HeroPalmLight,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(60f, 32f),
            Offset(54f, 45f),
            5.6f,
            13,
            HeroPalmDark,
            HeroPalmMid,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(65f, 19f),
            Offset(61f, 16f),
            5.4f,
            12,
            HeroPalmMid,
            HeroPalmLight,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(70f, 19f),
            Offset(76f, 21f),
            5.8f,
            13,
            HeroPalmDark,
            HeroPalmMid,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(73f, 25f),
            Offset(80f, 33f),
            6.2f,
            14,
            HeroPalmDark,
            HeroPalmMid,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(71f, 33f),
            Offset(77f, 44f),
            5.6f,
            13,
            HeroPalmMid,
            HeroPalmLight,
        ),
        FrondSpec(
            HeroPalmCrown,
            Offset(63f, 25f),
            Offset(56f, 28f),
            4.6f,
            11,
            HeroPalmLight,
            HeroSkyGold,
            0.72f,
        ),
    )

private fun DrawScope.paintHeroPalm() {
    val trunk =
        Path().apply {
            moveTo(74.5f, 70f)
            quadraticTo(72.5f, 47f, HeroPalmCrown.x, HeroPalmCrown.y)
            lineTo(HeroPalmCrown.x + 1.5f, HeroPalmCrown.y)
            quadraticTo(74.8f, 47f, 77.2f, 70f)
            close()
        }
    drawPath(trunk, Brush.horizontalGradient(listOf(HeroPalmBark, HeroPalmBarkLight), 67f, 77f))
    val rings = Path()
    for (i in 1..14) {
        val p = quadPoint(Offset(75.8f, 70f), Offset(73.6f, 47f), Offset(68.2f, 27.5f), i / 15f)
        rings.moveTo(p.x - 1.1f, p.y + 0.2f)
        rings.lineTo(p.x + 1.1f, p.y - 0.1f)
    }
    drawPath(rings, HeroStoneInk.copy(alpha = 0.34f), style = roundStroke(0.35f))
    for (pt in arrayOf(Offset(66.8f, 29.2f), Offset(68.4f, 29.6f), Offset(67.6f, 30.8f))) {
        drawCircle(HeroPalmBark, 1.0f, pt)
    }
    for (frond in HeroPalmFronds) paintPalmFrond(frond)
}

private fun DrawScope.paintLowerArchPalms() {
    val leftBase = Offset(33.5f, 77f)
    val leftTips =
        arrayOf(
            Offset(33f, 48f),
            Offset(39f, 49f),
            Offset(46f, 52f),
            Offset(50f, 60f),
            Offset(48f, 68f),
            Offset(44f, 74f),
            Offset(36f, 61f),
        )
    leftTips.forEachIndexed { i, tip ->
        val c = Offset((leftBase.x + tip.x) * 0.48f, tip.y - 2f + i * 0.8f)
        val col = if (i % 2 == 0) HeroPalmDark else HeroPalmMid
        paintPalmFrond(FrondSpec(leftBase, c, tip, 4.5f, 11, col, HeroPalmLight))
    }
    val rightBase = Offset(72f, 80f)
    val rightTips = arrayOf(Offset(60f, 61f), Offset(57f, 68f), Offset(63f, 57f), Offset(68f, 62f))
    rightTips.forEachIndexed { i, tip ->
        val c = Offset((rightBase.x + tip.x) * 0.5f, tip.y - 2f)
        val col = if (i % 2 == 0) HeroPalmDark else HeroPalmMid
        paintPalmFrond(FrondSpec(rightBase, c, tip, 4.1f, 10, col, HeroPalmLight))
    }
}

/** Perspective flagstone terrace floor and three sunlit veranda steps below the archway. */
private fun DrawScope.paintVerandaSteps() {
    val terrace =
        Path().apply {
            moveTo(29f, FLOOR_Y)
            lineTo(79f, FLOOR_Y)
            lineTo(83f, 89.5f)
            lineTo(25f, 89.5f)
            close()
        }
    val floorBrush =
        Brush.verticalGradient(
            listOf(HeroStoneShade.copy(0.72f), HeroStoneLight, HeroStoneMid),
            FLOOR_Y,
            89.5f,
        )
    drawPath(terrace, floorBrush)
    drawOval(
        Brush.radialGradient(
            listOf(HeroSkyCore.copy(0.55f), Color.Transparent),
            Offset(ARCH_CX, 85f),
            19f,
        ),
        topLeft = Offset(ARCH_CX - 19f, 80.5f),
        size = Size(38f, 9f),
    )
    val joints = Path()
    for (i in 1..4) {
        val t = i / 5f
        val y = FLOOR_Y + t * 8f
        joints.moveTo(29f - t * 4f, y)
        joints.lineTo(79f + t * 4f, y)
    }
    for (col in -3..3) {
        joints.moveTo(ARCH_CX + col * 6.4f, FLOOR_Y)
        joints.lineTo(ARCH_CX + col * 8.2f, 89.5f)
    }
    drawPath(joints, HeroStoneInk.copy(alpha = 0.24f), style = roundStroke(0.32f))
    paintStepRisers()
}

private fun DrawScope.paintStepRisers() {
    val steps =
        arrayOf(Triple(89.5f, 2.2f, 1.3f), Triple(93.0f, 2.4f, 1.5f), Triple(96.9f, 3.1f, 0f))
    steps.forEachIndexed { idx, (topY, treadH, riserH) ->
        val inset = 22f - idx * 2.5f
        val rect = Rect(inset, topY, 108f - inset, topY + treadH)
        drawRect(
            Brush.verticalGradient(listOf(HeroStoneLight, HeroStoneMid), rect.top, rect.bottom),
            rect.topLeft,
            rect.size,
        )
        drawLine(HeroSkyCore.copy(0.72f), rect.topLeft, Offset(rect.right, rect.top), 0.55f)
        if (riserH > 0f) {
            val riserBrush =
                Brush.verticalGradient(
                    listOf(HeroStoneShade, HeroStoneDeep),
                    rect.bottom,
                    rect.bottom + riserH,
                )
            drawRect(riserBrush, Offset(rect.left, rect.bottom), Size(rect.width, riserH))
            drawLine(
                HeroStoneInk.copy(0.42f),
                Offset(rect.left, rect.bottom),
                Offset(rect.right, rect.bottom),
                0.35f,
            )
        }
    }
}

/** Classical sandstone columns, stepped semicircular arch moulding, and carved keystone shell. */
private fun DrawScope.paintSandstoneArch() {
    drawPath(
        archPath(ARCH_INNER_R + 1.4f, 88.5f),
        HeroStoneDeep.copy(0.85f),
        style = roundStroke(2.7f),
    )
    drawPath(archPath(ARCH_INNER_R + 0.6f, 88.5f), HeroStoneShade, style = roundStroke(1.3f))
    for (side in intArrayOf(-1, 1)) {
        val xLeft = if (side == -1) ARCH_CX - 30.8f else ARCH_CX + 23.6f
        val width = 7.2f
        val stops =
            if (side == -1) listOf(HeroStoneLight, HeroStoneMid, HeroStoneShade)
            else listOf(HeroStoneShade, HeroStoneMid, HeroStoneLight)
        drawRect(
            Brush.horizontalGradient(stops, xLeft, xLeft + width),
            Offset(xLeft, ARCH_SPRING_Y + 2f),
            Size(width, 47.5f),
        )
        for (flute in 1..2) {
            val fx = xLeft + flute * (width / 3f)
            drawLine(
                HeroStoneInk.copy(0.25f),
                Offset(fx, ARCH_SPRING_Y + 3.5f),
                Offset(fx, 86f),
                0.3f,
            )
        }
        drawRect(
            HeroStoneInk.copy(0.45f),
            Offset(xLeft, ARCH_SPRING_Y + 2f),
            Size(width, 47.5f),
            style = roundStroke(0.35f),
        )
        paintColumnCapital(xLeft - 1.2f, ARCH_SPRING_Y - 1.6f, width + 2.4f)
    }
    val rings =
        arrayOf(
            Triple(30.4f, 2.2f, HeroStoneInk.copy(0.48f)),
            Triple(28.5f, 3.8f, HeroStoneMid),
            Triple(28.2f, 2.2f, HeroStoneLight),
            Triple(26.1f, 2.0f, HeroStoneShade),
            Triple(24.7f, 1.4f, HeroStoneLight),
            Triple(23.5f, 0.7f, HeroStoneInk.copy(0.56f)),
        )
    for ((radius, strokeW, color) in rings) {
        drawPath(archPath(radius, ARCH_SPRING_Y + 1f), color, style = roundStroke(strokeW))
    }
    val ticks = Path()
    for (i in 1..9) {
        if (i == 5) continue
        val a = PI.toFloat() + i * (PI.toFloat() / 10f)
        ticks.moveTo(ARCH_CX + cos(a) * 24.4f, ARCH_SPRING_Y + sin(a) * 24.4f)
        ticks.lineTo(ARCH_CX + cos(a) * 29.8f, ARCH_SPRING_Y + sin(a) * 29.8f)
    }
    drawPath(ticks, HeroStoneInk.copy(0.22f), style = roundStroke(0.3f))
    paintKeystoneShell()
}

private fun DrawScope.paintColumnCapital(x: Float, y: Float, w: Float) {
    val bands =
        arrayOf(
            Triple(0f, 1.4f, HeroStoneLight),
            Triple(1.4f, 1.5f, HeroStoneShade),
            Triple(2.9f, 1.1f, HeroStoneMid),
        )
    for ((dy, h, color) in bands) {
        val inset = dy * 0.34f
        drawRect(color, Offset(x + inset, y + dy), Size(w - inset * 2f, h))
        drawRect(
            HeroStoneInk.copy(0.48f),
            Offset(x + inset, y + dy),
            Size(w - inset * 2f, h),
            style = roundStroke(0.32f),
        )
    }
}

private fun DrawScope.paintKeystoneShell() {
    val cx = ARCH_CX
    val shell =
        Path().apply {
            moveTo(cx - 4.7f, 8.2f)
            cubicTo(cx - 2.6f, 5.2f, cx + 2.6f, 5.2f, cx + 4.7f, 8.2f)
            lineTo(cx + 3.0f, 16.0f)
            quadraticTo(cx, 17.2f, cx - 3.0f, 16.0f)
            close()
        }
    drawPath(
        shell,
        Brush.verticalGradient(listOf(HeroStoneLight, HeroStoneMid, HeroStoneShade), 5.5f, 17f),
    )
    val flutes = Path()
    for (i in -2..2) {
        flutes.moveTo(cx + i * 0.85f, 15.2f)
        flutes.quadraticTo(cx + i * 1.45f, 11.4f, cx + i * 1.85f, 7.6f)
    }
    drawPath(flutes, HeroStoneDeep.copy(0.56f), style = roundStroke(0.55f))
    drawPath(shell, HeroStoneInk.copy(0.72f), style = roundStroke(0.45f))
    drawLine(
        HeroGoldLight,
        Offset(cx - 2.8f, 15.6f),
        Offset(cx + 2.8f, 15.6f),
        0.7f,
        StrokeCap.Round,
    )
}

/** Delicate gilded scrollwork tendrils & small ivory rosettes curving around the outer arch. */
private fun DrawScope.paintGildedScrollwork() {
    for (side in intArrayOf(-1, 1)) {
        val sx = side.toFloat()
        val mainVine =
            Path().apply {
                moveTo(ARCH_CX + sx * 33f, 44f)
                cubicTo(ARCH_CX + sx * 39f, 29f, ARCH_CX + sx * 31f, 10f, ARCH_CX + sx * 10f, 9f)
                cubicTo(
                    ARCH_CX + sx * 6f,
                    9f,
                    ARCH_CX + sx * 5.2f,
                    12.2f,
                    ARCH_CX + sx * 7.8f,
                    12.6f,
                )
            }
        drawPath(mainVine, HeroGoldDeep.copy(0.58f), style = roundStroke(1.35f))
        drawPath(mainVine, HeroGoldMid, style = roundStroke(0.85f))
        drawPath(mainVine, HeroGoldLight.copy(0.78f), style = roundStroke(0.32f))
        paintScrollDetails(side, sx)
    }
    paintMiniRosette(Offset(ARCH_CX - 33.2f, 22.8f), 2.8f, HeroLotusBody, HeroLotusTip)
}

private fun DrawScope.paintScrollDetails(side: Int, sx: Float) {
    val curls =
        arrayOf(
            Path().apply {
                moveTo(ARCH_CX + sx * 33.8f, 34f)
                cubicTo(
                    ARCH_CX + sx * 38.5f,
                    35.5f,
                    ARCH_CX + sx * 39.2f,
                    30.2f,
                    ARCH_CX + sx * 36.2f,
                    30.4f,
                )
            },
            Path().apply {
                moveTo(ARCH_CX + sx * 30.5f, 18f)
                cubicTo(
                    ARCH_CX + sx * 34.8f,
                    14.5f,
                    ARCH_CX + sx * 31.8f,
                    9.6f,
                    ARCH_CX + sx * 27.6f,
                    11.4f,
                )
            },
            Path().apply {
                moveTo(ARCH_CX + sx * 20.5f, 11f)
                cubicTo(
                    ARCH_CX + sx * 18.6f,
                    6.2f,
                    ARCH_CX + sx * 13.6f,
                    6.6f,
                    ARCH_CX + sx * 14.8f,
                    10f,
                )
            },
        )
    for (curl in curls) {
        drawPath(curl, HeroGoldDeep.copy(0.52f), style = roundStroke(1.0f))
        drawPath(curl, HeroGoldMid, style = roundStroke(0.58f))
    }
    val leaves = Path()
    val anchors =
        arrayOf(
            Triple(Offset(ARCH_CX + sx * 35f, 27f), if (side == -1) -2.4f else -0.7f, 4.4f),
            Triple(Offset(ARCH_CX + sx * 29.5f, 14f), if (side == -1) -2.1f else -1.0f, 3.8f),
            Triple(Offset(ARCH_CX + sx * 33.8f, 40f), if (side == -1) -2.7f else -0.45f, 4.1f),
        )
    for ((pt, ang, len) in anchors) leaves.addPointedBlade(pt, cos(ang), sin(ang), len, len * 0.25f)
    drawPath(leaves, HeroLeafMid.copy(0.78f))
    drawPath(leaves, HeroLeafLine.copy(0.36f), style = roundStroke(0.25f))
    paintMiniRosette(Offset(ARCH_CX + sx * 28.5f, 17.5f), 2.1f, HeroGoldMid, HeroGoldLight)
}

private fun DrawScope.paintMiniRosette(center: Offset, radius: Float, petal: Color, tip: Color) {
    for (i in 0 until 5) {
        val a = i * (2f * PI.toFloat() / 5f) - 0.3f
        val p = Path().apply { addPointedBlade(center, cos(a), sin(a), radius, radius * 0.44f) }
        drawPath(p, Brush.radialGradient(listOf(tip, petal), center, radius))
        drawPath(p, HeroGoldDeep.copy(0.42f), style = roundStroke(0.22f))
    }
    drawCircle(HeroStamenCore, radius * 0.24f, center)
}

/** Right-side overarching feathery ferns and left-side broad tropical banana leaves. */
private fun DrawScope.paintFramingFoliage() {
    val rightFronds =
        arrayOf(
            FrondSpec(
                Offset(99f, 43f),
                Offset(93f, 26f),
                Offset(82f, 20f),
                6.4f,
                14,
                HeroPalmDark,
                HeroLeafLight,
            ),
            FrondSpec(
                Offset(99f, 52f),
                Offset(89f, 41f),
                Offset(79f, 47f),
                6.0f,
                13,
                HeroPadDeep,
                HeroPalmMid,
            ),
            FrondSpec(
                Offset(99f, 68f),
                Offset(94f, 56f),
                Offset(88f, 52f),
                5.2f,
                11,
                HeroShadowEmerald,
                HeroPadMid,
            ),
        )
    for (frond in rightFronds) paintPalmFrond(frond)
    paintBroadLeaf(Offset(21f, 68f), -1.98f, 30f, 4.6f, HeroLeafDark, HeroLeafLight)
    paintBroadLeaf(Offset(22f, 70f), -1.24f, 24f, 4.0f, HeroLeafMid, HeroLeafLight)
    paintBroadLeaf(Offset(19f, 74f), -2.56f, 16f, 3.2f, HeroPadMid, HeroPadVein, 0.72f)
    paintBroadLeaf(Offset(88f, 94f), -1.16f, 28f, 5.4f, HeroPadDeep, HeroPalmMid)
}

private fun DrawScope.paintBroadLeaf(
    base: Offset,
    angle: Float,
    length: Float,
    halfWidth: Float,
    dark: Color,
    light: Color,
    alpha: Float = 1f,
) {
    val ux = cos(angle)
    val uy = sin(angle)
    val tip = Offset(base.x + ux * length, base.y + uy * length)
    val leaf = Path().apply { addCuppedShape(base, angle, length, halfWidth, bulge = 1.08f) }
    drawPath(leaf, Brush.linearGradient(listOf(dark.copy(alpha), light.copy(alpha)), base, tip))
    val veins =
        Path().apply {
            moveTo(base.x, base.y)
            lineTo(tip.x - ux * 1.2f, tip.y - uy * 1.2f)
        }
    for (i in 1..7) {
        val t = i / 8.5f
        val mx = base.x + ux * length * t
        val my = base.y + uy * length * t
        val reach = halfWidth * sin(PI.toFloat() * t) * 0.82f
        for (s in intArrayOf(-1, 1)) {
            veins.moveTo(mx, my)
            veins.lineTo(
                mx + ux * reach * 0.55f - uy * s * reach,
                my + uy * reach * 0.55f + ux * s * reach,
            )
        }
    }
    drawPath(veins, HeroPadVein.copy(alpha * 0.44f), style = roundStroke(0.28f))
    drawPath(leaf, HeroLeafLine.copy(alpha * 0.46f), style = roundStroke(0.36f))
}

/** Ruffled emerald-jade circular lily pads anchoring the left and right lower arch corners. */
private fun DrawScope.paintLilyPad(
    center: Offset,
    rx: Float,
    ry: Float,
    seed: Int,
    alpha: Float = 1f,
) {
    val rand = Random(seed)
    val outline = Path()
    for (i in 0..28) {
        val a = i * (2f * PI.toFloat() / 28f)
        val ripple = 0.92f + 0.14f * sin(a * 6f + seed) + (rand.nextFloat() - 0.5f) * 0.04f
        val x = center.x + cos(a) * rx * ripple
        val y = center.y + sin(a) * ry * ripple
        if (i == 0) outline.moveTo(x, y) else outline.lineTo(x, y)
    }
    outline.close()
    drawPath(
        outline,
        Brush.radialGradient(
            0f to HeroPadDeep.copy(alpha),
            0.52f to HeroPadMid.copy(alpha),
            0.94f to HeroPadLight.copy(alpha),
            center = center,
            radius = rx * 1.15f,
        ),
    )
    val veins = Path()
    for (i in 0 until 10) {
        val a = i * (2f * PI.toFloat() / 10f) + 0.18f
        veins.moveTo(center.x, center.y)
        veins.lineTo(center.x + cos(a) * rx * 0.86f, center.y + sin(a) * ry * 0.86f)
    }
    drawPath(veins, HeroPadVein.copy(alpha * 0.48f), style = roundStroke(0.28f))
    drawPath(outline, HeroLeafLine.copy(alpha * 0.55f), style = roundStroke(0.38f))
    drawCircle(HeroPadVein.copy(alpha * 0.6f), 0.7f, center)
}

private fun DrawScope.paintLotusPetal(
    origin: Offset,
    angle: Float,
    len: Float,
    hw: Float,
    shade: Float,
) {
    val ux = cos(angle)
    val uy = sin(angle)
    val tip = Offset(origin.x + ux * len, origin.y + uy * len)
    val path = Path().apply { addCuppedShape(origin, angle, len, hw, bulge = 1.12f) }
    val base = lerp(HeroLotusShade, HeroLotusFold, shade)
    drawPath(path, Brush.linearGradient(listOf(base, HeroLotusBody, HeroLotusTip), origin, tip))
    drawPath(path, HeroLotusInk.copy(0.56f), style = roundStroke(0.32f))
    drawLine(
        HeroLotusFold.copy(0.24f),
        Offset(origin.x + ux * len * 0.18f, origin.y + uy * len * 0.18f),
        Offset(origin.x + ux * len * 0.76f, origin.y + uy * len * 0.76f),
        0.22f,
        StrokeCap.Round,
    )
}

/** Layered creamy-ivory white lotus blossom with cupped warm-shaded petals and golden stamens. */
private fun DrawScope.paintLotus(spec: LotusSpec) {
    val ctrl =
        Offset(
            (spec.center.x + spec.stemTo.x) * 0.5f - 1.2f,
            (spec.center.y + spec.stemTo.y) * 0.5f,
        )
    drawPath(
        Path().apply {
            moveTo(spec.center.x, spec.center.y + spec.radius * 0.1f)
            quadraticTo(ctrl.x, ctrl.y, spec.stemTo.x, spec.stemTo.y)
        },
        HeroPadDeep,
        style = roundStroke(1.2f),
    )
    withTransform({
        translate(spec.center.x, spec.center.y)
        rotate(spec.tiltDeg, Offset.Zero)
        scale(1f, spec.squashY, Offset.Zero)
    }) {
        val r = spec.radius
        val outer =
            if (spec.open)
                floatArrayOf(-2.62f, -2.06f, -1.57f, -1.08f, -0.52f, 0.12f, 0.92f, 2.22f, 3.02f)
            else floatArrayOf(-2.55f, -2.1f, -1.57f, -1.04f, -0.58f)
        val mid =
            if (spec.open) floatArrayOf(-2.35f, -1.84f, -1.30f, -0.78f, -0.18f, 1.57f, 2.75f, 3.32f)
            else floatArrayOf(-2.22f, -1.82f, -1.32f, -0.92f)
        for (a in outer) paintLotusPetal(Offset.Zero, a, r * 1.02f, r * 0.34f, 0.58f)
        for (a in mid) paintLotusPetal(Offset(0f, -r * 0.05f), a, r * 0.84f, r * 0.28f, 0.28f)
        for (a in floatArrayOf(-2.12f, -1.60f, -1.06f)) paintLotusPetal(
            Offset(0f, r * 0.04f),
            a,
            r * 0.64f,
            r * 0.23f,
            0.14f,
        )
        if (spec.open) {
            drawOval(
                Brush.radialGradient(
                    listOf(HeroStamenBright, HeroStamenCore, HeroStamenDeep),
                    Offset.Zero,
                    r * 0.30f,
                ),
                Offset(-r * 0.26f, -r * 0.20f),
                Size(r * 0.52f, r * 0.40f),
            )
            for (i in 0 until 12) {
                val a = i * (2f * PI.toFloat() / 12f)
                drawCircle(
                    HeroStamenBright,
                    r * 0.052f,
                    Offset(cos(a) * r * 0.20f, sin(a) * r * 0.15f),
                )
            }
            for (a in floatArrayOf(0.88f, 1.57f, 2.26f)) paintLotusPetal(
                Offset(0f, r * 0.10f),
                a,
                r * 0.46f,
                r * 0.21f,
                0.24f,
            )
        }
    }
}

private fun DrawScope.paintLotusBud(base: Offset, angleDeg: Float, length: Float) {
    drawLine(HeroPadDeep, base, Offset(base.x + 0.6f, base.y + 8f), 1.0f, StrokeCap.Round)
    withTransform({
        translate(base.x, base.y)
        rotate(angleDeg, Offset.Zero)
    }) {
        paintLotusPetal(Offset.Zero, -PI.toFloat() / 2f, length, length * 0.44f, 0.18f)
        paintLotusPetal(Offset(-0.4f, 0.2f), -1.8f, length * 0.85f, length * 0.32f, 0.45f)
        drawPath(
            Path().apply {
                addPointedBlade(Offset.Zero, -0.35f, -1f, length * 0.6f, length * 0.2f)
            },
            HeroLeafMid,
        )
    }
}

private fun DrawScope.paintForegroundLotuses() {
    paintLilyPad(Offset(13f, 75f), 6.2f, 5.0f, FOLIAGE_SEED + 3, 0.72f)
    paintLilyPad(Offset(23.5f, 89f), 10.6f, 8.0f, FOLIAGE_SEED + 7)
    paintLilyPad(Offset(76f, 94f), 11.4f, 6.5f, FOLIAGE_SEED + 11)
    paintPalmFrond(
        FrondSpec(
            Offset(33f, 97f),
            Offset(37f, 89f),
            Offset(43f, 85f),
            4.0f,
            9,
            HeroPadDeep,
            HeroPalmMid,
        ),
    )
    val blooms =
        arrayOf(
            LotusSpec(Offset(24.5f, 64f), 8.2f, -14f, 0.90f, false, Offset(21f, 86f)),
            LotusSpec(Offset(86.5f, 65.5f), 7.9f, 12f, 0.92f, false, Offset(88f, 88f)),
            LotusSpec(Offset(30.5f, 80.5f), 9.4f, -6f, 0.94f, true, Offset(26f, 96f)),
            LotusSpec(Offset(82.5f, 85.5f), 11.6f, 5f, 0.96f, true, Offset(85f, 98f)),
        )
    for (bloom in blooms) paintLotus(bloom)
    paintLotusBud(Offset(81.5f, 56f), -8f, 6.6f)
}

/** Paints the complete Vacation hero vignette into logical [SCENE_W] x [SCENE_H] space. */
private fun DrawScope.paintScene() {
    paintWatercolorHalo()
    paintArchVista()
    paintVerandaSteps()
    paintSandstoneArch()
    paintGildedScrollwork()
    paintFramingFoliage()
    paintForegroundLotuses()
}

/**
 * Draws the Vacation hero illustration scaled cleanly inside the current [DrawScope] bounds,
 * anchored to the bottom-right corner.
 */
internal fun DrawScope.paintVacationHero() {
    val unit = minOf(size.height / SCENE_H, size.width / SCENE_W).coerceAtLeast(0.01f)
    val left = size.width - SCENE_W * unit
    val top = size.height - SCENE_H * unit
    withTransform({
        translate(left, top)
        scale(unit, unit, Offset.Zero)
    }) {
        paintScene()
    }
}

private class VacationHeroPlacement(size: Size, frameInset: Float) {
    val unit =
        minOf(
                (size.height - frameInset * 2f) / SCENE_H,
                size.width * SCENE_MAX_WIDTH_FRAC / SCENE_W,
            )
            .coerceAtLeast(0.01f)
    val left = size.width - frameInset - SCENE_W * unit
    val top = size.height - frameInset - SCENE_H * unit
}

private fun CacheDrawScope.paintVacationHeroBitmap(place: VacationHeroPlacement): ImageBitmap? =
    bakeBitmap {
        withTransform({
            translate(place.left, place.top)
            scale(place.unit, place.unit, Offset.Zero)
        }) {
            paintScene()
            // Feather only the leftmost margin softly so the vignette melts into card alabaster.
            val fade =
                Brush.horizontalGradient(
                    0f to Color.Transparent,
                    0.5f to Color.Black.copy(0.48f),
                    1f to Color.Black,
                    startX = 2f,
                    endX = 14f,
                )
            drawRect(fade, Offset.Zero, Size(SCENE_W, SCENE_H), blendMode = BlendMode.DstIn)
        }
    }

/**
 * Subtle sunlit pollen motes drifting inside the golden archway with zero per-frame allocations.
 */
private class GoldenMotes(private val place: VacationHeroPlacement) {
    fun draw(scope: DrawScope, timeSec: Float) {
        val u = place.unit
        for (i in SunMotes.indices) {
            val m = SunMotes[i]
            val cycle = (timeSec * m.speed + m.phase) % 1f
            val cx = place.left + (m.x + sin(timeSec * 0.9f + i * 1.4f) * m.sway) * u
            val cy = place.top + (m.y - cycle * 10f) * u
            val alpha = 0.28f + 0.36f * sin(cycle * PI.toFloat()).coerceIn(0f, 1f)
            scope.drawCircle(HeroSkyCore, m.r * u, Offset(cx, cy), alpha = alpha)
        }
    }
}

/**
 * Sunlit resort archway vignette for the Vacation theme's Connect hero card: golden-peach tropical
 * sky framed by carved sandstone columns, curving palms, antique-gold filigree scrollwork, emerald
 * lily pads, and layered white lotus blossoms.
 */
@Composable
internal fun VacationHeroScene(modifier: Modifier = Modifier) {
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(MOTE_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val place = VacationHeroPlacement(size, frameInset = 5.dp.toPx())
            val scene = paintVacationHeroBitmap(place) ?: return@drawWithCache onDrawBehind {}
            val motes = GoldenMotes(place)
            onDrawBehind {
                drawImage(scene)
                motes.draw(this, step.longValue / MOTE_FPS)
            }
        },
    )
}
