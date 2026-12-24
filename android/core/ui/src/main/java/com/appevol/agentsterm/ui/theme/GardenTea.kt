package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Garden Tea theme's botanical artistry: sunlit linen pages with faint engraved rose branches,
 * gilded trailing rose vines on title bars, and bone-china sage-and-gold card frames. The Connect
 * hero's illustration is in GardenTeaHero.kt. Everything is drawn procedurally from fixed seeds so
 * it scales cleanly at every density and stays deterministic in golden tests. Each motif is merged
 * into a few paths built inside drawWithCache, so redraws are a handful of draw calls and allocate
 * nothing.
 */

private const val BOTANICAL_SEED = 1840
private const val PETAL_COUNT = 12
private const val VINE_SWAG_DP = 104f
private const val DEG = (PI / 180.0).toFloat()
private val BotanicalFieldHeight = 1000.dp
private val BranchReach = 190.dp

/** How far the title bar's vine hangs over the page below it. */
private val VineOverhang = 6.dp

/** A point in a motif's own frame: [along] its axis and [across] it, from [origin]. */
private class MotifFrame(val origin: Offset, val angle: Float, val scale: Float) {
    private val ux = cos(angle) * scale
    private val uy = sin(angle) * scale

    fun at(along: Float, across: Float): Offset =
        Offset(origin.x + ux * along - uy * across, origin.y + uy * along + ux * across)
}

private fun Path.moveTo(p: Offset) = moveTo(p.x, p.y)

private fun Path.lineTo(p: Offset) = lineTo(p.x, p.y)

private fun Path.quadTo(c: Offset, p: Offset) = quadraticTo(c.x, c.y, p.x, p.y)

private fun Path.curveTo(a: Offset, b: Offset, p: Offset) = cubicTo(a.x, a.y, b.x, b.y, p.x, p.y)

/** Adds a pointed leaf growing from [base] towards [angle] (radians). */
internal fun Path.addLeaf(base: Offset, angle: Float, length: Float, halfWidth: Float) {
    val f = MotifFrame(base, angle, length)
    val w = halfWidth / length * 1.3f
    moveTo(base)
    curveTo(f.at(0.16f, w), f.at(0.58f, w), f.at(1f, 0f))
    curveTo(f.at(0.66f, -w * 0.9f), f.at(0.18f, -w * 1.1f), base)
    close()
}

/** Adds a leaf's midrib and [pairs] of side veins; see [addLeaf]. */
internal fun Path.addLeafVeins(
    base: Offset,
    angle: Float,
    length: Float,
    halfWidth: Float,
    pairs: Int,
) {
    val f = MotifFrame(base, angle, length)
    val w = halfWidth / length
    moveTo(base)
    lineTo(f.at(0.94f, 0f))
    for (i in 0 until pairs) {
        val t = 0.14f + 0.62f * i / pairs
        val reach = w * 0.74f * sin(PI.toFloat() * (t + 0.16f).coerceAtMost(1f))
        for (side in SIDES) {
            moveTo(f.at(t, 0f))
            quadTo(f.at(t + 0.09f, side * reach * 0.42f), f.at(t + 0.17f, side * reach))
        }
    }
}

/** Adds a ring of [petals] ruffled lobes around [center]. */
internal fun Path.addPetalRing(center: Offset, radius: Float, petals: Int, turn: Float) {
    val step = 2f * PI.toFloat() / petals
    val f = MotifFrame(center, 0f, radius)
    fun polar(r: Float, a: Float) = f.at(r * cos(a), r * sin(a))
    moveTo(polar(0.8f, turn))
    for (i in 0 until petals) {
        val a = turn + i * step
        curveTo(
            polar(1.13f, a + step * 0.1f),
            polar(1.13f, a + step * 0.82f),
            polar(0.8f, a + step),
        )
    }
    close()
}

/** Adds the outline of a half-open rosebud whose stem end is [base], opening towards [angle]. */
private fun Path.addBud(base: Offset, angle: Float, length: Float) {
    val f = MotifFrame(base, angle, length)
    moveTo(base)
    curveTo(f.at(0.1f, 0.5f), f.at(0.62f, 0.56f), f.at(0.95f, 0.3f))
    quadTo(f.at(0.86f, 0.12f), f.at(1.04f, 0f))
    quadTo(f.at(0.86f, -0.14f), f.at(0.92f, -0.32f))
    curveTo(f.at(0.6f, -0.56f), f.at(0.1f, -0.5f), base)
    close()
}

/** Adds the folded petals and sepals drawn over an [addBud] outline. */
private fun Path.addBudFolds(base: Offset, angle: Float, length: Float) {
    val f = MotifFrame(base, angle, length)
    moveTo(f.at(0.95f, 0.3f))
    curveTo(f.at(0.62f, 0.2f), f.at(0.4f, -0.1f), f.at(0.3f, -0.4f))
    moveTo(f.at(0.92f, -0.32f))
    curveTo(f.at(0.76f, -0.2f), f.at(0.66f, -0.08f), f.at(0.6f, 0.04f))
    moveTo(f.at(1.04f, 0f))
    quadTo(f.at(0.86f, 0.04f), f.at(0.76f, 0.16f))
    for (side in SIDES) {
        moveTo(base)
        quadTo(f.at(0.1f, side * 0.42f), f.at(0.42f, side * 0.62f))
    }
}

private val SIDES = floatArrayOf(-1f, 1f)

/** One botanical motif (a branch, a vine) merged into fills and lines by color. */
private class BotanicalInk {
    val stems = Path()
    val leaves = Path()
    val veins = Path()
    val buds = Path()
    val budLines = Path()

    fun leaf(base: Offset, angle: Float, length: Float, halfWidth: Float, veinPairs: Int) {
        leaves.addLeaf(base, angle, length, halfWidth)
        veins.addLeafVeins(base, angle, length, halfWidth, veinPairs)
    }

    fun bud(base: Offset, angle: Float, length: Float) {
        buds.addBud(base, angle, length)
        budLines.addBudFolds(base, angle, length)
    }
}

private class InkColors(
    val stem: Brush,
    val leafFill: Brush,
    val leafLine: Brush,
    val budFill: Brush,
    val budLine: Brush,
)

private class InkStrokes(val stem: Stroke, val outline: Stroke, val vein: Stroke)

private fun roundStroke(width: Float) =
    Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun DrawScope.drawInk(ink: BotanicalInk, colors: InkColors, strokes: InkStrokes) {
    drawPath(ink.stems, colors.stem, style = strokes.stem)
    drawPath(ink.leaves, colors.leafFill)
    drawPath(ink.leaves, colors.leafLine, style = strokes.outline)
    drawPath(ink.veins, colors.leafLine, style = strokes.vein)
    drawPath(ink.buds, colors.budFill)
    drawPath(ink.buds, colors.budLine, style = strokes.outline)
    drawPath(ink.budLines, colors.budLine, style = strokes.vein)
}

private class BranchSpec(
    val yDp: Float,
    val fromLeft: Boolean,
    val leanDeg: Float,
    val scale: Float,
    val buds: Boolean,
)

private val BackdropBranches =
    listOf(
        BranchSpec(yDp = 300f, fromLeft = false, leanDeg = 28f, scale = 1.0f, buds = true),
        BranchSpec(yDp = 520f, fromLeft = true, leanDeg = 24f, scale = 0.95f, buds = true),
        BranchSpec(yDp = 760f, fromLeft = false, leanDeg = 26f, scale = 1.05f, buds = true),
        BranchSpec(yDp = 960f, fromLeft = true, leanDeg = 28f, scale = 0.9f, buds = false),
    )

/**
 * Adds an engraved rose branch rising from the page's edge: an arching stem with broad veined
 * leaves alternating along it, and optionally two rosebuds low on the inner side.
 */
private fun BotanicalInk.addBranch(root: Offset, inward: Float, spec: BranchSpec, unit: Float) {
    val f = MotifFrame(root, (-90f + inward * spec.leanDeg) * DEG, unit * spec.scale)
    val heading = f.angle
    val size = f.scale
    stems.moveTo(root)
    stems.curveTo(f.at(38f, inward * -4f), f.at(72f, inward * 2f), f.at(104f, inward * -12f))
    // Along the stem, turn from its heading (degrees), length; on the inner then the outer side.
    val leaves =
        arrayOf(
            floatArrayOf(34f, 58f, 50f),
            floatArrayOf(66f, 42f, 58f),
            floatArrayOf(60f, -34f, 46f),
            floatArrayOf(90f, -30f, 42f),
            floatArrayOf(104f, 6f, 62f),
        )
    for ((along, turn, length) in leaves) {
        val joint = f.at(along, inward * (if (along > 100f) -12f else -along * 0.05f))
        val angle = heading + inward * turn * DEG
        val stalk = MotifFrame(joint, angle, size)
        stems.moveTo(joint)
        stems.lineTo(stalk.at(9f, 0f))
        leaf(stalk.at(9f, 0f), angle, length * size, length * 0.24f * size, veinPairs = 7)
    }
    if (!spec.buds) return
    for ((along, turn, reach) in
        arrayOf(floatArrayOf(20f, 74f, 30f), floatArrayOf(48f, 64f, 22f))) {
        val joint = f.at(along, inward * -1f)
        val angle = heading + inward * turn * DEG
        val tip = MotifFrame(joint, angle, size).at(reach, 0f)
        stems.moveTo(joint)
        stems.lineTo(tip)
        bud(tip, angle - inward * 14f * DEG, 21f * size)
    }
}

/** The branches rooted within one screenful, so short surfaces do not draw the ones below them. */
private class BranchBand(val topY: Float, val ink: BotanicalInk)

private fun Density.buildBranches(width: Float): List<BranchBand> = BackdropBranches.map { spec ->
    val y = spec.yDp.dp.toPx()
    val root = Offset(if (spec.fromLeft) -6.dp.toPx() else width + 6.dp.toPx(), y)
    val ink = BotanicalInk()
    ink.addBranch(root, inward = if (spec.fromLeft) 1f else -1f, spec = spec, unit = 1.dp.toPx())
    BranchBand(topY = y - BranchReach.toPx(), ink = ink)
}

/** [color] at [alpha] along the page's edges, fading to a whisper where labels sit. */
private fun marginInk(color: Color, alpha: Float): Brush {
    val edge = color.copy(alpha = alpha)
    val inner = color.copy(alpha = alpha * 0.32f)
    return Brush.horizontalGradient(0.03f to edge, 0.14f to inner, 0.86f to inner, 0.97f to edge)
}

/** Loose rose petals drifting down the page's outer margins, clear of its text, as one path. */
private fun Density.buildDriftingPetals(width: Float): Path {
    val random = Random(BOTANICAL_SEED)
    val spacing = BotanicalFieldHeight.toPx() / PETAL_COUNT
    return Path().apply {
        for (i in 0 until PETAL_COUNT) {
            val margin = random.nextFloat() * 8.dp.toPx()
            val x = if (i % 2 == 0) margin else width - margin
            val y = (i + 0.3f + random.nextFloat() * 0.5f) * spacing
            val length = (13f + random.nextFloat() * 7f).dp.toPx()
            val f = MotifFrame(Offset(x, y), random.nextFloat() * 2f * PI.toFloat(), length)
            moveTo(f.at(-0.5f, 0f))
            curveTo(f.at(-0.3f, -0.34f), f.at(0.3f, -0.4f), f.at(0.5f, -0.1f))
            curveTo(f.at(0.56f, 0.12f), f.at(0.2f, 0.24f), f.at(-0.06f, 0.14f))
            quadTo(f.at(-0.34f, 0.12f), f.at(-0.5f, 0f))
            close()
        }
    }
}

/**
 * [background] warmed with sunlit garden washes and whisper-soft engraved rose branches along the
 * margins. Placed over a fixed height so opening the keyboard does not shift them.
 */
internal fun Modifier.botanicalBackdrop(background: Color, texture: BotanicalTexture): Modifier =
    drawWithCache {
        val w = size.width
        val branches = buildBranches(w)
        val petals = buildDriftingPetals(w)
        val petalColor = texture.blossom.copy(alpha = 0.19f)
        val colors =
            InkColors(
                stem = marginInk(texture.leaf, 0.26f),
                leafFill = marginInk(texture.leaf, 0.07f),
                leafLine = marginInk(texture.leaf, 0.29f),
                budFill = marginInk(texture.blossom, 0.15f),
                budLine = marginInk(texture.blossom, 0.30f),
            )
        val strokes =
            InkStrokes(
                stem = roundStroke(1.3.dp.toPx()),
                outline = roundStroke(0.8.dp.toPx()),
                vein = roundStroke(0.5.dp.toPx()),
            )
        val sunCenter = Offset(w * 0.90f, w * 0.14f)
        val sunRadius = (w * 0.80f).coerceAtLeast(1f)
        val sunBrush =
            Brush.radialGradient(
                listOf(texture.sunlight.copy(alpha = 0.16f), Color.Transparent),
                center = sunCenter,
                radius = sunRadius,
            )
        val mistCenter = Offset(w * 0.08f, w * 1.05f)
        val mistRadius = (w * 0.85f).coerceAtLeast(1f)
        val mistBrush =
            Brush.radialGradient(
                listOf(texture.sageMist.copy(alpha = 0.09f), Color.Transparent),
                center = mistCenter,
                radius = mistRadius,
            )
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(sunBrush, sunRadius, sunCenter)
                drawCircle(mistBrush, mistRadius, mistCenter)
                for (i in branches.indices) {
                    if (branches[i].topY < size.height) drawInk(branches[i].ink, colors, strokes)
                }
                drawPath(petals, petalColor)
            }
        }
    }

/** A sprig of two gilded leaves on a short curling stem, drawn in units of [unit]. */
private fun BotanicalInk.addVineSprig(joint: Offset, angle: Float, unit: Float) {
    val f = MotifFrame(joint, angle, unit)
    stems.moveTo(joint)
    stems.quadTo(f.at(4f, 1.6f), f.at(6.5f, 0f))
    leaf(f.at(6.5f, 0f), angle - 0.12f, 7.5f * unit, 2.1f * unit, veinPairs = 0)
    leaf(f.at(3.6f, 0.9f), angle + 1.0f, 6.2f * unit, 1.9f * unit, veinPairs = 0)
}

/**
 * The title bar's vine: two overlapping sinuous stems trailing along the bar's bottom edge, with
 * leaf sprigs above and below it and a rosebud on every swag.
 */
private fun Density.buildBottomVine(width: Float, edgeY: Float): BotanicalInk {
    val unit = 1.dp.toPx()
    val swags = (width / (VINE_SWAG_DP * unit)).toInt().coerceAtLeast(3)
    val step = width / swags
    val ink = BotanicalInk()
    for (i in 0 until swags) {
        val f = MotifFrame(Offset(i * step, edgeY + 0.5f * unit), 0f, unit)
        val s = step / unit
        val dir = if (i % 2 == 0) -1f else 1f
        ink.stems.moveTo(f.origin)
        ink.stems.curveTo(f.at(s * 0.3f, dir * 6f), f.at(s * 0.7f, dir * -6f), f.at(s, 0f))
        // A tendril that leaves the main stem and curls back over it.
        ink.stems.moveTo(f.at(s * 0.44f, dir * 0.9f))
        ink.stems.curveTo(
            f.at(s * 0.56f, dir * 4f),
            f.at(s * 0.7f, dir * 2.6f),
            f.at(s * 0.76f, dir * 0.5f),
        )
        val sprig = 0.74f * unit
        ink.addVineSprig(f.at(s * 0.16f, dir * 1.5f), -12f * DEG, sprig)
        ink.addVineSprig(
            f.at(s * 0.70f, dir * -1.4f),
            if (dir < 0f) 4f * DEG else -12f * DEG,
            sprig,
        )
        ink.addVineSprig(f.at(s * 0.9f, dir * -0.7f), if (dir < 0f) -14f * DEG else 4f * DEG, sprig)
        val budAngle = (if (dir < 0f) -14f else 26f) * DEG
        ink.bud(f.at(s * 0.44f, dir * 0.9f), budAngle, 6.6f * unit)
    }
    return ink
}

/** A gilded rose vine curling along the top edge and down the side of a card's corner. */
private fun Density.buildCornerFlourish(corner: Offset, inward: Float): BotanicalInk {
    val unit = 0.8.dp.toPx()
    val ink = BotanicalInk()
    fun at(x: Float, y: Float) = Offset(corner.x + inward * x * unit, corner.y + y * unit)
    fun heading(deg: Float) = (if (inward > 0f) deg else 180f - deg) * DEG
    ink.stems.moveTo(at(66f, 3f))
    ink.stems.curveTo(at(48f, 11f), at(34f, 0f), at(18f, 5f))
    ink.stems.curveTo(at(5f, 8f), at(1f, 16f), at(2f, 30f))
    ink.stems.quadTo(at(2.4f, 40f), at(6f, 45f))
    ink.addVineSprig(at(52f, 6f), heading(18f), unit)
    ink.addVineSprig(at(35f, 4f), heading(-28f), unit)
    ink.addVineSprig(at(2.2f, 34f), heading(76f), unit)
    ink.bud(at(27f, 3.6f), heading(62f), 8f * unit)
    ink.bud(at(6f, 11.4f), heading(112f), 7f * unit)
    return ink
}

private fun Density.vineStrokes(): InkStrokes =
    InkStrokes(
        stem = roundStroke(1.1.dp.toPx()),
        outline = roundStroke(0.75.dp.toPx()),
        vein = roundStroke(0.55.dp.toPx()),
    )

/**
 * Draws either a gilded trailing rose vine over the bottom edge of a title bar, or a soft sage
 * header wash with corner vine flourishes when [BotanicalTrim.subtle] is true.
 */
internal fun Modifier.botanicalBar(trim: BotanicalTrim): Modifier =
    if (trim.subtle) botanicalHeader(trim) else botanicalVineBar(trim)

private fun Modifier.botanicalVineBar(trim: BotanicalTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val edgeHeight = 1.dp.toPx()
    val edgeY = h - edgeHeight / 2f
    val overhang = VineOverhang.toPx()
    val vine = buildBottomVine(w, edgeY)
    val strokes = vineStrokes()
    // The gold deepens where the vine hangs over the pale page, so it stays visible on both.
    val gold = trim.accentEdge
    val colors =
        InkColors(
            stem = SolidColor(gold),
            leafFill = SolidColor(lerp(gold, trim.vine, 0.75f)),
            leafLine = SolidColor(gold),
            budFill = SolidColor(trim.blossom),
            budLine = SolidColor(lerp(trim.blossom, GardenTeaRosewood, 0.75f)),
        )
    onDrawBehind {
        drawLine(gold, Offset(0f, edgeY), Offset(w, edgeY), strokeWidth = edgeHeight)
        clipRect(bottom = h + overhang) { drawInk(vine, colors, strokes) }
    }
}

private fun Modifier.botanicalHeader(trim: BotanicalTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val inset = 6.dp.toPx()
    val left = buildCornerFlourish(Offset(inset, inset), 1f)
    val right = buildCornerFlourish(Offset(w - inset, inset), -1f)
    val strokes = vineStrokes()
    val gold = trim.vine
    val colors =
        InkColors(
            stem = SolidColor(gold),
            leafFill = SolidColor(trim.blossomLight.copy(alpha = 0.55f)),
            leafLine = SolidColor(gold),
            budFill = SolidColor(lerp(trim.blossomLight, trim.blossom, 0.45f)),
            budLine = SolidColor(gold),
        )
    val bandEnd = h * 0.36f
    val fadeEnd = (h * 0.42f).coerceAtLeast(bandEnd + 1f)
    val washColor = trim.headerWash?.let { lerp(it, trim.leaf, 0.30f).copy(alpha = 0.96f) }
    val washFadeBrush = washColor?.let {
        Brush.verticalGradient(listOf(it, Color.Transparent), startY = bandEnd, endY = fadeEnd)
    }
    onDrawBehind {
        clipRect {
            if (washColor != null && washFadeBrush != null) {
                drawRect(washColor, Offset.Zero, Size(w, bandEnd))
                drawRect(washFadeBrush, Offset(0f, bandEnd), Size(w, fadeEnd - bandEnd))
            }
            drawInk(left, colors, strokes)
            drawInk(right, colors, strokes)
        }
    }
}

/**
 * Bone-china card trim: a glazed sage band (darker at its rim, lighter towards the card) edged on
 * the inside with a burnished antique-gold line.
 */
internal fun Modifier.porcelainFrame(
    cornerRadius: Dp,
    outerColor: Color = GardenTeaFrameSage,
    innerColor: Color = GardenTeaGilt,
): Modifier = drawWithCache {
    val bandPx = 2.dp.toPx()
    val rimPx = 0.6.dp.toPx()
    val goldPx = 0.9.dp.toPx()
    val radiusPx = cornerRadius.toPx()
    val glaze = lerp(outerColor, GardenTeaFrameSageLight, 0.6f)
    val gold =
        Brush.linearGradient(
            0f to innerColor,
            0.22f to GardenTeaGiltLight,
            0.42f to innerColor,
            0.62f to GardenTeaGiltEdge,
            0.82f to GardenTeaGiltLight,
            1f to innerColor,
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
    val bandStroke = Stroke(bandPx)
    val rimStroke = Stroke(rimPx)
    val goldStroke = Stroke(goldPx)
    fun inset(px: Float) = Offset(px, px)
    fun insetSize(px: Float) =
        Size((size.width - px * 2f).coerceAtLeast(0f), (size.height - px * 2f).coerceAtLeast(0f))
    fun insetRadius(px: Float) = CornerRadius((radiusPx - px).coerceAtLeast(rimPx))
    val band = bandPx / 2f
    val rim = rimPx / 2f
    val hairline = bandPx + goldPx / 2f
    onDrawWithContent {
        drawContent()
        drawRoundRect(glaze, inset(band), insetSize(band), insetRadius(band), style = bandStroke)
        drawRoundRect(outerColor, inset(rim), insetSize(rim), insetRadius(rim), style = rimStroke)
        drawRoundRect(
            gold,
            inset(hairline),
            insetSize(hairline),
            insetRadius(hairline),
            style = goldStroke,
        )
    }
}
