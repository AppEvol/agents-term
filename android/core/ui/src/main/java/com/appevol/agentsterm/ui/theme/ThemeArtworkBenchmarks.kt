package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.min

/**
 * Reusable offscreen drawing target for `:microbenchmark` and unit tests covering procedural theme
 * mascots, vector recorded scenes, and baked bitmap scenes.
 *
 * Encapsulates Compose graphics types so callers in `:microbenchmark` do not need direct Compose UI
 * dependencies.
 */
class ThemeArtworkCanvas(
    widthPx: Int,
    heightPx: Int,
    density: Float = 2.625f,
) {
    private val bitmap = ImageBitmap(widthPx, heightPx)
    private val canvas = Canvas(bitmap)
    private val drawScope = CanvasDrawScope()
    private val size = Size(widthPx.toFloat(), heightPx.toFloat())
    private val densitySpec = Density(density)

    /** Draws [block] into this reusable offscreen target without allocating target buffers. */
    internal fun drawIntoTarget(block: DrawScope.() -> Unit) {
        drawScope.draw(densitySpec, LayoutDirection.Ltr, canvas, size, block)
    }

    /** Bakes [block] into a freshly allocated offscreen [ImageBitmap] of this target's size. */
    internal fun bakeNewBitmap(block: DrawScope.() -> Unit): ImageBitmap {
        val baked = ImageBitmap(bitmap.width, bitmap.height)
        CanvasDrawScope().draw(densitySpec, LayoutDirection.Ltr, Canvas(baked), size, block)
        return baked
    }

    /**
     * Reads a pixel buffer sample count (non-zero alpha pixels) for smoke verification in tests.
     */
    fun countNonTransparentPixels(): Int {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.readPixels(pixels)
        var nonTransparent = 0
        for (i in pixels.indices) {
            if ((pixels[i] ushr 24) != 0) nonTransparent++
        }
        return nonTransparent
    }

    internal fun sceneSize(): Size = size

    internal fun density(): Density = densitySpec
}

/** Prebuilt theme artwork handle whose [draw] replays cached paths or blits a cached bitmap. */
fun interface PreparedThemeArtwork {
    fun draw()
}

/** Benchmark entry points for the procedural mascot, hero, and drawer artwork pipelines. */
object ThemeArtworkBenchmarks {
    fun prepareComicMascot(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val unit = target.sceneSize().height / ROBOT_HEIGHT
        val sheet = buildRobotSheet(ComicRobotLook)
        val inks = ComicInks
        return PreparedThemeArtwork {
            target.drawIntoTarget { scale(unit, pivot = Offset.Zero) { sheet.draw(this, inks) } }
        }
    }

    fun prepareSteampunkMascot(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val unit = target.sceneSize().height / ROBOT_HEIGHT
        val automaton = CachedAutomaton()
        return PreparedThemeArtwork {
            target.drawIntoTarget { scale(unit, pivot = Offset.Zero) { automaton.draw(this) } }
        }
    }

    fun bakeDaylightHero(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked = target.bakeNewBitmap { paintDaylightHero() }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun bakeChristmasDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked =
            bakePaintedDrawer(target, SceneFade(sides = 20f, top = 26f, foot = 12f)) {
                paintChristmasVillage()
            }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun bakeGardenTeaDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked =
            bakePaintedDrawer(target, SceneFade(sides = 14f, top = 20f, foot = 12f)) {
                paintGardenTeaCottage()
            }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun bakeVacationDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked =
            bakePaintedDrawer(target, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
                paintVacationResort()
            }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun bakeFeverMuseumDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked =
            bakePaintedDrawer(target, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
                paintFeverMuseumGallery()
            }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun bakeParisDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val baked =
            bakePaintedDrawer(target, SceneFade(sides = 22f, top = 26f, foot = 16f)) {
                paintParisScene()
            }
        return PreparedThemeArtwork { target.drawIntoTarget { drawImage(baked) } }
    }

    fun prepareCyberpunkDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val scene = buildCyberpunkSkyline(target.sceneSize(), target.density())
        return PreparedThemeArtwork { target.drawIntoTarget { scene.draw(this) } }
    }

    fun prepareRetroDeskDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val scene = buildRetroDesk(target.sceneSize())
        return PreparedThemeArtwork { target.drawIntoTarget { scene.draw(this) } }
    }

    fun prepareDaylightDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val scene = buildDaylightCampus(target.sceneSize())
        return PreparedThemeArtwork { target.drawIntoTarget { scene.draw(this) } }
    }

    fun prepareComicDrawer(target: ThemeArtworkCanvas): PreparedThemeArtwork {
        val size = target.sceneSize()
        val unit = min(size.width / SKETCH_WIDTH, size.height / SKETCH_HEIGHT)
        val offsetX = size.width - SKETCH_WIDTH * unit
        val city = prepareComicCity()
        val roof = prepareComicRoof()
        return PreparedThemeArtwork {
            target.drawIntoTarget {
                withTransform({
                    translate(offsetX, size.height)
                    scale(unit, unit, Offset.Zero)
                }) {
                    city()
                    roof()
                }
            }
        }
    }

    private fun bakePaintedDrawer(
        target: ThemeArtworkCanvas,
        fade: SceneFade,
        paint: DrawScope.() -> Unit,
    ): ImageBitmap {
        val size = target.sceneSize()
        val unit = minOf(size.width / DRAWER_SCENE_W, size.height / DRAWER_SCENE_H)
        val left = (size.width - DRAWER_SCENE_W * unit) / 2f
        val top = size.height - DRAWER_SCENE_H * unit
        return target.bakeNewBitmap {
            withTransform({
                translate(left, top)
                scale(unit, unit, Offset.Zero)
            }) {
                paint()
                fadeDrawerSceneEdges(fade)
            }
        }
    }
}
