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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Paris theme's drawer picture: a crisp, airy ink-and-watercolor Parisian morning along the
 * Seine — luminous zinc-blue and blush-champagne sky behind the Eiffel Tower, tiered Haussmann
 * limestone facades crowned with zinc mansard roofs and chimney pots, a multi-arch gilded stone
 * bridge reflecting in tranquil water, green Seine bouquiniste bookstalls on the left quay, a
 * bordeaux-rouge corner bistro awning on the right, and soft leafy chestnut boughs framing the
 * outer edges.
 */

private const val PARIS_SCENE_SEED = 1889
private const val TWO_PI = (2.0 * PI).toFloat()

// Palette harmonized with expected_golden_themes/paris/{01_connect,02_drawer}.jpg and Color.kt.
private val SkyZincTop = Color(0xFFBBD0E3)
private val SkyMorningMist = Color(0xFFEAEFF2)
private val SkyBlushGlow = Color(0xFFF7E0D2)
private val SunChampagne = Color(0xFFFFF7E6)
private val SunApricot = Color(0xFFF5D4BE)
private val CloudCream = Color(0xFFFFFBF4)
private val CloudShadow = Color(0xFFC8D3DF)
private val FarSkylineMist = Color(0xFFB2C0CE)

private val TowerLight = Color(0xFFD9BC95)
private val TowerBronze = Color(0xFFB58E67)
private val TowerShade = Color(0xFF8A6748)
private val TowerInk = Color(0xFF5A4331)

private val StoneLight = Color(0xFFF7F1E5)
private val StoneMid = Color(0xFFE8DEC9)
private val StoneShade = Color(0xFFD2C4AC)
private val StoneInk = Color(0xFF5A6572)

private val ZincLight = Color(0xFF7B92A8)
private val ZincMid = Color(0xFF576F87)
private val ZincDeep = Color(0xFF3A5068)
private val ChimneyClay = Color(0xFFC79A7B)
private val WindowSlate = Color(0xFF4F6780)
private val ParisWindowWarm = Color(0xFFF6E2B8)

private val SeineGlow = Color(0xFFC7D7E4)
private val SeineMid = Color(0xFF89A7BD)
private val SeineDeep = Color(0xFF5F8098)
private val BridgeVault = Color(0xFF596E82)
private val BrassGlow = Color(0xFFE9CB86)
private val BrassMid = Color(0xFFC49B52)
private val BrassShade = Color(0xFF8C6930)

private val BouquinisteLight = Color(0xFF488A76)
private val BouquinisteMid = Color(0xFF2E6D5B)
private val BouquinisteDeep = Color(0xFF1E4E40)
private val BistroRougeLight = Color(0xFFC54354)
private val BistroRouge = Color(0xFFA62B3D)
private val BistroRougeDeep = Color(0xFF7E1D2C)
private val BistroStripe = Color(0xFFF8F1E6)
private val IronInk = Color(0xFF283A4E)

private val ChestnutLight = Color(0xFF9AB490)
private val ChestnutMid = Color(0xFF66886A)
private val ChestnutDeep = Color(0xFF3E5E4B)
private val BlossomCream = Color(0xFFFBF1E4)
private val BlossomBlush = Color(0xFFEED3CD)

private class HaussmannBlock(
    val left: Float,
    val right: Float,
    val baseY: Float,
    val eaveY: Float,
    val roofY: Float,
    val cols: Int,
)

private class BridgeArch(
    val left: Float,
    val right: Float,
    val springY: Float,
    val crownY: Float,
)

private fun inkStroke(width: Float) =
    Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun vWash(top: Float, bottom: Float, from: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom)

private fun vWash3(top: Float, bottom: Float, c0: Color, c1: Color, c2: Color): Brush =
    Brush.verticalGradient(listOf(c0, c1, c2), startY = top, endY = bottom)

private fun hWash(left: Float, right: Float, from: Color, to: Color): Brush =
    Brush.horizontalGradient(listOf(from, to), startX = left, endX = right)

private fun DrawScope.fillAndInk(
    path: Path,
    fill: Brush,
    line: Color,
    width: Float = 0.45f,
    alpha: Float = 1f,
) {
    drawPath(path, fill, alpha = alpha)
    drawPath(path, line, alpha = alpha, style = inkStroke(width))
}

/** Luminous Parisian morning sky: zinc-blue aloft warming to blush-champagne behind the tower. */
private fun DrawScope.paintParisMorningSky() {
    drawRect(
        vWash3(0f, 136f, SkyZincTop, SkyMorningMist, SkyBlushGlow),
        Offset(-4f, -4f),
        Size(DRAWER_SCENE_W + 8f, 140f),
    )
    val sunCenter = Offset(146f, 98f)
    drawCircle(
        Brush.radialGradient(
            listOf(SunChampagne, SunApricot.copy(alpha = 0.62f), Color.Transparent),
            center = sunCenter,
            radius = 128f,
        ),
        radius = 128f,
        center = sunCenter,
    )
    paintWatercolorCloud(Offset(76f, 52f), 34f, 10f)
    paintWatercolorCloud(Offset(216f, 56f), 32f, 9.5f)
    paintWatercolorCloud(Offset(152f, 38f), 22f, 6.5f)
    paintFarHorizonHaze()
}

private fun DrawScope.paintWatercolorCloud(center: Offset, rx: Float, ry: Float) {
    val shadow =
        Path().apply {
            addOval(
                Rect(
                    center.x - rx * 0.72f,
                    center.y - ry * 0.10f,
                    center.x + rx * 0.74f,
                    center.y + ry * 0.85f,
                ),
            )
        }
    drawPath(shadow, CloudShadow, alpha = 0.24f)
    val puffs =
        Path().apply {
            addOval(
                Rect(
                    center.x - rx * 0.85f,
                    center.y - ry * 0.35f,
                    center.x - rx * 0.05f,
                    center.y + ry * 0.60f,
                ),
            )
            addOval(
                Rect(
                    center.x - rx * 0.42f,
                    center.y - ry * 0.95f,
                    center.x + rx * 0.42f,
                    center.y + ry * 0.55f,
                ),
            )
            addOval(
                Rect(
                    center.x + rx * 0.05f,
                    center.y - ry * 0.45f,
                    center.x + rx * 0.88f,
                    center.y + ry * 0.58f,
                ),
            )
        }
    drawPath(puffs, CloudCream, alpha = 0.68f)
}

private fun DrawScope.paintFarHorizonHaze() {
    val haze =
        Path().apply {
            moveTo(-4f, 136f)
            lineTo(-4f, 122f)
            lineTo(38f, 118f)
            lineTo(96f, 120f)
            quadraticTo(146f, 114f, 198f, 120f)
            lineTo(254f, 117f)
            lineTo(296f, 122f)
            lineTo(296f, 136f)
            close()
        }
    drawPath(
        haze,
        vWash(114f, 136f, FarSkylineMist.copy(alpha = 0.36f), StoneMid.copy(alpha = 0.24f)),
    )
}

/** Tranquil Seine water wash bleeding softly beneath the vignette. */
private fun DrawScope.paintSeineBase() {
    drawRect(
        vWash3(132f, 228f, SeineGlow, SeineMid, SeineDeep),
        Offset(-6f, 132f),
        Size(DRAWER_SCENE_W + 12f, 102f),
    )
}

/** Eiffel Tower half-width curve as a function of normalized height t in [0, 1] (bottom to top). */
private fun eiffelHalfWidth(t: Float): Float {
    val inv = 1f - t
    return 1.8f + 19.6f * inv * inv * inv + 1.8f * inv
}

/** Iconic Eiffel Tower rising in warm sepia-bronze watercolor and crisp architectural ink. */
private fun DrawScope.paintEiffelTower() {
    val cx = 146f
    val baseY = 135f
    val summitY = 33f
    val deck1Y = 109f
    val deck2Y = 85f
    val body = buildEiffelSilhouette(cx, baseY, summitY)
    val brush = vWash3(summitY, baseY, TowerLight, TowerBronze, TowerShade)
    fillAndInk(body, brush, TowerInk.copy(alpha = 0.78f), width = 0.55f)
    paintEiffelCutouts(cx, baseY, deck1Y, deck2Y)
    paintEiffelLattice(cx, baseY, summitY, deck1Y, deck2Y)
    paintEiffelDecks(cx, deck1Y, deck2Y, summitY)
}

private fun buildEiffelSilhouette(cx: Float, baseY: Float, summitY: Float): Path {
    val steps = 16
    val path = Path()
    for (i in 0..steps) {
        val t = i / steps.toFloat()
        val y = baseY - t * (baseY - summitY)
        val hw = eiffelHalfWidth(t)
        if (i == 0) path.moveTo(cx - hw, y) else path.lineTo(cx - hw, y)
    }
    path.lineTo(cx - 1.4f, summitY - 4f)
    path.lineTo(cx, summitY - 9.5f)
    path.lineTo(cx + 1.4f, summitY - 4f)
    for (i in steps downTo 0) {
        val t = i / steps.toFloat()
        val y = baseY - t * (baseY - summitY)
        val hw = eiffelHalfWidth(t)
        path.lineTo(cx + hw, y)
    }
    path.close()
    return path
}

private fun DrawScope.paintEiffelCutouts(
    cx: Float,
    baseY: Float,
    deck1Y: Float,
    deck2Y: Float,
) {
    val baseArch =
        Path().apply {
            moveTo(cx - 14.5f, baseY + 0.5f)
            cubicTo(cx - 13.0f, baseY - 17.5f, cx + 13.0f, baseY - 17.5f, cx + 14.5f, baseY + 0.5f)
            close()
        }
    drawPath(baseArch, vWash(deck1Y, baseY, SunChampagne, SkyBlushGlow))
    drawPath(baseArch, TowerInk.copy(alpha = 0.72f), style = inkStroke(0.55f))
    // Decorative scalloped arch lace band directly beneath the first observation deck.
    val archLace =
        Path().apply {
            moveTo(cx - 15.2f, baseY - 7.5f)
            cubicTo(cx - 12.2f, baseY - 19.6f, cx + 12.2f, baseY - 19.6f, cx + 15.2f, baseY - 7.5f)
        }
    drawPath(archLace, TowerInk.copy(alpha = 0.45f), style = inkStroke(0.45f))
    val midWindow =
        Path().apply {
            moveTo(cx - 6.8f, deck1Y - 1.5f)
            lineTo(cx - 3.6f, deck2Y + 2.2f)
            lineTo(cx + 3.6f, deck2Y + 2.2f)
            lineTo(cx + 6.8f, deck1Y - 1.5f)
            close()
        }
    drawPath(midWindow, vWash(deck2Y, deck1Y, SunChampagne, SkyBlushGlow), alpha = 0.88f)
    drawPath(midWindow, TowerInk.copy(alpha = 0.55f), style = inkStroke(0.42f))
}

private fun DrawScope.paintEiffelLattice(
    cx: Float,
    baseY: Float,
    summitY: Float,
    deck1Y: Float,
    deck2Y: Float,
) {
    val lines = Path()
    val height = baseY - summitY
    // Upper tapered shaft X-bracing from deck 2 to summit.
    val tiers = 7
    for (i in 0 until tiers) {
        val y0 = deck2Y - (i / tiers.toFloat()) * (deck2Y - summitY - 4f)
        val y1 = deck2Y - ((i + 1) / tiers.toFloat()) * (deck2Y - summitY - 4f)
        val w0 = eiffelHalfWidth((baseY - y0) / height) * 0.82f
        val w1 = eiffelHalfWidth((baseY - y1) / height) * 0.82f
        lines.moveTo(cx - w0, y0)
        lines.lineTo(cx + w1, y1)
        lines.moveTo(cx + w0, y0)
        lines.lineTo(cx - w1, y1)
        lines.moveTo(cx - w1, y1)
        lines.lineTo(cx + w1, y1)
    }
    // Lower leg inner structural ribs flanking the base arch.
    for (side in floatArrayOf(-1f, 1f)) {
        lines.moveTo(cx + side * 19.0f, baseY)
        lines.lineTo(cx + side * 11.4f, deck1Y)
        lines.moveTo(cx + side * 15.8f, baseY - 6f)
        lines.lineTo(cx + side * 17.6f, baseY - 11f)
        lines.moveTo(cx + side * 13.0f, baseY - 13f)
        lines.lineTo(cx + side * 15.2f, baseY - 19f)
        lines.moveTo(cx + side * 9.8f, deck1Y - 2f)
        lines.lineTo(cx + side * 5.2f, deck2Y + 2f)
    }
    drawPath(lines, TowerInk.copy(alpha = 0.55f), style = inkStroke(0.38f))
    // Sunlit champagne left highlight along the tower edge.
    val sheen =
        Path().apply {
            moveTo(cx - 21.8f, baseY)
            quadraticTo(cx - 10.6f, deck1Y, cx - 5.2f, deck2Y)
            lineTo(cx - 1.9f, summitY)
        }
    drawPath(sheen, SunChampagne.copy(alpha = 0.58f), style = inkStroke(0.65f))
}

private fun DrawScope.paintEiffelDecks(
    cx: Float,
    deck1Y: Float,
    deck2Y: Float,
    summitY: Float,
) {
    val decks =
        listOf(
            Triple(deck1Y, 15.6f, 3.6f),
            Triple(deck2Y, 9.4f, 2.8f),
            Triple(summitY + 1.5f, 3.8f, 2.2f),
        )
    for ((y, hw, h) in decks) {
        val rect = Path().apply { addRect(Rect(cx - hw, y - h * 0.5f, cx + hw, y + h * 0.5f)) }
        fillAndInk(rect, vWash(y - h, y + h, TowerLight, TowerShade), TowerInk, width = 0.45f)
        drawLine(
            BrassGlow.copy(alpha = 0.72f),
            Offset(cx - hw + 0.8f, y - h * 0.15f),
            Offset(cx + hw - 0.8f, y - h * 0.15f),
            strokeWidth = 0.55f,
        )
    }
    drawCircle(
        Brush.radialGradient(
            listOf(
                SunChampagne.copy(alpha = 0.85f),
                BrassGlow.copy(alpha = 0.30f),
                Color.Transparent,
            ),
            center = Offset(cx, summitY - 8.5f),
            radius = 8f,
        ),
        radius = 8f,
        center = Offset(cx, summitY - 8.5f),
    )
}

/** Tiered Haussmann riverfront buildings framing the Eiffel Tower with zinc mansard roofs. */
private fun DrawScope.paintHaussmannRiverfront() {
    val blocks =
        listOf(
            HaussmannBlock(
                left = 4f,
                right = 42f,
                baseY = 136f,
                eaveY = 102f,
                roofY = 89f,
                cols = 4,
            ),
            HaussmannBlock(
                left = 40f,
                right = 84f,
                baseY = 136f,
                eaveY = 95f,
                roofY = 81f,
                cols = 5,
            ),
            HaussmannBlock(
                left = 82f,
                right = 117f,
                baseY = 136f,
                eaveY = 105f,
                roofY = 94f,
                cols = 4,
            ),
            HaussmannBlock(
                left = 175f,
                right = 210f,
                baseY = 136f,
                eaveY = 104f,
                roofY = 93f,
                cols = 4,
            ),
            HaussmannBlock(
                left = 208f,
                right = 252f,
                baseY = 136f,
                eaveY = 93f,
                roofY = 79f,
                cols = 5,
            ),
            HaussmannBlock(
                left = 250f,
                right = 289f,
                baseY = 136f,
                eaveY = 100f,
                roofY = 88f,
                cols = 4,
            ),
        )
    for (block in blocks) {
        paintHaussmannBuilding(block)
    }
    paintFarBankTrees()
}

private fun DrawScope.paintHaussmannBuilding(b: HaussmannBlock) {
    val wallPath = Path().apply { addRect(Rect(b.left, b.eaveY, b.right, b.baseY)) }
    val wallBrush = hWash(b.left, b.right, StoneLight, StoneShade)
    fillAndInk(wallPath, wallBrush, StoneInk.copy(alpha = 0.65f), width = 0.45f)
    paintHaussmannRoof(b)
    paintHaussmannWindows(b)
    // Signature horizontal Haussmann stone stringcourses & continuous 5th-floor balcony ledge.
    val balconyY = b.eaveY + 6.5f
    val lowerCorniceY = b.eaveY + (b.baseY - b.eaveY) * 0.56f
    drawLine(StoneLight, Offset(b.left - 0.8f, b.eaveY), Offset(b.right + 0.8f, b.eaveY), 1.3f)
    drawLine(
        StoneInk.copy(alpha = 0.65f),
        Offset(b.left - 0.8f, b.eaveY + 0.7f),
        Offset(b.right + 0.8f, b.eaveY + 0.7f),
        0.45f,
    )
    drawLine(
        IronInk.copy(alpha = 0.62f),
        Offset(b.left + 1f, balconyY),
        Offset(b.right - 1f, balconyY),
        0.75f,
    )
    drawLine(StoneShade, Offset(b.left, lowerCorniceY), Offset(b.right, lowerCorniceY), 0.9f)
}

private fun DrawScope.paintHaussmannRoof(b: HaussmannBlock) {
    val inset = (b.right - b.left) * 0.10f
    val roof =
        Path().apply {
            moveTo(b.left - 1.0f, b.eaveY)
            lineTo(b.left + inset, b.roofY)
            lineTo(b.right - inset, b.roofY)
            lineTo(b.right + 1.0f, b.eaveY)
            close()
        }
    fillAndInk(
        roof,
        vWash3(b.roofY, b.eaveY, ZincLight, ZincMid, ZincDeep),
        IronInk.copy(alpha = 0.72f),
        width = 0.45f,
    )
    // Standing-seam zinc ribs & ridge line.
    val seams = Path()
    for (i in 1 until b.cols) {
        val f = i / b.cols.toFloat()
        val topX = b.left + inset + f * (b.right - b.left - inset * 2f)
        val botX = b.left + f * (b.right - b.left)
        seams.moveTo(topX, b.roofY)
        seams.lineTo(botX, b.eaveY)
    }
    drawPath(seams, ZincLight.copy(alpha = 0.45f), style = inkStroke(0.35f))
    drawLine(
        ZincLight,
        Offset(b.left + inset, b.roofY),
        Offset(b.right - inset, b.roofY),
        strokeWidth = 0.7f,
    )
    paintRoofDormersAndChimneys(b, inset)
}

private fun DrawScope.paintRoofDormersAndChimneys(b: HaussmannBlock, inset: Float) {
    val span = b.right - b.left - inset * 2.2f
    val dormerCount = (b.cols - 1).coerceAtLeast(2)
    val dormerW = 3.2f
    val dormerH = ((b.eaveY - b.roofY) * 0.56f).coerceIn(4.2f, 6.4f)
    val dormerY = b.eaveY - dormerH - 1.4f
    for (i in 0 until dormerCount) {
        val cx = b.left + inset * 1.1f + (i + 0.5f) * (span / dormerCount)
        val frame = Rect(cx - dormerW * 0.5f, dormerY, cx + dormerW * 0.5f, dormerY + dormerH)
        drawRect(StoneLight, frame.topLeft, frame.size)
        drawRect(
            WindowSlate,
            Offset(frame.left + 0.6f, frame.top + 0.8f),
            Size(dormerW - 1.2f, dormerH - 1.4f),
        )
        drawArc(
            StoneMid,
            startAngle = 180f,
            sweepAngle = 180f,
            useCenter = true,
            topLeft = Offset(frame.left - 0.3f, frame.top - 1.3f),
            size = Size(dormerW + 0.6f, 2.6f),
        )
        drawRect(IronInk.copy(alpha = 0.55f), frame.topLeft, frame.size, style = inkStroke(0.32f))
    }
    // Classic Parisian stone chimney stacks topped with terracotta chimney pots (mitrons).
    for (side in floatArrayOf(0.18f, 0.78f)) {
        val sx = b.left + inset + span * side
        drawRect(StoneMid, Offset(sx, b.roofY - 4.4f), Size(5.4f, 4.6f))
        drawRect(
            StoneInk.copy(alpha = 0.55f),
            Offset(sx, b.roofY - 4.4f),
            Size(5.4f, 4.6f),
            style = inkStroke(0.35f),
        )
        for (p in 0..2) {
            drawRect(ChimneyClay, Offset(sx + 0.6f + p * 1.6f, b.roofY - 6.3f), Size(1.05f, 2.0f))
        }
    }
}

private fun DrawScope.paintHaussmannWindows(b: HaussmannBlock) {
    val rows = 3
    val padX = 3.2f
    val colStep = (b.right - b.left - padX * 2f) / b.cols
    val winW = (colStep * 0.52f).coerceIn(2.6f, 4.6f)
    val rowSpan = (b.baseY - b.eaveY - 6f) / rows
    val winH = (rowSpan * 0.64f).coerceIn(4.5f, 7.6f)
    for (r in 0 until rows) {
        val wy = b.eaveY + 3.2f + r * rowSpan
        for (c in 0 until b.cols) {
            val wx = b.left + padX + (c + 0.5f) * colStep - winW * 0.5f
            val warm = (r + c) % 4 == 1
            val glass = if (warm) lerp(WindowSlate, ParisWindowWarm, 0.42f) else WindowSlate
            drawRect(glass, Offset(wx, wy), Size(winW, winH))
            drawLine(
                StoneLight.copy(alpha = 0.75f),
                Offset(wx + winW * 0.5f, wy),
                Offset(wx + winW * 0.5f, wy + winH),
                strokeWidth = 0.35f,
            )
            // Delicate wrought-iron Juliette balcony rail across lower third of each tall window.
            drawLine(
                IronInk.copy(alpha = 0.72f),
                Offset(wx - 0.5f, wy + winH * 0.72f),
                Offset(wx + winW + 0.5f, wy + winH * 0.72f),
                strokeWidth = 0.48f,
            )
            drawRect(
                StoneInk.copy(alpha = 0.55f),
                Offset(wx, wy),
                Size(winW, winH),
                style = inkStroke(0.32f),
            )
        }
    }
}

private fun DrawScope.paintFarBankTrees() {
    val random = Random(PARIS_SCENE_SEED + 7)
    val centers =
        listOf(
            Offset(18f, 134f),
            Offset(38f, 133f),
            Offset(64f, 134f),
            Offset(92f, 133f),
            Offset(115f, 134f),
            Offset(178f, 134f),
            Offset(202f, 133f),
            Offset(230f, 134f),
            Offset(260f, 133f),
            Offset(280f, 134f),
        )
    for (c in centers) {
        val crown = Path()
        for (i in 0 until 8) {
            val a = random.nextFloat() * TWO_PI
            val dist = 1.5f + random.nextFloat() * 5.2f
            crown.addOval(
                Rect(
                    c + Offset(cos(a) * dist, sin(a) * dist * 0.65f),
                    3.2f + random.nextFloat() * 2.4f,
                ),
            )
        }
        drawPath(crown, ChestnutMid, alpha = 0.62f)
    }
}

/** Reflections of the morning sky, Eiffel Tower, bridge arches, and golden ripples on the Seine. */
private fun DrawScope.paintSeineReflections() {
    // Warm sunlit reflection ribbon shimmering vertically down the river center.
    val shimmerCenter = Offset(146f, 178f)
    withTransform({ scale(0.68f, 1.32f, shimmerCenter) }) {
        drawCircle(
            Brush.radialGradient(
                listOf(
                    SunChampagne.copy(alpha = 0.52f),
                    SunApricot.copy(alpha = 0.28f),
                    Color.Transparent,
                ),
                center = shimmerCenter,
                radius = 52f,
            ),
            radius = 52f,
            center = shimmerCenter,
        )
    }
    // Soft broken reflection of the Eiffel Tower spire & legs.
    val towerRef = Path()
    for (i in 0 until 10) {
        val y = 158f + i * 5.4f
        val halfW = (14f - i * 1.15f).coerceAtLeast(2.2f)
        towerRef.moveTo(146f - halfW, y)
        towerRef.lineTo(146f + halfW, y)
    }
    drawPath(towerRef, TowerBronze.copy(alpha = 0.26f), style = inkStroke(1.35f))
    // Gentle horizontal golden light ripples & white watercolor shimmer strokes.
    val random = Random(PARIS_SCENE_SEED + 3)
    val goldRipples = Path()
    val whiteRipples = Path()
    for (i in 0 until 34) {
        val t = i / 33f
        val y = 155f + t * 66f
        val spread = 30f + t * 44f
        val x = 146f + (random.nextFloat() - 0.5f) * spread * 2f
        val len = 6f + random.nextFloat() * (10f + t * 14f)
        val target = if (i % 3 == 0) goldRipples else whiteRipples
        target.moveTo(x - len * 0.5f, y)
        target.lineTo(x + len * 0.5f, y)
    }
    drawPath(goldRipples, BrassGlow, alpha = 0.48f, style = inkStroke(0.80f))
    drawPath(whiteRipples, CloudCream, alpha = 0.34f, style = inkStroke(0.55f))
}

/**
 * Classic arched Parisian stone bridge (Pont Alexandre III / Pont des Arts feel) with gilded lamps.
 */
private fun DrawScope.paintParisBridge() {
    val arches =
        listOf(
            BridgeArch(left = 34f, right = 98f, springY = 160f, crownY = 149f),
            BridgeArch(left = 106f, right = 186f, springY = 160f, crownY = 146.5f),
            BridgeArch(left = 194f, right = 258f, springY = 160f, crownY = 149f),
        )
    paintBridgeArchShadows(arches)
    paintBridgeMasonry(arches)
    paintBridgeBalustrade()
    for (pierX in floatArrayOf(38f, 102f, 190f, 254f)) {
        val deckY = bridgeDeckY(pierX)
        paintBridgeLampPost(Offset(pierX, deckY - 3.6f))
    }
}

private fun bridgeDeckY(x: Float): Float {
    val norm = ((x - 146f) / 146f).coerceIn(-1f, 1f)
    return 141.5f + norm * norm * 4.5f
}

private fun DrawScope.paintBridgeArchShadows(arches: List<BridgeArch>) {
    for (arch in arches) {
        val midX = (arch.left + arch.right) * 0.5f
        val vault =
            Path().apply {
                moveTo(arch.left, arch.springY)
                quadraticTo(midX, arch.crownY - 2f, arch.right, arch.springY)
                lineTo(arch.right - 2f, arch.springY + 5.5f)
                quadraticTo(midX, arch.crownY + 3f, arch.left + 2f, arch.springY + 5.5f)
                close()
            }
        drawPath(vault, BridgeVault, alpha = 0.42f)
        // Reflected arch shadow rippling on the Seine directly underneath.
        val reflection =
            Path().apply {
                moveTo(arch.left + 3f, arch.springY + 1.5f)
                quadraticTo(midX, arch.springY + 13f, arch.right - 3f, arch.springY + 1.5f)
            }
        drawPath(reflection, BridgeVault, alpha = 0.24f, style = inkStroke(2.0f))
    }
}

private fun DrawScope.paintBridgeMasonry(arches: List<BridgeArch>) {
    val deck =
        Path().apply {
            moveTo(16f, bridgeDeckY(16f))
            quadraticTo(146f, 138.2f, 276f, bridgeDeckY(276f))
            lineTo(276f, 161f)
            for (i in arches.indices.reversed()) {
                val a = arches[i]
                val midX = (a.left + a.right) * 0.5f
                lineTo(a.right, a.springY)
                quadraticTo(midX, a.crownY - 3.6f, a.left, a.springY)
            }
            lineTo(16f, 161f)
            close()
        }
    fillAndInk(
        deck,
        vWash3(140f, 161f, StoneLight, StoneMid, StoneShade),
        StoneInk.copy(alpha = 0.72f),
        width = 0.52f,
    )
    // Arch voussoir trims & gilded Pont Alexandre III medallion keystones.
    for (arch in arches) {
        val midX = (arch.left + arch.right) * 0.5f
        val rim =
            Path().apply {
                moveTo(arch.left - 0.5f, arch.springY)
                quadraticTo(midX, arch.crownY - 4.0f, arch.right + 0.5f, arch.springY)
            }
        drawPath(rim, StoneInk.copy(alpha = 0.65f), style = inkStroke(0.75f))
        val archApexY = (arch.springY + arch.crownY - 3.6f) * 0.5f
        val crestY = (bridgeDeckY(midX) + archApexY) * 0.5f
        drawCircle(BrassMid, 2.1f, Offset(midX, crestY))
        drawCircle(BrassGlow, 1.0f, Offset(midX, crestY))
    }
    // Cut-stone pier bases & cutwaters meeting the Seine.
    for (pierX in floatArrayOf(102f, 190f)) {
        val pier =
            Path().apply {
                moveTo(pierX - 4.8f, 154f)
                lineTo(pierX + 4.8f, 154f)
                lineTo(pierX + 5.6f, 162.5f)
                lineTo(pierX, 165.0f)
                lineTo(pierX - 5.6f, 162.5f)
                close()
            }
        fillAndInk(pier, hWash(pierX - 5f, pierX + 5f, StoneLight, StoneShade), StoneInk, 0.45f)
    }
}

private fun DrawScope.paintBridgeBalustrade() {
    val railTop =
        Path().apply {
            moveTo(16f, bridgeDeckY(16f) - 3.6f)
            quadraticTo(146f, 134.6f, 276f, bridgeDeckY(276f) - 3.6f)
        }
    val cornice =
        Path().apply {
            moveTo(16f, bridgeDeckY(16f) + 0.4f)
            quadraticTo(146f, 138.6f, 276f, bridgeDeckY(276f) + 0.4f)
        }
    drawPath(cornice, StoneLight, style = inkStroke(1.3f))
    drawPath(cornice, StoneInk.copy(alpha = 0.65f), style = inkStroke(0.42f))
    val posts = Path()
    var x = 22f
    while (x <= 270f) {
        val y = bridgeDeckY(x)
        posts.moveTo(x, y - 3.4f)
        posts.lineTo(x, y)
        x += 4.2f
    }
    drawPath(posts, IronInk.copy(alpha = 0.62f), style = inkStroke(0.42f))
    drawPath(railTop, IronInk.copy(alpha = 0.78f), style = inkStroke(0.75f))
}

/** Ornate gilded Parisian bridge candelabrum with softly glowing cream lantern globes. */
private fun DrawScope.paintBridgeLampPost(base: Offset) {
    // Stone pedestal & bronze fluted shaft.
    drawRect(StoneLight, Offset(base.x - 2.6f, base.y - 2.6f), Size(5.2f, 3.0f))
    drawRect(
        StoneInk.copy(alpha = 0.6f),
        Offset(base.x - 2.6f, base.y - 2.6f),
        Size(5.2f, 3.0f),
        style = inkStroke(0.35f),
    )
    drawLine(
        BrassShade,
        Offset(base.x, base.y - 2.6f),
        Offset(base.x, base.y - 14.5f),
        1.25f,
        StrokeCap.Round,
    )
    drawLine(
        BrassGlow,
        Offset(base.x - 0.3f, base.y - 3.0f),
        Offset(base.x - 0.3f, base.y - 13.8f),
        0.45f,
    )
    // Scrolled twin side arms.
    val arms =
        Path().apply {
            moveTo(base.x - 3.6f, base.y - 12.2f)
            quadraticTo(base.x, base.y - 10.6f, base.x + 3.6f, base.y - 12.2f)
        }
    drawPath(arms, BrassShade, style = inkStroke(0.65f))
    val globes =
        listOf(
            Offset(base.x, base.y - 15.6f) to 1.65f,
            Offset(base.x - 3.6f, base.y - 13.2f) to 1.25f,
            Offset(base.x + 3.6f, base.y - 13.2f) to 1.25f,
        )
    drawCircle(
        Brush.radialGradient(
            listOf(
                SunChampagne.copy(alpha = 0.68f),
                BrassGlow.copy(alpha = 0.24f),
                Color.Transparent,
            ),
            center = Offset(base.x, base.y - 14.5f),
            radius = 9f,
        ),
        radius = 9f,
        center = Offset(base.x, base.y - 14.5f),
    )
    for ((pos, r) in globes) {
        drawCircle(SunChampagne, r, pos)
        drawCircle(BrassMid, r, pos, style = inkStroke(0.35f))
    }
}

/** Foreground left stone quay wall, green Seine bouquiniste bookstalls, and iron streetlamp. */
private fun DrawScope.paintLeftQuayAndBouquinistes() {
    // True 1-point perspective left embankment sweeping from the bridge toward bottom-left.
    val promenade =
        Path().apply {
            moveTo(-6f, 162f)
            lineTo(98f, 164f)
            lineTo(20f, 220f)
            lineTo(-6f, 220f)
            close()
        }
    drawPath(promenade, vWash(162f, 220f, StoneLight, StoneMid))
    // Vertical dressed-limestone quay wall dropping directly into the Seine water.
    val quayWall =
        Path().apply {
            moveTo(98f, 164f)
            lineTo(20f, 220f)
            lineTo(20f, 234f)
            lineTo(98f, 174f)
            close()
        }
    fillAndInk(
        quayWall,
        vWash(164f, 232f, StoneMid, StoneShade),
        StoneInk.copy(alpha = 0.72f),
        width = 0.55f,
    )
    // Sunlit stone parapet coping cap & river lap highlight along the waterline.
    val parapet =
        Path().apply {
            moveTo(96f, 162.5f)
            lineTo(100f, 164.5f)
            lineTo(22f, 221.5f)
            lineTo(16f, 219.5f)
            close()
        }
    fillAndInk(parapet, hWash(16f, 100f, StoneLight, StoneMid), StoneInk.copy(alpha = 0.72f), 0.45f)
    paintLeftQuayAshlarLines()
    paintBouquinisteStall(Offset(86f, 169f), length = 26f, scale = 0.84f)
    paintBouquinisteStall(Offset(60f, 187f), length = 33f, scale = 1.0f)
    paintQuayStreetlamp(Offset(92f, 169f))
}

private fun DrawScope.paintLeftQuayAshlarLines() {
    val lines = Path()
    for (i in 1..6) {
        val t = i / 7f
        val x = 98f - t * 78f
        val topY = 164f + t * 56f
        val drop = 10f + t * 4f
        lines.moveTo(x, topY)
        lines.lineTo(x, topY + drop)
    }
    lines.moveTo(98f, 169f)
    lines.lineTo(20f, 227f)
    drawPath(lines, StoneInk.copy(alpha = 0.34f), style = inkStroke(0.40f))
    // Subtle white water-lap shimmer at the foot of the limestone quay wall.
    drawLine(CloudCream.copy(alpha = 0.46f), Offset(98f, 174.5f), Offset(20f, 234.5f), 0.75f)
}

/**
 * One iconic green Seine bouquiniste bookstall perched along the left quay parapet, with propped
 * lid, vintage cream Parisian prints, and colorful book spines.
 */
private fun DrawScope.paintBouquinisteStall(anchor: Offset, length: Float, scale: Float) {
    // Runs down-left along the quay parapet slope (-0.81, +0.58).
    val dx = -length * 0.81f
    val dy = length * 0.58f
    val boxH = 10.5f * scale
    val lidH = 11.8f * scale
    val front =
        Path().apply {
            moveTo(anchor.x, anchor.y)
            lineTo(anchor.x + dx, anchor.y + dy)
            lineTo(anchor.x + dx, anchor.y + dy + boxH)
            lineTo(anchor.x, anchor.y + boxH)
            close()
        }
    fillAndInk(
        front,
        vWash(anchor.y, anchor.y + dy + boxH, BouquinisteMid, BouquinisteDeep),
        IronInk.copy(alpha = 0.78f),
        width = 0.48f,
    )
    // Open propped-up green lid angled up behind the parapet box.
    val lid =
        Path().apply {
            moveTo(anchor.x - 1.0f, anchor.y - 0.6f)
            lineTo(anchor.x + dx - 1.0f, anchor.y + dy - 0.6f)
            lineTo(anchor.x + dx - 3.6f * scale, anchor.y + dy - lidH)
            lineTo(anchor.x - 3.6f * scale, anchor.y - lidH)
            close()
        }
    fillAndInk(
        lid,
        vWash(anchor.y - lidH, anchor.y + dy, BouquinisteLight, BouquinisteMid),
        IronInk.copy(alpha = 0.75f),
        width = 0.46f,
    )
    paintBouquinistePrintsAndBooks(anchor, Offset(dx, dy), lidH, scale)
}

private fun DrawScope.paintBouquinistePrintsAndBooks(
    anchor: Offset,
    delta: Offset,
    lidH: Float,
    scale: Float,
) {
    // Vintage cream Parisian print sheets pinned inside the propped green lid.
    for (p in 0..2) {
        val f = 0.16f + p * 0.28f
        val px = anchor.x + delta.x * f - 4.4f * scale
        val py = anchor.y + delta.y * f - lidH * 0.74f
        val pw = 4.8f * scale
        val ph = 5.8f * scale
        drawRect(BlossomCream, Offset(px, py), Size(pw, ph))
        drawRect(
            StoneInk.copy(alpha = 0.45f),
            Offset(px, py),
            Size(pw, ph),
            style = inkStroke(0.28f),
        )
        drawLine(
            TowerBronze,
            Offset(px + 0.8f, py + 1.8f),
            Offset(px + pw - 0.8f, py + 1.8f),
            0.45f,
        )
        drawLine(ZincMid, Offset(px + 0.8f, py + 3.6f), Offset(px + pw - 1.0f, py + 3.6f), 0.45f)
    }
    // Neat row of colorful vintage book spines along the open front tray.
    val bookColors =
        listOf(BistroRouge, BrassMid, ZincMid, BlossomCream, TowerBronze, BistroRougeLight)
    for (b in 0 until 6) {
        val f = 0.08f + b * 0.145f
        val bx = anchor.x + delta.x * f - 2.6f * scale
        val by = anchor.y + delta.y * f - 3.0f * scale
        val bw = 2.6f * scale
        val bh = 3.8f * scale
        drawRect(bookColors[b % bookColors.size], Offset(bx, by), Size(bw, bh))
        drawRect(
            IronInk.copy(alpha = 0.45f),
            Offset(bx, by),
            Size(bw, bh),
            style = inkStroke(0.26f),
        )
    }
}

/** Classic wrought-iron Parisian quay streetlamp (réverbère) with warm luminous lantern head. */
private fun DrawScope.paintQuayStreetlamp(base: Offset) {
    val topY = base.y - 44f
    drawLine(IronInk, base, Offset(base.x, topY + 6.5f), 1.75f, StrokeCap.Round)
    drawLine(
        ZincLight.copy(alpha = 0.55f),
        Offset(base.x - 0.5f, base.y - 3f),
        Offset(base.x - 0.5f, topY + 8.5f),
        0.48f,
    )
    // Ornate base pedestal.
    val pedestal =
        Path().apply {
            moveTo(base.x - 3.2f, base.y + 1f)
            lineTo(base.x - 1.8f, base.y - 8f)
            lineTo(base.x + 1.8f, base.y - 8f)
            lineTo(base.x + 3.2f, base.y + 1f)
            close()
        }
    fillAndInk(pedestal, hWash(base.x - 3.2f, base.x + 3.2f, ZincMid, IronInk), IronInk, 0.40f)
    // Glowing halo & hexagonal Parisian lantern head.
    val glowPos = Offset(base.x, topY + 2.5f)
    drawCircle(
        Brush.radialGradient(
            listOf(
                SunChampagne.copy(alpha = 0.72f),
                BrassGlow.copy(alpha = 0.28f),
                Color.Transparent,
            ),
            center = glowPos,
            radius = 11f,
        ),
        radius = 11f,
        center = glowPos,
    )
    val glass =
        Path().apply {
            moveTo(base.x - 2.9f, topY)
            lineTo(base.x + 2.9f, topY)
            lineTo(base.x + 2.0f, topY + 6.0f)
            lineTo(base.x - 2.0f, topY + 6.0f)
            close()
        }
    fillAndInk(glass, vWash(topY, topY + 6.0f, SunChampagne, BrassGlow), IronInk, 0.45f)
    val cap =
        Path().apply {
            moveTo(base.x - 3.7f, topY)
            quadraticTo(base.x, topY - 4.0f, base.x + 3.7f, topY)
            close()
        }
    drawPath(cap, IronInk)
    drawLine(
        BrassMid,
        Offset(base.x, topY - 3.3f),
        Offset(base.x, topY - 5.6f),
        0.72f,
        StrokeCap.Round,
    )
}

/** Foreground right stone quay, wrought-iron railing, bordeaux-rouge bistro awning & café table. */
private fun DrawScope.paintRightQuayAndBistro() {
    // True 1-point perspective right embankment mirroring the left bank.
    val terrace =
        Path().apply {
            moveTo(194f, 164f)
            lineTo(298f, 162f)
            lineTo(298f, 220f)
            lineTo(272f, 220f)
            close()
        }
    drawPath(terrace, vWash(162f, 220f, StoneLight, StoneMid))
    val quayWall =
        Path().apply {
            moveTo(194f, 164f)
            lineTo(272f, 220f)
            lineTo(272f, 234f)
            lineTo(194f, 174f)
            close()
        }
    fillAndInk(
        quayWall,
        vWash(164f, 232f, StoneMid, StoneShade),
        StoneInk.copy(alpha = 0.72f),
        0.55f,
    )
    // Parapet cap & river lap shimmer along the right stone wall.
    val parapet =
        Path().apply {
            moveTo(196f, 162.5f)
            lineTo(192f, 164.5f)
            lineTo(270f, 221.5f)
            lineTo(276f, 219.5f)
            close()
        }
    fillAndInk(
        parapet,
        hWash(192f, 276f, StoneMid, StoneLight),
        StoneInk.copy(alpha = 0.72f),
        0.45f,
    )
    paintRightQuayAshlarLines()
    paintWroughtIronQuayRailing()
    paintCornerBistroFacade()
    paintBistroCafeTable(Offset(234f, 198f))
}

private fun DrawScope.paintRightQuayAshlarLines() {
    val lines = Path()
    for (i in 1..6) {
        val t = i / 7f
        val x = 194f + t * 78f
        val topY = 164f + t * 56f
        val drop = 10f + t * 4f
        lines.moveTo(x, topY)
        lines.lineTo(x, topY + drop)
    }
    lines.moveTo(194f, 169f)
    lines.lineTo(272f, 227f)
    drawPath(lines, StoneInk.copy(alpha = 0.34f), style = inkStroke(0.40f))
    drawLine(CloudCream.copy(alpha = 0.46f), Offset(194f, 174.5f), Offset(272f, 234.5f), 0.75f)
}

private fun DrawScope.paintWroughtIronQuayRailing() {
    val start = Offset(196f, 165f)
    val end = Offset(248f, 202f)
    val railH = 10.5f
    drawLine(IronInk, start, end, 0.85f)
    drawLine(IronInk, start - Offset(0f, railH), end - Offset(0f, railH), 0.95f)
    val scrollwork = Path()
    for (i in 0..7) {
        val f = i / 7f
        val x = start.x + (end.x - start.x) * f
        val y = start.y + (end.y - start.y) * f
        scrollwork.moveTo(x, y)
        scrollwork.lineTo(x, y - railH)
        if (i < 7) {
            val midX = x + (end.x - start.x) / 14f
            val midY = y + (end.y - start.y) / 14f - railH * 0.5f
            scrollwork.addOval(Rect(Offset(midX, midY), 1.9f))
        }
    }
    drawPath(scrollwork, IronInk.copy(alpha = 0.76f), style = inkStroke(0.52f))
}

/** Charming corner Parisian bistro facade with warm panes and bordeaux-rouge scalloped awning. */
private fun DrawScope.paintCornerBistroFacade() {
    val wall = Path().apply { addRect(Rect(236f, 148f, 296f, 206f)) }
    fillAndInk(wall, hWash(236f, 296f, StoneLight, StoneShade), StoneInk.copy(alpha = 0.7f), 0.5f)
    // Enamel-navy café shopfront surround & warm glowing bistro window panes.
    val shopfront = Rect(241f, 168f, 292f, 204f)
    drawRect(IronInk, shopfront.topLeft, shopfront.size)
    for (p in 0..2) {
        val px = 244.5f + p * 15.0f
        drawRect(
            vWash(172f, 198f, SunChampagne, ParisWindowWarm),
            Offset(px, 172f),
            Size(11.8f, 24f),
            alpha = 0.88f,
        )
        drawLine(IronInk, Offset(px + 5.9f, 172f), Offset(px + 5.9f, 196f), 0.52f)
        drawLine(IronInk, Offset(px, 183f), Offset(px + 11.8f, 183f), 0.52f)
    }
    // Signature bordeaux-rouge Parisian bistro awning with crisp ivory stripes & scalloped valance.
    val awning =
        Path().apply {
            moveTo(234f, 162f)
            lineTo(294f, 159f)
            lineTo(283f, 178f)
            lineTo(222f, 181f)
            close()
        }
    fillAndInk(
        awning,
        vWash3(159f, 181f, BistroRougeLight, BistroRouge, BistroRougeDeep),
        IronInk.copy(alpha = 0.75f),
        width = 0.52f,
    )
    val stripes = Path()
    for (s in 0 until 6) {
        val f = 0.09f + s * 0.16f
        val topX = 234f + f * 60f
        val topY = 162f - f * 3f
        val botX = 222f + f * 61f
        val botY = 181f - f * 3f
        stripes.moveTo(topX, topY)
        stripes.lineTo(botX, botY)
    }
    drawPath(stripes, BistroStripe.copy(alpha = 0.75f), style = inkStroke(2.0f))
    // Scalloped valance & brass trim along the lower front edge of the awning.
    val scallops = Path()
    for (i in 0 until 8) {
        val f0 = i / 8f
        val f1 = (i + 1) / 8f
        val x0 = 222f + f0 * 61f
        val y0 = 181f - f0 * 3f
        val x1 = 222f + f1 * 61f
        val y1 = 181f - f1 * 3f
        scallops.addArc(Rect(x0, minOf(y0, y1) - 1.4f, x1, maxOf(y0, y1) + 3.0f), 0f, 180f)
    }
    drawPath(scallops, BistroRougeDeep)
    drawPath(scallops, BrassGlow, alpha = 0.85f, style = inkStroke(0.52f))
}

/** Tiny round marble-top Parisian bistro table with two wrought-iron chairs and a café cup. */
private fun DrawScope.paintBistroCafeTable(center: Offset) {
    // Table shadow & pedestal foot.
    drawOval(StoneInk, Offset(center.x - 9.5f, center.y + 6.0f), Size(19f, 4.0f), alpha = 0.22f)
    drawLine(IronInk, Offset(center.x, center.y), Offset(center.x, center.y + 8.0f), 1.05f)
    drawLine(
        IronInk,
        Offset(center.x - 4.2f, center.y + 8.0f),
        Offset(center.x + 4.2f, center.y + 8.0f),
        0.85f,
    )
    // Flanking wrought-iron café chairs.
    for (side in floatArrayOf(-1f, 1f)) {
        val cx = center.x + side * 10.8f
        val seatY = center.y + 2.2f
        drawLine(IronInk, Offset(cx - side * 1.9f, seatY), Offset(cx + side * 2.3f, seatY), 0.85f)
        drawLine(
            IronInk,
            Offset(cx + side * 2.0f, seatY),
            Offset(cx + side * 2.8f, seatY - 7.0f),
            0.80f,
        )
        drawLine(
            IronInk,
            Offset(cx - side * 1.5f, seatY),
            Offset(cx - side * 1.9f, seatY + 5.8f),
            0.72f,
        )
        drawLine(
            IronInk,
            Offset(cx + side * 1.9f, seatY),
            Offset(cx + side * 2.2f, seatY + 5.8f),
            0.72f,
        )
    }
    // Marble tabletop with brass rim & tiny espresso cup.
    drawOval(BlossomCream, Offset(center.x - 7.8f, center.y - 2.4f), Size(15.6f, 4.8f))
    drawOval(
        BrassMid,
        Offset(center.x - 7.8f, center.y - 2.4f),
        Size(15.6f, 4.8f),
        style = inkStroke(0.62f),
    )
    drawRect(CloudCream, Offset(center.x - 1.3f, center.y - 3.8f), Size(2.6f, 2.0f))
    drawLine(
        BistroRouge,
        Offset(center.x - 1.9f, center.y - 1.7f),
        Offset(center.x + 1.9f, center.y - 1.7f),
        0.52f,
    )
}

/** Soft leafy chestnut tree (marronnier) boughs framing the outer edges with spring blossoms. */
private fun DrawScope.paintChestnutBoughs() {
    paintChestnutBranch(
        origin = Offset(-4f, 44f),
        tip = Offset(58f, 68f),
        seedOffset = 11,
        clusterCount = 5,
    )
    paintChestnutBranch(
        origin = Offset(-4f, 76f),
        tip = Offset(44f, 92f),
        seedOffset = 19,
        clusterCount = 4,
    )
    paintChestnutBranch(
        origin = Offset(296f, 46f),
        tip = Offset(234f, 70f),
        seedOffset = 29,
        clusterCount = 5,
    )
    paintChestnutBranch(
        origin = Offset(296f, 78f),
        tip = Offset(248f, 94f),
        seedOffset = 37,
        clusterCount = 4,
    )
}

private fun DrawScope.paintChestnutBranch(
    origin: Offset,
    tip: Offset,
    seedOffset: Int,
    clusterCount: Int,
) {
    val random = Random(PARIS_SCENE_SEED + seedOffset)
    val ctrl = Offset((origin.x + tip.x) * 0.5f, minOf(origin.y, tip.y) - 10f)
    val stem =
        Path().apply {
            moveTo(origin.x, origin.y)
            quadraticTo(ctrl.x, ctrl.y, tip.x, tip.y)
        }
    drawPath(stem, TowerInk.copy(alpha = 0.62f), style = inkStroke(1.5f))
    for (i in 0 until clusterCount) {
        val t = 0.14f + (i / (clusterCount - 1f).coerceAtLeast(1f)) * 0.86f
        val u = 1f - t
        val cx = u * u * origin.x + 2f * u * t * ctrl.x + t * t * tip.x
        val cy = u * u * origin.y + 2f * u * t * ctrl.y + t * t * tip.y
        paintChestnutLeafCluster(Offset(cx, cy), 12f - t * 3f, random)
    }
}

private fun DrawScope.paintChestnutLeafCluster(center: Offset, radius: Float, random: Random) {
    val deep = Path()
    val mid = Path()
    val light = Path()
    for (i in 0 until 9) {
        val a = random.nextFloat() * TWO_PI
        val reach = radius * (0.25f + random.nextFloat() * 0.68f)
        val leafCenter = center + Offset(cos(a) * reach, sin(a) * reach * 0.78f)
        val leafR = 3.2f + random.nextFloat() * 3.0f
        val bucket =
            when (i % 3) {
                0 -> deep
                1 -> mid
                else -> light
            }
        bucket.addOval(Rect(leafCenter, leafR))
    }
    drawPath(deep, ChestnutDeep, alpha = 0.48f)
    drawPath(mid, ChestnutMid, alpha = 0.58f)
    drawPath(light, ChestnutLight, alpha = 0.56f)
    // Delicate chestnut spring blossom spire peeking from the sunlit foliage.
    if (random.nextFloat() > 0.35f) {
        val bx = center.x + (random.nextFloat() - 0.5f) * radius * 0.6f
        val by = center.y - radius * 0.38f
        drawOval(BlossomBlush, Offset(bx - 1.8f, by - 3.6f), Size(3.6f, 5.2f), alpha = 0.85f)
        drawCircle(BlossomCream, 1.3f, Offset(bx, by - 2.4f), alpha = 0.90f)
    }
}

/** Tiny ink-sketched Parisian swifts gliding in the bright morning sky. */
private fun DrawScope.paintMorningBirds() {
    val birds =
        listOf(
            Triple(Offset(102f, 44f), 4.6f, -6f),
            Triple(Offset(113f, 51f), 3.4f, 4f),
            Triple(Offset(188f, 42f), 4.4f, 8f),
            Triple(Offset(200f, 48f), 3.2f, -4f),
        )
    for ((pos, span, tilt) in birds) {
        withTransform({
            translate(pos.x, pos.y)
            rotate(tilt, Offset.Zero)
        }) {
            val wings =
                Path().apply {
                    moveTo(-span, 1.0f)
                    quadraticTo(-span * 0.45f, -1.8f, 0f, 0.4f)
                    quadraticTo(span * 0.45f, -1.8f, span, 1.0f)
                }
            drawPath(wings, IronInk.copy(alpha = 0.58f), style = inkStroke(0.65f))
        }
    }
}

internal fun DrawScope.paintParisScene() {
    paintParisMorningSky()
    paintSeineBase()
    vignette(Offset(146f, 126f), Size(146f, 106f), solid = 0.60f)
    paintEiffelTower()
    paintHaussmannRiverfront()
    paintSeineReflections()
    paintParisBridge()
    paintLeftQuayAndBouquinistes()
    paintRightQuayAndBistro()
    paintChestnutBoughs()
    paintMorningBirds()
}

/**
 * A luminous Parisian Seine riverfront — Eiffel Tower, Haussmann mansard roofs, arched stone
 * bridge, green bouquiniste bookstalls, and corner bistro awning — painted once per size in the tab
 * drawer's free space. See [DrawerStillScene].
 */
@Composable
internal fun ParisDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        paintedDrawerScene(scene, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
            paintParisScene()
        }
    }
}
