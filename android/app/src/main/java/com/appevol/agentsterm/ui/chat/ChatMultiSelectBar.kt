package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.themedCorner

@Composable
internal fun ChatMultiSelectTopBar(
    selectedCount: Int,
    allSelected: Boolean,
    onExit: () -> Unit,
    onToggleSelectAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth().testTag("chat_multi_select_top_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(
                    onClick = onExit,
                    modifier = Modifier.testTag("multi_select_exit_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.multi_select_exit),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text =
                        pluralStringResource(
                            R.plurals.multi_select_count,
                            selectedCount,
                            selectedCount,
                        ),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                ThemedTextButton(
                    onClick = onToggleSelectAll,
                    modifier = Modifier.testTag("multi_select_toggle_all_button"),
                ) {
                    Text(
                        text =
                            stringResource(
                                if (allSelected) R.string.multi_select_clear_all
                                else R.string.multi_select_select_all,
                            ),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
internal fun ChatMultiSelectBottomBar(
    hasCopyableSelection: Boolean,
    onCopy: () -> Unit,
    onForward: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val composer = AppTheme.composer
    Surface(
        color = composer.dockColor,
        tonalElevation = composer.dockTonalElevation,
        modifier =
            modifier.fillMaxWidth().navigationBarsPadding().testTag("chat_multi_select_bottom_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ThemedOutlinedButton(
                    onClick = onCopy,
                    enabled = hasCopyableSelection,
                    shape = themedCorner(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f).testTag("multi_select_copy_button"),
                ) {
                    Icon(
                        imageVector = AppIcons.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.message_action_copy),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                ThemedOutlinedButton(
                    onClick = onForward,
                    enabled = hasCopyableSelection,
                    shape = themedCorner(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    modifier = Modifier.weight(1f).testTag("multi_select_forward_button"),
                ) {
                    Icon(
                        imageVector = AppIcons.Forward,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.message_action_forward),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }
        }
    }
}
