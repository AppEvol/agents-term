package com.appevol.agentsterm.ui.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.ui.theme.ThemePreviewSwatch
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedRadioIndicator
import com.appevol.agentsterm.ui.theme.TitleBarBackground
import com.appevol.agentsterm.ui.theme.TitleBarIconButton
import com.appevol.agentsterm.ui.theme.isDarkTheme
import com.appevol.agentsterm.ui.theme.screenBackdrop
import com.appevol.agentsterm.ui.theme.sectionTitleColor
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.titleBarColors
import com.appevol.agentsterm.ui.theme.titleBarTitleStyle
import com.appevol.agentsterm.ui.theme.verticalFadingEdges

@StringRes
private fun AppThemeId.nameRes(): Int =
    when (this) {
        AppThemeId.RETRO_DESKTOP -> R.string.theme_retro_desktop_name
        AppThemeId.MIDNIGHT -> R.string.theme_midnight_name
        AppThemeId.DAYLIGHT -> R.string.theme_daylight_name
        AppThemeId.HACKING_90S -> R.string.theme_hacking_90s_name
        AppThemeId.COMIC -> R.string.theme_comic_name
        AppThemeId.STEAMPUNK -> R.string.theme_steampunk_name
        AppThemeId.CYBERPUNK -> R.string.theme_cyberpunk_name
        AppThemeId.CHRISTMAS -> R.string.theme_christmas_name
        AppThemeId.GARDEN_TEA -> R.string.theme_garden_tea_name
        AppThemeId.VACATION -> R.string.theme_vacation_name
        AppThemeId.FEVER_MUSEUM -> R.string.theme_fever_museum_name
        AppThemeId.PARIS -> R.string.theme_paris_name
        AppThemeId.HALFTONE_JELLYFISH_DARK -> R.string.theme_halftone_jellyfish_dark_name
        AppThemeId.HALFTONE_JELLYFISH_LIGHT -> R.string.theme_halftone_jellyfish_light_name
        AppThemeId.SYSTEM -> R.string.theme_system_name
    }

@StringRes
private fun AppThemeId.descriptionRes(): Int =
    when (this) {
        AppThemeId.RETRO_DESKTOP -> R.string.theme_retro_desktop_description
        AppThemeId.MIDNIGHT -> R.string.theme_midnight_description
        AppThemeId.DAYLIGHT -> R.string.theme_daylight_description
        AppThemeId.HACKING_90S -> R.string.theme_hacking_90s_description
        AppThemeId.COMIC -> R.string.theme_comic_description
        AppThemeId.STEAMPUNK -> R.string.theme_steampunk_description
        AppThemeId.CYBERPUNK -> R.string.theme_cyberpunk_description
        AppThemeId.CHRISTMAS -> R.string.theme_christmas_description
        AppThemeId.GARDEN_TEA -> R.string.theme_garden_tea_description
        AppThemeId.VACATION -> R.string.theme_vacation_description
        AppThemeId.FEVER_MUSEUM -> R.string.theme_fever_museum_description
        AppThemeId.PARIS -> R.string.theme_paris_description
        AppThemeId.HALFTONE_JELLYFISH_DARK -> R.string.theme_halftone_jellyfish_dark_description
        AppThemeId.HALFTONE_JELLYFISH_LIGHT -> R.string.theme_halftone_jellyfish_light_description
        AppThemeId.SYSTEM -> R.string.theme_system_description
    }

@StringRes
private fun PtyTheme.labelRes(): Int =
    when (this) {
        PtyTheme.FOLLOW_APP -> R.string.pty_theme_follow_app
        PtyTheme.LIGHT -> R.string.pty_theme_light
        PtyTheme.DARK -> R.string.pty_theme_dark
    }

private enum class ThemeFilter(@StringRes val labelRes: Int, val tag: String) {
    ALL(R.string.appearance_filter_all, "theme_filter_all"),
    DARK(R.string.appearance_filter_dark, "theme_filter_dark"),
    LIGHT(R.string.appearance_filter_light, "theme_filter_light"),
}

private fun filterThemes(filter: ThemeFilter): List<AppThemeId> =
    when (filter) {
        ThemeFilter.ALL -> AppThemeId.entries
        ThemeFilter.DARK ->
            AppThemeId.entries.filter {
                it != AppThemeId.SYSTEM && it.isDarkTheme(systemInDarkTheme = true)
            }
        ThemeFilter.LIGHT ->
            AppThemeId.entries.filter {
                it != AppThemeId.SYSTEM && !it.isDarkTheme(systemInDarkTheme = false)
            }
    }

/** Compact Appearance entry card shown at the top of Settings. */
@Composable
fun AppearanceSummaryCard(
    appTheme: AppThemeId,
    ptyTheme: PtyTheme,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val secondaryText =
        if (ptyTheme != PtyTheme.FOLLOW_APP) {
            stringResource(
                R.string.settings_appearance_pty_override,
                stringResource(ptyTheme.labelRes()),
            )
        } else {
            stringResource(appTheme.descriptionRes())
        }
    Surface(
        shape = themedCorner(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            modifier
                .fillMaxWidth()
                .testTag("settings_appearance_card")
                .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = AppIcons.Palette,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.settings_appearance_section_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = sectionTitleColor,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ThemePreviewSwatch(
                    theme = appTheme,
                    modifier = Modifier.size(width = 52.dp, height = 40.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(appTheme.nameRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = secondaryText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Dedicated Appearance subpage: live banner, Dark/Light filter chips, 2-column grid, PTY theme. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppearanceScreen(
    appTheme: AppThemeId,
    onSelectTheme: (AppThemeId) -> Unit,
    ptyTheme: PtyTheme = PtyTheme.FOLLOW_APP,
    onSelectPtyTheme: (PtyTheme) -> Unit = {},
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val listState = rememberLazyListState()
    var filter by rememberSaveable { mutableStateOf(ThemeFilter.ALL) }
    val filteredThemes = filterThemes(filter)

    Scaffold(
        modifier = Modifier.screenBackdrop(),
        containerColor = Color.Transparent,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            TitleBarBackground {
                TopAppBar(
                    colors = titleBarColors(),
                    navigationIcon = {
                        TitleBarIconButton(
                            onClick = onBack,
                            modifier = Modifier.testTag("appearance_back_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    },
                    title = {
                        Text(
                            text = stringResource(R.string.settings_appearance_section_title),
                            style = titleBarTitleStyle(MaterialTheme.typography.titleLarge),
                        )
                    },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(innerPadding).navigationBarsPadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            LazyColumn(
                state = listState,
                modifier =
                    Modifier.fillMaxWidth()
                        .widthIn(max = 620.dp)
                        .verticalFadingEdges(listState)
                        .testTag("appearance_list"),
                contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item(key = "active_theme_summary", contentType = "active_theme_summary") {
                    ActiveThemeSummaryCard(theme = appTheme)
                }

                item(key = "theme_filters", contentType = "theme_filters") {
                    ThemeFilterRow(selected = filter, onSelect = { filter = it })
                }

                items(
                    items = filteredThemes.chunked(2),
                    key = { row -> "theme_row_" + row.joinToString("_") { it.storageKey } },
                    contentType = { "theme_grid_row" },
                ) { rowThemes ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        for (theme in rowThemes) {
                            ThemeGridCard(
                                theme = theme,
                                selected = theme == appTheme,
                                onSelect = { onSelectTheme(theme) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        if (rowThemes.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }

                item(key = "pty_theme_picker", contentType = "pty_theme_picker") {
                    PtyThemePickerCard(selected = ptyTheme, onSelect = onSelectPtyTheme)
                }
            }
        }
    }
}

@Composable
private fun ActiveThemeSummaryCard(theme: AppThemeId) {
    Surface(
        shape = themedCorner(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("active_theme_summary"),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ThemePreviewSwatch(
                theme = theme,
                modifier = Modifier.size(width = 52.dp, height = 40.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = stringResource(theme.nameRes()),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = sectionTitleColor,
                )
                Text(
                    text = stringResource(theme.descriptionRes()),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ThemeFilterRow(selected: ThemeFilter, onSelect: (ThemeFilter) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.appearance_themes_section_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = sectionTitleColor,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (filter in ThemeFilter.entries) {
                ThemedFilterChip(
                    selected = filter == selected,
                    onClick = { onSelect(filter) },
                    label = { Text(stringResource(filter.labelRes)) },
                    modifier = Modifier.testTag(filter.tag),
                )
            }
        }
    }
}

@Composable
private fun ThemeGridCard(
    theme: AppThemeId,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val borderColor =
        if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }
    Surface(
        shape = themedCorner(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(if (selected) 2.dp else 1.dp, borderColor),
        modifier =
            modifier
                .testTag("theme_option_${theme.storageKey}")
                .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ThemePreviewSwatch(
                theme = theme,
                modifier = Modifier.fillMaxWidth().height(68.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(theme.nameRes()),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // The card is the click target, so the radio button only shows the state.
                ThemedRadioIndicator(selected = selected)
            }
        }
    }
}

@Composable
internal fun PtyThemePickerCard(selected: PtyTheme, onSelect: (PtyTheme) -> Unit) {
    Surface(
        shape = themedCorner(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("pty_theme_picker_card"),
    ) {
        Column(modifier = Modifier.padding(vertical = 12.dp).selectableGroup()) {
            Text(
                text = stringResource(R.string.settings_pty_theme),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = sectionTitleColor,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
            for (theme in PtyTheme.entries) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .testTag("pty_theme_option_${theme.storageKey}")
                            .selectable(
                                selected = theme == selected,
                                role = Role.RadioButton,
                                onClick = { onSelect(theme) },
                            )
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    ThemedRadioIndicator(selected = theme == selected)
                    Text(stringResource(theme.labelRes()))
                }
            }
        }
    }
}
