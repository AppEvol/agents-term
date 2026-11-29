package com.appevol.agentsterm.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.ArtifactWebViewPolicy
import com.appevol.agentsterm.data.EncodedArtifactLink
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.HtmlArtifactCodec
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.exportHtmlArtifactFile
import com.appevol.agentsterm.data.shareArtifactLink
import com.appevol.agentsterm.data.shareHtmlArtifactFile
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Inline Artifact Card rendered inside chat messages for HTML artifacts created in a tab. Shows
 * title, size, optional Gist badge, and Open & Share actions.
 */
@Composable
internal fun HtmlArtifactCard(
    artifact: HtmlArtifact,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sizeLabel = remember(artifact.bytes) { HtmlArtifactCodec.formatByteSize(artifact.bytes) }
    val hasGist = HtmlArtifactCodec.isValidGistId(artifact.gistId)

    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            modifier
                .fillMaxWidth()
                .clip(themedCorner(14.dp))
                .clickable(onClick = onOpen)
                .testTag("artifact_card_${artifact.id}"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = themedCorner(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.85f),
                    modifier = Modifier.size(38.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.Code,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text =
                            artifact.title.ifBlank { stringResource(R.string.artifact_type_html) },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("artifact_card_title_${artifact.id}"),
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "${stringResource(R.string.artifact_type_html)} · $sizeLabel",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("artifact_card_size_${artifact.id}"),
                        )
                        if (hasGist) {
                            Surface(
                                shape = themedCorner(6.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                modifier =
                                    Modifier.testTag("artifact_card_gist_badge_${artifact.id}"),
                            ) {
                                Text(
                                    text = stringResource(R.string.artifact_badge_gist),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThemedButton(
                    onClick = onOpen,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f).testTag("artifact_open_button_${artifact.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.OpenInFull,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.artifact_action_open))
                }
                ThemedOutlinedButton(
                    onClick = onShare,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.weight(1f).testTag("artifact_share_button_${artifact.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.artifact_action_share))
                }
            }
        }
    }
}

private sealed interface ArtifactContentLoadState {
    data object Loading : ArtifactContentLoadState

    data class Loaded(val html: String) : ArtifactContentLoadState

    data class Error(val message: String) : ArtifactContentLoadState
}

/**
 * Fullscreen sandboxed WebView preview for an HTML artifact. HTML is downloaded through the
 * authenticated OkHttp client and injected into an isolated opaque-origin WebView with zero JS
 * bridges and strict request/navigation filtering.
 */
@Composable
internal fun HtmlArtifactViewerDialog(
    artifact: HtmlArtifact,
    daemonHost: String?,
    loadHtml: suspend () -> Result<String>,
    onShare: () -> Unit,
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val openUrlError = stringResource(R.string.app_update_open_url_error)
    val defaultLoadError = stringResource(R.string.artifact_load_error)
    var loadAttempt by remember(artifact.id) { mutableIntStateOf(0) }
    var reloadGeneration by remember(artifact.id) { mutableIntStateOf(0) }
    var contentState by
        remember(artifact.id) {
            mutableStateOf<ArtifactContentLoadState>(ArtifactContentLoadState.Loading)
        }

    // The hash is a key so an open viewer reloads when the agent replaces the artifact's HTML.
    LaunchedEffect(artifact.id, artifact.sha256, loadAttempt) {
        contentState = ArtifactContentLoadState.Loading
        val result = loadHtml()
        contentState =
            result.fold(
                onSuccess = { ArtifactContentLoadState.Loaded(it) },
                onFailure = { ArtifactContentLoadState.Error(it.message ?: defaultLoadError) },
            )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
    ) {
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .testTag("artifact_viewer_dialog"),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("artifact_viewer_close"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = stringResource(R.string.artifact_action_close),
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    ) {
                        Text(
                            text =
                                artifact.title.ifBlank {
                                    stringResource(R.string.artifact_type_html)
                                },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("artifact_viewer_title"),
                        )
                        Text(
                            text = HtmlArtifactCodec.formatByteSize(artifact.bytes),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (contentState is ArtifactContentLoadState.Loaded) {
                                reloadGeneration += 1
                            } else {
                                loadAttempt += 1
                            }
                        },
                        modifier = Modifier.testTag("artifact_viewer_reload"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.artifact_action_reload),
                        )
                    }
                    IconButton(
                        onClick = onShare,
                        modifier = Modifier.testTag("artifact_viewer_share"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = stringResource(R.string.artifact_action_share),
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                when (val current = contentState) {
                    ArtifactContentLoadState.Loading -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.testTag("artifact_viewer_loading"),
                        ) {
                            CircularProgressIndicator()
                            Text(
                                text = stringResource(R.string.artifact_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    is ArtifactContentLoadState.Error -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.padding(24.dp).testTag("artifact_viewer_error"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = AppTheme.colors.danger,
                                modifier = Modifier.size(36.dp),
                            )
                            Text(
                                text = current.message,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            ThemedButton(onClick = { loadAttempt += 1 }) {
                                Text(stringResource(R.string.action_retry))
                            }
                        }
                    }

                    is ArtifactContentLoadState.Loaded -> {
                        SandboxedArtifactWebView(
                            html = current.html,
                            daemonHost = daemonHost,
                            reloadGeneration = reloadGeneration,
                            onExternalUrl = { url ->
                                if (!openExternalUrl(context, url)) {
                                    onShowMessage(openUrlError)
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SandboxedArtifactWebView(
    html: String,
    daemonHost: String?,
    reloadGeneration: Int,
    onExternalUrl: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastLoadedKey by remember { mutableStateOf<Pair<String, Int>?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            webViewRef?.let { view ->
                view.stopLoading()
                view.loadUrl("about:blank")
                view.destroy()
            }
            webViewRef = null
        }
    }

    AndroidView(
        factory = { ctx ->
            WebView(ctx).also { view ->
                // Without explicit MATCH_PARENT params AndroidView adds the WebView as
                // wrap-content. WebView then lays the page out for auto-sizing, where percentage
                // heights resolve to zero and a `height: 100%` page renders blank.
                view.layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                ArtifactWebViewPolicy.configureSandboxedWebView(
                    webView = view,
                    daemonHost = daemonHost,
                    onExternalUrl = onExternalUrl,
                )
                ArtifactWebViewPolicy.loadIsolatedHtml(view, html)
                lastLoadedKey = html to reloadGeneration
                webViewRef = view
            }
        },
        update = { view ->
            val currentKey = html to reloadGeneration
            if (lastLoadedKey != currentKey) {
                ArtifactWebViewPolicy.loadIsolatedHtml(view, html)
                lastLoadedKey = currentKey
            }
        },
        modifier = modifier.testTag("artifact_viewer_webview"),
    )
}

/**
 * Zero-setup Share Sheet for an HTML artifact:
 * 1. Copy / Share URL-Hash viewer link (`#v1.<deflate-raw+base64url>`), with clear size warnings
 * 2. Share `.html` file via native Android Share Sheet (`FileProvider`)
 * 3. Optional Secret GitHub Gist publish (`#gist=<gistId>`) when daemon supports `gh`
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HtmlArtifactShareSheet(
    artifact: HtmlArtifact,
    gistPublishAvailable: Boolean,
    loadHtml: suspend () -> Result<String>,
    onPublishGist: suspend () -> Result<PublishArtifactGistResponse>,
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        HtmlArtifactShareSheetContent(
            artifact = artifact,
            gistPublishAvailable = gistPublishAvailable,
            loadHtml = loadHtml,
            onPublishGist = onPublishGist,
            onShowMessage = onShowMessage,
            onDismiss = onDismiss,
        )
    }
}

@Composable
internal fun HtmlArtifactShareSheetContent(
    artifact: HtmlArtifact,
    gistPublishAvailable: Boolean,
    loadHtml: suspend () -> Result<String>,
    onPublishGist: suspend () -> Result<PublishArtifactGistResponse>,
    onShowMessage: (String) -> Unit,
    onDismiss: () -> Unit = {},
    encodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun copyToClipboard(label: String, text: String) {
        context
            .getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    val defaultLoadError = stringResource(R.string.artifact_load_error)
    val linkCopiedMsg = stringResource(R.string.artifact_link_copied)
    val shareLinkChooserTitle = stringResource(R.string.artifact_share_link_chooser)
    val shareFileChooserTitle = stringResource(R.string.artifact_share_file_chooser)
    val shareFileErrorMsg = stringResource(R.string.artifact_share_file_error)
    val openUrlErrorMsg = stringResource(R.string.app_update_open_url_error)
    val gistPublishedMsg = stringResource(R.string.artifact_gist_published_snackbar)

    var loadAttempt by remember(artifact.id) { mutableIntStateOf(0) }
    var contentState by
        remember(artifact.id) {
            mutableStateOf<ArtifactContentLoadState>(ArtifactContentLoadState.Loading)
        }
    var encodedLink by remember(artifact.id) { mutableStateOf<EncodedArtifactLink?>(null) }
    var currentArtifact by remember(artifact.id) { mutableStateOf(artifact) }
    var isPublishingGist by remember(artifact.id) { mutableStateOf(false) }
    var gistError by remember(artifact.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(artifact) {
        if (artifact.id == currentArtifact.id) {
            currentArtifact = artifact
        }
    }

    LaunchedEffect(artifact.id, loadAttempt) {
        contentState = ArtifactContentLoadState.Loading
        encodedLink = null
        val result = loadHtml()
        result.fold(
            onSuccess = { html ->
                val encoded =
                    withContext(encodeDispatcher) {
                        HtmlArtifactCodec.encodeUrlHashLink(html)
                    }
                encodedLink = encoded
                contentState = ArtifactContentLoadState.Loaded(html)
            },
            onFailure = { err ->
                contentState = ArtifactContentLoadState.Error(err.message ?: defaultLoadError)
            },
        )
    }

    val artifactTitle =
        currentArtifact.title.ifBlank { stringResource(R.string.artifact_type_html) }
    val sizeLabel =
        remember(currentArtifact.bytes) { HtmlArtifactCodec.formatByteSize(currentArtifact.bytes) }
    val gistViewerUrl =
        remember(currentArtifact.gistId) {
            currentArtifact.gistId?.let { HtmlArtifactCodec.buildGistViewerUrl(it) }
        }

    Column(
        modifier =
            Modifier.fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .testTag("artifact_share_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.artifact_share_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = stringResource(R.string.artifact_share_subtitle, artifactTitle, sizeLabel),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        when (val state = contentState) {
            ArtifactContentLoadState.Loading -> {
                Box(
                    modifier =
                        Modifier.fillMaxWidth()
                            .padding(vertical = 24.dp)
                            .testTag("artifact_share_loading"),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
            }

            is ArtifactContentLoadState.Error -> {
                Surface(
                    shape = themedCorner(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth().testTag("artifact_share_error"),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = state.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        ThemedButton(onClick = { loadAttempt += 1 }) {
                            Text(stringResource(R.string.action_retry))
                        }
                    }
                }
            }

            is ArtifactContentLoadState.Loaded -> {
                val link = encodedLink
                if (link != null) {
                    UrlHashShareSection(
                        link = link,
                        onCopyLink = {
                            copyToClipboard(artifactTitle, link.url)
                            onShowMessage(linkCopiedMsg)
                        },
                        onShareLink = {
                            runCatching {
                                shareArtifactLink(
                                    context,
                                    link.url,
                                    artifactTitle,
                                    shareLinkChooserTitle,
                                )
                            }
                                .onFailure {
                                    onShowMessage(openUrlErrorMsg)
                                }
                        },
                    )
                }

                HtmlFileShareSection(
                    onShareFile = {
                        scope.launch {
                            val exportResult =
                                withContext(Dispatchers.IO) {
                                    runCatching {
                                        exportHtmlArtifactFile(context, currentArtifact, state.html)
                                    }
                                }
                            exportResult.fold(
                                onSuccess = { file ->
                                    try {
                                        shareHtmlArtifactFile(
                                            context = context,
                                            file = file,
                                            title = artifactTitle,
                                            chooserTitle = shareFileChooserTitle,
                                        )
                                        onDismiss()
                                    } catch (_: ActivityNotFoundException) {
                                        onShowMessage(shareFileErrorMsg)
                                    }
                                },
                                onFailure = {
                                    onShowMessage(shareFileErrorMsg)
                                },
                            )
                        }
                    },
                )
            }
        }

        if (gistPublishAvailable || gistViewerUrl != null) {
            SecretGistShareSection(
                gistViewerUrl = gistViewerUrl,
                gistGitHubUrl = currentArtifact.gistUrl,
                isPublishing = isPublishingGist,
                error = gistError,
                onPublish = {
                    if (isPublishingGist) return@SecretGistShareSection
                    scope.launch {
                        isPublishingGist = true
                        gistError = null
                        val res = onPublishGist()
                        isPublishingGist = false
                        res.fold(
                            onSuccess = { published ->
                                currentArtifact = published.artifact
                                onShowMessage(gistPublishedMsg)
                            },
                            onFailure = { err ->
                                gistError = err.message ?: "Failed to publish Secret Gist"
                            },
                        )
                    }
                },
                onCopyViewerLink = { url ->
                    copyToClipboard(artifactTitle, url)
                    onShowMessage(linkCopiedMsg)
                },
                onShareViewerLink = { url ->
                    runCatching {
                        shareArtifactLink(context, url, artifactTitle, shareLinkChooserTitle)
                    }
                        .onFailure {
                            onShowMessage(openUrlErrorMsg)
                        }
                },
                onOpenGitHubGist = { url ->
                    if (
                        !ArtifactWebViewPolicy.isSafeGitHubGistUrl(url) ||
                            !openExternalUrl(context, url)
                    ) {
                        onShowMessage(openUrlErrorMsg)
                    }
                },
            )
        }
    }
}

@Composable
private fun UrlHashShareSection(
    link: EncodedArtifactLink,
    onCopyLink: () -> Unit,
    onShareLink: () -> Unit,
) {
    val urlSizeLabel =
        remember(link.urlChars) {
            HtmlArtifactCodec.formatByteSize(link.urlChars.toLong())
        }
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("artifact_share_link_section"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Link,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.artifact_share_link_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = stringResource(R.string.artifact_share_link_section_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = stringResource(R.string.artifact_share_link_size, urlSizeLabel),
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("artifact_share_link_size"),
            )

            if (link.exceedsRecommendedLimit) {
                Surface(
                    shape = themedCorner(10.dp),
                    color = AppTheme.colors.danger.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, AppTheme.colors.danger.copy(alpha = 0.45f)),
                    modifier =
                        Modifier.fillMaxWidth().testTag("artifact_share_link_too_large_warning"),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = AppTheme.colors.danger,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text =
                                stringResource(
                                    R.string.artifact_share_link_too_large_warning,
                                    urlSizeLabel,
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            } else if (link.isLongUrl) {
                Surface(
                    shape = themedCorner(10.dp),
                    color = AppTheme.colors.warning.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, AppTheme.colors.warning.copy(alpha = 0.5f)),
                    modifier = Modifier.fillMaxWidth().testTag("artifact_share_link_long_warning"),
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Warning,
                            contentDescription = null,
                            tint = AppTheme.colors.warning,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text =
                                stringResource(
                                    R.string.artifact_share_link_long_warning,
                                    urlSizeLabel,
                                ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ThemedButton(
                    onClick = onCopyLink,
                    enabled = !link.exceedsRecommendedLimit,
                    modifier = Modifier.weight(1f).testTag("artifact_share_copy_link_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentCopy,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.artifact_action_copy_link))
                }
                ThemedOutlinedButton(
                    onClick = onShareLink,
                    enabled = !link.exceedsRecommendedLimit,
                    modifier = Modifier.weight(1f).testTag("artifact_share_send_link_button"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Share,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.artifact_action_share_link))
                }
            }
        }
    }
}

@Composable
private fun HtmlFileShareSection(
    onShareFile: () -> Unit,
) {
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("artifact_share_file_section"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.artifact_share_file_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = stringResource(R.string.artifact_share_file_section_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ThemedOutlinedButton(
                onClick = onShareFile,
                modifier = Modifier.fillMaxWidth().testTag("artifact_share_file_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.artifact_action_share_file))
            }
        }
    }
}

@Composable
private fun SecretGistShareSection(
    gistViewerUrl: String?,
    gistGitHubUrl: String?,
    isPublishing: Boolean,
    error: String?,
    onPublish: () -> Unit,
    onCopyViewerLink: (String) -> Unit,
    onShareViewerLink: (String) -> Unit,
    onOpenGitHubGist: (String) -> Unit,
) {
    Surface(
        shape = themedCorner(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("artifact_share_gist_section"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.artifact_share_gist_section_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (gistViewerUrl != null) {
                Text(
                    text = stringResource(R.string.artifact_share_gist_published_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    shape = themedCorner(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = gistViewerUrl,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("artifact_share_gist_viewer_url"),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ThemedButton(
                        onClick = { onCopyViewerLink(gistViewerUrl) },
                        modifier = Modifier.weight(1f).testTag("artifact_share_gist_copy_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.artifact_action_copy_link))
                    }
                    ThemedOutlinedButton(
                        onClick = { onShareViewerLink(gistViewerUrl) },
                        modifier = Modifier.weight(1f).testTag("artifact_share_gist_share_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.artifact_action_share_link))
                    }
                }
                if (
                    ArtifactWebViewPolicy.isSafeGitHubGistUrl(gistGitHubUrl) &&
                        gistGitHubUrl != null
                ) {
                    ThemedTextButton(
                        onClick = { onOpenGitHubGist(gistGitHubUrl) },
                        modifier = Modifier.testTag("artifact_share_gist_github_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.OpenInBrowser,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.artifact_action_open_gist_github))
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.artifact_share_gist_section_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!error.isNullOrBlank()) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = AppTheme.colors.danger,
                        modifier = Modifier.testTag("artifact_share_gist_error"),
                    )
                }
                ThemedButton(
                    onClick = onPublish,
                    enabled = !isPublishing,
                    modifier =
                        Modifier.fillMaxWidth().testTag("artifact_share_gist_publish_button"),
                ) {
                    if (isPublishing) {
                        CircularProgressIndicator(
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.artifact_action_publishing_gist))
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Public,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.artifact_action_publish_gist))
                    }
                }
            }
        }
    }
}
