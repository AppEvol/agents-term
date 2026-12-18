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
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Garden Tea theme's botanical artistry: sunlit linen pages with faint rose-and-leaf
 * watermarks, gilded trailing vines on title bars, bone-china double-line card frames, and an
 * illustrated English garden afternoon tea scene on the Connect hero. Everything is drawn
 * procedurally from fixed seeds so it scales cleanly at every density and stays deterministic in
 * golden tests.
 */

private const val BOTANICAL_SEED = 1840
private val BotanicalFieldHeight = 1000.dp
private const val VINE_SWAG_DP = 76f
private const val STEAM_FPS = 30f

private class WatermarkSprig(
    val root: Offset,
    val angleDeg: Float,
    val scale: Float,
    val hasBlossom: Boolean,
    val alpha: Float,
)

private class WatermarkPetal(
    val center: Offset,
    val length: Float,
    val angleDeg: Float,
    val alpha: Float,
)

private class VineNode(
    val pos: Offset,
    val angleDeg: Float,
    val isBlossom: Boolean,
    val useLightBlossom: Boolean,
)

private class ArchBloom(
    val xFrac: Float,
    val yFrac: Float,
    val radiusFrac: Float,
    val isCream: Boolean,
)

/** Draws a pointed almond-shaped botanical leaf from [base] to [tip] with a center vein. */
private fun DrawScope.drawBotanicalLeaf(
    base: Offset,
    tip: Offset,
    halfWidth: Float,
    fill: Color,
    veinColor: Color? = null,
    strokeWidth: Float = 0f,
) {
    val dx = tip.x - base.x
    val dy = tip.y - base.y
    val len = kotlin.math.hypot(dx, dy).coerceAtLeast(1f)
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
    if (strokeWidth > 0f) {
        drawPath(path, fill, style = Stroke(strokeWidth, cap = StrokeCap.Round))
    } else {
        drawPath(path, fill)
    }
    if (veinColor != null) {
        val veinEnd = Offset(base.x + dx * 0.78f, base.y + dy * 0.78f)
        drawLine(
            color = veinColor,
            start = base,
            end = veinEnd,
            strokeWidth =
                (strokeWidth.takeIf { it > 0f } ?: (halfWidth * 0.16f)).coerceAtLeast(0.6f),
            cap = StrokeCap.Round,
        )
    }
}

/** Draws a layered English garden rose with outer scalloped petals, inner cup, and soft heart. */
private fun DrawScope.drawEnglishRose(
    center: Offset,
    radius: Float,
    outerColor: Color,
    midColor: Color,
    heartColor: Color,
    outlineColor: Color? = null,
) {
    val outerR = radius * 0.54f
    val outerDist = radius * 0.44f
    for (i in 0 until 5) {
        val angle = (i * 72.0 - 18.0) * PI / 180.0
        val pos =
            Offset(
                center.x + cos(angle).toFloat() * outerDist,
                center.y + sin(angle).toFloat() * outerDist,
            )
        drawCircle(outerColor, outerR, pos)
        if (outlineColor != null) {
            drawCircle(
                outlineColor,
                outerR,
                pos,
                style = Stroke((radius * 0.08f).coerceAtLeast(0.7f)),
            )
        }
    }
    val innerR = radius * 0.40f
    val innerDist = radius * 0.24f
    for (i in 0 until 4) {
        val angle = (i * 90.0 + 22.0) * PI / 180.0
        val pos =
            Offset(
                center.x + cos(angle).toFloat() * innerDist,
                center.y + sin(angle).toFloat() * innerDist,
            )
        drawCircle(midColor, innerR, pos)
    }
    drawCircle(heartColor, radius * 0.26f, center)
    if (outlineColor != null) {
        drawArc(
            color = outlineColor,
            startAngle = 30f,
            sweepAngle = 220f,
            useCenter = false,
            topLeft = Offset(center.x - radius * 0.22f, center.y - radius * 0.22f),
            size = Size(radius * 0.44f, radius * 0.44f),
            style = Stroke((radius * 0.09f).coerceAtLeast(0.65f), cap = StrokeCap.Round),
        )
    }
}

/** Draws a delicate drifting teardrop rose petal centered at [center]. */
private fun DrawScope.drawDriftingPetal(
    center: Offset,
    length: Float,
    angleDeg: Float,
    color: Color,
) {
    rotate(degrees = angleDeg, pivot = center) {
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
        drawPath(path, color)
    }
}

/** Draws one faint botanical line-art rose & leaf sprig for the screen linen watermark. */
private fun DrawScope.drawWatermarkSprig(
    sprig: WatermarkSprig,
    leafColor: Color,
    blossomColor: Color,
    strokePx: Float,
) {
    rotate(degrees = sprig.angleDeg, pivot = sprig.root) {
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
        drawPath(stem, lineTint, style = Stroke(strokePx, cap = StrokeCap.Round))
        val leafOffsets =
            listOf(Triple(0.28f, -1f, 0.26f), Triple(0.54f, 1f, 0.28f), Triple(0.76f, -1f, 0.22f))
        for ((t, side, sizeFrac) in leafOffsets) {
            val base = Offset(sprig.root.x + len * 0.18f * t, sprig.root.y - len * t)
            val tip =
                Offset(
                    base.x + side * len * sizeFrac * 0.95f,
                    base.y - len * sizeFrac * 0.58f,
                )
            drawBotanicalLeaf(base, tip, len * sizeFrac * 0.34f, fillTint)
            drawBotanicalLeaf(
                base,
                tip,
                len * sizeFrac * 0.34f,
                lineTint,
                veinColor = lineTint,
                strokeWidth = strokePx,
            )
        }
        if (sprig.hasBlossom) {
            val head = Offset(sprig.root.x + len * 0.14f, sprig.root.y - len)
            val roseR = len * 0.19f
            drawEnglishRose(
                center = head,
                radius = roseR,
                outerColor = blossomColor.copy(alpha = sprig.alpha * 0.55f),
                midColor = blossomColor.copy(alpha = sprig.alpha * 0.72f),
                heartColor = blossomColor.copy(alpha = sprig.alpha * 0.90f),
                outlineColor = blossomColor.copy(alpha = sprig.alpha * 0.85f),
            )
        }
    }
}

private fun Density.buildBackdropSprigs(w: Float): List<WatermarkSprig> =
    listOf(
        WatermarkSprig(Offset(w * 0.97f, 165.dp.toPx()), -38f, 1.05f, hasBlossom = true, 0.11f),
        WatermarkSprig(Offset(w * 0.02f, 355.dp.toPx()), 34f, 0.95f, hasBlossom = false, 0.10f),
        WatermarkSprig(Offset(w * 0.98f, 540.dp.toPx()), -30f, 1.00f, hasBlossom = true, 0.11f),
        WatermarkSprig(Offset(w * 0.02f, 830.dp.toPx()), 38f, 0.92f, hasBlossom = true, 0.10f),
        WatermarkSprig(Offset(w * 0.96f, 940.dp.toPx()), -42f, 0.96f, hasBlossom = false, 0.10f),
    )

private fun Density.buildBackdropPetals(
    w: Float,
    fieldH: Float,
): List<WatermarkPetal> {
    val random = Random(BOTANICAL_SEED)
    return List(12) { idx ->
        val x =
            if (idx % 2 == 0) w * (0.04f + random.nextFloat() * 0.24f)
            else w * (0.72f + random.nextFloat() * 0.24f)
        val y = (idx + 0.3f + random.nextFloat() * 0.5f) * (fieldH / 12f)
        WatermarkPetal(
            center = Offset(x, y),
            length = (9f + random.nextFloat() * 7f).dp.toPx(),
            angleDeg = random.nextFloat() * 360f,
            alpha = 0.14f + random.nextFloat() * 0.09f,
        )
    }
}

/**
 * [background] warmed with sunlit garden washes and whisper-soft botanical leaf/rose watermarks
 * along the margins. Placed over a fixed height so opening the keyboard does not shift them.
 */
internal fun Modifier.botanicalBackdrop(background: Color, texture: BotanicalTexture): Modifier =
    drawWithCache {
        val w = size.width
        val sprigs = buildBackdropSprigs(w)
        val petals = buildBackdropPetals(w, BotanicalFieldHeight.toPx())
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
        val strokePx = 0.95.dp.toPx()
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(sunBrush, sunRadius, sunCenter)
                drawCircle(mistBrush, mistRadius, mistCenter)
                for (sprig in sprigs) {
                    if (sprig.root.y - 120.dp.toPx() > size.height) continue
                    drawWatermarkSprig(sprig, texture.leaf, texture.blossom, strokePx)
                }
                for (petal in petals) {
                    if (petal.center.y - petal.length > size.height) continue
                    drawDriftingPetal(
                        center = petal.center,
                        length = petal.length,
                        angleDeg = petal.angleDeg,
                        color = texture.blossom.copy(alpha = petal.alpha),
                    )
                }
            }
        }
    }

private fun buildBottomVine(
    width: Float,
    baseY: Float,
    ampY: Float,
    swagWidth: Float,
): Pair<Path, List<VineNode>> {
    val swags = (width / swagWidth).toInt().coerceAtLeast(4)
    val step = width / swags
    val path = Path().apply { moveTo(0f, baseY) }
    val nodes = mutableListOf<VineNode>()
    for (i in 0 until swags) {
        val x0 = i * step
        val dir = if (i % 2 == 0) -1f else 1f
        val ctrlY = baseY + dir * ampY
        path.quadraticTo(x0 + step * 0.5f, ctrlY, x0 + step, baseY)
        nodes +=
            VineNode(
                Offset(x0 + step * 0.26f, baseY + dir * ampY * 0.36f),
                -32f * dir,
                false,
                false,
            )
        nodes +=
            VineNode(Offset(x0 + step * 0.50f, baseY + dir * ampY * 0.50f), 0f, true, i % 2 == 1)
        nodes +=
            VineNode(Offset(x0 + step * 0.76f, baseY + dir * ampY * 0.34f), 32f * dir, false, false)
    }
    return path to nodes
}

private fun DrawScope.drawCornerFlourish(
    cornerX: Float,
    topY: Float,
    direction: Float,
    trim: BotanicalTrim,
    strokePx: Float,
) {
    val span = 44.dp.toPx()
    val drop = 11.dp.toPx()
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
    drawPath(stem, trim.vine.copy(alpha = 0.72f), style = Stroke(strokePx, cap = StrokeCap.Round))
    val leafLen = 6.2.dp.toPx()
    val leafW = 2.2.dp.toPx()
    for ((frac, side) in listOf(0.28f to 1f, 0.58f to -1f, 0.84f to 1f)) {
        val bx = cornerX + direction * span * frac
        val by = topY + drop * (0.45f + 0.3f * (1f - kotlin.math.abs(frac - 0.5f) * 2f))
        val tip = Offset(bx + direction * leafLen * 0.75f, by + side * leafLen * 0.65f)
        drawBotanicalLeaf(Offset(bx, by), tip, leafW, trim.leaf.copy(alpha = 0.78f))
    }
    drawEnglishRose(
        center = Offset(cornerX + direction * span * 0.46f, topY + drop * 0.72f),
        radius = 3.6.dp.toPx(),
        outerColor = trim.blossomLight,
        midColor = trim.blossom.copy(alpha = 0.75f),
        heartColor = trim.vine,
    )
}

private fun DrawScope.drawBottomVineTrim(
    vinePath: Path,
    vineNodes: List<VineNode>,
    trim: BotanicalTrim,
    vineStroke: Float,
    edgeHeight: Float,
) {
    val leafLen = 5.0.dp.toPx()
    val leafW = 1.8.dp.toPx()
    val budR = 2.6.dp.toPx()
    drawPath(
        vinePath,
        trim.vine.copy(alpha = 0.82f),
        style = Stroke(vineStroke, cap = StrokeCap.Round),
    )
    for (node in vineNodes) {
        if (node.isBlossom) {
            val outer = if (node.useLightBlossom) trim.blossomLight else trim.blossom
            val mid =
                if (node.useLightBlossom) trim.blossom.copy(alpha = 0.55f) else trim.blossomLight
            drawEnglishRose(node.pos, budR, outer, mid, trim.vine)
        } else {
            val rad = node.angleDeg * PI / 180.0
            val tip =
                Offset(
                    node.pos.x + cos(rad).toFloat() * leafLen,
                    node.pos.y + sin(rad).toFloat() * leafLen,
                )
            drawBotanicalLeaf(node.pos, tip, leafW, trim.leaf.copy(alpha = 0.88f))
        }
    }
    val edgeY = size.height - edgeHeight / 2f
    drawLine(
        trim.accentEdge,
        Offset(0f, edgeY),
        Offset(size.width, edgeY),
        strokeWidth = edgeHeight,
    )
}

/**
 * Draws either a gilded trailing botanical vine with tiny rosebuds along the bottom edge of a title
 * bar, or a gentle top sage wash with corner vine flourishes when [BotanicalTrim.subtle] is true.
 */
internal fun Modifier.botanicalBar(trim: BotanicalTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val vineStroke = 1.1.dp.toPx()
    val edgeHeight = 1.dp.toPx()
    val (vinePath, vineNodes) =
        if (trim.subtle) Path() to emptyList()
        else buildBottomVine(w, h - 3.2.dp.toPx(), 2.0.dp.toPx(), VINE_SWAG_DP.dp.toPx())
    val washBrush =
        trim.headerWash?.let { wash ->
            Brush.verticalGradient(
                0f to wash.copy(alpha = 0.88f),
                0.34f to wash.copy(alpha = 0.64f),
                0.42f to Color.Transparent,
                startY = 0f,
                endY = h.coerceAtLeast(1f),
            )
        }
    onDrawBehind {
        clipRect {
            if (washBrush != null) drawRect(washBrush)
            if (trim.subtle) {
                val inset = 8.dp.toPx()
                val topY = 4.dp.toPx()
                drawCornerFlourish(inset, topY, direction = 1f, trim = trim, strokePx = vineStroke)
                drawCornerFlourish(
                    w - inset,
                    topY,
                    direction = -1f,
                    trim = trim,
                    strokePx = vineStroke,
                )
            } else {
                drawBottomVineTrim(vinePath, vineNodes, trim, vineStroke, edgeHeight)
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
): Modifier = drawWithContent {
    drawContent()
    val outerStroke = 1.5.dp.toPx()
    val innerStroke = 0.85.dp.toPx()
    val gap = 2.6.dp.toPx()
    val outerRadius = cornerRadius.toPx()
    drawRoundRect(
        color = outerColor,
        topLeft = Offset(outerStroke / 2f, outerStroke / 2f),
        size = Size(size.width - outerStroke, size.height - outerStroke),
        cornerRadius = CornerRadius(outerRadius),
        style = Stroke(outerStroke),
    )
    val innerInset = outerStroke + gap
    val innerRadius = (outerRadius - innerInset).coerceAtLeast(2.dp.toPx())
    drawRoundRect(
        color = innerColor.copy(alpha = 0.78f),
        topLeft = Offset(innerInset, innerInset),
        size =
            Size(
                (size.width - innerInset * 2f).coerceAtLeast(0f),
                (size.height - innerInset * 2f).coerceAtLeast(0f),
            ),
        cornerRadius = CornerRadius(innerRadius),
        style = Stroke(innerStroke),
    )
}

private val HeroArchBlooms =
    listOf(
        ArchBloom(0.67f, 0.56f, 0.054f, isCream = false),
        ArchBloom(0.66f, 0.36f, 0.062f, isCream = true),
        ArchBloom(0.71f, 0.19f, 0.060f, isCream = false),
        ArchBloom(0.79f, 0.13f, 0.066f, isCream = true),
        ArchBloom(0.87f, 0.18f, 0.058f, isCream = false),
        ArchBloom(0.92f, 0.31f, 0.062f, isCream = true),
        ArchBloom(0.94f, 0.48f, 0.054f, isCream = false),
        ArchBloom(0.64f, 0.70f, 0.046f, isCream = true),
        ArchBloom(0.74f, 0.25f, 0.044f, isCream = false),
        ArchBloom(0.89f, 0.24f, 0.045f, isCream = true),
    )

private fun DrawScope.drawArchSunlightAndBeams(
    archCx: Float,
    archRx: Float,
    archTopY: Float,
    archBotY: Float,
    w: Float,
    h: Float,
) {
    drawCircle(
        brush =
            Brush.radialGradient(
                listOf(GardenTeaSunlight.copy(alpha = 0.55f), Color.Transparent),
                center = Offset(archCx, h * 0.42f),
                radius = h * 0.52f,
            ),
        radius = h * 0.52f,
        center = Offset(archCx, h * 0.42f),
    )
    for (beam in 0 until 3) {
        val offset = beam * w * 0.055f
        val beamPath =
            Path().apply {
                moveTo(archCx - archRx * 0.4f + offset, archTopY + h * 0.06f)
                lineTo(archCx - archRx * 0.15f + offset, archTopY + h * 0.06f)
                lineTo(archCx + archRx * 0.55f + offset, archBotY)
                lineTo(archCx + archRx * 0.12f + offset, archBotY)
                close()
            }
        drawPath(beamPath, GardenTeaPorcelainLowest.copy(alpha = 0.22f))
    }
}

private fun DrawScope.drawGardenArchAndRoses(w: Float, h: Float) {
    val archCx = w * 0.80f
    val archRx = w * 0.138f
    val archTopY = h * 0.16f
    val archBotY = h * 0.85f
    drawArchSunlightAndBeams(archCx, archRx, archTopY, archBotY, w, h)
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
    drawPath(archPath, GardenTeaHeroArchIron.copy(alpha = 0.65f), style = Stroke(2.2.dp.toPx()))
    for (deg in listOf(185, 162, 138, 114, 90, 66, 42, 18, -5)) {
        val rad = deg * PI / 180.0
        val base =
            Offset(archCx + cos(rad).toFloat() * archRx, h * 0.42f - sin(rad).toFloat() * h * 0.28f)
        for (side in listOf(-1f, 1f)) {
            val leafAngle = rad + side * 0.55
            val tip =
                Offset(
                    base.x + cos(leafAngle).toFloat() * h * 0.12f,
                    base.y - sin(leafAngle).toFloat() * h * 0.12f,
                )
            drawBotanicalLeaf(
                base = base,
                tip = tip,
                halfWidth = h * 0.042f,
                fill = if (side > 0f) GardenTeaHeroFoliageLight else GardenTeaHeroFoliageDark,
            )
        }
    }
    for (bloom in HeroArchBlooms) {
        drawEnglishRose(
            center = Offset(w * bloom.xFrac, h * bloom.yFrac),
            radius = h * bloom.radiusFrac,
            outerColor = if (bloom.isCream) GardenTeaHeroRoseCream else GardenTeaHeroRoseSoft,
            midColor =
                if (bloom.isCream) GardenTeaSunlight.copy(alpha = 0.65f) else GardenTeaHeroRoseDeep,
            heartColor = if (bloom.isCream) GardenTeaHeroRoseSoft else GardenTeaHeroRoseCream,
            outlineColor = GardenTeaHeroArchIron.copy(alpha = 0.28f),
        )
    }
}

private fun DrawScope.drawTeapotPourStream(
    cx: Float,
    cy: Float,
    bodyRx: Float,
    bodyRy: Float,
    tiltRad: Double,
    w: Float,
    h: Float,
) {
    val localTipX = -bodyRx * 1.40f
    val localTipY = -bodyRy * 0.44f
    val pourStart =
        Offset(
            cx + (localTipX * cos(tiltRad) - localTipY * sin(tiltRad)).toFloat(),
            cy + (localTipX * sin(tiltRad) + localTipY * cos(tiltRad)).toFloat(),
        )
    val cupCenter = Offset(w * 0.705f, h * 0.805f)
    val stream =
        Path().apply {
            moveTo(pourStart.x, pourStart.y)
            quadraticTo(
                pourStart.x - w * 0.022f,
                cy + bodyRy * 0.85f,
                cupCenter.x,
                cupCenter.y - h * 0.028f,
            )
        }
    drawPath(
        stream,
        GardenTeaHeroTeaAmber.copy(alpha = 0.88f),
        style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round),
    )
    drawPath(
        stream,
        GardenTeaSunlight.copy(alpha = 0.65f),
        style = Stroke(0.8.dp.toPx(), cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawTeapotBodyAndLid(
    cx: Float,
    cy: Float,
    bodyRx: Float,
    bodyRy: Float,
    outline: Stroke,
) {
    val bodyRect = Rect(cx - bodyRx, cy - bodyRy, cx + bodyRx, cy + bodyRy)
    drawOval(GardenTeaPorcelainLowest, bodyRect.topLeft, bodyRect.size)
    drawOval(GardenTeaHeroChinaTrim, bodyRect.topLeft, bodyRect.size, style = outline)
    drawEnglishRose(
        center = Offset(cx, cy + bodyRy * 0.08f),
        radius = bodyRy * 0.30f,
        outerColor = GardenTeaHeroRoseSoft,
        midColor = GardenTeaHeroRoseDeep,
        heartColor = GardenTeaHeroRoseCream,
    )
    drawBotanicalLeaf(
        Offset(cx + bodyRx * 0.22f, cy + bodyRy * 0.12f),
        Offset(cx + bodyRx * 0.56f, cy - bodyRy * 0.08f),
        bodyRy * 0.14f,
        GardenTeaHeroFoliageLight,
    )
    drawOval(
        GardenTeaPorcelain,
        Offset(cx - bodyRx * 0.52f, cy - bodyRy * 1.15f),
        Size(bodyRx * 1.04f, bodyRy * 0.36f),
    )
    drawLine(
        GardenTeaGilt,
        Offset(cx - bodyRx * 0.55f, cy - bodyRy * 0.90f),
        Offset(cx + bodyRx * 0.55f, cy - bodyRy * 0.90f),
        strokeWidth = 1.4.dp.toPx(),
    )
    drawCircle(GardenTeaGilt, bodyRy * 0.13f, Offset(cx, cy - bodyRy * 1.22f))
}

private fun DrawScope.drawPorcelainTeapot(w: Float, h: Float) {
    val cx = w * 0.82f
    val cy = h * 0.57f
    val bodyRx = w * 0.054f
    val bodyRy = h * 0.102f
    val tiltDeg = -26f
    val outline = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawTeapotPourStream(cx, cy, bodyRx, bodyRy, tiltDeg * PI / 180.0, w, h)
    rotate(degrees = tiltDeg, pivot = Offset(cx, cy)) {
        val handle =
            Path().apply {
                moveTo(cx + bodyRx * 0.85f, cy - bodyRy * 0.42f)
                cubicTo(
                    cx + bodyRx * 1.75f,
                    cy - bodyRy * 0.60f,
                    cx + bodyRx * 1.72f,
                    cy + bodyRy * 0.62f,
                    cx + bodyRx * 0.78f,
                    cy + bodyRy * 0.46f,
                )
            }
        drawPath(handle, GardenTeaGilt, style = Stroke(2.3.dp.toPx(), cap = StrokeCap.Round))
        val spout =
            Path().apply {
                moveTo(cx - bodyRx * 0.78f, cy + bodyRy * 0.25f)
                quadraticTo(
                    cx - bodyRx * 1.35f,
                    cy + bodyRy * 0.05f,
                    cx - bodyRx * 1.48f,
                    cy - bodyRy * 0.42f,
                )
                lineTo(cx - bodyRx * 1.24f, cy - bodyRy * 0.48f)
                quadraticTo(
                    cx - bodyRx * 1.05f,
                    cy - bodyRy * 0.12f,
                    cx - bodyRx * 0.68f,
                    cy - bodyRy * 0.20f,
                )
                close()
            }
        drawPath(spout, GardenTeaPorcelainLowest)
        drawPath(spout, GardenTeaHeroChinaTrim, style = outline)
        drawTeapotBodyAndLid(cx, cy, bodyRx, bodyRy, outline)
    }
}

private fun DrawScope.drawTeaSteam(
    cupX: Float,
    cupY: Float,
    cupW: Float,
    cupH: Float,
    h: Float,
    timeSec: Float,
) {
    for (i in 0 until 2) {
        val phase = (timeSec * 0.65f + i * 0.5f) % 1f
        val baseX = cupX + (if (i == 0) -cupW * 0.14f else cupW * 0.14f)
        val startY = cupY - cupH * 0.58f
        val rise = h * 0.13f
        val sway = sin(phase * 2.0 * PI + i).toFloat() * 3.5.dp.toPx()
        val steam =
            Path().apply {
                moveTo(baseX, startY)
                quadraticTo(baseX + sway, startY - rise * 0.5f, baseX - sway * 0.6f, startY - rise)
            }
        drawPath(
            steam,
            GardenTeaPorcelainLowest.copy(alpha = 0.58f * (1f - phase * 0.45f)),
            style = Stroke(1.3.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}

private fun DrawScope.drawTeaTablecloth(w: Float, h: Float) {
    val tableTop = h * 0.85f
    drawRect(
        brush =
            Brush.verticalGradient(
                listOf(GardenTeaPorcelainLowest, GardenTeaLinen),
                startY = tableTop,
                endY = h,
            ),
        topLeft = Offset(w * 0.54f, tableTop),
        size = Size(w * 0.46f, h - tableTop),
    )
    drawLine(
        GardenTeaOutlineVariant.copy(alpha = 0.65f),
        Offset(w * 0.54f, tableTop),
        Offset(w, tableTop),
        strokeWidth = 1.dp.toPx(),
    )
}

private fun DrawScope.drawTeacupAndSteam(w: Float, h: Float, timeSec: Float) {
    val outline = Stroke(1.0.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    drawTeaTablecloth(w, h)
    val cupX = w * 0.705f
    val cupY = h * 0.81f
    val cupW = w * 0.072f
    val cupH = h * 0.082f
    val saucerPos = Offset(cupX - cupW * 0.72f, cupY + cupH * 0.34f)
    val saucerSize = Size(cupW * 1.44f, cupH * 0.34f)
    drawOval(GardenTeaPorcelainLowest, saucerPos, saucerSize)
    drawOval(GardenTeaGilt, saucerPos, saucerSize, style = Stroke(0.9.dp.toPx()))
    drawArc(
        color = GardenTeaGilt,
        startAngle = -65f,
        sweepAngle = 215f,
        useCenter = false,
        topLeft = Offset(cupX + cupW * 0.32f, cupY - cupH * 0.24f),
        size = Size(cupW * 0.36f, cupH * 0.56f),
        style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round),
    )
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
    drawPath(cupPath, GardenTeaPorcelainLowest)
    drawPath(cupPath, GardenTeaHeroChinaTrim, style = outline)
    drawOval(
        GardenTeaHeroTeaAmber,
        Offset(cupX - cupW * 0.46f, cupY - cupH * 0.46f),
        Size(cupW * 0.92f, cupH * 0.22f),
    )
    drawEnglishRose(
        center = Offset(cupX, cupY + cupH * 0.08f),
        radius = cupH * 0.22f,
        outerColor = GardenTeaHeroRoseSoft,
        midColor = GardenTeaHeroRoseDeep,
        heartColor = GardenTeaHeroRoseCream,
    )
    drawTeaSteam(cupX, cupY, cupW, cupH, h, timeSec)
}

private fun DrawScope.drawSconeStand(w: Float, h: Float) {
    val standX = w * 0.91f
    val standBaseY = h * 0.88f
    drawLine(
        GardenTeaGilt,
        Offset(standX, standBaseY),
        Offset(standX, h * 0.61f),
        strokeWidth = 1.6.dp.toPx(),
    )
    drawCircle(
        GardenTeaGilt,
        2.5.dp.toPx(),
        Offset(standX, h * 0.60f),
        style = Stroke(1.3.dp.toPx()),
    )
    for ((tierY, plateW) in listOf(h * 0.85f to w * 0.115f, h * 0.72f to w * 0.085f)) {
        drawOval(
            GardenTeaPorcelainLowest,
            Offset(standX - plateW * 0.5f, tierY - 2.dp.toPx()),
            Size(plateW, 5.5.dp.toPx()),
        )
        drawOval(
            GardenTeaGilt,
            Offset(standX - plateW * 0.5f, tierY - 2.dp.toPx()),
            Size(plateW, 5.5.dp.toPx()),
            style = Stroke(0.9.dp.toPx()),
        )
        val sconeR = 5.5.dp.toPx()
        for (dx in listOf(-plateW * 0.22f, plateW * 0.20f)) {
            val sx = standX + dx
            drawOval(
                GardenTeaHeroScone,
                Offset(sx - sconeR, tierY - sconeR * 1.15f),
                Size(sconeR * 2f, sconeR * 1.15f),
            )
            drawOval(
                GardenTeaHeroSconeCrust,
                Offset(sx - sconeR, tierY - sconeR * 1.15f),
                Size(sconeR * 2f, sconeR * 1.15f),
                style = Stroke(0.8.dp.toPx()),
            )
            drawOval(
                GardenTeaPorcelainLowest,
                Offset(sx - sconeR * 0.58f, tierY - sconeR * 1.35f),
                Size(sconeR * 1.16f, sconeR * 0.46f),
            )
            drawCircle(
                GardenTeaHeroJam,
                sconeR * 0.26f,
                Offset(sx + sconeR * 0.08f, tierY - sconeR * 1.25f),
            )
        }
    }
}

/**
 * Sunlit English garden afternoon tea scene for the Connect hero card: climbing rose garden arch,
 * floral bone-china teapot pouring warm tea into a teacup with gently curling steam, and a two-tier
 * scone stand. Only the draw phase reads the frame clock, so it never recomposes and holds still
 * when system animations are disabled.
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
            val w = size.width
            val h = size.height
            val sky =
                Brush.horizontalGradient(
                    0f to GardenTeaPorcelainLowest,
                    0.55f to GardenTeaPorcelain,
                    1f to texture.sunlight.copy(alpha = 0.22f),
                    startX = 0f,
                    endX = w.coerceAtLeast(1f),
                )
            val leftScrim =
                Brush.horizontalGradient(
                    0f to GardenTeaPorcelainLowest.copy(alpha = 0.96f),
                    0.56f to GardenTeaPorcelain.copy(alpha = 0.84f),
                    0.70f to Color.Transparent,
                    startX = 0f,
                    endX = w.coerceAtLeast(1f),
                )
            onDrawBehind {
                val timeSec = step.longValue / STEAM_FPS
                drawRect(GardenTeaPorcelain)
                drawRect(sky)
                clipRect {
                    drawGardenArchAndRoses(w, h)
                    drawTeacupAndSteam(w, h, timeSec)
                    drawSconeStand(w, h)
                    drawPorcelainTeapot(w, h)
                    drawRect(leftScrim)
                }
            }
        },
    )
}
