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
