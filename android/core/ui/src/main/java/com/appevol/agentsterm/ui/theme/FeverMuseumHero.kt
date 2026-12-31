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
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/*
 * The Fever Museum theme's Connect hero: a chiaroscuro weird-Renaissance oil painting inspired by
 * Hieronymus Bosch and Giuseppe Arcimboldo — a floating gilded all-seeing eye in stormy Prussian
 * clouds, a solemn scaled fish perched horizontally atop a fleshy baroque eyeball-creature in a
 * radially pleated Elizabethan ruff and gold-brocaded dark velvet doublet, while a pale Renaissance
 * hand holds a split, dripping scarlet pomegranate at the left edge of the vignette. Static oil
 * brushwork is baked once per size into an ImageBitmap; only subtle golden candlelight dust motes
 * animate in the draw phase with zero per-frame allocations.
 */

private const val MOTE_FPS = 30f
private const val SCENE_W = 104f
private const val SCENE_H = 100f
private const val SCENE_MAX_WIDTH_FRAC = 0.46f
private const val EYE_CX = 59f
private const val EYE_CY = 47.8f
private const val SKY_EYE_CX = 59f
private const val SKY_EYE_CY = 10.6f

// Chiaroscuro sky & aged oil-varnish tones sampled from fever_museum/01_connect.jpg.
private val SkyAbyss = Color(0xFF1A1614)
private val SkyPrussian = Color(0xFF212B32)
private val SkySlate = Color(0xFF36454B)
private val SkyMist = Color(0xFF5D6660)
private val SkyOchreHaze = Color(0xFF9C8B67)
private val SkyAmberGlow = Color(0xFFCFA75E)
private val SkyUmberShadow = Color(0xFF251A13)
private val VarnishWarm = Color(0xFF47311B)

// Antique gold & gilded sky-eye tones.
private val GoldPale = Color(0xFFFFF2C4)
private val GoldBright = Color(0xFFE7C06A)
private val GoldAntique = Color(0xFFB8883C)
private val GoldBronze = Color(0xFF7A5624)
private val GoldShadow = Color(0xFF3C2710)
private val EyeSkyVerdigris = Color(0xFF6B7B58)
private val EyeSkyAmber = Color(0xFFC99842)

// Solemn Renaissance fish palette.
private val FishBackDark = Color(0xFF343B31)
private val FishOliveMid = Color(0xFF61684E)
private val FishPewter = Color(0xFF989A7F)
private val FishSilver = Color(0xFFC5C09D)
private val FishBellyCream = Color(0xFFD5BF95)
private val FishFinCrimson = Color(0xFF9C4634)
private val FishFinRusset = Color(0xFF6B2D21)
private val FishInk = Color(0xFF261D15)

// Sculpted surreal head, fleshy tendrils, giant eyeball & deadpan mouth tones.
private val FleshHighlight = Color(0xFFE9C3A3)
private val FleshWarm = Color(0xFFD19679)
private val FleshMid = Color(0xFFB46F5A)
private val FleshRose = Color(0xFF9A4D41)
private val FleshShadow = Color(0xFF6C3229)
private val FleshDeep = Color(0xFF3D1914)
private val FleshCrease = Color(0xFF260E0B)
private val ScleraLight = Color(0xFFF3EAD4)
private val ScleraWarm = Color(0xFFD9C5A8)
private val ScleraEdge = Color(0xFFA97B66)
private val ScleraShadow = Color(0xFF4A2A20)
private val IrisOuter = Color(0xFF261D15)
private val IrisOlive = Color(0xFF515538)
private val IrisAmber = Color(0xFF97804A)
private val IrisGold = Color(0xFFC8B06F)
private val PupilBlack = Color(0xFF100B08)
private val VeinCrimson = Color(0xFF8C362C)
private val MouthRose = Color(0xFF9B4B40)
private val MouthHighlight = Color(0xFFD08C77)
private val MouthDeep = Color(0xFF3A1612)

// Elizabethan pleated white ivory ruff collar tones.
private val RuffBright = Color(0xFFF8F0DC)
private val RuffIvory = Color(0xFFE6D7BC)
private val RuffParchment = Color(0xFFC3AF8E)
private val RuffTaupe = Color(0xFF8F7B5E)
private val RuffShadow = Color(0xFF554330)
private val RuffDeep = Color(0xFF2A1E15)
private val RuffInk = Color(0xFF3D2E20)

// Ornate dark velvet & crimson brocade doublet tones.
private val VelvetBlack = Color(0xFF15100D)
private val VelvetUmber = Color(0xFF261C15)
private val VelvetWarm = Color(0xFF3C2B1E)
private val CrimsonLight = Color(0xFF9D3022)
private val CrimsonMid = Color(0xFF721C16)
private val CrimsonDeep = Color(0xFF450E0B)
private val CrimsonDark = Color(0xFF270705)
private val BrocadeBronze = Color(0xFF7D5C31)

// Pale Renaissance hand & split dripping scarlet pomegranate tones.
private val SkinAlabaster = Color(0xFFE7CEB3)
private val SkinPeach = Color(0xFFCCA485)
private val SkinOchre = Color(0xFFA2765A)
private val SkinShadow = Color(0xFF6B4330)
private val SkinCrease = Color(0xFF3A1E14)
private val PomSkinBright = Color(0xFFD47254)
private val PomSkinCrimson = Color(0xFF93241A)
private val PomSkinDark = Color(0xFF4A0D0A)
private val PomPith = Color(0xFFE4CA9B)
private val PomRubyBright = Color(0xFFE53625)
private val PomRubyMid = Color(0xFFA91614)
private val PomRubyDeep = Color(0xFF560807)
private val PomGlint = Color(0xFFFFEDE0)

private data class CloudPuff(
    val center: Offset,
    val rx: Float,
    val ry: Float,
    val color: Color,
    val angleDeg: Float = 0f,
)

private data class TendrilSpec(
    val start: Offset,
    val ctrl1: Offset,
    val ctrl2: Offset,
    val tip: Offset,
    val baseW: Float,
    val tipW: Float,
    val darkTint: Float = 0f,
)

private data class ArilSpec(val center: Offset, val rx: Float, val ry: Float, val bright: Boolean)

private data class DustMoteSpec(
    val x: Float,
    val y: Float,
    val r: Float,
    val speed: Float,
    val sway: Float,
    val phase: Float,
    val warm: Boolean,
)

private val CandleMotes =
    arrayOf(
        DustMoteSpec(45f, 18f, 0.56f, 0.09f, 1.4f, 0.04f, true),
        DustMoteSpec(73f, 14f, 0.48f, 0.11f, 1.1f, 0.21f, true),
        DustMoteSpec(34f, 38f, 0.42f, 0.08f, 1.6f, 0.37f, false),
        DustMoteSpec(86f, 44f, 0.52f, 0.10f, 1.2f, 0.52f, true),
        DustMoteSpec(27f, 52f, 0.44f, 0.12f, 0.9f, 0.66f, true),
        DustMoteSpec(66f, 22f, 0.38f, 0.09f, 1.3f, 0.79f, false),
        DustMoteSpec(92f, 66f, 0.46f, 0.07f, 1.1f, 0.88f, false),
        DustMoteSpec(52f, 12f, 0.40f, 0.10f, 1.0f, 0.14f, true),
    )

private val SkyClouds =
    arrayOf(
        CloudPuff(Offset(28f, 24f), 22f, 12f, SkySlate.copy(0.62f), -12f),
        CloudPuff(Offset(44f, 16f), 24f, 10f, SkyMist.copy(0.55f), -6f),
        CloudPuff(Offset(84f, 20f), 25f, 13f, SkySlate.copy(0.68f), 14f),
        CloudPuff(Offset(32f, 42f), 24f, 13f, SkyMist.copy(0.50f), -8f),
        CloudPuff(Offset(88f, 46f), 22f, 14f, SkyOchreHaze.copy(0.42f), 10f),
        CloudPuff(Offset(26f, 60f), 20f, 12f, SkyOchreHaze.copy(0.36f), -10f),
        CloudPuff(Offset(86f, 64f), 24f, 13f, SkyOchreHaze.copy(0.52f), 6f),
        CloudPuff(Offset(58f, 34f), 26f, 14f, SkyOchreHaze.copy(0.44f), 0f),
        CloudPuff(Offset(18f, 34f), 18f, 12f, SkyPrussian.copy(0.70f), -14f),
        CloudPuff(Offset(96f, 32f), 16f, 11f, SkyPrussian.copy(0.62f), 16f),
    )

private val BackHeadTendrils =
    arrayOf(
        TendrilSpec(
            Offset(46f, 40f),
            Offset(37f, 36f),
            Offset(34f, 41f),
            Offset(31f, 39.5f),
            2.6f,
            0.55f,
            0.22f,
        ),
        TendrilSpec(
            Offset(45f, 46.5f),
            Offset(36f, 45.5f),
            Offset(33f, 51.5f),
            Offset(29.5f, 49.5f),
            3.1f,
            0.60f,
            0.15f,
        ),
        TendrilSpec(
            Offset(46.5f, 53f),
            Offset(38.5f, 54.5f),
            Offset(37.5f, 60f),
            Offset(34f, 58.2f),
            2.5f,
            0.55f,
            0.30f,
        ),
        TendrilSpec(
            Offset(71f, 39.5f),
            Offset(79.5f, 36.5f),
            Offset(83f, 41.5f),
            Offset(87.5f, 40.5f),
            2.9f,
            0.62f,
            0.18f,
        ),
        TendrilSpec(
            Offset(72f, 46.5f),
            Offset(81f, 45.5f),
            Offset(84f, 51.5f),
            Offset(88.5f, 48.5f),
            3.0f,
            0.58f,
            0.25f,
        ),
        TendrilSpec(
            Offset(70.5f, 53.5f),
            Offset(78f, 54.5f),
            Offset(80f, 59.5f),
            Offset(84f, 57.5f),
            2.4f,
            0.52f,
            0.35f,
        ),
    )

private val FrontHeadTendrils =
    arrayOf(
        TendrilSpec(
            Offset(48.5f, 38.5f),
            Offset(43f, 37.5f),
            Offset(41.5f, 41.5f),
            Offset(38.8f, 42.6f),
            2.0f,
            0.48f,
            0.05f,
        ),
        TendrilSpec(
            Offset(68.5f, 38.8f),
            Offset(74f, 38.5f),
            Offset(76.5f, 42.2f),
            Offset(79.2f, 43.2f),
            2.1f,
            0.50f,
            0.08f,
        ),
        TendrilSpec(
            Offset(48.5f, 55.5f),
            Offset(43.5f, 57.2f),
            Offset(41.8f, 60.8f),
            Offset(39.4f, 59.8f),
            1.9f,
            0.45f,
            0.18f,
        ),
    )

private val PomegranateArils =
    arrayOf(
        ArilSpec(Offset(25.8f, 58.0f), 1.05f, 0.90f, true),
        ArilSpec(Offset(27.8f, 57.7f), 1.00f, 0.92f, false),
        ArilSpec(Offset(29.6f, 58.6f), 0.98f, 0.88f, true),
        ArilSpec(Offset(25.0f, 59.8f), 1.02f, 0.94f, false),
        ArilSpec(Offset(26.9f, 59.7f), 1.08f, 0.96f, true),
        ArilSpec(Offset(28.8f, 60.0f), 1.02f, 0.90f, true),
        ArilSpec(Offset(30.6f, 60.4f), 0.95f, 0.86f, false),
        ArilSpec(Offset(25.4f, 61.7f), 1.00f, 0.92f, true),
        ArilSpec(Offset(27.3f, 61.6f), 1.05f, 0.94f, false),
        ArilSpec(Offset(29.3f, 61.8f), 1.02f, 0.92f, true),
        ArilSpec(Offset(31.0f, 62.1f), 0.90f, 0.84f, true),
        ArilSpec(Offset(26.4f, 63.4f), 0.96f, 0.88f, false),
        ArilSpec(Offset(28.3f, 63.5f), 1.00f, 0.90f, true),
        ArilSpec(Offset(30.0f, 63.6f), 0.92f, 0.84f, false),
        ArilSpec(Offset(27.4f, 64.9f), 0.88f, 0.78f, true),
        ArilSpec(Offset(29.2f, 64.9f), 0.86f, 0.76f, false),
    )

private fun roundStroke(width: Float) =
    Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun cubicPoint(a: Offset, c1: Offset, c2: Offset, b: Offset, t: Float): Offset {
    val u = 1f - t
    val uu = u * u
    val tt = t * t
    return Offset(
        uu * u * a.x + 3f * uu * t * c1.x + 3f * u * tt * c2.x + tt * t * b.x,
        uu * u * a.y + 3f * uu * t * c1.y + 3f * u * tt * c2.y + tt * t * b.y,
    )
}

private fun cubicTangent(a: Offset, c1: Offset, c2: Offset, b: Offset, t: Float): Offset {
    val u = 1f - t
    return Offset(
        3f * u * u * (c1.x - a.x) + 6f * u * t * (c2.x - c1.x) + 3f * t * t * (b.x - c2.x),
        3f * u * u * (c1.y - a.y) + 6f * u * t * (c2.y - c1.y) + 3f * t * t * (b.y - c2.y),
    )
}

private fun DrawScope.softGlow(center: Offset, radius: Float, color: Color, mid: Float = 0.5f) {
    drawCircle(
        Brush.radialGradient(
            0f to color,
            mid to color.copy(alpha = color.alpha * 0.45f),
            1f to Color.Transparent,
            center = center,
            radius = radius,
        ),
        radius = radius,
        center = center,
    )
}

private fun DrawScope.paintCloudPuff(puff: CloudPuff) {
    withTransform({
        translate(puff.center.x, puff.center.y)
        rotate(puff.angleDeg, Offset.Zero)
        scale(1f, puff.ry / puff.rx, Offset.Zero)
    }) {
        softGlow(Offset.Zero, puff.rx, puff.color, 0.52f)
    }
}

/** Moody chiaroscuro Renaissance sky: Prussian clouds, amber ochre glow, dark umber vignette. */
private fun DrawScope.paintChiaroscuroSky(skyTopY: Float) {
    drawRect(
        Brush.verticalGradient(
            0f to SkyPrussian,
            0.34f to SkySlate,
            0.66f to SkyUmberShadow,
            1f to SkyAbyss,
            startY = skyTopY,
            endY = SCENE_H,
        ),
        topLeft = Offset(0f, skyTopY),
        size = Size(SCENE_W, SCENE_H - skyTopY),
    )
    softGlow(Offset(58f, 36f), 44f, SkyOchreHaze.copy(0.46f), 0.55f)
    softGlow(Offset(SKY_EYE_CX, SKY_EYE_CY + 2f), 26f, SkyAmberGlow.copy(0.56f), 0.42f)
    softGlow(Offset(86f, 62f), 28f, SkyAmberGlow.copy(0.32f), 0.54f)
    for (puff in SkyClouds) paintCloudPuff(puff)
    paintSkyBrushwork()
    // Dark smoky chiaroscuro pockets behind the corners and lower torso.
    softGlow(Offset(10f, 12f), 28f, SkyAbyss.copy(0.76f), 0.55f)
    softGlow(Offset(98f, 8f), 24f, SkyPrussian.copy(0.72f), 0.50f)
    softGlow(Offset(16f, 88f), 32f, SkyAbyss.copy(0.84f), 0.56f)
    softGlow(Offset(96f, 88f), 28f, SkyUmberShadow.copy(0.76f), 0.52f)
}

private fun DrawScope.paintSkyBrushwork() {
    val swirls =
        arrayOf(
            Path().apply {
                moveTo(16f, 30f)
                cubicTo(28f, 22f, 40f, 24f, 49f, 18f)
            },
            Path().apply {
                moveTo(72f, 16f)
                cubicTo(82f, 19f, 90f, 14f, 100f, 22f)
            },
            Path().apply {
                moveTo(20f, 52f)
                cubicTo(32f, 48f, 38f, 44f, 46f, 46f)
            },
            Path().apply {
                moveTo(74f, 56f)
                cubicTo(84f, 52f, 92f, 55f, 102f, 48f)
            },
        )
    for (swirl in swirls) {
        drawPath(swirl, SkyOchreHaze.copy(0.18f), style = roundStroke(4.2f))
        drawPath(swirl, GoldPale.copy(0.08f), style = roundStroke(1.6f))
    }
}

/** Floating gilded all-seeing eye in the upper sky with golden nimbus aureole and amber iris. */
private fun DrawScope.paintFloatingSkyEye() {
    val c = Offset(SKY_EYE_CX, SKY_EYE_CY)
    paintFloatingSkyEyeHalo(c)
    val almond =
        Path().apply {
            moveTo(c.x - 6.0f, c.y + 0.2f)
            cubicTo(c.x - 2.6f, c.y - 3.6f, c.x + 2.6f, c.y - 3.6f, c.x + 6.0f, c.y + 0.2f)
            cubicTo(c.x + 2.6f, c.y + 3.4f, c.x - 2.6f, c.y + 3.4f, c.x - 6.0f, c.y + 0.2f)
            close()
        }
    clipPath(almond) {
        drawRect(
            Brush.radialGradient(
                0f to GoldPale,
                0.65f to RuffIvory,
                1f to GoldAntique,
                center = c,
                radius = 6.2f,
            ),
            Offset(c.x - 6.5f, c.y - 4f),
            Size(13f, 8f),
        )
        drawCircle(
            Brush.radialGradient(
                0f to EyeSkyAmber,
                0.55f to EyeSkyVerdigris,
                0.92f to GoldShadow,
                center = c,
                radius = 2.5f,
            ),
            radius = 2.5f,
            center = c,
        )
        drawCircle(PupilBlack, 1.08f, c)
        drawCircle(GoldPale, 0.44f, Offset(c.x - 0.78f, c.y - 0.72f))
        drawCircle(GoldBright.copy(0.75f), 0.24f, Offset(c.x + 0.82f, c.y + 0.65f))
        drawRect(
            Brush.verticalGradient(
                listOf(GoldShadow.copy(0.55f), Color.Transparent),
                c.y - 3.2f,
                c.y - 0.4f,
            ),
            Offset(c.x - 6.2f, c.y - 3.2f),
            Size(12.4f, 2.8f),
        )
    }
    paintFloatingSkyEyeLids(c, almond)
}

private fun DrawScope.paintFloatingSkyEyeHalo(c: Offset) {
    softGlow(c, 16.5f, GoldAntique.copy(0.45f), 0.44f)
    softGlow(c, 10.5f, GoldBright.copy(0.68f), 0.42f)
    softGlow(c, 6.2f, GoldPale.copy(0.55f), 0.48f)
    for (i in 0 until 12) {
        val a = i * (2f * PI.toFloat() / 12f) + 0.14f
        val inner = 5.4f
        val outer = if (i % 2 == 0) 11.4f else 8.8f
        drawLine(
            GoldBright.copy(alpha = if (i % 2 == 0) 0.28f else 0.18f),
            Offset(c.x + cos(a) * inner, c.y + sin(a) * inner * 0.78f),
            Offset(c.x + cos(a) * outer, c.y + sin(a) * outer * 0.78f),
            strokeWidth = 0.45f,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.paintFloatingSkyEyeLids(c: Offset, almond: Path) {
    drawPath(almond, GoldShadow.copy(0.82f), style = roundStroke(0.52f))
    val upperCrease =
        Path().apply {
            moveTo(c.x - 6.6f, c.y - 0.2f)
            cubicTo(c.x - 3.0f, c.y - 4.7f, c.x + 3.0f, c.y - 4.7f, c.x + 6.6f, c.y - 0.2f)
        }
    drawPath(upperCrease, GoldBronze.copy(0.76f), style = roundStroke(0.45f))
    val lowerRim =
        Path().apply {
            moveTo(c.x - 4.8f, c.y + 1.4f)
            quadraticTo(c.x, c.y + 3.5f, c.x + 4.8f, c.y + 1.4f)
        }
    drawPath(lowerRim, GoldBright.copy(0.72f), style = roundStroke(0.34f))
}

/** Ornate dark velvet & brocade Renaissance doublet with gold trim, chain, and crimson sleeves. */
private fun DrawScope.paintRenaissanceDoublet() {
    val torso =
        Path().apply {
            moveTo(31f, 100f)
            cubicTo(34f, 83f, 39f, 73.5f, 47.5f, 70f)
            lineTo(72.5f, 70f)
            cubicTo(83f, 73f, 92f, 81f, 97f, 100f)
            close()
        }
    drawPath(
        torso,
        Brush.radialGradient(
            0f to VelvetWarm,
            0.55f to VelvetUmber,
            1f to VelvetBlack,
            center = Offset(58f, 82f),
            radius = 36f,
        ),
    )
    paintDoubletSleeves()
    paintDoubletBrocadeAndTrim()
    paintDoubletGoldChain()
}

private fun DrawScope.paintDoubletSleeves() {
    val rightSleeve =
        Path().apply {
            moveTo(74f, 74f)
            cubicTo(84f, 75.5f, 93f, 83f, 97f, 100f)
            lineTo(77f, 100f)
            cubicTo(76f, 90f, 75f, 82f, 74f, 74f)
            close()
        }
    drawPath(
        rightSleeve,
        Brush.linearGradient(
            listOf(CrimsonLight, CrimsonMid, CrimsonDark),
            Offset(76f, 76f),
            Offset(94f, 98f),
        ),
    )
    // Slashed Renaissance brocade bands across right crimson sleeve.
    for (i in 0 until 4) {
        val y0 = 80f + i * 5.2f
        val slash =
            Path().apply {
                moveTo(76.5f + i * 0.8f, y0)
                quadraticTo(83.5f + i * 1.1f, y0 + 1.8f, 90.5f + i * 1.4f, y0 + 5.0f)
            }
        drawPath(slash, CrimsonDark.copy(0.75f), style = roundStroke(1.3f))
        drawPath(slash, GoldAntique.copy(0.68f), style = roundStroke(0.55f))
    }
    val leftSleeve =
        Path().apply {
            moveTo(31f, 100f)
            cubicTo(34f, 86f, 38f, 77f, 44.5f, 74f)
            lineTo(44f, 100f)
            close()
        }
    drawPath(
        leftSleeve,
        Brush.linearGradient(
            listOf(CrimsonMid, CrimsonDeep, CrimsonDark),
            Offset(42f, 76f),
            Offset(33f, 98f),
        ),
    )
    paintDoubletEpaulets()
}

private fun DrawScope.paintDoubletEpaulets() {
    for (side in intArrayOf(-1, 1)) {
        val sx = side.toFloat()
        val ep =
            Path().apply {
                moveTo(58f + sx * 13f, 72.5f)
                quadraticTo(58f + sx * 20f, 76f, 58f + sx * 22.5f, 85f)
            }
        drawPath(ep, VelvetBlack, style = roundStroke(3.4f))
        drawPath(ep, GoldBronze, style = roundStroke(1.8f))
        drawPath(ep, GoldBright.copy(0.82f), style = roundStroke(0.65f))
    }
}

private fun DrawScope.paintDoubletBrocadeAndTrim() {
    // Subtle brocade damask floral flourishes across the dark velvet chest.
    for (side in intArrayOf(-1, 1)) {
        val sx = side.toFloat()
        val motif =
            Path().apply {
                moveTo(58f + sx * 5.2f, 81f)
                cubicTo(
                    58f + sx * 11f,
                    80f,
                    58f + sx * 13f,
                    86f,
                    58f + sx * 8.2f,
                    88f,
                )
                cubicTo(
                    58f + sx * 13.5f,
                    90f,
                    58f + sx * 13f,
                    96f,
                    58f + sx * 6.5f,
                    97.5f,
                )
            }
        drawPath(motif, BrocadeBronze.copy(0.46f), style = roundStroke(0.95f))
        drawCircle(GoldAntique.copy(0.38f), 0.7f, Offset(58f + sx * 9.5f, 84.5f))
        drawCircle(GoldAntique.copy(0.34f), 0.65f, Offset(58f + sx * 10.2f, 93.2f))
    }
    // Central gold-embroidered placket & vertical button row.
    drawLine(GoldShadow, Offset(58.2f, 74f), Offset(58.2f, 100f), strokeWidth = 3.2f)
    for (dx in floatArrayOf(-1.2f, 1.2f)) {
        drawLine(GoldAntique.copy(0.85f), Offset(58.2f + dx, 75f), Offset(58.2f + dx, 100f), 0.45f)
    }
    for (i in 0 until 5) {
        val by = 78.2f + i * 4.8f
        drawCircle(GoldShadow, 1.15f, Offset(58.2f, by + 0.25f))
        drawCircle(GoldAntique, 0.95f, Offset(58.2f, by))
        drawCircle(GoldPale, 0.36f, Offset(57.85f, by - 0.30f))
    }
}

private fun DrawScope.paintDoubletGoldChain() {
    val chain =
        Path().apply {
            moveTo(46.5f, 73f)
            cubicTo(47.5f, 84.5f, 52.5f, 90.2f, 58.2f, 90.4f)
            cubicTo(64.2f, 90.2f, 69.2f, 84.5f, 70.5f, 73f)
        }
    drawPath(chain, VelvetBlack.copy(0.65f), style = roundStroke(2.2f))
    drawPath(chain, GoldBronze, style = roundStroke(1.25f))
    drawPath(chain, GoldBright.copy(0.85f), style = roundStroke(0.55f))
    // Tiny chain link highlights along the U-drape.
    for (i in 0..10) {
        val t = i / 10f
        val ang = PI.toFloat() * (0.08f + t * 0.84f)
        val lx = 58.5f - cos(ang) * 11.4f
        val ly = 74.5f + sin(ang) * 15.8f
        drawCircle(GoldPale.copy(0.80f), 0.42f, Offset(lx, ly))
    }
    // Ornate Renaissance pendant medallion at the sternum.
    val med = Offset(58.2f, 93.4f)
    drawOval(GoldShadow, Offset(med.x - 2.3f, med.y - 2.7f), Size(4.6f, 5.4f))
    drawOval(
        Brush.radialGradient(listOf(GoldPale, GoldAntique, GoldBronze), med, 2.5f),
        Offset(med.x - 2.0f, med.y - 2.4f),
        Size(4.0f, 4.8f),
    )
    drawOval(CrimsonMid, Offset(med.x - 1.0f, med.y - 1.3f), Size(2.0f, 2.6f))
    drawCircle(PomGlint.copy(0.85f), 0.32f, Offset(med.x - 0.35f, med.y - 0.55f))
}

/** Stiff, radially pleated Elizabethan white ivory ruff collar with crisp dark-umber creases. */
private fun DrawScope.paintElizabethanRuff() {
    val cx = 58.6f
    val cy = 64.6f
    // Deep warm cast shadow under the ruff onto the dark velvet doublet.
    drawOval(
        Brush.radialGradient(
            0f to VelvetBlack.copy(0.92f),
            0.72f to VelvetBlack.copy(0.68f),
            1f to Color.Transparent,
            center = Offset(cx, cy + 5.8f),
            radius = 22f,
        ),
        Offset(cx - 21f, cy - 2f),
        Size(42f, 18.5f),
    )
    // Back ruff pleats rising behind the left and right cheekbones.
    paintRuffPleatArc(cx, cy - 0.8f, 17.8f, 8.2f, 188f, 352f, 11, isBack = true)
    // Inner dark collar well behind the neck.
    drawOval(RuffDeep, Offset(cx - 11.5f, cy - 4.4f), Size(23f, 8.6f))
    // Outer lower-tier pleated flutes fanning across the front chest.
    paintRuffPleatArc(cx, cy + 0.4f, 19.6f, 10.6f, -12f, 192f, 18, isBack = false)
    // Secondary crisp inner-tier highlight pleats tucked closer to the jaw.
    paintRuffPleatArc(cx, cy - 0.2f, 14.6f, 7.6f, -4f, 184f, 14, isBack = false)
    // Warm chin-to-ruff contact shadow directly beneath the creature's jaw.
    drawOval(
        Brush.radialGradient(
            0f to FleshCrease.copy(0.82f),
            0.65f to RuffDeep.copy(0.45f),
            1f to Color.Transparent,
            center = Offset(cx - 0.2f, cy + 0.4f),
            radius = 10.5f,
        ),
        Offset(cx - 10.5f, cy - 3.6f),
        Size(21f, 8.2f),
    )
}

private fun DrawScope.paintRuffPleatArc(
    cx: Float,
    cy: Float,
    rx: Float,
    ry: Float,
    startDeg: Float,
    endDeg: Float,
    count: Int,
    isBack: Boolean,
) {
    val step = (endDeg - startDeg) / count
    for (i in 0 until count) {
        val deg = startDeg + (i + 0.5f) * step
        val rad = deg * (PI.toFloat() / 180f)
        val inner = Offset(cx + cos(rad) * rx * 0.46f, cy + sin(rad) * ry * 0.46f)
        val outer = Offset(cx + cos(rad) * rx, cy + sin(rad) * ry)
        val sideRad = (deg + step * 0.48f) * (PI.toFloat() / 180f)
        val otherRad = (deg - step * 0.48f) * (PI.toFloat() / 180f)
        val p1 = Offset(cx + cos(sideRad) * rx * 0.96f, cy + sin(sideRad) * ry * 0.96f)
        val p2 = Offset(cx + cos(otherRad) * rx * 0.96f, cy + sin(otherRad) * ry * 0.96f)
        // Left side catches warm golden key light; right side falls into taupe/umber shade.
        val lit = (0.5f - cos(rad) * 0.46f).coerceIn(0f, 1f)
        val baseLight =
            if (isBack) lerp(RuffShadow, RuffParchment, lit)
            else lerp(RuffParchment, RuffBright, lit)
        val baseDark = if (isBack) RuffDeep else lerp(RuffShadow, RuffTaupe, lit)
        val flute =
            Path().apply {
                moveTo(inner.x, inner.y)
                quadraticTo((inner.x + p1.x) * 0.5f, (inner.y + p1.y) * 0.5f, p1.x, p1.y)
                quadraticTo(outer.x, outer.y + if (isBack) -0.8f else 1.2f, p2.x, p2.y)
                quadraticTo((inner.x + p2.x) * 0.5f, (inner.y + p2.y) * 0.5f, inner.x, inner.y)
                close()
            }
        drawPath(flute, Brush.linearGradient(listOf(baseDark, baseLight), inner, outer))
        // Recessed hollow fold pocket inside each pleated flute.
        val pocket =
            Offset(
                inner.x + (outer.x - inner.x) * 0.72f,
                inner.y + (outer.y - inner.y) * 0.72f,
            )
        drawCircle(RuffDeep.copy(alpha = if (isBack) 0.52f else 0.44f), 0.72f, pocket)
        drawLine(RuffInk.copy(0.66f), inner, p1, strokeWidth = 0.34f, cap = StrokeCap.Round)
        drawLine(
            RuffBright.copy(alpha = if (isBack) 0.25f else 0.62f * lit + 0.18f),
            Offset(inner.x + (outer.x - inner.x) * 0.28f, inner.y + (outer.y - inner.y) * 0.28f),
            p2,
            strokeWidth = 0.36f,
            cap = StrokeCap.Round,
        )
    }
}

/** Surreal fleshy baroque eyeball-creature head with curled tendrils, giant eye & deadpan mouth. */
private fun DrawScope.paintEyeballHead() {
    for (tendril in BackHeadTendrils) paintTaperingTendril(tendril)
    paintSideStalkEye(Offset(76.4f, 41.2f), 2.35f)
    paintSculptedHeadFlesh()
    paintGiantEyeball()
    paintGiantEyelids()
    for (tendril in FrontHeadTendrils) paintTaperingTendril(tendril)
    paintSolemnMouth()
}

private fun DrawScope.paintTaperingTendril(spec: TendrilSpec) {
    val steps = 12
    val leftPts = Array(steps + 1) { Offset.Zero }
    val rightPts = Array(steps + 1) { Offset.Zero }
    for (i in 0..steps) {
        val t = i / steps.toFloat()
        val p = cubicPoint(spec.start, spec.ctrl1, spec.ctrl2, spec.tip, t)
        val tan = cubicTangent(spec.start, spec.ctrl1, spec.ctrl2, spec.tip, t)
        val norm = hypot(tan.x, tan.y).coerceAtLeast(0.001f)
        val nx = -tan.y / norm
        val ny = tan.x / norm
        val w = spec.baseW * (1f - t) + spec.tipW * t
        leftPts[i] = Offset(p.x + nx * w, p.y + ny * w)
        rightPts[i] = Offset(p.x - nx * w, p.y - ny * w)
    }
    val shape =
        Path().apply {
            moveTo(leftPts[0].x, leftPts[0].y)
            for (i in 1..steps) lineTo(leftPts[i].x, leftPts[i].y)
            for (i in steps downTo 0) lineTo(rightPts[i].x, rightPts[i].y)
            close()
        }
    val lit = lerp(FleshWarm, FleshShadow, spec.darkTint)
    val dark = lerp(FleshShadow, FleshDeep, spec.darkTint)
    drawPath(shape, Brush.linearGradient(listOf(lit, FleshMid, dark), spec.start, spec.tip))
    // Soft highlight ridge along the upper edge of the curling fleshy stalk.
    val ridge =
        Path().apply {
            moveTo(spec.start.x, spec.start.y - spec.baseW * 0.35f)
            cubicTo(
                spec.ctrl1.x,
                spec.ctrl1.y - spec.baseW * 0.25f,
                spec.ctrl2.x,
                spec.ctrl2.y - spec.tipW * 0.4f,
                spec.tip.x,
                spec.tip.y,
            )
        }
    drawPath(ridge, FleshHighlight.copy(0.45f * (1f - spec.darkTint)), style = roundStroke(0.55f))
    drawPath(shape, FleshCrease.copy(0.72f), style = roundStroke(0.38f))
    drawCircle(dark, spec.tipW * 1.05f, spec.tip)
}

/** Tiny uncanny secondary eyeball perched on the right fleshy temple stalk. */
private fun DrawScope.paintSideStalkEye(center: Offset, radius: Float) {
    // Organic fleshy stalk anchoring the subsidiary eye into the right temple.
    val stalk =
        Path().apply {
            moveTo(EYE_CX + 12.2f, 43.2f)
            quadraticTo(center.x - 1.5f, center.y + 1.8f, center.x, center.y + 0.6f)
        }
    drawPath(stalk, FleshShadow, style = roundStroke(3.4f))
    drawPath(stalk, FleshMid, style = roundStroke(2.0f))
    drawCircle(FleshShadow, radius * 1.38f, Offset(center.x + 0.3f, center.y + 0.3f))
    drawCircle(
        Brush.radialGradient(listOf(FleshWarm, FleshRose, FleshDeep), center, radius * 1.4f),
        radius * 1.32f,
        center,
    )
    drawCircle(
        Brush.radialGradient(listOf(ScleraLight, ScleraWarm, ScleraEdge), center, radius),
        radius * 0.92f,
        center,
    )
    drawCircle(IrisOlive, radius * 0.48f, Offset(center.x + 0.2f, center.y))
    drawCircle(PupilBlack, radius * 0.24f, Offset(center.x + 0.22f, center.y))
    drawCircle(GoldPale, radius * 0.16f, Offset(center.x - 0.18f, center.y - 0.25f))
    drawCircle(FleshCrease.copy(0.78f), radius * 0.95f, center, style = roundStroke(0.32f))
}

private fun DrawScope.paintSculptedHeadFlesh() {
    val head =
        Path().apply {
            moveTo(EYE_CX, 33.4f)
            cubicTo(EYE_CX + 11.5f, 33.4f, EYE_CX + 15.8f, 40.5f, EYE_CX + 15.4f, 49.0f)
            cubicTo(EYE_CX + 15.0f, 57.5f, EYE_CX + 10.6f, 65.2f, EYE_CX, 66.2f)
            cubicTo(EYE_CX - 10.6f, 65.2f, EYE_CX - 15.0f, 57.5f, EYE_CX - 15.4f, 49.0f)
            cubicTo(EYE_CX - 15.8f, 40.5f, EYE_CX - 11.5f, 33.4f, EYE_CX, 33.4f)
            close()
        }
    drawPath(
        head,
        Brush.radialGradient(
            0f to FleshHighlight,
            0.46f to FleshWarm,
            0.78f to FleshMid,
            1f to FleshShadow,
            center = Offset(EYE_CX - 4.2f, EYE_CY - 4.8f),
            radius = 22f,
        ),
    )
    clipPath(head) { paintHeadChiaroscuroFolds() }
    drawPath(head, FleshCrease.copy(0.75f), style = roundStroke(0.55f))
}

private fun DrawScope.paintHeadChiaroscuroFolds() {
    drawRect(
        Brush.horizontalGradient(
            listOf(Color.Transparent, FleshDeep.copy(0.54f)),
            EYE_CX + 3.5f,
            EYE_CX + 16f,
        ),
        Offset(EYE_CX + 3f, 33f),
        Size(14f, 35f),
    )
    drawRect(
        Brush.verticalGradient(
            listOf(FleshCrease.copy(0.76f), Color.Transparent),
            33.2f,
            39.5f,
        ),
        Offset(EYE_CX - 16f, 33f),
        Size(32f, 6.5f),
    )
    val browHighlight =
        Path().apply {
            moveTo(EYE_CX - 11.2f, EYE_CY - 7.8f)
            cubicTo(
                EYE_CX - 5f,
                EYE_CY - 12.2f,
                EYE_CX + 5f,
                EYE_CY - 12.0f,
                EYE_CX + 10.6f,
                EYE_CY - 7.6f,
            )
        }
    drawPath(browHighlight, FleshHighlight.copy(0.58f), style = roundStroke(2.2f))
    for (side in intArrayOf(-1, 1)) {
        val sx = side.toFloat()
        val cheekFold =
            Path().apply {
                moveTo(EYE_CX + sx * 12.2f, EYE_CY + 3.8f)
                quadraticTo(
                    EYE_CX + sx * 9.5f,
                    EYE_CY + 9.2f,
                    EYE_CX + sx * 5.2f,
                    EYE_CY + 12.4f,
                )
            }
        drawPath(cheekFold, FleshDeep.copy(0.52f), style = roundStroke(0.95f))
    }
}

private fun DrawScope.paintGiantEyeball() {
    val c = Offset(EYE_CX, EYE_CY)
    val aperture =
        Path().apply {
            moveTo(c.x - 10.4f, c.y + 0.3f)
            cubicTo(c.x - 6.2f, c.y - 8.6f, c.x + 6.2f, c.y - 8.6f, c.x + 10.4f, c.y + 0.3f)
            cubicTo(c.x + 6.2f, c.y + 8.4f, c.x - 6.2f, c.y + 8.4f, c.x - 10.4f, c.y + 0.3f)
            close()
        }
    clipPath(aperture) {
        // Spherical 3D sclera shading.
        drawCircle(
            Brush.radialGradient(
                0f to ScleraLight,
                0.56f to ScleraWarm,
                0.86f to ScleraEdge,
                1f to ScleraShadow,
                center = Offset(c.x - 2.2f, c.y - 1.5f),
                radius = 11.4f,
            ),
            radius = 11.4f,
            center = c,
        )
        // Subtle painterly sclera capillaries creeping from the corners.
        paintScleraVeins(c)
        // Moist crimson caruncles at the inner/outer eye corners.
        drawCircle(FleshRose.copy(0.72f), 1.8f, Offset(c.x - 9.8f, c.y + 0.3f))
        drawCircle(FleshRose.copy(0.62f), 1.6f, Offset(c.x + 9.8f, c.y + 0.3f))
        // Deep antique-olive & ochre iris + crisp pupil + specular reflections.
        paintGiantIris(Offset(c.x, c.y + 0.25f))
        // Overhanging upper eyelid cast shadow across top of the eyeball.
        drawOval(
            Brush.verticalGradient(
                listOf(FleshCrease.copy(0.62f), ScleraShadow.copy(0.28f), Color.Transparent),
                c.y - 8.8f,
                c.y - 2.2f,
            ),
            Offset(c.x - 11f, c.y - 9.2f),
            Size(22f, 7.2f),
        )
    }
}

private fun DrawScope.paintScleraVeins(c: Offset) {
    val veins =
        arrayOf(
            Path().apply {
                moveTo(c.x - 9.6f, c.y - 0.6f)
                quadraticTo(c.x - 7.4f, c.y - 1.4f, c.x - 5.8f, c.y - 0.4f)
            },
            Path().apply {
                moveTo(c.x - 9.2f, c.y + 1.4f)
                quadraticTo(c.x - 7.0f, c.y + 2.2f, c.x - 5.4f, c.y + 1.1f)
            },
            Path().apply {
                moveTo(c.x + 9.5f, c.y - 0.5f)
                quadraticTo(c.x + 7.2f, c.y - 1.3f, c.x + 5.7f, c.y - 0.3f)
            },
            Path().apply {
                moveTo(c.x + 9.0f, c.y + 1.6f)
                quadraticTo(c.x + 7.1f, c.y + 2.1f, c.x + 5.5f, c.y + 1.3f)
            },
        )
    for (v in veins) drawPath(v, VeinCrimson.copy(0.32f), style = roundStroke(0.24f))
}

private fun DrawScope.paintGiantIris(center: Offset) {
    val r = 4.95f
    drawCircle(
        Brush.radialGradient(
            0f to IrisGold,
            0.48f to IrisAmber,
            0.78f to IrisOlive,
            0.94f to IrisOuter,
            1f to IrisOuter,
            center = center,
            radius = r,
        ),
        radius = r,
        center = center,
    )
    // Radial painterly iris fibers.
    for (i in 0 until 28) {
        val a = i * (2f * PI.toFloat() / 28f)
        val col = if (i % 2 == 0) IrisGold.copy(0.32f) else IrisOuter.copy(0.35f)
        drawLine(
            col,
            Offset(center.x + cos(a) * 2.1f, center.y + sin(a) * 2.1f),
            Offset(center.x + cos(a) * 4.45f, center.y + sin(a) * 4.45f),
            strokeWidth = 0.24f,
            cap = StrokeCap.Round,
        )
    }
    // Lower-right warm bounce glow inside the iris.
    softGlow(Offset(center.x + 1.6f, center.y + 1.8f), 2.5f, GoldBright.copy(0.45f), 0.45f)
    // Crisp limbal ring & velvety black pupil.
    drawCircle(IrisOuter.copy(0.88f), r, center, style = roundStroke(0.48f))
    drawCircle(PupilBlack, 2.22f, center)
    // Wet pearl specular window reflection (upper-left) + secondary sparkle.
    val glint =
        Path().apply {
            moveTo(center.x - 2.35f, center.y - 1.35f)
            quadraticTo(center.x - 1.85f, center.y - 2.55f, center.x - 0.80f, center.y - 2.15f)
            quadraticTo(center.x - 1.15f, center.y - 1.15f, center.x - 2.35f, center.y - 1.35f)
            close()
        }
    drawPath(glint, GoldPale.copy(0.92f))
    drawCircle(Color.White.copy(0.96f), 0.62f, Offset(center.x - 1.45f, center.y - 1.65f))
    drawCircle(GoldPale.copy(0.75f), 0.32f, Offset(center.x + 1.55f, center.y + 1.45f))
}

private fun DrawScope.paintGiantEyelids() {
    val c = Offset(EYE_CX, EYE_CY)
    // Thick folded upper lid rim & heavy Mannerist upper crease.
    val upperLid =
        Path().apply {
            moveTo(c.x - 10.6f, c.y + 0.3f)
            cubicTo(c.x - 6.2f, c.y - 8.8f, c.x + 6.2f, c.y - 8.8f, c.x + 10.6f, c.y + 0.3f)
        }
    drawPath(upperLid, FleshHighlight.copy(0.65f), style = roundStroke(1.55f))
    drawPath(upperLid, FleshCrease.copy(0.88f), style = roundStroke(0.68f))
    val upperFold =
        Path().apply {
            moveTo(c.x - 11.4f, c.y - 1.4f)
            cubicTo(c.x - 6.4f, c.y - 11.0f, c.x + 6.4f, c.y - 11.0f, c.x + 11.4f, c.y - 1.4f)
        }
    drawPath(upperFold, FleshDeep.copy(0.76f), style = roundStroke(0.92f))
    // Swollen lower lid rim & painterly under-eye pouch fold.
    val lowerLid =
        Path().apply {
            moveTo(c.x - 10.2f, c.y + 0.5f)
            cubicTo(c.x - 6.0f, c.y + 8.6f, c.x + 6.0f, c.y + 8.6f, c.x + 10.2f, c.y + 0.5f)
        }
    drawPath(lowerLid, FleshWarm.copy(0.80f), style = roundStroke(1.25f))
    drawPath(lowerLid, FleshRose.copy(0.75f), style = roundStroke(0.45f))
    val lowerBag =
        Path().apply {
            moveTo(c.x - 9.8f, c.y + 3.2f)
            cubicTo(c.x - 5.2f, c.y + 10.6f, c.x + 5.2f, c.y + 10.6f, c.x + 9.8f, c.y + 3.2f)
        }
    drawPath(lowerBag, FleshDeep.copy(0.58f), style = roundStroke(0.72f))
}

private fun DrawScope.paintSolemnMouth() {
    val mx = EYE_CX - 0.1f
    val my = 60.4f
    // Subtle philtrum depression above upper lip.
    drawLine(
        FleshShadow.copy(0.45f),
        Offset(mx - 0.9f, my - 2.3f),
        Offset(mx - 0.6f, my - 0.6f),
        0.45f,
    )
    drawLine(
        FleshShadow.copy(0.45f),
        Offset(mx + 0.9f, my - 2.3f),
        Offset(mx + 0.6f, my - 0.6f),
        0.45f,
    )
    val upperLip =
        Path().apply {
            moveTo(mx - 4.4f, my + 0.4f)
            cubicTo(mx - 2.4f, my - 0.9f, mx - 0.8f, my - 0.9f, mx, my - 0.35f)
            cubicTo(mx + 0.8f, my - 0.9f, mx + 2.4f, my - 0.9f, mx + 4.4f, my + 0.4f)
            quadraticTo(mx, my + 0.9f, mx - 4.4f, my + 0.4f)
            close()
        }
    drawPath(upperLip, MouthRose)
    val lowerLip =
        Path().apply {
            moveTo(mx - 4.1f, my + 0.5f)
            quadraticTo(mx, my + 0.9f, mx + 4.1f, my + 0.5f)
            cubicTo(mx + 2.2f, my + 2.4f, mx - 2.2f, my + 2.4f, mx - 4.1f, my + 0.5f)
            close()
        }
    drawPath(
        lowerLip,
        Brush.verticalGradient(listOf(MouthHighlight, MouthRose), my + 0.5f, my + 2.4f),
    )
    // Crisp solemn mouth parting line & downturned corners.
    val part =
        Path().apply {
            moveTo(mx - 4.6f, my + 0.65f)
            quadraticTo(mx, my + 0.25f, mx + 4.6f, my + 0.65f)
        }
    drawPath(part, MouthDeep, style = roundStroke(0.48f))
    drawLine(
        FleshHighlight.copy(0.65f),
        Offset(mx - 1.6f, my + 1.25f),
        Offset(mx + 1.2f, my + 1.25f),
        0.42f,
        StrokeCap.Round,
    )
    // Shadow dimple under lower lip resting above the chin.
    drawOval(FleshDeep.copy(0.55f), Offset(mx - 2.4f, my + 2.3f), Size(4.8f, 1.15f))
}

/** Solemn Renaissance fish perched horizontally atop the creature's head, facing left. */
private fun DrawScope.paintRenaissanceFish() {
    paintFishFins()
    val body =
        Path().apply {
            moveTo(35.0f, 28.4f)
            cubicTo(40.5f, 21.8f, 52.5f, 19.6f, 65.5f, 21.8f)
            cubicTo(72.5f, 23.0f, 77.2f, 25.4f, 80.4f, 26.8f)
            lineTo(80.4f, 30.8f)
            cubicTo(75.8f, 32.0f, 70.5f, 34.4f, 61.5f, 35.2f)
            cubicTo(49.5f, 36.2f, 40.0f, 33.4f, 35.0f, 28.4f)
            close()
        }
    drawPath(
        body,
        Brush.verticalGradient(
            0f to FishBackDark,
            0.34f to FishOliveMid,
            0.60f to FishPewter,
            0.84f to FishBellyCream,
            1f to FishInk,
            startY = 20f,
            endY = 36f,
        ),
    )
    clipPath(body) {
        // Metallic silver flank catchlight along the upper-middle curve.
        drawOval(
            Brush.radialGradient(
                0f to FishSilver.copy(0.74f),
                0.65f to FishPewter.copy(0.32f),
                1f to Color.Transparent,
                center = Offset(55f, 26.4f),
                radius = 18f,
            ),
            Offset(37f, 22f),
            Size(36f, 9f),
        )
        paintFishScalesAndGills()
        // Warm contact shadow along the fish's belly where it sits on the head.
        drawRect(
            Brush.verticalGradient(
                listOf(Color.Transparent, FleshCrease.copy(0.58f)),
                32.2f,
                35.8f,
            ),
            Offset(35f, 32f),
            Size(46f, 4f),
        )
    }
    drawPath(body, FishInk.copy(0.84f), style = roundStroke(0.55f))
    paintFishFace()
}

private fun DrawScope.paintFishFins() {
    // Sweeping ribbed dorsal fin atop the fish's spine.
    val dorsal =
        Path().apply {
            moveTo(50.5f, 21.8f)
            cubicTo(55.5f, 17.6f, 65.5f, 17.4f, 73.5f, 21.2f)
            lineTo(71.2f, 23.6f)
            close()
        }
    drawPath(
        dorsal,
        Brush.verticalGradient(listOf(FishFinCrimson, FishOliveMid, FishBackDark), 17.5f, 23.6f),
    )
    for (i in 0..7) {
        val x0 = 52.5f + i * 2.5f
        drawLine(
            FishInk.copy(0.58f),
            Offset(x0, 22.0f),
            Offset(x0 + 2.2f, 18.4f + i * 0.25f),
            0.34f,
        )
    }
    drawPath(dorsal, FishInk.copy(0.75f), style = roundStroke(0.40f))
    // Forked crimson-terracotta Renaissance tail fin.
    val tail =
        Path().apply {
            moveTo(79.4f, 26.8f)
            cubicTo(84.2f, 24.4f, 88.4f, 21.2f, 92.2f, 20.6f)
            cubicTo(89.8f, 25.0f, 89.2f, 27.6f, 87.4f, 29.0f)
            cubicTo(89.2f, 30.8f, 90.0f, 33.4f, 91.6f, 36.8f)
            cubicTo(87.2f, 35.6f, 83.2f, 32.8f, 79.4f, 30.8f)
            close()
        }
    drawPath(
        tail,
        Brush.horizontalGradient(listOf(FishOliveMid, FishFinCrimson, FishFinRusset), 79f, 92.5f),
    )
    for (i in -3..3) {
        val ty = 28.8f + i * 2.2f
        drawLine(FishInk.copy(0.55f), Offset(79.8f, 28.8f + i * 0.4f), Offset(90.6f, ty), 0.32f)
    }
    drawPath(tail, FishInk.copy(0.78f), style = roundStroke(0.42f))
    paintFishBellyFins()
}

private fun DrawScope.paintFishBellyFins() {
    val pectoral =
        Path().apply {
            moveTo(50.0f, 32.8f)
            cubicTo(52.5f, 36.8f, 57.5f, 37.8f, 60.2f, 34.4f)
            close()
        }
    drawPath(pectoral, FishFinCrimson.copy(0.88f))
    drawPath(pectoral, FishInk.copy(0.75f), style = roundStroke(0.36f))
    val anal =
        Path().apply {
            moveTo(69.5f, 33.4f)
            cubicTo(72.0f, 36.4f, 75.8f, 36.2f, 77.6f, 32.2f)
            close()
        }
    drawPath(anal, FishFinRusset.copy(0.85f))
    drawPath(anal, FishInk.copy(0.72f), style = roundStroke(0.34f))
}

private fun DrawScope.paintFishScalesAndGills() {
    // Imbricated crescent scales behind the gill plate.
    val scaleInk = Path()
    val scaleShine = Path()
    for (row in 0..4) {
        val y = 23.0f + row * 2.35f
        val xShift = if (row % 2 == 0) 0f else 1.25f
        for (col in 0..11) {
            val x = 48.2f + col * 2.55f + xShift
            scaleInk.addArc(Rect(x - 1.3f, y - 1.15f, x + 1.3f, y + 1.15f), -62f, 124f)
            scaleShine.addArc(Rect(x - 1.55f, y - 1.0f, x + 1.05f, y + 1.0f), -48f, 88f)
        }
    }
    drawPath(scaleInk, FishInk.copy(0.36f), style = roundStroke(0.30f))
    drawPath(scaleShine, FishSilver.copy(0.38f), style = roundStroke(0.24f))
    // Curved double-creased operculum gill plate.
    val gill =
        Path().apply {
            moveTo(46.2f, 22.8f)
            cubicTo(49.2f, 26.2f, 49.0f, 31.2f, 45.4f, 34.0f)
        }
    drawPath(gill, FishInk.copy(0.72f), style = roundStroke(0.62f))
    val gillHighlight =
        Path().apply {
            moveTo(45.3f, 23.4f)
            cubicTo(48.0f, 26.4f, 47.8f, 30.8f, 44.6f, 33.4f)
        }
    drawPath(gillHighlight, FishSilver.copy(0.55f), style = roundStroke(0.45f))
}

private fun DrawScope.paintFishFace() {
    // Solemn downturned Renaissance fish mouth.
    val mouth =
        Path().apply {
            moveTo(35.3f, 29.0f)
            quadraticTo(38.0f, 29.5f, 40.4f, 30.8f)
        }
    drawPath(mouth, FishInk, style = roundStroke(0.58f))
    drawLine(FishBellyCream.copy(0.65f), Offset(35.8f, 29.6f), Offset(39.6f, 31.0f), 0.35f)
    // Nostril speck.
    drawCircle(FishInk.copy(0.75f), 0.36f, Offset(38.0f, 27.1f))
    // Deadpan round fish eye.
    val eye = Offset(42.2f, 26.6f)
    drawCircle(FishInk, 2.05f, eye)
    drawCircle(
        Brush.radialGradient(listOf(GoldPale, GoldBright, GoldBronze), eye, 1.85f),
        1.78f,
        eye,
    )
    drawCircle(PupilBlack, 0.96f, Offset(eye.x - 0.12f, eye.y))
    drawCircle(Color.White.copy(0.92f), 0.34f, Offset(eye.x - 0.56f, eye.y - 0.48f))
}

/** Pale Renaissance hand at the left edge cradling a split, dripping scarlet pomegranate. */
private fun DrawScope.paintHandAndPomegranate() {
    paintHandBackFingers()
    paintSplitPomegranate()
    paintHandWristAndFrontFingers()
}

private fun DrawScope.paintHandBackFingers() {
    // Forefinger & middle finger tips cradling the left-rear rim of the pomegranate.
    val backFinger1 =
        Path().apply {
            moveTo(22.2f, 69.5f)
            cubicTo(18.8f, 66.8f, 17.8f, 63.0f, 19.0f, 60.2f)
            cubicTo(20.0f, 59.6f, 21.2f, 60.8f, 21.8f, 63.2f)
            lineTo(24.0f, 68.5f)
            close()
        }
    val fingerBrush1 =
        Brush.linearGradient(listOf(SkinPeach, SkinShadow), Offset(18.6f, 60f), Offset(23.6f, 69f))
    drawPath(backFinger1, fingerBrush1)
    drawPath(backFinger1, SkinCrease.copy(0.72f), style = roundStroke(0.38f))
    val backFinger2 =
        Path().apply {
            moveTo(23.6f, 71.5f)
            cubicTo(19.4f, 69.2f, 18.1f, 66.0f, 18.8f, 63.4f)
            cubicTo(20.0f, 63.2f, 21.4f, 64.8f, 22.6f, 67.2f)
            lineTo(25.2f, 70.8f)
            close()
        }
    val fingerBrush2 =
        Brush.linearGradient(
            listOf(SkinAlabaster, SkinOchre),
            Offset(18.6f, 63f),
            Offset(24.6f, 71f),
        )
    drawPath(backFinger2, fingerBrush2)
    drawPath(backFinger2, SkinCrease.copy(0.72f), style = roundStroke(0.38f))
}

private fun DrawScope.paintSplitPomegranate() {
    val c = Offset(27.0f, 60.6f)
    // Calyx crown jutting out at the upper-left.
    val calyx =
        Path().apply {
            moveTo(21.4f, 55.6f)
            lineTo(19.8f, 53.0f)
            lineTo(21.8f, 53.6f)
            lineTo(22.4f, 51.8f)
            lineTo(23.6f, 53.6f)
            lineTo(25.2f, 52.8f)
            lineTo(24.2f, 55.2f)
            close()
        }
    val calyxBrush =
        Brush.linearGradient(
            listOf(PomSkinBright, PomSkinDark),
            Offset(20.6f, 52f),
            Offset(24.6f, 56f),
        )
    drawPath(calyx, calyxBrush)
    drawPath(calyx, FleshCrease.copy(0.8f), style = roundStroke(0.35f))
    // Rounded leathery crimson pomegranate body.
    val body =
        Path().apply {
            moveTo(c.x - 6.8f, c.y - 0.8f)
            cubicTo(c.x - 7.0f, c.y - 6.4f, c.x - 1.2f, c.y - 7.8f, c.x + 3.4f, c.y - 5.4f)
            cubicTo(c.x + 7.2f, c.y - 3.2f, c.x + 7.6f, c.y + 3.4f, c.x + 3.8f, c.y + 6.4f)
            cubicTo(c.x - 0.4f, c.y + 8.0f, c.x - 6.6f, c.y + 5.2f, c.x - 6.8f, c.y - 0.8f)
            close()
        }
    drawPath(
        body,
        Brush.radialGradient(
            0f to PomSkinBright,
            0.48f to PomSkinCrimson,
            0.90f to PomSkinDark,
            1f to CrimsonDark,
            center = Offset(c.x - 2.6f, c.y - 2.8f),
            radius = 9.2f,
        ),
    )
    paintPomegranateInterior(c)
    drawOval(PomGlint.copy(0.34f), Offset(c.x - 5.2f, c.y - 4.4f), Size(2.6f, 1.5f))
    drawPath(body, CrimsonDark.copy(0.86f), style = roundStroke(0.45f))
    paintPomegranateDrops(c)
}

private fun DrawScope.paintPomegranateInterior(c: Offset) {
    // Split open glowing ruby cavity facing right-front.
    val cavity =
        Path().apply {
            moveTo(c.x - 1.8f, c.y - 4.2f)
            cubicTo(c.x + 3.2f, c.y - 4.8f, c.x + 6.2f, c.y - 1.0f, c.x + 5.0f, c.y + 3.6f)
            cubicTo(c.x + 3.6f, c.y + 6.2f, c.x - 1.2f, c.y + 5.6f, c.x - 2.8f, c.y + 2.4f)
            cubicTo(c.x - 3.6f, c.y - 0.2f, c.x - 3.0f, c.y - 2.8f, c.x - 1.8f, c.y - 4.2f)
            close()
        }
    drawPath(cavity, PomPith, style = roundStroke(1.35f))
    drawPath(
        cavity,
        Brush.radialGradient(
            0f to PomRubyBright,
            0.62f to PomRubyMid,
            1f to PomRubyDeep,
            center = Offset(c.x + 1.4f, c.y + 0.6f),
            radius = 5.4f,
        ),
    )
    drawLine(
        PomPith.copy(0.75f),
        Offset(c.x - 2.0f, c.y + 0.6f),
        Offset(c.x + 4.8f, c.y + 0.2f),
        0.45f,
    )
    drawLine(
        PomPith.copy(0.68f),
        Offset(c.x + 1.0f, c.y - 3.6f),
        Offset(c.x + 0.8f, c.y + 4.8f),
        0.42f,
    )
    for (aril in PomegranateArils) {
        val fill = if (aril.bright) PomRubyBright else PomRubyMid
        drawOval(
            PomRubyDeep,
            Offset(aril.center.x - aril.rx * 1.08f, aril.center.y - aril.ry * 1.08f),
            Size(aril.rx * 2.16f, aril.ry * 2.16f),
        )
        drawOval(
            fill,
            Offset(aril.center.x - aril.rx, aril.center.y - aril.ry),
            Size(aril.rx * 2f, aril.ry * 2f),
        )
        drawCircle(
            PomGlint.copy(alpha = if (aril.bright) 0.92f else 0.56f),
            0.28f,
            Offset(aril.center.x - aril.rx * 0.34f, aril.center.y - aril.ry * 0.32f),
        )
    }
}

private fun DrawScope.paintPomegranateDrops(c: Offset) {
    val drip1 =
        Path().apply {
            moveTo(c.x + 2.4f, c.y + 6.0f)
            cubicTo(c.x + 3.4f, c.y + 7.6f, c.x + 3.5f, c.y + 9.4f, c.x + 2.4f, c.y + 9.6f)
            cubicTo(c.x + 1.3f, c.y + 9.4f, c.x + 1.4f, c.y + 7.6f, c.x + 2.4f, c.y + 6.0f)
            close()
        }
    drawPath(drip1, Brush.verticalGradient(listOf(PomRubyMid, PomRubyBright), c.y + 6f, c.y + 9.6f))
    drawCircle(PomGlint, 0.28f, Offset(c.x + 2.1f, c.y + 8.3f))
    val drip2 =
        Path().apply {
            moveTo(c.x + 2.8f, c.y + 10.6f)
            cubicTo(c.x + 3.5f, c.y + 11.7f, c.x + 3.5f, c.y + 12.8f, c.x + 2.8f, c.y + 13.0f)
            cubicTo(c.x + 2.1f, c.y + 12.8f, c.x + 2.1f, c.y + 11.7f, c.x + 2.8f, c.y + 10.6f)
            close()
        }
    drawPath(drip2, PomRubyBright)
    drawCircle(PomGlint.copy(0.9f), 0.22f, Offset(c.x + 2.55f, c.y + 12.1f))
}

private fun DrawScope.paintHandWristAndFrontFingers() {
    val palmAndWrist =
        Path().apply {
            moveTo(29.6f, 100f)
            cubicTo(28.8f, 92f, 27.0f, 84.5f, 24.2f, 78.5f)
            cubicTo(21.8f, 74.2f, 20.4f, 71.0f, 21.2f, 67.6f)
            cubicTo(22.4f, 67.2f, 24.0f, 69.2f, 25.6f, 71.2f)
            cubicTo(27.2f, 68.5f, 30.2f, 67.6f, 32.4f, 65.2f)
            cubicTo(33.8f, 64.4f, 34.8f, 65.6f, 34.2f, 67.8f)
            cubicTo(33.0f, 71.6f, 32.4f, 76.2f, 33.4f, 82.0f)
            cubicTo(34.6f, 88.5f, 37.0f, 94.5f, 38.8f, 100f)
            close()
        }
    drawPath(
        palmAndWrist,
        Brush.linearGradient(
            listOf(SkinAlabaster, SkinPeach, SkinOchre, SkinShadow),
            Offset(20.6f, 66f),
            Offset(37.6f, 98f),
        ),
    )
    softGlow(Offset(28.1f, 74.5f), 4.8f, SkinShadow.copy(0.55f), 0.50f)
    val frontFinger =
        Path().apply {
            moveTo(25.1f, 75.5f)
            cubicTo(21.2f, 73.2f, 19.8f, 70.2f, 20.8f, 67.4f)
            cubicTo(22.1f, 67.4f, 23.8f, 69.8f, 26.0f, 72.5f)
        }
    drawPath(frontFinger, SkinAlabaster.copy(0.75f), style = roundStroke(0.95f))
    val thumbEdge =
        Path().apply {
            moveTo(29.8f, 74.5f)
            cubicTo(31.0f, 70.2f, 32.2f, 67.0f, 33.7f, 65.4f)
        }
    drawPath(thumbEdge, SkinAlabaster.copy(0.68f), style = roundStroke(0.85f))
    drawPath(palmAndWrist, SkinCrease.copy(0.76f), style = roundStroke(0.45f))
    paintWristCuff()
}

private fun DrawScope.paintWristCuff() {
    val cuff =
        Path().apply {
            moveTo(28.8f, 92.2f)
            quadraticTo(33.4f, 90.0f, 37.0f, 91.5f)
            lineTo(39.4f, 100f)
            lineTo(29.2f, 100f)
            close()
        }
    drawPath(cuff, VelvetUmber)
    drawPath(
        Path().apply {
            moveTo(28.8f, 92.2f)
            quadraticTo(33.4f, 90.0f, 37.0f, 91.5f)
        },
        GoldAntique,
        style = roundStroke(0.75f),
    )
}

/** Subtle aged museum oil-varnish sheen & dark warm chiaroscuro vignette unifying every layer. */
private fun DrawScope.paintFinalChiaroscuroGlaze(skyTopY: Float) {
    drawRect(
        Brush.radialGradient(
            0f to GoldBright.copy(0.06f),
            0.55f to VarnishWarm.copy(0.08f),
            1f to SkyAbyss.copy(0.36f),
            center = Offset(55f, 44f),
            radius = 66f,
        ),
        topLeft = Offset(0f, skyTopY),
        size = Size(SCENE_W, SCENE_H - skyTopY),
    )
    // Subtle dark vignette hugging the bottom and right frame edges.
    drawRect(
        Brush.verticalGradient(
            listOf(Color.Transparent, SkyAbyss.copy(0.42f)),
            startY = 86f,
            endY = SCENE_H,
        ),
        topLeft = Offset(0f, 86f),
        size = Size(SCENE_W, SCENE_H - 86f),
    )
}

/** Paints the full Fever Museum weird-Renaissance oil painting into logical scene coordinates. */
private fun DrawScope.paintScene(skyTopY: Float) {
    paintChiaroscuroSky(skyTopY)
    paintFloatingSkyEye()
    paintRenaissanceDoublet()
    paintElizabethanRuff()
    paintEyeballHead()
    paintRenaissanceFish()
    paintHandAndPomegranate()
    paintFinalChiaroscuroGlaze(skyTopY)
}

private class FeverMuseumHeroPlacement(size: Size, val frameInset: Float) {
    val unit =
        minOf(
                (size.height - frameInset * 2f) / SCENE_H,
                size.width * SCENE_MAX_WIDTH_FRAC / SCENE_W,
            )
            .coerceAtLeast(0.01f)
    val left = size.width - frameInset - SCENE_W * unit
    val top = size.height - frameInset - SCENE_H * unit
    val skyTopY = minOf(0f, (frameInset - top) / unit)
}

private fun CacheDrawScope.paintFeverMuseumHeroBitmap(
    place: FeverMuseumHeroPlacement,
): ImageBitmap? = bakeBitmap {
    withTransform({
        translate(place.left, place.top)
        scale(place.unit, place.unit, Offset.Zero)
    }) {
        paintScene(place.skyTopY)
        // Smoothly feather the left edge of the vignette into the dark walnut card surface.
        val fade =
            Brush.horizontalGradient(
                0f to Color.Transparent,
                0.35f to Color.Black.copy(0.28f),
                0.72f to Color.Black.copy(0.82f),
                1f to Color.Black,
                startX = 0f,
                endX = 15.5f,
            )
        drawRect(
            fade,
            Offset(0f, place.skyTopY),
            Size(SCENE_W, SCENE_H - place.skyTopY),
            blendMode = BlendMode.DstIn,
        )
    }
}

/**
 * Subtle golden oil-dust & candlelight motes drifting softly across the chiaroscuro sky with zero
 * per-frame allocations.
 */
private class CandlelightMotes(private val place: FeverMuseumHeroPlacement) {
    fun draw(scope: DrawScope, timeSec: Float) {
        val u = place.unit
        for (i in CandleMotes.indices) {
            val m = CandleMotes[i]
            val cycle = (timeSec * m.speed + m.phase) % 1f
            val cx = place.left + (m.x + sin(timeSec * 0.72f + i * 1.65f) * m.sway) * u
            val cy = place.top + (m.y - cycle * 8.5f) * u
            val envelope = sin(cycle * PI.toFloat()).coerceIn(0f, 1f)
            val alpha = 0.16f + 0.42f * envelope
            val core = if (m.warm) GoldPale else GoldBright
            scope.drawCircle(GoldAntique, m.r * 2.1f * u, Offset(cx, cy), alpha = alpha * 0.28f)
            scope.drawCircle(core, m.r * u, Offset(cx, cy), alpha = alpha)
        }
    }
}

/**
 * Surreal weird-Renaissance oil painting vignette for the Fever Museum theme's Connect hero card:
 * chiaroscuro stormy clouds, a floating gilded all-seeing eye, a solemn scaled fish balanced atop a
 * baroque eyeball-creature in a pleated Elizabethan ruff and gold-brocaded dark velvet doublet, and
 * a pale hand holding a split dripping pomegranate.
 */
@Composable
internal fun FeverMuseumHeroScene(modifier: Modifier = Modifier) {
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(MOTE_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val place = FeverMuseumHeroPlacement(size, frameInset = 4.dp.toPx())
            val scene = paintFeverMuseumHeroBitmap(place) ?: return@drawWithCache onDrawBehind {}
            val motes = CandlelightMotes(place)
            onDrawBehind {
                drawImage(scene)
                motes.draw(this, step.longValue / MOTE_FPS)
            }
        },
    )
}
