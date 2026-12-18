package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.SavedVmHost
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges

@Immutable
data class VmSwitcherUiState(
    val savedVms: List<SavedVmHost>,
    val activeConfig: ConnectionConfig,
    val connectionState: ConnectionState,
    val switchingHostKey: String? = null,
    val failedHostKey: String? = null,
    val errorMessage: String? = null,
)

@Immutable
data class VmSwitcherActions(
    val onSelectVm: (SavedVmHost) -> Unit = {},
    val onEditVm: (SavedVmHost) -> Unit = {},
    val onRemoveVm: (SavedVmHost) -> Unit = {},
    val onConnectAnotherVm: () -> Unit = {},
    val onDismiss: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VmSwitcherSheet(
    uiState: VmSwitcherUiState,
    actions: VmSwitcherActions,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = actions.onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        VmSwitcherContent(uiState = uiState, actions = actions)
    }
}

@Composable
internal fun VmSwitcherContent(
    uiState: VmSwitcherUiState,
    actions: VmSwitcherActions,
) {
    val savedVms = uiState.savedVms
    val activeConfig = uiState.activeConfig
    val connectionState = uiState.connectionState
    val switchingHostKey = uiState.switchingHostKey
    val failedHostKey = uiState.failedHostKey
    val errorMessage = uiState.errorMessage
    val isBusy = switchingHostKey != null
    val failedVm = failedHostKey?.let { key -> savedVms.firstOrNull { it.key == key } }

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .testTag("vm_switcher_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.vm_switcher_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.vm_switcher_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (!errorMessage.isNullOrBlank()) {
            Surface(
                shape = themedCorner(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("vm_switcher_error_banner"),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    if (failedVm != null) {
                        ThemedTextButton(
                            onClick = { actions.onEditVm(failedVm) },
                            enabled = !isBusy,
                            modifier = Modifier.testTag("vm_switcher_edit_failed_button"),
                        ) {
                            Text(stringResource(R.string.vm_switcher_edit_connection))
                        }
                    }
                }
            }
        }

        if (savedVms.isEmpty()) {
            Text(
                text = stringResource(R.string.vm_switcher_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            val listState = rememberLazyListState()
            LazyColumn(
                state = listState,
                modifier =
                    Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalFadingEdges(listState),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items = savedVms, key = { it.key }) { vm ->
                    val isActive = vm.matchesConfig(activeConfig)
                    val isSwitching = switchingHostKey == vm.key
                    SavedVmRow(
                        vm = vm,
                        isActive = isActive,
                        isConnected = isActive && connectionState == ConnectionState.CONNECTED,
                        isSwitching = isSwitching,
                        enabled = !isBusy,
                        onSelect = { actions.onSelectVm(vm) },
                        onRemove = { actions.onRemoveVm(vm) },
                    )
                }
            }
        }

        ThemedOutlinedButton(
            onClick = actions.onConnectAnotherVm,
            enabled = !isBusy,
            shape = themedCorner(12.dp),
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("vm_switcher_add_button"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.vm_switcher_add_vm))
        }
    }
}

@Composable
private fun SavedVmRow(
    vm: SavedVmHost,
    isActive: Boolean,
    isConnected: Boolean,
    isSwitching: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val borderColor =
        if (isActive) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
        } else {
            MaterialTheme.colorScheme.outlineVariant
        }
    val containerColor =
        if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        }
    val subtitleText =
        if (vm.hasToken) {
            "${vm.host}:${vm.port}"
        } else {
            "${vm.host}:${vm.port} · ${stringResource(R.string.vm_switcher_setup_needed)}"
        }

    Surface(
        shape = themedCorner(14.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier =
                    Modifier.weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(themedCorner(10.dp))
                        .clickable(enabled = enabled, role = Role.Button, onClick = onSelect)
                        .padding(vertical = 4.dp)
                        .testTag("vm_switcher_item_${vm.key}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SavedVmLeadingIndicator(
                    isActive = isActive,
                    isConnected = isConnected,
                    isSwitching = isSwitching,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = vm.displayName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (isActive) {
                            Text(
                                text = stringResource(R.string.vm_switcher_active_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (isActive) {
                Box(
                    modifier = Modifier.size(48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                IconButton(
                    onClick = onRemove,
                    enabled = enabled,
                    modifier = Modifier.testTag("vm_switcher_remove_${vm.key}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription =
                            stringResource(R.string.vm_switcher_remove_cd, vm.displayName),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SavedVmLeadingIndicator(
    isActive: Boolean,
    isConnected: Boolean,
    isSwitching: Boolean,
) {
    when {
        isSwitching -> {
            CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        isActive -> {
            Box(
                modifier =
                    Modifier.size(10.dp)
                        .clip(CircleShape)
                        .background(
                            if (isConnected) AppTheme.colors.success
                            else MaterialTheme.colorScheme.outline,
                        ),
            )
        }

        else -> {
            Icon(
                imageVector = AppIcons.Terminal,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}
