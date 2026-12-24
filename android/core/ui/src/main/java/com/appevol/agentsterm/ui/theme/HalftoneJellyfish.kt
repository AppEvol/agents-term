package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/*
 * Halftone Jellyfish procedural artwork adapted from the MIT-licensed
 * artem-kaseka/halftone-nature-theme aesthetic: faint halftone swells that hug the screen edges
 * inside the content gutter, a glowing pair of jellyfish rendered on a uniform square halftone
 * grid whose tiles grow with luminance and carry rotated -90° JetBrains Mono numerals where they are
 * large enough to read, square-pixel bar trim, and corner-accented card frames. All static ramps,
 * layouts, and buffers are cached inside drawWithCache so the 24fps draw-phase animations allocate
 * zero objects and start deterministically at t = 0f for golden tests.
 */

private const val TWO_PI = (2.0 * PI).toFloat()
private const val RAMP_MIN_INTENSITY = 12f
private const val RAMP_MAX_INTENSITY = 92f
private const val MARGIN_RAMP_MAX = 82f
private const val DARK_SPECULAR_THRESHOLD = 90
private const val NUMERAL_MIN_INTENSITY = 44
private const val MIN_VISIBLE_INTENSITY = 10
private const val MAX_INTENSITY = 99
private const val INTENSITY_SLOTS = 100

// Tiles grow from a speck to a full cell over the first part of the intensity range.
private const val TILE_MIN_SCALE = 0.37f
private const val TILE_FULL_INTENSITY = 48f

private const val MARGIN_PITCH_DP = 8f
private const val MARGIN_TILE_FRAC = 0.84f
private const val MARGIN_FIELD_HEIGHT_DP = 960f
private const val MARGIN_GROUP_COUNT = 6
private const val MARGIN_WAVE_ROWS = 28f
private const val MARGIN_CYCLE_SECONDS = 4.8f
private const val MARGIN_SWAY_DP = 2.0f
private const val MARGIN_FPS = 24f
private const val MARGIN_OPACITY_DARK = 0.42f
private const val MARGIN_OPACITY_LIGHT = 0.36f
private const val MARGIN_NUMERAL_SCALE = 0.50f

// Swells of tiles along each edge, separated by open water. The inner column is a trail of specks
// that ends before the 12dp content gutter does.
private const val MARGIN_SWELL_ROWS = 26f
private const val MARGIN_SWELL_FLOOR = 0.30f
private const val MARGIN_OUTER_X_DP = 4.5f
private const val MARGIN_INNER_X_DP = 10.4f
private const val MARGIN_INNER_MAX_INTENSITY = 17

private const val HERO_GRID_ROWS = 36
private const val HERO_TILE_FRAC = 0.92f
private const val HERO_FPS = 24f
private const val HERO_CYCLE_SECONDS = 4.4f
private const val HERO_MIN_X_FRAC = 0.60f
private const val HERO_NUMERAL_SCALE = 0.46f
private const val HERO_SPORE_COUNT = 9
private const val HERO_SEED = 4242

// Both jellyfish lean the same way, and their tentacles trail behind to the lower right.
private const val MAIN_TILT = -0.20f
private const val COMPANION_TILT = -0.34f

private const val DRAWER_GRID_ROWS = 28
private const val DRAWER_MIN_CELL_DP = 5.5f
private const val DRAWER_MAX_CELL_DP = 8.6f
private const val DRAWER_SIDE_INSET_DP = 20f
private const val DRAWER_MIN_HEIGHT_DP = 96f
private const val DRAWER_FULL_ALPHA_HEIGHT_DP = 136f
private const val DRAWER_MAX_SCENE_HEIGHT_DP = 290f
private const val DRAWER_SCENE_HEIGHT_WIDTH_RATIO = 1.15f
private const val DRAWER_SPORE_COUNT = 12
private const val DRAWER_SEED = 5353

private class MarginTile(
    val col: Int,
    val row: Int,
    val rightSide: Boolean,
    val intensity: Int,
    val group: Int,
)

private class TentacleSpec(
    val anchorU: Float,
    val lengthNorm: Float,
    val freq: Float,
    val ampFrac: Float,
    val phase: Float,
    val widthCells: Float,
    val energy: Float,
)

private class SporeSpec(
    val xFrac: Float,
    val yFrac: Float,
    val intensity: Int,
    val phase: Float,
    val speed: Float,
    val ampCells: Float,
)

private class HalftonePixel(
    val topLeft: Offset,
    val size: Size,
    val color: Color,
)

private class TilePalette(
    val texture: HalftoneJellyfishTexture,
    val rampColors: Array<Color>,
    val numerals: Array<TextLayoutResult?>,
    /** Side of a tile as a fraction of its cell, by intensity. */
    val tileFracs: FloatArray,
)

private class BellPose(
    val baseCx: Float,
    val baseRimY: Float,
    val rx: Float,
    val domeH: Float,
    val tiltCos: Float,
    val tiltSin: Float,
)

private class BellSpec(
    val pose: BellPose,
    val phaseOffset: Float,
    val tentacleMaxLen: Float,
    val spreadX: Float,
    val driftBiasX: Float,
    val tentacles: Array<TentacleSpec>,
) {
    // Where each tentacle crosses the row being drawn; reused so that drawing allocates nothing.
    val rowX = FloatArray(tentacles.size)
    val rowWidth = FloatArray(tentacles.size)
    val rowEnergy = FloatArray(tentacles.size)
}

private class HeroGrid(
    val w: Float,
    val h: Float,
    val cellPitch: Float,
    val cols: Int,
    val rows: Int,
    val startCol: Int,
    val endCol: Int = cols,
    val startRow: Int = 0,
    val endRow: Int = rows,
    val originX: Float = 0f,
    val originY: Float = 0f,
    val spanW: Float = w,
    val spanH: Float = h,
)

private class CachedHeroGlow(
    val center: Offset,
    val radius: Float,
    val brush: Brush,
)

private class CachedJellyfishScene(
    val grid: HeroGrid,
    val palette: TilePalette,
    val mainGlow: CachedHeroGlow,
    val companionGlow: CachedHeroGlow,
    val mainBell: BellSpec,
    val companionBell: BellSpec,
    val spores: Array<SporeSpec>,
)

private class DrawerSceneGeometry(
    val w: Float,
    val h: Float,
    val cellPitch: Float,
    val cols: Int,
    val rows: Int,
    val sideInsetPx: Float,
    val minHeightPx: Float,
    val fullAlphaHeightPx: Float,
    val maxSceneHeightPx: Float,
)

private class CachedDrawerJellyfish(
    val geometry: DrawerSceneGeometry,
    val palette: TilePalette,
    val spores: Array<SporeSpec>,
) {
    private var lastTopPx = Float.NaN
    private var lastAvailH = Float.NaN
    private var cachedScene: CachedJellyfishScene? = null

    fun sceneFor(topPx: Float, availH: Float): CachedJellyfishScene {
        val current = cachedScene
        if (current != null && abs(topPx - lastTopPx) <= 2f && abs(availH - lastAvailH) <= 2f) {
            return current
        }
        lastTopPx = topPx
        lastAvailH = availH
        val built = buildDrawerSceneForRegion(geometry, palette, spores, topPx, availH)
        cachedScene = built
        return built
    }
}

/** Long hair-thin tentacles around three thick oral arms, which are shorter and brighter. */
private val MainTentacles =
    arrayOf(
        TentacleSpec(-0.86f, 0.62f, 5.2f, 0.10f, 0.2f, 0.42f, 46f),
        TentacleSpec(-0.60f, 0.88f, 4.6f, 0.12f, 1.4f, 0.46f, 54f),
        TentacleSpec(-0.24f, 0.62f, 6.2f, 0.10f, 2.6f, 1.05f, 74f),
        TentacleSpec(0.06f, 0.74f, 5.6f, 0.11f, 0.7f, 1.15f, 80f),
        TentacleSpec(0.34f, 0.56f, 6.4f, 0.10f, 3.6f, 1.00f, 70f),
        TentacleSpec(0.62f, 1.00f, 4.3f, 0.12f, 2.2f, 0.46f, 54f),
        TentacleSpec(0.88f, 0.74f, 4.9f, 0.10f, 3.3f, 0.42f, 46f),
    )

private val CompanionTentacles =
    arrayOf(
        TentacleSpec(-0.74f, 0.70f, 4.8f, 0.14f, 1.2f, 0.42f, 46f),
        TentacleSpec(-0.12f, 0.66f, 5.6f, 0.12f, 2.4f, 0.85f, 70f),
        TentacleSpec(0.24f, 1.00f, 4.4f, 0.14f, 0.4f, 0.60f, 58f),
        TentacleSpec(0.76f, 0.80f, 4.9f, 0.12f, 1.9f, 0.42f, 46f),
    )

@Composable
private fun rememberAnimateFlag(): Boolean {
    val context = LocalContext.current
    val enabled = LocalBackdropAnimationsEnabled.current
    val systemAnimate = remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f
    }
    return enabled && systemAnimate
}

@Composable
private fun rememberAnimationStep(fps: Float, animate: Boolean): MutableLongState {
    val step = remember { mutableLongStateOf(0L) }
    if (animate) {
        LaunchedEffect(fps) {
            val baseStep = step.longValue
            val start = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    step.longValue = baseStep + ((now - start) * fps / 1e9).toLong()
                }
            }
        }
    }
    return step
}

private fun rampColorFor(
    texture: HalftoneJellyfishTexture,
    intensity: Int,
    maxIntensity: Float,
): Color {
    val ramp = texture.tileRamp
    if (ramp.isEmpty()) return Color.Transparent
    if (ramp.size == 1) return ramp[0]
    val span = (maxIntensity - RAMP_MIN_INTENSITY).coerceAtLeast(1f)
    val normalized = ((intensity - RAMP_MIN_INTENSITY) / span).coerceIn(0f, 1f)
    val scaled = normalized * (ramp.size - 1)
    val lo = scaled.toInt().coerceIn(0, ramp.lastIndex)
    val hi = (lo + 1).coerceAtMost(ramp.lastIndex)
    val base = lerp(ramp[lo], ramp[hi], scaled - lo)
    return if (texture.isDark && intensity >= DARK_SPECULAR_THRESHOLD) {
        val flare = ((intensity - DARK_SPECULAR_THRESHOLD) / 9f).coerceIn(0f, 1f)
        lerp(base, texture.numeralOnDarkTile, flare * 0.48f)
    } else {
        base
    }
}

private fun buildRampLookup(
    texture: HalftoneJellyfishTexture,
    maxIntensity: Float,
): Array<Color> = Array(INTENSITY_SLOTS) { i -> rampColorFor(texture, i, maxIntensity) }

private fun buildTileFracs(maxFrac: Float): FloatArray =
    FloatArray(INTENSITY_SLOTS) { i ->
        val growth = (i - MIN_VISIBLE_INTENSITY) / (TILE_FULL_INTENSITY - MIN_VISIBLE_INTENSITY)
        maxFrac * (TILE_MIN_SCALE + (1f - TILE_MIN_SCALE) * growth.coerceIn(0f, 1f))
    }

private fun buildNumeralLayouts(
    measurer: TextMeasurer,
    density: Density,
    tilePx: Float,
    scaleFrac: Float,
): Array<TextLayoutResult?> =
    with(density) {
        val style =
            TextStyle(
                fontFamily = MonoFontFamily,
                fontWeight = FontWeight.SemiBold,
                fontSize = (tilePx * scaleFrac).coerceAtLeast(2f).toSp(),
            )
        Array(INTENSITY_SLOTS) { i ->
            if (i < NUMERAL_MIN_INTENSITY) null
            else measurer.measure(i.toString(), style = style, maxLines = 1, softWrap = false)
        }
    }

private fun numeralTint(texture: HalftoneJellyfishTexture, intensity: Int): Color =
    if (texture.isDark) {
        if (intensity >= texture.numeralFlipAt) texture.numeralOnLightTile
        else texture.numeralOnDarkTile
    } else {
        if (intensity >= texture.numeralFlipAt) texture.numeralOnDarkTile
        else texture.numeralOnLightTile
    }

private fun DrawScope.drawHalftoneTile(
    cx: Float,
    cy: Float,
    cellPitch: Float,
    intensity: Int,
    palette: TilePalette,
    alpha: Float,
) {
    if (alpha <= 0.01f || intensity <= 0) return
    val clamped = intensity.coerceIn(0, MAX_INTENSITY)
    val color = palette.rampColors[clamped]
    val side = cellPitch * palette.tileFracs[clamped]
    val half = side * 0.5f
    drawRect(color, Offset(cx - half, cy - half), Size(side, side), alpha = alpha)
    val layout = palette.numerals[clamped] ?: return
    val tint = numeralTint(palette.texture, clamped)
    rotate(degrees = -90f, pivot = Offset(cx, cy)) {
        drawText(
            textLayoutResult = layout,
            color = tint,
            topLeft = Offset(cx - layout.size.width * 0.5f, cy - layout.size.height * 0.5f),
            alpha = alpha,
        )
    }
}

private fun buildMarginTiles(rows: Int): Array<MarginTile> {
    val tiles = ArrayList<MarginTile>(rows * 2)
    for (side in 0..1) {
        val rightSide = side == 1
        // Half a swell apart, so that one edge is quiet where the other is busy.
        val offset = if (rightSide) MARGIN_SWELL_ROWS * 0.5f else 0f
        for (row in 0 until rows) {
            val wave = 0.5f + 0.5f * cos((row + offset) / MARGIN_SWELL_ROWS * TWO_PI)
            val swell = (wave - MARGIN_SWELL_FLOOR) / (1f - MARGIN_SWELL_FLOOR)
            if (swell <= 0f) continue
            val group = (row / 6 + side * 3) % MARGIN_GROUP_COUNT
            val outer = MIN_VISIBLE_INTENSITY + (swell * 48f).toInt()
            tiles += MarginTile(0, row, rightSide, outer, group)
            if (swell > 0.45f && row % 2 == 0) {
                val inner = MIN_VISIBLE_INTENSITY + ((swell - 0.45f) * 13f).toInt()
                val clamped = inner.coerceAtMost(MARGIN_INNER_MAX_INTENSITY)
                tiles += MarginTile(1, row, rightSide, clamped, group)
            }
        }
    }
    return tiles.toTypedArray()
}

private fun marginWavePhase(timeSec: Float, row: Int, group: Int): Float =
    ((timeSec / MARGIN_CYCLE_SECONDS) - (row / MARGIN_WAVE_ROWS) - (group * 0.04f)) * TWO_PI

private fun updateMarginGroupAlphas(timeSec: Float, baseOpacity: Float, groupAlpha: FloatArray) {
    for (g in 0 until MARGIN_GROUP_COUNT) {
        val phase = ((timeSec / MARGIN_CYCLE_SECONDS) - (g.toFloat() / MARGIN_GROUP_COUNT)) * TWO_PI
        val wave = 0.5f + 0.5f * cos(phase)
        groupAlpha[g] = baseOpacity * (0.40f + 0.60f * wave)
    }
}

/**
 * [background] with faint swells of halftone tiles along both edges, tapering to nothing between
 * swells and toward the content. They stay inside the screen's side gutters, clear of text.
 */
@Composable
internal fun Modifier.halftoneJellyfishBackdrop(
    background: Color,
    texture: HalftoneJellyfishTexture,
): Modifier {
    val measurer = rememberTextMeasurer()
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(MARGIN_FPS, animate)
    val baseOpacity = if (texture.isDark) MARGIN_OPACITY_DARK else MARGIN_OPACITY_LIGHT
    return drawWithCache {
        val pitch = MARGIN_PITCH_DP.dp.toPx()
        val tilePx = pitch * MARGIN_TILE_FRAC
        val swayPx = MARGIN_SWAY_DP.dp.toPx()
        val fieldRows = (MARGIN_FIELD_HEIGHT_DP.dp.toPx() / pitch).toInt().coerceAtLeast(20)
        val tiles = buildMarginTiles(fieldRows)
        val palette =
            TilePalette(
                texture = texture,
                rampColors = buildRampLookup(texture, MARGIN_RAMP_MAX),
                numerals = buildNumeralLayouts(measurer, this, tilePx, MARGIN_NUMERAL_SCALE),
                tileFracs = buildTileFracs(MARGIN_TILE_FRAC),
            )
        val groupAlpha = FloatArray(MARGIN_GROUP_COUNT)
        val outerX = MARGIN_OUTER_X_DP.dp.toPx()
        val innerX = MARGIN_INNER_X_DP.dp.toPx()
        onDrawBehind {
            drawRect(background)
            val timeSec = step.longValue / MARGIN_FPS
            updateMarginGroupAlphas(timeSec, baseOpacity, groupAlpha)
            clipRect {
                val maxY = size.height
                for (i in tiles.indices) {
                    val tile = tiles[i]
                    val baseY = tile.row * pitch + pitch * 0.5f
                    if (baseY - pitch - swayPx > maxY) continue
                    val colShift = if (tile.rightSide) tile.col + 2 else tile.col
                    val dy = sin(marginWavePhase(timeSec, tile.row, colShift)) * swayPx
                    val inset = if (tile.col == 0) outerX else innerX
                    val cx = if (tile.rightSide) size.width - inset else inset
                    drawHalftoneTile(
                        cx = cx,
                        cy = baseY + dy,
                        cellPitch = pitch,
                        intensity = tile.intensity,
                        palette = palette,
                        alpha = groupAlpha[tile.group],
                    )
                }
            }
        }
    }
}

private fun buildHeroSpores(): Array<SporeSpec> {
    val random = Random(HERO_SEED)
    return Array(HERO_SPORE_COUNT) {
        SporeSpec(
            xFrac = 0.64f + random.nextFloat() * 0.33f,
            yFrac = 0.08f + random.nextFloat() * 0.84f,
            intensity = random.nextInt(11, 24),
            phase = random.nextFloat() * TWO_PI,
            speed = 0.7f + random.nextFloat() * 0.7f,
            ampCells = 0.30f + random.nextFloat() * 0.45f,
        )
    }
}

private fun buildHeroGlow(color: Color, center: Offset, radius: Float): CachedHeroGlow {
    val safeRadius = radius.coerceAtLeast(1f)
    return CachedHeroGlow(
        center = center,
        radius = safeRadius,
        brush = Brush.radialGradient(listOf(color, Color.Transparent), center, safeRadius),
    )
}

/** The larger jellyfish, swimming up and to the left with its rim centered on ([cx], [rimY]). */
private fun buildMainBell(cx: Float, rimY: Float, sceneH: Float, radius: Float): BellSpec =
    BellSpec(
        pose =
            BellPose(
                baseCx = cx,
                baseRimY = rimY,
                rx = radius,
                domeH = radius * 1.09f,
                tiltCos = cos(MAIN_TILT),
                tiltSin = sin(MAIN_TILT),
            ),
        phaseOffset = 0f,
        tentacleMaxLen = sceneH * 0.56f,
        spreadX = radius * 0.2f,
        driftBiasX = radius * 1.08f,
        tentacles = MainTentacles,
    )

/** The smaller jellyfish that follows [buildMainBell]'s. */
private fun buildCompanionBell(cx: Float, rimY: Float, sceneH: Float, radius: Float): BellSpec =
    BellSpec(
        pose =
            BellPose(
                baseCx = cx,
                baseRimY = rimY,
                rx = radius,
                domeH = radius * 1.12f,
                tiltCos = cos(COMPANION_TILT),
                tiltSin = sin(COMPANION_TILT),
            ),
        phaseOffset = 1.7f,
        tentacleMaxLen = sceneH * 0.36f,
        spreadX = radius * 0.15f,
        driftBiasX = radius * 1.15f,
        tentacles = CompanionTentacles,
    )

private fun buildCachedHalftoneHero(
    w: Float,
    h: Float,
    texture: HalftoneJellyfishTexture,
): CachedJellyfishScene {
    val rows = HERO_GRID_ROWS
    val cellPitch = (h / rows).coerceAtLeast(4f)
    val grid =
        HeroGrid(
            w = w,
            h = h,
            cellPitch = cellPitch,
            cols = (w / cellPitch).toInt() + 1,
            rows = rows,
            startCol = ((w * HERO_MIN_X_FRAC) / cellPitch).toInt().coerceAtLeast(0),
        )
    val mainRx = min(h * 0.255f, w * 0.115f)
    val mainCx = w * 0.745f
    val compRx = mainRx * 0.51f
    val compCx = w * 0.915f
    val palette =
        TilePalette(
            texture = texture,
            rampColors = buildRampLookup(texture, RAMP_MAX_INTENSITY),
            // The hero's cells are too small for a legible numeral.
            numerals = arrayOfNulls(INTENSITY_SLOTS),
            tileFracs = buildTileFracs(HERO_TILE_FRAC),
        )
    return CachedJellyfishScene(
        grid = grid,
        palette = palette,
        mainGlow = buildHeroGlow(texture.glow, Offset(mainCx, h * 0.42f), h * 0.78f),
        companionGlow = buildHeroGlow(texture.glow, Offset(compCx, h * 0.32f), h * 0.42f),
        mainBell = buildMainBell(mainCx, h * 0.40f, h, mainRx),
        companionBell = buildCompanionBell(compCx, h * 0.25f, h, compRx),
        spores = buildHeroSpores(),
    )
}

private fun buildDrawerSpores(): Array<SporeSpec> {
    val random = Random(DRAWER_SEED)
    return Array(DRAWER_SPORE_COUNT) {
        SporeSpec(
            xFrac = 0.06f + random.nextFloat() * 0.88f,
            yFrac = 0.06f + random.nextFloat() * 0.88f,
            intensity = random.nextInt(11, 27),
            phase = random.nextFloat() * TWO_PI,
            speed = 0.7f + random.nextFloat() * 0.7f,
            ampCells = 0.28f + random.nextFloat() * 0.42f,
        )
    }
}

private fun buildDrawerGrid(
    geometry: DrawerSceneGeometry,
    clearW: Float,
    sceneTop: Float,
    sceneH: Float,
): HeroGrid {
    val sceneLeft = geometry.sideInsetPx
    val sceneRight = geometry.w - geometry.sideInsetPx
    val cellPitch = geometry.cellPitch
    return HeroGrid(
        w = geometry.w,
        h = geometry.h,
        cellPitch = cellPitch,
        cols = geometry.cols,
        rows = geometry.rows,
        startCol = (sceneLeft / cellPitch).toInt().coerceIn(0, geometry.cols),
        endCol = ((sceneRight / cellPitch).toInt() + 1).coerceIn(0, geometry.cols),
        startRow = (sceneTop / cellPitch).toInt().coerceIn(0, geometry.rows),
        endRow = (((sceneTop + sceneH) / cellPitch).toInt() + 1).coerceIn(0, geometry.rows),
        originX = sceneLeft,
        originY = sceneTop,
        spanW = clearW,
        spanH = sceneH,
    )
}

private fun buildDrawerSceneForRegion(
    geometry: DrawerSceneGeometry,
    palette: TilePalette,
    spores: Array<SporeSpec>,
    topPx: Float,
    availH: Float,
): CachedJellyfishScene {
    val clearW = (geometry.w - geometry.sideInsetPx * 2f).coerceAtLeast(geometry.cellPitch * 4f)
    val sceneH =
        min(availH, min(geometry.maxSceneHeightPx, clearW * DRAWER_SCENE_HEIGHT_WIDTH_RATIO))
            .coerceAtLeast(geometry.cellPitch * 4f)
    val sceneTop = topPx + (availH - sceneH) * 0.5f
    val mainRx = min(sceneH * 0.235f, clearW * 0.24f)
    val mainCx = geometry.sideInsetPx + clearW * 0.40f
    val compRx = mainRx * 0.50f
    val compCx = mainCx + mainRx * 1.70f
    val glow = palette.texture.glow
    return CachedJellyfishScene(
        grid = buildDrawerGrid(geometry, clearW, sceneTop, sceneH),
        palette = palette,
        // Both glows fade out before the edges of the artwork, which would otherwise cut them off.
        mainGlow =
            buildHeroGlow(
                glow,
                Offset(mainCx, sceneTop + sceneH * 0.44f),
                min(sceneH * 0.44f, mainCx),
            ),
        companionGlow =
            buildHeroGlow(
                glow,
                Offset(compCx, sceneTop + sceneH * 0.28f),
                min(sceneH * 0.28f, geometry.w - compCx),
            ),
        mainBell = buildMainBell(mainCx, sceneTop + sceneH * 0.37f, sceneH, mainRx),
        companionBell = buildCompanionBell(compCx, sceneTop + sceneH * 0.24f, sceneH, compRx),
        spores = spores,
    )
}

/**
 * How much of a cell lies inside an edge that is [distancePx] away, so that outlines are drawn with
 * smaller tiles instead of steps.
 */
private fun edgeCoverage(distancePx: Float, cellPitch: Float): Float =
    (distancePx / cellPitch + 0.55f).coerceIn(0f, 1f)

private fun bellIntensityAt(
    x: Float,
    y: Float,
    bell: BellSpec,
    pulse: Float,
    cellPitch: Float,
): Float {
    val pose = bell.pose
    val pulseRx = (pose.rx * (1f + 0.05f * pulse)).coerceAtLeast(1f)
    val pulseDomeH = (pose.domeH * (1f - 0.045f * pulse)).coerceAtLeast(1f)
    val rxRaw = x - pose.baseCx
    val ryRaw = y - (pose.baseRimY - pulse * pose.domeH * 0.09f)
    // u = 0 at bell rim, u = 1 at crown apex; the scalloped hem hangs slightly below u = 0.
    val dx = (rxRaw * pose.tiltCos + ryRaw * pose.tiltSin) / pulseRx
    val u = (rxRaw * pose.tiltSin - ryRaw * pose.tiltCos) / pulseDomeH
    if (u < -0.3f || u > 1.15f || abs(dx) > 1.2f) return 0f
    val height = u.coerceIn(0f, 1f)
    // A full, rounded dome whose hem curls inward below the rim.
    val halfWidth =
        if (u < 0f) 1f + 1.5f * u
        else sqrt((1f - height * height * (0.55f + 0.45f * height)).coerceAtLeast(0f))
    var coverage = edgeCoverage((halfWidth - abs(dx)) * pulseRx, cellPitch)
    if (u > 0.8f) coverage = min(coverage, edgeCoverage((1f - u) * pulseDomeH, cellPitch))
    if (u < 0f) {
        val hemEdge = -0.13f - 0.07f * cos(dx * 3.5f * PI.toFloat())
        coverage = min(coverage, edgeCoverage((u - hemEdge) * pulseDomeH, cellPitch))
    }
    if (coverage <= 0f) return 0f
    val edge = (abs(dx) / halfWidth.coerceAtLeast(0.05f)).coerceAtMost(1f)
    val edgeSquared = edge * edge
    val ribWave = 0.5f + 0.5f * cos(edge * 3.5f * PI.toFloat())
    val body = 30f + 16f * height
    val ribs = 20f * ribWave * ribWave * (1f - height * height)
    val rimLight = 26f * edgeSquared * edgeSquared * (1f - 0.4f * height)
    val hem = 30f * (1f - abs(u + 0.02f) / 0.16f).coerceAtLeast(0f)
    val highlight = 46f * (1f - hypot((dx + 0.30f) * 1.7f, (u - 0.66f) * 2.1f)).coerceAtLeast(0f)
    return (body + ribs + rimLight + hem + highlight) * coverage
}

/** Finds where [bell]'s tentacles cross the row at [y]; a crossing without energy is none. */
private fun updateTentaclesForRow(y: Float, bell: BellSpec, pulse: Float, omegaT: Float) {
    val pose = bell.pose
    val rimY = pose.baseRimY - pulse * pose.domeH * 0.09f
    val pulseRx = pose.rx * (1f + 0.05f * pulse)
    for (k in bell.tentacles.indices) {
        val spec = bell.tentacles[k]
        val anchor = spec.anchorU * pulseRx * 0.86f
        val anchorY = rimY + anchor * pose.tiltSin + pose.domeH * 0.04f
        // Along this tentacle: q runs from 0 at the rim to 1 at its own tip.
        val q = (y - anchorY) / (bell.tentacleMaxLen * spec.lengthNorm).coerceAtLeast(1f)
        if (q < 0f || q > 1f) {
            bell.rowEnergy[k] = 0f
            continue
        }
        val s = q * spec.lengthNorm
        // The sway is held still at the rim, where the tentacle is attached.
        val phase = spec.phase - omegaT
        val sway = sin(s * spec.freq + phase) - sin(phase) * (1f - q * 3f).coerceAtLeast(0f)
        bell.rowX[k] =
            pose.baseCx +
                anchor * pose.tiltCos +
                spec.anchorU * s * bell.spreadX +
                bell.driftBiasX * s * s +
                sway * pose.rx * spec.ampFrac * (0.25f + 0.95f * q)
        bell.rowWidth[k] = spec.widthCells * (1f - 0.55f * q) + 0.85f
        bell.rowEnergy[k] = spec.energy * (1f - 0.62f * q)
    }
}

private fun tentacleIntensityAt(x: Float, bell: BellSpec, cellPitch: Float): Float {
    var best = 0f
    for (k in bell.tentacles.indices) {
        val energy = bell.rowEnergy[k]
        if (energy <= best) continue
        val coverage = bell.rowWidth[k] - abs(x - bell.rowX[k]) / cellPitch
        if (coverage > 0f) best = maxOf(best, energy * coverage.coerceAtMost(1f))
    }
    return best
}

private fun DrawScope.drawHeroSpores(
    scene: CachedJellyfishScene,
    omegaT: Float,
    alphaScale: Float,
) {
    val grid = scene.grid
    for (i in scene.spores.indices) {
        val spore = scene.spores[i]
        val col = ((grid.originX + spore.xFrac * grid.spanW) / grid.cellPitch).toInt()
        val cx = (col + 0.5f) * grid.cellPitch
        val baseY = grid.originY + spore.yFrac * grid.spanH
        val dy = sin(omegaT * spore.speed + spore.phase) * spore.ampCells * grid.cellPitch
        val alpha =
            alphaScale * (0.48f + 0.34f * (0.5f + 0.5f * cos(omegaT * spore.speed + spore.phase)))
        drawHalftoneTile(cx, baseY + dy, grid.cellPitch, spore.intensity, scene.palette, alpha)
    }
}

private fun DrawScope.drawJellyfishScene(
    scene: CachedJellyfishScene,
    timeSec: Float,
    alpha: Float,
) {
    val grid = scene.grid
    val omegaT = (timeSec / HERO_CYCLE_SECONDS) * TWO_PI
    val mainPulse = sin(omegaT)
    val companionOmegaT = omegaT + scene.companionBell.phaseOffset
    val compPulse = sin(companionOmegaT)
    clipRect {
        drawCircle(
            scene.mainGlow.brush,
            scene.mainGlow.radius,
            scene.mainGlow.center,
            alpha = alpha,
        )
        drawCircle(
            scene.companionGlow.brush,
            scene.companionGlow.radius,
            scene.companionGlow.center,
            alpha = alpha,
        )
        drawHeroSpores(scene, omegaT, alpha)
        for (row in grid.startRow until grid.endRow) {
            val cy = (row + 0.5f) * grid.cellPitch
            updateTentaclesForRow(cy, scene.mainBell, mainPulse, omegaT)
            updateTentaclesForRow(cy, scene.companionBell, compPulse, companionOmegaT)
            for (col in grid.startCol until grid.endCol) {
                val cx = (col + 0.5f) * grid.cellPitch
                val bellMain = bellIntensityAt(cx, cy, scene.mainBell, mainPulse, grid.cellPitch)
                val bellComp =
                    bellIntensityAt(cx, cy, scene.companionBell, compPulse, grid.cellPitch)
                val tentMain = tentacleIntensityAt(cx, scene.mainBell, grid.cellPitch)
                val tentComp = tentacleIntensityAt(cx, scene.companionBell, grid.cellPitch)
                val intensity = maxOf(bellMain, bellComp, tentMain, tentComp).toInt()
                if (intensity >= MIN_VISIBLE_INTENSITY) {
                    drawHalftoneTile(cx, cy, grid.cellPitch, intensity, scene.palette, alpha)
                }
            }
        }
    }
}

/**
 * Animated dual-jellyfish halftone scene rendered inside the Connect hero card: bioluminescent
 * radial glow, scalloped ribbed bell domes, flowing sinusoidal tentacles, and floating halftone
 * spore squares, all aligned to a uniform square grid. Only the draw phase reads the frame clock;
 * animation pauses when system animator scale is 0.
 */
@Composable
internal fun HalftoneJellyfishHeroScene(
    texture: HalftoneJellyfishTexture,
    modifier: Modifier = Modifier,
) {
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(HERO_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val hero = buildCachedHalftoneHero(size.width, size.height, texture)
            onDrawBehind {
                drawRect(texture.heroBackground)
                drawJellyfishScene(hero, step.longValue / HERO_FPS, alpha = 1f)
            }
        },
    )
}

/**
 * Animated dual-jellyfish halftone scene rendered on a transparent background inside the open
 * whitespace of the tabs drawer. Fits between the halftone swells of the screen edges, tracks
 * [availableTopOffsetPx] in the draw phase with zero recomposition, and fades out when the tab list
 * fills the drawer.
 */
@Composable
internal fun HalftoneJellyfishDrawerScene(
    texture: HalftoneJellyfishTexture,
    modifier: Modifier = Modifier,
    availableTopOffsetPx: () -> Float = { 0f },
) {
    val measurer = rememberTextMeasurer()
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(HERO_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val sideInsetPx = DRAWER_SIDE_INSET_DP.dp.toPx()
            val minHeightPx = DRAWER_MIN_HEIGHT_DP.dp.toPx()
            val fullAlphaHeightPx = DRAWER_FULL_ALPHA_HEIGHT_DP.dp.toPx()
            val maxSceneHeightPx = DRAWER_MAX_SCENE_HEIGHT_DP.dp.toPx()
            val clearW = (size.width - sideInsetPx * 2f).coerceAtLeast(1f)
            val referenceSpan = min(clearW * 0.94f, maxSceneHeightPx)
            val cellPitch =
                (referenceSpan / DRAWER_GRID_ROWS).coerceIn(
                    DRAWER_MIN_CELL_DP.dp.toPx(),
                    DRAWER_MAX_CELL_DP.dp.toPx(),
                )
            val geometry =
                DrawerSceneGeometry(
                    w = size.width,
                    h = size.height,
                    cellPitch = cellPitch,
                    cols = (size.width / cellPitch).toInt() + 1,
                    rows = (size.height / cellPitch).toInt() + 1,
                    sideInsetPx = sideInsetPx,
                    minHeightPx = minHeightPx,
                    fullAlphaHeightPx = fullAlphaHeightPx,
                    maxSceneHeightPx = maxSceneHeightPx,
                )
            val palette =
                TilePalette(
                    texture = texture,
                    rampColors = buildRampLookup(texture, RAMP_MAX_INTENSITY),
                    numerals =
                        buildNumeralLayouts(
                            measurer,
                            this,
                            cellPitch * HERO_TILE_FRAC,
                            HERO_NUMERAL_SCALE,
                        ),
                    tileFracs = buildTileFracs(HERO_TILE_FRAC),
                )
            val drawer = CachedDrawerJellyfish(geometry, palette, buildDrawerSpores())
            onDrawBehind {
                val topPx = availableTopOffsetPx().coerceIn(0f, size.height)
                val availH = size.height - topPx
                if (availH < minHeightPx) return@onDrawBehind
                val fadeSpan = (fullAlphaHeightPx - minHeightPx).coerceAtLeast(1f)
                val alpha = ((availH - minHeightPx) / fadeSpan).coerceIn(0f, 1f)
                val scene = drawer.sceneFor(topPx, availH)
                drawJellyfishScene(scene, step.longValue / HERO_FPS, alpha)
            }
        },
    )
}

private fun Density.buildBarPixels(
    width: Float,
    height: Float,
    trim: HalftoneTrim,
): Array<HalftonePixel> {
    val ruleH = 1.dp.toPx()
    val baseY = height - ruleH
    if (trim.subtle) {
        val sq = 2.dp.toPx()
        val gap = 1.5.dp.toPx()
        val pad = 8.dp.toPx()
        return arrayOf(
            HalftonePixel(
                Offset(width - pad - sq, pad),
                Size(sq, sq),
                trim.accent.copy(alpha = 0.65f),
            ),
            HalftonePixel(
                Offset(width - pad - sq * 2f - gap, pad),
                Size(sq, sq),
                trim.secondary.copy(alpha = 0.42f),
            ),
        )
    }
    val pitch = 6.dp.toPx()
    val count = (width / pitch).toInt().coerceAtLeast(1)
    val pixels = ArrayList<HalftonePixel>(count)
    for (i in 0 until count) {
        // Largest at both ends, shrinking to nothing before the middle.
        val edgeWeight = (abs((i + 0.5f) / count - 0.5f) * 2f - 0.36f) / 0.64f
        if (edgeWeight <= 0f) continue
        val side = (1f + 2.2f * edgeWeight).dp.toPx()
        val x = i * pitch + (pitch - side) * 0.5f
        val y = baseY - side - 1.dp.toPx()
        val baseColor = if (i % 2 == 0) trim.accent else trim.secondary
        val alpha = 0.20f + 0.55f * edgeWeight
        pixels += HalftonePixel(Offset(x, y), Size(side, side), baseColor.copy(alpha = alpha))
    }
    return pixels.toTypedArray()
}

/**
 * Draws a crisp 1dp bottom divider rule accented by square halftone pixels along title bars, or a
 * quiet corner-pixel variant when [HalftoneTrim.subtle] is true for panel headers.
 */
internal fun Modifier.halftoneBar(trim: HalftoneTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val ruleStroke = 1.dp.toPx()
    val ruleY = h - ruleStroke * 0.5f
    val ruleColor = if (trim.subtle) trim.divider.copy(alpha = 0.72f) else trim.divider
    val pixels = buildBarPixels(w, h, trim)
    onDrawWithContent {
        drawContent()
        drawLine(ruleColor, Offset(0f, ruleY), Offset(w, ruleY), strokeWidth = ruleStroke)
        for (i in pixels.indices) {
            val pixel = pixels[i]
            drawRect(pixel.color, pixel.topLeft, pixel.size)
        }
    }
}

private fun Density.buildCardCornerPixels(
    w: Float,
    h: Float,
    inset: Float,
    cornerPx: Float,
    color: Color,
): Array<HalftonePixel> {
    val sq = 2.2f.dp.toPx()
    val step = sq + 1.2.dp.toPx()
    val edgeOffset = (cornerPx * 0.78f).coerceAtLeast(3.dp.toPx())
    val hi = color.copy(alpha = (color.alpha * 1.15f).coerceAtMost(0.92f))
    val lo = color.copy(alpha = (color.alpha * 0.65f).coerceAtMost(0.65f))
    val list = ArrayList<HalftonePixel>(6)
    // Top-left accent pair
    list += HalftonePixel(Offset(inset + edgeOffset, inset + 2.dp.toPx()), Size(sq, sq), hi)
    list += HalftonePixel(Offset(inset + edgeOffset + step, inset + 2.dp.toPx()), Size(sq, sq), lo)
    // Bottom-right accent pair
    list +=
        HalftonePixel(
            Offset(w - inset - edgeOffset - sq, h - inset - 2.dp.toPx() - sq),
            Size(sq, sq),
            hi,
        )
    list +=
        HalftonePixel(
            Offset(w - inset - edgeOffset - sq - step, h - inset - 2.dp.toPx() - sq),
            Size(sq, sq),
            lo,
        )
    // Top-right and bottom-left single anchor squares
    val right = w - inset - edgeOffset - sq
    val bottom = h - inset - 2.dp.toPx() - sq
    list += HalftonePixel(Offset(right, inset + 2.dp.toPx()), Size(sq, sq), lo)
    list += HalftonePixel(Offset(inset + edgeOffset, bottom), Size(sq, sq), lo)
    return list.toTypedArray()
}

/**
 * Draws a crisp rounded-rect border in [HalftoneJellyfishTexture.border]. When [strong] is true it
 * is in [HalftoneJellyfishTexture.borderStrong] and has halftone square-pixel corner accents, which
 * ordinary cards go without because repeated specks read as dust.
 */
internal fun Modifier.halftoneCardFrame(
    cornerRadius: Dp,
    texture: HalftoneJellyfishTexture,
    strong: Boolean = false,
): Modifier = drawWithCache {
    val strokePx = (if (strong) 1.25f else 1f).dp.toPx()
    val stroke = Stroke(strokePx)
    val borderColor = if (strong) texture.borderStrong else texture.border
    val inset = strokePx * 0.5f
    val rectTopLeft = Offset(inset, inset)
    val rectSize =
        Size((size.width - strokePx).coerceAtLeast(0f), (size.height - strokePx).coerceAtLeast(0f))
    val cornerPx = cornerRadius.toPx().coerceAtMost(size.minDimension * 0.5f)
    val radius = CornerRadius(cornerPx)
    val accents =
        if (strong) buildCardCornerPixels(size.width, size.height, inset, cornerPx, borderColor)
        else emptyArray()
    onDrawWithContent {
        drawContent()
        drawRoundRect(borderColor, rectTopLeft, rectSize, radius, style = stroke)
        for (i in accents.indices) {
            val pixel = accents[i]
            drawRect(pixel.color, pixel.topLeft, pixel.size)
        }
    }
}
