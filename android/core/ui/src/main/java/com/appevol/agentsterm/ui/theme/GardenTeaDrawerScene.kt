package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** The Garden Tea theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun GardenTeaDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { {} }
}
