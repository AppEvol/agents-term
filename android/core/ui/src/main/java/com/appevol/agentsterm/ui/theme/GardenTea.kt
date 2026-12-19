package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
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
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Garden Tea theme's botanical artistry: sunlit linen pages with faint rose-and-leaf
 * watermarks, gilded trailing vines on title bars, bone-china double-line card frames, and an
 * illustrated English garden afternoon tea scene on the Connect hero. Everything is drawn
 * procedurally from fixed seeds so it scales cleanly at every density and stays deterministic in
 * golden tests. All static paths, brushes, strokes, and geometry are built inside drawWithCache
 * so steady-state redraws and the 30fps steam animation perform zero per-frame allocations.
 */

private const val BOTANICAL_SEED = 1840
private val BotanicalFieldHeight = 1000.dp
private const val VINE_SWAG_DP = 92f
private const val STEAM_FPS = 30f
private const val HERO_ARCH_CX_FRAC = 0.83f
private const val HERO_ARCH_RX_FRAC = 0.118f
private const val HERO_TEAPOT_CX_FRAC = 0.83f
private const val HERO_CUP_CX_FRAC = 0.735f
private const val HERO_SCONE_CX_FRAC = 0.92f
private const val HERO_TABLE_START_FRAC = 0.62f

private class WatermarkSprig(
    val root: Offset,
    val angleDeg: Float,
    val scale: Float,
    val hasBlossom: Boolean,
    val alpha: Float,
)

private class CachedLeaf(
    val path: Path,
    val fill: Color,
    val veinStart: Offset = Offset.Zero,
    val veinEnd: Offset = Offset.Zero,
    val veinColor: Color? = null,
    val veinStrokeWidth: Float = 0f,
    val outlineColor: Color? = null,
    val outlineStroke: Stroke? = null,
)

private class RosePetalRing(
    val radius: Float,
    val centers: Array<Offset>,
    val color: Color,
    val outlineColor: Color? = null,
    val outlineStroke: Stroke? = null,
)

private class RoseArc(
    val color: Color,
    val topLeft: Offset,
    val size: Size,
    val stroke: Stroke,
)

private class CachedRose(
    val center: Offset,
    val radius: Float,
    val outer: RosePetalRing,
    val inner: RosePetalRing,
    val heartColor: Color,
    val highlightColor: Color?,
    val arc: RoseArc?,
)

private class CachedSprig(
    val root: Offset,
    val angleDeg: Float,
    val stem: Path,
    val stemColor: Color,
    val stemStroke: Stroke,
    val leaves: Array<CachedLeaf>,
    val blossom: CachedRose?,
)

private class CachedPetal(
    val center: Offset,
    val length: Float,
    val angleDeg: Float,
    val path: Path,
    val color: Color,
)

private class CachedCornerFlourish(
    val stem: Path,
    val leaves: Array<CachedLeaf>,
    val rose: CachedRose,
)

private class CachedVineTrim(
    val vinePath: Path,
    val leaves: Array<CachedLeaf>,
    val roses: Array<CachedRose>,
    val edgeY: Float,
    val edgeHeight: Float,
)

private class ArchBloom(
    val xFrac: Float,
    val yFrac: Float,
    val radiusFrac: Float,
    val isCream: Boolean,
)

private class CachedScone(
    val bodyPos: Offset,
    val bodySize: Size,
    val creamPos: Offset,
    val creamSize: Size,
    val jamCenter: Offset,
    val jamRadius: Float,
)

private class CachedSconeTier(
    val platePos: Offset,
    val plateSize: Size,
    val scones: Array<CachedScone>,
)

private class HeroBackdropLayers(
    val w: Float,
    val h: Float,
    val skyBrush: Brush,
    val scrimSolidW: Float,
    val scrimColor: Color,
    val scrimFadeBrush: Brush,
)

private class HeroArchScene(
    val sunCenter: Offset,
    val sunRadius: Float,
    val sunBrush: Brush,
    val beamPaths: Array<Path>,
    val archPath: Path,
    val archStroke: Stroke,
    val leaves: Array<CachedLeaf>,
    val roses: Array<CachedRose>,
)

private class HeroTable(
    val brush: Brush,
    val topLeft: Offset,
    val size: Size,
    val edgeY: Float,
    val edgeStartX: Float,
    val strokePx: Float,
)

private class HeroCupGeometry(
    val saucerPos: Offset,
    val saucerSize: Size,
    val saucerOutline: Stroke,
    val handleTopLeft: Offset,
    val handleSize: Size,
    val handleStroke: Stroke,
    val cupPath: Path,
    val cupOutline: Stroke,
)

private class HeroCupDetails(
    val teaPos: Offset,
    val teaSize: Size,
    val highlightPos: Offset,
    val highlightSize: Size,
    val rose: CachedRose,
)

private class HeroSteamState(
    val baseX0: Float,
    val baseX1: Float,
    val startY: Float,
    val rise: Float,
    val swayPx: Float,
    val stroke: Stroke,
    val path0: Path,
    val path1: Path,
)

private class HeroTeacup(
    val geometry: HeroCupGeometry,
    val details: HeroCupDetails,
    val steam: HeroSteamState,
)

private class HeroSconeStand(
    val x: Float,
    val baseY: Float,
    val topY: Float,
    val poleStroke: Float,
    val finialCenter: Offset,
    val finialRadius: Float,
    val finialStroke: Stroke,
    val tiers: Array<CachedSconeTier>,
    val sconeStroke: Stroke,
)

private class HeroTeapotPour(
    val streamPath: Path,
    val outerStroke: Stroke,
    val innerStroke: Stroke,
    val pivot: Offset,
    val tiltDeg: Float,
)

private class HeroTeapotBody(
    val handlePath: Path,
    val handleStroke: Stroke,
    val spoutPath: Path,
    val outline: Stroke,
    val bodyPos: Offset,
    val bodySize: Size,
    val highlightPos: Offset,
    val highlightSize: Size,
)

private class HeroTeapotTrim(
    val rose: CachedRose,
    val leaf: CachedLeaf,
    val lidPos: Offset,
    val lidSize: Size,
    val rimStart: Offset,
    val rimEnd: Offset,
    val rimStroke: Float,
    val finialCenter: Offset,
    val finialRadius: Float,
)

private class HeroTeapot(
    val pour: HeroTeapotPour,
    val body: HeroTeapotBody,
    val trim: HeroTeapotTrim,
)

private class CachedGardenHero(
    val layers: HeroBackdropLayers,
    val arch: HeroArchScene,
    val table: HeroTable,
    val teacup: HeroTeacup,
    val sconeStand: HeroSconeStand,
    val teapot: HeroTeapot,
)

private fun buildBotanicalLeaf(
    base: Offset,
    tip: Offset,
    halfWidth: Float,
    fill: Color,
    veinColor: Color? = null,
    strokeWidth: Float = 0f,
    outlineColor: Color? = null,
): CachedLeaf {
    val dx = tip.x - base.x
    val dy = tip.y - base.y
    val len = hypot(dx, dy).coerceAtLeast(1f)
    val nx = -dy / len
    val ny = dx / len
    val midX = (base.x + tip.x) * 0.5f
    val midY = (base.y + tip.y) * 0.5f
    val path =
        Path().apply {
            moveTo(base.x, base.y)
            quadraticTo(midX + nx * halfWidth, midY + ny * halfWidth, tip.x, tip.y)
            quadraticTo(midX - nx * halfWidth, midY - ny * halfWidth, base.x, base.y)
            close()
        }
    val veinW = (strokeWidth.takeIf { it > 0f } ?: (halfWidth * 0.16f)).coerceAtLeast(0.6f)
    return CachedLeaf(
        path = path,
        fill = fill,
        veinStart = base,
        veinEnd = Offset(base.x + dx * 0.78f, base.y + dy * 0.78f),
        veinColor = veinColor,
        veinStrokeWidth = if (veinColor != null) veinW else 0f,
        outlineColor = outlineColor,
        outlineStroke =
            if (outlineColor != null && strokeWidth > 0f) {
                Stroke(strokeWidth, cap = StrokeCap.Round)
            } else {
                null
            },
    )
}

private fun DrawScope.drawCachedLeaf(leaf: CachedLeaf) {
    drawPath(leaf.path, leaf.fill)
    val outlineColor = leaf.outlineColor
    val outlineStroke = leaf.outlineStroke
    if (outlineColor != null && outlineStroke != null) {
        drawPath(leaf.path, outlineColor, style = outlineStroke)
    }
    val veinColor = leaf.veinColor
    if (veinColor != null) {
        drawLine(
            color = veinColor,
            start = leaf.veinStart,
            end = leaf.veinEnd,
            strokeWidth = leaf.veinStrokeWidth,
            cap = StrokeCap.Round,
        )
    }
}

private fun buildCachedRose(
    center: Offset,
    radius: Float,
    outerColor: Color,
    midColor: Color,
    heartColor: Color,
    outlineColor: Color? = null,
    highlightColor: Color? = null,
): CachedRose {
    val outerDist = radius * 0.44f
    val outerCenters =
        Array(5) { i ->
            val angle = (i * 72.0 - 18.0) * PI / 180.0
            Offset(
                center.x + cos(angle).toFloat() * outerDist,
                center.y + sin(angle).toFloat() * outerDist,
            )
        }
    val innerDist = radius * 0.24f
    val innerCenters =
        Array(4) { i ->
            val angle = (i * 90.0 + 22.0) * PI / 180.0
            Offset(
                center.x + cos(angle).toFloat() * innerDist,
                center.y + sin(angle).toFloat() * innerDist,
            )
        }
    val outerStroke =
        if (outlineColor != null) Stroke((radius * 0.08f).coerceAtLeast(0.7f)) else null
    val arc =
        if (outlineColor != null) {
            RoseArc(
                color = outlineColor,
                topLeft = Offset(center.x - radius * 0.22f, center.y - radius * 0.22f),
                size = Size(radius * 0.44f, radius * 0.44f),
                stroke = Stroke((radius * 0.09f).coerceAtLeast(0.65f), cap = StrokeCap.Round),
            )
        } else {
            null
        }
    return CachedRose(
        center = center,
        radius = radius,
        outer = RosePetalRing(radius * 0.54f, outerCenters, outerColor, outlineColor, outerStroke),
        inner = RosePetalRing(radius * 0.40f, innerCenters, midColor),
        heartColor = heartColor,
        highlightColor = highlightColor,
        arc = arc,
    )
}

private fun DrawScope.drawPetalRing(ring: RosePetalRing) {
    val outline = ring.outlineColor
    val stroke = ring.outlineStroke
    for (i in ring.centers.indices) {
        val pos = ring.centers[i]
        drawCircle(ring.color, ring.radius, pos)
        if (outline != null && stroke != null) {
            drawCircle(outline, ring.radius, pos, style = stroke)
        }
    }
}

private fun DrawScope.drawCachedRose(rose: CachedRose) {
    drawPetalRing(rose.outer)
    drawPetalRing(rose.inner)
    drawCircle(rose.heartColor, rose.radius * 0.26f, rose.center)
    val highlight = rose.highlightColor
    if (highlight != null) {
        drawCircle(
            highlight,
            rose.radius * 0.12f,
            Offset(rose.center.x - rose.radius * 0.08f, rose.center.y - rose.radius * 0.08f),
        )
    }
    val arc = rose.arc
    if (arc != null) {
        drawArc(
            color = arc.color,
            startAngle = 30f,
            sweepAngle = 220f,
            useCenter = false,
            topLeft = arc.topLeft,
            size = arc.size,
            style = arc.stroke,
        )
    }
}

private fun buildDriftingPetal(
    center: Offset,
    length: Float,
    angleDeg: Float,
    color: Color,
): CachedPetal {
    val halfLen = length * 0.5f
    val halfW = length * 0.34f
    val path =
        Path().apply {
            moveTo(center.x - halfLen, center.y)
            quadraticTo(
                center.x,
                center.y - halfW,
                center.x + halfLen,
                center.y - halfW * 0.18f,
            )
            quadraticTo(
                center.x + halfLen * 1.08f,
                center.y + halfW * 0.22f,
                center.x,
                center.y + halfW,
            )
            quadraticTo(
                center.x - halfLen * 0.6f,
                center.y + halfW * 0.4f,
                center.x - halfLen,
                center.y,
            )
            close()
        }
    return CachedPetal(center, length, angleDeg, path, color)
}

private fun buildSprigLeaves(
    root: Offset,
    len: Float,
    fillTint: Color,
    lineTint: Color,
    strokePx: Float,
): Array<CachedLeaf> {
    val fracs = floatArrayOf(0.28f, 0.54f, 0.76f)
    val sides = floatArrayOf(-1f, 1f, -1f)
    val sizes = floatArrayOf(0.26f, 0.28f, 0.22f)
    return Array(3) { i ->
        val t = fracs[i]
        val sizeFrac = sizes[i]
        val base = Offset(root.x + len * 0.18f * t, root.y - len * t)
        val tip =
            Offset(base.x + sides[i] * len * sizeFrac * 0.95f, base.y - len * sizeFrac * 0.58f)
        buildBotanicalLeaf(
            base,
            tip,
            len * sizeFrac * 0.34f,
            fillTint,
            lineTint,
            strokePx,
            lineTint,
        )
    }
}

private fun Density.buildCachedSprig(
    sprig: WatermarkSprig,
    leafColor: Color,
    blossomColor: Color,
    strokePx: Float,
): CachedSprig {
    val len = 74.dp.toPx() * sprig.scale
    val stem =
        Path().apply {
            moveTo(sprig.root.x, sprig.root.y)
            quadraticTo(
                sprig.root.x + len * 0.28f,
                sprig.root.y - len * 0.52f,
                sprig.root.x + len * 0.14f,
                sprig.root.y - len,
            )
        }
    val lineTint = leafColor.copy(alpha = sprig.alpha)
    val fillTint = leafColor.copy(alpha = sprig.alpha * 0.34f)
    val leaves = buildSprigLeaves(sprig.root, len, fillTint, lineTint, strokePx)
    val blossom =
        if (sprig.hasBlossom) {
            buildCachedRose(
                center = Offset(sprig.root.x + len * 0.14f, sprig.root.y - len),
                radius = len * 0.19f,
                outerColor = blossomColor.copy(alpha = sprig.alpha * 0.55f),
                midColor = blossomColor.copy(alpha = sprig.alpha * 0.72f),
                heartColor = blossomColor.copy(alpha = sprig.alpha * 0.90f),
                outlineColor = blossomColor.copy(alpha = sprig.alpha * 0.85f),
            )
        } else {
            null
        }
    return CachedSprig(
        root = sprig.root,
        angleDeg = sprig.angleDeg,
        stem = stem,
        stemColor = lineTint,
        stemStroke = Stroke(strokePx, cap = StrokeCap.Round),
        leaves = leaves,
        blossom = blossom,
    )
}

private fun DrawScope.drawCachedSprig(sprig: CachedSprig) {
    rotate(degrees = sprig.angleDeg, pivot = sprig.root) {
        drawPath(sprig.stem, sprig.stemColor, style = sprig.stemStroke)
        for (i in sprig.leaves.indices) drawCachedLeaf(sprig.leaves[i])
        val blossom = sprig.blossom
        if (blossom != null) drawCachedRose(blossom)
    }
}

private fun Density.buildBackdropSprigs(w: Float): List<WatermarkSprig> =
    listOf(
        WatermarkSprig(Offset(w * 0.97f, 165.dp.toPx()), -38f, 1.05f, hasBlossom = true, 0.16f),
        WatermarkSprig(Offset(w * 0.02f, 355.dp.toPx()), 34f, 0.95f, hasBlossom = false, 0.14f),
        WatermarkSprig(Offset(w * 0.98f, 540.dp.toPx()), -30f, 1.00f, hasBlossom = true, 0.16f),
        WatermarkSprig(Offset(w * 0.02f, 830.dp.toPx()), 38f, 0.92f, hasBlossom = true, 0.15f),
        WatermarkSprig(Offset(w * 0.96f, 940.dp.toPx()), -42f, 0.96f, hasBlossom = false, 0.14f),
    )

private fun Density.buildBackdropPetals(
    w: Float,
    fieldH: Float,
    blossom: Color,
): Array<CachedPetal> {
    val random = Random(BOTANICAL_SEED)
    return Array(12) { idx ->
        val x =
            if (idx % 2 == 0) w * (0.04f + random.nextFloat() * 0.24f)
            else w * (0.72f + random.nextFloat() * 0.24f)
        val y = (idx + 0.3f + random.nextFloat() * 0.5f) * (fieldH / 12f)
        val length = (9f + random.nextFloat() * 7f).dp.toPx()
        val angleDeg = random.nextFloat() * 360f
        val alpha = 0.15f + random.nextFloat() * 0.09f
        buildDriftingPetal(Offset(x, y), length, angleDeg, blossom.copy(alpha = alpha))
    }
}

/**
 * [background] warmed with sunlit garden washes and whisper-soft botanical leaf/rose watermarks
 * along the margins. Placed over a fixed height so opening the keyboard does not shift them.
 */
internal fun Modifier.botanicalBackdrop(background: Color, texture: BotanicalTexture): Modifier =
    drawWithCache {
        val w = size.width
        val strokePx = 0.95.dp.toPx()
        val sprigCutoff = 120.dp.toPx()
        val sprigSpecs = buildBackdropSprigs(w)
        val sprigs =
            Array(sprigSpecs.size) { i ->
                buildCachedSprig(sprigSpecs[i], texture.leaf, texture.blossom, strokePx)
            }
        val petals = buildBackdropPetals(w, BotanicalFieldHeight.toPx(), texture.blossom)
        val sunCenter = Offset(w * 0.90f, w * 0.14f)
        val sunRadius = (w * 0.80f).coerceAtLeast(1f)
        val sunBrush =
            Brush.radialGradient(
                listOf(texture.sunlight.copy(alpha = 0.20f), Color.Transparent),
                center = sunCenter,
                radius = sunRadius,
            )
        val mistCenter = Offset(w * 0.08f, w * 1.05f)
        val mistRadius = (w * 0.85f).coerceAtLeast(1f)
        val mistBrush =
            Brush.radialGradient(
                listOf(texture.sageMist.copy(alpha = 0.11f), Color.Transparent),
                center = mistCenter,
                radius = mistRadius,
            )
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(sunBrush, sunRadius, sunCenter)
                drawCircle(mistBrush, mistRadius, mistCenter)
                for (i in sprigs.indices) {
                    val sprig = sprigs[i]
                    if (sprig.root.y - sprigCutoff > size.height) continue
                    drawCachedSprig(sprig)
                }
                for (i in petals.indices) {
                    val petal = petals[i]
                    if (petal.center.y - petal.length > size.height) continue
                    rotate(degrees = petal.angleDeg, pivot = petal.center) {
                        drawPath(petal.path, petal.color)
                    }
                }
            }
        }
    }

private fun angledLeaf(
    base: Offset,
    angleDeg: Float,
    length: Float,
    halfW: Float,
    fill: Color,
): CachedLeaf {
    val rad = angleDeg * PI / 180.0
    val tip = Offset(base.x + cos(rad).toFloat() * length, base.y + sin(rad).toFloat() * length)
    return buildBotanicalLeaf(base, tip, halfW, fill)
}

private fun Density.buildBottomVineTrim(
    width: Float,
    height: Float,
    trim: BotanicalTrim,
): CachedVineTrim {
    val baseY = height - 5.2.dp.toPx()
    val ampY = 2.8.dp.toPx()
    val leafLen = 6.2.dp.toPx()
    val leafW = 2.2.dp.toPx()
    val budR = 3.4.dp.toPx()
    val edgeHeight = 1.dp.toPx()
    val swags = (width / VINE_SWAG_DP.dp.toPx()).toInt().coerceAtLeast(4)
    val step = width / swags
    val vinePath = Path().apply { moveTo(0f, baseY) }
    val leafFill = trim.leaf.copy(alpha = 0.90f)
    val budOutline = trim.vine.copy(alpha = 0.42f)
    val leaves = ArrayList<CachedLeaf>(swags * 2)
    val roses =
        Array(swags) { i ->
            val x0 = i * step
            val dir = if (i % 2 == 0) -1f else 1f
            vinePath.quadraticTo(x0 + step * 0.5f, baseY + dir * ampY, x0 + step, baseY)
            leaves +=
                angledLeaf(
                    Offset(x0 + step * 0.24f, baseY + dir * ampY * 0.34f),
                    -34f * dir,
                    leafLen,
                    leafW,
                    leafFill,
                )
            leaves +=
                angledLeaf(
                    Offset(x0 + step * 0.76f, baseY + dir * ampY * 0.32f),
                    34f * dir,
                    leafLen,
                    leafW,
                    leafFill,
                )
            val useLight = i % 2 == 1
            buildCachedRose(
                center = Offset(x0 + step * 0.50f, baseY + dir * ampY * 0.50f),
                radius = budR,
                outerColor = if (useLight) trim.blossomLight else trim.blossom,
                midColor = if (useLight) trim.blossom.copy(alpha = 0.58f) else trim.blossomLight,
                heartColor = trim.vine,
                outlineColor = budOutline,
            )
        }
    return CachedVineTrim(
        vinePath,
        leaves.toTypedArray(),
        roses,
        height - edgeHeight / 2f,
        edgeHeight,
    )
}

private fun Density.buildCornerFlourish(
    cornerX: Float,
    topY: Float,
    direction: Float,
    trim: BotanicalTrim,
): CachedCornerFlourish {
    val span = 50.dp.toPx()
    val drop = 12.dp.toPx()
    val stem =
        Path().apply {
            moveTo(cornerX, topY + drop * 0.25f)
            quadraticTo(
                cornerX + direction * span * 0.45f,
                topY + drop,
                cornerX + direction * span,
                topY + drop * 0.45f,
            )
        }
    val leafLen = 6.6.dp.toPx()
    val leafW = 2.3.dp.toPx()
    val leafFill = trim.leaf.copy(alpha = 0.80f)
    val fracs = floatArrayOf(0.28f, 0.58f, 0.84f)
    val sides = floatArrayOf(1f, -1f, 1f)
    val leaves =
        Array(3) { i ->
            val frac = fracs[i]
            val bx = cornerX + direction * span * frac
            val by = topY + drop * (0.45f + 0.3f * (1f - abs(frac - 0.5f) * 2f))
            val tip = Offset(bx + direction * leafLen * 0.75f, by + sides[i] * leafLen * 0.65f)
            buildBotanicalLeaf(Offset(bx, by), tip, leafW, leafFill)
        }
    val rose =
        buildCachedRose(
            center = Offset(cornerX + direction * span * 0.46f, topY + drop * 0.72f),
            radius = 3.8.dp.toPx(),
            outerColor = trim.blossomLight,
            midColor = trim.blossom.copy(alpha = 0.78f),
            heartColor = trim.vine,
        )
    return CachedCornerFlourish(stem = stem, leaves = leaves, rose = rose)
}

private fun DrawScope.drawCornerFlourish(
    flourish: CachedCornerFlourish,
    color: Color,
    stroke: Stroke,
) {
    drawPath(flourish.stem, color, style = stroke)
    for (i in flourish.leaves.indices) drawCachedLeaf(flourish.leaves[i])
    drawCachedRose(flourish.rose)
}

/**
 * Draws either a gilded trailing botanical vine with tiny rosebuds along the bottom edge of a title
 * bar, or a distinct soft sage header wash with corner vine flourishes when [BotanicalTrim.subtle]
 * is true.
 */
internal fun Modifier.botanicalBar(trim: BotanicalTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val vineStroke = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round)
    val vineColor = trim.vine.copy(alpha = 0.86f)
    val flourishColor = trim.vine.copy(alpha = 0.78f)
    val vineTrim = if (trim.subtle) null else buildBottomVineTrim(w, h, trim)
    val leftFlourish =
        if (trim.subtle) buildCornerFlourish(8.dp.toPx(), 4.dp.toPx(), 1f, trim) else null
    val rightFlourish =
        if (trim.subtle) buildCornerFlourish(w - 8.dp.toPx(), 4.dp.toPx(), -1f, trim) else null
    val bandEnd = h * 0.36f
    val fadeEnd = (h * 0.42f).coerceAtLeast(bandEnd + 1f)
    val washColor = trim.headerWash?.let { lerp(it, trim.leaf, 0.18f).copy(alpha = 0.96f) }
    val washFadeBrush = washColor?.let {
        Brush.verticalGradient(listOf(it, Color.Transparent), startY = bandEnd, endY = fadeEnd)
    }
    onDrawBehind {
        clipRect {
            if (washColor != null && washFadeBrush != null) {
                drawRect(washColor, Offset.Zero, Size(w, bandEnd))
                drawRect(washFadeBrush, Offset(0f, bandEnd), Size(w, fadeEnd - bandEnd))
            }
            if (leftFlourish != null && rightFlourish != null) {
                drawCornerFlourish(leftFlourish, flourishColor, vineStroke)
                drawCornerFlourish(rightFlourish, flourishColor, vineStroke)
            } else if (vineTrim != null) {
                drawPath(vineTrim.vinePath, vineColor, style = vineStroke)
                for (i in vineTrim.leaves.indices) drawCachedLeaf(vineTrim.leaves[i])
                for (i in vineTrim.roses.indices) drawCachedRose(vineTrim.roses[i])
                drawLine(
                    trim.accentEdge,
                    Offset(0f, vineTrim.edgeY),
                    Offset(w, vineTrim.edgeY),
                    strokeWidth = vineTrim.edgeHeight,
                )
            }
        }
    }
}

/**
 * Bone-china double-line card trim: a botanical sage outer frame paired with a delicate inset
 * antique-gold hairline.
 */
internal fun Modifier.porcelainFrame(
    cornerRadius: Dp,
    outerColor: Color = GardenTeaFrameSage,
    innerColor: Color = GardenTeaGilt,
): Modifier = drawWithCache {
    val outerStrokePx = 1.5.dp.toPx()
    val innerStrokePx = 0.85.dp.toPx()
    val gap = 2.6.dp.toPx()
    val outerStroke = Stroke(outerStrokePx)
    val innerStroke = Stroke(innerStrokePx)
    val outerTopLeft = Offset(outerStrokePx / 2f, outerStrokePx / 2f)
    val outerSize = Size(size.width - outerStrokePx, size.height - outerStrokePx)
    val outerRadius = CornerRadius(cornerRadius.toPx())
    val innerInset = outerStrokePx + gap
    val innerTopLeft = Offset(innerInset, innerInset)
    val innerSize =
        Size(
            (size.width - innerInset * 2f).coerceAtLeast(0f),
            (size.height - innerInset * 2f).coerceAtLeast(0f),
        )
    val innerRadius = CornerRadius((cornerRadius.toPx() - innerInset).coerceAtLeast(2.dp.toPx()))
    val innerTint = innerColor.copy(alpha = 0.78f)
    onDrawWithContent {
        drawContent()
        drawRoundRect(outerColor, outerTopLeft, outerSize, outerRadius, style = outerStroke)
        drawRoundRect(innerTint, innerTopLeft, innerSize, innerRadius, style = innerStroke)
    }
}

private val HeroArchBlooms =
    listOf(
        ArchBloom(0.71f, 0.54f, 0.054f, isCream = false),
        ArchBloom(0.705f, 0.35f, 0.062f, isCream = true),
        ArchBloom(0.74f, 0.20f, 0.058f, isCream = false),
        ArchBloom(0.815f, 0.135f, 0.066f, isCream = true),
        ArchBloom(0.895f, 0.18f, 0.056f, isCream = false),
        ArchBloom(0.945f, 0.30f, 0.060f, isCream = true),
        ArchBloom(0.96f, 0.47f, 0.052f, isCream = false),
        ArchBloom(0.72f, 0.67f, 0.044f, isCream = true),
        ArchBloom(0.775f, 0.23f, 0.044f, isCream = false),
        ArchBloom(0.91f, 0.25f, 0.044f, isCream = true),
        ArchBloom(0.855f, 0.16f, 0.040f, isCream = true),
        ArchBloom(0.695f, 0.46f, 0.038f, isCream = true),
    )

private val ArchLeafAngles = intArrayOf(185, 162, 138, 114, 90, 66, 42, 18, -5)

private fun buildArchLeaves(archCx: Float, archRx: Float, h: Float): Array<CachedLeaf> {
    val leaves = ArrayList<CachedLeaf>(ArchLeafAngles.size * 2)
    for (deg in ArchLeafAngles) {
        val rad = deg * PI / 180.0
        val base =
            Offset(archCx + cos(rad).toFloat() * archRx, h * 0.42f - sin(rad).toFloat() * h * 0.28f)
        for (sideIdx in 0..1) {
            val side = if (sideIdx == 0) -1f else 1f
            val leafAngle = rad + side * 0.55
            val tip =
                Offset(
                    base.x + cos(leafAngle).toFloat() * h * 0.105f,
                    base.y - sin(leafAngle).toFloat() * h * 0.105f,
                )
            leaves +=
                buildBotanicalLeaf(
                    base,
                    tip,
                    h * 0.038f,
                    if (side > 0f) GardenTeaHeroFoliageLight else GardenTeaHeroFoliageDark,
                )
        }
    }
    return leaves.toTypedArray()
}

private fun buildArchBeams(archCx: Float, archRx: Float, w: Float, h: Float): Array<Path> {
    val archTopY = h * 0.16f
    val archBotY = h * 0.85f
    return Array(3) { beam ->
        val offset = beam * w * 0.052f
        Path().apply {
            moveTo(archCx - archRx * 0.4f + offset, archTopY + h * 0.06f)
            lineTo(archCx - archRx * 0.15f + offset, archTopY + h * 0.06f)
            lineTo(archCx + archRx * 0.55f + offset, archBotY)
            lineTo(archCx + archRx * 0.12f + offset, archBotY)
            close()
        }
    }
}

private fun buildArchRoses(w: Float, h: Float): Array<CachedRose> =
    Array(HeroArchBlooms.size) { i ->
        val bloom = HeroArchBlooms[i]
        buildCachedRose(
            center = Offset(w * bloom.xFrac, h * bloom.yFrac),
            radius = h * bloom.radiusFrac,
            outerColor = if (bloom.isCream) GardenTeaHeroRoseCream else GardenTeaHeroRoseSoft,
            midColor =
                if (bloom.isCream) GardenTeaSunlight.copy(alpha = 0.65f) else GardenTeaHeroRoseDeep,
            heartColor = if (bloom.isCream) GardenTeaHeroRoseSoft else GardenTeaHeroRoseCream,
            outlineColor = GardenTeaHeroArchIron.copy(alpha = 0.28f),
            highlightColor = GardenTeaPorcelainLowest.copy(alpha = 0.65f),
        )
    }

private fun Density.buildHeroArchScene(w: Float, h: Float): HeroArchScene {
    val archCx = w * HERO_ARCH_CX_FRAC
    val archRx = w * HERO_ARCH_RX_FRAC
    val archTopY = h * 0.16f
    val archBotY = h * 0.85f
    val sunCenter = Offset(archCx, h * 0.42f)
    val sunRadius = (h * 0.52f).coerceAtLeast(1f)
    val archPath =
        Path().apply {
            moveTo(archCx - archRx, archBotY)
            lineTo(archCx - archRx, h * 0.42f)
            arcTo(
                rect = Rect(archCx - archRx, archTopY, archCx + archRx, archTopY + archRx * 2f),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false,
            )
            lineTo(archCx + archRx, archBotY)
        }
    return HeroArchScene(
        sunCenter = sunCenter,
        sunRadius = sunRadius,
        sunBrush =
            Brush.radialGradient(
                listOf(GardenTeaSunlight.copy(alpha = 0.58f), Color.Transparent),
                center = sunCenter,
                radius = sunRadius,
            ),
        beamPaths = buildArchBeams(archCx, archRx, w, h),
        archPath = archPath,
        archStroke = Stroke(2.2.dp.toPx()),
        leaves = buildArchLeaves(archCx, archRx, h),
        roses = buildArchRoses(w, h),
    )
}

private fun Density.buildHeroTable(w: Float, h: Float): HeroTable {
    val tableTop = h * 0.85f
    val tableStartX = w * HERO_TABLE_START_FRAC
    return HeroTable(
        brush =
            Brush.verticalGradient(
                listOf(GardenTeaPorcelainLowest, GardenTeaLinen),
                startY = tableTop,
                endY = h.coerceAtLeast(tableTop + 1f),
            ),
        topLeft = Offset(tableStartX, tableTop),
        size = Size(w - tableStartX, h - tableTop),
        edgeY = tableTop,
        edgeStartX = tableStartX,
        strokePx = 1.dp.toPx(),
    )
}

private fun Density.buildHeroTeacup(w: Float, h: Float): HeroTeacup {
    val cupX = w * HERO_CUP_CX_FRAC
    val cupY = h * 0.805f
    val cupW = w * 0.068f
    val cupH = h * 0.080f
    val cupPath =
        Path().apply {
            moveTo(cupX - cupW * 0.50f, cupY - cupH * 0.36f)
            lineTo(cupX + cupW * 0.50f, cupY - cupH * 0.36f)
            quadraticTo(cupX + cupW * 0.44f, cupY + cupH * 0.50f, cupX, cupY + cupH * 0.48f)
            quadraticTo(
                cupX - cupW * 0.44f,
                cupY + cupH * 0.50f,
                cupX - cupW * 0.50f,
                cupY - cupH * 0.36f,
            )
            close()
        }
    val geometry =
        HeroCupGeometry(
            saucerPos = Offset(cupX - cupW * 0.72f, cupY + cupH * 0.34f),
            saucerSize = Size(cupW * 1.44f, cupH * 0.34f),
            saucerOutline = Stroke(0.95.dp.toPx()),
            handleTopLeft = Offset(cupX + cupW * 0.32f, cupY - cupH * 0.24f),
            handleSize = Size(cupW * 0.36f, cupH * 0.56f),
            handleStroke = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round),
            cupPath = cupPath,
            cupOutline = Stroke(1.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    val details =
        HeroCupDetails(
            teaPos = Offset(cupX - cupW * 0.46f, cupY - cupH * 0.46f),
            teaSize = Size(cupW * 0.92f, cupH * 0.22f),
            highlightPos = Offset(cupX - cupW * 0.28f, cupY - cupH * 0.14f),
            highlightSize = Size(cupW * 0.16f, cupH * 0.42f),
            rose =
                buildCachedRose(
                    center = Offset(cupX, cupY + cupH * 0.08f),
                    radius = cupH * 0.22f,
                    outerColor = GardenTeaHeroRoseSoft,
                    midColor = GardenTeaHeroRoseDeep,
                    heartColor = GardenTeaHeroRoseCream,
                ),
        )
    val steam =
        HeroSteamState(
            baseX0 = cupX - cupW * 0.14f,
            baseX1 = cupX + cupW * 0.14f,
            startY = cupY - cupH * 0.58f,
            rise = h * 0.13f,
            swayPx = 3.5.dp.toPx(),
            stroke = Stroke(1.3.dp.toPx(), cap = StrokeCap.Round),
            path0 = Path(),
            path1 = Path(),
        )
    return HeroTeacup(geometry, details, steam)
}

private fun Density.buildHeroSconeStand(w: Float, h: Float): HeroSconeStand {
    val standX = w * HERO_SCONE_CX_FRAC
    val tierYs = floatArrayOf(h * 0.85f, h * 0.72f)
    val plateWs = floatArrayOf(w * 0.108f, w * 0.080f)
    val plateH = 5.5.dp.toPx()
    val sconeR = 5.5.dp.toPx()
    val offsetY = 2.dp.toPx()
    val tiers =
        Array(2) { tierIdx ->
            val tierY = tierYs[tierIdx]
            val plateW = plateWs[tierIdx]
            val dxs = floatArrayOf(-plateW * 0.22f, plateW * 0.20f)
            val scones =
                Array(2) { sIdx ->
                    val sx = standX + dxs[sIdx]
                    CachedScone(
                        bodyPos = Offset(sx - sconeR, tierY - sconeR * 1.15f),
                        bodySize = Size(sconeR * 2f, sconeR * 1.15f),
                        creamPos = Offset(sx - sconeR * 0.58f, tierY - sconeR * 1.35f),
                        creamSize = Size(sconeR * 1.16f, sconeR * 0.46f),
                        jamCenter = Offset(sx + sconeR * 0.08f, tierY - sconeR * 1.25f),
                        jamRadius = sconeR * 0.26f,
                    )
                }
            CachedSconeTier(
                Offset(standX - plateW * 0.5f, tierY - offsetY),
                Size(plateW, plateH),
                scones,
            )
        }
    return HeroSconeStand(
        x = standX,
        baseY = h * 0.88f,
        topY = h * 0.61f,
        poleStroke = 1.6.dp.toPx(),
        finialCenter = Offset(standX, h * 0.60f),
        finialRadius = 2.5.dp.toPx(),
        finialStroke = Stroke(1.3.dp.toPx()),
        tiers = tiers,
        sconeStroke = Stroke(0.8.dp.toPx()),
    )
}

private fun Density.buildTeapotPour(
    cx: Float,
    cy: Float,
    rx: Float,
    ry: Float,
    w: Float,
    h: Float,
): HeroTeapotPour {
    val tiltDeg = -26f
    val tiltRad = tiltDeg * PI / 180.0
    val localTipX = -rx * 1.40f
    val localTipY = -ry * 0.44f
    val pourStart =
        Offset(
            cx + (localTipX * cos(tiltRad) - localTipY * sin(tiltRad)).toFloat(),
            cy + (localTipX * sin(tiltRad) + localTipY * cos(tiltRad)).toFloat(),
        )
    val stream =
        Path().apply {
            moveTo(pourStart.x, pourStart.y)
            quadraticTo(pourStart.x - w * 0.020f, cy + ry * 0.85f, w * HERO_CUP_CX_FRAC, h * 0.777f)
        }
    return HeroTeapotPour(
        streamPath = stream,
        outerStroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round),
        innerStroke = Stroke(0.8.dp.toPx(), cap = StrokeCap.Round),
        pivot = Offset(cx, cy),
        tiltDeg = tiltDeg,
    )
}

private fun Density.buildTeapotTrim(cx: Float, cy: Float, rx: Float, ry: Float): HeroTeapotTrim =
    HeroTeapotTrim(
        rose =
            buildCachedRose(
                center = Offset(cx, cy + ry * 0.08f),
                radius = ry * 0.30f,
                outerColor = GardenTeaHeroRoseSoft,
                midColor = GardenTeaHeroRoseDeep,
                heartColor = GardenTeaHeroRoseCream,
            ),
        leaf =
            buildBotanicalLeaf(
                Offset(cx + rx * 0.22f, cy + ry * 0.12f),
                Offset(cx + rx * 0.56f, cy - ry * 0.08f),
                ry * 0.14f,
                GardenTeaHeroFoliageLight,
            ),
        lidPos = Offset(cx - rx * 0.52f, cy - ry * 1.15f),
        lidSize = Size(rx * 1.04f, ry * 0.36f),
        rimStart = Offset(cx - rx * 0.55f, cy - ry * 0.90f),
        rimEnd = Offset(cx + rx * 0.55f, cy - ry * 0.90f),
        rimStroke = 1.4.dp.toPx(),
        finialCenter = Offset(cx, cy - ry * 1.22f),
        finialRadius = ry * 0.13f,
    )

private fun Density.buildHeroTeapot(w: Float, h: Float): HeroTeapot {
    val cx = w * HERO_TEAPOT_CX_FRAC
    val cy = h * 0.56f
    val rx = w * 0.050f
    val ry = h * 0.098f
    val handle =
        Path().apply {
            moveTo(cx + rx * 0.85f, cy - ry * 0.42f)
            cubicTo(
                cx + rx * 1.75f,
                cy - ry * 0.60f,
                cx + rx * 1.72f,
                cy + ry * 0.62f,
                cx + rx * 0.78f,
                cy + ry * 0.46f,
            )
        }
    val spout =
        Path().apply {
            moveTo(cx - rx * 0.78f, cy + ry * 0.25f)
            quadraticTo(cx - rx * 1.35f, cy + ry * 0.05f, cx - rx * 1.48f, cy - ry * 0.42f)
            lineTo(cx - rx * 1.24f, cy - ry * 0.48f)
            quadraticTo(cx - rx * 1.05f, cy - ry * 0.12f, cx - rx * 0.68f, cy - ry * 0.20f)
            close()
        }
    val body =
        HeroTeapotBody(
            handlePath = handle,
            handleStroke = Stroke(2.3.dp.toPx(), cap = StrokeCap.Round),
            spoutPath = spout,
            outline = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            bodyPos = Offset(cx - rx, cy - ry),
            bodySize = Size(rx * 2f, ry * 2f),
            highlightPos = Offset(cx - rx * 0.56f, cy - ry * 0.42f),
            highlightSize = Size(rx * 0.36f, ry * 0.68f),
        )
    return HeroTeapot(buildTeapotPour(cx, cy, rx, ry, w, h), body, buildTeapotTrim(cx, cy, rx, ry))
}

private fun Density.buildCachedGardenHero(
    w: Float,
    h: Float,
    texture: BotanicalTexture,
): CachedGardenHero {
    val leftFadeStart = w * 0.46f
    val leftFadeEnd = (w * 0.67f).coerceAtLeast(leftFadeStart + 1f)
    val scrimColor = GardenTeaPorcelainLowest.copy(alpha = 0.95f)
    val layers =
        HeroBackdropLayers(
            w = w,
            h = h,
            skyBrush =
                Brush.horizontalGradient(
                    listOf(
                        GardenTeaPorcelainLowest,
                        GardenTeaPorcelain,
                        texture.sunlight.copy(alpha = 0.22f),
                    ),
                    startX = 0f,
                    endX = w.coerceAtLeast(1f),
                ),
            scrimSolidW = leftFadeStart,
            scrimColor = scrimColor,
            scrimFadeBrush =
                Brush.horizontalGradient(
                    listOf(scrimColor, Color.Transparent),
                    startX = leftFadeStart,
                    endX = leftFadeEnd,
                ),
        )
    return CachedGardenHero(
        layers = layers,
        arch = buildHeroArchScene(w, h),
        table = buildHeroTable(w, h),
        teacup = buildHeroTeacup(w, h),
        sconeStand = buildHeroSconeStand(w, h),
        teapot = buildHeroTeapot(w, h),
    )
}

private fun DrawScope.drawCachedGardenArch(arch: HeroArchScene) {
    drawCircle(arch.sunBrush, arch.sunRadius, arch.sunCenter)
    for (i in arch.beamPaths.indices) {
        drawPath(arch.beamPaths[i], GardenTeaPorcelainLowest, alpha = 0.22f)
    }
    drawPath(arch.archPath, GardenTeaHeroArchIron, alpha = 0.65f, style = arch.archStroke)
    for (i in arch.leaves.indices) drawCachedLeaf(arch.leaves[i])
    for (i in arch.roses.indices) drawCachedRose(arch.roses[i])
}

private fun DrawScope.drawCachedTeacupAndSteam(
    table: HeroTable,
    teacup: HeroTeacup,
    w: Float,
    timeSec: Float,
) {
    drawRect(table.brush, table.topLeft, table.size)
    drawLine(
        GardenTeaOutlineVariant,
        Offset(table.edgeStartX, table.edgeY),
        Offset(w, table.edgeY),
        strokeWidth = table.strokePx,
        alpha = 0.65f,
    )
    val geo = teacup.geometry
    val details = teacup.details
    drawOval(GardenTeaPorcelainLowest, geo.saucerPos, geo.saucerSize)
    drawOval(GardenTeaGilt, geo.saucerPos, geo.saucerSize, style = geo.saucerOutline)
    drawArc(
        color = GardenTeaGilt,
        startAngle = -65f,
        sweepAngle = 215f,
        useCenter = false,
        topLeft = geo.handleTopLeft,
        size = geo.handleSize,
        style = geo.handleStroke,
    )
    drawPath(geo.cupPath, GardenTeaPorcelainLowest)
    drawOval(GardenTeaSunlight, details.highlightPos, details.highlightSize, alpha = 0.20f)
    drawPath(geo.cupPath, GardenTeaHeroChinaTrim, style = geo.cupOutline)
    drawOval(GardenTeaHeroTeaAmber, details.teaPos, details.teaSize)
    drawCachedRose(details.rose)
    val steam = teacup.steam
    for (i in 0 until 2) {
        val phase = (timeSec * 0.65f + i * 0.5f) % 1f
        val baseX = if (i == 0) steam.baseX0 else steam.baseX1
        val sway = sin(phase * 2.0 * PI + i).toFloat() * steam.swayPx
        val path = if (i == 0) steam.path0 else steam.path1
        path.rewind()
        path.moveTo(baseX, steam.startY)
        path.quadraticTo(
            baseX + sway,
            steam.startY - steam.rise * 0.5f,
            baseX - sway * 0.6f,
            steam.startY - steam.rise,
        )
        drawPath(
            path,
            GardenTeaPorcelainLowest,
            alpha = 0.58f * (1f - phase * 0.45f),
            style = steam.stroke,
        )
    }
}

private fun DrawScope.drawCachedSconeStand(stand: HeroSconeStand, plateOutline: Stroke) {
    drawLine(
        GardenTeaGilt,
        Offset(stand.x, stand.baseY),
        Offset(stand.x, stand.topY),
        stand.poleStroke,
    )
    drawCircle(GardenTeaGilt, stand.finialRadius, stand.finialCenter, style = stand.finialStroke)
    for (t in stand.tiers.indices) {
        val tier = stand.tiers[t]
        drawOval(GardenTeaPorcelainLowest, tier.platePos, tier.plateSize)
        drawOval(GardenTeaGilt, tier.platePos, tier.plateSize, style = plateOutline)
        for (s in tier.scones.indices) {
            val scone = tier.scones[s]
            drawOval(GardenTeaHeroScone, scone.bodyPos, scone.bodySize)
            drawOval(
                GardenTeaHeroSconeCrust,
                scone.bodyPos,
                scone.bodySize,
                style = stand.sconeStroke,
            )
            drawOval(GardenTeaPorcelainLowest, scone.creamPos, scone.creamSize)
            drawCircle(GardenTeaHeroJam, scone.jamRadius, scone.jamCenter)
        }
    }
}

private fun DrawScope.drawCachedPorcelainTeapot(teapot: HeroTeapot) {
    val pour = teapot.pour
    val body = teapot.body
    val trim = teapot.trim
    drawPath(pour.streamPath, GardenTeaHeroTeaAmber, alpha = 0.88f, style = pour.outerStroke)
    drawPath(pour.streamPath, GardenTeaSunlight, alpha = 0.65f, style = pour.innerStroke)
    rotate(degrees = pour.tiltDeg, pivot = pour.pivot) {
        drawPath(body.handlePath, GardenTeaGilt, style = body.handleStroke)
        drawPath(body.spoutPath, GardenTeaPorcelainLowest)
        drawPath(body.spoutPath, GardenTeaHeroChinaTrim, style = body.outline)
        drawOval(GardenTeaPorcelainLowest, body.bodyPos, body.bodySize)
        drawOval(GardenTeaSunlight, body.highlightPos, body.highlightSize, alpha = 0.22f)
        drawOval(GardenTeaHeroChinaTrim, body.bodyPos, body.bodySize, style = body.outline)
        drawCachedRose(trim.rose)
        drawCachedLeaf(trim.leaf)
        drawOval(GardenTeaPorcelain, trim.lidPos, trim.lidSize)
        drawLine(GardenTeaGilt, trim.rimStart, trim.rimEnd, strokeWidth = trim.rimStroke)
        drawCircle(GardenTeaGilt, trim.finialRadius, trim.finialCenter)
    }
}

/**
 * Sunlit English garden afternoon tea scene for the Connect hero card: climbing rose garden arch,
 * floral bone-china teapot pouring warm tea into a teacup with gently curling steam, and a two-tier
 * scone stand. All static geometry and brushes are cached once per size; only the draw phase reads
 * the frame clock to rewind and update the two steam paths, and animations pause when disabled.
 */
@Composable
internal fun GardenTeaHeroScene(texture: BotanicalTexture, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val animate = remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f
    }
    val step = remember { mutableLongStateOf(0L) }
    if (animate) {
        LaunchedEffect(Unit) {
            val start = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    step.longValue = ((now - start) * STEAM_FPS / 1e9).toLong()
                }
            }
        }
    }
    Spacer(
        modifier.drawWithCache {
            val hero = buildCachedGardenHero(size.width, size.height, texture)
            val layers = hero.layers
            onDrawBehind {
                val timeSec = step.longValue / STEAM_FPS
                drawRect(GardenTeaPorcelain)
                drawRect(layers.skyBrush)
                clipRect {
                    drawCachedGardenArch(hero.arch)
                    drawCachedTeacupAndSteam(hero.table, hero.teacup, layers.w, timeSec)
                    drawCachedSconeStand(hero.sconeStand, hero.teacup.geometry.saucerOutline)
                    drawCachedPorcelainTeapot(hero.teapot)
                    drawRect(layers.scrimColor, Offset.Zero, Size(layers.scrimSolidW, layers.h))
                    drawRect(
                        layers.scrimFadeBrush,
                        Offset(layers.scrimSolidW, 0f),
                        Size(layers.w - layers.scrimSolidW, layers.h),
                    )
                }
            }
        },
    )
}
