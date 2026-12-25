package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.normalizeFsPath
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedTextField
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val DIR_FILTER_DEBOUNCE_MS = 150L
private const val DIR_META_THRESHOLD = 4
private val DIR_CHIPS_ROW_HEIGHT = 48.dp
private val DIR_ACTION_BUTTON_SIZE = 48.dp
private val DIR_PLACEHOLDER_CHIP_WIDTHS = listOf(84.dp, 108.dp, 92.dp)

internal fun resolveCwdBasename(path: String): String {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return ""
    val normalized = trimmed.trimEnd('/')
    if (normalized.isEmpty()) return "/"
    return normalized.substringAfterLast('/')
}

@Immutable
internal data class VmDirectoryBrowserTags(
    val basenameTag: String = "new_tab_cwd_basename",
    val inputTag: String = "new_tab_cwd_input",
    val filterToggleTag: String = "new_tab_dir_filter_toggle",
    val parentButtonTag: String = "parent_folder_button",
    val loadingTag: String = "new_tab_dir_loading",
    val truncatedNoticeTag: String = "new_tab_dir_truncated_notice",
    val filterInputTag: String = "new_tab_dir_filter_input",
    val filterClearTag: String = "new_tab_dir_filter_clear",
    val chipsRowTag: String = "new_tab_dir_chips",
    val chipTagPrefix: String = "new_tab_dir_chip_",
    val noMatchesTag: String = "new_tab_dir_no_matches",
) {
    companion object {
        val NewTab = VmDirectoryBrowserTags()

        val ChangeFolder =
            VmDirectoryBrowserTags(
                basenameTag = "change_folder_cwd_basename",
                inputTag = "change_folder_cwd_input",
                filterToggleTag = "change_folder_dir_filter_toggle",
                parentButtonTag = "change_folder_parent_button",
                loadingTag = "change_folder_dir_loading",
                truncatedNoticeTag = "change_folder_dir_truncated_notice",
                filterInputTag = "change_folder_dir_filter_input",
                filterClearTag = "change_folder_dir_filter_clear",
                chipsRowTag = "change_folder_dir_chips",
                chipTagPrefix = "change_folder_dir_chip_",
                noMatchesTag = "change_folder_dir_no_matches",
            )
    }
}

@Stable
internal class VmDirectoryBrowserState(
    initialCwd: String,
    initialFsListing: FsListResponse?,
    val dirRowState: LazyListState,
    private val scope: CoroutineScope,
    private val loadDirectories: () -> suspend (String?) -> Result<FsListResponse>,
) {
    var cwdField by
        mutableStateOf(TextFieldValue(text = initialCwd, selection = TextRange(initialCwd.length)))
        internal set

    var fsListing by mutableStateOf(initialFsListing)
        internal set

    var fsError by mutableStateOf<String?>(null)
        internal set

    var dirFilterQuery by mutableStateOf("")
        internal set

    var showDirFilter by mutableStateOf(false)
        internal set

    var isFilteringDirs by mutableStateOf(false)
        internal set

    internal var lastServerFilterKey by mutableStateOf(initialFsListing?.path?.let { it to "" })

    internal var browseGeneration by mutableIntStateOf(0)

    val currentPath: String
        get() = cwdField.text.trim()

    fun setCwdWithEndSelection(path: String) {
        cwdField = TextFieldValue(text = path, selection = TextRange(path.length))
    }

    fun onCwdFieldChange(value: TextFieldValue) {
        cwdField = value
    }

    fun toggleFilter() {
        if (showDirFilter) {
            showDirFilter = false
            dirFilterQuery = ""
        } else {
            showDirFilter = true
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
            loadDirectories()(targetPath)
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
}

@Composable
internal fun rememberVmDirectoryBrowserState(
    defaultCwd: String,
    initialFsListing: FsListResponse?,
    onLoadDirectories: suspend (String?) -> Result<FsListResponse>,
    onLoadInitialDirectories: (suspend (String?) -> Result<FsListResponse>)? = null,
    onFilterDirectories: (suspend (path: String?, query: String?) -> Result<FsListResponse>)? =
        null,
): VmDirectoryBrowserState {
    val initialCwd = remember { defaultCwd }
    val initialListing = remember { initialFsListing }
    val dirRowState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val currentOnLoadInitialDirectories by rememberUpdatedState(onLoadInitialDirectories)
    val currentOnLoadDirectories by rememberUpdatedState(onLoadDirectories)
    val currentOnFilterDirectories by rememberUpdatedState(onFilterDirectories)
    val hasFilterLoader = onFilterDirectories != null

    val state =
        remember(initialCwd, initialListing, dirRowState, scope) {
            VmDirectoryBrowserState(
                initialCwd = initialCwd,
                initialFsListing = initialListing,
                dirRowState = dirRowState,
                scope = scope,
                loadDirectories = { currentOnLoadDirectories },
            )
        }

    LaunchedEffect(initialCwd) {
        val generation = state.browseGeneration
        state.fsError = null
        val loader = currentOnLoadInitialDirectories ?: currentOnLoadDirectories
        loader(initialCwd)
            .onSuccess {
                if (state.browseGeneration != generation) return@onSuccess
                state.fsListing = it
                state.lastServerFilterKey = it.path to ""
                if (state.cwdField.text == initialCwd && it.path != state.cwdField.text) {
                    state.setCwdWithEndSelection(it.path)
                }
                state.fsError = null
            }
            .onFailure { err ->
                if (state.browseGeneration != generation) return@onFailure
                state.fsError = err.message ?: err::class.java.simpleName
            }
    }

    LaunchedEffect(
        state.fsListing?.path,
        state.dirFilterQuery,
        hasFilterLoader,
        state.browseGeneration,
    ) {
        val filterLoader = currentOnFilterDirectories ?: return@LaunchedEffect
        val activePath = state.fsListing?.path ?: return@LaunchedEffect
        val trimmed = state.dirFilterQuery.trim()
        val key = activePath to trimmed
        if (key == state.lastServerFilterKey) return@LaunchedEffect
        val generation = state.browseGeneration
        if (trimmed.isNotEmpty()) {
            delay(DIR_FILTER_DEBOUNCE_MS)
        }
        state.isFilteringDirs = true
        try {
            filterLoader(activePath, trimmed.ifEmpty { null })
                .onSuccess {
                    if (state.browseGeneration != generation) return@onSuccess
                    state.fsListing = it
                    state.lastServerFilterKey = it.path to trimmed
                    state.fsError = null
                }
                .onFailure { err ->
                    if (state.browseGeneration != generation) return@onFailure
                    state.fsError = err.message ?: err::class.java.simpleName
                }
        } finally {
            state.isFilteringDirs = false
        }
    }

    return state
}

@Composable
internal fun VmDirectoryBrowserSection(
    state: VmDirectoryBrowserState,
    isPathError: Boolean = false,
    tags: VmDirectoryBrowserTags = VmDirectoryBrowserTags.NewTab,
) {
    val activeFolderName = resolveCwdBasename(state.cwdField.text)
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
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier =
                        Modifier.widthIn(max = 180.dp)
                            .semantics(mergeDescendants = true) {}
                            .testTag(tags.basenameTag),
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
        val listing = state.fsListing
        val isLoadingDirectories = listing == null && state.fsError == null
        val isTruncated = listing?.truncated == true
        val effectiveTotal = listing?.let { maxOf(it.totalCount, it.directories.size) } ?: 0
        val canToggleDirFilter =
            !isTruncated && (effectiveTotal > DIR_META_THRESHOLD || state.showDirFilter)
        val reserveParentSlot =
            isLoadingDirectories &&
                normalizeFsPath(state.cwdField.text).let { it.isNotEmpty() && it != "/" }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ThemedTextField(
                value = state.cwdField,
                onValueChange = state::onCwdFieldChange,
                singleLine = true,
                isError = isPathError,
                modifier = Modifier.weight(1f).testTag(tags.inputTag),
                shape = themedCorner(12.dp),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
            )
            if (canToggleDirFilter) {
                IconButton(
                    onClick = state::toggleFilter,
                    modifier = Modifier.testTag(tags.filterToggleTag),
                ) {
                    Icon(
                        imageVector =
                            if (state.showDirFilter) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription =
                            if (state.showDirFilter) "Hide folder filter" else "Filter folders",
                    )
                }
            }
            val parentPath = listing?.parent
            if (parentPath != null) {
                IconButton(
                    onClick = { state.browseTo(parentPath) },
                    modifier = Modifier.testTag(tags.parentButtonTag),
                ) {
                    Icon(
                        imageVector = AppIcons.ArrowUpward,
                        contentDescription = stringResource(R.string.action_parent_folder),
                    )
                }
            } else if (reserveParentSlot) {
                Spacer(modifier = Modifier.size(DIR_ACTION_BUTTON_SIZE))
            }
        }
        if (!state.fsError.isNullOrBlank()) {
            Text(
                text = "Directory listing error: ${state.fsError}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        DirectorySubfoldersSection(
            state = state,
            isLoading = isLoadingDirectories,
            tags = tags,
        )
    }
}

@Composable
private fun DirectoryChipsLoadingPlaceholder(loadingTag: String) {
    Row(
        modifier = Modifier.fillMaxWidth().height(DIR_CHIPS_ROW_HEIGHT).testTag(loadingTag),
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
    state: VmDirectoryBrowserState,
    isLoading: Boolean,
    tags: VmDirectoryBrowserTags,
) {
    if (isLoading) {
        DirectoryChipsLoadingPlaceholder(tags.loadingTag)
        return
    }
    val listing = state.fsListing
    val currentCwd = state.cwdField.text
    val dirFilterQuery = state.dirFilterQuery
    val showDirFilter = state.showDirFilter
    val isFilteringDirs = state.isFilteringDirs
    val dirRowState = state.dirRowState
    val onFilterQueryChange: (String) -> Unit = { state.dirFilterQuery = it }
    val onSelectDirectory: (String) -> Unit = state::browseTo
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
            modifier = Modifier.testTag(tags.truncatedNoticeTag),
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
                            modifier = Modifier.testTag(tags.filterClearTag),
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
            modifier = Modifier.fillMaxWidth().testTag(tags.filterInputTag),
        )
    }

    if (visibleDirs.isNotEmpty()) {
        val normalizedCwd = currentCwd.trim().trimEnd('/')
        LazyRow(
            state = dirRowState,
            modifier =
                Modifier.fillMaxWidth()
                    .horizontalFadingEdges(dirRowState, StripFadeLength)
                    .testTag(tags.chipsRowTag),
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
                            .testTag("${tags.chipTagPrefix}${dir.name}"),
                )
            }
        }
    } else if (trimmedQuery.isNotEmpty() && !isFilteringDirs) {
        Text(
            text = "No folders match \"$trimmedQuery\"",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(tags.noMatchesTag),
        )
    }
}
