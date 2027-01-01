package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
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
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/*
 * Fever Museum theme artistry: moody chiaroscuro smoked-umber gallery walls with whisper-soft
 * dark baroque margin filigree and hairline varnish craquelure, Venetian oxblood-burgundy velvet
 * bars trimmed with tarnished antique-gold baroque scrollwork and a tiny staring Renaissance eye,
 * and carved concave-notched double-molded gold-leaf museum picture frames.
 *
 * Hero, drawer, and eye working-indicator artwork live in FeverMuseumHero.kt,
 * FeverMuseumDrawerScene.kt, and FeverMuseumWorkingIndicator.kt. Everything is built
 * deterministically from fixed seeds and cached inside drawWithCache for zero draw allocations.
 */

private const val FEVER_SEED = 1516
private const val FRIEZE_REPEAT_DP = 56f
private const val FRIEZE_BAND_DP = 10f
private const val CRAQUELURE_SEGMENTS = 18
private val GalleryFieldHeight = 1000.dp

/** Concave notched-corner antique museum frame silhouette matching the Fever Museum mockups. */
internal class FeverMuseumNotchedShape(private val notchRadius: Dp = 8.dp) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val notchPx = with(density) { notchRadius.toPx() }
        return Outline.Generic(buildNotchedRectPath(size.width, size.height, notchPx))
    }
}

private class GalleryBackdropPaths(
    val filigree: Path,
    val leaves: Path,
    val cracks: Path,
)

private fun Path.addBaroqueScrollCluster(
    anchorX: Float,
    anchorY: Float,
    dirX: Float,
    scale: Float,
    leaves: Path,
) {
    // Primary S-scroll sweeping inward from the screen margin.
    moveTo(anchorX, anchorY)
    cubicTo(
        anchorX + dirX * scale * 0.55f,
        anchorY - scale * 0.14f,
        anchorX + dirX * scale * 0.85f,
        anchorY + scale * 0.34f,
        anchorX + dirX * scale * 0.48f,
        anchorY + scale * 0.62f,
    )
    cubicTo(
        anchorX + dirX * scale * 0.24f,
        anchorY + scale * 0.76f,
        anchorX + dirX * scale * 0.22f,
        anchorY + scale * 0.46f,
        anchorX + dirX * scale * 0.42f,
        anchorY + scale * 0.44f,
    )
    // Secondary upper flourish curling toward the edge.
    moveTo(anchorX + dirX * scale * 0.16f, anchorY - scale * 0.04f)
    cubicTo(
        anchorX + dirX * scale * 0.46f,
        anchorY - scale * 0.44f,
        anchorX + dirX * scale * 0.78f,
        anchorY - scale * 0.38f,
        anchorX + dirX * scale * 0.66f,
        anchorY - scale * 0.14f,
    )
    // Acanthus teardrop accent nestled in the scroll bend.
    val lx = anchorX + dirX * scale * 0.34f
    val ly = anchorY + scale * 0.18f
    leaves.moveTo(lx, ly)
    leaves.quadraticTo(
        lx + dirX * scale * 0.22f,
        ly - scale * 0.16f,
        lx + dirX * scale * 0.34f,
        ly + scale * 0.04f,
    )
    leaves.quadraticTo(
        lx + dirX * scale * 0.18f,
        ly + scale * 0.16f,
        lx,
        ly,
    )
    leaves.close()
}

private fun Density.buildGalleryBackdropPaths(width: Float): GalleryBackdropPaths {
    val dp = 1.dp.toPx()
    val fieldH = GalleryFieldHeight.toPx()
    val filigree = Path()
    val leaves = Path()
    val cracks = Path()

    // Mirrored dark baroque filigree scrolls tucked strictly along the left & right gallery edges.
    val stepY = 128f * dp
    val scrollScale = (width * 0.14f).coerceIn(28f * dp, 58f * dp)
    var y = 36f * dp
    var row = 0
    while (y < fieldH) {
        val jitter = if (row % 2 == 0) 0f else 14f * dp
        filigree.addBaroqueScrollCluster(
            2f * dp,
            y + jitter,
            dirX = 1f,
            scale = scrollScale,
            leaves,
        )
        filigree.addBaroqueScrollCluster(
            width - 2f * dp,
            y + stepY * 0.45f - jitter,
            dirX = -1f,
            scale = scrollScale,
            leaves,
        )
        y += stepY
        row++
    }

    // Whisper-soft hairline oil-varnish craquelure webs scattered sparsely across the dark wall.
    val rng = Random(FEVER_SEED)
    repeat(CRAQUELURE_SEGMENTS) {
        var cx = rng.nextFloat() * width
        var cy = rng.nextFloat() * fieldH
        cracks.moveTo(cx, cy)
        val steps = 3 + rng.nextInt(4)
        var angle = rng.nextFloat() * (2f * PI.toFloat())
        repeat(steps) {
            val len = (14f + rng.nextFloat() * 26f) * dp
            angle += (rng.nextFloat() - 0.5f) * 1.15f
            cx += cos(angle) * len
            cy += sin(angle) * len
            cracks.lineTo(cx, cy)
        }
    }
    return GalleryBackdropPaths(filigree, leaves, cracks)
}

private fun feverMarginBrush(color: Color, edgeAlpha: Float): Brush {
    val edge = color.copy(alpha = edgeAlpha)
    val mid = color.copy(alpha = edgeAlpha * 0.45f)
    return Brush.horizontalGradient(
        0.00f to edge,
        0.11f to mid,
        0.22f to Color.Transparent,
        0.78f to Color.Transparent,
        0.89f to mid,
        1.00f to edge,
    )
}

/**
 * Smoked-umber chiaroscuro museum gallery backdrop with subtle edge baroque filigree, faint aged
 * oil-varnish craquelure, and warm top candlelight atmosphere.
 */
internal fun Modifier.feverMuseumBackdrop(
    background: Color,
    texture: FeverMuseumTexture,
): Modifier = drawWithCache {
    val w = size.width
    val paths = buildGalleryBackdropPaths(w)
    val warmGlowRadius = (w * 0.95f).coerceAtLeast(1f)
    val warmGlow =
        Brush.radialGradient(
            listOf(texture.candleGlow.copy(alpha = 0.14f), Color.Transparent),
            center = Offset(w * 0.5f, w * 0.10f),
            radius = warmGlowRadius,
        )
    val filigreeBrush = feverMarginBrush(texture.filigree, 0.24f)
    val leafBrush = feverMarginBrush(texture.filigree, 0.12f)
    val crackColor = texture.craquelure.copy(alpha = 0.16f)
    val filigreeStroke = Stroke(0.95.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val crackStroke = Stroke(0.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    onDrawBehind {
        drawRect(background)
        clipRect {
            drawCircle(warmGlow, warmGlowRadius, Offset(w * 0.5f, w * 0.10f))
            drawPath(paths.cracks, crackColor, style = crackStroke)
            drawPath(paths.leaves, leafBrush)
            drawPath(paths.filigree, filigreeBrush, style = filigreeStroke)
        }
    }
}

private class BaroqueFriezePaths(
    val scrolls: Path,
    val eyeSclera: Path,
    val eyeLids: Path,
    val eyeCenter: Offset,
    val eyeRadius: Float,
)

private fun Path.addBaroqueFriezeScrolls(
    cx: Float,
    width: Float,
    eyeHalfW: Float,
    baseY: Float,
    bandHeightPx: Float,
    dp: Float,
) {
    val halfSpan = (width * 0.5f - eyeHalfW * 1.35f).coerceAtLeast(0f)
    val repeatPx = (FRIEZE_REPEAT_DP * dp).coerceAtLeast(28f * dp)
    val pairs = (halfSpan / repeatPx).toInt().coerceAtLeast(2)
    val step = if (pairs > 0) halfSpan / pairs else repeatPx
    for (side in floatArrayOf(-1f, 1f)) {
        val origin = cx + side * eyeHalfW * 1.25f
        for (i in 0 until pairs) {
            val s0 = origin + side * i * step
            val s1 = origin + side * (i + 1) * step
            val sm = (s0 + s1) * 0.5f
            moveTo(s0, baseY - bandHeightPx * 0.16f)
            cubicTo(
                s0 + side * step * 0.24f,
                baseY - bandHeightPx * 0.86f,
                sm - side * step * 0.08f,
                baseY - bandHeightPx * 0.82f,
                sm,
                baseY - bandHeightPx * 0.34f,
            )
            cubicTo(
                sm + side * step * 0.10f,
                baseY - bandHeightPx * 0.08f,
                s1 - side * step * 0.16f,
                baseY - bandHeightPx * 0.72f,
                s1,
                baseY - bandHeightPx * 0.18f,
            )
            moveTo(s0 + side * step * 0.34f, baseY - bandHeightPx * 0.64f)
            quadraticTo(
                s0 + side * step * 0.24f,
                baseY - bandHeightPx * 0.38f,
                s0 + side * step * 0.36f,
                baseY - bandHeightPx * 0.36f,
            )
        }
    }
}

private fun Density.buildBaroqueFrieze(
    width: Float,
    baseY: Float,
    bandHeightPx: Float,
): BaroqueFriezePaths {
    val dp = 1.dp.toPx()
    val scrolls = Path()
    val cx = width * 0.5f
    val eyeY = baseY - bandHeightPx * 0.44f
    val eyeHalfW = (bandHeightPx * 0.92f).coerceAtLeast(5.5f * dp)
    val eyeHalfH = (bandHeightPx * 0.40f).coerceAtLeast(2.4f * dp)

    val eyeSclera =
        Path().apply {
            moveTo(cx - eyeHalfW, eyeY)
            quadraticTo(cx, eyeY - eyeHalfH * 1.35f, cx + eyeHalfW, eyeY)
            quadraticTo(cx, eyeY + eyeHalfH * 1.35f, cx - eyeHalfW, eyeY)
            close()
        }
    val eyeLids =
        Path().apply {
            moveTo(cx - eyeHalfW * 1.15f, eyeY)
            quadraticTo(cx, eyeY - eyeHalfH * 1.55f, cx + eyeHalfW * 1.15f, eyeY)
            moveTo(cx - eyeHalfW * 1.05f, eyeY)
            quadraticTo(cx, eyeY + eyeHalfH * 1.45f, cx + eyeHalfW * 1.05f, eyeY)
        }
    scrolls.addBaroqueFriezeScrolls(cx, width, eyeHalfW, baseY, bandHeightPx, dp)
    return BaroqueFriezePaths(
        scrolls = scrolls,
        eyeSclera = eyeSclera,
        eyeLids = eyeLids,
        eyeCenter = Offset(cx, eyeY),
        eyeRadius = (eyeHalfH * 0.76f).coerceAtLeast(1.8f * dp),
    )
}

/** Soft radial Venetian oxblood velvet sheen overlays inside bars and header cards. */
private class VelvetSheenBrushes(width: Float, height: Float) {
    val leftCenter = Offset(width * 0.22f, height * 0.15f)
    val leftRadius = (width * 0.42f).coerceAtLeast(1f)
    val leftBrush =
        Brush.radialGradient(
            listOf(FeverMuseumCrimson.copy(alpha = 0.20f), Color.Transparent),
            center = leftCenter,
            radius = leftRadius,
        )
    val midCenter = Offset(width * 0.62f, height * 0.75f)
    val midRadius = (width * 0.36f).coerceAtLeast(1f)
    val midBrush =
        Brush.radialGradient(
            listOf(FeverMuseumOxbloodDeep.copy(alpha = 0.38f), Color.Transparent),
            center = midCenter,
            radius = midRadius,
        )
    val rightCenter = Offset(width * 0.88f, height * 0.20f)
    val rightRadius = (width * 0.34f).coerceAtLeast(1f)
    val rightBrush =
        Brush.radialGradient(
            listOf(FeverMuseumCrimson.copy(alpha = 0.14f), Color.Transparent),
            center = rightCenter,
            radius = rightRadius,
        )

    fun draw(scope: DrawScope) {
        scope.drawCircle(leftBrush, leftRadius, leftCenter)
        scope.drawCircle(midBrush, midRadius, midCenter)
        scope.drawCircle(rightBrush, rightRadius, rightCenter)
    }
}

/**
 * Draws the Venetian oxblood-burgundy velvet top bar's subtle sheen and ornate antique-gold baroque
 * scrollwork bottom frieze featuring a miniature staring Renaissance eye centerpiece.
 */
internal fun Modifier.feverMuseumBar(trim: FeverMuseumTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dp = 1.dp.toPx()
    val bandH = (FRIEZE_BAND_DP * dp).coerceAtMost(h * 0.28f)
    val ruleY = h - 0.8f * dp
    val frieze = buildBaroqueFrieze(w, ruleY - 0.8f * dp, bandH)
    val velvet = VelvetSheenBrushes(w, h)
    val scrollStroke = Stroke(1.05.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val lidStroke = Stroke(0.95.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val sheen =
        Brush.horizontalGradient(
            0f to trim.goldDeep,
            0.25f to trim.gold,
            0.50f to trim.goldLight,
            0.75f to trim.gold,
            1f to trim.goldDeep,
        )
    onDrawBehind {
        clipRect { velvet.draw(this) }
        drawLine(
            trim.goldDeep.copy(alpha = 0.65f),
            Offset(0f, ruleY - bandH - 0.5f * dp),
            Offset(w, ruleY - bandH - 0.5f * dp),
            strokeWidth = 0.65.dp.toPx(),
        )
        drawPath(frieze.scrolls, sheen, style = scrollStroke)
        drawPath(frieze.eyeSclera, FeverMuseumParchment)
        drawCircle(trim.iris, frieze.eyeRadius, frieze.eyeCenter)
        drawCircle(FeverMuseumObsidian, frieze.eyeRadius * 0.52f, frieze.eyeCenter)
        drawCircle(
            FeverMuseumParchment,
            frieze.eyeRadius * 0.20f,
            frieze.eyeCenter + Offset(-frieze.eyeRadius * 0.24f, -frieze.eyeRadius * 0.24f),
        )
        drawPath(frieze.eyeLids, trim.goldLight, style = lidStroke)
        drawLine(sheen, Offset(0f, ruleY), Offset(w, ruleY), strokeWidth = 1.35.dp.toPx())
    }
}

/**
 * Draws the drawer VM header card's Venetian oxblood velvet ground and bakes the miniature surreal
 * crowned winged fish-bird & staring eye-moon painting cleanly into the upper-center-right open
 * space (`02_drawer.jpg`), softly feathered on all inner edges so VM metadata, action icons, and
 * CPU/RAM sparklines remain razor-sharp.
 */
internal fun Modifier.feverMuseumHeaderBand(): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val bg = Brush.verticalGradient(listOf(FeverMuseumOxbloodTop, FeverMuseumOxbloodBottom))
    val velvet = VelvetSheenBrushes(w, h)
    val vignetteSize = min(w * 0.42f, h * 0.72f).coerceAtLeast(1f)
    val vignetteLeft = (w * 0.37f).coerceAtMost((w - vignetteSize - 4.dp.toPx()).coerceAtLeast(0f))
    val vignetteTop = 2.dp.toPx()
    val bakedVignette = bakeBitmap {
        withTransform({
            translate(vignetteLeft, vignetteTop)
            scale(vignetteSize / 100f, vignetteSize / 100f, Offset.Zero)
        }) {
            paintFeverMuseumHeaderVignette()
            val horizontalFade =
                Brush.horizontalGradient(
                    0f to Color.Transparent,
                    0.22f to Color.Black.copy(alpha = 0.85f),
                    0.78f to Color.Black.copy(alpha = 0.88f),
                    1f to Color.Transparent,
                    startX = 0f,
                    endX = 100f,
                )
            drawRect(horizontalFade, Offset.Zero, Size(100f, 100f), blendMode = BlendMode.DstIn)
            val bottomFade =
                Brush.verticalGradient(
                    0f to Color.Black,
                    0.72f to Color.Black.copy(alpha = 0.88f),
                    1f to Color.Transparent,
                    startY = 48f,
                    endY = 100f,
                )
            drawRect(bottomFade, Offset.Zero, Size(100f, 100f), blendMode = BlendMode.DstIn)
        }
    }
    onDrawBehind {
        clipRect {
            drawRect(bg)
            velvet.draw(this)
            if (bakedVignette != null) {
                drawImage(bakedVignette, alpha = 0.76f)
            }
        }
    }
}

private fun Path.addBaroqueCornerAccent(
    cornerX: Float,
    cornerY: Float,
    dirX: Float,
    dirY: Float,
    r: Float,
) {
    moveTo(cornerX + dirX * r * 0.42f, cornerY + dirY * r * 0.98f)
    quadraticTo(
        cornerX + dirX * r * 0.86f,
        cornerY + dirY * r * 0.86f,
        cornerX + dirX * r * 0.98f,
        cornerY + dirY * r * 0.42f,
    )
}

/**
 * Signature Fever Museum carved concave-notched double-molded antique gold-leaf museum picture
 * frame (`01_connect.jpg`, `02_drawer.jpg`, `03_workspace_chat.jpg`, `04_controls.jpg`).
 */
internal fun Modifier.feverMuseumFrame(
    notchRadius: Dp = 8.dp,
    outerColor: Color = FeverMuseumGold,
    innerColor: Color = FeverMuseumGoldDeep,
    gap: Dp = 2.4.dp,
    baroqueCorners: Boolean = true,
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val outerStrokePx = 1.35.dp.toPx()
    val innerStrokePx = 0.75.dp.toPx()
    val notchPx = notchRadius.toPx()
    val outerPath = buildNotchedRectPath(w, h, notchPx, inset = outerStrokePx / 2f)
    val innerInset = outerStrokePx + gap.toPx() + innerStrokePx / 2f
    val innerPath = buildNotchedRectPath(w, h, notchPx, inset = innerInset)
    val cornersPath =
        if (baroqueCorners && notchPx >= 4.dp.toPx()) {
            Path().apply {
                addBaroqueCornerAccent(0f, 0f, 1f, 1f, notchPx)
                addBaroqueCornerAccent(w, 0f, -1f, 1f, notchPx)
                addBaroqueCornerAccent(0f, h, 1f, -1f, notchPx)
                addBaroqueCornerAccent(w, h, -1f, -1f, notchPx)
            }
        } else {
            null
        }
    val outerBrush =
        Brush.linearGradient(
            0f to lerp(outerColor, FeverMuseumGoldLight, 0.35f),
            0.28f to outerColor,
            0.55f to lerp(outerColor, innerColor, 0.32f),
            0.82f to lerp(outerColor, FeverMuseumGoldLight, 0.25f),
            1f to outerColor,
            start = Offset.Zero,
            end = Offset(w, h),
        )
    val innerBrush = SolidColor(innerColor.copy(alpha = 0.82f))
    val outerStroke = Stroke(outerStrokePx, join = StrokeJoin.Round)
    val innerStroke = Stroke(innerStrokePx, join = StrokeJoin.Round)
    val cornerStroke = Stroke(1.0.dp.toPx(), cap = StrokeCap.Round)
    onDrawWithContent {
        drawContent()
        drawPath(outerPath, outerBrush, style = outerStroke)
        drawPath(innerPath, innerBrush, style = innerStroke)
        cornersPath?.let {
            drawPath(it, FeverMuseumGoldLight.copy(alpha = 0.7f), style = cornerStroke)
        }
    }
}

/**
 * Draws an inset antique-gold double hairline rim inside a pill or notched control (used on
 * Venetian crimson primary CTAs and gilded outlined buttons matching `04_controls.jpg`).
 */
internal fun Modifier.feverMuseumDoublePillRim(
    outerColor: Color = FeverMuseumGold,
    innerColor: Color = FeverMuseumGoldLight,
    inset: Dp = 2.2.dp,
    outerWidth: Dp = 1.25.dp,
    innerWidth: Dp = 0.7.dp,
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
            color = innerColor.copy(alpha = 0.72f),
            topLeft = Offset(innerOffset, innerOffset),
            size = innerSize,
            cornerRadius = innerRadius,
            style = innerStroke,
        )
    }
}

private val MuseumSwitchWidth = 52.dp
private val MuseumSwitchHeight = 32.dp
private val MuseumSwitchThumb = 24.dp

private class SwitchFlourishPaths(
    val filled: Path,
    val primaryStrokes: Path,
    val accentStrokes: Path,
)

/**
 * Symmetrical baroque gold-leaf filigree drawn inside the checked [FeverMuseumSwitch] track to the
 * left of the brass medallion thumb (matching `04_controls.jpg`): a pointed left acanthus leaf,
 * slender tapered calyx stem, mirrored inner tendrils, S-scroll volutes, and outer cradling flicks.
 */
private fun buildSwitchBaroqueFlourish(cy: Float, u: Float): SwitchFlourishPaths {
    val filled =
        Path().apply {
            // Pointed left acanthus spearhead leaf along the horizontal centerline.
            moveTo(5.0f * u, cy)
            cubicTo(6.8f * u, cy - 1.95f * u, 9.1f * u, cy - 1.75f * u, 11.2f * u, cy)
            cubicTo(9.1f * u, cy + 1.75f * u, 6.8f * u, cy + 1.95f * u, 5.0f * u, cy)
            close()
        }
    val primaryStrokes =
        Path().apply {
            // Slender central spine running from the leaf base to the calyx vertex.
            moveTo(11.0f * u, cy)
            lineTo(20.6f * u, cy)
        }
    val accentStrokes = Path()
    for (sign in floatArrayOf(-1f, 1f)) {
        addSwitchBaroqueHalf(filled, primaryStrokes, accentStrokes, cy, u, sign)
    }
    return SwitchFlourishPaths(filled, primaryStrokes, accentStrokes)
}

private fun addSwitchBaroqueHalf(
    filled: Path,
    primaryStrokes: Path,
    accentStrokes: Path,
    cy: Float,
    u: Float,
    s: Float,
) {
    // Open concave calyx arm flaring gently around the thumb's left equator.
    accentStrokes.moveTo(19.6f * u, cy)
    accentStrokes.quadraticTo(21.6f * u, cy + s * 0.45f * u, 23.1f * u, cy + s * 2.55f * u)

    // S-scroll volute sweeping out from the thumb rim and curling inward.
    primaryStrokes.moveTo(26.6f * u, cy + s * 9.6f * u)
    primaryStrokes.cubicTo(
        23.3f * u,
        cy + s * 7.9f * u,
        21.4f * u,
        cy + s * 2.4f * u,
        17.5f * u,
        cy + s * 3.0f * u,
    )
    primaryStrokes.cubicTo(
        14.3f * u,
        cy + s * 3.5f * u,
        13.7f * u,
        cy + s * 7.7f * u,
        16.5f * u,
        cy + s * 8.1f * u,
    )
    primaryStrokes.cubicTo(
        18.3f * u,
        cy + s * 8.3f * u,
        18.9f * u,
        cy + s * 6.3f * u,
        17.5f * u,
        cy + s * 5.75f * u,
    )
    // Small gilded terminal bead at the eye of the volute curl.
    filled.addOval(Rect(center = Offset(17.3f * u, cy + s * 6.1f * u), radius = 0.70f * u))

    // Inner branching sprig curving outward behind the left acanthus leaf.
    accentStrokes.moveTo(14.7f * u, cy + s * 0.35f * u)
    accentStrokes.cubicTo(
        12.6f * u,
        cy + s * 0.95f * u,
        11.1f * u,
        cy + s * 2.25f * u,
        10.55f * u,
        cy + s * 4.05f * u,
    )
    filled.addOval(Rect(center = Offset(10.65f * u, cy + s * 4.1f * u), radius = 0.58f * u))

    // Tapered outer cradling petal flick nestled above/below the main S-scroll.
    filled.moveTo(25.9f * u, cy + s * 10.6f * u)
    filled.quadraticTo(22.7f * u, cy + s * 9.55f * u, 19.6f * u, cy + s * 8.45f * u)
    filled.quadraticTo(21.7f * u, cy + s * 7.65f * u, 25.9f * u, cy + s * 10.6f * u)
    filled.close()
}

/**
 * Custom Fever Museum toggle switch matching `04_controls.jpg`: Venetian crimson track with
 * antique-gold baroque scroll filigree and a luminous burnished brass medallion thumb.
 */
@Composable
internal fun FeverMuseumSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val trackShape = RoundedCornerShape(50)
    val trackBorder =
        when {
            !enabled -> FeverMuseumOutlineVariant
            checked -> FeverMuseumGold
            else -> FeverMuseumGoldHairline
        }
    val trackFill =
        when {
            !enabled && checked -> FeverMuseumCrimsonContainer.copy(alpha = 0.55f)
            !enabled -> FeverMuseumSurfaceLow
            checked -> FeverMuseumCrimsonDeep
            else -> FeverMuseumSurfaceContainer
        }
    val interaction = remember { MutableInteractionSource() }
    val toggleMod =
        if (onCheckedChange != null) {
            Modifier.minimumInteractiveComponentSize()
                .toggleable(
                    value = checked,
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
        } else {
            Modifier.semantics {
                role = Role.Switch
                toggleableState = ToggleableState(checked)
            }
        }
    Box(
        modifier =
            modifier
                .then(toggleMod)
                .width(MuseumSwitchWidth)
                .height(MuseumSwitchHeight)
                .clip(trackShape)
                .background(trackFill)
                .border(1.25.dp, trackBorder, trackShape)
                .drawWithCache {
                    val h = size.height
                    val w = size.width
                    val u = h / 32f
                    val thumbR = (MuseumSwitchThumb.toPx() / 2f).coerceAtMost(h * 0.42f)
                    val pad = (h - thumbR * 2f) / 2f
                    val thumbCx = if (checked) w - pad - thumbR else pad + thumbR
                    val thumbCy = h * 0.5f
                    val flourish =
                        if (checked && enabled) buildSwitchBaroqueFlourish(thumbCy, u) else null
                    val flourishBrush =
                        Brush.horizontalGradient(
                            0f to FeverMuseumGoldLight.copy(alpha = 0.88f),
                            0.55f to FeverMuseumGold.copy(alpha = 0.88f),
                            1f to FeverMuseumGoldLight.copy(alpha = 0.82f),
                            startX = 4f * u,
                            endX = 27f * u,
                        )
                    val primaryStroke =
                        Stroke(0.88f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val accentStroke =
                        Stroke(0.68f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    val thumbBrush =
                        if (checked && enabled) {
                            Brush.radialGradient(
                                listOf(FeverMuseumGoldLight, FeverMuseumGold, FeverMuseumGoldDeep),
                                center = Offset(thumbCx - thumbR * 0.25f, thumbCy - thumbR * 0.25f),
                                radius = thumbR * 1.35f,
                            )
                        } else if (enabled) {
                            Brush.radialGradient(
                                listOf(FeverMuseumGoldHairline, FeverMuseumSurfaceContainerHighest),
                                center = Offset(thumbCx - thumbR * 0.2f, thumbCy - thumbR * 0.2f),
                                radius = thumbR * 1.25f,
                            )
                        } else {
                            SolidColor(FeverMuseumSurfaceContainerHighest)
                        }
                    val rimColor =
                        if (checked && enabled) FeverMuseumGoldLight else FeverMuseumOutlineVariant
                    onDrawBehind {
                        flourish?.let {
                            drawPath(it.filled, flourishBrush)
                            drawPath(it.primaryStrokes, flourishBrush, style = primaryStroke)
                            drawPath(it.accentStrokes, flourishBrush, style = accentStroke)
                        }
                        drawCircle(thumbBrush, thumbR, Offset(thumbCx, thumbCy))
                        drawCircle(
                            rimColor,
                            thumbR - 0.6.dp.toPx(),
                            Offset(thumbCx, thumbCy),
                            style = Stroke(1.1.dp.toPx()),
                        )
                    }
                },
    )
}

/** Concave gold-framed radio medallion indicator for Fever Museum (`04_controls.jpg`). */
@Composable
internal fun FeverMuseumRadioIndicator(selected: Boolean, modifier: Modifier = Modifier) {
    Box(
        modifier =
            modifier.size(20.dp).clip(CircleShape).drawWithCache {
                val r = size.minDimension / 2f
                val center = Offset(size.width / 2f, size.height / 2f)
                val outerStroke = Stroke(1.5.dp.toPx())
                val dotBrush =
                    Brush.radialGradient(
                        listOf(FeverMuseumGoldLight, FeverMuseumGold, FeverMuseumGoldDeep),
                        center = center + Offset(-r * 0.16f, -r * 0.16f),
                        radius = r * 0.75f,
                    )
                onDrawBehind {
                    drawCircle(
                        color = if (selected) FeverMuseumGold else FeverMuseumGoldHairline,
                        radius = r - 1.dp.toPx(),
                        center = center,
                        style = outerStroke,
                    )
                    if (selected) {
                        drawCircle(dotBrush, radius = r * 0.48f, center = center)
                    }
                }
            },
    )
}

/** Compact brass museum-placard pill badge used for hero badge & drawer section chrome. */
internal fun Modifier.feverMuseumBrassPlaque(cornerRadius: Dp = 10.dp): Modifier = drawWithCache {
    val strokePx = 1.15.dp.toPx()
    val radius = CornerRadius(cornerRadius.toPx())
    val borderBrush =
        Brush.horizontalGradient(
            listOf(FeverMuseumGoldDeep, FeverMuseumGoldLight, FeverMuseumGoldDeep),
        )
    onDrawWithContent {
        drawContent()
        drawRoundRect(
            brush = borderBrush,
            topLeft = Offset(strokePx / 2f, strokePx / 2f),
            size = Size(size.width - strokePx, size.height - strokePx),
            cornerRadius = radius,
            style = Stroke(strokePx),
        )
    }
}
