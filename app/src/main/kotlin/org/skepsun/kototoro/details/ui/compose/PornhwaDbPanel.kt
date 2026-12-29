package org.skepsun.kototoro.details.ui.compose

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalUriHandler
import coil3.compose.AsyncImage
import org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbChapterScene
import org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbCharacter
import org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbMetadata
import org.skepsun.kototoro.details.data.pornhwadb.PornhwaDbMetadataService
import okhttp3.OkHttpClient

@OptIn(ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun PornhwaDbPanel(
    title: String,
    slugHint: String?,
    modifier: Modifier = Modifier,
    onTagClick: (String) -> Unit = {},
) {
    var loading by remember(title, slugHint) { mutableStateOf(true) }
    var meta by remember(title, slugHint) { mutableStateOf<PornhwaDbMetadata?>(null) }
    var selectedTags by remember(title, slugHint) { mutableStateOf(setOf<String>()) }
    var selectedChars by remember(title, slugHint) { mutableStateOf(setOf<String>()) }
    var filterMode by remember { mutableStateOf(false) }

    val client = remember { OkHttpClient.Builder().build() }
    LaunchedEffect(title, slugHint) {
        loading = true
        val slug = slugHint ?: title.lowercase().replace(Regex("""[^a-z0-9\s-]"""), "").trim().replace(Regex("""\s+"""), "-")
        meta = runCatching {
            PornhwaDbMetadataService(client).fetchBySlug(slug, readerSlug = slug)
        }.getOrNull()
        loading = false
    }

    val m = meta ?: run {
        if (loading) {
            Row(modifier = modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
        return
    }

    val filteredChapters = m.chapters.filter { ch ->
        (selectedTags.isEmpty() || selectedTags.all { t -> ch.tags.any { it.equals(t, true) } }) &&
        (selectedChars.isEmpty() || selectedChars.all { c -> ch.characters.any { it.name.equals(c, true) } })
    }

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val uriHandler = LocalUriHandler.current
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("PornhwaDB", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            m.pornhwaDbUrl?.let { url ->
                TextButton(onClick = { runCatching { uriHandler.openUri(url) } }) { Text("PornhwaDB") }
            }
        }
        m.rating?.let { Text("Rating: $it", style = MaterialTheme.typography.bodyMedium) }

        if (m.tags.isNotEmpty()) {
            Text("Tags", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                m.tags.forEach { tag ->
                    val selected = tag in selectedTags
                    FilterPill(text = tag, selected = selected, onClick = {
                        selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                    }, onLongClick = {
                        filterMode = true
                        selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                    })
                }
            }
        }

        if (m.characters.isNotEmpty()) {
            Text("Characters", style = MaterialTheme.typography.labelLarge)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                items(m.characters) { c ->
                    val selected = c.name in selectedChars
                    Column(
                        modifier = Modifier.combinedClickable(
                            onClick = { selectedChars = if (selected) selectedChars - c.name else selectedChars + c.name },
                            onLongClick = { filterMode = true; selectedChars = if (selected) selectedChars - c.name else selectedChars + c.name }
                        ),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        AsyncImage(
                            model = c.imageUrl,
                            contentDescription = c.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(56.dp).clip(CircleShape).background(if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(c.name, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (filterMode || selectedTags.isNotEmpty() || selectedChars.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${filteredChapters.size} chapters", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { selectedTags = emptySet(); selectedChars = emptySet(); filterMode = false }) { Text("Reset") }
                TextButton(onClick = { filterMode = false }) { Text("✅ Navigate") }
            }
        }

        if (filteredChapters.isNotEmpty()) {
            Text("Chapters", style = MaterialTheme.typography.labelLarge)
            if (loading) {
                repeat(3) { SkeletonLine() }
            }
            filteredChapters.take(200).forEach { ch ->
                ChapterSceneRow(ch = ch, onTagClick = { tag ->
                    selectedTags = if (tag in selectedTags) selectedTags - tag else selectedTags + tag
                })
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun FilterPill(text: String, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        Text(text, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChapterSceneRow(ch: PornhwaDbChapterScene, onTagClick: (String) -> Unit) {
    val uriHandler = LocalUriHandler.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !ch.url.isNullOrBlank()) { ch.url?.let { runCatching { uriHandler.openUri(it) } } }
            .padding(vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(ch.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            ch.type?.let {
                Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(it, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
        if (ch.tags.isNotEmpty() || ch.characters.isNotEmpty()) {
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ch.characters.take(3).forEach { c ->
                    Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(c.name, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
                    }
                }
                ch.tags.take(5).forEach { tag ->
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        modifier = Modifier.clickable { onTagClick(tag) }
                    ) {
                        Text(tag, modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun SkeletonLine() {
    Surface(
        modifier = Modifier.fillMaxWidth().height(18.dp).padding(vertical = 4.dp),
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {}
}
