package com.appevol.agentsterm.ui.workspace

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.MAX_OPEN_TABS
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.data.resolveAgentModelCatalog
import com.appevol.agentsterm.reminders.ui.NewTabAttachedNotesSection
import com.appevol.agentsterm.reminders.ui.NotePickerSheet
import com.appevol.agentsterm.ui.agentIcon
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedFilterChip
import com.appevol.agentsterm.ui.theme.ThemedSwitch
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import com.appevol.agentsterm.ui.theme.verticalFadingEdges
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun newTabButtonLabel(
    canCreateTab: Boolean,
    @StringRes action: Int = R.string.action_new_tab,
): String =
    if (canCreateTab) {
        stringResource(action)
    } else {
        stringResource(R.string.tab_limit_reached, MAX_OPEN_TABS)
    }

internal fun resolveCwdBasename(path: String): String {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return ""
    val normalized = trimmed.trimEnd('/')
    if (normalized.isEmpty()) return "/"
    return normalized.substringAfterLast('/')
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewTabSheet(
    agents: List<AvailableAgentInfo>,
    defaultCwd: String,
    canCreateTab: Boolean,
    defaultSystemPromptForMode: (PermissionMode) -> String = { "" },
    onLoadDirectories: suspend (String?) -> Result<FsListResponse>,
    onDismiss: () -> Unit,
    onCreate:
        (
            agent: AgentKind,
            cwd: String,
            permissionMode: PermissionMode,
            title: String,
            model: String?,
            systemPrompt: String?,
            shellMode: ShellMode?,
        ) -> Unit,
    onLoadInitialDirectories: (suspend (String?) -> Result<FsListResponse>)? = null,
    onFilterDirectories: (suspend (path: String?, query: String?) -> Result<FsListResponse>)? =
        null,
    initialFsListing: FsListResponse? = null,
    createError: String? = null,
    isCreating: Boolean = false,
    dismissRequested: Boolean = false,
    throughput: List<ModelThroughput> = emptyList(),
    availableNotes: List<ReminderNote> = emptyList(),
    tabTitlesById: Map<String, String> = emptyMap(),
    preselectedNoteIds: List<String> = emptyList(),
    onCreateWithNotes:
        ((
            agent: AgentKind,
            cwd: String,
            permissionMode: PermissionMode,
            title: String,
            model: String?,
            systemPrompt: String?,
            shellMode: ShellMode?,
            attachedNoteIds: List<String>,
        ) -> Unit)? =
        null,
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
        NewTabSheetContent(
            agents = agents,
            throughput = throughput,
            defaultCwd = defaultCwd,
            canCreateTab = canCreateTab,
            defaultSystemPromptForMode = defaultSystemPromptForMode,
            onLoadDirectories = onLoadDirectories,
            onCreate = onCreate,
            onLoadInitialDirectories = onLoadInitialDirectories,
            onFilterDirectories = onFilterDirectories,
            initialFsListing = initialFsListing,
            createError = createError,
            isCreating = isCreating || dismissRequested,
            availableNotes = availableNotes,
            tabTitlesById = tabTitlesById,
            preselectedNoteIds = preselectedNoteIds,
            onCreateWithNotes = onCreateWithNotes,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NewTabSheetContent(
    agents: List<AvailableAgentInfo>,
    defaultCwd: String,
    canCreateTab: Boolean,
    defaultSystemPromptForMode: (PermissionMode) -> String = { "" },
    onLoadDirectories: suspend (String?) -> Result<FsListResponse>,
    onCreate:
        (
            agent: AgentKind,
            cwd: String,
            permissionMode: PermissionMode,
            title: String,
            model: String?,
            systemPrompt: String?,
            shellMode: ShellMode?,
        ) -> Unit,
    onLoadInitialDirectories: (suspend (String?) -> Result<FsListResponse>)? = null,
    onFilterDirectories: (suspend (path: String?, query: String?) -> Result<FsListResponse>)? =
        null,
    initialFsListing: FsListResponse? = null,
    createError: String? = null,
    isCreating: Boolean = false,
    throughput: List<ModelThroughput> = emptyList(),
    availableNotes: List<ReminderNote> = emptyList(),
    tabTitlesById: Map<String, String> = emptyMap(),
    preselectedNoteIds: List<String> = emptyList(),
    onCreateWithNotes:
        ((
            agent: AgentKind,
            cwd: String,
            permissionMode: PermissionMode,
            title: String,
            model: String?,
            systemPrompt: String?,
            shellMode: ShellMode?,
            attachedNoteIds: List<String>,
        ) -> Unit)? =
        null,
) {
    val initialCwd = remember { defaultCwd }
    val initialListing = remember { initialFsListing }
    var selectedAgent by remember {
        mutableStateOf(agents.firstOrNull { it.available }?.type ?: agents.firstOrNull()?.type)
    }
    var selectedModel by remember { mutableStateOf<String?>(null) }
    var selectedShellMode by remember { mutableStateOf(ShellMode.PTY) }
    var cwdField by remember {
        mutableStateOf(
            TextFieldValue(
                text = initialCwd,
                selection = TextRange(initialCwd.length),
            ),
        )
    }
    var permissionMode by remember { mutableStateOf(PermissionMode.FULL_ACCESS) }
    var customTitle by remember { mutableStateOf("") }
    var includeSystemPrompt by remember { mutableStateOf(true) }
    var systemPromptText by remember {
        mutableStateOf(defaultSystemPromptForMode(PermissionMode.FULL_ACCESS))
    }
    var showSystemPromptEditor by remember { mutableStateOf(false) }
    var selectedNoteIds by
        remember(preselectedNoteIds) { mutableStateOf(preselectedNoteIds.toSet()) }
    var showNotePicker by remember { mutableStateOf(false) }
    var fsListing by remember { mutableStateOf(initialListing) }
    var fsError by remember { mutableStateOf<String?>(null) }
    var dirFilterQuery by remember { mutableStateOf("") }
    var showDirFilter by remember { mutableStateOf(false) }
    var isFilteringDirs by remember { mutableStateOf(false) }
    var lastServerFilterKey by remember {
        mutableStateOf(initialListing?.path?.let { it to "" })
    }
    var browseGeneration by remember { mutableIntStateOf(0) }
    val dirRowState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val currentOnLoadInitialDirectories by rememberUpdatedState(onLoadInitialDirectories)
    val currentOnLoadDirectories by rememberUpdatedState(onLoadDirectories)
    val currentOnFilterDirectories by rememberUpdatedState(onFilterDirectories)
    val hasFilterLoader = onFilterDirectories != null

    LaunchedEffect(agents) {
        if (selectedAgent == null || agents.none { it.type == selectedAgent }) {
            selectedAgent = agents.firstOrNull { it.available }?.type ?: agents.firstOrNull()?.type
            selectedModel = null
        }
    }

    fun setCwdWithEndSelection(path: String) {
        cwdField =
            TextFieldValue(
                text = path,
                selection = TextRange(path.length),
            )
    }

    LaunchedEffect(initialCwd) {
        val generation = browseGeneration
        fsError = null
        val loader = currentOnLoadInitialDirectories ?: currentOnLoadDirectories
        loader(initialCwd)
            .onSuccess {
                if (browseGeneration != generation) return@onSuccess
                fsListing = it
                lastServerFilterKey = it.path to ""
                if (cwdField.text == initialCwd && it.path != cwdField.text) {
                    setCwdWithEndSelection(it.path)
                }
                fsError = null
            }
            .onFailure { err ->
                if (browseGeneration != generation) return@onFailure
                fsError = err.message ?: err::class.java.simpleName
            }
    }

    LaunchedEffect(fsListing?.path, dirFilterQuery, hasFilterLoader, browseGeneration) {
        val filterLoader = currentOnFilterDirectories ?: return@LaunchedEffect
        val activePath = fsListing?.path ?: return@LaunchedEffect
        val trimmed = dirFilterQuery.trim()
        val key = activePath to trimmed
        if (key == lastServerFilterKey) return@LaunchedEffect
        val generation = browseGeneration
        if (trimmed.isNotEmpty()) {
            delay(DIR_FILTER_DEBOUNCE_MS)
        }
        isFilteringDirs = true
        try {
            filterLoader(activePath, trimmed.ifEmpty { null })
                .onSuccess {
                    if (browseGeneration != generation) return@onSuccess
                    fsListing = it
                    lastServerFilterKey = it.path to trimmed
                    fsError = null
                }
                .onFailure { err ->
                    if (browseGeneration != generation) return@onFailure
                    fsError = err.message ?: err::class.java.simpleName
                }
        } finally {
            isFilteringDirs = false
        }
    }

    fun browseTo(targetPath: String) {
        val generation = browseGeneration + 1
        browseGeneration = generation
        lastServerFilterKey = fsListing?.path?.let { it to "" }
        dirFilterQuery = ""
        showDirFilter = false
        setCwdWithEndSelection(targetPath)
        fsError = null
        scope.launch {
            currentOnLoadDirectories(targetPath)
                .onSuccess {
                    if (browseGeneration != generation) return@onSuccess
                    fsListing = it
                    lastServerFilterKey = it.path to ""
                    setCwdWithEndSelection(it.path)
                    fsError = null
                    dirRowState.scrollToItem(0)
                }
                .onFailure { err ->
                    if (browseGeneration != generation) return@onFailure
                    fsError = err.message ?: err::class.java.simpleName
                }
        }
    }

    val listState = rememberLazyListState()

    val isShellSelected = selectedAgent?.isShell == true

    fun submitCreateTab() {
        val agent = selectedAgent ?: return
        if (!canCreateTab || isCreating) return
        val effectiveSystemPrompt =
            if (agent.isShell) {
                null
            } else if (includeSystemPrompt) {
                systemPromptText.trim()
            } else {
                ""
            }
        val effectiveShellMode =
            if (agent.isShell) {
                selectedShellMode
            } else {
                null
            }
        val effectiveNoteIds = if (agent.isShell) emptyList() else selectedNoteIds.toList()
        if (onCreateWithNotes != null) {
            onCreateWithNotes(
                agent,
                cwdField.text.trim(),
                permissionMode,
                customTitle.trim(),
                if (agent.isShell) null else selectedModel,
                effectiveSystemPrompt,
                effectiveShellMode,
                effectiveNoteIds,
            )
        } else {
            onCreate(
                agent,
                cwdField.text.trim(),
                permissionMode,
                customTitle.trim(),
                if (agent.isShell) null else selectedModel,
                effectiveSystemPrompt,
                effectiveShellMode,
            )
        }
    }

    Column(
        modifier =
            Modifier.fillMaxWidth().navigationBarsPadding().imePadding().testTag("new_tab_sheet"),
    ) {
        LazyColumn(
            state = listState,
            modifier =
                Modifier.fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalFadingEdges(listState)
                    .testTag("new_tab_sheet_list"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item(key = "title", contentType = "title") {
                Text(
                    text =
                        if (isShellSelected) {
                            stringResource(R.string.new_tab_shell_sheet_title)
                        } else {
                            stringResource(R.string.new_tab_sheet_title)
                        },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() }.testTag("new_tab_sheet_title"),
                )
            }

            // Tab type selector (2-column grid so all choices including Shell are immediately
            // visible)
            item(key = "agent_selector", contentType = "agent_selector") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.new_tab_agent_label),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Column(
                        modifier = Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        for (rowAgents in agents.chunked(2)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                for (agent in rowAgents) {
                                    val isSelected = selectedAgent == agent.type
                                    Surface(
                                        shape = themedCorner(14.dp),
                                        color =
                                            if (isSelected) {
                                                MaterialTheme.colorScheme.primaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.surfaceContainer
                                            },
                                        border =
                                            if (isSelected) {
                                                BorderStroke(
                                                    1.5.dp,
                                                    MaterialTheme.colorScheme.primary,
                                                )
                                            } else {
                                                BorderStroke(
                                                    1.dp,
                                                    MaterialTheme.colorScheme.outlineVariant,
                                                )
                                            },
                                        modifier =
                                            Modifier.weight(1f)
                                                .selectable(
                                                    selected = isSelected,
                                                    role = Role.RadioButton,
                                                    onClick = {
                                                        if (selectedAgent != agent.type) {
                                                            selectedAgent = agent.type
                                                            selectedModel = null
                                                        }
                                                    },
                                                )
                                                .testTag("agent_option_${agent.type.wireValue}"),
                                    ) {
                                        Column(modifier = Modifier.padding(12.dp)) {
                                            Icon(
                                                imageVector = agentIcon(agent.type),
                                                contentDescription = null,
                                                tint =
                                                    if (isSelected) {
                                                        MaterialTheme.colorScheme.primary
                                                    } else {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    },
                                                modifier = Modifier.size(20.dp),
                                            )
                                            Spacer(Modifier.height(6.dp))
                                            Text(
                                                text = agent.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text =
                                                    if (agent.available) agent.binary
                                                    else "not found",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = MonoFontFamily,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                color =
                                                    if (agent.available) {
                                                        MaterialTheme.colorScheme.onSurfaceVariant
                                                    } else {
                                                        MaterialTheme.colorScheme.error
                                                    },
                                            )
                                        }
                                    }
                                }
                                if (rowAgents.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

            // Shell mode selector (PTY by default) and capability description
            if (isShellSelected) {
                item(key = "shell_mode", contentType = "shell_mode") {
                    val isPtyMode = selectedShellMode == ShellMode.PTY
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.new_tab_shell_mode_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ThemedFilterChip(
                                selected = isPtyMode,
                                onClick = { selectedShellMode = ShellMode.PTY },
                                label = { Text(stringResource(R.string.new_tab_shell_mode_pty)) },
                                modifier = Modifier.testTag("new_tab_shell_mode_pty"),
                            )
                            ThemedFilterChip(
                                selected = !isPtyMode,
                                onClick = { selectedShellMode = ShellMode.COMMAND },
                                label = {
                                    Text(stringResource(R.string.new_tab_shell_mode_command))
                                },
                                modifier = Modifier.testTag("new_tab_shell_mode_command"),
                            )
                        }
                    }
                }
                item(key = "shell_description", contentType = "shell_description") {
                    val isPtyMode = selectedShellMode == ShellMode.PTY
                    val shellInfo = agents.firstOrNull { it.type.isShell }
                    val shellDescription =
                        if (isPtyMode) {
                            stringResource(R.string.new_tab_shell_pty_description)
                        } else {
                            shellInfo?.description?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.new_tab_shell_description_fallback)
                        }
                    val shellDetail =
                        if (isPtyMode) {
                            stringResource(R.string.new_tab_shell_pty_capabilities_detail)
                        } else {
                            stringResource(R.string.new_tab_shell_capabilities_detail)
                        }
                    Surface(
                        shape = themedCorner(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier =
                            Modifier.fillMaxWidth()
                                .semantics(mergeDescendants = true) {}
                                .testTag("new_tab_shell_description"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = AppIcons.Terminal,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 2.dp).size(18.dp),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = shellDescription,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = shellDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            // Working directory browser on VM
            item(key = "cwd_browser", contentType = "cwd_browser") {
                val activeFolderName = resolveCwdBasename(cwdField.text)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.new_tab_cwd_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (activeFolderName.isNotEmpty()) {
                            Surface(
                                shape = themedCorner(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                border =
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier =
                                    Modifier.widthIn(max = 180.dp)
                                        .semantics(mergeDescendants = true) {}
                                        .testTag("new_tab_cwd_basename"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = AppIcons.Folder,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = activeFolderName,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = MonoFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    val listing = fsListing
                    val isLoadingDirectories = listing == null && fsError == null
                    val isTruncated = listing?.truncated == true
                    val effectiveTotal =
                        listing?.let { maxOf(it.totalCount, it.directories.size) } ?: 0
                    val canToggleDirFilter =
                        !isTruncated && (effectiveTotal > DIR_META_THRESHOLD || showDirFilter)
                    val reserveParentSlot =
                        isLoadingDirectories &&
                            normalizeFsPath(cwdField.text).let { it.isNotEmpty() && it != "/" }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        ThemedTextField(
                            value = cwdField,
                            onValueChange = { cwdField = it },
                            singleLine = true,
                            isError =
                                !createError.isNullOrBlank() &&
                                    createError.contains("directory", ignoreCase = true),
                            modifier = Modifier.weight(1f).testTag("new_tab_cwd_input"),
                            shape = themedCorner(12.dp),
                            textStyle =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = MonoFontFamily,
                                ),
                        )
                        if (canToggleDirFilter) {
                            IconButton(
                                onClick = {
                                    if (showDirFilter) {
                                        showDirFilter = false
                                        dirFilterQuery = ""
                                    } else {
                                        showDirFilter = true
                                    }
                                },
                                modifier = Modifier.testTag("new_tab_dir_filter_toggle"),
                            ) {
                                Icon(
                                    imageVector =
                                        if (showDirFilter) {
                                            Icons.Rounded.Close
                                        } else {
                                            Icons.Rounded.Search
                                        },
                                    contentDescription =
                                        if (showDirFilter) {
                                            "Hide folder filter"
                                        } else {
                                            "Filter folders"
                                        },
                                )
                            }
                        }
                        val parentPath = listing?.parent
                        if (parentPath != null) {
                            IconButton(
                                onClick = { browseTo(parentPath) },
                                modifier = Modifier.testTag("parent_folder_button"),
                            ) {
                                Icon(
                                    imageVector = AppIcons.ArrowUpward,
                                    contentDescription =
                                        stringResource(R.string.action_parent_folder),
                                )
                            }
                        } else if (reserveParentSlot) {
                            Spacer(modifier = Modifier.size(DIR_ACTION_BUTTON_SIZE))
                        }
                    }
                    if (!fsError.isNullOrBlank()) {
                        Text(
                            text = "Directory listing error: $fsError",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    DirectorySubfoldersSection(
                        listing = listing,
                        isLoading = isLoadingDirectories,
                        currentCwd = cwdField.text,
                        dirFilterQuery = dirFilterQuery,
                        showDirFilter = showDirFilter,
                        isFilteringDirs = isFilteringDirs,
                        dirRowState = dirRowState,
                        onFilterQueryChange = { dirFilterQuery = it },
                        onSelectDirectory = ::browseTo,
                    )
                }
            }

            // Model selector (coding agents only)
            val activeAgent = selectedAgent
            if (activeAgent != null && !activeAgent.isShell) {
                item(key = "model_selector", contentType = "model_selector") {
                    val (availableModels, defaultModel) =
                        remember(activeAgent, agents) {
                            resolveAgentModelCatalog(activeAgent, agents)
                        }
                    val rates = rememberThroughputLabels(throughput, activeAgent)
                    val defaultChipText =
                        remember(defaultModel, availableModels) {
                            val defName = defaultModel?.let { defId ->
                                availableModels.firstOrNull { it.id == defId }?.name ?: defId
                            }
                            if (defName != null) "Default ($defName)" else "Default"
                        }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.new_tab_model_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val modelScrollState = rememberScrollState()
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .horizontalFadingEdges(modelScrollState, StripFadeLength)
                                    .horizontalScroll(modelScrollState)
                                    .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ThemedFilterChip(
                                selected = selectedModel == null,
                                onClick = { selectedModel = null },
                                label = {
                                    Text(
                                        listOfNotNull(defaultChipText, rates[defaultModel])
                                            .joinToString(" · "),
                                        maxLines = 1,
                                    )
                                },
                                modifier = Modifier.testTag("new_tab_model_default"),
                            )
                            for (option in availableModels) {
                                ThemedFilterChip(
                                    selected = selectedModel == option.id,
                                    onClick = { selectedModel = option.id },
                                    label = {
                                        Text(
                                            listOfNotNull(option.name, rates[option.id])
                                                .joinToString(" · "),
                                            maxLines = 1,
                                        )
                                    },
                                    modifier = Modifier.testTag("new_tab_model_${option.id}"),
                                )
                            }
                        }
                    }
                }
            }

            // Permission mode (coding agents only)
            if (!isShellSelected) {
                item(key = "permission_mode", contentType = "permission_mode") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.new_tab_permission_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            modifier = Modifier.selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            for (value in ORDERED_PERMISSION_MODES) {
                                ThemedFilterChip(
                                    selected = permissionMode == value,
                                    onClick = {
                                        if (permissionMode != value) {
                                            val prevDefault =
                                                defaultSystemPromptForMode(permissionMode).trim()
                                            permissionMode = value
                                            if (systemPromptText.trim() == prevDefault) {
                                                systemPromptText = defaultSystemPromptForMode(value)
                                            }
                                        }
                                    },
                                    label = { Text(value.displayLabel()) },
                                    modifier =
                                        Modifier.testTag("new_tab_permission_${value.wireValue}"),
                                )
                            }
                        }
                    }
                }
            }

            // System prompt (coding agents only)
            if (!isShellSelected) {
                item(key = "system_prompt", contentType = "system_prompt") {
                    val activeDefaultSystemPrompt = defaultSystemPromptForMode(permissionMode)
                    val trimmedPrompt = systemPromptText.trim()
                    val isEmptyEffective = !includeSystemPrompt || trimmedPrompt.isEmpty()
                    val isDefaultPrompt =
                        includeSystemPrompt && trimmedPrompt == activeDefaultSystemPrompt.trim()
                    Surface(
                        shape = themedCorner(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.new_tab_system_prompt_label),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        text =
                                            when {
                                                isEmptyEffective ->
                                                    stringResource(
                                                        R.string.new_tab_system_prompt_empty_hint,
                                                    )
                                                isDefaultPrompt ->
                                                    stringResource(
                                                        R.string.new_tab_system_prompt_default_hint,
                                                    )
                                                else ->
                                                    stringResource(
                                                        R.string.new_tab_system_prompt_custom_hint,
                                                    )
                                            },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                val systemPromptLabel =
                                    stringResource(R.string.new_tab_system_prompt_label)
                                ThemedSwitch(
                                    checked = includeSystemPrompt,
                                    onCheckedChange = { checked ->
                                        includeSystemPrompt = checked
                                        if (checked && systemPromptText.isBlank()) {
                                            systemPromptText = activeDefaultSystemPrompt
                                        }
                                        if (!checked) {
                                            showSystemPromptEditor = false
                                        }
                                    },
                                    modifier =
                                        Modifier.testTag("new_tab_system_prompt_switch").semantics {
                                            contentDescription = systemPromptLabel
                                        },
                                )
                            }

                            if (includeSystemPrompt) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    ThemedTextButton(
                                        onClick = {
                                            showSystemPromptEditor = !showSystemPromptEditor
                                        },
                                        modifier =
                                            Modifier.testTag("new_tab_system_prompt_toggle_editor"),
                                    ) {
                                        Text(
                                            text =
                                                if (showSystemPromptEditor) {
                                                    stringResource(
                                                        R.string.new_tab_system_prompt_hide,
                                                    )
                                                } else {
                                                    stringResource(
                                                        R.string.new_tab_system_prompt_edit,
                                                    )
                                                },
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Icon(
                                            imageVector =
                                                if (showSystemPromptEditor) {
                                                    AppIcons.ExpandLess
                                                } else {
                                                    AppIcons.ExpandMore
                                                },
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    if (!isDefaultPrompt) {
                                        ThemedTextButton(
                                            onClick = {
                                                systemPromptText = activeDefaultSystemPrompt
                                            },
                                            modifier =
                                                Modifier.testTag("new_tab_system_prompt_reset"),
                                        ) {
                                            Text(
                                                stringResource(
                                                    R.string.new_tab_system_prompt_reset,
                                                ),
                                            )
                                        }
                                    }
                                }

                                AnimatedVisibility(visible = showSystemPromptEditor) {
                                    ThemedTextField(
                                        value = systemPromptText,
                                        onValueChange = { systemPromptText = it },
                                        placeholder = {
                                            Text(
                                                stringResource(
                                                    R.string.new_tab_system_prompt_placeholder,
                                                ),
                                            )
                                        },
                                        minLines = 3,
                                        maxLines = 7,
                                        shape = themedCorner(12.dp),
                                        textStyle = MaterialTheme.typography.bodySmall,
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .testTag("new_tab_system_prompt_input"),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Optional attached notes (coding agents only)
            if (!isShellSelected && (availableNotes.isNotEmpty() || selectedNoteIds.isNotEmpty())) {
                item(key = "attached_notes", contentType = "attached_notes") {
                    val selectedNotes =
                        remember(availableNotes, selectedNoteIds) {
                            availableNotes.filter { it.id in selectedNoteIds }
                        }
                    NewTabAttachedNotesSection(
                        selectedNotes = selectedNotes,
                        onOpenPicker = { showNotePicker = true },
                        onRemoveNote = { noteId -> selectedNoteIds = selectedNoteIds - noteId },
                    )
                }
            }

            item(key = "tab_name", contentType = "tab_name") {
                ThemedTextField(
                    value = customTitle,
                    onValueChange = { customTitle = it },
                    label = { Text(stringResource(R.string.new_tab_name_label)) },
                    placeholder = { Text(stringResource(R.string.new_tab_name_placeholder)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submitCreateTab() }),
                    modifier = Modifier.fillMaxWidth().testTag("new_tab_name_input"),
                    shape = themedCorner(12.dp),
                )
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!createError.isNullOrBlank()) {
                Surface(
                    shape = themedCorner(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier =
                        Modifier.fillMaxWidth()
                            .semantics(mergeDescendants = true) {}
                            .testTag("new_tab_create_error"),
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
                            text = createError,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            ThemedButton(
                onClick = ::submitCreateTab,
                enabled = canCreateTab && !isCreating && selectedAgent != null,
                modifier = Modifier.fillMaxWidth().height(52.dp).testTag("create_tab_button"),
                shape = themedCorner(14.dp),
            ) {
                Text(
                    text =
                        if (isCreating) {
                            stringResource(R.string.new_tab_creating_button)
                        } else {
                            newTabButtonLabel(canCreateTab, R.string.new_tab_create_button)
                        },
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    if (showNotePicker && !isShellSelected) {
        NotePickerSheet(
            notes = availableNotes,
            initialSelectedIds = selectedNoteIds,
            currentTabId = null,
            tabTitlesById = tabTitlesById,
            onConfirm = { picked ->
                selectedNoteIds = picked.toSet()
                showNotePicker = false
            },
            onDismiss = { showNotePicker = false },
        )
    }
}

private const val DIR_FILTER_DEBOUNCE_MS = 150L
private const val DIR_META_THRESHOLD = 4
private val DIR_CHIPS_ROW_HEIGHT = 48.dp
private val DIR_ACTION_BUTTON_SIZE = 48.dp
private val DIR_PLACEHOLDER_CHIP_WIDTHS = listOf(84.dp, 108.dp, 92.dp)

@Composable
private fun DirectoryChipsLoadingPlaceholder() {
    Row(
        modifier =
            Modifier.fillMaxWidth().height(DIR_CHIPS_ROW_HEIGHT).testTag("new_tab_dir_loading"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val placeholderColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
        for (chipWidth in DIR_PLACEHOLDER_CHIP_WIDTHS) {
            Surface(
                shape = themedCorner(8.dp),
                color = placeholderColor,
                modifier = Modifier.width(chipWidth).height(32.dp),
            ) {}
        }
    }
}

@Composable
private fun DirectorySubfoldersSection(
    listing: FsListResponse?,
    isLoading: Boolean,
    currentCwd: String,
    dirFilterQuery: String,
    showDirFilter: Boolean,
    isFilteringDirs: Boolean,
    dirRowState: LazyListState,
    onFilterQueryChange: (String) -> Unit,
    onSelectDirectory: (String) -> Unit,
) {
    if (isLoading) {
        DirectoryChipsLoadingPlaceholder()
        return
    }
    val rawDirs = listing?.directories.orEmpty()
    val isTruncated = listing?.truncated == true
    val effectiveTotal = listing?.let { maxOf(it.totalCount, it.directories.size) } ?: 0
    val trimmedQuery = dirFilterQuery.trim()
    val visibleDirs =
        if (trimmedQuery.isEmpty()) {
            rawDirs
        } else {
            rawDirs.filter { it.name.contains(trimmedQuery, ignoreCase = true) }
        }
    val hasContent = rawDirs.isNotEmpty() || isTruncated || dirFilterQuery.isNotEmpty()
    if (!hasContent) return

    if (isTruncated) {
        val summaryText =
            if (effectiveTotal > rawDirs.size) {
                "Showing ${rawDirs.size} of $effectiveTotal folders"
            } else {
                "Showing first ${rawDirs.size} folders"
            }
        Text(
            text = summaryText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.testTag("new_tab_dir_truncated_notice"),
        )
    }

    val shouldShowFilterInput = showDirFilter || isTruncated || dirFilterQuery.isNotEmpty()
    if (shouldShowFilterInput) {
        ThemedTextField(
            value = dirFilterQuery,
            onValueChange = onFilterQueryChange,
            placeholder = {
                Text(
                    text = "Filter folders…",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
            },
            trailingIcon =
                if (dirFilterQuery.isNotEmpty()) {
                    {
                        IconButton(
                            onClick = { onFilterQueryChange("") },
                            modifier = Modifier.testTag("new_tab_dir_filter_clear"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.action_clear_search),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                } else {
                    null
                },
            singleLine = true,
            shape = themedCorner(12.dp),
            textStyle = MaterialTheme.typography.bodySmall,
            modifier = Modifier.fillMaxWidth().testTag("new_tab_dir_filter_input"),
        )
    }

    if (visibleDirs.isNotEmpty()) {
        val normalizedCwd = currentCwd.trim().trimEnd('/')
        LazyRow(
            state = dirRowState,
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalFadingEdges(dirRowState, StripFadeLength)
                    .testTag("new_tab_dir_chips"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(visibleDirs, key = { it.path }) { dir ->
                val isCurrentDir = normalizedCwd == dir.path.trimEnd('/')
                AssistChip(
                    onClick = { onSelectDirectory(dir.path) },
                    label = {
                        Text(
                            text = dir.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = AppIcons.Folder,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    modifier =
                        Modifier.semantics { selected = isCurrentDir }
                            .testTag("new_tab_dir_chip_${dir.name}"),
                )
            }
        }
    } else if (trimmedQuery.isNotEmpty() && !isFilteringDirs) {
        Text(
            text = "No folders match \"$trimmedQuery\"",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("new_tab_dir_no_matches"),
        )
    }
}
