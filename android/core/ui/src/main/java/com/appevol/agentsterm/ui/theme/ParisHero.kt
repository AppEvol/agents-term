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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * The Paris theme's Connect hero: a sunlit Parisian morning viewed through an arched wrought-iron
 * Haussmann window frame with ornate scrolled spandrels and a detailed balcony balustrade railing
 * in the lower-left foreground. Through the arch rises the Eiffel Tower in warm morning sunlight,
 * flanked by cream limestone Haussmann apartments with blue-gray zinc mansard rooftops, dormer
 * windows, terracotta chimney pots, dappled boulevard trees, a classic Parisian black-iron
 * streetlamp, and a corner Left Bank bistro with a striped bordeaux-rouge & ivory café awning.
 * Static brushwork is baked once per size into an ImageBitmap; only subtle floating golden morning
 * dust motes and a gentle Eiffel spire glint animate inside the draw phase.
 */

private const val MOTE_FPS = 30f
private const val SCENE_W = 90f
private const val SCENE_H = 100f
private const val SCENE_MAX_WIDTH_FRAC = 0.37f

private const val FRAME_LEFT = 13f
private const val FRAME_RIGHT = 85f
private const val FRAME_TOP = 4f
private const val FRAME_BOTTOM = 96.5f
private const val FRAME_CX = 49f
private const val ARCH_SPRING_Y = 40f
private const val ARCH_R = 36f
private const val TOWER_CX = 48.8f
private const val TOWER_SPIRE_Y = 9.6f
private const val LAMP_X = 56.8f
private const val LAMP_FLAME_Y = 68.4f

// Palette sampled from expected_golden_themes/paris/01_connect.jpg.
private val HeroHaloStone = Color(0xFFE7DCCA)
private val HeroHaloBlush = Color(0xFFF3E6DA)
private val HeroWallShadow = Color(0xFFD6C7B2)
private val HeroWallLine = Color(0xFFB3A18B)
private val HeroSkyZenith = Color(0xFFBED3E4)
private val HeroSkyMist = Color(0xFFD8E4EE)
private val HeroSkyBlush = Color(0xFFF7DFD2)
private val HeroSkyPeach = Color(0xFFFBE7CC)
private val HeroSkyGold = Color(0xFFF9E1B7)
private val HeroSkyCore = Color(0xFFFFF6DE)
private val HeroCloudLight = Color(0xFFFFFBF4)
private val HeroCloudBlush = Color(0xFFF4DCD0)
private val HeroTowerLight = Color(0xFFC4A184)
private val HeroTowerMid = Color(0xFFA78266)
private val HeroTowerDeep = Color(0xFF815F48)
private val HeroTowerInk = Color(0xFF664836)
private val HeroZincLight = Color(0xFF99AEBF)
private val HeroZincMid = Color(0xFF72899E)
private val HeroZincDeep = Color(0xFF53697E)
private val HeroRoofInk = Color(0xFF3A4D60)
private val HeroLimestoneBright = Color(0xFFF5EEDC)
private val HeroLimestoneWarm = Color(0xFFEADEC8)
private val HeroLimestoneShade = Color(0xFFD6C7AE)
private val HeroLimestoneInk = Color(0xFF7C6D5C)
private val HeroWindowGlass = Color(0xFF6D8194)
private val HeroWindowDeep = Color(0xFF4C5F72)
private val HeroChimneyTerra = Color(0xFFB47858)
private val HeroDistantSkyline = Color(0xFFC9CDD3)
private val HeroAwningRouge = Color(0xFFA82D3D)
private val HeroAwningRougeDeep = Color(0xFF7F1F2D)
private val HeroAwningIvory = Color(0xFFF7F0E2)
private val HeroCafeWood = Color(0xFF764938)
private val HeroCafeWoodDeep = Color(0xFF543225)
private val HeroCafeGlowBright = Color(0xFFFDE39C)
private val HeroCafeGlowWarm = Color(0xFFE5A24C)
private val HeroLampFlame = Color(0xFFFFF8DC)
private val HeroLampGold = Color(0xFFF5C86A)
private val HeroSidewalk = Color(0xFFEBE2D1)
private val HeroStreetStone = Color(0xFFD6CEC0)
private val HeroCurbShade = Color(0xFFB5AA98)
private val HeroTreeDeep = Color(0xFF697F4F)
private val HeroTreeMid = Color(0xFF8FA267)
private val HeroTreeSun = Color(0xFFC6CC8C)
private val HeroIronDark = Color(0xFF23303E)
private val HeroIronMain = Color(0xFF344556)
private val HeroIronLight = Color(0xFF5B6F82)

private data class ParisMoteSpec(
    val x: Float,
    val y: Float,
    val r: Float,
    val speed: Float,
    val sway: Float,
    val phase: Float,
)

private val MorningMotes =
    arrayOf(
        ParisMoteSpec(33f, 34f, 0.48f, 0.12f, 1.3f, 0.05f),
        ParisMoteSpec(56f, 29f, 0.44f, 0.14f, 1.1f, 0.24f),
        ParisMoteSpec(39f, 52f, 0.52f, 0.10f, 1.5f, 0.43f),
        ParisMoteSpec(61f, 46f, 0.42f, 0.15f, 1.0f, 0.62f),
        ParisMoteSpec(45f, 23f, 0.38f, 0.13f, 0.9f, 0.79f),
        ParisMoteSpec(54f, 61f, 0.46f, 0.11f, 1.2f, 0.91f),
    )

private fun parisRoundStroke(width: Float) =
    Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun DrawScope.softGlow(center: Offset, radius: Float, color: Color) {
    drawCircle(
        Brush.radialGradient(
            listOf(color, color.copy(alpha = color.alpha * 0.45f), Color.Transparent),
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
}

/** Soft warm limestone halo & subtle ashlar wall reveal fading gently into ParisIvory. */
private fun DrawScope.paintLimestoneHalo() {
    softGlow(Offset(14f, 48f), 26f, HeroHaloStone.copy(alpha = 0.42f))
    softGlow(Offset(18f, 24f), 22f, HeroHaloBlush.copy(alpha = 0.36f))
    softGlow(Offset(18f, 76f), 22f, HeroHaloStone.copy(alpha = 0.38f))
    softGlow(Offset(49f, 6f), 32f, HeroHaloStone.copy(alpha = 0.30f))
    softGlow(Offset(83f, 48f), 18f, HeroHaloBlush.copy(alpha = 0.30f))

    // Left recessed stone wall reveal beside the wrought-iron frame.
    val leftReveal =
        Brush.horizontalGradient(
            listOf(Color.Transparent, HeroWallShadow.copy(0.42f), HeroHaloStone.copy(0.75f)),
            startX = 4.5f,
            endX = FRAME_LEFT,
        )
    drawRect(leftReveal, Offset(4.5f, FRAME_TOP + 1f), Size(FRAME_LEFT - 4.5f, FRAME_BOTTOM - 6f))
    val rightReveal =
        Brush.horizontalGradient(
            listOf(HeroHaloStone.copy(0.68f), HeroWallShadow.copy(0.28f), Color.Transparent),
            startX = FRAME_RIGHT,
            endX = SCENE_W,
        )
    drawRect(rightReveal, Offset(FRAME_RIGHT, FRAME_TOP + 1f), Size(SCENE_W - FRAME_RIGHT, 91f))

    val stoneJoints = Path()
    for (i in 0 until 8) {
        val y = 14.5f + i * 10.6f
        stoneJoints.moveTo(6.6f, y - 1.4f)
        stoneJoints.lineTo(FRAME_LEFT, y)
        if (i % 2 == 0) {
            stoneJoints.moveTo(FRAME_RIGHT, y + 1f)
            stoneJoints.lineTo(88.8f, y - 0.5f)
        }
    }
    drawPath(stoneJoints, HeroWallLine.copy(alpha = 0.52f), style = parisRoundStroke(0.45f))
}

/** Luminous Parisian morning sky: soft blue zenith melting into blush-peach and champagne gold. */
private fun DrawScope.paintMorningSky() {
    val w = FRAME_RIGHT - FRAME_LEFT
    drawRect(
        Brush.verticalGradient(
            listOf(HeroSkyZenith, HeroSkyMist, HeroSkyBlush),
            startY = FRAME_TOP,
            endY = 38f,
        ),
        Offset(FRAME_LEFT, FRAME_TOP),
        Size(w, 34f),
    )
    drawRect(
        Brush.verticalGradient(
            listOf(HeroSkyBlush, HeroSkyPeach, HeroSkyGold),
            startY = 38f,
            endY = 74f,
        ),
        Offset(FRAME_LEFT, 38f),
        Size(w, 36f),
    )
    softGlow(Offset(TOWER_CX, 49f), 27f, HeroSkyCore.copy(alpha = 0.72f))
    paintMorningClouds()
}

private fun DrawScope.paintMorningClouds() {
    val puffs =
        arrayOf(
            Triple(Offset(24f, 30f), Size(22f, 6.4f), HeroCloudLight.copy(0.66f)),
            Triple(Offset(33f, 32.5f), Size(18f, 5.2f), HeroCloudLight.copy(0.58f)),
            Triple(Offset(26f, 34.5f), Size(25f, 4.8f), HeroCloudBlush.copy(0.48f)),
            Triple(Offset(68f, 23f), Size(22f, 4.6f), HeroCloudLight.copy(0.64f)),
            Triple(Offset(74f, 25.5f), Size(16f, 3.8f), HeroCloudLight.copy(0.52f)),
            Triple(Offset(61f, 36f), Size(19f, 4.8f), HeroCloudBlush.copy(0.40f)),
        )
    for ((center, dims, color) in puffs) {
        drawOval(
            color,
            topLeft = Offset(center.x - dims.width * 0.5f, center.y - dims.height * 0.5f),
            size = dims,
        )
    }
}

private fun towerUpperHalfWidth(y: Float): Float {
    val t = ((y - 17.6f) / (44.8f - 17.6f)).coerceIn(0f, 1f)
    return 1.12f + 3.55f * (t * t * 0.70f + t * 0.30f)
}

/** Iconic Eiffel Tower centered cleanly through the arch with curved legs, decks, and lattice. */
private fun DrawScope.paintEiffelTower() {
    paintTowerSpireAndUpperShaft()
    paintTowerMiddleLegs()
    paintTowerBaseAndArch()
}

private fun DrawScope.paintTowerSpireAndUpperShaft() {
    // Antenna spire and cupola lantern.
    drawLine(
        HeroTowerInk,
        Offset(TOWER_CX, TOWER_SPIRE_Y),
        Offset(TOWER_CX, 14.6f),
        0.48f,
        StrokeCap.Round,
    )
    drawOval(HeroTowerDeep, Offset(TOWER_CX - 1.15f, 14.3f), Size(2.3f, 2.1f))
    drawRect(HeroTowerLight, Offset(TOWER_CX - 1.55f, 16.4f), Size(3.1f, 1.3f))
    drawRect(
        HeroTowerInk,
        Offset(TOWER_CX - 1.55f, 16.4f),
        Size(3.1f, 1.3f),
        style = parisRoundStroke(0.32f),
    )

    // Main tapering upper shaft filled in warm sunlit bronze.
    val shaft =
        Path().apply {
            moveTo(TOWER_CX - 1.12f, 17.6f)
            quadraticTo(TOWER_CX - 1.75f, 34f, TOWER_CX - 4.67f, 44.8f)
            lineTo(TOWER_CX + 4.67f, 44.8f)
            quadraticTo(TOWER_CX + 1.75f, 34f, TOWER_CX + 1.12f, 17.6f)
            close()
        }
    drawPath(
        shaft,
        Brush.horizontalGradient(
            listOf(HeroTowerLight, HeroTowerMid, HeroTowerDeep),
            startX = TOWER_CX - 4.7f,
            endX = TOWER_CX + 4.7f,
        ),
    )
    paintUpperShaftLattice()
    drawPath(shaft, HeroTowerInk, style = parisRoundStroke(0.45f))

    // Second observation deck.
    paintTowerDeck(y = 44.7f, halfW = 5.45f, height = 2.6f, slots = 7)
}

private fun DrawScope.paintUpperShaftLattice() {
    val lattice = Path()
    // Inner structural piers.
    lattice.moveTo(TOWER_CX - 0.35f, 17.8f)
    lattice.quadraticTo(TOWER_CX - 0.65f, 34f, TOWER_CX - 1.55f, 44.6f)
    lattice.moveTo(TOWER_CX + 0.35f, 17.8f)
    lattice.quadraticTo(TOWER_CX + 0.65f, 34f, TOWER_CX + 1.55f, 44.6f)

    // Horizontal girders and X-truss bays down the shaft.
    val bays = 10
    for (i in 0 until bays) {
        val y0 = 18.2f + i * (26.2f / bays)
        val y1 = 18.2f + (i + 1) * (26.2f / bays)
        val hw0 = towerUpperHalfWidth(y0) * 0.92f
        val hw1 = towerUpperHalfWidth(y1) * 0.92f
        lattice.moveTo(TOWER_CX - hw0, y0)
        lattice.lineTo(TOWER_CX + hw0, y0)
        lattice.moveTo(TOWER_CX - hw0, y0)
        lattice.lineTo(TOWER_CX + hw1, y1)
        lattice.moveTo(TOWER_CX + hw0, y0)
        lattice.lineTo(TOWER_CX - hw1, y1)
    }
    drawPath(lattice, HeroTowerInk.copy(alpha = 0.72f), style = parisRoundStroke(0.28f))
}

private fun DrawScope.paintTowerDeck(y: Float, halfW: Float, height: Float, slots: Int) {
    drawRect(
        Brush.verticalGradient(listOf(HeroTowerLight, HeroTowerDeep), y, y + height),
        Offset(TOWER_CX - halfW, y),
        Size(halfW * 2f, height),
    )
    drawLine(
        HeroTowerInk,
        Offset(TOWER_CX - halfW - 0.45f, y),
        Offset(TOWER_CX + halfW + 0.45f, y),
        0.52f,
        StrokeCap.Round,
    )
    drawLine(
        HeroTowerInk,
        Offset(TOWER_CX - halfW - 0.35f, y + height),
        Offset(TOWER_CX + halfW + 0.35f, y + height),
        0.52f,
        StrokeCap.Round,
    )
    val step = (halfW * 1.8f) / slots
    for (i in 0 until slots) {
        val sx = TOWER_CX - halfW * 0.9f + i * step + step * 0.25f
        drawRect(HeroTowerInk.copy(0.62f), Offset(sx, y + height * 0.32f), Size(step * 0.46f, 0.9f))
    }
}

private fun DrawScope.paintTowerMiddleLegs() {
    val legBrush =
        Brush.horizontalGradient(
            listOf(HeroTowerLight, HeroTowerMid, HeroTowerDeep),
            startX = TOWER_CX - 8.2f,
            endX = TOWER_CX + 8.2f,
        )
    // Left and right flared middle legs with sky visible between them.
    for (side in intArrayOf(-1, 1)) {
        val s = side.toFloat()
        val leg =
            Path().apply {
                moveTo(TOWER_CX + s * 4.85f, 47.3f)
                quadraticTo(TOWER_CX + s * 6.0f, 51.6f, TOWER_CX + s * 8.1f, 55.4f)
                lineTo(TOWER_CX + s * 2.5f, 55.4f)
                quadraticTo(TOWER_CX + s * 1.9f, 51.4f, TOWER_CX + s * 1.1f, 47.3f)
                close()
            }
        drawPath(leg, legBrush)
        val truss = Path()
        for (i in 0 until 3) {
            val y0 = 47.6f + i * 2.55f
            val y1 = y0 + 2.55f
            val o0 = 4.9f + i * 1.0f
            val o1 = 4.9f + (i + 1) * 1.0f
            val in0 = 1.2f + i * 0.42f
            val in1 = 1.2f + (i + 1) * 0.42f
            truss.moveTo(TOWER_CX + s * o0, y0)
            truss.lineTo(TOWER_CX + s * in1, y1)
            truss.moveTo(TOWER_CX + s * in0, y0)
            truss.lineTo(TOWER_CX + s * o1, y1)
        }
        drawPath(truss, HeroTowerInk.copy(0.68f), style = parisRoundStroke(0.28f))
        drawPath(leg, HeroTowerInk, style = parisRoundStroke(0.45f))
    }
    // Delicate inner back-pier struts bridging the middle opening.
    val innerStruts =
        Path().apply {
            moveTo(TOWER_CX - 1.2f, 47.3f)
            lineTo(TOWER_CX + 1.2f, 47.3f)
            moveTo(TOWER_CX - 1.6f, 49.4f)
            lineTo(TOWER_CX + 1.6f, 49.4f)
        }
    drawPath(innerStruts, HeroTowerInk.copy(0.48f), style = parisRoundStroke(0.32f))
    paintTowerDeck(y = 55.2f, halfW = 8.95f, height = 3.1f, slots = 11)
}

private fun DrawScope.paintTowerBaseAndArch() {
    val baseFill =
        Path().apply {
            moveTo(TOWER_CX - 8.6f, 58.3f)
            quadraticTo(TOWER_CX - 10.6f, 63.0f, TOWER_CX - 13.4f, 67.6f)
            lineTo(TOWER_CX - 6.0f, 67.6f)
            arcTo(Rect(Offset(TOWER_CX, 67.6f), 6.0f), 180f, 180f, false)
            lineTo(TOWER_CX + 13.4f, 67.6f)
            quadraticTo(TOWER_CX + 10.6f, 63.0f, TOWER_CX + 8.6f, 58.3f)
            close()
        }
    drawPath(
        baseFill,
        Brush.horizontalGradient(
            listOf(HeroTowerLight, HeroTowerMid, HeroTowerDeep),
            startX = TOWER_CX - 13.4f,
            endX = TOWER_CX + 13.4f,
        ),
    )

    // Decorative semicircular iron arch ring & radial ribs beneath the first deck.
    val archRing =
        Path().apply {
            arcTo(Rect(Offset(TOWER_CX, 67.6f), 6.85f), 185f, 170f, false)
        }
    drawPath(archRing, HeroTowerInk.copy(0.75f), style = parisRoundStroke(0.42f))
    val ribs = Path()
    for (i in 1..11) {
        val a = PI.toFloat() + i * (PI.toFloat() / 12f)
        ribs.moveTo(TOWER_CX + cos(a) * 6.0f, 67.6f + sin(a) * 6.0f)
        ribs.lineTo(TOWER_CX + cos(a) * 6.95f, 67.6f + sin(a) * 6.95f)
    }
    // Diagonal lattice cross-bracing inside the left & right base piers.
    for (side in intArrayOf(-1, 1)) {
        val s = side.toFloat()
        ribs.moveTo(TOWER_CX + s * 8.6f, 58.6f)
        ribs.lineTo(TOWER_CX + s * 6.8f, 63.4f)
        ribs.moveTo(TOWER_CX + s * 6.4f, 58.6f)
        ribs.lineTo(TOWER_CX + s * 10.6f, 63.6f)
        ribs.moveTo(TOWER_CX + s * 10.6f, 63.4f)
        ribs.lineTo(TOWER_CX + s * 6.8f, 67.4f)
        ribs.moveTo(TOWER_CX + s * 6.9f, 63.6f)
        ribs.lineTo(TOWER_CX + s * 12.6f, 67.4f)
    }
    drawPath(ribs, HeroTowerInk.copy(0.62f), style = parisRoundStroke(0.30f))
    drawPath(baseFill, HeroTowerInk, style = parisRoundStroke(0.48f))
}

/** Distant hazy Paris rooftops and midground Haussmann facades anchoring the boulevard depth. */
private fun DrawScope.paintMidgroundParis() {
    // Soft atmospheric silhouette behind the tower legs.
    val horizon =
        Path().apply {
            moveTo(28f, 70f)
            lineTo(28f, 64.5f)
            lineTo(39f, 63.8f)
            lineTo(41f, 65.2f)
            lineTo(54f, 65.2f)
            lineTo(56f, 63.4f)
            lineTo(66f, 63.8f)
            lineTo(66f, 72f)
            close()
        }
    drawPath(horizon, HeroDistantSkyline.copy(alpha = 0.65f))
    paintMidgroundCenterBlock()

    // Softer far-right facade tucked beside the streetlamp.
    val farRoof =
        Path().apply {
            moveTo(47.5f, 67.0f)
            lineTo(54.8f, 67.8f)
            lineTo(56.2f, 71.8f)
            lineTo(48.8f, 71.2f)
            close()
        }
    drawPath(farRoof, HeroZincLight.copy(0.78f))
    drawRect(HeroLimestoneBright.copy(0.92f), Offset(48.8f, 71.2f), Size(7.4f, 14.5f))
    for (row in 0 until 2) {
        for (col in 0 until 2) {
            val wx = 50.2f + col * 2.7f
            val wy = 72.8f + row * 5.2f
            drawRect(HeroWindowGlass.copy(0.52f), Offset(wx, wy), Size(1.5f, 3.2f))
        }
    }
}

private fun DrawScope.paintMidgroundCenterBlock() {
    val midRoof =
        Path().apply {
            moveTo(35f, 65.5f)
            lineTo(47.5f, 66.8f)
            lineTo(48.8f, 71.2f)
            lineTo(34.5f, 70.6f)
            close()
        }
    drawPath(midRoof, Brush.verticalGradient(listOf(HeroZincLight, HeroZincMid), 65.5f, 71.2f))
    drawPath(midRoof, HeroRoofInk.copy(0.75f), style = parisRoundStroke(0.38f))
    for (i in 0 until 3) {
        val dx = 37.0f + i * 3.5f
        drawRect(HeroLimestoneBright, Offset(dx, 67.4f), Size(2.0f, 2.9f))
        drawRect(HeroWindowGlass, Offset(dx + 0.35f, 67.8f), Size(1.3f, 2.1f))
    }

    drawRect(
        Brush.verticalGradient(listOf(HeroLimestoneWarm, HeroLimestoneShade), 70.6f, 86f),
        Offset(34.5f, 70.6f),
        Size(14.3f, 15.4f),
    )
    drawRect(
        HeroLimestoneInk.copy(0.55f),
        Offset(34.5f, 70.6f),
        Size(14.3f, 15.4f),
        style = parisRoundStroke(0.35f),
    )
    for (row in 0 until 2) {
        for (col in 0 until 3) {
            val wx = 36.8f + col * 3.8f
            val wy = 72.5f + row * 5.6f
            drawRect(HeroWindowGlass.copy(0.75f), Offset(wx, wy), Size(2.0f, 3.8f))
            drawRect(
                HeroLimestoneInk.copy(0.52f),
                Offset(wx, wy),
                Size(2.0f, 3.8f),
                style = parisRoundStroke(0.24f),
            )
        }
    }
}

private fun DrawScope.paintChimneyStack(x: Float, y: Float, w: Float, h: Float, pots: Int) {
    drawRect(
        Brush.horizontalGradient(listOf(HeroLimestoneBright, HeroLimestoneShade), x, x + w),
        Offset(x, y),
        Size(w, h),
    )
    drawRect(
        HeroLimestoneInk.copy(0.72f),
        Offset(x, y),
        Size(w, h),
        style = parisRoundStroke(0.32f),
    )
    drawRect(HeroLimestoneShade, Offset(x - 0.35f, y - 0.45f), Size(w + 0.7f, 0.85f))
    val step = (w - 0.8f) / pots.coerceAtLeast(1)
    for (i in 0 until pots) {
        val px = x + 0.4f + i * step + step * 0.16f
        drawRect(HeroChimneyTerra, Offset(px, y - 1.75f), Size(step * 0.56f, 1.35f))
        drawRect(
            HeroTowerInk.copy(0.75f),
            Offset(px, y - 1.75f),
            Size(step * 0.56f, 1.35f),
            style = parisRoundStroke(0.22f),
        )
    }
}

/** Left Haussmann apartment with zinc mansard roof, dormers, chimney pots, and French windows. */
private fun DrawScope.paintLeftHaussmann() {
    paintChimneyStack(x = 14.5f, y = 48.2f, w = 6.2f, h = 6.5f, pots = 4)
    paintChimneyStack(x = 24.5f, y = 50.8f, w = 6.8f, h = 6.4f, pots = 4)
    paintLeftHaussmannRoof()
    paintLeftHaussmannFacade()
}

private fun DrawScope.paintLeftHaussmannRoof() {
    val roof =
        Path().apply {
            moveTo(FRAME_LEFT, 51.0f)
            lineTo(29.8f, 56.2f)
            lineTo(35.8f, 64.2f)
            lineTo(FRAME_LEFT, 62.6f)
            close()
        }
    drawPath(
        roof,
        Brush.verticalGradient(listOf(HeroZincLight, HeroZincMid, HeroZincDeep), 51f, 64f),
    )
    val seams = Path()
    for (i in 1..6) {
        val t = i / 7f
        val xTop = FRAME_LEFT + t * 16.8f
        val yTop = 51.0f + t * 5.2f
        val xBot = FRAME_LEFT + t * 22.8f
        val yBot = 62.6f + t * 1.6f
        seams.moveTo(xTop, yTop)
        seams.lineTo(xBot, yBot)
    }
    drawPath(seams, HeroRoofInk.copy(0.45f), style = parisRoundStroke(0.26f))
    drawPath(roof, HeroRoofInk, style = parisRoundStroke(0.45f))

    // Four arched dormer windows stepping neatly along the mansard roof.
    for (i in 0 until 4) {
        val dx = 15.2f + i * 4.8f
        val dy = 56.6f + i * 1.15f
        val dormer =
            Path().apply {
                moveTo(dx, dy + 4.3f)
                lineTo(dx, dy + 1.2f)
                arcTo(Rect(dx, dy, dx + 2.7f, dy + 2.4f), 180f, 180f, false)
                lineTo(dx + 2.7f, dy + 4.3f)
                close()
            }
        drawPath(dormer, HeroLimestoneBright)
        drawPath(dormer, HeroRoofInk.copy(0.8f), style = parisRoundStroke(0.32f))
        drawRect(HeroWindowGlass, Offset(dx + 0.55f, dy + 1.1f), Size(1.6f, 2.7f))
    }
}

private fun DrawScope.paintLeftHaussmannFacade() {
    val facade =
        Path().apply {
            moveTo(FRAME_LEFT, 62.6f)
            lineTo(35.8f, 64.2f)
            lineTo(35.8f, 86.0f)
            lineTo(FRAME_LEFT, 86.0f)
            close()
        }
    drawPath(
        facade,
        Brush.verticalGradient(listOf(HeroLimestoneBright, HeroLimestoneWarm), 62.6f, 86f),
    )
    drawLine(HeroLimestoneInk, Offset(FRAME_LEFT, 62.6f), Offset(36.2f, 64.2f), 0.72f)
    drawLine(HeroLimestoneInk.copy(0.62f), Offset(FRAME_LEFT, 70.8f), Offset(36.0f, 71.4f), 0.55f)
    drawPath(facade, HeroLimestoneInk.copy(0.75f), style = parisRoundStroke(0.42f))

    // Tall shuttered French windows across both visible stories.
    for (row in 0 until 2) {
        for (col in 0 until 4) {
            val wx = 15.0f + col * 5.0f
            val wy = 64.6f + col * 0.35f + row * 7.8f
            drawRect(HeroWindowGlass.copy(0.82f), Offset(wx, wy), Size(2.5f, 4.9f))
            drawLine(
                HeroLimestoneBright.copy(0.72f),
                Offset(wx + 1.25f, wy),
                Offset(wx + 1.25f, wy + 4.9f),
                0.22f,
            )
            drawRect(
                HeroLimestoneInk.copy(0.75f),
                Offset(wx, wy),
                Size(2.5f, 4.9f),
                style = parisRoundStroke(0.28f),
            )
        }
    }
    // Delicate upper-story iron balcony rail along the left apartment.
    drawLine(HeroIronMain, Offset(FRAME_LEFT, 69.2f), Offset(35.8f, 69.8f), 0.45f)
    drawLine(HeroIronMain, Offset(FRAME_LEFT, 71.2f), Offset(35.8f, 71.8f), 0.42f)
    for (i in 0 until 15) {
        val bx = FRAME_LEFT + 0.8f + i * 1.55f
        val by = 69.2f + (i / 15f) * 0.6f
        drawLine(HeroIronMain.copy(0.8f), Offset(bx, by), Offset(bx, by + 2.0f), 0.22f)
    }
}

/** Sunlit Parisian chestnut trees softening the left & right boulevard edges. */
private fun DrawScope.paintBoulevardTrees() {
    // Left sunlit foliage behind the balcony balustrade.
    paintTreeCluster(
        blobs =
            arrayOf(
                Triple(Offset(15.5f, 74f), 6.2f, HeroTreeSun),
                Triple(Offset(21.5f, 76f), 5.6f, HeroTreeMid),
                Triple(Offset(25.5f, 81f), 5.2f, HeroTreeSun),
                Triple(Offset(17.5f, 82f), 6.8f, HeroTreeDeep),
                Triple(Offset(23.0f, 86f), 6.0f, HeroTreeMid),
            ),
    )
    // Right-midground tree softly framing the streetlamp & café corner.
    paintTreeCluster(
        blobs =
            arrayOf(
                Triple(Offset(61.5f, 71f), 5.8f, HeroTreeSun),
                Triple(Offset(56.5f, 75f), 5.4f, HeroTreeMid),
                Triple(Offset(62.0f, 78f), 5.6f, HeroTreeMid),
                Triple(Offset(55.5f, 80.5f), 5.0f, HeroTreeDeep),
                Triple(Offset(59.5f, 83.5f), 4.8f, HeroTreeDeep),
            ),
    )
}

private fun DrawScope.paintTreeCluster(blobs: Array<Triple<Offset, Float, Color>>) {
    for ((center, r, color) in blobs) {
        drawCircle(
            Brush.radialGradient(listOf(color, color.copy(alpha = 0.85f)), center, r),
            radius = r,
            center = center,
        )
        drawCircle(HeroTreeDeep.copy(alpha = 0.24f), r, center, style = parisRoundStroke(0.32f))
    }
}

/** Graceful curved Parisian cobblestone street and cream stone sidewalk at the café corner. */
private fun DrawScope.paintStreetAndSidewalk() {
    // Receding cobblestone road surface.
    drawRect(
        Brush.verticalGradient(listOf(HeroCurbShade.copy(0.65f), HeroStreetStone), 84f, 97f),
        Offset(44f, 84f),
        Size(41f, 13f),
    )
    // Curved cream sidewalk wrapping from the streetlamp around the bistro.
    val sidewalk =
        Path().apply {
            moveTo(57.5f, 85.5f)
            quadraticTo(51.5f, 91.5f, 54.8f, 96.5f)
            lineTo(FRAME_RIGHT, 96.5f)
            lineTo(FRAME_RIGHT, 85.5f)
            close()
        }
    drawPath(
        sidewalk,
        Brush.verticalGradient(listOf(HeroSidewalk, HeroLimestoneShade), 85.5f, 96.5f),
    )
    val curb =
        Path().apply {
            moveTo(57.5f, 85.5f)
            quadraticTo(51.5f, 91.5f, 54.8f, 96.5f)
        }
    drawPath(curb, HeroCurbShade, style = parisRoundStroke(1.25f))
    drawPath(curb, HeroLimestoneInk.copy(0.65f), style = parisRoundStroke(0.38f))
}

/** Right foreground Haussmann corner apartment with zinc mansard roof and Left Bank bistro. */
private fun DrawScope.paintRightHaussmannAndBistro() {
    paintRightRoofAndChimney()
    paintRightUpperFacade()
    paintLeftBankBistro()
    paintBistroTables()
}

private fun DrawScope.paintRightRoofAndChimney() {
    paintChimneyStack(x = 69.8f, y = 30.8f, w = 6.8f, h = 6.4f, pots = 4)

    // Upper zinc ridge crown.
    val topSlope =
        Path().apply {
            moveTo(69.0f, 36.8f)
            lineTo(76.8f, 33.4f)
            lineTo(FRAME_RIGHT, 33.4f)
            lineTo(FRAME_RIGHT, 36.2f)
            lineTo(75.4f, 36.2f)
            close()
        }
    drawPath(topSlope, Brush.verticalGradient(listOf(HeroZincLight, HeroZincMid), 33.4f, 36.8f))
    drawPath(topSlope, HeroRoofInk, style = parisRoundStroke(0.42f))

    // Left sunlit mansard skirt & right shaded mansard skirt.
    val leftSkirt =
        Path().apply {
            moveTo(69.0f, 36.8f)
            lineTo(75.4f, 36.2f)
            lineTo(73.4f, 48.6f)
            lineTo(63.4f, 49.4f)
            close()
        }
    drawPath(leftSkirt, Brush.verticalGradient(listOf(HeroZincLight, HeroZincMid), 36.2f, 49.4f))
    val rightSkirt =
        Path().apply {
            moveTo(75.4f, 36.2f)
            lineTo(FRAME_RIGHT, 36.2f)
            lineTo(FRAME_RIGHT, 48.6f)
            lineTo(73.4f, 48.6f)
            close()
        }
    drawPath(rightSkirt, Brush.verticalGradient(listOf(HeroZincMid, HeroZincDeep), 36.2f, 48.6f))
    drawPath(leftSkirt, HeroRoofInk, style = parisRoundStroke(0.45f))
    drawPath(rightSkirt, HeroRoofInk, style = parisRoundStroke(0.45f))

    // Standing zinc seams.
    drawLine(HeroRoofInk.copy(0.45f), Offset(71.8f, 36.5f), Offset(68.2f, 49.0f), 0.28f)
    drawLine(HeroRoofInk.copy(0.45f), Offset(80.2f, 36.2f), Offset(80.2f, 48.6f), 0.28f)

    // Left & right Mansard dormer windows.
    paintMansardDormer(x = 67.2f, y = 40.2f, w = 4.2f, h = 7.6f)
    paintMansardDormer(x = 77.6f, y = 39.2f, w = 5.4f, h = 8.4f)
}

private fun DrawScope.paintMansardDormer(x: Float, y: Float, w: Float, h: Float) {
    val hood =
        Path().apply {
            moveTo(x - 0.5f, y + 1.4f)
            quadraticTo(x + w * 0.5f, y - 0.8f, x + w + 0.5f, y + 1.4f)
            lineTo(x + w, y + h)
            lineTo(x, y + h)
            close()
        }
    drawPath(hood, HeroLimestoneBright)
    drawPath(hood, HeroRoofInk, style = parisRoundStroke(0.38f))
    drawRect(HeroWindowDeep, Offset(x + 0.7f, y + 1.5f), Size(w - 1.4f, h - 2.1f))
    val cx = x + w * 0.5f
    val cy = y + h * 0.52f
    drawLine(HeroLimestoneBright, Offset(cx, y + 1.5f), Offset(cx, y + h - 0.6f), 0.28f)
    drawLine(HeroLimestoneBright, Offset(x + 0.7f, cy), Offset(x + w - 0.7f, cy), 0.28f)
}

private fun DrawScope.paintRightUpperFacade() {
    // Sunlit left corner face & shaded right corner face.
    drawRect(HeroLimestoneBright, Offset(63.4f, 48.6f), Size(10.0f, 25.4f))
    drawRect(HeroLimestoneWarm, Offset(73.4f, 48.6f), Size(FRAME_RIGHT - 73.4f, 25.4f))
    drawLine(HeroLimestoneInk.copy(0.75f), Offset(63.4f, 48.6f), Offset(63.4f, 74.0f), 0.48f)
    drawLine(HeroLimestoneInk.copy(0.55f), Offset(73.4f, 48.6f), Offset(73.4f, 74.0f), 0.36f)

    // Bold Haussmann stone cornice ledges.
    for (cy in floatArrayOf(48.6f, 60.4f, 73.8f)) {
        drawRect(HeroLimestoneShade, Offset(62.4f, cy), Size(FRAME_RIGHT - 62.4f, 1.35f))
        drawLine(HeroLimestoneInk, Offset(62.4f, cy), Offset(FRAME_RIGHT, cy), 0.45f)
        drawLine(
            HeroLimestoneInk.copy(0.68f),
            Offset(62.6f, cy + 1.35f),
            Offset(FRAME_RIGHT, cy + 1.35f),
            0.35f,
        )
    }

    // Upper floor French windows (left & right faces).
    paintFrenchWindow(x = 66.0f, y = 51.0f, w = 4.6f, h = 8.4f, warmGlow = false)
    paintFrenchWindow(x = 77.2f, y = 50.8f, w = 5.4f, h = 8.6f, warmGlow = false)

    // Continuous wrought-iron upper balcony wrapping the building corner.
    drawRect(HeroLimestoneShade.copy(0.9f), Offset(62.0f, 59.3f), Size(FRAME_RIGHT - 62.0f, 1.1f))
    drawLine(HeroIronMain, Offset(62.0f, 55.8f), Offset(FRAME_RIGHT, 55.8f), 0.58f)
    drawLine(HeroIronMain, Offset(62.0f, 59.3f), Offset(FRAME_RIGHT, 59.3f), 0.48f)
    for (i in 0..16) {
        val bx = 62.3f + i * 1.4f
        drawLine(HeroIronMain.copy(0.85f), Offset(bx, 55.8f), Offset(bx, 59.3f), 0.25f)
    }

    // Middle floor French windows: left glowing warm amber, right cool Parisian slate.
    paintFrenchWindow(x = 66.0f, y = 63.0f, w = 4.6f, h = 8.8f, warmGlow = true)
    paintFrenchWindow(x = 77.2f, y = 63.0f, w = 5.4f, h = 8.8f, warmGlow = false)
    // Tiny Juliet balconettes under both middle windows.
    for ((jx, jw) in arrayOf(65.4f to 5.8f, 76.6f to 6.6f)) {
        drawLine(HeroIronMain, Offset(jx, 69.5f), Offset(jx + jw, 69.5f), 0.45f)
        drawLine(HeroIronMain, Offset(jx, 72.1f), Offset(jx + jw, 72.1f), 0.42f)
        for (k in 0..5) {
            val bx = jx + k * (jw / 5f)
            drawLine(HeroIronMain.copy(0.85f), Offset(bx, 69.5f), Offset(bx, 72.1f), 0.24f)
        }
    }
}

private fun DrawScope.paintFrenchWindow(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    warmGlow: Boolean,
) {
    val fill =
        if (warmGlow) {
            Brush.verticalGradient(listOf(HeroCafeGlowBright, HeroCafeGlowWarm), y, y + h)
        } else {
            Brush.verticalGradient(listOf(HeroWindowGlass, HeroWindowDeep), y, y + h)
        }
    drawRect(fill, Offset(x, y), Size(w, h))
    drawLine(HeroLimestoneBright, Offset(x + w * 0.5f, y), Offset(x + w * 0.5f, y + h), 0.30f)
    drawLine(
        HeroLimestoneBright,
        Offset(x, y + h * 0.38f),
        Offset(x + w, y + h * 0.38f),
        0.26f,
    )
    drawRect(HeroLimestoneInk, Offset(x, y), Size(w, h), style = parisRoundStroke(0.35f))
}

private fun DrawScope.paintLeftBankBistro() {
    // Warm timber café storefront housing glowing golden windows.
    drawRect(HeroCafeWood, Offset(63.4f, 79.0f), Size(FRAME_RIGHT - 63.4f, 13.4f))
    drawRect(HeroCafeWoodDeep, Offset(73.2f, 79.0f), Size(2.2f, 13.4f))

    // Warm golden café windows.
    val leftGlow =
        Brush.verticalGradient(listOf(HeroCafeGlowBright, HeroCafeGlowWarm), 80.5f, 91.2f)
    drawRect(leftGlow, Offset(64.8f, 80.4f), Size(7.6f, 10.6f))
    drawRect(leftGlow, Offset(76.4f, 80.4f), Size(7.8f, 10.4f))
    drawLine(HeroCafeWoodDeep, Offset(68.6f, 80.4f), Offset(68.6f, 91.0f), 0.55f)
    drawLine(HeroCafeWoodDeep, Offset(64.8f, 85.4f), Offset(72.4f, 85.4f), 0.42f)
    drawLine(HeroCafeWoodDeep, Offset(76.4f, 85.2f), Offset(84.2f, 85.2f), 0.42f)
    drawRect(
        HeroCafeWoodDeep,
        Offset(63.4f, 79.0f),
        Size(FRAME_RIGHT - 63.4f, 13.4f),
        style = parisRoundStroke(0.45f),
    )

    // Deep burgundy underside shadow beneath the awning.
    val underShadow =
        Path().apply {
            moveTo(58.5f, 79.4f)
            lineTo(73.4f, 79.8f)
            lineTo(73.4f, 81.8f)
            lineTo(63.4f, 81.4f)
            close()
        }
    drawPath(underShadow, HeroAwningRougeDeep)

    // Striped bordeaux-rouge & ivory angled left awning.
    val stripeCount = 9
    for (i in 0 until stripeCount) {
        val t0 = i / stripeCount.toFloat()
        val t1 = (i + 1) / stripeCount.toFloat()
        val stripe =
            Path().apply {
                moveTo(63.6f + t0 * 9.8f, 74.6f)
                lineTo(63.6f + t1 * 9.8f, 74.6f)
                lineTo(58.4f + t1 * 11.4f, 79.5f)
                lineTo(58.4f + t0 * 11.4f, 79.5f)
                close()
            }
        drawPath(stripe, if (i % 2 == 0) HeroAwningRouge else HeroAwningIvory)
    }
    val leftAwningOutline =
        Path().apply {
            moveTo(63.6f, 74.6f)
            lineTo(73.4f, 74.6f)
            lineTo(69.8f, 79.5f)
            lineTo(58.4f, 79.5f)
            close()
        }
    drawPath(leftAwningOutline, HeroAwningRougeDeep, style = parisRoundStroke(0.42f))
    // Scalloped rouge valance strip along the left awning front.
    drawRect(HeroAwningRougeDeep, Offset(58.4f, 79.4f), Size(11.4f, 0.85f))

    // Right solid bordeaux-rouge café awning.
    val rightAwning =
        Path().apply {
            moveTo(73.4f, 74.6f)
            lineTo(FRAME_RIGHT, 74.6f)
            lineTo(FRAME_RIGHT, 80.1f)
            lineTo(74.4f, 80.1f)
            close()
        }
    drawPath(
        rightAwning,
        Brush.verticalGradient(listOf(HeroAwningRouge, HeroAwningRougeDeep), 74.6f, 80.1f),
    )
    drawPath(rightAwning, HeroCafeWoodDeep, style = parisRoundStroke(0.42f))
}

private fun DrawScope.paintBistroTables() {
    paintSingleBistroTable(cx = 64.5f, topY = 89.0f, rx = 2.6f)
    paintSingleBistroTable(cx = 79.2f, topY = 89.6f, rx = 2.9f)
}

private fun DrawScope.paintSingleBistroTable(cx: Float, topY: Float, rx: Float) {
    // Soft ground shadow on the sidewalk.
    drawOval(HeroCurbShade.copy(0.55f), Offset(cx - rx * 1.4f, topY + 3.8f), Size(rx * 2.8f, 1.4f))

    // Miniature flanking café chairs.
    for (side in intArrayOf(-1, 1)) {
        val sx = cx + side * (rx + 0.9f)
        drawLine(HeroCafeWoodDeep, Offset(sx, topY - 0.9f), Offset(sx, topY + 4.0f), 0.40f)
        drawLine(
            HeroCafeWoodDeep,
            Offset(sx - side * 1.2f, topY + 1.4f),
            Offset(sx, topY + 1.4f),
            0.48f,
        )
        drawLine(
            HeroCafeWoodDeep,
            Offset(sx - side * 1.0f, topY + 1.4f),
            Offset(sx - side * 1.0f, topY + 4.0f),
            0.34f,
        )
    }
    // Iron pedestal leg & tripod foot.
    drawLine(HeroIronDark, Offset(cx, topY + 0.7f), Offset(cx, topY + 4.2f), 0.46f)
    drawLine(HeroIronDark, Offset(cx - 1.3f, topY + 4.2f), Offset(cx + 1.3f, topY + 4.2f), 0.42f)
    // Round cream bistro tabletop.
    drawOval(HeroLimestoneBright, Offset(cx - rx, topY - 0.7f), Size(rx * 2f, 1.5f))
    drawOval(
        HeroLimestoneInk,
        Offset(cx - rx, topY - 0.7f),
        Size(rx * 2f, 1.5f),
        style = parisRoundStroke(0.32f),
    )
}

/** Classic Parisian black-iron streetlamp with glowing warm lantern beside the café curb. */
private fun DrawScope.paintParisStreetlamp() {
    // Soft warm lantern aura.
    softGlow(Offset(LAMP_X, LAMP_FLAME_Y), 6.2f, HeroLampGold.copy(alpha = 0.44f))

    // Cast-iron fluted pedestal base & slender post.
    val base =
        Path().apply {
            moveTo(LAMP_X - 1.65f, 93.4f)
            lineTo(LAMP_X + 1.65f, 93.4f)
            lineTo(LAMP_X + 1.1f, 88.2f)
            lineTo(LAMP_X + 0.55f, 71.4f)
            lineTo(LAMP_X - 0.55f, 71.4f)
            lineTo(LAMP_X - 1.1f, 88.2f)
            close()
        }
    drawPath(base, HeroIronDark)
    drawLine(
        HeroIronLight.copy(0.65f),
        Offset(LAMP_X - 0.25f, 72f),
        Offset(LAMP_X - 0.4f, 92f),
        0.26f,
    )
    drawRect(HeroIronMain, Offset(LAMP_X - 1.3f, 87.6f), Size(2.6f, 0.9f))
    drawRect(HeroIronMain, Offset(LAMP_X - 1.15f, 70.8f), Size(2.3f, 0.8f))

    // Hexagonal glowing glass lantern housing.
    val glass =
        Path().apply {
            moveTo(LAMP_X - 1.65f, 66.2f)
            lineTo(LAMP_X + 1.65f, 66.2f)
            lineTo(LAMP_X + 1.05f, 70.8f)
            lineTo(LAMP_X - 1.05f, 70.8f)
            close()
        }
    drawPath(
        glass,
        Brush.radialGradient(listOf(HeroLampFlame, HeroLampGold), Offset(LAMP_X, 68.4f), 2.4f),
    )
    drawPath(glass, HeroIronDark, style = parisRoundStroke(0.45f))
    drawLine(HeroIronDark, Offset(LAMP_X, 66.2f), Offset(LAMP_X, 70.8f), 0.30f)

    // Domed black-iron cupola hood & spire finial.
    val hood =
        Path().apply {
            moveTo(LAMP_X - 2.1f, 66.3f)
            quadraticTo(LAMP_X, 64.0f, LAMP_X + 2.1f, 66.3f)
            close()
        }
    drawPath(hood, HeroIronDark)
    drawLine(HeroIronDark, Offset(LAMP_X, 63.4f), Offset(LAMP_X, 65.2f), 0.48f, StrokeCap.Round)
}

/** Detailed foreground Parisian wrought-iron balcony balustrade railing on the lower left. */
private fun DrawScope.paintBalconyBalustrade() {
    val left = 13.0f
    val right = 49.4f
    val topBarY = 81.8f
    val botBarY = 95.8f

    // Heavy molded top handrail slightly overhanging the frame edge.
    drawRect(HeroIronDark, Offset(11.6f, 80.1f), Size(39.4f, 1.45f))
    drawLine(HeroIronLight.copy(0.75f), Offset(11.8f, 80.45f), Offset(50.8f, 80.45f), 0.38f)

    val ironPath = Path()
    // Inner top & bottom horizontal iron bars and outer stiles.
    ironPath.moveTo(left, topBarY)
    ironPath.lineTo(right, topBarY)
    ironPath.moveTo(left, botBarY)
    ironPath.lineTo(right, botBarY)
    ironPath.moveTo(left, 81.4f)
    ironPath.lineTo(left, FRAME_BOTTOM)
    ironPath.moveTo(right, 81.4f)
    ironPath.lineTo(right, FRAME_BOTTOM)

    val bays = 5
    val bayW = (right - left) / bays
    for (i in 0 until bays) {
        val bx = left + i * bayW
        addBalconyScrollBay(ironPath, bx, topBarY, bayW, botBarY - topBarY)
    }

    drawPath(ironPath, HeroIronDark, style = parisRoundStroke(0.78f))
    drawPath(ironPath, HeroIronMain, style = parisRoundStroke(0.42f))
}

private fun addBalconyScrollBay(path: Path, x: Float, y: Float, w: Float, h: Float) {
    val cx = x + w * 0.5f
    val midY = y + h * 0.5f
    // Vertical bay divider & center spear picket.
    path.moveTo(x + w, y)
    path.lineTo(x + w, y + h)
    path.moveTo(cx, y)
    path.lineTo(cx, y + h)

    // Mirrored Parisian S-volutes and C-scrolls inside each bay.
    for (sx in floatArrayOf(-1f, 1f)) {
        for (sy in floatArrayOf(-1f, 1f)) {
            path.moveTo(cx, midY)
            path.cubicTo(
                cx + sx * w * 0.44f,
                midY + sy * h * 0.06f,
                cx + sx * w * 0.46f,
                midY + sy * h * 0.42f,
                cx + sx * w * 0.16f,
                midY + sy * h * 0.43f,
            )
            path.cubicTo(
                cx + sx * w * 0.04f,
                midY + sy * h * 0.42f,
                cx + sx * w * 0.08f,
                midY + sy * h * 0.24f,
                cx + sx * w * 0.22f,
                midY + sy * h * 0.26f,
            )
        }
    }
    // Center wrought-iron rosette ring.
    path.addOval(Rect(Offset(cx, midY), w * 0.14f))
}

/**
 * Arched Parisian wrought-iron window frame with ornate scrolled spandrels in the upper corners.
 */
private fun DrawScope.paintWroughtIronArchFrame() {
    val frame = Path()
    // Outer rectangular iron frame border.
    frame.addRect(Rect(FRAME_LEFT, FRAME_TOP, FRAME_RIGHT, FRAME_BOTTOM))
    // Semicircular arch sweeping cleanly from left spring to right spring.
    frame.moveTo(FRAME_LEFT, ARCH_SPRING_Y)
    frame.arcTo(Rect(Offset(FRAME_CX, ARCH_SPRING_Y), ARCH_R), 180f, 180f, false)

    // Symmetrical ornate scrolled spandrels tucked in upper-left & upper-right corners.
    val spandrels = Path()
    for (side in intArrayOf(-1, 1)) {
        addArchSpandrelScrolls(spandrels, side.toFloat())
    }

    drawPath(spandrels, HeroIronDark, style = parisRoundStroke(0.95f))
    drawPath(spandrels, HeroIronMain, style = parisRoundStroke(0.55f))
    drawPath(frame, HeroIronDark, style = parisRoundStroke(1.22f))
    drawPath(frame, HeroIronLight.copy(0.65f), style = parisRoundStroke(0.36f))
}

private fun addArchSpandrelScrolls(path: Path, side: Float) {
    fun pt(dxFromCenter: Float, y: Float) = Offset(FRAME_CX + side * dxFromCenter, y)

    // Diagonal corner fleuron vine pointing from the outer corner to the arch tangent point.
    val c0 = pt(35.6f, 4.4f)
    val c1 = pt(25.5f, 14.5f)
    path.moveTo(c0.x, c0.y)
    path.lineTo(c1.x, c1.y)

    // Pair of heart/leaf loops flanking the diagonal corner vine strictly inside the spandrel.
    val a0 = pt(34.6f, 5.4f)
    val a1 = pt(26.2f, 4.8f)
    val a2 = pt(23.4f, 11.4f)
    val a3 = pt(28.4f, 11.2f)
    path.moveTo(a0.x, a0.y)
    path.cubicTo(a1.x, a1.y, a2.x, a2.y, a3.x, a3.y)

    val b0 = pt(34.6f, 5.4f)
    val b1 = pt(35.2f, 14.2f)
    val b2 = pt(28.6f, 17.2f)
    val b3 = pt(28.8f, 11.8f)
    path.moveTo(b0.x, b0.y)
    path.cubicTo(b1.x, b1.y, b2.x, b2.y, b3.x, b3.y)

    // Upper horizontal C-scrolls tucked between top border and arch curve.
    val u0 = pt(24.8f, 4.6f)
    val u1 = pt(19.0f, 4.7f)
    val u2 = pt(17.4f, 7.6f)
    val u3 = pt(21.2f, 8.6f)
    path.moveTo(u0.x, u0.y)
    path.cubicTo(u1.x, u1.y, u2.x, u2.y, u3.x, u3.y)

    val u4 = pt(21.2f, 8.6f)
    val u5 = pt(23.2f, 8.6f)
    val u6 = pt(22.8f, 6.2f)
    val u7 = pt(20.6f, 6.4f)
    path.moveTo(u4.x, u4.y)
    path.cubicTo(u5.x, u5.y, u6.x, u6.y, u7.x, u7.y)

    val u8 = pt(15.6f, 4.5f)
    val u9 = pt(11.4f, 4.6f)
    val u10 = pt(11.8f, 6.1f)
    val u11 = pt(14.0f, 5.4f)
    path.moveTo(u8.x, u8.y)
    path.cubicTo(u9.x, u9.y, u10.x, u10.y, u11.x, u11.y)

    // Side vertical S-scrolls cascading neatly inside the spandrel down to the arch spring.
    val v0 = pt(35.4f, 15.6f)
    val v1 = pt(31.2f, 18.0f)
    val v2 = pt(31.5f, 22.2f)
    val v3 = pt(34.4f, 21.8f)
    path.moveTo(v0.x, v0.y)
    path.cubicTo(v1.x, v1.y, v2.x, v2.y, v3.x, v3.y)

    val v4 = pt(35.5f, 23.8f)
    val v5 = pt(33.2f, 26.2f)
    val v6 = pt(33.8f, 29.8f)
    val v7 = pt(35.4f, 29.0f)
    path.moveTo(v4.x, v4.y)
    path.cubicTo(v5.x, v5.y, v6.x, v6.y, v7.x, v7.y)

    // Terminal dainty curl right at the arch spring point.
    val t0 = pt(35.8f, 37.2f)
    val t1 = pt(34.0f, 38.0f)
    val t2 = pt(34.4f, 39.8f)
    val t3 = pt(35.6f, 39.2f)
    path.moveTo(t0.x, t0.y)
    path.cubicTo(t1.x, t1.y, t2.x, t2.y, t3.x, t3.y)
}

/** Paints the complete Paris morning hero vignette into logical [SCENE_W] x [SCENE_H] space. */
private fun DrawScope.paintScene() {
    paintLimestoneHalo()
    clipRect(FRAME_LEFT, FRAME_TOP, FRAME_RIGHT, FRAME_BOTTOM) {
        paintMorningSky()
        paintEiffelTower()
        paintMidgroundParis()
        paintLeftHaussmann()
        paintBoulevardTrees()
        paintStreetAndSidewalk()
        paintRightHaussmannAndBistro()
        paintParisStreetlamp()
    }
    paintWroughtIronArchFrame()
    paintBalconyBalustrade()
}

private class ParisHeroPlacement(size: Size, frameInset: Float) {
    val unit =
        minOf(
                (size.height - frameInset * 2f) / SCENE_H,
                size.width * SCENE_MAX_WIDTH_FRAC / SCENE_W,
            )
            .coerceAtLeast(0.01f)
    val left = size.width - frameInset - SCENE_W * unit
    val top = ((size.height - SCENE_H * unit) * 0.5f).coerceAtLeast(frameInset)
}

private fun CacheDrawScope.paintParisHeroBitmap(place: ParisHeroPlacement): ImageBitmap? =
    bakeBitmap {
        withTransform({
            translate(place.left, place.top)
            scale(place.unit, place.unit, Offset.Zero)
        }) {
            paintScene()
            // Feather only the leftmost margin smoothly into the ParisIvory card surface.
            val fade =
                Brush.horizontalGradient(
                    listOf(Color.Transparent, Color.Black.copy(0.45f), Color.Black),
                    startX = 0f,
                    endX = 11.5f,
                )
            drawRect(fade, Offset.Zero, Size(SCENE_W, SCENE_H), blendMode = BlendMode.DstIn)
        }
    }

/**
 * Subtle sunlit morning dust motes drifting across the Parisian arch plus a soft Eiffel spire
 * glint, with zero per-frame allocations and smooth sin(PI * cycle) envelopes (zero wrap pops).
 */
private class ParisMorningMotes(private val place: ParisHeroPlacement) {
    fun draw(scope: DrawScope, timeSec: Float) {
        val u = place.unit
        for (i in MorningMotes.indices) {
            val m = MorningMotes[i]
            val cycle = (timeSec * m.speed + m.phase) % 1f
            val cx = place.left + (m.x + sin(timeSec * 0.85f + i * 1.5f) * m.sway) * u
            val cy = place.top + (m.y - cycle * 9.5f) * u
            val envelope = sin(cycle * PI.toFloat()).coerceIn(0f, 1f)
            val alpha = 0.62f * envelope
            scope.drawCircle(HeroLampGold, m.r * 2.1f * u, Offset(cx, cy), alpha = alpha * 0.28f)
            scope.drawCircle(HeroSkyCore, m.r * u, Offset(cx, cy), alpha = alpha)
        }

        // Soft morning glint at the Eiffel Tower spire tip.
        val glintCycle = (timeSec * 0.22f) % 1f
        val glintEnv = sin(glintCycle * PI.toFloat()).coerceIn(0f, 1f)
        val glintAlpha = 0.52f * glintEnv * glintEnv
        val sx = place.left + TOWER_CX * u
        val sy = place.top + (TOWER_SPIRE_Y + 0.6f) * u
        val ray = (1.6f + 0.9f * glintEnv) * u
        scope.drawCircle(HeroSkyCore, 2.2f * u, Offset(sx, sy), alpha = glintAlpha * 0.35f)
        scope.drawLine(
            HeroCloudLight,
            Offset(sx - ray, sy),
            Offset(sx + ray, sy),
            0.35f * u,
            StrokeCap.Round,
            alpha = glintAlpha,
        )
        scope.drawLine(
            HeroCloudLight,
            Offset(sx, sy - ray),
            Offset(sx, sy + ray),
            0.35f * u,
            StrokeCap.Round,
            alpha = glintAlpha,
        )
    }
}

/**
 * Sunlit Parisian morning hero vignette for the Paris theme's Connect hero card: arched
 * wrought-iron window frame with ornate corner spandrels and foreground balcony balustrade framing
 * the Eiffel Tower, cream limestone Haussmann apartments with zinc mansard rooftops, a classic
 * black-iron Parisian streetlamp, and a corner Left Bank café with a striped bordeaux awning.
 */
@Composable
internal fun ParisHeroScene(modifier: Modifier = Modifier) {
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(MOTE_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val place = ParisHeroPlacement(size, frameInset = 5.dp.toPx())
            val scene = paintParisHeroBitmap(place) ?: return@drawWithCache onDrawBehind {}
            val motes = ParisMorningMotes(place)
            onDrawBehind {
                drawImage(scene)
                if (animate) {
                    motes.draw(this, step.longValue / MOTE_FPS)
                }
            }
        },
    )
}
