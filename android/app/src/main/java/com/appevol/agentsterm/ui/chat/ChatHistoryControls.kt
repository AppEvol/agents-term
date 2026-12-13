package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.themedCorner

/**
 * Full-panel recovery state shown when a tab has history on the VM but its initial message fetch
 * failed, so the app never misrepresents unavailable history as an empty chat (#166).
 */
@Composable
internal fun HistoryUnavailableState(
    errorDetail: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier =
            modifier.fillMaxSize().padding(horizontal = 24.dp).testTag("chat_history_error_state"),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            imageVector = AppIcons.ErrorOutline,
            contentDescription = null,
            tint = AppTheme.colors.warning,
            modifier = Modifier.size(40.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.chat_history_error_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text =
                errorDetail?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.chat_history_error_subtitle),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        Spacer(Modifier.height(16.dp))
        ThemedButton(
            onClick = onRetry,
            shape = themedCorner(12.dp),
            modifier = Modifier.testTag("chat_history_retry_button"),
        ) {
            Text(text = stringResource(CoreUiR.string.action_retry))
        }
    }
}

/**
 * Top-of-feed banner shown when newer WebSocket messages are on screen before earlier history could
 * be loaded, or when a background catch-up refresh failed.
 */
@Composable
internal fun HistorySyncErrorBanner(
    isMissingEarlierHistory: Boolean,
    errorDetail: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxWidth().padding(bottom = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = themedCorner(12.dp),
            color = AppTheme.colors.warning.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.5f)),
            modifier =
                Modifier.fillMaxWidth().widthIn(max = 760.dp).testTag("chat_history_error_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = AppIcons.ErrorOutline,
                    contentDescription = null,
                    tint = AppTheme.colors.warning,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text =
                            stringResource(
                                if (isMissingEarlierHistory) {
                                    R.string.chat_history_partial_banner_title
                                } else {
                                    R.string.chat_history_sync_banner_title
                                },
                            ),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (!errorDetail.isNullOrBlank()) {
                        Text(
                            text = errorDetail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.testTag("chat_history_banner_retry_button"),
                ) {
                    Text(text = stringResource(CoreUiR.string.action_retry))
                }
            }
        }
    }
}

/** Top-of-feed control for loading older paginated message pages (`?before=`). */
@Composable
internal fun LoadEarlierMessagesHeader(
    isLoadingOlder: Boolean,
    errorDetail: String?,
    onLoadOlder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxWidth().padding(bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isLoadingOlder -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier =
                        Modifier.padding(vertical = 8.dp).testTag("chat_loading_earlier_indicator"),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.chat_history_loading_earlier),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            errorDetail != null -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.testTag("chat_load_earlier_error"),
                ) {
                    Text(
                        text = stringResource(R.string.chat_history_load_earlier_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.danger,
                    )
                    TextButton(
                        onClick = onLoadOlder,
                        modifier = Modifier.testTag("load_earlier_messages_button"),
                    ) {
                        Text(text = stringResource(CoreUiR.string.action_retry))
                    }
                }
            }

            else -> {
                OutlinedButton(
                    onClick = onLoadOlder,
                    shape = themedCorner(12.dp),
                    modifier = Modifier.testTag("load_earlier_messages_button"),
                ) {
                    Text(text = stringResource(R.string.chat_history_load_earlier))
                }
            }
        }
    }
}
