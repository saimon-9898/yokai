package org.skepsun.kototoro.details.data.pornhwadb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory PornhwaDB metadata cache keyed by normalized title.
 *
 * Details enrichment, the PornhwaDB panel and the chapter list all read from here so a
 * single network fetch serves metadata display, per-chapter scene tags/characters and
 * in-place chapter filtering. [version] bumps on every [put] so collectors can re-attach
 * scene metadata to chapter rows without a reload.
 */
object PornhwaDbCache {

    private val lock = Any()
    private val byTitle = LinkedHashMap<String, PornhwaDbMetadata>()

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    fun put(metadata: PornhwaDbMetadata, aliasTitle: String? = null) {
        synchronized(lock) {
            byTitle[normalize(metadata.title)] = metadata
            // Callers know the media source's own title, which may differ from
            // the canonical PornhwaDB title (alt titles, source-side suffixes).
            // Alias it so chapter-list/reader lookups by content title still hit.
            if (!aliasTitle.isNullOrBlank()) {
                byTitle[normalize(aliasTitle)] = metadata
            }
        }
        _version.value = _version.value + 1
    }

    fun get(title: String): PornhwaDbMetadata? {
        if (title.isBlank()) return null
        synchronized(lock) {
            return byTitle[normalize(title)]
        }
    }

    fun metaFor(title: String, chapterNumber: Float?): PornhwaChapterMeta? =
        get(title)?.metaFor(chapterNumber)

    fun clear() {
        synchronized(lock) { byTitle.clear() }
    }

    internal fun normalize(title: String): String =
        title.lowercase().replace(Regex("""[^a-z0-9]+"""), " ").trim().replace(Regex("""\s+"""), " ")
}

/** Tag/character selection shared by the details panel, chapter list and reader overlay. */
data class PornhwaSelection(
    val tags: Set<String> = emptySet(),
    val characters: Set<String> = emptySet(),
) {
    val isActive: Boolean get() = tags.isNotEmpty() || characters.isNotEmpty()
}

object PornhwaChapterSelection {

    private val _flow = MutableStateFlow(PornhwaSelection())
    val flow: StateFlow<PornhwaSelection> = _flow.asStateFlow()

    fun set(tags: Set<String>, characters: Set<String>) {
        _flow.value = PornhwaSelection(tags = tags, characters = characters)
    }

    fun set(selection: PornhwaSelection) {
        _flow.value = selection
    }

    fun clear() {
        _flow.value = PornhwaSelection()
    }
}
