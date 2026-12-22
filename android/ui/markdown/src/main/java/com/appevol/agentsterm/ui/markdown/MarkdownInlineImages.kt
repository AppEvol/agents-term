package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.ui.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.reconnect.LocalMediaReconnectNonce
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import java.io.File

/** Result of loading a VM-hosted inline image for Markdown chat rendering. */
@Immutable
sealed interface MarkdownInlineImageResult {
    @Immutable class Loaded(val image: ImageBitmap) : MarkdownInlineImageResult

    data object NotFound : MarkdownInlineImageResult

    @Immutable data class Error(val message: String? = null) : MarkdownInlineImageResult
}

/**
 * Loads VM-hosted images referenced from Markdown (`![alt](path)` and image file links).
 *
 * Provided via [LocalMarkdownInlineImageLoader] by chat tabs; absent in standalone previews and
 * tests that do not render VM images.
 */
@Stable
interface MarkdownInlineImageLoader {
    /** Fast synchronous memory cache lookup so `LazyColumn` scroll never flickers. */
    fun cachedPreview(path: String): MarkdownInlineImageResult?

    /**
     * Returns whether a cached preview for [path] has not yet been validated for [reconnectNonce].
     */
    fun needsPreviewRevalidation(path: String, reconnectNonce: Int): Boolean = false

    /** Loads a display-sized preview bitmap for inline rendering in the chat feed. */
    suspend fun loadPreview(path: String): MarkdownInlineImageResult

    /** Loads a preview bitmap and records it as validated for [reconnectNonce]. */
    suspend fun loadPreview(path: String, reconnectNonce: Int): MarkdownInlineImageResult =
        loadPreview(path)

    /**
     * Revalidates [path] after reconnect or explicit retry, keeping any cached bitmap intact on 304
     * or transient error.
     */
    suspend fun revalidatePreview(path: String): MarkdownInlineImageResult = loadPreview(path)

    /** Revalidates [path] and records it as validated for [reconnectNonce]. */
    suspend fun revalidatePreview(path: String, reconnectNonce: Int): MarkdownInlineImageResult =
        revalidatePreview(path)

    /** Loads a higher-resolution bitmap for the full-screen zoom viewer. */
    suspend fun loadFull(path: String): MarkdownInlineImageResult

    /** Optional local cached file for sharing from the full-screen image viewer. */
    suspend fun shareableFile(path: String): File? = null

    /** Opens the full-screen zoomable viewer for [path]. */
    fun onOpenImage(path: String, caption: String?) = Unit
}

val LocalMarkdownInlineImageLoader =
    androidx.compose.runtime.compositionLocalOf<MarkdownInlineImageLoader?> { null }

private const val MAX_INLINE_IMAGES_PER_PARAGRAPH = 8
private const val SINGLE_CARD_MIN_ASPECT = 0.42f
private const val SINGLE_CARD_MAX_ASPECT = 2.4f
private const val STRIP_CARD_MIN_ASPECT = 0.45f
private const val STRIP_CARD_MAX_ASPECT = 1.85f
private val SINGLE_CARD_MAX_WIDTH = 340.dp
private val SINGLE_CARD_MIN_WIDTH = 88.dp
private val SINGLE_CARD_MIN_HEIGHT = 72.dp
private val SINGLE_CARD_MAX_HEIGHT = 280.dp
private val STRIP_CARD_HEIGHT = 156.dp
private val STRIP_CARD_MAX_WIDTH = 220.dp
private val LOADING_CARD_WIDTH = 196.dp
private val LOADING_CARD_HEIGHT = 124.dp
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

/** True when a resolved VM path has a raster image file extension supported by the daemon. */
fun isVmImagePath(path: String): Boolean {
    val clean = path.substringBefore('#').substringBefore(':').trim()
    val lastSlash = clean.lastIndexOf('/')
    val fileName = if (lastSlash >= 0) clean.substring(lastSlash + 1) else clean
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot == fileName.lastIndex) return false
    return fileName.substring(dot + 1).lowercase() in IMAGE_EXTENSIONS
}

@Immutable
internal data class InlineImageSpec(
    val path: String,
    val caption: String?,
    val isExplicit: Boolean,
)

@Immutable internal data class InlineImageList(val items: List<InlineImageSpec>)

/** Extracts deduplicated VM image references from a paragraph's inlines. */
internal fun extractParagraphVmImages(content: List<MdInline>): List<InlineImageSpec> {
    val byPath = LinkedHashMap<String, InlineImageSpec>()
    collectVmImages(content, byPath)
    return if (byPath.isEmpty()) emptyList() else byPath.values.toList()
}

private fun collectVmImages(
    inlines: List<MdInline>,
    out: LinkedHashMap<String, InlineImageSpec>,
) {
    for (inline in inlines) {
        if (out.size >= MAX_INLINE_IMAGES_PER_PARAGRAPH) return
        when (inline) {
            is MdInline.Image -> addExplicitVmImage(inline, out)

            is MdInline.Link -> {
                addLinkVmImage(inline, out)
                collectVmImages(inline.children, out)
            }

            is MdInline.Styled -> collectVmImages(inline.children, out)

            is MdInline.Text,
            is MdInline.Code,
            is MdInline.FootnoteRef,
            MdInline.LineBreak -> Unit
        }
    }
}

private fun addExplicitVmImage(
    inline: MdInline.Image,
    out: LinkedHashMap<String, InlineImageSpec>,
) {
    if (isWebUrl(inline.target)) return
    val vmPath = vmPathFromLink(inline.target) ?: return
    val caption = inline.alt.trim().takeIf { it.isNotEmpty() && it != vmPath }
    out[vmPath] = InlineImageSpec(vmPath, caption, isExplicit = true)
}

private fun addLinkVmImage(
    inline: MdInline.Link,
    out: LinkedHashMap<String, InlineImageSpec>,
) {
    if (isWebUrl(inline.target)) return
    val vmPath = vmPathFromLink(inline.target) ?: return
    if (isVmImagePath(vmPath) && vmPath !in out) {
        out[vmPath] = InlineImageSpec(vmPath, caption = null, isExplicit = false)
    }
}

/**
 * True when [content] has only VM-hosted `![alt](path)` images (plus whitespace/line breaks) so
 * rendering the image strip alone avoids duplicating link text above it.
 */
internal fun isVmImagesOnlyParagraph(content: List<MdInline>): Boolean {
    var hasImage = false
    for (inline in content) {
        when (inline) {
            is MdInline.Image -> {
                if (isWebUrl(inline.target) || vmPathFromLink(inline.target) == null) return false
                hasImage = true
            }

            MdInline.LineBreak -> Unit

            is MdInline.Text -> if (inline.text.isNotBlank()) return false

            else -> return false
        }
    }
    return hasImage
}

@Composable
internal fun MarkdownImageBlock(block: MdBlock.Image, style: MarkdownStyle, leafKey: String) {
    val loader = LocalMarkdownInlineImageLoader.current
    val vmPath =
        remember(block.target) {
            if (isWebUrl(block.target)) null else vmPathFromLink(block.target)
        }
    if (loader == null || vmPath == null) {
        val fallback =
            remember(block.target, block.alt) {
                listOf(
                    MdInline.Link(
                        target = block.target,
                        children = listOf(MdInline.Text(block.alt.ifBlank { block.target })),
                    ),
                )
            }
        MarkdownInlineText(fallback, style.body, style, leafKey = leafKey)
        return
    }
    val spec =
        remember(vmPath, block.alt) {
            InlineImageSpec(
                path = vmPath,
                caption = block.alt.trim().takeIf { it.isNotEmpty() && it != vmPath },
                isExplicit = true,
            )
        }
    InlineImageCard(spec = spec, loader = loader, style = style, isStrip = false)
}

@Composable
internal fun MarkdownParagraphInlineImages(
    images: InlineImageList,
    loader: MarkdownInlineImageLoader,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    if (images.items.isEmpty()) return
    if (images.items.size == 1) {
        InlineImageCard(
            spec = images.items[0],
            loader = loader,
            style = style,
            isStrip = false,
            modifier = modifier,
        )
    } else {
        val rowState = rememberLazyListState()
        LazyRow(
            state = rowState,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier =
                modifier
                    .fillMaxWidth()
                    .horizontalFadingEdges(rowState)
                    .testTag("markdown_inline_image_strip"),
        ) {
            items(images.items, key = { it.path }) { spec ->
                InlineImageCard(
                    spec = spec,
                    loader = loader,
                    style = style,
                    isStrip = true,
                )
            }
        }
    }
}

private sealed interface CardLoadState {
    data object Loading : CardLoadState

    @Immutable data class Done(val result: MarkdownInlineImageResult) : CardLoadState
}

@Composable
private fun InlineImageCard(
    spec: InlineImageSpec,
    loader: MarkdownInlineImageLoader,
    style: MarkdownStyle,
    isStrip: Boolean,
    modifier: Modifier = Modifier,
) {
    val reconnectNonce = LocalMediaReconnectNonce.current ?: 0
    var retryTick by remember(loader, spec.path) { mutableIntStateOf(0) }
    var lastHandledReconnect by remember(loader, spec.path) { mutableIntStateOf(reconnectNonce) }
    var state by
        remember(loader, spec.path) {
            mutableStateOf<CardLoadState>(
                loader.cachedPreview(spec.path)?.let { CardLoadState.Done(it) }
                    ?: CardLoadState.Loading,
            )
        }
    LaunchedEffect(loader, spec.path, retryTick, reconnectNonce) {
        val isReconnect = reconnectNonce != lastHandledReconnect
        if (isReconnect) {
            lastHandledReconnect = reconnectNonce
        }
        val current = state
        val isStaleForReconnect = loader.needsPreviewRevalidation(spec.path, reconnectNonce)
        val shouldRevalidate = retryTick > 0 || isReconnect || isStaleForReconnect
        val shouldFetch = shouldRevalidate || current is CardLoadState.Loading
        if (!shouldFetch) return@LaunchedEffect
        val alreadyLoaded =
            current is CardLoadState.Done && current.result is MarkdownInlineImageResult.Loaded
        if (!alreadyLoaded) {
            state = CardLoadState.Loading
        }
        val result =
            if (shouldRevalidate) {
                loader.revalidatePreview(spec.path, reconnectNonce)
            } else {
                loader.loadPreview(spec.path, reconnectNonce)
            }
        if (alreadyLoaded && result is MarkdownInlineImageResult.Error) {
            return@LaunchedEffect
        }
        state = CardLoadState.Done(result)
    }
    val fileName = remember(spec.path) { inlineImageDisplayName(spec.path) }

    when (val current = state) {
        CardLoadState.Loading ->
            InlineImageLoadingPlaceholder(
                label = spec.caption ?: fileName,
                isStrip = isStrip,
                style = style,
                modifier = modifier,
            )

        is CardLoadState.Done ->
            when (val result = current.result) {
                is MarkdownInlineImageResult.Loaded ->
                    InlineImageLoadedCard(
                        spec = spec,
                        loaded = result,
                        fileName = fileName,
                        loader = loader,
                        style = style,
                        isStrip = isStrip,
                        modifier = modifier,
                    )

                MarkdownInlineImageResult.NotFound ->
                    if (spec.isExplicit) {
                        InlineImageFallbackChip(
                            label = spec.caption ?: fileName,
                            subtitle = stringResource(R.string.markdown_image_unavailable),
                            style = style,
                            onClick = { loader.onOpenImage(spec.path, spec.caption) },
                            tag = "markdown_inline_image_missing",
                            modifier = modifier,
                        )
                    }

                is MarkdownInlineImageResult.Error ->
                    InlineImageFallbackChip(
                        label = spec.caption ?: fileName,
                        subtitle = stringResource(R.string.markdown_image_retry),
                        style = style,
                        onClick = { retryTick++ },
                        tag = "markdown_inline_image_error",
                        modifier = modifier,
                    )
            }
    }
}

@Composable
private fun InlineImageLoadedCard(
    spec: InlineImageSpec,
    loaded: MarkdownInlineImageResult.Loaded,
    fileName: String,
    loader: MarkdownInlineImageLoader,
    style: MarkdownStyle,
    isStrip: Boolean,
    modifier: Modifier = Modifier,
) {
    val image = loaded.image
    val rawAspect =
        if (image.height > 0 && image.width > 0) {
            image.width.toFloat() / image.height.toFloat()
        } else {
            1f
        }
    val shape = themedCorner(12.dp)
    val label = spec.caption ?: fileName
    if (isStrip) {
        val aspect = rawAspect.coerceIn(STRIP_CARD_MIN_ASPECT, STRIP_CARD_MAX_ASPECT)
        val cardWidth = (STRIP_CARD_HEIGHT * aspect).coerceIn(88.dp, STRIP_CARD_MAX_WIDTH)
        InlineImageCardFrame(
            spec = spec,
            image = image,
            label = label,
            cardWidth = cardWidth,
            imageHeight = STRIP_CARD_HEIGHT,
            captionMaxLines = 1,
            shape = shape,
            loader = loader,
            style = style,
            modifier = modifier,
        )
    } else {
        BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
            val aspect = rawAspect.coerceIn(SINGLE_CARD_MIN_ASPECT, SINGLE_CARD_MAX_ASPECT)
            val maxW = minOf(maxWidth, SINGLE_CARD_MAX_WIDTH).coerceAtLeast(SINGLE_CARD_MIN_WIDTH)
            val widthConstrainedH = maxW / aspect
            val (cardWidth, imageHeight) =
                if (widthConstrainedH <= SINGLE_CARD_MAX_HEIGHT) {
                    maxW to
                        widthConstrainedH.coerceIn(SINGLE_CARD_MIN_HEIGHT, SINGLE_CARD_MAX_HEIGHT)
                } else {
                    (SINGLE_CARD_MAX_HEIGHT * aspect).coerceIn(SINGLE_CARD_MIN_WIDTH, maxW) to
                        SINGLE_CARD_MAX_HEIGHT
                }
            InlineImageCardFrame(
                spec = spec,
                image = image,
                label = label,
                cardWidth = cardWidth,
                imageHeight = imageHeight,
                captionMaxLines = 2,
                shape = shape,
                loader = loader,
                style = style,
            )
        }
    }
}

@Composable
private fun InlineImageCardFrame(
    spec: InlineImageSpec,
    image: ImageBitmap,
    label: String,
    cardWidth: androidx.compose.ui.unit.Dp,
    imageHeight: androidx.compose.ui.unit.Dp,
    captionMaxLines: Int,
    shape: androidx.compose.ui.graphics.Shape,
    loader: MarkdownInlineImageLoader,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.85f)),
        modifier =
            modifier
                .width(cardWidth)
                .clip(shape)
                .clickable(
                    role = Role.Image,
                    onClickLabel = stringResource(R.string.markdown_image_open_label, label),
                ) {
                    loader.onOpenImage(spec.path, spec.caption)
                }
                .testTag("markdown_inline_image"),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Image(
                bitmap = image,
                contentDescription = stringResource(R.string.markdown_image_content_desc, label),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().height(imageHeight),
            )
            if (!spec.caption.isNullOrBlank()) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                )
                Text(
                    text = spec.caption,
                    style = MaterialTheme.typography.labelSmall,
                    color = style.mutedColor,
                    maxLines = captionMaxLines,
                    overflow = TextOverflow.Ellipsis,
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(AppTheme.surfaces.floatingContainer.copy(alpha = 0.65f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun InlineImageLoadingPlaceholder(
    label: String,
    isStrip: Boolean,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    val shape = themedCorner(12.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier =
            modifier
                .then(
                    if (isStrip) {
                        Modifier.width(156.dp).height(STRIP_CARD_HEIGHT)
                    } else {
                        Modifier.width(LOADING_CARD_WIDTH).height(LOADING_CARD_HEIGHT)
                    },
                )
                .testTag("markdown_inline_image_loading"),
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(12.dp)) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = style.accentColor,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = style.mutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun InlineImageFallbackChip(
    label: String,
    subtitle: String,
    style: MarkdownStyle,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
) {
    val shape = themedCorner(10.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
        modifier =
            modifier
                .widthIn(max = SINGLE_CARD_MAX_WIDTH)
                .heightIn(min = 48.dp)
                .clip(shape)
                .clickable(role = Role.Button, onClick = onClick)
                .testTag(tag),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Icon(
                imageVector = AppIcons.BrokenImage,
                contentDescription = null,
                tint = style.mutedColor,
                modifier = Modifier.size(18.dp),
            )
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = style.textColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = style.mutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

internal fun inlineImageDisplayName(path: String): String {
    val clean = path.substringBefore('#').trimEnd('/')
    val slash = clean.lastIndexOf('/')
    return if (slash >= 0 && slash < clean.lastIndex) clean.substring(slash + 1) else clean
}
