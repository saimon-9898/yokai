package org.skepsun.kototoro.details.data.pornhwadb

data class PornhwaDbCharacter(
    val name: String,
    val imageUrl: String? = null,
    val url: String? = null,
)

data class PornhwaDbChapterScene(
    val name: String,
    val url: String? = null,
    val chapterNumber: Float? = null,
    val type: String? = null, // Standard / Uncensored
    /** Last chapter of a grouped scene range (API chapterEnd); null = single chapter. */
    val chapterEnd: Float? = null,
    val tags: List<String> = emptyList(),
    val characters: List<PornhwaDbCharacter> = emptyList(),
)

data class PornhwaDbMetadata(
    val title: String,
    val url: String,
    val rating: String? = null,
    val tags: List<String> = emptyList(),
    val characters: List<PornhwaDbCharacter> = emptyList(),
    val chapters: List<PornhwaDbChapterScene> = emptyList(),
)

/** Scene metadata for one chapter/episode, shown on chapter rows and used for in-place filtering. */
data class PornhwaChapterMeta(
    val tags: List<String> = emptyList(),
    val characters: List<PornhwaDbCharacter> = emptyList(),
    val type: String? = null,
) {
    fun matches(selectedTags: Set<String>, selectedCharacters: Set<String>): Boolean {
        if (selectedTags.isNotEmpty() && !selectedTags.all { sel -> tags.any { it.equals(sel, ignoreCase = true) } }) {
            return false
        }
        if (selectedCharacters.isNotEmpty() && !selectedCharacters.all { sel ->
            characters.any { it.name.equals(sel, ignoreCase = true) }
        }) {
            return false
        }
        return true
    }
}

fun PornhwaDbChapterScene.toMeta(): PornhwaChapterMeta = PornhwaChapterMeta(
    tags = tags,
    characters = characters,
    type = type,
)

fun PornhwaDbMetadata.metaFor(chapterNumber: Float?): PornhwaChapterMeta? {
    val num = chapterNumber ?: return null
    // Grouped scenes span chapterStart..chapterEnd (e.g. one scene covering chapters 4-6).
    val inRange = chapters.firstOrNull { scene ->
        val start = scene.chapterNumber ?: return@firstOrNull false
        val end = scene.chapterEnd ?: start
        num >= start - 0.001f && num <= end + 0.001f
    }
    if (inRange != null) return inRange.toMeta()
    val near = chapters.firstOrNull {
        it.chapterNumber != null && kotlin.math.abs(it.chapterNumber - num) < 0.01f
    } ?: return null
    return near.toMeta()
}

/** A name that is a heading/link label, not a real character (e.g. the "Characters" nav link). */
fun String.isBogusCharacterName(): Boolean {
    val n = trim()
    return n.isBlank() || n.equals("characters", ignoreCase = true) || n.equals("character", ignoreCase = true)
}
