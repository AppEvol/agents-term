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
 * artem-kaseka/halftone-nature-theme aesthetic: narrow edge-anchored 3-column halftone numeral
 * strips drifting in calm staggered waves, a glowing dual-jellyfish hero rendered on a uniform
 * square halftone grid with rotated -90° JetBrains Mono luminance numerals, square-pixel bar trim,
 * and corner-accented card frames. All static ramps, layouts, and buffers are cached inside
 * drawWithCache so the 24fps draw-phase animations allocate zero objects and start
 * deterministically at t = 0f for golden tests.
 */

private const val TWO_PI = (2.0 * PI).toFloat()
private const val RAMP_MIN_INTENSITY = 12f
private const val RAMP_MAX_INTENSITY = 92f
private const val MARGIN_RAMP_MAX = 82f
private const val DARK_SPECULAR_THRESHOLD = 90
private const val SMALL_TILE_THRESHOLD = 19
private const val NUMERAL_MIN_INTENSITY = 19
private const val MAX_INTENSITY = 99
private const val INTENSITY_SLOTS = 100

private const val MARGIN_PITCH_DP = 11f
private const val MARGIN_TILE_FRAC = 0.88f
private const val MARGIN_FIELD_HEIGHT_DP = 960f
private const val MARGIN_GROUP_COUNT = 6
private const val MARGIN_WAVE_ROWS = 28f
private const val MARGIN_CYCLE_SECONDS = 4.8f
private const val MARGIN_SWAY_DP = 4.0f
private const val MARGIN_FPS = 24f
private const val MARGIN_OPACITY_DARK = 0.56f
private const val MARGIN_OPACITY_LIGHT = 0.46f
private const val MARGIN_NUMERAL_SCALE = 0.45f
private const val MARGIN_SEED = 7071

private const val HERO_GRID_ROWS = 28
private const val HERO_TILE_FRAC = 0.89f
private const val HERO_FPS = 24f
private const val HERO_CYCLE_SECONDS = 4.4f
private const val HERO_MIN_X_FRAC = 0.50f
private const val HERO_NUMERAL_SCALE = 0.46f
private const val HERO_SPORE_COUNT = 24
private const val HERO_SEED = 4242

private const val DRAWER_GRID_ROWS = 28
private const val DRAWER_MIN_CELL_DP = 5.5f
private const val DRAWER_MAX_CELL_DP = 8.6f
private const val DRAWER_SIDE_INSET_DP = 20f
private const val DRAWER_MIN_HEIGHT_DP = 96f
private const val DRAWER_FULL_ALPHA_HEIGHT_DP = 136f
private const val DRAWER_MAX_SCENE_HEIGHT_DP = 290f
private const val DRAWER_SCENE_HEIGHT_WIDTH_RATIO = 1.15f
private const val DRAWER_SPORE_COUNT = 22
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
    val speed: Float,
    val phase: Float,
    val widthCells: Float,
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
    val tileFrac: Float,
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
    val intensityScale: Float,
    val tentacleMaxLen: Float,
    val spreadX: Float,
    val driftBiasX: Float,
    val tentacles: Array<TentacleSpec>,
    val tentacleX: FloatArray,
)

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

private val MainTentacles =
    arrayOf(
        TentacleSpec(-0.80f, 0.58f, 5.0f, 0.14f, 1.0f, 0.2f, 0.52f),
        TentacleSpec(-0.42f, 0.92f, 4.4f, 0.15f, 1.0f, 1.4f, 0.68f),
        TentacleSpec(-0.02f, 1.00f, 4.1f, 0.13f, 1.0f, 2.5f, 0.72f),
        TentacleSpec(0.36f, 0.84f, 4.7f, 0.15f, 1.0f, 0.9f, 0.64f),
        TentacleSpec(0.76f, 0.64f, 5.3f, 0.13f, 1.0f, 3.0f, 0.50f),
    )

private val CompanionTentacles =
    arrayOf(
        TentacleSpec(-0.56f, 0.72f, 4.6f, 0.16f, 1.0f, 1.2f, 0.50f),
        TentacleSpec(0.04f, 1.00f, 4.1f, 0.18f, 1.0f, 2.4f, 0.58f),
        TentacleSpec(0.60f, 0.66f, 4.9f, 0.14f, 1.0f, 0.5f, 0.48f),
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
    if (clamped < SMALL_TILE_THRESHOLD) {
        val frac = 0.32f + 0.40f * (clamped / SMALL_TILE_THRESHOLD.toFloat())
        val side = cellPitch * frac
        drawRect(color, Offset(cx - side * 0.5f, cy - side * 0.5f), Size(side, side), alpha = alpha)
        return
    }
    val side = cellPitch * palette.tileFrac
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

private fun buildMarginTilesForSide(
    rows: Int,
    rightSide: Boolean,
    random: Random,
): List<MarginTile> {
    val sideOffset = if (rightSide) 2.1f else 0f
    val groupOffset = if (rightSide) 3 else 0
    val tiles = ArrayList<MarginTile>(rows * 2)
    var innerRun = 0
    for (row in 0 until rows) {
        val groupOuter = ((row / 6) + groupOffset) % MARGIN_GROUP_COUNT
        val outerWave = 56f + 24f * sin(row * 0.24f + sideOffset)
        tiles += MarginTile(0, row, rightSide, outerWave.toInt().coerceIn(22, 82), groupOuter)

        val groupMid = ((row / 6) + 1 + groupOffset) % MARGIN_GROUP_COUNT
        val midWave = 21f + 12f * sin(row * 0.29f + sideOffset + 1.8f)
        tiles += MarginTile(1, row, rightSide, midWave.toInt().coerceIn(9, 34), groupMid)

        if (innerRun > 0) {
            innerRun--
            val intensity =
                if (random.nextFloat() < 0.65f) random.nextInt(21, 47) else random.nextInt(10, 18)
            val groupInner = ((row / 6) + 2 + groupOffset) % MARGIN_GROUP_COUNT
            tiles += MarginTile(2, row, rightSide, intensity, groupInner)
        } else if (random.nextFloat() < 0.14f) {
            innerRun = random.nextInt(1, 4)
            val groupInner = ((row / 6) + 2 + groupOffset) % MARGIN_GROUP_COUNT
            tiles += MarginTile(2, row, rightSide, random.nextInt(12, 46), groupInner)
        }
    }
    return tiles
}

private fun buildMarginTiles(rows: Int): Array<MarginTile> {
    val random = Random(MARGIN_SEED)
    val left = buildMarginTilesForSide(rows, rightSide = false, random = random)
    val right = buildMarginTilesForSide(rows, rightSide = true, random = random)
    return (left + right).toTypedArray()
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
 * [background] framed by left and right 3-column halftone numeral strips drifting in calm staggered
 * vertical waves, keeping the center chat reading column clean and unobstructed.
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
                tileFrac = MARGIN_TILE_FRAC,
            )
        val groupAlpha = FloatArray(MARGIN_GROUP_COUNT)
        val edgePad = 1.dp.toPx()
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
                    val cx =
                        if (tile.rightSide) size.width - edgePad - (tile.col + 0.5f) * pitch
                        else edgePad + (tile.col + 0.5f) * pitch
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
    return Array(HERO_SPORE_COUNT) { i ->
        val sparseLeft = i < 4
        val xFrac =
            if (sparseLeft) 0.52f + random.nextFloat() * 0.08f
            else 0.58f + random.nextFloat() * 0.39f
        SporeSpec(
            xFrac = xFrac,
            yFrac = 0.06f + random.nextFloat() * 0.88f,
            intensity = if (sparseLeft) random.nextInt(10, 18) else random.nextInt(11, 28),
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

private fun buildMainBell(h: Float, cx: Float, rx: Float, domeH: Float): BellSpec =
    BellSpec(
        pose =
            BellPose(
                baseCx = cx,
                baseRimY = h * 0.34f,
                rx = rx,
                domeH = domeH,
                tiltCos = 1f,
                tiltSin = 0f,
            ),
        phaseOffset = 0f,
        intensityScale = 1f,
        tentacleMaxLen = h * 0.60f,
        spreadX = rx * 0.14f,
        driftBiasX = 0f,
        tentacles = MainTentacles,
        tentacleX = FloatArray(MainTentacles.size),
    )

private fun buildCompanionBell(h: Float, cx: Float, rx: Float, domeH: Float): BellSpec {
    val tilt = -0.24f
    return BellSpec(
        pose =
            BellPose(
                baseCx = cx,
                baseRimY = h * 0.29f,
                rx = rx,
                domeH = domeH,
                tiltCos = cos(tilt),
                tiltSin = sin(tilt),
            ),
        phaseOffset = 1.7f,
        intensityScale = 0.96f,
        tentacleMaxLen = h * 0.46f,
        spreadX = -rx * 0.25f,
        driftBiasX = -rx * 1.15f,
        tentacles = CompanionTentacles,
        tentacleX = FloatArray(CompanionTentacles.size),
    )
}

private fun buildCachedHalftoneHero(
    w: Float,
    h: Float,
    texture: HalftoneJellyfishTexture,
    measurer: TextMeasurer,
    density: Density,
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
    val mainRx = min(h * 0.275f, w * 0.125f)
    val mainDomeH = h * 0.25f
    val mainCx = w * 0.71f
    val compRx = mainRx * 0.56f
    val compCx = (mainCx + mainRx * 1.88f).coerceAtMost(w - compRx * 1.35f)
    val palette =
        TilePalette(
            texture = texture,
            rampColors = buildRampLookup(texture, RAMP_MAX_INTENSITY),
            numerals =
                buildNumeralLayouts(
                    measurer,
                    density,
                    cellPitch * HERO_TILE_FRAC,
                    HERO_NUMERAL_SCALE,
                ),
            tileFrac = HERO_TILE_FRAC,
        )
    return CachedJellyfishScene(
        grid = grid,
        palette = palette,
        mainGlow = buildHeroGlow(texture.glow, Offset(mainCx, h * 0.42f), h * 0.78f),
        companionGlow = buildHeroGlow(texture.glow, Offset(compCx, h * 0.32f), h * 0.42f),
        mainBell = buildMainBell(h, mainCx, mainRx, mainDomeH),
        companionBell = buildCompanionBell(h, compCx, compRx, mainDomeH * 0.56f),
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

private fun buildDrawerBell(
    pose: BellPose,
    phaseOffset: Float,
    intensityScale: Float,
    tentacleMaxLen: Float,
    spreadX: Float,
    driftBiasX: Float,
    tentacles: Array<TentacleSpec>,
): BellSpec =
    BellSpec(
        pose = pose,
        phaseOffset = phaseOffset,
        intensityScale = intensityScale,
        tentacleMaxLen = tentacleMaxLen,
        spreadX = spreadX,
        driftBiasX = driftBiasX,
        tentacles = tentacles,
        tentacleX = FloatArray(tentacles.size),
    )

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
    val sceneRight = geometry.w - geometry.sideInsetPx
    val mainRx = min(sceneH * 0.22f, clearW * 0.205f)
    val mainDomeH = mainRx * 0.94f
    val mainCx = geometry.w * 0.5f - mainRx * 0.58f
    val compRx = mainRx * 0.56f
    val compCx = (mainCx + mainRx * 1.78f).coerceAtMost(sceneRight - compRx * 1.15f)
    val compTilt = -0.24f
    val glow = palette.texture.glow
    return CachedJellyfishScene(
        grid = buildDrawerGrid(geometry, clearW, sceneTop, sceneH),
        palette = palette,
        mainGlow = buildHeroGlow(glow, Offset(mainCx, sceneTop + sceneH * 0.44f), sceneH * 0.62f),
        companionGlow =
            buildHeroGlow(glow, Offset(compCx, sceneTop + sceneH * 0.33f), sceneH * 0.36f),
        mainBell =
            buildDrawerBell(
                BellPose(mainCx, sceneTop + sceneH * 0.35f, mainRx, mainDomeH, 1f, 0f),
                phaseOffset = 0f,
                intensityScale = 1f,
                tentacleMaxLen = sceneH * 0.56f,
                spreadX = mainRx * 0.14f,
                driftBiasX = 0f,
                tentacles = MainTentacles,
            ),
        companionBell =
            buildDrawerBell(
                BellPose(
                    compCx,
                    sceneTop + sceneH * 0.28f,
                    compRx,
                    mainDomeH * 0.56f,
                    cos(compTilt),
                    sin(compTilt),
                ),
                phaseOffset = 1.7f,
                intensityScale = 0.96f,
                tentacleMaxLen = sceneH * 0.44f,
                spreadX = -compRx * 0.25f,
                driftBiasX = -compRx * 1.15f,
                tentacles = CompanionTentacles,
            ),
        spores = spores,
    )
}

private fun bellIntensityAt(x: Float, y: Float, bell: BellSpec, pulse: Float): Float {
    val pose = bell.pose
    val pulseRx = (pose.rx * (1f + 0.05f * pulse)).coerceAtLeast(1f)
    val pulseDomeH = (pose.domeH * (1f - 0.045f * pulse)).coerceAtLeast(1f)
    val pulseRimY = pose.baseRimY - pulse * pose.domeH * 0.09f
    val rxRaw = x - pose.baseCx
    val ryRaw = y - pulseRimY
    val lx = rxRaw * pose.tiltCos + ryRaw * pose.tiltSin
    val ly = -rxRaw * pose.tiltSin + ryRaw * pose.tiltCos
    // u = 0 at bell rim, u = 1 at crown apex; allow slight scalloped overhang below u = 0.
    val u = -ly / pulseDomeH
    val dx = lx / pulseRx
    val scallop = -0.10f * abs(cos(dx * 2.5f * PI.toFloat()))
    if (u < scallop - 0.04f || u > 1.02f || abs(dx) > 1.08f) return 0f
    // Rounded umbrella cap that flares slightly near the lower rim and closes cleanly at apex.
    val uClamped = u.coerceIn(0f, 1f)
    val capWidth = sqrt((1f - uClamped * uClamped).coerceAtLeast(0f))
    val halfWidth = capWidth * (1f + 0.08f * (1f - uClamped))
    if (abs(dx) > halfWidth) return 0f
    val edgeNorm = (abs(dx) / halfWidth.coerceAtLeast(0.05f)).coerceIn(0f, 1f)
    val domeBody = 16f + 22f * (1f - edgeNorm * 0.62f) * (1f - uClamped * 0.25f)
    val ribWave = 0.5f + 0.5f * cos((dx / (halfWidth.coerceAtLeast(0.25f))) * 3.5f * PI.toFloat())
    val ribs = 32f * (ribWave * ribWave) * (0.45f + 0.55f * (1f - abs(uClamped - 0.45f)))
    val crown = 24f * (1f - hypot(dx * 1.4f, (uClamped - 0.85f) * 2.6f)).coerceAtLeast(0f)
    val rimBand = (1f - abs(u - 0.04f) / 0.16f).coerceIn(0f, 1f)
    val rim = 38f * rimBand * (0.65f + 0.35f * edgeNorm)
    val leftFlare = (1f - hypot((dx + 0.78f) * 2.8f, (u - 0.08f) * 3.2f)).coerceAtLeast(0f) * 40f
    val rightFlare = (1f - hypot((dx - 0.76f) * 2.8f, (u - 0.12f) * 3.2f)).coerceAtLeast(0f) * 38f
    return (domeBody + ribs + crown + rim + leftFlare + rightFlare) * bell.intensityScale
}

private fun updateTentaclesForRow(
    y: Float,
    bell: BellSpec,
    pulse: Float,
    omegaT: Float,
): Float {
    val pose = bell.pose
    val pulseRimY = pose.baseRimY - pulse * pose.domeH * 0.09f
    val rimStart = pulseRimY - pose.domeH * 0.02f
    val s = (y - rimStart) / bell.tentacleMaxLen.coerceAtLeast(1f)
    if (s < 0f || s > 1.04f) return -1f
    val pulseRx = pose.rx * (1f + 0.05f * pulse)
    for (k in bell.tentacles.indices) {
        val spec = bell.tentacles[k]
        if (s > spec.lengthNorm) {
            bell.tentacleX[k] = -10000f
        } else {
            val anchorX = pose.baseCx + spec.anchorU * pulseRx * 0.86f
            val sway = sin(s * spec.freq - omegaT * spec.speed + spec.phase)
            val amp = pose.rx * spec.ampFrac * (0.20f + 0.80f * s)
            val arch = bell.driftBiasX * s * s
            bell.tentacleX[k] = anchorX + spec.anchorU * s * bell.spreadX + arch + sway * amp
        }
    }
    return s
}

private fun tentacleIntensityAt(x: Float, s: Float, bell: BellSpec, cellPitch: Float): Float {
    if (s < 0f) return 0f
    var best = 0f
    for (k in bell.tentacles.indices) {
        val tx = bell.tentacleX[k]
        if (tx < -9000f) continue
        val spec = bell.tentacles[k]
        val distCells = abs(x - tx) / cellPitch
        val thickness = spec.widthCells * (1f - s * 0.45f)
        if (distCells > thickness + 0.14f) continue
        val falloff = (1f - distCells / (thickness + 0.18f)).coerceIn(0f, 1f)
        val fadeLen = (1f - (s / spec.lengthNorm) * 0.72f).coerceIn(0.16f, 1f)
        val energy = (34f + 46f * falloff) * fadeLen * bell.intensityScale
        if (energy > best) best = energy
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
    val compPulse = sin(omegaT + scene.companionBell.phaseOffset)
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
            val mainS = updateTentaclesForRow(cy, scene.mainBell, mainPulse, omegaT)
            val compS =
                updateTentaclesForRow(
                    cy,
                    scene.companionBell,
                    compPulse,
                    omegaT + scene.companionBell.phaseOffset,
                )
            for (col in grid.startCol until grid.endCol) {
                val cx = (col + 0.5f) * grid.cellPitch
                val bellMain = bellIntensityAt(cx, cy, scene.mainBell, mainPulse)
                val bellComp = bellIntensityAt(cx, cy, scene.companionBell, compPulse)
                val tentMain = tentacleIntensityAt(cx, mainS, scene.mainBell, grid.cellPitch)
                val tentComp = tentacleIntensityAt(cx, compS, scene.companionBell, grid.cellPitch)
                val intensity = maxOf(bellMain, bellComp, tentMain, tentComp).toInt()
                if (intensity >= 10) {
                    drawHalftoneTile(cx, cy, grid.cellPitch, intensity, scene.palette, alpha)
                }
            }
        }
    }
}

/**
 * Animated dual-jellyfish halftone scene rendered inside the Connect hero card: bioluminescent
 * radial glow, scalloped ribbed bell domes, flowing sinusoidal tentacles, and floating halftone
 * spore squares, all aligned to a uniform square grid with rotated -90° JetBrains Mono numerals.
 * Only the draw phase reads the frame clock; animation pauses when system animator scale is 0.
 */
@Composable
internal fun HalftoneJellyfishHeroScene(
    texture: HalftoneJellyfishTexture,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val animate = rememberAnimateFlag()
    val step = rememberAnimationStep(HERO_FPS, animate)
    Spacer(
        modifier.drawWithCache {
            val hero = buildCachedHalftoneHero(size.width, size.height, texture, measurer, this)
            onDrawBehind {
                drawRect(texture.heroBackground)
                drawJellyfishScene(hero, step.longValue / HERO_FPS, alpha = 1f)
            }
        },
    )
}

/**
 * Animated dual-jellyfish halftone scene rendered on a transparent background inside the open
 * whitespace of the tabs drawer. Fits within the clear corridor between the left and right margin
 * numeral strips, tracks [availableTopOffsetPx] in the draw phase with zero recomposition, and
 * fades out when the tab list fills the drawer.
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
                    tileFrac = HERO_TILE_FRAC,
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
            HalftonePixel(
                Offset(pad, baseY - sq - gap),
                Size(sq, sq),
                trim.accent.copy(alpha = 0.40f),
            ),
        )
    }
    val pitch = 6.dp.toPx()
    val count = (width / pitch).toInt().coerceAtLeast(1)
    val sizes = floatArrayOf(1.8f, 2.6f, 3.4f, 2.6f)
    val pixels = ArrayList<HalftonePixel>(count)
    for (i in 0 until count) {
        val frac = i / count.toFloat()
        val edgeWeight = abs(frac - 0.5f) * 2f
        val show = edgeWeight > 0.52f || i % 3 == 0
        if (!show) continue
        val side = sizes[i % sizes.size].dp.toPx()
        val x = i * pitch + (pitch - side) * 0.5f
        val y = baseY - side - 1.dp.toPx()
        val baseColor = if (i % 2 == 0) trim.accent else trim.secondary
        val alpha = 0.36f + 0.50f * edgeWeight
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
    strong: Boolean,
): Array<HalftonePixel> {
    val sq = (if (strong) 2.2f else 1.8f).dp.toPx()
    val step = sq + 1.2.dp.toPx()
    val edgeOffset = (cornerPx * 0.78f).coerceAtLeast(3.dp.toPx())
    val hi = color.copy(alpha = (color.alpha * 1.15f).coerceAtMost(0.92f))
    val lo = color.copy(alpha = (color.alpha * 0.65f).coerceAtMost(0.65f))
    val list = ArrayList<HalftonePixel>(if (strong) 6 else 4)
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
    if (strong) {
        // Top-right and bottom-left single anchor squares for emphasized frames
        list +=
            HalftonePixel(
                Offset(w - inset - edgeOffset - sq, inset + 2.dp.toPx()),
                Size(sq, sq),
                lo,
            )
        list +=
            HalftonePixel(
                Offset(inset + edgeOffset, h - inset - 2.dp.toPx() - sq),
                Size(sq, sq),
                lo,
            )
    }
    return list.toTypedArray()
}

/**
 * Draws a crisp rounded-rect border in [HalftoneJellyfishTexture.border] (or
 * [HalftoneJellyfishTexture.borderStrong] when [strong] is true) paired with subtle halftone
 * square-pixel corner accents.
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
        buildCardCornerPixels(size.width, size.height, inset, cornerPx, borderColor, strong)
    onDrawWithContent {
        drawContent()
        drawRoundRect(borderColor, rectTopLeft, rectSize, radius, style = stroke)
        for (i in accents.indices) {
            val pixel = accents[i]
            drawRect(pixel.color, pixel.topLeft, pixel.size)
        }
    }
}
