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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * Fever Museum theme drawer oil paintings: surreal Bosch-meets-Beef chiaroscuro landscapes starring
 * the staring eye-moon and the solemn crowned winged fish-bird. Provides both the top-right VM
 * header vignette (normalized 0..100 coordinates) and the full drawer whitespace oil tableau.
 */

private const val FEVER_SEED = 1504
private const val TWO_PI = (2.0 * PI).toFloat()
private const val DEG = (PI / 180.0).toFloat()

// Chiaroscuro oil-painting palette sampled from expected_golden_themes/fever_museum/.
private val SkyAbyss = Color(0xFF131A1D)
private val SkyPrussian = Color(0xFF1F2B30)
private val SkyTealSlate = Color(0xFF2D3C40)
private val CloudUmber = Color(0xFF3E342A)
private val CloudSmoke = Color(0xFF5D4E3B)
private val HorizonOchre = Color(0xFF93774B)
private val HorizonAmber = Color(0xFFC2A368)

private val MoonHalo = Color(0xFFD9C38C)
private val MoonCream = Color(0xFFEDE0BA)
private val MoonParchment = Color(0xFFC7B284)
private val MoonShadow = Color(0xFF8C7752)
private val EyeSclera = Color(0xFFF3E8C8)
private val EyeLidSepia = Color(0xFF473623)
private val EyeIrisAmber = Color(0xFF9D7A43)
private val EyeIrisUmber = Color(0xFF543D23)
private val EyePupil = Color(0xFF16100B)
private val GlintIvory = Color(0xFFFFF8E2)

private val FarMountain = Color(0xFF2F3837)
private val MidHillOlive = Color(0xFF3A3424)
private val MidHillOchre = Color(0xFF6B5836)
private val NearHillUmber = Color(0xFF251A13)
private val HillShadow = Color(0xFF160E0A)
private val CypressDark = Color(0xFF1A2218)
private val CypressMid = Color(0xFF2C3625)
private val CypressRim = Color(0xFF635F3E)
private val StoneFar = Color(0xFF4F4639)
private val StoneFarLight = Color(0xFF7A6B52)

private val FishDorsalDeep = Color(0xFF2E3B36)
private val FishOliveMid = Color(0xFF5B6E61)
private val FishSilverLight = Color(0xFF9AA896)
private val FishBellyWarm = Color(0xFFC27A43)
private val FishBellyRust = Color(0xFF8C4825)
private val FishBellyDeep = Color(0xFF4F2413)
private val FishInk = Color(0xFF1B120C)

private val WingUmberDeep = Color(0xFF2B1A12)
private val WingSepia = Color(0xFF583825)
private val WingBronze = Color(0xFF91613B)
private val WingOchreTip = Color(0xFFC79B63)
private val LegOchre = Color(0xFF8B5A33)
private val LegShade = Color(0xFF3E2414)

private val GoldHighlight = Color(0xFFF3D992)
private val GoldAntique = Color(0xFFCDA24F)
private val GoldBronze = Color(0xFF8C6524)
private val GoldRecess = Color(0xFF47300F)
private val CrownRuby = Color(0xFFA82424)
private val CrownEmerald = Color(0xFF2E6E52)

private val PlinthLight = Color(0xFF7D6F5A)
private val PlinthMid = Color(0xFF4E4438)
private val PlinthDark = Color(0xFF29221B)
private val MossDark = Color(0xFF25321E)
private val MossMid = Color(0xFF435533)
private val MossLit = Color(0xFF6B7C4B)

private val PomegranateDark = Color(0xFF5A1311)
private val PomegranateMid = Color(0xFFA8261E)
private val PomegranateBright = Color(0xFFD64430)
private val PomegranatePith = Color(0xFFDEC89D)
private val ArilRuby = Color(0xFFC91F24)
private val ArilGlint = Color(0xFFFF9A84)

private val ChiaroscuroInk = Color(0xFF120B08)

private val ArilCoords =
    floatArrayOf(
        -0.48f,
        -0.30f,
        -0.22f,
        -0.26f,
        -0.62f,
        -0.04f,
        -0.36f,
        -0.02f,
        -0.10f,
        0.02f,
        -0.56f,
        0.24f,
        -0.30f,
        0.26f,
        -0.08f,
        0.30f,
        -0.36f,
        0.48f,
        -0.16f,
        0.50f,
    )

private fun oilStroke(width: Float) =
    Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun vWash(top: Float, bottom: Float, from: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom)

private fun DrawScope.fillAndStroke(
    path: Path,
    fill: Brush,
    line: Color,
    width: Float = 0.5f,
    alpha: Float = 1f,
) {
    drawPath(path, fill, alpha = alpha)
    drawPath(path, line, alpha = alpha, style = oilStroke(width))
}

private fun DrawScope.softGlow(
    center: Offset,
    radiusX: Float,
    tint: Color,
    scaleY: Float = 1f,
) {
    val brush = Brush.radialGradient(listOf(tint, Color.Transparent), center, radiusX)
    if (scaleY == 1f) {
        drawCircle(brush, radiusX, center)
    } else {
        withTransform({ scale(1f, scaleY, center) }) { drawCircle(brush, radiusX, center) }
    }
}

private fun DrawScope.paintBead(
    at: Offset,
    radius: Float,
    fill: Color,
    rim: Color = GoldRecess,
    glint: Color = GlintIvory,
) {
    drawCircle(rim, radius + 0.32f, at)
    drawCircle(fill, radius, at)
    drawCircle(glint, radius * 0.40f, at + Offset(-radius * 0.30f, -radius * 0.30f))
}

private fun Path.addCurvedFeather(
    base: Offset,
    angle: Float,
    length: Float,
    halfW: Float,
    curve: Float,
) {
    val ux = cos(angle)
    val uy = sin(angle)
    val nx = -uy
    val ny = ux
    val mx = base.x + ux * length * 0.54f + nx * curve
    val my = base.y + uy * length * 0.54f + ny * curve
    moveTo(base.x, base.y)
    cubicTo(
        base.x + ux * length * 0.28f + nx * (halfW * 1.15f + curve * 0.45f),
        base.y + uy * length * 0.28f + ny * (halfW * 1.15f + curve * 0.45f),
        mx + ux * length * 0.26f + nx * halfW * 0.85f,
        my + uy * length * 0.26f + ny * halfW * 0.85f,
        base.x + ux * length + nx * curve * 1.35f,
        base.y + uy * length + ny * curve * 1.35f,
    )
    cubicTo(
        mx + ux * length * 0.22f - nx * halfW * 0.70f,
        my + uy * length * 0.22f - ny * halfW * 0.70f,
        base.x + ux * length * 0.26f - nx * (halfW * 0.95f - curve * 0.35f),
        base.y + uy * length * 0.26f - ny * (halfW * 0.95f - curve * 0.35f),
        base.x,
        base.y,
    )
    close()
}

private fun Path.addLeafBlade(base: Offset, angle: Float, length: Float, halfW: Float) {
    val ux = cos(angle)
    val uy = sin(angle)
    val nx = -uy
    val ny = ux
    moveTo(base.x, base.y)
    cubicTo(
        base.x + ux * length * 0.32f + nx * halfW,
        base.y + uy * length * 0.32f + ny * halfW,
        base.x + ux * length * 0.72f + nx * halfW * 0.62f,
        base.y + uy * length * 0.72f + ny * halfW * 0.62f,
        base.x + ux * length,
        base.y + uy * length,
    )
    cubicTo(
        base.x + ux * length * 0.72f - nx * halfW * 0.62f,
        base.y + uy * length * 0.72f - ny * halfW * 0.62f,
        base.x + ux * length * 0.32f - nx * halfW,
        base.y + uy * length * 0.32f - ny * halfW,
        base.x,
        base.y,
    )
    close()
}

/**
 * Luminous antique-parchment full moon containing a solemn staring Renaissance eye, surrounded by a
 * smoky ochre aura and optional thin antique-gold celestial halo ring.
 */
private fun DrawScope.paintStaringEyeMoon(center: Offset, radius: Float, showHaloRing: Boolean) {
    withTransform({ translate(center.x, center.y) }) {
        val auraR = radius * 3.1f
        drawCircle(
            Brush.radialGradient(
                0f to MoonCream.copy(alpha = 0.44f),
                0.32f to MoonHalo.copy(alpha = 0.24f),
                0.66f to HorizonOchre.copy(alpha = 0.09f),
                1f to Color.Transparent,
                center = Offset.Zero,
                radius = auraR,
            ),
            auraR,
            Offset.Zero,
        )
        if (showHaloRing) paintMoonCelestialHalo(radius)
        drawCircle(
            Brush.radialGradient(
                0f to MoonCream,
                0.68f to MoonParchment,
                0.94f to MoonShadow,
                1f to EyeLidSepia.copy(alpha = 0.75f),
                center = Offset(-radius * 0.16f, -radius * 0.18f),
                radius = radius * 1.15f,
            ),
            radius,
            Offset.Zero,
        )
        drawCircle(
            MoonShadow.copy(alpha = 0.22f),
            radius * 0.28f,
            Offset(-radius * 0.44f, -radius * 0.36f),
        )
        drawCircle(
            MoonShadow.copy(alpha = 0.18f),
            radius * 0.24f,
            Offset(radius * 0.42f, radius * 0.42f),
        )
        paintMoonEyeCore(radius)
        drawCircle(
            MoonCream.copy(alpha = 0.45f),
            radius * 0.98f,
            Offset.Zero,
            style = oilStroke(radius * 0.045f),
        )
    }
}

private fun DrawScope.paintMoonCelestialHalo(r: Float) {
    drawCircle(GoldAntique.copy(alpha = 0.34f), r * 1.38f, Offset.Zero, style = oilStroke(0.65f))
    drawCircle(GoldHighlight.copy(alpha = 0.18f), r * 1.56f, Offset.Zero, style = oilStroke(0.4f))
    val rays = Path()
    for (i in 0 until 12) {
        val a = i * (TWO_PI / 12f)
        val inner = r * 1.42f
        val outer = r * if (i % 3 == 0) 1.92f else 1.68f
        rays.moveTo(cos(a) * inner, sin(a) * inner)
        rays.lineTo(cos(a) * outer, sin(a) * outer)
    }
    drawPath(rays, GoldHighlight, alpha = 0.24f, style = oilStroke(0.45f))
}

private fun DrawScope.paintMoonEyeCore(r: Float) {
    val w = r * 0.72f
    val h = r * 0.40f
    val almond =
        Path().apply {
            moveTo(-w, 0f)
            cubicTo(-w * 0.48f, -h * 1.38f, w * 0.48f, -h * 1.38f, w, 0f)
            cubicTo(w * 0.48f, h * 1.18f, -w * 0.48f, h * 1.18f, -w, 0f)
            close()
        }
    softGlow(Offset.Zero, w * 1.05f, EyeLidSepia.copy(alpha = 0.28f), scaleY = 0.62f)
    drawPath(
        almond,
        Brush.radialGradient(
            0f to EyeSclera,
            0.78f to MoonParchment,
            1f to MoonShadow,
            center = Offset.Zero,
            radius = w * 1.08f,
        ),
    )
    clipPath(almond) { paintMoonEyeIris(r) }
    paintMoonEyeLids(almond, w, h, r)
}

private fun DrawScope.paintMoonEyeIris(r: Float) {
    val irisR = r * 0.34f
    drawCircle(
        Brush.radialGradient(
            0f to EyeIrisAmber,
            0.62f to EyeIrisUmber,
            1f to EyePupil,
            center = Offset.Zero,
            radius = irisR,
        ),
        irisR,
        Offset.Zero,
    )
    val spokes = Path()
    for (i in 0 until 10) {
        val a = i * (TWO_PI / 10f)
        spokes.moveTo(cos(a) * irisR * 0.42f, sin(a) * irisR * 0.42f)
        spokes.lineTo(cos(a) * irisR * 0.88f, sin(a) * irisR * 0.88f)
    }
    drawPath(spokes, GoldHighlight, alpha = 0.32f, style = oilStroke(r * 0.03f))
    drawCircle(EyePupil, r * 0.165f, Offset.Zero)
    drawCircle(GlintIvory, r * 0.068f, Offset(-r * 0.10f, -r * 0.10f))
    drawCircle(MoonHalo, r * 0.036f, Offset(r * 0.10f, r * 0.10f), alpha = 0.65f)
}

private fun DrawScope.paintMoonEyeLids(almond: Path, w: Float, h: Float, r: Float) {
    drawPath(almond, EyeLidSepia, style = oilStroke(r * 0.065f))
    val upperFold =
        Path().apply {
            moveTo(-w * 0.96f, -h * 0.36f)
            cubicTo(-w * 0.42f, -h * 1.56f, w * 0.42f, -h * 1.56f, w * 0.96f, -h * 0.36f)
        }
    drawPath(upperFold, EyeLidSepia, alpha = 0.72f, style = oilStroke(r * 0.048f))
    val lowerFold =
        Path().apply {
            moveTo(-w * 0.72f, h * 0.86f)
            quadraticTo(0f, h * 1.46f, w * 0.72f, h * 0.86f)
        }
    drawPath(lowerFold, EyeLidSepia, alpha = 0.42f, style = oilStroke(r * 0.038f))
}

/**
 * Signature Fever Museum creature: a plump olive-silver Renaissance fish with an ornate 5-point
 * antique-gold crown, spread painterly feathered bird wings, forked tail, and spindly bird legs
 * perched solemnly at [anchor] (foot midpoint).
 */
private fun DrawScope.paintCrownedWingedFishBird(
    anchor: Offset,
    scale: Float,
    spreadFarWing: Boolean,
) {
    withTransform({
        translate(anchor.x, anchor.y)
        scale(scale, scale, Offset.Zero)
    }) {
        softGlow(Offset(0f, 1.5f), 18f, ChiaroscuroInk.copy(alpha = 0.72f), scaleY = 0.24f)
        if (spreadFarWing) paintFarSpreadWing() else paintCompactFarWingPeek()
        paintBirdLeg(hip = Offset(3.5f, -15.5f), foot = Offset(6.5f, -0.5f), isBack = true)
        paintBirdLeg(hip = Offset(-3.5f, -14.5f), foot = Offset(-3.5f, 0.5f), isBack = false)
        paintFishTail()
        paintFishBody()
        paintFishScales()
        paintFishGillPlate()
        paintFishEyeAndMouth()
        paintNearSpreadWing()
        paintAntiqueCrown()
    }
}

private fun DrawScope.paintBirdLeg(hip: Offset, foot: Offset, isBack: Boolean) {
    val legColor = if (isBack) LegShade else LegOchre
    val hiColor = if (isBack) LegOchre.copy(alpha = 0.55f) else WingOchreTip
    val ankle = Offset((hip.x + foot.x) * 0.5f - 2.6f, (hip.y + foot.y) * 0.5f + 0.6f)
    val legPath =
        Path().apply {
            moveTo(hip.x, hip.y)
            quadraticTo(hip.x - 1.2f, hip.y + 4.2f, ankle.x, ankle.y)
            lineTo(foot.x, foot.y)
        }
    drawPath(legPath, FishInk, alpha = 0.7f, style = oilStroke(2.2f))
    drawPath(legPath, legColor, style = oilStroke(1.35f))
    drawLine(hiColor, Offset(hip.x + 0.3f, hip.y + 0.5f), ankle, 0.45f, StrokeCap.Round)
    val toes = floatArrayOf(-5.2f, 0.6f, 4.2f, 1.5f, 7.2f, 0.5f, 5.8f, -0.8f)
    for (i in toes.indices step 2) {
        val tx = foot.x + toes[i]
        val ty = foot.y + toes[i + 1]
        val toe =
            Path().apply {
                moveTo(foot.x, foot.y)
                quadraticTo((foot.x + tx) * 0.5f, foot.y - 0.7f, tx, ty)
            }
        drawPath(toe, FishInk, alpha = 0.7f, style = oilStroke(1.45f))
        drawPath(toe, legColor, style = oilStroke(0.85f))
    }
}

private fun DrawScope.paintFishTail() {
    val tail =
        Path().apply {
            moveTo(-16.5f, -20.5f)
            cubicTo(-23.5f, -23.0f, -28.0f, -22.5f, -31.5f, -18.5f)
            quadraticTo(-27.2f, -15.5f, -25.8f, -14.2f)
            quadraticTo(-28.5f, -10.5f, -30.5f, -7.8f)
            cubicTo(-25.0f, -8.8f, -19.5f, -12.4f, -14.8f, -16.8f)
            close()
        }
    fillAndStroke(
        tail,
        Brush.linearGradient(
            listOf(FishDorsalDeep, WingSepia, FishOliveMid.copy(alpha = 0.82f)),
            Offset(-16f, -19f),
            Offset(-31f, -10f),
        ),
        FishInk.copy(alpha = 0.85f),
        0.65f,
    )
    val rays = Path()
    for (i in 0 until 6) {
        val t = i / 5f
        val endX = -30.0f + if (i == 2) 3.5f else 0f
        rays.moveTo(-16.5f, -19.5f + t * 2.6f)
        rays.quadraticTo(-23.5f, -18.5f + t * 4.2f, endX, -18.0f + t * 9.6f)
    }
    drawPath(rays, WingOchreTip, alpha = 0.36f, style = oilStroke(0.45f))
}

private fun DrawScope.paintFishBody() {
    val dorsal =
        Path().apply {
            moveTo(-12.5f, -25.5f)
            cubicTo(-9.0f, -34.0f, -2.0f, -36.8f, 3.0f, -34.5f)
            lineTo(0.5f, -30.2f)
            close()
        }
    fillAndStroke(dorsal, vWash(-37f, -26f, FishOliveMid, FishDorsalDeep), FishInk, 0.5f)
    val body =
        Path().apply {
            moveTo(-18.5f, -18.5f)
            cubicTo(-13.5f, -31.5f, -2.0f, -37.2f, 11.5f, -35.2f)
            cubicTo(18.0f, -34.2f, 22.8f, -29.2f, 24.0f, -24.2f)
            cubicTo(22.4f, -19.0f, 16.5f, -13.6f, 6.2f, -12.6f)
            cubicTo(-4.8f, -11.5f, -13.6f, -13.8f, -18.5f, -18.5f)
            close()
        }
    drawPath(
        body,
        Brush.verticalGradient(
            0f to FishDorsalDeep,
            0.34f to FishOliveMid,
            0.60f to FishBellyWarm,
            0.84f to FishBellyRust,
            1f to FishBellyDeep,
            startY = -36f,
            endY = -12f,
        ),
    )
    clipPath(body) {
        softGlow(Offset(4f, -32.5f), 18f, FishSilverLight.copy(alpha = 0.58f), scaleY = 0.42f)
        softGlow(Offset(5f, -19.5f), 15f, FishBellyWarm.copy(alpha = 0.65f), scaleY = 0.48f)
        softGlow(Offset(-2f, -11.5f), 18f, FishInk.copy(alpha = 0.55f), scaleY = 0.36f)
    }
    drawPath(body, FishInk.copy(alpha = 0.88f), style = oilStroke(0.75f))
}

private fun DrawScope.paintFishScales() {
    val darkArcs = Path()
    val lightArcs = Path()
    val rows = floatArrayOf(-12f, -24.5f, 5f, -14f, -21.2f, 6f, -11f, -18.0f, 5f)
    for (r in rows.indices step 3) {
        val y = rows[r + 1]
        for (i in 0 until rows[r + 2].toInt()) {
            val cx = rows[r] + i * 3.4f
            darkArcs.addArc(Rect(cx - 2f, y - 2f, cx + 2f, y + 2f), -75f, 150f)
            lightArcs.addArc(Rect(cx - 1.6f, y - 2.3f, cx + 2.4f, y + 1.7f), -65f, 120f)
        }
    }
    drawPath(darkArcs, FishInk, alpha = 0.34f, style = oilStroke(0.5f))
    drawPath(lightArcs, FishSilverLight, alpha = 0.38f, style = oilStroke(0.42f))
}

private fun DrawScope.paintFishGillPlate() {
    val gill =
        Path().apply {
            moveTo(9.2f, -33.2f)
            cubicTo(6.2f, -28.0f, 6.2f, -20.6f, 9.8f, -15.4f)
            cubicTo(13.8f, -16.8f, 15.8f, -22.8f, 14.4f, -30.5f)
            close()
        }
    drawPath(
        gill,
        Brush.linearGradient(
            listOf(FishSilverLight.copy(alpha = 0.42f), FishOliveMid.copy(alpha = 0.28f)),
            Offset(8f, -32f),
            Offset(13f, -16f),
        ),
    )
    drawPath(
        Path().apply {
            moveTo(9.0f, -33.0f)
            cubicTo(5.8f, -27.8f, 5.8f, -20.4f, 9.6f, -15.2f)
        },
        FishInk,
        alpha = 0.78f,
        style = oilStroke(0.85f),
    )
    drawPath(
        Path().apply {
            moveTo(9.9f, -32.2f)
            cubicTo(7.1f, -27.4f, 7.1f, -20.8f, 10.4f, -16.0f)
        },
        FishSilverLight,
        alpha = 0.45f,
        style = oilStroke(0.5f),
    )
}

private fun DrawScope.paintFishEyeAndMouth() {
    drawPath(
        Path().apply {
            moveTo(23.8f, -24.4f)
            quadraticTo(21.2f, -23.4f, 18.8f, -22.2f)
        },
        FishInk,
        style = oilStroke(1.0f),
    )
    drawPath(
        Path().apply {
            moveTo(23.2f, -23.1f)
            quadraticTo(20.8f, -21.8f, 19.2f, -21.6f)
        },
        WingOchreTip,
        alpha = 0.65f,
        style = oilStroke(0.65f),
    )
    val eye = Offset(15.6f, -28.0f)
    drawCircle(FishInk.copy(alpha = 0.55f), 3.3f, eye)
    drawCircle(
        Brush.radialGradient(
            listOf(MoonCream, MoonParchment, EyeIrisUmber),
            eye - Offset(0.4f, 0.4f),
            2.8f,
        ),
        2.75f,
        eye,
    )
    drawCircle(EyePupil, 1.45f, eye + Offset(0.25f, 0.05f))
    drawCircle(GlintIvory, 0.62f, eye + Offset(-0.65f, -0.75f))
    drawArc(
        FishInk.copy(alpha = 0.72f),
        200f,
        140f,
        false,
        Offset(eye.x - 3.3f, eye.y - 3.5f),
        Size(6.6f, 6.6f),
        style = oilStroke(0.65f),
    )
}

private fun DrawScope.paintCompactFarWingPeek() {
    val base = Offset(-1.5f, -31f)
    val angles = floatArrayOf(-2.22f, -2.02f, -1.84f, -1.66f)
    for (i in angles.indices) {
        val f = Path().apply { addCurvedFeather(base, angles[i], 18f - i * 2.4f, 2.4f, -1.6f) }
        fillAndStroke(
            f,
            vWash(-50f, -30f, WingSepia, WingUmberDeep),
            FishInk.copy(alpha = 0.75f),
            0.45f,
        )
    }
}

private fun DrawScope.paintFarSpreadWing() {
    val shoulder = Offset(2f, -29f)
    val angles = floatArrayOf(-1.28f, -1.04f, -0.82f, -0.60f, -0.38f, -0.18f)
    for (i in angles.indices) {
        val a = angles[i]
        val len = 32f - i * 2.6f
        val f = Path().apply { addCurvedFeather(shoulder, a, len, 2.9f, 2.4f) }
        val tip = Offset(shoulder.x + cos(a) * len, shoulder.y + sin(a) * len)
        fillAndStroke(
            f,
            Brush.linearGradient(
                listOf(WingUmberDeep, WingSepia, WingBronze.copy(alpha = 0.85f)),
                shoulder,
                tip,
            ),
            FishInk.copy(alpha = 0.75f),
            0.5f,
        )
        drawLine(
            WingOchreTip.copy(alpha = 0.28f),
            shoulder,
            Offset(shoulder.x + cos(a) * len * 0.86f, shoulder.y + sin(a) * len * 0.86f),
            0.42f,
            StrokeCap.Round,
        )
    }
    for (i in 0 until 5) {
        val c =
            Path().apply {
                addCurvedFeather(shoulder, -1.16f + i * 0.22f, 16f - i * 1.1f, 2.4f, 1.2f)
            }
        fillAndStroke(c, vWash(-44f, -26f, WingSepia, WingUmberDeep), FishInk, 0.42f)
    }
}

private fun DrawScope.paintNearSpreadWing() {
    val shoulder = Offset(-4.5f, -25.0f)
    val primaries = floatArrayOf(-2.22f, -2.40f, -2.58f, -2.76f, -2.94f, 3.12f, 2.90f)
    for (i in primaries.indices) {
        val a = primaries[i]
        val len = 36.5f - i * 2.5f
        val f = Path().apply { addCurvedFeather(shoulder, a, len, 3.2f, -2.8f) }
        val tip = Offset(shoulder.x + cos(a) * len, shoulder.y + sin(a) * len)
        fillAndStroke(
            f,
            Brush.linearGradient(
                0f to WingUmberDeep,
                0.45f to WingSepia,
                0.82f to WingBronze,
                1f to WingOchreTip.copy(alpha = 0.88f),
                start = shoulder,
                end = tip,
            ),
            FishInk.copy(alpha = 0.82f),
            0.55f,
        )
        drawLine(
            WingOchreTip.copy(alpha = if (i < 3) 0.52f else 0.30f),
            shoulder,
            Offset(shoulder.x + cos(a) * len * 0.88f, shoulder.y + sin(a) * len * 0.88f),
            0.45f,
            StrokeCap.Round,
        )
    }
    paintNearWingCoverts(shoulder)
}

private fun DrawScope.paintNearWingCoverts(shoulder: Offset) {
    val secondaries = floatArrayOf(-2.14f, -2.36f, -2.58f, -2.80f, -3.02f, 2.98f)
    for (i in secondaries.indices) {
        val s =
            Path().apply {
                addCurvedFeather(shoulder, secondaries[i], 21.5f - i * 1.4f, 2.9f, -1.5f)
            }
        fillAndStroke(
            s,
            vWash(-46f, -22f, WingBronze, WingUmberDeep),
            FishInk.copy(alpha = 0.78f),
            0.48f,
        )
    }
    val coverts = floatArrayOf(-2.12f, -2.44f, -2.76f, -3.06f)
    for (i in coverts.indices) {
        val c =
            Path().apply { addCurvedFeather(shoulder, coverts[i], 12.2f - i * 0.8f, 2.6f, -0.7f) }
        fillAndStroke(
            c,
            vWash(-36f, -20f, lerp(WingBronze, FishOliveMid, 0.38f), WingSepia),
            FishInk.copy(alpha = 0.65f),
            0.42f,
        )
    }
}

/** Ornate 5-point burnished antique-gold Renaissance crown perched jauntily on the fish's head. */
private fun DrawScope.paintAntiqueCrown() {
    withTransform({
        translate(10.8f, -34.2f)
        rotate(8f, Offset.Zero)
    }) {
        val crown =
            Path().apply {
                moveTo(-7.2f, 0.2f)
                lineTo(-8.4f, -9.2f)
                lineTo(-4.8f, -4.4f)
                lineTo(-4.0f, -11.6f)
                lineTo(-1.8f, -5.0f)
                lineTo(0f, -13.4f)
                lineTo(1.8f, -5.0f)
                lineTo(4.0f, -11.6f)
                lineTo(4.8f, -4.4f)
                lineTo(8.4f, -9.2f)
                lineTo(7.2f, 0.2f)
                quadraticTo(0f, 2.2f, -7.2f, 0.2f)
                close()
            }
        fillAndStroke(
            crown,
            Brush.linearGradient(
                0f to GoldBronze,
                0.28f to GoldAntique,
                0.54f to GoldHighlight,
                0.78f to GoldAntique,
                1f to GoldRecess,
                start = Offset(-8.5f, -12f),
                end = Offset(8.5f, 1f),
            ),
            GoldRecess,
            0.65f,
        )
        drawPath(
            Path().apply {
                moveTo(-7.4f, -2.8f)
                quadraticTo(0f, -1.0f, 7.4f, -2.8f)
            },
            GoldRecess,
            alpha = 0.72f,
            style = oilStroke(0.65f),
        )
        drawPath(
            Path().apply {
                moveTo(-7.2f, -3.5f)
                quadraticTo(0f, -1.8f, 7.2f, -3.5f)
            },
            GoldHighlight,
            alpha = 0.8f,
            style = oilStroke(0.55f),
        )
        paintCrownFinialsAndJewels()
    }
}

private fun DrawScope.paintCrownFinialsAndJewels() {
    val pts = floatArrayOf(-8.4f, -9.6f, -4.0f, -12.1f, 0f, -14.0f, 4.0f, -12.1f, 8.4f, -9.6f)
    for (i in pts.indices step 2) {
        paintBead(Offset(pts[i], pts[i + 1]), if (i == 4) 1.35f else 1.05f, GoldAntique)
    }
    paintBead(Offset(0f, -1.2f), 1.15f, CrownRuby)
    paintBead(Offset(-4.2f, -1.6f), 0.88f, CrownEmerald)
    paintBead(Offset(4.2f, -1.6f), 0.88f, CrownEmerald)
}

// ---------------------------------------------------------------------------
// Entry Point 1: VM Header Card Top-Right Vignette (0..100 x 0..100)
// ---------------------------------------------------------------------------

private fun DrawScope.paintVignetteSky() {
    drawRect(
        Brush.verticalGradient(
            0f to SkyAbyss,
            0.34f to SkyPrussian,
            0.60f to CloudUmber,
            0.80f to HorizonOchre,
            1f to NearHillUmber,
            startY = 0f,
            endY = 96f,
        ),
        Offset.Zero,
        Size(100f, 100f),
    )
    softGlow(Offset(56f, 34f), 46f, SkyTealSlate.copy(alpha = 0.62f), scaleY = 0.85f)
    // Moody dark cloud bank behind top-right action icons so overlays stay crisp.
    softGlow(Offset(86f, 22f), 38f, SkyAbyss.copy(alpha = 0.88f), scaleY = 0.84f)
    softGlow(Offset(32f, 24f), 26f, CloudUmber.copy(alpha = 0.42f), scaleY = 0.62f)
    softGlow(Offset(44f, 44f), 28f, CloudSmoke.copy(alpha = 0.48f), scaleY = 0.62f)
    softGlow(Offset(72f, 46f), 26f, CloudUmber.copy(alpha = 0.56f), scaleY = 0.62f)
    softGlow(Offset(64f, 60f), 32f, HorizonOchre.copy(alpha = 0.54f), scaleY = 0.62f)
    softGlow(Offset(54f, 66f), 24f, HorizonAmber.copy(alpha = 0.38f), scaleY = 0.62f)
}

private fun DrawScope.paintVignetteHills() {
    val farPeak =
        Path().apply {
            moveTo(46f, 76f)
            cubicTo(60f, 70f, 70f, 62f, 82f, 54f)
            cubicTo(88f, 50f, 94f, 54f, 100f, 60f)
            lineTo(100f, 94f)
            lineTo(46f, 94f)
            close()
        }
    drawPath(
        farPeak,
        Brush.verticalGradient(
            0f to FarMountain.copy(alpha = 0.88f),
            0.55f to MidHillOlive.copy(alpha = 0.82f),
            1f to Color.Transparent,
            startY = 52f,
            endY = 96f,
        ),
    )
    drawPath(
        Path().apply {
            moveTo(64f, 72f)
            quadraticTo(74f, 63f, 82f, 55f)
            quadraticTo(85f, 60f, 80f, 70f)
            close()
        },
        MidHillOchre.copy(alpha = 0.45f),
    )
    val midHill =
        Path().apply {
            moveTo(14f, 88f)
            cubicTo(30f, 74f, 52f, 74f, 72f, 70f)
            cubicTo(84f, 68f, 94f, 72f, 100f, 78f)
            lineTo(100f, 98f)
            lineTo(14f, 98f)
            close()
        }
    drawPath(
        midHill,
        Brush.verticalGradient(
            0f to MidHillOlive.copy(alpha = 0.90f),
            0.62f to NearHillUmber.copy(alpha = 0.78f),
            1f to Color.Transparent,
            startY = 68f,
            endY = 99f,
        ),
    )
    paintVignetteForegroundKnoll()
}

private fun DrawScope.paintVignetteForegroundKnoll() {
    val knoll =
        Path().apply {
            moveTo(10f, 96f)
            cubicTo(24f, 82f, 44f, 79f, 64f, 84f)
            cubicTo(78f, 87f, 90f, 86f, 100f, 90f)
            lineTo(100f, 100f)
            lineTo(10f, 100f)
            close()
        }
    drawPath(
        knoll,
        Brush.verticalGradient(
            0f to NearHillUmber.copy(alpha = 0.92f),
            0.65f to HillShadow.copy(alpha = 0.65f),
            1f to Color.Transparent,
            startY = 80f,
            endY = 100f,
        ),
    )
    drawPath(
        Path().apply {
            moveTo(26f, 84.5f)
            quadraticTo(44f, 80.5f, 62f, 84.2f)
        },
        HorizonOchre,
        alpha = 0.36f,
        style = oilStroke(1.2f),
    )
}

/**
 * Draws the Fever Museum VM header card vignette in normalized `0f..100f x 0f..100f` coordinates:
 * stormy Prussian-slate & smoky-ochre Renaissance hills, the luminous pale-gold staring eye-moon,
 * and the crowned winged fish-bird perched on a twilight knoll.
 */
internal fun DrawScope.paintFeverMuseumHeaderVignette() {
    paintVignetteSky()
    paintStaringEyeMoon(center = Offset(55f, 22.5f), radius = 9.4f, showHaloRing = false)
    paintVignetteHills()
    paintCrownedWingedFishBird(anchor = Offset(42f, 84.5f), scale = 0.85f, spreadFarWing = false)
}

// ---------------------------------------------------------------------------
// Entry Point 2: Full Drawer Whitespace Oil-Painting Tableau (292 x 228)
// ---------------------------------------------------------------------------

private fun DrawScope.paintGallerySky() {
    drawRect(
        Brush.verticalGradient(
            0f to SkyAbyss,
            0.28f to SkyPrussian,
            0.54f to CloudUmber,
            0.78f to HorizonOchre,
            1f to NearHillUmber,
            startY = 0f,
            endY = 166f,
        ),
        Offset(-4f, -4f),
        Size(DRAWER_SCENE_W + 8f, 174f),
    )
    drawCircle(
        Brush.radialGradient(
            0f to HorizonAmber.copy(alpha = 0.72f),
            0.44f to HorizonOchre.copy(alpha = 0.44f),
            0.80f to CloudSmoke.copy(alpha = 0.16f),
            1f to Color.Transparent,
            center = Offset(152f, 134f),
            radius = 128f,
        ),
        128f,
        Offset(152f, 134f),
    )
    paintStormyCloudBanks()
    paintGalleryStars()
}

private fun DrawScope.paintStormyCloudBanks() {
    softGlow(Offset(42f, 34f), 62f, SkyAbyss.copy(alpha = 0.62f), scaleY = 0.42f)
    softGlow(Offset(252f, 32f), 60f, SkyAbyss.copy(alpha = 0.66f), scaleY = 0.46f)
    softGlow(Offset(86f, 58f), 54f, SkyTealSlate.copy(alpha = 0.56f), scaleY = 0.41f)
    softGlow(Offset(214f, 62f), 58f, SkyTealSlate.copy(alpha = 0.54f), scaleY = 0.41f)
    softGlow(Offset(64f, 84f), 56f, CloudUmber.copy(alpha = 0.58f), scaleY = 0.36f)
    softGlow(Offset(234f, 86f), 54f, CloudUmber.copy(alpha = 0.58f), scaleY = 0.41f)
    softGlow(Offset(108f, 96f), 48f, CloudSmoke.copy(alpha = 0.44f), scaleY = 0.33f)
    softGlow(Offset(196f, 98f), 48f, CloudSmoke.copy(alpha = 0.44f), scaleY = 0.33f)
    softGlow(Offset(148f, 108f), 64f, HorizonOchre.copy(alpha = 0.34f), scaleY = 0.24f)
    val rims =
        Path().apply {
            moveTo(46f, 78f)
            cubicTo(72f, 72f, 98f, 80f, 118f, 74f)
            moveTo(186f, 72f)
            cubicTo(208f, 78f, 232f, 72f, 256f, 80f)
        }
    drawPath(rims, HorizonAmber, alpha = 0.24f, style = oilStroke(1.8f))
}

private fun DrawScope.paintGalleryStars() {
    val random = Random(FEVER_SEED)
    for (i in 0 until 28) {
        val x = 18f + random.nextFloat() * 256f
        val y = 12f + random.nextFloat() * 68f
        val dx = x - 154f
        val dy = y - 44f
        if (dx * dx + dy * dy < 34f * 34f) continue
        val r = 0.55f + random.nextFloat() * 0.85f
        val alpha = 0.28f + random.nextFloat() * 0.50f
        drawCircle(MoonCream, r, Offset(x, y), alpha = alpha)
        if (i % 6 == 0) {
            val arm = r * 3.4f
            val glint = GoldHighlight.copy(alpha = alpha * 0.8f)
            drawLine(glint, Offset(x - arm, y), Offset(x + arm, y), 0.4f, StrokeCap.Round)
            drawLine(glint, Offset(x, y - arm), Offset(x, y + arm), 0.4f, StrokeCap.Round)
        }
    }
}

private fun DrawScope.paintTuscanHillsAndViaduct() {
    val farRange =
        Path().apply {
            moveTo(-6f, 134f)
            cubicTo(34f, 108f, 74f, 114f, 112f, 124f)
            cubicTo(152f, 134f, 192f, 116f, 234f, 106f)
            cubicTo(260f, 100f, 280f, 112f, 298f, 126f)
            lineTo(298f, 174f)
            lineTo(-6f, 174f)
            close()
        }
    drawPath(farRange, vWash(104f, 160f, FarMountain, MidHillOlive))
    drawRect(
        Brush.verticalGradient(
            0f to Color.Transparent,
            0.5f to HorizonAmber.copy(alpha = 0.24f),
            1f to Color.Transparent,
            startY = 114f,
            endY = 152f,
        ),
        Offset(0f, 114f),
        Size(DRAWER_SCENE_W, 38f),
    )
    paintDistantViaductAndTower()
    paintRollingHills()
    paintSentinelCypresses()
}

private fun DrawScope.paintDistantViaductAndTower() {
    val tx = 38f
    val ty = 94f
    val tw = 10.5f
    val baseY = 136f
    drawRect(
        Brush.horizontalGradient(listOf(StoneFar, StoneFarLight), tx, tx + tw),
        Offset(tx, ty),
        Size(tw, baseY - ty),
    )
    val roof =
        Path().apply {
            moveTo(tx - 1.6f, ty + 0.5f)
            lineTo(tx + tw * 0.5f, ty - 7.5f)
            lineTo(tx + tw + 1.6f, ty + 0.5f)
            close()
        }
    fillAndStroke(roof, vWash(ty - 8f, ty + 1f, NearHillUmber, StoneFar), FishInk, 0.45f)
    drawRect(HorizonAmber, Offset(tx + 4.4f, ty + 6.5f), Size(1.8f, 4.4f))
    softGlow(Offset(tx + 5.3f, ty + 8.7f), 5.5f, HorizonAmber.copy(alpha = 0.30f))
    val deckY = 116.5f
    val startX = tx + tw - 0.5f
    val archW = 10.8f
    val viaduct =
        Path().apply {
            moveTo(startX, baseY)
            lineTo(startX, deckY)
            lineTo(startX + archW * 4f + 2f, deckY)
            lineTo(startX + archW * 4f + 2f, baseY)
            for (i in 3 downTo 0) {
                val ax = startX + i * archW + 1.4f
                val aw = archW - 2.6f
                lineTo(ax + aw, baseY)
                lineTo(ax + aw, deckY + 6.2f)
                arcTo(Rect(ax, deckY + 2.2f, ax + aw, deckY + 10.2f), 0f, -180f, false)
                lineTo(ax, baseY)
            }
            close()
        }
    fillAndStroke(
        viaduct,
        vWash(deckY, baseY, StoneFarLight.copy(alpha = 0.85f), StoneFar),
        FishInk.copy(alpha = 0.55f),
        0.45f,
    )
    drawLine(
        HorizonAmber.copy(alpha = 0.55f),
        Offset(startX, deckY),
        Offset(startX + archW * 4f + 2f, deckY),
        0.7f,
    )
}

private fun DrawScope.paintRollingHills() {
    val midHill =
        Path().apply {
            moveTo(-6f, 142f)
            cubicTo(36f, 126f, 82f, 134f, 128f, 144f)
            cubicTo(174f, 152f, 214f, 130f, 256f, 132f)
            cubicTo(274f, 133f, 286f, 138f, 298f, 144f)
            lineTo(298f, 198f)
            lineTo(-6f, 198f)
            close()
        }
    drawPath(midHill, vWash(128f, 184f, MidHillOlive, NearHillUmber))
    val ridgeGlow =
        Path().apply {
            moveTo(2f, 139f)
            cubicTo(38f, 127f, 78f, 134f, 114f, 141f)
            moveTo(192f, 142f)
            cubicTo(220f, 132f, 252f, 131f, 284f, 139f)
        }
    drawPath(ridgeGlow, MidHillOchre, alpha = 0.48f, style = oilStroke(1.8f))
    val nearSlope =
        Path().apply {
            moveTo(-6f, 168f)
            cubicTo(52f, 152f, 102f, 158f, 146f, 162f)
            cubicTo(196f, 166f, 242f, 152f, 298f, 166f)
            lineTo(298f, 232f)
            lineTo(-6f, 232f)
            close()
        }
    drawPath(nearSlope, vWash(154f, 228f, NearHillUmber, HillShadow))
}

private fun DrawScope.paintCypressTree(base: Offset, h: Float, w: Float, rimLeft: Boolean) {
    withTransform({ translate(base.x, base.y) }) {
        val trunkH = h * 0.14f
        drawLine(HillShadow, Offset.Zero, Offset(0f, -trunkH), (w * 0.24f).coerceAtLeast(0.8f))
        val bot = -trunkH * 0.7f
        val crown =
            Path().apply {
                moveTo(0f, -h)
                cubicTo(w * 0.42f, -h * 0.76f, w * 0.62f, bot - h * 0.24f, w * 0.32f, bot)
                quadraticTo(0f, bot + 1.8f, -w * 0.32f, bot)
                cubicTo(-w * 0.62f, bot - h * 0.24f, -w * 0.42f, -h * 0.76f, 0f, -h)
                close()
            }
        drawPath(crown, vWash(-h, bot, CypressMid, CypressDark))
        val s = if (rimLeft) -1f else 1f
        val rim =
            Path().apply {
                moveTo(0f, -h + 1f)
                cubicTo(
                    s * w * 0.40f,
                    -h * 0.74f,
                    s * w * 0.56f,
                    bot - h * 0.26f,
                    s * w * 0.28f,
                    bot - 1f,
                )
            }
        drawPath(rim, CypressRim, alpha = 0.42f, style = oilStroke(0.75f))
    }
}

private fun DrawScope.paintSentinelCypresses() {
    paintCypressTree(Offset(26f, 142f), 26f, 7.2f, rimLeft = false)
    paintCypressTree(Offset(35f, 144f), 20f, 5.8f, rimLeft = false)
    paintCypressTree(Offset(86f, 142f), 24f, 6.6f, rimLeft = false)
    paintCypressTree(Offset(95f, 144f), 19f, 5.4f, rimLeft = false)
    paintCypressTree(Offset(214f, 144f), 22f, 6.2f, rimLeft = true)
    paintCypressTree(Offset(224f, 141f), 31f, 8.2f, rimLeft = true)
    paintCypressTree(Offset(236f, 142f), 25f, 7.0f, rimLeft = true)
    paintCypressTree(Offset(249f, 145f), 28f, 7.6f, rimLeft = true)
    paintCypressTree(Offset(261f, 148f), 21f, 6.0f, rimLeft = true)
}

/** Weathered mossy carved Baroque stone plinth holding the fish-bird and split pomegranate. */
private fun DrawScope.paintBaroqueStonePlinth() {
    val left = 82f
    val right = 216f
    val topY = 168f
    drawRect(
        Brush.horizontalGradient(
            0f to PlinthDark,
            0.22f to PlinthMid,
            0.52f to lerp(PlinthMid, PlinthLight, 0.32f),
            0.84f to PlinthMid,
            1f to PlinthDark,
            startX = left + 8f,
            endX = right - 8f,
        ),
        Offset(left + 8f, topY + 10f),
        Size(right - left - 16f, 54f),
    )
    drawRect(
        vWash(topY + 10f, topY + 20f, ChiaroscuroInk.copy(alpha = 0.65f), Color.Transparent),
        Offset(left + 8f, topY + 10f),
        Size(right - left - 16f, 10f),
    )
    val cornice =
        Path().apply {
            moveTo(left, topY + 2f)
            lineTo(right, topY + 2f)
            lineTo(right - 3f, topY + 8.5f)
            lineTo(right - 8f, topY + 11.5f)
            lineTo(left + 8f, topY + 11.5f)
            lineTo(left + 3f, topY + 8.5f)
            close()
        }
    fillAndStroke(cornice, vWash(topY, topY + 12f, PlinthLight, PlinthDark), ChiaroscuroInk, 0.65f)
    val topSlab =
        Path().apply {
            moveTo(left + 4f, topY - 1.5f)
            lineTo(right - 4f, topY - 1.5f)
            lineTo(right, topY + 2.2f)
            lineTo(left, topY + 2.2f)
            close()
        }
    drawPath(topSlab, vWash(topY - 2f, topY + 3f, PlinthLight, PlinthMid))
    drawLine(
        MoonParchment.copy(alpha = 0.36f),
        Offset(left + 2f, topY + 2f),
        Offset(right - 2f, topY + 2f),
        0.7f,
    )
    paintPlinthReliefAndCracks(left + 16f, right - 16f, topY + 18f)
    paintPlinthMoss(left, right, topY)
}

private fun DrawScope.paintPlinthReliefAndCracks(innerL: Float, innerR: Float, topY: Float) {
    val w = innerR - innerL
    val h = 34f
    drawRect(PlinthDark.copy(alpha = 0.52f), Offset(innerL, topY), Size(w, h))
    drawRect(
        PlinthLight.copy(alpha = 0.38f),
        Offset(innerL, topY),
        Size(w, h),
        style = oilStroke(0.75f),
    )
    val cx = (innerL + innerR) * 0.5f
    val cy = topY + h * 0.46f
    drawOval(
        GoldBronze.copy(alpha = 0.62f),
        Offset(cx - 14f, cy - 8f),
        Size(28f, 16f),
        style = oilStroke(0.9f),
    )
    drawOval(
        GoldHighlight.copy(alpha = 0.34f),
        Offset(cx - 10f, cy - 5.2f),
        Size(20f, 10.4f),
        style = oilStroke(0.55f),
    )
    val scrolls = Path()
    for (s in floatArrayOf(-1f, 1f)) {
        scrolls.moveTo(cx + s * 14f, cy)
        scrolls.cubicTo(cx + s * 24f, cy - 8f, cx + s * 34f, cy + 7f, cx + s * 40f, cy - 2f)
        scrolls.moveTo(cx + s * 18f, cy + 3f)
        scrolls.quadraticTo(cx + s * 25f, cy + 9f, cx + s * 30f, cy + 4f)
    }
    drawPath(scrolls, GoldAntique, alpha = 0.52f, style = oilStroke(0.85f))
    val diamond =
        Path().apply {
            moveTo(cx, cy - 3.2f)
            lineTo(cx + 3.2f, cy)
            lineTo(cx, cy + 3.2f)
            lineTo(cx - 3.2f, cy)
            close()
        }
    drawPath(diamond, GoldAntique, alpha = 0.68f)
    val cracks =
        Path().apply {
            moveTo(innerL + 8f, topY - 8f)
            lineTo(innerL + 11f, topY + 2f)
            lineTo(innerL + 9f, topY + 11f)
            moveTo(innerR - 12f, topY + 22f)
            lineTo(innerR - 8f, topY + 30f)
        }
    drawPath(cracks, ChiaroscuroInk, alpha = 0.55f, style = oilStroke(0.55f))
}

private fun DrawScope.paintPlinthMoss(left: Float, right: Float, topY: Float) {
    val specs =
        floatArrayOf(
            left + 7f,
            topY + 2f,
            11f,
            left + 21f,
            topY + 10f,
            8f,
            right - 8f,
            topY + 3f,
            10f,
            right - 22f,
            topY + 12f,
            7.5f,
            left + 12f,
            topY + 34f,
            9f,
            right - 13f,
            topY + 40f,
            8.5f,
        )
    for (idx in specs.indices step 3) {
        val random = Random(FEVER_SEED + 30 + idx)
        val dark = Path()
        val mid = Path()
        val lit = Path()
        for (i in 0 until 14) {
            val a = random.nextFloat() * TWO_PI
            val reach = specs[idx + 2] * (0.25f + random.nextFloat() * 0.65f)
            val p = Offset(specs[idx] + cos(a) * reach, specs[idx + 1] + sin(a) * reach * 0.56f)
            val r = 1.6f + random.nextFloat() * 2.4f
            dark.addOval(Rect(p + Offset(0.5f, 0.8f), r))
            mid.addOval(Rect(p, r * 0.85f))
            if (i % 3 == 0) lit.addOval(Rect(p - Offset(0.4f, 0.6f), r * 0.52f))
        }
        drawPath(dark, MossDark, alpha = 0.88f)
        drawPath(mid, MossMid, alpha = 0.82f)
        drawPath(lit, MossLit, alpha = 0.70f)
    }
}

/** Split scarlet Renaissance pomegranate resting on the plinth ledge with glistening ruby arils. */
private fun DrawScope.paintPlinthPomegranate(center: Offset, radius: Float) {
    val r = radius
    withTransform({ translate(center.x, center.y) }) {
        drawOval(
            ChiaroscuroInk.copy(alpha = 0.65f),
            Offset(-r * 1.15f, r * 0.55f),
            Size(r * 2.3f, r * 0.56f),
        )
        withTransform({
            translate(r * 0.58f, -r * 0.66f)
            rotate(34f, Offset.Zero)
        }) {
            val calyx =
                Path().apply {
                    moveTo(-r * 0.24f, r * 0.10f)
                    lineTo(-r * 0.34f, -r * 0.34f)
                    lineTo(-r * 0.12f, -r * 0.14f)
                    lineTo(0f, -r * 0.42f)
                    lineTo(r * 0.12f, -r * 0.14f)
                    lineTo(r * 0.34f, -r * 0.34f)
                    lineTo(r * 0.24f, r * 0.10f)
                    close()
                }
            fillAndStroke(
                calyx,
                vWash(-r * 0.4f, r * 0.1f, PomegranateBright, PomegranateDark),
                ChiaroscuroInk,
                0.5f,
            )
        }
        drawCircle(
            Brush.radialGradient(
                0f to PomegranateBright,
                0.54f to PomegranateMid,
                0.88f to PomegranateDark,
                1f to ChiaroscuroInk,
                center = Offset(r * 0.22f, -r * 0.24f),
                radius = r * 1.24f,
            ),
            r,
            Offset.Zero,
        )
        drawCircle(ChiaroscuroInk.copy(alpha = 0.72f), r, Offset.Zero, style = oilStroke(0.55f))
        paintPomegranateCleftAndSeeds(r)
    }
}

private fun DrawScope.paintPomegranateCleftAndSeeds(r: Float) {
    val cleft =
        Path().apply {
            moveTo(-r * 0.14f, -r * 0.62f)
            cubicTo(-r * 0.96f, -r * 0.48f, -r * 1.06f, r * 0.44f, -r * 0.12f, r * 0.74f)
            cubicTo(r * 0.26f, r * 0.32f, r * 0.22f, -r * 0.28f, -r * 0.14f, -r * 0.62f)
            close()
        }
    drawPath(cleft, PomegranatePith)
    drawPath(cleft, PomegranateDark, style = oilStroke(0.75f))
    val rim = ChiaroscuroInk.copy(alpha = 0.7f)
    clipPath(cleft) {
        drawCircle(PomegranateDark, r * 0.76f, Offset(-r * 0.34f, r * 0.08f))
        for (i in ArilCoords.indices step 2) {
            paintBead(
                Offset(ArilCoords[i] * r, ArilCoords[i + 1] * r),
                r * 0.155f,
                ArilRuby,
                rim,
                ArilGlint,
            )
        }
    }
    paintBead(Offset(-r * 1.38f, r * 0.80f), r * 0.135f, ArilRuby, ChiaroscuroInk, ArilGlint)
    paintBead(Offset(-r * 1.06f, r * 0.94f), r * 0.12f, ArilRuby, ChiaroscuroInk, ArilGlint)
    paintBead(Offset(-r * 1.62f, r * 0.96f), r * 0.11f, ArilRuby, ChiaroscuroInk, ArilGlint)
}

/**
 * Baroque curling antique-gold and dusky olive vines framing the stone plinth and lower corners.
 */
private fun DrawScope.paintBaroqueGiltVines() {
    paintCornerGiltVine(mirror = false)
    paintCornerGiltVine(mirror = true)
}

private fun DrawScope.paintCornerGiltVine(mirror: Boolean) {
    withTransform({
        if (mirror) {
            translate(DRAWER_SCENE_W, 0f)
            scale(-1f, 1f, Offset.Zero)
        }
    }) {
        val mainScroll =
            Path().apply {
                moveTo(86f, 224f)
                cubicTo(64f, 212f, 52f, 192f, 56f, 174f)
                cubicTo(59f, 160f, 74f, 158f, 76f, 169f)
                cubicTo(78f, 177f, 68f, 181f, 64f, 174f)
            }
        val outerBranch =
            Path().apply {
                moveTo(64f, 212f)
                cubicTo(42f, 206f, 24f, 190f, 22f, 170f)
                cubicTo(20f, 155f, 34f, 148f, 41f, 158f)
                cubicTo(46f, 165f, 38f, 172f, 32f, 166f)
            }
        val lowerCurl =
            Path().apply {
                moveTo(46f, 206f)
                cubicTo(32f, 218f, 18f, 216f, 14f, 202f)
                cubicTo(11f, 192f, 22f, 188f, 26f, 196f)
            }
        for (stem in arrayOf(mainScroll, outerBranch, lowerCurl)) {
            drawPath(stem, ChiaroscuroInk, alpha = 0.72f, style = oilStroke(3.0f))
            drawPath(stem, GoldBronze, style = oilStroke(1.9f))
            drawPath(stem, GoldAntique, alpha = 0.90f, style = oilStroke(1.05f))
            drawPath(stem, GoldHighlight, alpha = 0.48f, style = oilStroke(0.45f))
        }
        paintVineLeavesAndBerries()
    }
}

private fun DrawScope.paintVineLeavesAndBerries() {
    val specs =
        floatArrayOf(
            55f,
            188f,
            -140f,
            15f,
            58f,
            175f,
            -35f,
            12f,
            38f,
            198f,
            -122f,
            16f,
            24f,
            176f,
            -68f,
            13f,
            48f,
            212f,
            162f,
            13f,
            72f,
            216f,
            -102f,
            11f,
        )
    for (i in specs.indices step 4) {
        val base = Offset(specs[i], specs[i + 1])
        val angle = specs[i + 2] * DEG
        val len = specs[i + 3]
        val leaf = Path().apply { addLeafBlade(base, angle, len, len * 0.28f) }
        val fill =
            if ((i / 4) % 2 == 0) vWash(base.y - len, base.y + len * 0.4f, GoldAntique, GoldBronze)
            else vWash(base.y - len, base.y + len * 0.4f, MossLit, MossDark)
        fillAndStroke(leaf, fill, ChiaroscuroInk.copy(alpha = 0.78f), 0.48f)
        drawLine(
            GoldHighlight.copy(alpha = 0.42f),
            base,
            Offset(base.x + cos(angle) * len * 0.76f, base.y + sin(angle) * len * 0.76f),
            0.42f,
            StrokeCap.Round,
        )
    }
    paintBead(Offset(66f, 173f), 1.55f, GoldAntique)
    paintBead(Offset(34f, 163f), 1.55f, GoldAntique)
    paintBead(Offset(24f, 196f), 1.55f, GoldAntique)
}

private fun DrawScope.paintChiaroscuroFraming() {
    val center = Offset(DRAWER_SCENE_W * 0.5f, DRAWER_SCENE_H * 0.48f)
    withTransform({ scale(1f, DRAWER_SCENE_H / DRAWER_SCENE_W, center) }) {
        drawCircle(
            Brush.radialGradient(
                0f to Color.Transparent,
                0.56f to Color.Transparent,
                0.84f to ChiaroscuroInk.copy(alpha = 0.42f),
                1f to ChiaroscuroInk.copy(alpha = 0.78f),
                center = center,
                radius = DRAWER_SCENE_W * 0.64f,
            ),
            DRAWER_SCENE_W * 0.64f,
            center,
        )
    }
}

/**
 * Full drawer whitespace oil-painting tableau in [DRAWER_SCENE_W] by [DRAWER_SCENE_H] units: moody
 * stormy sky, luminous staring eye-moon, rolling Tuscan hills with cypresses and a distant arched
 * viaduct, mossy carved Baroque stone plinth bearing our crowned winged fish-bird and a split
 * scarlet pomegranate, framed by Baroque curling gilt vines and chiaroscuro shadows.
 */
internal fun DrawScope.paintFeverMuseumGallery() {
    paintGallerySky()
    paintStaringEyeMoon(center = Offset(154f, 44f), radius = 19.2f, showHaloRing = true)
    paintTuscanHillsAndViaduct()
    vignette(Offset(146f, 122f), Size(146f, 108f), solid = 0.60f)
    paintBaroqueStonePlinth()
    paintCrownedWingedFishBird(anchor = Offset(138f, 169f), scale = 1.62f, spreadFarWing = true)
    paintPlinthPomegranate(center = Offset(191f, 161.5f), radius = 11.8f)
    paintBaroqueGiltVines()
    paintChiaroscuroFraming()
}

/**
 * Surreal Renaissance gallery oil tableau painted once per size in the tab drawer's open space. See
 * [DrawerStillScene].
 */
@Composable
internal fun FeverMuseumDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        paintedDrawerScene(scene, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
            paintFeverMuseumGallery()
        }
    }
}
