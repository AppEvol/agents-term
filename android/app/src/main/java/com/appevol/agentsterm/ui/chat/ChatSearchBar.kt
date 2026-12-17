package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.R
import com.appevol.agentsterm.ui.markdown.TextSearchOptions
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.themedCorner

@Immutable
internal data class ChatSearchBarUiState(
    val query: String,
    val options: TextSearchOptions,
    val activeMatchIndex: Int,
    val matchCount: Int,
    val truncated: Boolean = false,
    val invalidRegexMessage: String? = null,
    val hasMoreBefore: Boolean = false,
    val isLoadingOlder: Boolean = false,
    val focusNonce: Int = 0,
)

@Immutable
internal data class ChatSearchBarActions(
    val onQueryChange: (String) -> Unit = {},
    val onClearQuery: () -> Unit = {},
    val onPreviousMatch: () -> Unit = {},
    val onNextMatch: () -> Unit = {},
    val onToggleCaseSensitive: () -> Unit = {},
    val onToggleWholeWord: () -> Unit = {},
    val onToggleRegex: () -> Unit = {},
    val onLoadOlderMessages: () -> Unit = {},
    val onClose: () -> Unit = {},
)

/**
 * Docked IDE-style Find-in-Tab bar displayed above the chat feed: query field with live match
 * counter, Prev/Next wrap-around navigation, Case / Whole-Word / Regex toggles, and optional
 * Load-Earlier trigger when older server history has not yet been fetched.
 */
@Composable
internal fun ChatSearchBar(
    uiState: ChatSearchBarUiState,
    actions: ChatSearchBarActions,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(uiState.focusNonce) {
        try {
            focusRequester.requestFocus()
        } catch (_: IllegalStateException) {
            // Focus target may not be attached yet in headless tests.
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().testTag("chat_search_bar"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            ChatSearchInputRow(
                uiState = uiState,
                actions = actions,
                focusRequester = focusRequester,
            )
            ChatSearchOptionsRow(
                uiState = uiState,
                actions = actions,
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

@Composable
private fun ChatSearchInputRow(
    uiState: ChatSearchBarUiState,
    actions: ChatSearchBarActions,
    focusRequester: FocusRequester,
) {
    val placeholderText = stringResource(R.string.chat_search_placeholder)
    val hasInvalidRegex = uiState.invalidRegexMessage != null
    val hasQuery = uiState.query.isNotEmpty()
    val hasMatches = uiState.matchCount > 0
    val borderColor =
        if (hasInvalidRegex) AppTheme.colors.danger else MaterialTheme.colorScheme.outlineVariant
    val textFieldState = rememberTextFieldState(initialText = uiState.query)
    val latestOnQueryChange = rememberUpdatedState(actions.onQueryChange)

    LaunchedEffect(uiState.query) {
        if (textFieldState.text.toString() != uiState.query) {
            textFieldState.setTextAndPlaceCursorAtEnd(uiState.query)
        }
    }
    LaunchedEffect(textFieldState) {
        snapshotFlow { textFieldState.text.toString() }
            .collect { current -> latestOnQueryChange.value(current) }
    }

    Row(
        modifier =
            Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 0.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = themedCorner(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier.weight(1f).heightIn(min = 44.dp),
        ) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .padding(start = 10.dp, end = if (hasQuery) 0.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint =
                        if (hasInvalidRegex) AppTheme.colors.danger
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (!hasQuery) {
                        Text(
                            text = placeholderText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        state = textFieldState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle =
                            MaterialTheme.typography.bodyMedium.copy(
                                color = MaterialTheme.colorScheme.onSurface,
                            ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        onKeyboardAction = { actions.onNextMatch() },
                        modifier =
                            Modifier.fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .semantics { contentDescription = placeholderText }
                                .focusRequester(focusRequester)
                                .testTag("chat_search_input"),
                    )
                }
                if (hasQuery && !hasInvalidRegex) {
                    val countLabel =
                        when {
                            uiState.matchCount == 0 ->
                                stringResource(R.string.chat_search_no_results)
                            uiState.truncated ->
                                stringResource(
                                    R.string.chat_search_count_capped,
                                    (uiState.activeMatchIndex + 1).coerceIn(1, uiState.matchCount),
                                    uiState.matchCount,
                                )
                            else ->
                                stringResource(
                                    R.string.chat_search_count,
                                    (uiState.activeMatchIndex + 1).coerceIn(1, uiState.matchCount),
                                    uiState.matchCount,
                                )
                        }
                    Text(
                        text = countLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.Medium,
                        color =
                            if (uiState.matchCount == 0) {
                                AppTheme.colors.danger
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.testTag("chat_search_count"),
                    )
                }
                if (hasQuery) {
                    IconButton(
                        onClick = actions.onClearQuery,
                        modifier = Modifier.testTag("chat_search_clear"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.action_clear_search),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        IconButton(
            onClick = actions.onPreviousMatch,
            enabled = hasMatches,
            modifier = Modifier.testTag("chat_search_prev"),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowUp,
                contentDescription = stringResource(R.string.chat_search_previous),
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(
            onClick = actions.onNextMatch,
            enabled = hasMatches,
            modifier = Modifier.testTag("chat_search_next"),
        ) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(R.string.chat_search_next),
                modifier = Modifier.size(20.dp),
            )
        }
        IconButton(
            onClick = actions.onClose,
            modifier = Modifier.testTag("chat_search_close"),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.chat_search_close),
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun ChatSearchOptionsRow(
    uiState: ChatSearchBarUiState,
    actions: ChatSearchBarActions,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        SearchOptionToggleChip(
            label = "Aa",
            selected = uiState.options.caseSensitive,
            description = stringResource(R.string.chat_search_case_sensitive),
            onClick = actions.onToggleCaseSensitive,
            modifier = Modifier.testTag("chat_search_toggle_case"),
        )
        SearchOptionToggleChip(
            label = "ab",
            selected = uiState.options.wholeWord,
            description = stringResource(R.string.chat_search_whole_word),
            onClick = actions.onToggleWholeWord,
            modifier = Modifier.testTag("chat_search_toggle_whole_word"),
        )
        SearchOptionToggleChip(
            label = ".*",
            selected = uiState.options.useRegex,
            description = stringResource(R.string.chat_search_regex),
            onClick = actions.onToggleRegex,
            modifier = Modifier.testTag("chat_search_toggle_regex"),
        )
        Spacer(modifier = Modifier.weight(1f))
        if (uiState.invalidRegexMessage != null) {
            Text(
                text = stringResource(R.string.chat_search_invalid_regex),
                style = MaterialTheme.typography.labelSmall,
                color = AppTheme.colors.danger,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("chat_search_regex_error"),
            )
        } else if (uiState.hasMoreBefore) {
            SearchLoadEarlierChip(
                isLoading = uiState.isLoadingOlder,
                onClick = actions.onLoadOlderMessages,
            )
        }
    }
}

@Composable
private fun SearchOptionToggleChip(
    label: String,
    selected: Boolean,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = themedCorner(8.dp)
    Surface(
        onClick = onClick,
        shape = shape,
        color =
            if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        border =
            if (selected) {
                BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
            } else {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier
                .minimumInteractiveComponentSize()
                .widthIn(min = 36.dp)
                .heightIn(min = 30.dp)
                .semantics {
                    role = Role.Checkbox
                    this.selected = selected
                    contentDescription = description
                },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color =
                    if (selected) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchLoadEarlierChip(
    isLoading: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = !isLoading,
        shape = themedCorner(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            Modifier.minimumInteractiveComponentSize()
                .heightIn(min = 30.dp)
                .testTag("chat_search_load_earlier"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.8.dp,
                )
            }
            Text(
                text =
                    stringResource(
                        if (isLoading) R.string.chat_search_loading_earlier
                        else R.string.chat_search_load_earlier,
                    ),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}
