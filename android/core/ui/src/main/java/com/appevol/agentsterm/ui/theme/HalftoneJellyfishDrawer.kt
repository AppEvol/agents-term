package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.rememberTextMeasurer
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
 * The pair of jellyfish in the tabs drawer: large tiles that each carry their numeral, ribbed domes
 * with a bright rim, and hanging tentacles. The Connect hero has its own pair, on a finer grid, in
 * HalftoneJellyfish.kt.
 */

private const val TWO_PI = (2.0 * PI).toFloat()
private const val RAMP_MAX_INTENSITY = 92f
private const val INTENSITY_SLOTS = 100
private const val MIN_VISIBLE_INTENSITY = 10

/** From this intensity on, a tile fills its cell and carries its numeral. */
private const val NUMERAL_MIN_INTENSITY = 19

private const val DRAWER_TILE_FRAC = 0.89f
private const val DRAWER_NUMERAL_SCALE = 0.46f
private const val DRAWER_FPS = 24f
private const val DRAWER_CYCLE_SECONDS = 4.4f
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

private class DrawerTentacle(
    val anchorU: Float,
    val lengthNorm: Float,
    val freq: Float,
    val ampFrac: Float,
    val speed: Float,
    val phase: Float,
    val widthCells: Float,
)

private class DrawerSpore(
    val xFrac: Float,
    val yFrac: Float,
    val intensity: Int,
    val phase: Float,
    val speed: Float,
    val ampCells: Float,
)

private class DrawerBellPose(
    val baseCx: Float,
    val baseRimY: Float,
    val rx: Float,
    val domeH: Float,
    val tiltCos: Float,
    val tiltSin: Float,
)

private class DrawerBell(
    val pose: DrawerBellPose,
    val phaseOffset: Float,
    val intensityScale: Float,
    val tentacleMaxLen: Float,
    val spreadX: Float,
    val driftBiasX: Float,
    val tentacles: Array<DrawerTentacle>,
    val tentacleX: FloatArray,
)

private class DrawerGrid(
    val cellPitch: Float,
    val startCol: Int,
    val endCol: Int,
    val startRow: Int,
    val endRow: Int,
    val originX: Float,
    val originY: Float,
    val spanW: Float,
    val spanH: Float,
)

private class DrawerScene(
    val grid: DrawerGrid,
    val palette: TilePalette,
    val mainGlow: CachedHeroGlow,
    val companionGlow: CachedHeroGlow,
    val mainBell: DrawerBell,
    val companionBell: DrawerBell,
    val spores: Array<DrawerSpore>,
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

private class DrawerSceneCache(
    val geometry: DrawerSceneGeometry,
    val palette: TilePalette,
    val spores: Array<DrawerSpore>,
) {
    private var lastTopPx = Float.NaN
    private var lastAvailH = Float.NaN
    private var cachedScene: DrawerScene? = null

    fun sceneFor(topPx: Float, availH: Float): DrawerScene {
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
        DrawerTentacle(-0.80f, 0.58f, 5.0f, 0.14f, 1.0f, 0.2f, 0.52f),
        DrawerTentacle(-0.42f, 0.92f, 4.4f, 0.15f, 1.0f, 1.4f, 0.68f),
        DrawerTentacle(-0.02f, 1.00f, 4.1f, 0.13f, 1.0f, 2.5f, 0.72f),
        DrawerTentacle(0.36f, 0.84f, 4.7f, 0.15f, 1.0f, 0.9f, 0.64f),
        DrawerTentacle(0.76f, 0.64f, 5.3f, 0.13f, 1.0f, 3.0f, 0.50f),
    )

private val CompanionTentacles =
    arrayOf(
        DrawerTentacle(-0.56f, 0.72f, 4.6f, 0.16f, 1.0f, 1.2f, 0.50f),
        DrawerTentacle(0.04f, 1.00f, 4.1f, 0.18f, 1.0f, 2.4f, 0.58f),
        DrawerTentacle(0.60f, 0.66f, 4.9f, 0.14f, 1.0f, 0.5f, 0.48f),
    )

/** Side of a tile as a fraction of its cell, by intensity. */
private fun buildDrawerTileFracs(): FloatArray =
    FloatArray(INTENSITY_SLOTS) { i ->
        if (i < NUMERAL_MIN_INTENSITY) 0.32f + 0.40f * (i / NUMERAL_MIN_INTENSITY.toFloat())
        else DRAWER_TILE_FRAC
    }

private fun buildDrawerSpores(): Array<DrawerSpore> {
    val random = Random(DRAWER_SEED)
    return Array(DRAWER_SPORE_COUNT) {
        DrawerSpore(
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
    pose: DrawerBellPose,
    phaseOffset: Float,
    intensityScale: Float,
    tentacleMaxLen: Float,
    spreadX: Float,
    driftBiasX: Float,
    tentacles: Array<DrawerTentacle>,
): DrawerBell =
    DrawerBell(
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
): DrawerGrid {
    val sceneLeft = geometry.sideInsetPx
    val sceneRight = geometry.w - geometry.sideInsetPx
    val cellPitch = geometry.cellPitch
    return DrawerGrid(
        cellPitch = cellPitch,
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
    spores: Array<DrawerSpore>,
    topPx: Float,
    availH: Float,
): DrawerScene {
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
    return DrawerScene(
        grid = buildDrawerGrid(geometry, clearW, sceneTop, sceneH),
        palette = palette,
        mainGlow = buildHeroGlow(glow, Offset(mainCx, sceneTop + sceneH * 0.44f), sceneH * 0.62f),
        companionGlow =
            buildHeroGlow(glow, Offset(compCx, sceneTop + sceneH * 0.33f), sceneH * 0.36f),
        mainBell =
            buildDrawerBell(
                DrawerBellPose(mainCx, sceneTop + sceneH * 0.35f, mainRx, mainDomeH, 1f, 0f),
                phaseOffset = 0f,
                intensityScale = 1f,
                tentacleMaxLen = sceneH * 0.56f,
                spreadX = mainRx * 0.14f,
                driftBiasX = 0f,
                tentacles = MainTentacles,
            ),
        companionBell =
            buildDrawerBell(
                DrawerBellPose(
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

private fun bellIntensityAt(x: Float, y: Float, bell: DrawerBell, pulse: Float): Float {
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
    bell: DrawerBell,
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

private fun tentacleIntensityAt(x: Float, s: Float, bell: DrawerBell, cellPitch: Float): Float {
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

private fun DrawScope.drawSpores(
    scene: DrawerScene,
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
    scene: DrawerScene,
    timeSec: Float,
    alpha: Float,
) {
    val grid = scene.grid
    val omegaT = (timeSec / DRAWER_CYCLE_SECONDS) * TWO_PI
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
        drawSpores(scene, omegaT, alpha)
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
                if (intensity >= MIN_VISIBLE_INTENSITY) {
                    drawHalftoneTile(cx, cy, grid.cellPitch, intensity, scene.palette, alpha)
                }
            }
        }
    }
}

/**
 * Animated dual-jellyfish halftone scene rendered on a transparent background inside the open
 * whitespace of the tabs drawer. Fits within the clear corridor between the left and right margin
 * halftone swells, tracks [availableTopOffsetPx] in the draw phase with zero recomposition, and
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
    val step = rememberAnimationStep(DRAWER_FPS, animate)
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
                            cellPitch * DRAWER_TILE_FRAC,
                            DRAWER_NUMERAL_SCALE,
                            NUMERAL_MIN_INTENSITY,
                        ),
                    tileFracs = buildDrawerTileFracs(),
                )
            val drawer = DrawerSceneCache(geometry, palette, buildDrawerSpores())
            onDrawBehind {
                val topPx = availableTopOffsetPx().coerceIn(0f, size.height)
                val availH = size.height - topPx
                if (availH < minHeightPx) return@onDrawBehind
                val fadeSpan = (fullAlphaHeightPx - minHeightPx).coerceAtLeast(1f)
                val alpha = ((availH - minHeightPx) / fadeSpan).coerceIn(0f, 1f)
                val scene = drawer.sceneFor(topPx, availH)
                drawJellyfishScene(scene, step.longValue / DRAWER_FPS, alpha)
            }
        },
    )
}
