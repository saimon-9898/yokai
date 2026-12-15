package org.skepsun.kototoro.video.ui

import android.os.Bundle
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil3.compose.AsyncImage
import dagger.hilt.android.AndroidEntryPoint
import org.skepsun.kototoro.R
import org.skepsun.kototoro.core.nav.AppRouter
import org.skepsun.kototoro.core.nav.ReaderIntent
import org.skepsun.kototoro.core.nav.router
import org.skepsun.kototoro.cloudstream.runtime.CloudstreamMetadataCodec
import org.skepsun.kototoro.core.ui.compose.DetailsTagChip
import org.skepsun.kototoro.core.ui.compose.DetailsTagChips
import org.skepsun.kototoro.core.ui.compose.KototoroMotion
import org.skepsun.kototoro.core.util.ext.isAnimationsEnabled
import org.skepsun.kototoro.core.ui.BaseComposeActivity
import org.skepsun.kototoro.core.util.ext.getParcelableExtraCompat
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.core.model.parcelable.ParcelableContent
import org.skepsun.kototoro.reader.ui.ReaderState

/**
 * Student-facing page for a single video: tapping a video chapter in a series'
 * chapter list opens this page first (cover, title, Play/Resume, Download,
 * series link) instead of jumping straight into the fullscreen player.
 */
@AndroidEntryPoint
class VideoPageActivity : BaseComposeActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manga = intent.getParcelableExtraCompat<ParcelableContent>(AppRouter.KEY_MANGA)?.manga
        if (manga == null) {
            finish()
            return
        }
        val state = intent.getParcelableExtraCompat<ReaderState>(ReaderIntent.EXTRA_STATE)
        val chapter = manga.chapters?.firstOrNull { it.id == state?.chapterId }
            ?: manga.chapters?.firstOrNull()
        setComposeContent {
            VideoPageScreen(
                manga = manga,
                chapter = chapter,
                onPlay = { router.openVideo(manga, chapter?.id) },
                onOpenSeries = { router.openDetails(manga) },
                onBack = { finish() },
            )
        }
    }
}

@Composable
private fun VideoPageScreen(
    manga: Content,
    chapter: ContentChapter?,
    onPlay: () -> Unit,
    onOpenSeries: () -> Unit,
    onBack: () -> Unit,
    viewModel: VideoPageViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    LaunchedEffect(manga.id, chapter?.id) {
        viewModel.loadProgress(manga, chapter?.id)
    }
    val heroUrl = manga.largeCoverUrl ?: manga.coverUrl
    val progress = viewModel.progress
    val isRemoteChapter = chapter != null &&
        (chapter.url.startsWith("http://") || chapter.url.startsWith("https://"))
    val title = chapter?.title?.takeIf { it.isNotBlank() }
        ?: manga.title
    val meta = listOfNotNull(
        chapter?.number?.takeIf { it > 0f }?.let { formatChapterNumber(it) },
        chapter?.volume?.takeIf { it > 0 }?.let { "Vol. $it" },
        chapter?.scanlator?.takeIf { it.isNotBlank() },
    ).joinToString(" • ")
    val animationsEnabled = context.isAnimationsEnabled
    var playVisible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (animationsEnabled) delay(140)
        playVisible = true
    }
    val playScale by animateFloatAsState(
        targetValue = if (!animationsEnabled || playVisible) 1f else 0.92f,
        animationSpec = KototoroMotion.PullSettleSpring,
        label = "videoPagePlayScale",
    )
    val playAlpha by animateFloatAsState(
        targetValue = if (!animationsEnabled || playVisible) 1f else 0f,
        animationSpec = KototoroMotion.fadeFast(),
        label = "videoPagePlayAlpha",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState()),
    ) {
        AnimatedSection(index = 0) {
        Box(modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            if (!heroUrl.isNullOrBlank()) {
                AsyncImage(
                    model = heroUrl,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
                )
            }
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .padding(12.dp)
                    .align(Alignment.TopStart)
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), CircleShape),
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
            }
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        scaleX = playScale
                        scaleY = playScale
                        alpha = playAlpha
                    }
                    .size(72.dp)
                    .clickable(onClick = onPlay),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(40.dp),
                    )
                }
            }
            if (progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth(progress.coerceIn(0.02f, 1f))
                        .height(4.dp)
                        .background(MaterialTheme.colorScheme.primary),
                )
            }
        }
        }

        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AnimatedSection(index = 1) {
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            if (chapter != null && chapter.title != null) {
                Text(
                    manga.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text(
                manga.source.name,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (progress > 0f) {
                Text(
                    stringResource(R.string.video_page_resume_at, (progress * 100).toInt()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            }

            AnimatedSection(index = 2) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onPlay, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.size(6.dp))
                    Text(stringResource(if (progress > 0f) R.string.video_page_resume else R.string.video_page_play))
                }
                if (isRemoteChapter && chapter != null) {
                    OutlinedButton(
                        onClick = {
                            viewModel.download(manga, chapter) { ok ->
                                Toast.makeText(
                                    context,
                                    context.getString(
                                        if (ok) R.string.video_page_download_started else R.string.video_page_download_failed,
                                    ),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        enabled = !viewModel.isDownloading,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Download, contentDescription = null)
                        Spacer(Modifier.size(6.dp))
                        Text(stringResource(R.string.video_page_download))
                    }
                }
            }

            }
            AnimatedSection(index = 3) {
            if (manga.tags.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.tags),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                DetailsTagChips(
                    tags = manga.tags.map { tag -> DetailsTagChip(tag.title, tag.title) },
                )
            }

            }
            val cloudstreamMeta = remember(manga.sourceData) {
                CloudstreamMetadataCodec.decodeContent(manga.sourceData)
            }
            val performerLabels = cloudstreamMeta?.actors.orEmpty().map { actor ->
                actor.roleName?.takeIf { it.isNotBlank() }?.let { role ->
                    "${actor.name} · $role"
                } ?: actor.name
            }.ifEmpty { manga.authors.toList() }
            AnimatedSection(index = 4) {
            if (performerLabels.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.details_performers),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                DetailsTagChips(
                    tags = performerLabels.map { label -> DetailsTagChip(label, label) },
                )
            }

            }
            AnimatedSection(index = 5) {
            val cloudMetaLine = listOfNotNull(
                cloudstreamMeta?.year?.takeIf { it > 0 }?.toString(),
                cloudstreamMeta?.durationMinutes?.takeIf { it > 0 }?.let { "$it min" },
                cloudstreamMeta?.quality?.takeIf { it.isNotBlank() },
            ).joinToString(" • ")
            if (cloudMetaLine.isNotEmpty()) {
                Text(
                    cloudMetaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            TextButton(onClick = onOpenSeries) {
                Text(stringResource(R.string.video_page_open_series))
            }

            }
            AnimatedSection(index = 6) {
            val description = manga.description
                ?.replace(Regex("<[^>]+>"), " ")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
            if (!description.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.description), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            }
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

/**
 * Staggered entrance for one video-page section: fade + gentle rise, 45ms per index.
 * Purpose: prevent the jarring teleport of a freshly opened page. With system animations
 * disabled this renders content immediately (no movement, no delay).
 */
@Composable
private fun AnimatedSection(index: Int, content: @Composable () -> Unit) {
    val context = LocalContext.current
    if (!context.isAnimationsEnabled) {
        content()
        return
    }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(index * 45L)
        visible = true
    }
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = KototoroMotion.fadeFast()) +
            slideInVertically(animationSpec = KototoroMotion.tweenEaseOut(240)) { fullHeight -> fullHeight / 6 },
    ) {
        content()
    }
}

private fun formatChapterNumber(number: Float): String =
    if (number == number.toInt().toFloat()) number.toInt().toString() else number.toString()
