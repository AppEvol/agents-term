package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.min

/*
 * What the drawer pictures of the two hand-drawn themes share: a sheet to sketch on, and the two
 * layers that keep the ground under the mascot's feet.
 */

/** The size of the sheet a drawer picture is sketched on. One unit is one dp in the drawer. */
internal const val SKETCH_WIDTH = 292f
internal const val SKETCH_HEIGHT = 228f

/**
 * The ground is drawn in a layer no higher than this. The mascot needs more free space than that,
 * so the ground is always at its full size, and in its place, while the mascot stands on it.
 */
private const val GROUND_HEIGHT = 100f

/** A [DrawerStillScene] is gone in this much space; the distance is gone in this much already. */
private val SceneGoneSpace = 88.dp
private val DistanceGoneSpace = 150.dp

/** Where the mascot's feet are on the sheet: the middle between them, and the height they reach. */
internal const val MASCOT_FEET_X = 231f
internal const val MASCOT_FEET_UP = 8f

/** One density-independent sheet, for painters that ask for a density. */
internal val SketchDensity = Density(1f)

/** The point [x] units from the left of the sheet and [up] units above its foot. */
internal fun at(x: Float, up: Float) = Offset(x, -up)

/** How tall the drawer mascot stands on its ground, and its padding from the drawer edges. */
private val DrawerMascotHeight = 104.dp
private val DrawerMascotGap = 6.dp
private val DrawerMascotEndPadding = 10.dp

/** A picture as a list of prepared fills and lines, recorded into a [RecordedScene]. */
internal class InkedSketch(private val ink: Color, private val inkWidth: Float) {
    private val builder = RecordedSceneBuilder()

    fun fill(path: Path, brush: Brush) {
        builder.fill(path, brush)
    }

    fun fill(path: Path, color: Color) = fill(path, SolidColor(color))

    fun line(path: Path, width: Float = inkWidth, color: Color = ink) {
        val stroke = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
        builder.stroke(path, SolidColor(color), stroke)
    }

    fun inked(path: Path, brush: Brush, width: Float = inkWidth) {
        fill(path, brush)
        line(path, width)
    }

    fun inked(path: Path, color: Color, width: Float = inkWidth) =
        inked(path, SolidColor(color), width)

    fun build(): RecordedScene = builder.build()
}

/** A shape with straight sides through [points], closed unless told otherwise. */
internal fun shapeOf(points: List<Offset>, closed: Boolean = true): Path =
    Path().apply {
        points.forEachIndexed { index, point ->
            if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
        }
        if (closed) close()
    }

/** The box between two sides and two heights above the foot. */
internal fun boxBounds(left: Float, right: Float, foot: Float, top: Float) =
    Rect(left, -top, right, -foot)

internal fun boxOf(
    left: Float,
    right: Float,
    foot: Float,
    top: Float,
    corner: Float = 0f,
): Path =
    Path().apply {
        addRoundRect(RoundRect(boxBounds(left, right, foot, top), CornerRadius(corner)))
    }

internal fun discOf(center: Offset, radius: Float): Path =
    Path().apply { addOval(Rect(center, radius)) }

/** A cloud in one outline, [unit] units to a side of [base], the middle of its flat foot. */
internal fun cloudOf(base: Offset, unit: Float): Path {
    val sky = Path().apply { addRect(Rect(base - Offset(unit, unit), Size(unit * 2, unit))) }
    val puffs =
        CloudPuffs.fold(Path()) { cloud, puff ->
            val disc = discOf(base + Offset(puff.x, puff.y) * unit, puff.radius * unit)
            Path.combine(PathOperation.Union, cloud, disc)
        }
    return Path.combine(PathOperation.Intersect, puffs, sky)
}

/** The soft shade under the mascot, so that it stands on the ground and not in front of it. */
internal fun mascotShade(): Path =
    Path().apply {
        addOval(
            Rect(
                MASCOT_FEET_X - 25f,
                -MASCOT_FEET_UP - 3f,
                MASCOT_FEET_X + 25f,
                -MASCOT_FEET_UP + 3f,
            ),
        )
    }

/**
 * A picture in two layers: the [distance], which shrinks as the tab list grows, and in front of it
 * the [ground], which keeps its size for as long as the mascot stands on it. The distance is gone
 * before the ground starts to fade, or it would show through. Both get their painters once per
 * size.
 */
@Composable
internal fun InkedDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier,
    distance: () -> DrawScope.() -> Unit,
    ground: () -> DrawScope.() -> Unit,
) {
    val density = LocalDensity.current
    val inks = (AppTheme.chrome.panels as? PanelStyle.Inked)?.inks
    var height by remember { mutableFloatStateOf(0f) }
    val distanceTopOffsetPx = {
        val top = availableTopOffsetPx()
        val early = with(density) { DistanceGoneSpace.toPx() - SceneGoneSpace.toPx() }
        val fullSpace = with(density) { DistanceGoneSpace.toPx() } + early
        top + (fullSpace - (height - top)).coerceIn(0f, early)
    }
    Box(modifier.onSizeChanged { height = it.height.toFloat() }) {
        SketchLayer(distanceTopOffsetPx, Modifier.matchParentSize(), SKETCH_HEIGHT, distance)
        SketchLayer(availableTopOffsetPx, Modifier.matchParentSize(), GROUND_HEIGHT, ground)
        if (inks != null) {
            MascotRobot(
                inks = inks,
                modifier =
                    Modifier.align(Alignment.BottomEnd)
                        .padding(end = DrawerMascotEndPadding, bottom = DrawerMascotGap)
                        .height(DrawerMascotHeight)
                        .drawWithContent {
                            val free = height - availableTopOffsetPx().coerceIn(0f, height)
                            val needed = size.height + 2 * DrawerMascotGap.toPx()
                            if (free >= needed) {
                                drawContent()
                            }
                        }
                        .testTag("drawer_backdrop_mascot"),
            )
        }
    }
}

/** One layer of [height] units. It is laid out from the right, where the mascot is. */
@Composable
private fun SketchLayer(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier,
    height: Float,
    prepare: () -> DrawScope.() -> Unit,
) {
    DrawerStillScene(
        availableTopOffsetPx,
        modifier,
        heightToWidth = height / SKETCH_WIDTH,
        maxHeight = height.dp,
    ) { scene ->
        val unit = min(scene.width / SKETCH_WIDTH, scene.height / height)
        val drawLayer = prepare()
        val drawSketch: DrawScope.() -> Unit = {
            withTransform({
                translate(scene.width - SKETCH_WIDTH * unit, scene.height)
                scale(unit, unit, Offset.Zero)
            }) {
                drawLayer()
            }
        }
        drawSketch
    }
}
