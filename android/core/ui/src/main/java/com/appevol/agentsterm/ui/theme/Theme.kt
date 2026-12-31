package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.TabStatus

/**
 * The color for a tab status, from [colors] (pass a bar's `semantic` colors when drawing on that
 * bar).
 */
fun statusColor(status: TabStatus, colors: SemanticColors): Color =
    when (status) {
        TabStatus.WORKING -> colors.info
        TabStatus.BLOCKED -> colors.warning
        TabStatus.DONE -> colors.success
        TabStatus.ERROR -> colors.danger
        TabStatus.IDLE -> colors.idle
    }

fun statusLabel(status: TabStatus): String =
    when (status) {
        TabStatus.WORKING -> "Working"
        TabStatus.BLOCKED -> "Blocked"
        TabStatus.DONE -> "Finished"
        TabStatus.ERROR -> "Error"
        TabStatus.IDLE -> "Idle"
    }

@Composable
fun AgentsTermTheme(
    theme: AppThemeId = AppThemeId.Default,
    content: @Composable () -> Unit,
) {
    val spec = appThemeSpec(theme, isSystemInDarkTheme())
    CompositionLocalProvider(LocalAppThemeSpec provides spec) {
        MaterialTheme(
            colorScheme = spec.colorScheme,
            typography = spec.typography,
            shapes = spec.shapes,
            content = content,
        )
    }
}

/**
 * Whether the theme seats the title bar's contents on a framed panel (the comic and steampunk sky
 * bars). The frame and its drop shadow take room from the bar, so a compact bar needs to be taller
 * in these themes to keep the same clearance around its contents.
 */
val titleBarHasFramedPanel: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.titleBar.sky != null

/**
 * Paints the theme's title bar behind a top app bar of height [barHeight] that uses
 * [titleBarColors].
 *
 * A framed panel casts a drop shadow below itself, so the bar grows by the shadow's depth there:
 * that keeps the contents centered on the panel rather than on the panel plus its shadow.
 */
@Composable
fun TitleBarBackground(
    modifier: Modifier = Modifier,
    barHeight: Dp = 64.dp,
    content: @Composable () -> Unit,
) {
    val shadow = if (titleBarHasFramedPanel) ComicShadowOffset else 0.dp
    Box(
        modifier =
            modifier
                .barBackground(AppTheme.chrome.titleBar, barHeight = barHeight + shadow)
                .padding(bottom = shadow),
    ) {
        content()
    }
}

/** Top app bar colors for a bar wrapped in [TitleBarBackground]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun titleBarColors(): TopAppBarColors {
    val content = AppTheme.chrome.titleBar.content
    return TopAppBarDefaults.topAppBarColors(
        containerColor = Color.Transparent,
        scrolledContainerColor = Color.Transparent,
        navigationIconContentColor = content,
        titleContentColor = content,
        actionIconContentColor = content,
    )
}

/**
 * Whether [this] uses a dark color scheme (for [AppThemeId.SYSTEM], resolves via
 * [systemInDarkTheme]).
 */
fun AppThemeId.isDarkTheme(systemInDarkTheme: Boolean): Boolean =
    appThemeSpec(this, systemInDarkTheme).isDark

/** Miniature window thumbnail previewing [theme] (title bar, page, card, primary accent). */
@Composable
fun ThemePreviewSwatch(
    theme: AppThemeId,
    modifier: Modifier = Modifier,
) {
    val spec = appThemeSpec(theme, isSystemInDarkTheme())
    val shape = RoundedCornerShape(4.dp.coerceAtMost(spec.chrome.maxCorner))
    Column(
        modifier =
            modifier
                .clip(shape)
                .border(1.dp, MaterialTheme.colorScheme.outline, shape)
                .background(spec.colorScheme.background),
    ) {
        Box(
            modifier =
                Modifier.fillMaxWidth().weight(0.28f).background(spec.chrome.titleBar.background),
        )
        if (
            spec.chrome.titleBar.vacation != null ||
                spec.chrome.titleBar.feverMuseum != null ||
                spec.chrome.titleBar.paris != null
        ) {
            val trimGold =
                when {
                    spec.chrome.titleBar.feverMuseum != null -> FeverMuseumGold
                    spec.chrome.titleBar.paris != null -> ParisBrass
                    else -> VacationGold
                }
            Box(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(top = 0.dp)
                        .background(trimGold)
                        .fillMaxHeight(0.05f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().weight(0.72f).padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier =
                    Modifier.weight(1f)
                        .fillMaxSize()
                        .background(spec.colorScheme.surfaceContainer)
                        .border(1.dp, spec.colorScheme.outlineVariant),
            )
            Box(
                modifier =
                    Modifier.fillMaxWidth(0.24f)
                        .fillMaxHeight(0.42f)
                        .align(Alignment.Bottom)
                        .background(spec.chrome.primaryAction.swatch),
            )
        }
    }
}
