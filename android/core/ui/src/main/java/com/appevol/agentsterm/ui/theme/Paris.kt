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
import kotlin.random.Random

/*
 * The Paris theme's Haussmann & Plaque-de-Rue artistry: cool-warm limestone pages framed by
 * whisper-soft wrought-iron balcony scrollwork along the outer margins, deep Parisian enamel
 * street-sign navy title bars with brushed champagne-brass corner flourishes, twilight Eiffel
 * Tower drawer headers, and concave notched-corner double-rule frames (slate-navy outer +
 * champagne-brass inner). Hero, drawer, and sparkling Eiffel Tower working-indicator artwork live
 * in ParisHero.kt, ParisDrawerScene.kt, and ParisWorkingIndicator.kt. Everything is built
 * deterministically from fixed seeds and cached inside drawWithCache for zero draw allocations.
 */

private const val PARIS_SEED = 1889
private val LimestoneFieldHeight = 1000.dp

private val HeaderTwilightGlow = Color(0xFF8B6B5C)
private val HeaderDuskRose = Color(0xFFB5866A)
private val HeaderRoofSlate = Color(0xFF233952)
private val HeaderRoofHighlight = Color(0xFF3A5573)
private val HeaderFacadeStone = Color(0xFF2D435C)
private val HeaderWindowGlow = Color(0xFFF3CF86)
private val HeaderTowerGold = Color(0xFFE0B86B)
private val HeaderTowerGlow = Color(0xFFFCE2A4)
private val HeaderTowerShadow = Color(0xFF9C7638)

/** Concave notched-corner Parisian Plaque-de-Rue card silhouette matching the Paris mockups. */
internal class ParisNotchedShape(private val notchRadius: Dp = 8.dp) : Shape {
    override fun createOutline(
        size: Size,
        layoutDirection: LayoutDirection,
        density: Density,
    ): Outline {
        val notchPx = with(density) { notchRadius.toPx() }
        return Outline.Generic(buildNotchedRectPath(size.width, size.height, notchPx))
    }
}

private class StoneBlotch(val center: Offset, val radius: Float, val light: Boolean)

private class ParisFiligreePaths(
    val primaryScrolls: Path,
    val fineCurls: Path,
)

/**
 * Adds a delicate mirrored wrought-iron Haussmann balcony scrollwork flourish anchored at [corner]
 * expanding by ([dirX] * [spanX], [dirY] * [spanY]).
 */
private fun addCornerWroughtIronScroll(
    primary: Path,
    fine: Path,
    corner: Offset,
    dirX: Float,
    dirY: Float,
    spanX: Float,
    spanY: Float,
) {
    fun pt(fx: Float, fy: Float) =
        Offset(corner.x + dirX * spanX * fx, corner.y + dirY * spanY * fy)

    // Primary graceful C-scroll hugging the horizontal edge and curling inward.
    val p0 = pt(0.05f, 0.14f)
    val p1 = pt(0.46f, 0.04f)
    val p2 = pt(0.92f, 0.12f)
    val p3 = pt(0.84f, 0.42f)
    primary.moveTo(p0.x, p0.y)
    primary.cubicTo(p1.x, p1.y, p2.x, p2.y, p3.x, p3.y)
    val p4 = pt(0.76f, 0.56f)
    val p5 = pt(0.60f, 0.44f)
    val p6 = pt(0.68f, 0.28f)
    primary.cubicTo(p4.x, p4.y, p5.x, p5.y, p6.x, p6.y)

    // Vertical companion scroll hugging the side edge.
    val v0 = pt(0.14f, 0.08f)
    val v1 = pt(0.06f, 0.50f)
    val v2 = pt(0.16f, 0.90f)
    val v3 = pt(0.44f, 0.82f)
    primary.moveTo(v0.x, v0.y)
    primary.cubicTo(v1.x, v1.y, v2.x, v2.y, v3.x, v3.y)
    val v4 = pt(0.56f, 0.74f)
    val v5 = pt(0.44f, 0.58f)
    val v6 = pt(0.30f, 0.66f)
    primary.cubicTo(v4.x, v4.y, v5.x, v5.y, v6.x, v6.y)

    // Inner Art Nouveau diagonal trefoil vine & curl.
    val t0 = pt(0.12f, 0.12f)
    val t1 = pt(0.32f, 0.22f)
    val t2 = pt(0.46f, 0.36f)
    val t3 = pt(0.52f, 0.52f)
    fine.moveTo(t0.x, t0.y)
    fine.cubicTo(t1.x, t1.y, t2.x, t2.y, t3.x, t3.y)
    val l0 = pt(0.26f, 0.22f)
    val l1 = pt(0.44f, 0.16f)
    val l2 = pt(0.52f, 0.26f)
    fine.moveTo(l0.x, l0.y)
    fine.quadraticTo(l1.x, l1.y, l2.x, l2.y)
    val l3 = pt(0.22f, 0.28f)
    val l4 = pt(0.16f, 0.44f)
    val l5 = pt(0.28f, 0.52f)
    fine.moveTo(l3.x, l3.y)
    fine.quadraticTo(l4.x, l4.y, l5.x, l5.y)
}

/** Adds a repeating vertical Haussmann wrought-iron balustrade scroll along a page margin. */
private fun addMarginBalconyScroll(
    primary: Path,
    fine: Path,
    edgeX: Float,
    inwardDir: Float,
    centerY: Float,
    halfHeight: Float,
    reach: Float,
) {
    fun pt(fx: Float, fy: Float) = Offset(edgeX + inwardDir * reach * fx, centerY + halfHeight * fy)

    // Mirrored upper and lower S-volutes like Parisian balcony ironwork.
    for (vy in floatArrayOf(-1f, 1f)) {
        val a0 = pt(0.06f, 0f)
        val a1 = pt(0.74f, vy * 0.22f)
        val a2 = pt(0.92f, vy * 0.66f)
        val a3 = pt(0.42f, vy * 0.86f)
        primary.moveTo(a0.x, a0.y)
        primary.cubicTo(a1.x, a1.y, a2.x, a2.y, a3.x, a3.y)
        val a4 = pt(0.16f, vy * 0.94f)
        val a5 = pt(0.12f, vy * 0.62f)
        val a6 = pt(0.40f, vy * 0.56f)
        primary.cubicTo(a4.x, a4.y, a5.x, a5.y, a6.x, a6.y)

        // Inner fine teardrop tendril.
        val b0 = pt(0.28f, vy * 0.16f)
        val b1 = pt(0.62f, vy * 0.36f)
        val b2 = pt(0.56f, vy * 0.64f)
        fine.moveTo(b0.x, b0.y)
        fine.quadraticTo(b1.x, b1.y, b2.x, b2.y)
    }

    // Center wrought-iron rosette ring.
    val r = reach * 0.16f
    fine.addOval(Rect(pt(0.28f, 0f), r))
}

private fun Density.buildBackdropFiligree(width: Float): ParisFiligreePaths {
    val primary = Path()
    val fine = Path()
    val dp = 1.dp.toPx()

    // Upper corner delicate Haussmann curls matching 01_connect.jpg & 04_controls.jpg.
    addCornerWroughtIronScroll(primary, fine, Offset(4f * dp, 4f * dp), 1f, 1f, 52f * dp, 44f * dp)
    addCornerWroughtIronScroll(
        primary,
        fine,
        Offset(width - 4f * dp, 4f * dp),
        -1f,
        1f,
        52f * dp,
        44f * dp,
    )

    // Soft repeating vertical wrought-iron scrolls tucked gently along the far outer margins.
    val marginCenters = floatArrayOf(138f, 295f, 462f, 634f, 805f, 940f)
    for (yDp in marginCenters) {
        addMarginBalconyScroll(
            primary = primary,
            fine = fine,
            edgeX = 2f * dp,
            inwardDir = 1f,
            centerY = yDp * dp,
            halfHeight = 46f * dp,
            reach = 22f * dp,
        )
        addMarginBalconyScroll(
            primary = primary,
            fine = fine,
            edgeX = width - 2f * dp,
            inwardDir = -1f,
            centerY = yDp * dp,
            halfHeight = 46f * dp,
            reach = 22f * dp,
        )
    }
    return ParisFiligreePaths(primary, fine)
}

private fun Density.buildStoneBlotches(width: Float): List<StoneBlotch> {
    val random = Random(PARIS_SEED)
    val fieldH = LimestoneFieldHeight.toPx()
    return List(10) { idx ->
        StoneBlotch(
            center = Offset(random.nextFloat() * width, random.nextFloat() * fieldH),
            radius = (90f + random.nextFloat() * 140f).dp.toPx(),
            light = idx % 2 == 0,
        )
    }
}

private fun parisMarginBrush(color: Color, edgeAlpha: Float): Brush {
    val edge = color.copy(alpha = edgeAlpha)
    val mid = color.copy(alpha = edgeAlpha * 0.45f)
    val inner = color.copy(alpha = 0f)
    return Brush.horizontalGradient(
        0.00f to edge,
        0.09f to mid,
        0.20f to inner,
        0.80f to inner,
        0.91f to mid,
        1.00f to edge,
    )
}

/**
 * Cool-warm Haussmann limestone backdrop with soft morning stone washes and whisper-soft
 * wrought-iron balcony scrollwork tucked along the outer page margins.
 */
internal fun Modifier.parisBackdrop(background: Color, texture: ParisTexture): Modifier =
    drawWithCache {
        val w = size.width
        val filigree = buildBackdropFiligree(w)
        val blotches = buildStoneBlotches(w)
        val blotchBrushes = blotches.map { b ->
            val tint =
                if (b.light) texture.stoneGlow.copy(alpha = 0.28f)
                else texture.stoneShadow.copy(alpha = 0.22f)
            Brush.radialGradient(
                listOf(tint, Color.Transparent),
                center = b.center,
                radius = b.radius.coerceAtLeast(1f),
            )
        }
        val primaryBrush = parisMarginBrush(texture.filigree, 0.34f)
        val fineBrush = parisMarginBrush(texture.filigree, 0.24f)
        val primaryStroke = Stroke(0.95.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val fineStroke = Stroke(0.70.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawBehind {
            drawRect(background)
            clipRect {
                for (i in blotches.indices) {
                    val b = blotches[i]
                    if (b.center.y - b.radius < size.height) {
                        drawCircle(blotchBrushes[i], b.radius, b.center)
                    }
                }
                drawPath(filigree.primaryScrolls, primaryBrush, style = primaryStroke)
                drawPath(filigree.fineCurls, fineBrush, style = fineStroke)
            }
        }
    }

private fun DrawScope.drawEnamelSheen(width: Float, height: Float) {
    val liftCenter = Offset(width * 0.24f, height * 0.12f)
    val liftRadius = (width * 0.42f).coerceAtLeast(1f)
    drawCircle(
        brush =
            Brush.radialGradient(
                listOf(ParisEnamelLift.copy(alpha = 0.30f), Color.Transparent),
                center = liftCenter,
                radius = liftRadius,
            ),
        radius = liftRadius,
        center = liftCenter,
    )
    val deepCenter = Offset(width * 0.72f, height * 0.85f)
    val deepRadius = (width * 0.38f).coerceAtLeast(1f)
    drawCircle(
        brush =
            Brush.radialGradient(
                listOf(ParisEnamelDeep.copy(alpha = 0.28f), Color.Transparent),
                center = deepCenter,
                radius = deepRadius,
            ),
        radius = deepRadius,
        center = deepCenter,
    )
}

private fun buildBarCornerFlourishes(
    width: Float,
    height: Float,
    inset: Float,
    dp: Float,
): ParisFiligreePaths {
    val spanX = (22f * dp).coerceAtMost(width * 0.14f)
    val spanY = (16f * dp).coerceAtMost(height * 0.34f)
    val primary = Path()
    val fine = Path()
    addCornerWroughtIronScroll(primary, fine, Offset(inset, inset), 1f, 1f, spanX, spanY)
    addCornerWroughtIronScroll(primary, fine, Offset(width - inset, inset), -1f, 1f, spanX, spanY)
    addCornerWroughtIronScroll(primary, fine, Offset(inset, height - inset), 1f, -1f, spanX, spanY)
    addCornerWroughtIronScroll(
        primary,
        fine,
        Offset(width - inset, height - inset),
        -1f,
        -1f,
        spanX,
        spanY,
    )
    return ParisFiligreePaths(primary, fine)
}

/**
 * Draws the Parisian Plaque-de-Rue enamel street-sign top bar: deep slate-navy luster, inset
 * champagne-brass rectangular border, mirrored wrought-iron corner scrollwork flourishes in all
 * four corners, and a crisp champagne-brass bottom rule.
 */
internal fun Modifier.parisBar(trim: ParisTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dp = 1.dp.toPx()
    val inset = 4.dp.toPx()
    val corners = buildBarCornerFlourishes(w, h, inset, dp)
    val frameRect = Size((w - inset * 2f).coerceAtLeast(0f), (h - inset * 2f).coerceAtLeast(0f))
    val frameStroke = Stroke(0.95.dp.toPx())
    val primaryStroke = Stroke(0.95.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val fineStroke = Stroke(0.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
    val bottomRuleY = h - 0.6.dp.toPx()
    val brassSheen = Brush.horizontalGradient(listOf(trim.brass, trim.brassLight, trim.brass))
    onDrawBehind {
        clipRect {
            drawEnamelSheen(w, h)
            drawRect(
                brush = brassSheen,
                topLeft = Offset(inset, inset),
                size = frameRect,
                alpha = 0.72f,
                style = frameStroke,
            )
            drawPath(
                corners.primaryScrolls,
                trim.brassLight.copy(alpha = 0.85f),
                style = primaryStroke,
            )
            drawPath(corners.fineCurls, trim.brass.copy(alpha = 0.72f), style = fineStroke)
        }
        drawLine(
            brush = brassSheen,
            start = Offset(0f, bottomRuleY),
            end = Offset(w, bottomRuleY),
            strokeWidth = 1.25.dp.toPx(),
        )
    }
}

private class ParisHeaderBuildings(
    val leftFacade: Path,
    val leftMansard: Path,
    val rightFacade: Path,
    val rightMansard: Path,
    val windows: List<Rect>,
)

private class ParisHeaderTower(
    val body: Path,
    val arch: Path,
    val lattice: Path,
    val spireTip: Offset,
    val spireGlow: Brush,
    val spireGlowRadius: Float,
)

private class ParisHeaderSkylineCache(
    val duskGlow: Brush,
    val duskCenter: Offset,
    val duskRadius: Float,
    val buildings: ParisHeaderBuildings,
    val tower: ParisHeaderTower,
    val fadeMaskLeft: Brush,
    val brassRule: Brush,
)

private fun buildMansardBlock(
    left: Float,
    right: Float,
    roofY: Float,
    eaveY: Float,
    baseY: Float,
    dp: Float,
): Pair<Path, Path> {
    val facade =
        Path().apply {
            moveTo(left, baseY)
            lineTo(left, eaveY)
            lineTo(right, eaveY)
            lineTo(right, baseY)
            close()
        }
    val mansard =
        Path().apply {
            moveTo(left - 1.8f * dp, eaveY)
            lineTo(left + 3.5f * dp, roofY)
            lineTo(right - 3.5f * dp, roofY)
            lineTo(right + 1.8f * dp, eaveY)
            close()
        }
    return facade to mansard
}

private fun buildParisHeaderBuildings(
    width: Float,
    towerX: Float,
    towerH: Float,
    baseY: Float,
    dp: Float,
): ParisHeaderBuildings {
    val lbLeft = towerX - towerH * 0.86f
    val lbRight = towerX - towerH * 0.30f
    val lbEaveY = baseY - towerH * 0.22f
    val (leftFacade, leftMansard) =
        buildMansardBlock(lbLeft, lbRight, baseY - towerH * 0.34f, lbEaveY, baseY, dp)
    val (rightFacade, rightMansard) =
        buildMansardBlock(
            towerX + towerH * 0.24f,
            width - 4f * dp,
            baseY - towerH * 0.28f,
            baseY - towerH * 0.18f,
            baseY,
            dp,
        )
    val winW = 2.6f * dp
    val winH = 3.8f * dp
    val span = (lbRight - lbLeft - 8f * dp).coerceAtLeast(10f * dp)
    val windows =
        List(4) { col ->
            val wx = lbLeft + 4f * dp + col * (span / 4)
            Rect(wx, lbEaveY + 3f * dp, wx + winW, lbEaveY + 3f * dp + winH)
        }
    return ParisHeaderBuildings(leftFacade, leftMansard, rightFacade, rightMansard, windows)
}

private fun buildParisHeaderTower(
    towerX: Float,
    towerH: Float,
    baseY: Float,
    topY: Float,
    dp: Float,
): ParisHeaderTower {
    val baseHalfW = towerH * 0.24f
    val deck1Y = baseY - towerH * 0.24f
    val deck2Y = baseY - towerH * 0.46f
    val body =
        Path().apply {
            moveTo(towerX - baseHalfW, baseY)
            quadraticTo(towerX - baseHalfW * 0.42f, deck1Y, towerX - baseHalfW * 0.14f, deck2Y)
            lineTo(towerX - baseHalfW * 0.045f, topY + towerH * 0.09f)
            lineTo(towerX, topY)
            lineTo(towerX + baseHalfW * 0.045f, topY + towerH * 0.09f)
            lineTo(towerX + baseHalfW * 0.14f, deck2Y)
            quadraticTo(towerX + baseHalfW * 0.42f, deck1Y, towerX + baseHalfW, baseY)
            close()
        }
    val archHalfW = baseHalfW * 0.56f
    val arch =
        Path().apply {
            moveTo(towerX - archHalfW, baseY)
            quadraticTo(towerX, baseY - towerH * 0.24f, towerX + archHalfW, baseY)
            close()
        }
    val lattice =
        Path().apply {
            moveTo(towerX - baseHalfW * 0.62f, deck1Y)
            lineTo(towerX + baseHalfW * 0.62f, deck1Y)
            moveTo(towerX - baseHalfW * 0.34f, deck2Y)
            lineTo(towerX + baseHalfW * 0.34f, deck2Y)
            moveTo(towerX - baseHalfW * 0.42f, deck1Y)
            lineTo(towerX + baseHalfW * 0.18f, deck2Y)
            moveTo(towerX + baseHalfW * 0.42f, deck1Y)
            lineTo(towerX - baseHalfW * 0.18f, deck2Y)
        }
    val spireTip = Offset(towerX, topY + 2f * dp)
    val spireGlowRadius = (towerH * 0.26f).coerceAtLeast(1f)
    val spireGlow =
        Brush.radialGradient(
            listOf(HeaderTowerGlow.copy(alpha = 0.72f), Color.Transparent),
            center = spireTip,
            radius = spireGlowRadius,
        )
    return ParisHeaderTower(body, arch, lattice, spireTip, spireGlow, spireGlowRadius)
}

private fun Density.buildParisHeaderSkyline(
    width: Float,
    height: Float,
    trim: ParisTrim,
): ParisHeaderSkylineCache {
    val dp = 1.dp.toPx()
    val towerX = width * 0.635f
    val towerH = (height * 0.86f).coerceAtLeast(36f * dp)
    val baseY = height
    val topY = (baseY - towerH).coerceAtLeast(4f * dp)
    val duskCenter = Offset(towerX - towerH * 0.04f, baseY - towerH * 0.24f)
    val duskRadius = (towerH * 1.45f).coerceAtLeast(1f)
    val duskGlow =
        Brush.radialGradient(
            listOf(
                HeaderDuskRose.copy(alpha = 0.42f),
                HeaderTwilightGlow.copy(alpha = 0.22f),
                Color.Transparent,
            ),
            center = duskCenter,
            radius = duskRadius,
        )
    val fadeMaskLeft =
        Brush.horizontalGradient(
            listOf(ParisEnamelTop, ParisEnamelTop.copy(alpha = 0.78f), Color.Transparent),
            startX = width * 0.32f,
            endX = width * 0.56f,
        )
    val brassRule = Brush.horizontalGradient(listOf(trim.brass, trim.brassLight, trim.brass))
    return ParisHeaderSkylineCache(
        duskGlow = duskGlow,
        duskCenter = duskCenter,
        duskRadius = duskRadius,
        buildings = buildParisHeaderBuildings(width, towerX, towerH, baseY, dp),
        tower = buildParisHeaderTower(towerX, towerH, baseY, topY, dp),
        fadeMaskLeft = fadeMaskLeft,
        brassRule = brassRule,
    )
}

/**
 * Draws the deep Parisian twilight header band of the drawer VM card (`02_drawer.jpg`): deep enamel
 * navy sky, warm dusk glow, miniature lit golden Eiffel Tower and Haussmann mansard rooftops on the
 * right, and a brushed champagne-brass divider rule below.
 */
internal fun Modifier.parisHeaderBand(trim: ParisTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dp = 1.dp.toPx()
    val bg = Brush.verticalGradient(listOf(ParisEnamelTop, ParisEnamelBottom))
    val skyline = buildParisHeaderSkyline(w, h, trim)
    val latticeStroke = Stroke(0.85.dp.toPx(), cap = StrokeCap.Round)
    val roofStroke = Stroke(0.75.dp.toPx())
    val towerBrush =
        Brush.verticalGradient(
            listOf(HeaderTowerGlow, HeaderTowerGold, HeaderTowerShadow),
            startY = skyline.tower.spireTip.y,
            endY = h,
        )
    onDrawBehind {
        clipRect {
            drawRect(bg)
            drawCircle(skyline.duskGlow, skyline.duskRadius, skyline.duskCenter)
            drawPath(skyline.buildings.leftFacade, HeaderFacadeStone)
            drawPath(skyline.buildings.leftMansard, HeaderRoofSlate)
            drawPath(skyline.buildings.leftMansard, HeaderRoofHighlight, style = roofStroke)
            drawPath(skyline.buildings.rightFacade, HeaderFacadeStone.copy(alpha = 0.78f))
            drawPath(skyline.buildings.rightMansard, HeaderRoofSlate.copy(alpha = 0.78f))
            for (win in skyline.buildings.windows) {
                drawRect(HeaderWindowGlow.copy(alpha = 0.85f), win.topLeft, win.size)
            }
            drawCircle(
                skyline.tower.spireGlow,
                skyline.tower.spireGlowRadius,
                skyline.tower.spireTip,
            )
            drawPath(skyline.tower.body, towerBrush)
            drawPath(skyline.tower.arch, ParisEnamelBottom.copy(alpha = 0.90f))
            drawPath(
                skyline.tower.lattice,
                HeaderTowerGlow.copy(alpha = 0.75f),
                style = latticeStroke,
            )
            drawRect(skyline.fadeMaskLeft)
            drawLine(
                brush = skyline.brassRule,
                start = Offset(0f, h - 0.7f * dp),
                end = Offset(w, h - 0.7f * dp),
                strokeWidth = 1.25.dp.toPx(),
            )
        }
    }
}

/**
 * Signature Parisian Plaque-de-Rue concave-notched double-rule card frame: crisp zinc-slate navy
 * outer molding paired with a brushed champagne-brass inner hairline (or bordeaux-rouge /
 * bouquiniste-green variants for selected and finished states).
 */
internal fun Modifier.parisFrame(
    notchRadius: Dp = 8.dp,
    outerColor: Color = ParisZincSlate,
    innerColor: Color = ParisBrass,
    gap: Dp = 2.5.dp,
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val outerStrokePx = 1.25.dp.toPx()
    val innerStrokePx = 0.80.dp.toPx()
    val notchPx = notchRadius.toPx()
    val outerPath = buildNotchedRectPath(w, h, notchPx, inset = outerStrokePx / 2f)
    val innerInset = outerStrokePx + gap.toPx() + innerStrokePx / 2f
    val innerPath = buildNotchedRectPath(w, h, notchPx, inset = innerInset)
    val outerBrush =
        Brush.linearGradient(
            listOf(outerColor, lerp(outerColor, ParisEnamelTop, 0.22f), outerColor),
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
 * Draws an inset brushed champagne-brass double hairline rim inside a pill button (used on primary
 * café bordeaux-rouge CTAs and outlined buttons matching `04_controls.jpg`).
 */
internal fun Modifier.parisDoublePillRim(
    outerColor: Color = ParisBrass,
    innerColor: Color = ParisBrassLight,
    inset: Dp = 2.2.dp,
    outerWidth: Dp = 1.25.dp,
    innerWidth: Dp = 0.70.dp,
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
