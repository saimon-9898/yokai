package org.skepsun.kototoro.details.ui.pager.chapters.compose

import android.graphics.Bitmap
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import org.skepsun.kototoro.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import android.text.format.Formatter
import java.text.NumberFormat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import org.skepsun.kototoro.core.source.ChapterArtworkCodec
import org.skepsun.kototoro.core.ui.buttons.IconButton
import org.skepsun.kototoro.core.ui.progress.CircularProgressIndicator
import org.skepsun.kototoro.core.util.ext.mangaSourceExtra
import org.skepsun.kototoro.core.ui.adaptive.tvFocusable
import org.skepsun.kototoro.core.ui.adaptive.tvHorizontalEdgeGuard
import org.skepsun.kototoro.core.ui.chapters.ChapterCardData
import org.skepsun.kototoro.core.ui.chapters.EPISODE_THUMBNAIL_ASPECT_RATIO
import org.skepsun.kototoro.core.ui.chapters.PAGE_THUMBNAIL_ASPECT_RATIO
import org.skepsun.kototoro.core.ui.chapters.ChapterGridCard as SharedChapterGridCard
import org.skepsun.kototoro.core.ui.chapters.ChapterListCard as SharedChapterListCard
import org.skepsun.kototoro.details.domain.ChapterThumbnailResolver
import org.skepsun.kototoro.details.domain.LocalChapterStats
import org.skepsun.kototoro.details.domain.LocalChapterStatsResolver
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.skepsun.kototoro.core.model.getContentType
import org.skepsun.kototoro.core.ui.compose.KototoroMotion
import org.skepsun.kototoro.core.util.ext.isAnimationsEnabled
import org.skepsun.kototoro.details.ui.model.ChapterListItem
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.video.ui.VideoFramePreviews

/** Android resource and TV-focus adapters for the shared chapter cards. */
@Composable
fun ChapterListCard(
    item: ChapterListItem,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
    /** Shows a download button at the end of the row; null hides it. */
    onDownload: (() -> Unit)? = null,
    /** Shows a translate button at the end of the row; null hides it. */
    onTranslate: (() -> Unit)? = null,
    /** Falls back to the chapter's first page when the source gives it no artwork. */
    showFirstPageThumbnail: Boolean = false,
    pornhwaSelectedTags: Set<String> = emptySet(),
    pornhwaSelectedCharacters: Set<String> = emptySet(),
    onPornhwaTagClick: (String) -> Unit = {},
    onPornhwaTagLongClick: (String) -> Unit = onPornhwaTagClick,
    onPornhwaCharacterClick: (String) -> Unit = {},
    onPornhwaCharacterLongClick: (String) -> Unit = onPornhwaCharacterClick,
) {
    Column(modifier = modifier) {
        SharedChapterListCard(
    item = item.cardData(),
    isSelected = isSelected,
    onClick = onClick,
    onLongClick = onLongClick,
    focusRequester = focusRequester,
    modifier = Modifier,
    // The row's click target stops before the trailing buttons, so on a television RIGHT steps from
    // the title onto the download / translate buttons instead of leaving the panel.
    focusModifier = Modifier.tvFocusable(shape = RoundedCornerShape(8.dp), borderWidth = 2.dp, addFocusTarget = false),
    thumbnail = chapterThumbnail(item, showFirstPageThumbnail),
    thumbnailAspectRatio = chapterThumbnailAspectRatio(item),
    actions = if (onDownload != null || onTranslate != null) {
        {
            // Whatever the row ends with has nothing to its right. Without the guard RIGHT scrolls
            // the tab pager onto the next tab instead of simply stopping at the last button.
            val translateEndsTheRow = onDownload == null
            onTranslate?.let { translate ->
                IconButton(
                    onClick = translate,
                    modifier = Modifier.size(40.dp)
                        .tvFocusable(shape = CircleShape, addFocusTarget = false)
                        .then(if (translateEndsTheRow) Modifier.tvHorizontalEdgeGuard(blockRight = true) else Modifier),
                ) {
                    val progress = item.translationProgress
                    if (progress != null && !item.isTranslated) {
                        // A translation is in flight (or a chapter was left half translated): show how far it got.
                        CircularProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_translate),
                            contentDescription = stringResource(R.string.translate_chapter),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }
            onDownload?.let { download ->
                IconButton(
                    onClick = download,
                    modifier = Modifier.size(40.dp)
                        .tvFocusable(shape = CircleShape, addFocusTarget = false)
                        .tvHorizontalEdgeGuard(blockRight = true),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_download),
                        contentDescription = stringResource(R.string.download),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
    } else {
        null
    },
        )
        if (item.pornhwaTags.isNotEmpty() || item.pornhwaCharacters.isNotEmpty() || item.pornhwaType != null) {
            PornhwaMetaRow(
                item = item,
                selectedTags = pornhwaSelectedTags,
                selectedCharacters = pornhwaSelectedCharacters,
                onTagClick = onPornhwaTagClick,
                onTagLongClick = onPornhwaTagLongClick,
                onCharacterClick = onPornhwaCharacterClick,
                onCharacterLongClick = onPornhwaCharacterLongClick,
                compact = false,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PornhwaMetaRow(
    item: ChapterListItem,
    selectedTags: Set<String>,
    selectedCharacters: Set<String>,
    onTagClick: (String) -> Unit,
    onTagLongClick: (String) -> Unit,
    onCharacterClick: (String) -> Unit,
    onCharacterLongClick: (String) -> Unit,
    compact: Boolean,
) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
    ) {
        item.pornhwaType?.let { type ->
            Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                Text(type, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
        val chars = if (compact) item.pornhwaCharacters.take(2) else item.pornhwaCharacters.take(4)
        chars.forEach { c ->
            val selected = selectedCharacters.any { it.equals(c.name, ignoreCase = true) }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.combinedClickable(
                    onClick = { onCharacterClick(c.name) },
                    onLongClick = { onCharacterLongClick(c.name) },
                ),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(start = 4.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
                ) {
                    if (!c.imageUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = c.imageUrl,
                            contentDescription = c.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(if (compact) 18.dp else 24.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        )
                    }
                    Text(c.name, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    if (selected) Text("✓", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        val tags = if (compact) item.pornhwaTags.take(3) else item.pornhwaTags.take(6)
        tags.forEach { tag ->
            val selected = selectedTags.any { it.equals(tag, ignoreCase = true) }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.combinedClickable(
                    onClick = { onTagClick(tag) },
                    onLongClick = { onTagLongClick(tag) },
                ),
            ) {
                Text(
                    if (selected) "$tag ✓" else tag,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
fun ChapterGridCard(
    item: ChapterListItem,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    focusRequester: FocusRequester? = null,
    modifier: Modifier = Modifier,
    showFirstPageThumbnail: Boolean = false,
    pornhwaSelectedTags: Set<String> = emptySet(),
    pornhwaSelectedCharacters: Set<String> = emptySet(),
    onPornhwaTagClick: (String) -> Unit = {},
    onPornhwaTagLongClick: (String) -> Unit = onPornhwaTagClick,
    onPornhwaCharacterClick: (String) -> Unit = {},
    onPornhwaCharacterLongClick: (String) -> Unit = onPornhwaCharacterClick,
) {
    Column(modifier = modifier) {
        SharedChapterGridCard(
    item = item.cardData(),
    isSelected = isSelected,
    onClick = onClick,
    onLongClick = onLongClick,
    focusRequester = focusRequester,
    modifier = Modifier,
    focusModifier = Modifier.tvFocusable(shape = RoundedCornerShape(8.dp), borderWidth = 3.dp, addFocusTarget = false),
    thumbnail = chapterThumbnail(item, showFirstPageThumbnail),
    thumbnailAspectRatio = chapterThumbnailAspectRatio(item),
    highlightCurrent = true,
        )
        if (item.pornhwaTags.isNotEmpty() || item.pornhwaCharacters.isNotEmpty()) {
            PornhwaMetaRow(
                item = item,
                selectedTags = pornhwaSelectedTags,
                selectedCharacters = pornhwaSelectedCharacters,
                onTagClick = onPornhwaTagClick,
                onTagLongClick = onPornhwaTagLongClick,
                onCharacterClick = onPornhwaCharacterClick,
                onCharacterLongClick = onPornhwaCharacterLongClick,
                compact = true,
            )
        }
    }
}

@Composable
private fun chapterThumbnail(
    item: ChapterListItem,
    showFirstPage: Boolean,
): (@Composable BoxScope.() -> Unit)? {
    val metadata = remember(item.chapter.sourceData) {
        ChapterArtworkCodec.decode(item.chapter.sourceData)
    } ?: return if (showFirstPage) firstPageThumbnail(item.chapter) else null
    val thumbnailUrl = metadata.posterUrl
    val context = LocalContext.current
    val request = remember(context, item.chapter.source.name, metadata) {
        val cacheKey = "${item.chapter.source.name}:$thumbnailUrl:${metadata.posterHeaders.hashCode()}"
        ImageRequest.Builder(context)
            .data(thumbnailUrl)
            .mangaSourceExtra(item.chapter.source)
            .httpHeaders(NetworkHeaders.Builder().apply {
                metadata.posterHeaders.forEach { (name, value) -> set(name, value) }
            }.build())
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .build()
    }
    val isVideo = item.chapter.source.getContentType() == ContentType.VIDEO ||
        item.chapter.source.getContentType() == ContentType.HENTAI_VIDEO ||
        item.chapter.source == org.skepsun.kototoro.core.model.LocalVideoSource
    val framePreviews = if (isVideo) {
        remember(context.applicationContext) {
            EntryPointAccessors.fromApplication<ChapterThumbnailEntryPoint>(context.applicationContext)
                .videoFramePreviews
        }
    } else {
        null
    }
    return {
        if (framePreviews != null) {
            SwipePreviewThumbnail(
                item = item,
                request = request,
                headers = metadata.posterHeaders,
                previews = framePreviews,
            )
        } else {
            AsyncImage(
                model = request,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

/**
 * Video thumbnail with swipe-to-preview: dragging horizontally across the thumbnail
 * scrubs through extracted frames of the video (starting from the touch position);
 * releasing restores the poster. Ordinary taps/long-presses keep their usual meaning
 * (open / select) — this only engages once a horizontal drag takes over.
 */
@Composable
private fun SwipePreviewThumbnail(
    item: ChapterListItem,
    request: coil3.request.ImageRequest,
    headers: Map<String, String>,
    previews: VideoFramePreviews,
) {
    var previewBitmap by remember(item.chapter.id) { mutableStateOf<Bitmap?>(null) }
    var durationMs by remember(item.chapter.id) { mutableStateOf<Long?>(null) }
    var previewJob by remember(item.chapter.id) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val url = item.chapter.url

    fun launchPreview(fraction: Float) {
        previewJob?.cancel()
        previewJob = scope.launch {
            if (durationMs == null) {
                durationMs = previews.durationMs(url, headers)
            }
            val duration = durationMs ?: return@launch
            delay(60)
            previewBitmap = previews.frameAt(url, headers, (fraction * duration).toLong())
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(item.chapter.id) {
                var accumulatedX = 0f
                var startFraction = 0f
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        accumulatedX = 0f
                        startFraction = if (size.width > 0) {
                            (offset.x / size.width).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        launchPreview(startFraction)
                    },
                    onHorizontalDrag = { change, dragAmount ->
                        change.consume()
                        accumulatedX += dragAmount
                        val fraction = if (size.width > 0) {
                            (startFraction + accumulatedX / size.width).coerceIn(0f, 1f)
                        } else {
                            startFraction
                        }
                        launchPreview(fraction)
                    },
                    onDragEnd = { previewBitmap = null },
                    onDragCancel = { previewBitmap = null },
                )
            },
    ) {
        val context = LocalContext.current
        Crossfade(
            targetState = previewBitmap,
            animationSpec = if (context.isAnimationsEnabled) {
                KototoroMotion.tweenEaseOut(120)
            } else {
                tween(0)
            },
            label = "thumbnailPreview",
            modifier = Modifier.fillMaxSize(),
        ) { bitmap ->
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                AsyncImage(
                    model = request,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

/** Source artwork keeps its landscape frame; the first-page fallback is portrait. */
@Composable
private fun chapterThumbnailAspectRatio(item: ChapterListItem): Float {
    val hasArtwork = remember(item.chapter.sourceData) {
        ChapterArtworkCodec.decode(item.chapter.sourceData) != null
    }
    val isLocalVideo = item.chapter.source == org.skepsun.kototoro.core.model.LocalVideoSource
    return if (hasArtwork || isLocalVideo) EPISODE_THUMBNAIL_ASPECT_RATIO else PAGE_THUMBNAIL_ASPECT_RATIO
}

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ChapterThumbnailEntryPoint {
    val chapterThumbnailResolver: ChapterThumbnailResolver
    val localChapterStatsResolver: LocalChapterStatsResolver
    val videoFramePreviews: VideoFramePreviews
}

/** The chapter's first page, looked up only once the card is composed; null for chapters without pages to show. */
@Composable
private fun firstPageThumbnail(chapter: ContentChapter): (@Composable BoxScope.() -> Unit)? {
    val context = LocalContext.current
    val resolver = remember(context.applicationContext) {
        EntryPointAccessors.fromApplication<ChapterThumbnailEntryPoint>(context.applicationContext)
            .chapterThumbnailResolver
    }
    if (!resolver.supports(chapter)) return null
    return {
        val image by produceState<Any?>(null, chapter.id, chapter.url) {
            value = resolver.thumbnail(chapter)
        }
        image?.let { model ->
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun ChapterListItem.cardData(): ChapterCardData {
    val context = LocalContext.current
    val stats = downloadedStats()
    val statsText = stats?.let {
        listOfNotNull(
            it.pages?.let { pages -> context.resources.getQuantityString(R.plurals.chapter_pages_count, pages, pages) },
            it.words?.let { words ->
                context.resources.getQuantityString(
                    R.plurals.chapter_words_count,
                    words,
                    NumberFormat.getInstance().format(words),
                )
            },
            it.bytes?.let { bytes -> Formatter.formatShortFileSize(context, bytes) },
        ).joinToString(" • ").ifEmpty { null }
    }
    return ChapterCardData(
        title = getTitle(context.resources),
        description = listOfNotNull(description, statsText).joinToString(" • ").ifEmpty { null },
        isCurrent = isCurrent,
        isUnread = !isDimmed,
        isBookmarked = isBookmarked,
        isDownloaded = isDownloaded,
        isNew = isNew,
        isTranslated = isTranslated,
    )
}

/** Page count and size of a downloaded chapter, read from local storage once the card is composed (#703). */
@Composable
private fun ChapterListItem.downloadedStats(): LocalChapterStats? {
    if (!isDownloaded) return null
    val context = LocalContext.current
    val resolver = remember(context.applicationContext) {
        EntryPointAccessors.fromApplication<ChapterThumbnailEntryPoint>(context.applicationContext)
            .localChapterStatsResolver
    }
    return androidx.compose.runtime.key(chapter.id, chapter.url, videoStatsUri) {
        produceState<LocalChapterStats?>(null) {
            value = resolver.stats(chapter, videoStatsUri)
        }.value
    }
}
