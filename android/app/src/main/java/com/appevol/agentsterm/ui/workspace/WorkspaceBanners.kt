package com.appevol.agentsterm.ui.workspace

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.isActiveOverlay
import com.appevol.agentsterm.data.isRestarting
import com.appevol.agentsterm.data.resolveTabLatestDetail
import com.appevol.agentsterm.data.resolveTabTaskSummary
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.SectionCaptionRole
import com.appevol.agentsterm.ui.theme.ThemedSummaryCard
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.sectionCaptionStyle
import com.appevol.agentsterm.ui.theme.statusColor
import com.appevol.agentsterm.ui.theme.statusLabel
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.updates.DaemonAutoRollbackBanner
import com.appevol.agentsterm.updates.DaemonBreakglassRecoveryBanner
import com.appevol.agentsterm.updates.DaemonCompatibilityInfo
import com.appevol.agentsterm.updates.DaemonUpdateActions
import com.appevol.agentsterm.updates.DaemonUpdateDialog
import com.appevol.agentsterm.updates.DaemonUpdateStatusBanner
import com.appevol.agentsterm.updates.triggerBreakglassSshRevert
import kotlinx.coroutines.flow.StateFlow

private val MD_CODE_FENCE_RE = Regex("""(?:```+|~~~+)[A-Za-z0-9_+-]*""")
private val MD_IMAGE_RE = Regex("""!\[([^\]\n]*)]\([^)\n]*\)""")
private val MD_LINK_RE = Regex("""\[([^\]\n]+)]\([^)\n]*\)""")
private val MD_REF_LINK_RE = Regex("""\[([^\]\n]+)]\[[^\]\n]*]""")
private val MD_TRUNCATED_LINK_RE = Regex("""\[([^\]\n]+)]\(https?://\S*$""")
private val MD_INLINE_CODE_RE = Regex("""`+([^`\n]+)`+""")
private val MD_LINE_HEADING_RE = Regex("""(?m)^\s*#{1,6}\s+""")
private val MD_INLINE_HEADING_RE = Regex("""(?<=\s)#{2,6}\s+""")
private val MD_TRAILING_HEADING_RE = Regex("""(?m)\s+#{1,6}\s*$""")
private val MD_BLOCKQUOTE_RE = Regex("""(?m)^\s*(?:>\s*)+""")
private val MD_LIST_BULLET_RE = Regex("""(?m)^\s*[-*+]\s+(?:\[[ xX]]\s+)?""")
private val MD_STRIKETHROUGH_RE = Regex("""~~([^~\n]+)~~""")
private val MD_BOLD_STAR_RE = Regex("""\*\*((?:(?!\*\*).)+?)\*\*""")
private val MD_BOLD_UNDERSCORE_RE = Regex("""(?<!\w)__((?:(?!__).)+?)__(?!\w)""")
private val MD_ITALIC_STAR_RE = Regex("""\*([^\s*](?:[^*]*?[^\s*])?)\*""")
private val MD_ITALIC_UNDERSCORE_RE = Regex("""(?<!\w)_([^\s_](?:[^_]*?[^\s_])?)_(?!\w)""")
private val MD_UNCLOSED_BOLD_RE = Regex("""(?<!\S)\*\*(?=\S)""")
private val MD_ESCAPED_PUNCT_RE = Regex("""\\([\\`*_{}\[\]()#+\-.!~])""")
private val PREVIEW_WHITESPACE_RE = Regex("""\s+""")

internal fun stripMarkdownForPreview(raw: String): String {
    var text = raw.replace("\r\n", "\n")
    text = MD_CODE_FENCE_RE.replace(text, " ")
    text = MD_IMAGE_RE.replace(text, "$1")
    text = MD_LINK_RE.replace(text, "$1")
    text = MD_REF_LINK_RE.replace(text, "$1")
    text = MD_TRUNCATED_LINK_RE.replace(text, "$1")
    text = MD_INLINE_CODE_RE.replace(text, "$1")
    text = text.replace("`", "")
    text = MD_BLOCKQUOTE_RE.replace(text, "")
    text = MD_LIST_BULLET_RE.replace(text, "")
    text = MD_LINE_HEADING_RE.replace(text, "")
    text = MD_INLINE_HEADING_RE.replace(text, "")
    text = MD_TRAILING_HEADING_RE.replace(text, "")
    text = MD_STRIKETHROUGH_RE.replace(text, "$1")
    text = MD_BOLD_STAR_RE.replace(text, "$1")
    text = MD_BOLD_UNDERSCORE_RE.replace(text, "$1")
    text = MD_ITALIC_STAR_RE.replace(text, "$1")
    text = MD_ITALIC_UNDERSCORE_RE.replace(text, "$1")
    text = MD_UNCLOSED_BOLD_RE.replace(text, "")
    text = MD_ESCAPED_PUNCT_RE.replace(text, "$1")
    return PREVIEW_WHITESPACE_RE.replace(text, " ").trim()
}

@Composable
internal fun WorkspaceStatusBanners(
    state: WorkspaceChromeState,
    uiState: WorkspaceChromeUiState,
    daemonCompat: DaemonCompatibilityInfo,
    daemonIdentity: String?,
    onOpenDaemonDialog: (DaemonUpdateDialog) -> Unit,
    onCopyRollbackCommand: (String) -> Unit,
    actions: WorkspaceActions,
    daemonUpdateActions: DaemonUpdateActions,
) {
    var dismissedOutdatedDaemonKey by remember { mutableStateOf<String?>(null) }
    val updateDaemonAction = actions.onUpdateDaemon ?: actions.onOpenSettings

    // Connection warning strip when offline, auth-rejected, or reconnecting
    if (state.connectionState != ConnectionState.CONNECTED) {
        ConnectionStatusStrip(state = state, uiState = uiState, actions = actions)

        if (uiState.daemonUpdateUiState.reconnectTimedOutAfterUpdate) {
            DaemonBreakglassRecoveryBanner(
                daemonPort = state.config.port,
                onOpenRevertViaSsh = {
                    triggerBreakglassSshRevert(
                        sshProfile = uiState.sshProfile,
                        connectionConfig = state.config,
                        daemonUpdateActions = daemonUpdateActions,
                        onOpenDialog = {
                            onOpenDaemonDialog(DaemonUpdateDialog.BREAKGLASS_SSH_ROLLBACK)
                        },
                    )
                },
                onCopyCommand = onCopyRollbackCommand,
            )
        }
    }

    // Live daemon self-update progress, deferred restart, or error strip
    val hideTimedOutRestart =
        uiState.daemonUpdateUiState.reconnectTimedOutAfterUpdate &&
            state.daemonUpdateStatus?.isRestarting == true
    val hasActiveStatus = state.daemonUpdateStatus?.isActiveOverlay == true && !hideTimedOutRestart
    val hasActiveUpdateOverlay =
        hasActiveStatus ||
            uiState.daemonUpdateUiState.isSubmitting ||
            !uiState.daemonUpdateUiState.localError.isNullOrBlank()
    if (hasActiveUpdateOverlay) {
        DaemonUpdateStatusBanner(
            status = state.daemonUpdateStatus,
            localError = uiState.daemonUpdateUiState.localError,
            isSubmitting = uiState.daemonUpdateUiState.isSubmitting,
            onRequestForceRestart = { onOpenDaemonDialog(DaemonUpdateDialog.FORCE_RESTART) },
            onCancelPending = daemonUpdateActions.onCancelPendingUpdate,
            onRetry = daemonUpdateActions.onStartSelfUpdate,
            onOpenSshSetup = daemonUpdateActions.onOpenSshSetup,
            onDismissError = daemonUpdateActions.onDismissUpdateError,
        )
    }

    // Auto-rollback notice from previous failed daemon update
    val autoRollbackError = daemonCompat.lastAutoRollbackError
    val autoRollbackKey =
        remember(daemonIdentity, autoRollbackError) {
            if (autoRollbackError != null) "${daemonIdentity.orEmpty()}|$autoRollbackError"
            else null
        }
    val canShowConnectedBanner =
        state.connectionState == ConnectionState.CONNECTED && !hasActiveUpdateOverlay
    val isAutoRollbackVisible =
        autoRollbackError != null &&
            autoRollbackKey != null &&
            uiState.daemonUpdateUiState.dismissedAutoRollbackErrorKey != autoRollbackKey
    if (canShowConnectedBanner && isAutoRollbackVisible) {
        DaemonAutoRollbackBanner(
            errorText = autoRollbackError,
            onRetry = daemonUpdateActions.onStartSelfUpdate,
            onDismiss = { daemonUpdateActions.onDismissAutoRollbackError(autoRollbackKey) },
        )
    }

    // Outdated / mismatched VM daemon banner (wait-for-tap)
    val isOutdatedUndismissed =
        daemonCompat.isOutdated &&
            daemonIdentity != null &&
            dismissedOutdatedDaemonKey != daemonIdentity
    if (canShowConnectedBanner && isOutdatedUndismissed) {
        OutdatedDaemonBanner(
            daemonCompat = daemonCompat,
            onUpdate = updateDaemonAction,
            onDismiss = { dismissedOutdatedDaemonKey = daemonIdentity },
        )
    }

    // Restart-interrupted tabs recovery banner (5s auto-continue countdown or manual resume)
    if (
        state.connectionState == ConnectionState.CONNECTED &&
            uiState.interruptedTabsUiState.hasInterruptedTabs
    ) {
        InterruptedTabsBanner(
            uiState = uiState.interruptedTabsUiState,
            onContinueNow = actions.onContinueInterruptedTabs,
            onCancelAutoContinue = actions.onCancelAutoContinueInterruptedTabs,
            onDismiss = actions.onDismissInterruptedTabs,
        )
    }
}

@Composable
internal fun InterruptedTabsBanner(
    uiState: InterruptedTabsUiState,
    onContinueNow: () -> Unit,
    onCancelAutoContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val count = uiState.interruptedTabs.size
    if (count == 0) return
    val countdown = uiState.countdownSecondsRemaining
    val isCountingDown = countdown != null && !uiState.isContinuing
    val bgColor =
        if (isCountingDown || uiState.isContinuing) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            AppTheme.colors.warning.copy(alpha = 0.2f)
        }
    val contentColor =
        if (isCountingDown || uiState.isContinuing) {
            MaterialTheme.colorScheme.onPrimaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        }

    Surface(
        color = bgColor,
        modifier = Modifier.fillMaxWidth().testTag("interrupted_tabs_banner"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (uiState.isContinuing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = contentColor,
                )
            } else {
                Icon(
                    imageVector =
                        if (isCountingDown) Icons.Rounded.Refresh else Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = if (isCountingDown) contentColor else AppTheme.colors.warning,
                    modifier = Modifier.size(16.dp),
                )
            }

            val message =
                when {
                    uiState.isContinuing ->
                        pluralStringResource(
                            R.plurals.status_interrupted_tabs_continuing,
                            count,
                            count,
                        )

                    countdown != null ->
                        pluralStringResource(
                            R.plurals.status_interrupted_tabs_countdown,
                            count,
                            count,
                            countdown,
                        )

                    else ->
                        pluralStringResource(R.plurals.status_interrupted_tabs_ready, count, count)
                }

            Text(
                text = message,
                style = MaterialTheme.typography.labelSmall,
                color = contentColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )

            if (!uiState.isContinuing) {
                ThemedTextButton(
                    onClick = onContinueNow,
                    modifier = Modifier.testTag("banner_continue_interrupted_button"),
                ) {
                    Text(
                        text =
                            when {
                                isCountingDown -> stringResource(R.string.action_continue_now)
                                count > 1 -> stringResource(R.string.action_continue_all)
                                else -> stringResource(R.string.action_continue)
                            },
                    )
                }
                if (isCountingDown) {
                    ThemedTextButton(
                        onClick = onCancelAutoContinue,
                        modifier = Modifier.testTag("banner_cancel_auto_continue_button"),
                    ) {
                        Text(stringResource(CoreUiR.string.action_cancel))
                    }
                } else {
                    IconButton(
                        onClick = onDismiss,
                        modifier =
                            Modifier.size(30.dp).testTag("banner_dismiss_interrupted_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_dismiss),
                            tint = contentColor,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusStrip(
    state: WorkspaceChromeState,
    uiState: WorkspaceChromeUiState,
    actions: WorkspaceActions,
) {
    val isAuthError = state.connectionState == ConnectionState.AUTH_ERROR
    Surface(
        color =
            when (state.connectionState) {
                ConnectionState.CONNECTING -> MaterialTheme.colorScheme.primaryContainer
                ConnectionState.AUTH_ERROR -> MaterialTheme.colorScheme.errorContainer
                else -> AppTheme.colors.warning.copy(alpha = 0.2f)
            },
        modifier = Modifier.fillMaxWidth().testTag("connection_banner"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (isAuthError) Icons.Rounded.Lock else AppIcons.WifiOff,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text =
                    when {
                        uiState.daemonUpdateUiState.awaitingReconnectAfterRestart &&
                            !uiState.daemonUpdateUiState.reconnectTimedOutAfterUpdate ->
                            stringResource(R.string.status_daemon_update_restarting)

                        state.connectionState == ConnectionState.CONNECTING ->
                            stringResource(R.string.status_connecting_to, state.config.host)

                        state.connectionState == ConnectionState.AUTH_ERROR ->
                            stringResource(R.string.status_auth_error)

                        else ->
                            state.connectionError
                                ?: stringResource(R.string.status_disconnected_default)
                    },
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (isAuthError) {
                ThemedTextButton(
                    onClick = actions.onOpenSettings,
                    modifier = Modifier.testTag("banner_repair_button"),
                ) {
                    Text(stringResource(R.string.action_repair_connection))
                }
            } else if (state.connectionState != ConnectionState.CONNECTING) {
                IconButton(
                    onClick = actions.onReconnect,
                    modifier = Modifier.testTag("banner_reconnect_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = stringResource(CoreUiR.string.action_retry),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun OutdatedDaemonBanner(
    daemonCompat: DaemonCompatibilityInfo,
    onUpdate: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = AppTheme.colors.warning.copy(alpha = 0.2f),
        modifier = Modifier.fillMaxWidth().testTag("outdated_daemon_banner"),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Warning,
                contentDescription = null,
                tint = AppTheme.colors.warning,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text =
                    if (daemonCompat.isBuildMismatch) {
                        stringResource(
                            R.string.status_daemon_build_mismatch,
                            daemonCompat.daemonVersionLabel,
                            daemonCompat.expectedReleaseTag.ifBlank {
                                daemonCompat.appVersionLabel
                            },
                        )
                    } else {
                        stringResource(
                            R.string.status_daemon_outdated,
                            daemonCompat.daemonVersionLabel,
                        )
                    },
                style = MaterialTheme.typography.labelSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            ThemedTextButton(
                onClick = onUpdate,
                modifier = Modifier.testTag("banner_update_daemon_button"),
            ) {
                Text(stringResource(R.string.action_update_daemon))
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp).testTag("banner_dismiss_outdated_daemon_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.action_dismiss_daemon_warning),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
internal fun ActiveTabSummaryBanner(
    activeTab: TabRecord?,
    showTaskSummary: Boolean,
    showTaskSummaryWhenEmpty: Boolean,
    imeVisible: Boolean,
    activeTabFinished: Boolean,
    activeStatusDetailFlow: StateFlow<String?>? = null,
    activeTabHistoryFlow: StateFlow<com.appevol.agentsterm.data.TabHistoryUiState>? = null,
    onClick: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val activeTaskSummary = remember(activeTab) { activeTab?.let(::resolveTabTaskSummary) }
    val shouldDisplayTaskSummary =
        activeTab != null &&
            showTaskSummary &&
            !imeVisible &&
            (activeTaskSummary != null || showTaskSummaryWhenEmpty)
    AnimatedVisibility(
        visible = shouldDisplayTaskSummary,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        if (activeTab != null) {
            val liveStatusDetail =
                if (activeStatusDetailFlow != null) {
                    activeStatusDetailFlow.collectAsStateWithLifecycle().value
                } else {
                    activeTab.statusDetail
                }
            val displayTab =
                if (liveStatusDetail == activeTab.statusDetail) {
                    activeTab
                } else {
                    activeTab.copy(statusDetail = liveStatusDetail)
                }
            val isSyncingLatest =
                activeTabHistoryFlow?.collectAsStateWithLifecycle()?.value?.isSyncingLatest == true
            TabTaskSummaryCard(
                tab = displayTab,
                taskSummary = activeTaskSummary,
                isTaskFinished = activeTabFinished,
                isSyncingLatest = isSyncingLatest,
                onClick = onClick,
                onDismiss = onDismiss,
            )
        }
    }
}

@Composable
private fun TabTaskSummaryCard(
    tab: TabRecord,
    taskSummary: String?,
    isTaskFinished: Boolean = false,
    isSyncingLatest: Boolean = false,
    onClick: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    var expanded by remember(tab.id, taskSummary) { mutableStateOf(false) }
    var isOverflowing by remember(tab.id, taskSummary) { mutableStateOf(false) }
    val latestDetail =
        remember(tab.status, tab.statusDetail, tab.lastMessagePreview, taskSummary) {
            val raw = resolveTabLatestDetail(tab, taskSummary) ?: return@remember null
            if (tab.status == TabStatus.IDLE || tab.status == TabStatus.DONE) {
                stripMarkdownForPreview(raw).takeIf { cleaned ->
                    cleaned.isNotEmpty() &&
                        !cleaned.equals(taskSummary?.trim().orEmpty(), ignoreCase = true)
                }
            } else {
                raw
            }
        }
    val displayStatus =
        when {
            isTaskFinished -> TabStatus.DONE
            tab.status == TabStatus.DONE -> TabStatus.IDLE
            else -> tab.status
        }
    val badgeColor =
        when {
            isTaskFinished -> AppTheme.colors.success
            isSyncingLatest && tab.status == TabStatus.DONE -> MaterialTheme.colorScheme.primary
            else -> statusColor(displayStatus, AppTheme.colors)
        }
    val badgeLabel =
        if (!isTaskFinished && isSyncingLatest && tab.status == TabStatus.DONE) {
            stringResource(R.string.tab_status_syncing)
        } else {
            statusLabel(displayStatus)
        }

    Surface(
        color = AppTheme.surfaces.inlineBarContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ThemedSummaryCard(
            onClick = onClick,
            onClickLabel =
                if (onClick != null) stringResource(R.string.action_scroll_to_top) else null,
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .testTag("tab_task_summary_card"),
        ) {
            Column(
                modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = AppIcons.AutoAwesome,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.task_summary_label).uppercase(),
                        style = sectionCaptionStyle(SectionCaptionRole.CARD_EYEBROW),
                    )
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = themedCorner(6.dp),
                        color = badgeColor.copy(alpha = 0.16f),
                    ) {
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp).testTag("dismiss_task_summary_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription =
                                stringResource(R.string.action_dismiss_task_summary),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }

                if (taskSummary != null) {
                    Text(
                        text = taskSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = if (expanded) 8 else 3,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = { layout ->
                            if (!expanded) {
                                isOverflowing = layout.hasVisualOverflow
                            }
                        },
                        modifier =
                            Modifier.fillMaxWidth()
                                .padding(end = 6.dp)
                                .testTag("tab_task_summary_text"),
                    )
                    if (isOverflowing || expanded) {
                        Text(
                            text =
                                stringResource(
                                    if (expanded) R.string.task_summary_show_less
                                    else R.string.task_summary_show_more,
                                ),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier =
                                Modifier.clickable { expanded = !expanded }
                                    .testTag("toggle_task_summary_expand"),
                        )
                    }
                } else {
                    Text(
                        text = stringResource(R.string.task_summary_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(end = 6.dp).testTag("tab_task_summary_empty"),
                    )
                }

                if (latestDetail != null) {
                    val latestText =
                        if (tab.status == TabStatus.IDLE) {
                            stringResource(R.string.task_summary_latest_prefix, latestDetail)
                        } else {
                            latestDetail
                        }
                    Text(
                        text = latestText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp).testTag("tab_task_summary_latest"),
                    )
                }
            }
        }
    }
}
