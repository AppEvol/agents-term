package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.themedCorner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChangeFolderSheet(
    tabTitle: String,
    currentCwd: String,
    onLoadDirectories: suspend (String?) -> Result<FsListResponse>,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
    onLoadInitialDirectories: (suspend (String?) -> Result<FsListResponse>)? = null,
    onFilterDirectories: (suspend (path: String?, query: String?) -> Result<FsListResponse>)? =
        null,
    initialFsListing: FsListResponse? = null,
    saveError: String? = null,
    isSaving: Boolean = false,
    dismissRequested: Boolean = false,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    var didDismiss by remember { mutableStateOf(false) }
    val finishDismiss = remember {
        {
            if (!didDismiss) {
                didDismiss = true
                currentOnDismiss()
            }
        }
    }

    LaunchedEffect(dismissRequested) {
        if (dismissRequested && !didDismiss) {
            try {
                sheetState.hide()
            } finally {
                finishDismiss()
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = finishDismiss,
        sheetState = sheetState,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        ChangeFolderSheetContent(
            tabTitle = tabTitle,
            currentCwd = currentCwd,
            onLoadDirectories = onLoadDirectories,
            onSave = onSave,
            onLoadInitialDirectories = onLoadInitialDirectories,
            onFilterDirectories = onFilterDirectories,
            initialFsListing = initialFsListing,
            saveError = saveError,
            isSaving = isSaving || dismissRequested,
        )
    }
}

@Composable
internal fun ChangeFolderSheetContent(
    tabTitle: String,
    currentCwd: String,
    onLoadDirectories: suspend (String?) -> Result<FsListResponse>,
    onSave: (String) -> Unit,
    onLoadInitialDirectories: (suspend (String?) -> Result<FsListResponse>)? = null,
    onFilterDirectories: (suspend (path: String?, query: String?) -> Result<FsListResponse>)? =
        null,
    initialFsListing: FsListResponse? = null,
    saveError: String? = null,
    isSaving: Boolean = false,
) {
    val browserState =
        rememberVmDirectoryBrowserState(
            defaultCwd = currentCwd,
            initialFsListing = initialFsListing,
            onLoadDirectories = onLoadDirectories,
            onLoadInitialDirectories = onLoadInitialDirectories,
            onFilterDirectories = onFilterDirectories,
        )
    val candidatePath = browserState.currentPath
    val normalizedCurrent = remember(currentCwd) { normalizeFsPath(currentCwd) }
    val normalizedCandidate = normalizeFsPath(candidatePath)
    val canSave =
        !isSaving && candidatePath.isNotEmpty() && normalizedCandidate != normalizedCurrent

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .testTag("change_folder_sheet"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = stringResource(R.string.change_folder_sheet_title),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier =
                        Modifier.semantics { heading() }.testTag("change_folder_sheet_title"),
                )
                if (tabTitle.isNotBlank()) {
                    Text(
                        text = tabTitle,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            VmDirectoryBrowserSection(
                state = browserState,
                isPathError = !saveError.isNullOrBlank(),
                tags = VmDirectoryBrowserTags.ChangeFolder,
            )
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!saveError.isNullOrBlank()) {
                Surface(
                    shape = themedCorner(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier =
                        Modifier.fillMaxWidth()
                            .semantics(mergeDescendants = true) {}
                            .testTag("change_folder_error"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = AppIcons.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = saveError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            ThemedButton(
                onClick = { onSave(candidatePath) },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("change_folder_save"),
                shape = themedCorner(14.dp),
            ) {
                Text(
                    text =
                        stringResource(
                            if (isSaving) R.string.change_folder_saving_button
                            else R.string.change_folder_save_button,
                        ),
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}
