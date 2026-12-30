package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * The Vacation theme's hotel-stationery artistry: sun-baked Venetian lime plaster pages framed by
 * whisper-soft vintage palm fronds and white lotus outlines, deep peacock-emerald title bars with a
 * slim gilded lotus-scroll frieze, and concave notched-corner double-rule antique-gold card frames.
 * Hero and drawer scenes live in VacationHero.kt and VacationDrawerScene.kt. Everything is built
 * deterministically from fixed seeds and cached inside drawWithCache for zero draw allocations.
 */

private const val VACATION_SEED = 2026
private const val VACATION_DEG = (PI / 180.0).toFloat()
private const val RAD_TO_DEG = (180.0 / PI).toFloat()
private const val FRIEZE_REPEAT_DP = 52f
private const val FRIEZE_BAND_DP = 9.5f
private val PlasterFieldHeight = 1000.dp

private class LotusFrame(val origin: Offset, val angle: Float, val scale: Float) {
    private val ux = cos(angle) * scale
    private val uy = sin(angle) * scale

    fun at(along: Float, across: Float): Offset =
        Offset(origin.x + ux * along - uy * across, origin.y + uy * along + ux * across)
}

private fun Path.vMove(p: Offset) = moveTo(p.x, p.y)

private fun Path.vLine(p: Offset) = lineTo(p.x, p.y)

private fun Path.vQuad(c: Offset, p: Offset) = quadraticTo(c.x, c.y, p.x, p.y)

private fun Path.vCubic(a: Offset, b: Offset, p: Offset) = cubicTo(a.x, a.y, b.x, b.y, p.x, p.y)

/** Builds an axis-aligned rectangle path with inward concave quarter-circle corner notches. */
internal fun buildNotchedRectPath(width: Float, height: Float, notch: Float, inset: Float = 0f): Path {
    val maxR = (min(width, height) * 0.44f).coerceAtLeast(0f)
    val baseR = notch.coerceIn(0f, maxR)
    val d = inset.coerceIn(0f, maxR)
    val rc = (baseR + d).coerceAtMost(maxR)
    return Path().apply {
        if (rc <= d + 0.01f) {
            addRect(Rect(d, d, (width - d).coerceAtLeast(d), (height - d).coerceAtLeast(d)))
            return@apply
        }
        val dx = sqrt((rc * rc - d * d).coerceAtLeast(0f))
        val theta = asin((d / rc).coerceIn(0f, 1f)) * RAD_TO_DEG
        val span = 90f - 2f * theta
        moveTo(dx, d)
        lineTo(width - dx, d)
        arcTo(Rect(width - rc, -rc, width + rc, rc), 180f - theta, -span, false)
        lineTo(width - d, height - dx)
        arcTo(Rect(width - rc, height - rc, width + rc, height + rc), 270f - theta, -span, false)
        lineTo(dx, height - d)
        arcTo(Rect(-rc, height - rc, rc, height + rc), 360f - theta, -span, false)
        lineTo(d, dx)
        arcTo(Rect(-rc, -rc, rc, rc), 90f - theta, -span, false)
        close()
    }
}

/** Concave notched-corner hotel-stationery card silhouette matching the Vacation mockups. */
internal class VacationNotchedShape(private val notchRadius: Dp = 8.dp) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val notchPx = with(density) { notchRadius.toPx() }
        return Outline.Generic(buildNotchedRectPath(size.width, size.height, notchPx))
    }
}

/**
 * Adds a 5-petal painterly white lotus blossom anchored at its base [base], opening along [angle]
 * (in radians). Fills outer ivory petals, inner cupped petals, warm base shading, and gold calyx.
 */
private fun addLotusBlossom(
    petals: Path,
    shade: Path,
    calyx: Path,
    base: Offset,
    angle: Float,
    height: Float,
) {
    val f = LotusFrame(base, angle, height)
    fun addPetal(spread: Float, tipAlong: Float, tipAcross: Float, halfW: Float) {
        val baseSide = spread * 0.22f
        petals.vMove(f.at(0.04f, baseSide))
        petals.vCubic(
            f.at(tipAlong * 0.34f, tipAcross + halfW),
            f.at(tipAlong * 0.78f, tipAcross + halfW * 0.72f),
            f.at(tipAlong, tipAcross),
        )
        petals.vCubic(
            f.at(tipAlong * 0.76f, tipAcross - halfW * 0.68f),
            f.at(tipAlong * 0.32f, tipAcross - halfW),
            f.at(0.04f, baseSide),
        )
        petals.close()
    }
    // Outer sweeping wings, inner cupped pair, and pointed center petal.
    addPetal(-1f, 0.72f, -0.84f, 0.26f)
    addPetal(1f, 0.72f, 0.84f, 0.26f)
    addPetal(-0.6f, 0.90f, -0.44f, 0.24f)
    addPetal(0.6f, 0.90f, 0.44f, 0.24f)
    addPetal(0f, 1.0f, 0f, 0.27f)

    // Soft shaded base bell & golden calyx cup.
    shade.vMove(f.at(0.04f, -0.26f))
    shade.vCubic(f.at(0.32f, -0.44f), f.at(0.42f, 0.44f), f.at(0.04f, 0.26f))
    shade.close()

    calyx.vMove(f.at(0f, -0.34f))
    calyx.vQuad(f.at(0.18f, 0f), f.at(0f, 0.34f))
    calyx.vQuad(f.at(-0.08f, 0f), f.at(0f, -0.34f))
    calyx.close()
}

/**
 * Adds a gracefully arching tropical palm frond starting at [root] towards [angle] with alternating
 * narrow curved leaflets.
 */
private fun addPalmFrond(
    stems: Path,
    leaves: Path,
    root: Offset,
    angle: Float,
    length: Float,
    curve: Float,
    pairs: Int,
) {
    val f = LotusFrame(root, angle, length)
    fun spine(t: Float): Offset = f.at(t, curve * t * t)
    stems.vMove(root)
    stems.vQuad(f.at(0.52f, curve * 0.24f), spine(1f))
    for (i in 1..pairs) {
        val t = 0.14f + 0.80f * i / pairs
        val origin = spine(t)
        val env = sin(PI.toFloat() * (0.12f + 0.84f * i / pairs))
        val leafLen = length * (0.28f * env + 0.08f)
        val leafW = leafLen * 0.12f
        val slope = 2f * curve * t
        val tangent = angle + kotlin.math.atan(slope)
        for (side in floatArrayOf(-1f, 1f)) {
            val lAngle = tangent + side * (56f - 20f * t) * VACATION_DEG
            val lf = LotusFrame(origin, lAngle, leafLen)
            leaves.vMove(origin)
            leaves.vCubic(
                lf.at(0.32f, side * leafW * 1.15f),
                lf.at(0.72f, side * leafW * 0.55f),
                lf.at(1f, side * leafW * -0.45f),
            )
            leaves.vCubic(
                lf.at(0.68f, side * leafW * -0.15f),
                lf.at(0.30f, side * leafW * -0.65f),
                origin,
            )
            leaves.close()
        }
    }
}

private class PlasterPaths(
    val stems: Path,
    val leaves: Path,
    val lotusPetals: Path,
    val lotusShade: Path,
    val lotusCalyx: Path,
)

private class PlasterBlotch(val center: Offset, val radius: Float, val light: Boolean)

private fun Density.buildBackdropMotifs(width: Float): PlasterPaths {
    val stems = Path()
    val leaves = Path()
    val lotusPetals = Path()
    val lotusShade = Path()
    val lotusCalyx = Path()
    val dp = 1.dp.toPx()

    // Arching palm fronds tucked gently along left and right outer margins.
    val frondSpecs =
        listOf(
            Triple(Offset(-8f * dp, 240f * dp), -28f, 130f * dp) to 0.24f,
            Triple(Offset(width + 10f * dp, 385f * dp), -148f, 138f * dp) to -0.22f,
            Triple(Offset(-6f * dp, 565f * dp), -22f, 118f * dp) to 0.26f,
            Triple(Offset(width + 8f * dp, 735f * dp), -154f, 126f * dp) to -0.20f,
            Triple(Offset(-8f * dp, 885f * dp), -32f, 112f * dp) to 0.22f,
        )
    for ((spec, curve) in frondSpecs) {
        addPalmFrond(stems, leaves, spec.first, spec.second * VACATION_DEG, spec.third, curve, 9)
    }

    // Whisper-soft vintage lotus silhouettes tucked beside the margins.
    val lotusSpecs =
        listOf(
            Triple(Offset(20f * dp, 345f * dp), -68f, 34f * dp),
            Triple(Offset(width - 18f * dp, 225f * dp), -110f, 32f * dp),
            Triple(Offset(width - 24f * dp, 615f * dp), -114f, 36f * dp),
            Triple(Offset(22f * dp, 765f * dp), -64f, 32f * dp),
            Triple(Offset(width - 20f * dp, 895f * dp), -106f, 30f * dp),
        )
    for ((origin, deg, size) in lotusSpecs) {
        addLotusBlossom(lotusPetals, lotusShade, lotusCalyx, origin, deg * VACATION_DEG, size)
    }
    return PlasterPaths(stems, leaves, lotusPetals, lotusShade, lotusCalyx)
}

private fun Density.buildPlasterBlotches(width: Float): List<PlasterBlotch> {
    val random = Random(VACATION_SEED)
    val fieldH = PlasterFieldHeight.toPx()
    return List(12) { idx ->
        PlasterBlotch(
            center = Offset(random.nextFloat() * width, random.nextFloat() * fieldH),
            radius = (80f + random.nextFloat() * 140f).dp.toPx(),
            light = idx % 2 == 0,
        )
    }
}

private fun vacationMarginBrush(color: Color, edgeAlpha: Float): Brush {
    val edge = color.copy(alpha = edgeAlpha)
    val inner = color.copy(alpha = edgeAlpha * 0.14f)
    return Brush.horizontalGradient(
        0.00f to edge,
        0.13f to edge.copy(alpha = edgeAlpha * 0.65f),
        0.24f to inner,
        0.76f to inner,
        0.87f to edge.copy(alpha = edgeAlpha * 0.65f),
        1.00f to edge,
    )
}

/**
 * Sun-baked ivory Venetian plaster backdrop with soft tonal washes and whisper-soft palm fronds and
 * white lotus silhouettes along the outer page margins.
 */
internal fun Modifier.vacationBackdrop(background: Color, texture: VacationTexture): Modifier =
    drawWithCache {
        val w = size.width
        val motifs = buildBackdropMotifs(w)
        val blotches = buildPlasterBlotches(w)
        val blotchBrushes =
            blotches.map { b ->
                val tint =
                    if (b.light) texture.plasterGlow.copy(alpha = 0.24f)
                    else texture.plasterShadow.copy(alpha = 0.22f)
                Brush.radialGradient(
                    listOf(tint, Color.Transparent),
                    center = b.center,
                    radius = b.radius.coerceAtLeast(1f),
                )
            }
        val sunRadius = (w * 0.92f).coerceAtLeast(1f)
        val sunBrush =
            Brush.radialGradient(
                listOf(texture.plasterGlow.copy(alpha = 0.34f), Color.Transparent),
                center = Offset(w * 0.88f, w * 0.08f),
                radius = sunRadius,
            )
        val stemBrush = vacationMarginBrush(texture.leaf, 0.22f)
        val leafBrush = vacationMarginBrush(texture.leaf, 0.14f)
        val lotusFill = vacationMarginBrush(VacationLotusCream, 0.26f)
        val lotusLine = vacationMarginBrush(texture.lotusOutline, 0.32f)
        val stemStroke = Stroke(1.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val lineStroke = Stroke(0.75.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(sunBrush, sunRadius, Offset(w * 0.88f, w * 0.08f))
                for (i in blotches.indices) {
                    val b = blotches[i]
                    if (b.center.y - b.radius < size.height) {
                        drawCircle(blotchBrushes[i], b.radius, b.center)
                    }
                }
                drawPath(motifs.stems, stemBrush, style = stemStroke)
                drawPath(motifs.leaves, leafBrush)
                drawPath(motifs.lotusPetals, lotusFill)
                drawPath(motifs.lotusPetals, lotusLine, style = lineStroke)
                drawPath(motifs.lotusShade, lotusLine, style = lineStroke)
            }
        }
    }

private class LotusFriezePaths(
    val scrolls: Path,
    val lotusPetals: Path,
    val lotusShade: Path,
    val lotusCalyx: Path,
)

/**
 * Builds a slim horizontal gilded frieze of alternating white lotus blossoms connected by delicate
 * mirrored antique-gold S-scrolls, anchored along [baseY] and pointing along [upDir] (`-1f` for
 * bottom bar trim rising into the emerald bar, `+1f` for top edge hanging down).
 */
private fun Density.buildLotusFrieze(
    width: Float,
    baseY: Float,
    upDir: Float,
    bandHeightPx: Float,
): LotusFriezePaths {
    val dp = 1.dp.toPx()
    val count = (width / (FRIEZE_REPEAT_DP * dp)).toInt().coerceAtLeast(4)
    val step = width / count
    val scrolls = Path()
    val petals = Path()
    val shade = Path()
    val calyx = Path()
    val lotusH = (bandHeightPx * 0.84f).coerceAtLeast(4f * dp)
    val lotusAngle = if (upDir < 0f) -90f * VACATION_DEG else 90f * VACATION_DEG
    val yOff = { frac: Float -> baseY + upDir * bandHeightPx * frac }

    for (i in 0 until count) {
        val cx = (i + 0.5f) * step
        val leftX = i * step
        addLotusBlossom(petals, shade, calyx, Offset(cx, yOff(0.08f)), lotusAngle, lotusH)
        // Delicate mirrored antique-gold scrollwork bridging adjacent lotuses.
        for (side in floatArrayOf(-1f, 1f)) {
            val edgeX = if (side < 0f) leftX else leftX + step
            val startX = cx + side * step * 0.14f
            scrolls.moveTo(startX, yOff(0.14f))
            scrolls.cubicTo(
                cx + side * step * 0.25f,
                yOff(0.66f),
                cx + side * step * 0.37f,
                yOff(0.68f),
                cx + side * step * 0.42f,
                yOff(0.32f),
            )
            scrolls.cubicTo(
                cx + side * step * 0.44f,
                yOff(0.12f),
                edgeX - side * step * 0.04f,
                yOff(0.12f),
                edgeX - side * step * 0.06f,
                yOff(0.36f),
            )
            // Tiny inner curl dot accent at the crest of each scroll.
            scrolls.moveTo(cx + side * step * 0.29f, yOff(0.56f))
            scrolls.quadraticTo(
                cx + side * step * 0.24f,
                yOff(0.34f),
                cx + side * step * 0.28f,
                yOff(0.28f),
            )
        }
    }
    return LotusFriezePaths(scrolls, petals, shade, calyx)
}

/** Subtle mottled Venetian lime-plaster texture overlays inside a peacock-emerald bar. */
private fun DrawScope.drawEmeraldPlasterWash(width: Float, height: Float) {
    val lift = VacationEmeraldBarLift.copy(alpha = 0.20f)
    val deep = VacationEmeraldBarDeep.copy(alpha = 0.22f)
    drawOval(lift, Offset(width * 0.08f, -height * 0.45f), Size(width * 0.42f, height * 1.4f))
    drawOval(deep, Offset(width * 0.46f, -height * 0.2f), Size(width * 0.36f, height * 1.5f))
    drawOval(lift, Offset(width * 0.72f, -height * 0.55f), Size(width * 0.38f, height * 1.35f))
}

private fun DrawScope.drawLotusFrieze(
    frieze: LotusFriezePaths,
    trim: VacationTrim,
    scrollStroke: Stroke,
    petalStroke: Stroke,
) {
    drawPath(frieze.scrolls, trim.gold, style = scrollStroke)
    drawPath(frieze.lotusPetals, trim.lotus)
    drawPath(frieze.lotusShade, trim.lotusShade.copy(alpha = 0.65f))
    drawPath(frieze.lotusPetals, trim.gold.copy(alpha = 0.58f), style = petalStroke)
    drawPath(frieze.lotusCalyx, trim.goldLight)
}

/**
 * Draws the deep peacock-emerald top bar's subtle lime-plaster mottling and signature slim gilded
 * bottom frieze of curling gold scrollwork cradling small white lotus blossoms.
 */
internal fun Modifier.vacationBar(trim: VacationTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dp = 1.dp.toPx()
    val bandH = (FRIEZE_BAND_DP * dp).coerceAtMost(h * 0.24f)
    val ruleY = h - 0.6.dp.toPx()
    val frieze = buildLotusFrieze(w, ruleY - 0.5.dp.toPx(), upDir = -1f, bandHeightPx = bandH)
    val scrollStroke = Stroke(0.95.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val petalStroke = Stroke(0.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val ruleColor = trim.gold
    val sheen =
        Brush.horizontalGradient(
            0f to ruleColor,
            0.28f to trim.goldLight,
            0.55f to ruleColor,
            0.82f to trim.goldLight,
            1f to ruleColor,
        )
    onDrawBehind {
        clipRect { drawEmeraldPlasterWash(w, h) }
        drawLotusFrieze(frieze, trim, scrollStroke, petalStroke)
        drawLine(sheen, Offset(0f, ruleY), Offset(w, ruleY), strokeWidth = 1.2.dp.toPx())
    }
}

private fun Density.buildHeaderCornerFlourishes(
    width: Float,
    height: Float,
): PlasterPaths {
    val dp = 1.dp.toPx()
    val stems = Path()
    val leaves = Path()
    val petals = Path()
    val shade = Path()
    val calyx = Path()
    // Bottom-left and bottom-right corner arching palm fronds fanning upward inside the gold frame.
    addPalmFrond(
        stems,
        leaves,
        Offset(5f * dp, height - 3f * dp),
        -50f * VACATION_DEG,
        34f * dp,
        0.22f,
        6,
    )
    addPalmFrond(
        stems,
        leaves,
        Offset(width - 5f * dp, height - 3f * dp),
        -130f * VACATION_DEG,
        34f * dp,
        -0.22f,
        6,
    )
    // Corner lotus blooms cradling the inner angles of the emerald header band.
    addLotusBlossom(
        petals,
        shade,
        calyx,
        Offset(15f * dp, height - 5f * dp),
        -56f * VACATION_DEG,
        14f * dp,
    )
    addLotusBlossom(
        petals,
        shade,
        calyx,
        Offset(width - 15f * dp, height - 5f * dp),
        -124f * VACATION_DEG,
        14f * dp,
    )
    return PlasterPaths(stems, leaves, petals, shade, calyx)
}

/**
 * Draws the peacock-emerald header band of the drawer VM card (`02_drawer.jpg`): subtle plaster
 * gradient, slim top gilded lotus-scroll frieze, bottom-left and bottom-right palm-and-lotus corner
 * flourishes, and an antique-gold divider rule below.
 */
internal fun Modifier.vacationHeaderBand(trim: VacationTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dp = 1.dp.toPx()
    val bandH = (7.dp.toPx()).coerceAtMost(h * 0.2f)
    val topFrieze = buildLotusFrieze(w, 5.2.dp.toPx(), upDir = 1f, bandHeightPx = bandH)
    val corners = buildHeaderCornerFlourishes(w, h)
    val scrollStroke = Stroke(0.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val stemStroke = Stroke(0.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val petalStroke = Stroke(0.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val bg = Brush.verticalGradient(listOf(VacationEmeraldBarTop, VacationEmeraldBarBottom))
    val goldRule =
        Brush.horizontalGradient(
            0f to trim.gold,
            0.3f to trim.goldLight,
            0.7f to trim.gold,
            1f to trim.goldLight,
        )
    onDrawBehind {
        clipRect {
            drawRect(bg)
            drawEmeraldPlasterWash(w, h)
            drawLotusFrieze(topFrieze, trim, scrollStroke, petalStroke)
            drawPath(corners.stems, trim.gold, style = stemStroke)
            drawPath(corners.leaves, trim.gold.copy(alpha = 0.55f))
            drawPath(corners.lotusPetals, trim.lotus)
            drawPath(corners.lotusShade, trim.lotusShade.copy(alpha = 0.7f))
            drawPath(corners.lotusPetals, trim.gold.copy(alpha = 0.65f), style = petalStroke)
            drawPath(corners.lotusCalyx, trim.goldLight)
            drawLine(
                goldRule,
                Offset(0f, h - 0.7f * dp),
                Offset(w, h - 0.7f * dp),
                strokeWidth = 1.3.dp.toPx(),
            )
        }
    }
}

private fun Density.buildCardWatermarks(width: Float, height: Float): PlasterPaths {
    val dp = 1.dp.toPx()
    val stems = Path()
    val leaves = Path()
    val petals = Path()
    val shade = Path()
    val calyx = Path()
    addPalmFrond(
        stems,
        leaves,
        Offset(width + 4f * dp, height * 0.28f),
        -152f * VACATION_DEG,
        48f * dp,
        -0.22f,
        7,
    )
    addLotusBlossom(
        petals,
        shade,
        calyx,
        Offset(18f * dp, height - 2f * dp),
        -56f * VACATION_DEG,
        24f * dp,
    )
    return PlasterPaths(stems, leaves, petals, shade, calyx)
}

/**
 * Draws whisper-soft palm frond and lotus corner watermarks behind a card's content (placed inside
 * the card's `Surface` so they sit over the tinted card background rather than underneath it).
 */
internal fun Modifier.vacationCornerWatermarks(watermarkTint: Color): Modifier = drawWithCache {
    val watermarks = buildCardWatermarks(size.width, size.height)
    val wmStemStroke = Stroke(0.8.dp.toPx(), cap = StrokeCap.Round)
    val wmLineStroke = Stroke(0.55.dp.toPx(), cap = StrokeCap.Round)
    val wmFill = watermarkTint.copy(alpha = 0.14f)
    val wmLine = watermarkTint.copy(alpha = 0.22f)
    onDrawBehind {
        clipRect {
            drawPath(watermarks.stems, wmLine, style = wmStemStroke)
            drawPath(watermarks.leaves, wmFill)
            drawPath(watermarks.lotusPetals, wmFill)
            drawPath(watermarks.lotusPetals, wmLine, style = wmLineStroke)
        }
    }
}

/**
 * Signature Vacation notched-corner double-rule antique-gold hotel-stationery frame.
 */
internal fun Modifier.vacationFrame(
    notchRadius: Dp = 8.dp,
    outerColor: Color = VacationGold,
    innerColor: Color = VacationGoldLight,
    gap: Dp = 2.6.dp,
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val outerStrokePx = 1.25.dp.toPx()
    val innerStrokePx = 0.75.dp.toPx()
    val notchPx = notchRadius.toPx()
    val outerPath = buildNotchedRectPath(w, h, notchPx, inset = outerStrokePx / 2f)
    val innerInset = outerStrokePx + gap.toPx() + innerStrokePx / 2f
    val innerPath = buildNotchedRectPath(w, h, notchPx, inset = innerInset)
    val outerBrush =
        Brush.linearGradient(
            0f to outerColor,
            0.26f to lerp(outerColor, innerColor, 0.55f),
            0.52f to outerColor,
            0.78f to lerp(outerColor, VacationGoldDeep, 0.20f),
            1f to outerColor,
            start = Offset.Zero,
            end = Offset(w, h),
        )
    val innerBrush = SolidColor(innerColor.copy(alpha = 0.88f))
    val outerStroke = Stroke(outerStrokePx, join = StrokeJoin.Round)
    val innerStroke = Stroke(innerStrokePx, join = StrokeJoin.Round)
    onDrawWithContent {
        drawContent()
        drawPath(outerPath, outerBrush, style = outerStroke)
        drawPath(innerPath, innerBrush, style = innerStroke)
    }
}

/**
 * Draws an inset antique-gold double hairline rim inside a pill button (used on primary terracotta
 * CTAs and double-gold outlined buttons matching `04_controls.jpg`).
 */
internal fun Modifier.vacationDoublePillRim(
    outerColor: Color,
    innerColor: Color,
    inset: Dp = 2.6.dp,
    outerWidth: Dp = 1.25.dp,
    innerWidth: Dp = 0.75.dp,
): Modifier = drawWithCache {
    val outerPx = outerWidth.toPx()
    val innerPx = innerWidth.toPx()
    val gapPx = inset.toPx()
    val outerStroke = Stroke(outerPx)
    val innerStroke = Stroke(innerPx)
    val outerHalf = outerPx / 2f
    val innerOffset = outerPx + gapPx + innerPx / 2f
    val outerRadius = CornerRadius(((size.height - outerPx) / 2f).coerceAtLeast(0f))
    val innerRadius = CornerRadius(((size.height - innerOffset * 2f) / 2f).coerceAtLeast(0f))
    val outerSize =
        Size((size.width - outerPx).coerceAtLeast(0f), (size.height - outerPx).coerceAtLeast(0f))
    val innerSize =
        Size(
            (size.width - innerOffset * 2f).coerceAtLeast(0f),
            (size.height - innerOffset * 2f).coerceAtLeast(0f),
        )
    onDrawWithContent {
        drawContent()
        drawRoundRect(
            color = outerColor,
            topLeft = Offset(outerHalf, outerHalf),
            size = outerSize,
            cornerRadius = outerRadius,
            style = outerStroke,
        )
        drawRoundRect(
            color = innerColor,
            topLeft = Offset(innerOffset, innerOffset),
            size = innerSize,
            cornerRadius = innerRadius,
            style = innerStroke,
        )
    }
}
