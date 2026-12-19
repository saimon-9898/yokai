package org.skepsun.kototoro.sync.lan

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Favourites/categories/bookmarks payload for LAN library sync. Same identity rules as
 * [LanProgressCodec]: works are referenced by configured online source + public URL only,
 * never by a peer's numeric ids, and entries never carry URLs to fetch. Local works are
 * excluded here; they reach a linked TV through the file server instead.
 */
@Serializable
data class LanLibraryBatch(
    val version: Int,
    val categories: List<LanCategoryEntry>,
    val favourites: List<LanFavouriteEntry>,
    val bookmarks: List<LanBookmarkEntry>,
) {
    companion object {
        const val CURRENT_VERSION = 1
    }
}

@Serializable
data class LanCategoryEntry(
    val name: String,
    val sortKey: Int,
    val order: String? = null,
    val track: Boolean,
    val showInLibrary: Boolean,
    val createdAt: Long,
    val deletedAt: Long,
)

@Serializable
data class LanFavouriteEntry(
    val source: String,
    val publicUrl: String,
    val categoryName: String,
    val sortKey: Int,
    val pinned: Boolean,
    val createdAt: Long,
    val deletedAt: Long,
    val updatedAt: Long,
    val folder: String? = null,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val work: LanWork? = null,
)

@Serializable
data class LanBookmarkEntry(
    val source: String,
    val publicUrl: String,
    val chapterId: Long,
    val pageId: Long,
    val page: Int,
    val scroll: Int,
    val imageUrl: String,
    val createdAt: Long,
    val percent: Float,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val work: LanWork? = null,
)

/**
 * Sent by the sync responder before any batches: where its local file server lives and the
 * token a linked peer must present. The token only exists inside the authenticated channel
 * and in the receiving device's private link store; it is never advertised over discovery.
 */
@Serializable
data class LanFileManifest(
    val deviceName: String,
    val host: String,
    val port: Int,
    val token: String,
    val protocol: Int = 1,
)

object LanLibraryCodec {
    const val MAX_BYTES = 512 * 1024
    const val MAX_ENTRIES = 1_000

    private val json = Json { encodeDefaults = true }
    private val tokenPattern = Regex("[0-9a-f]{64}")
    private val hostPattern = Regex("[A-Za-z0-9.-]{1,253}")

    fun encode(batch: LanLibraryBatch, includeWorks: Boolean): ByteArray {
        validate(batch, includeWorks)
        return json.encodeToString(LanLibraryBatch.serializer(), batch).encodeToByteArray()
            .also { require(it.size <= MAX_BYTES) }
    }

    fun decode(bytes: ByteArray, includeWorks: Boolean): LanLibraryBatch {
        require(bytes.size in 1..MAX_BYTES)
        return json.decodeFromString(
            LanLibraryBatch.serializer(),
            bytes.decodeToString(throwOnInvalidSequence = true),
        ).also { validate(it, includeWorks) }
    }

    fun encodeManifest(manifest: LanFileManifest): ByteArray {
        validateManifest(manifest)
        return json.encodeToString(LanFileManifest.serializer(), manifest).encodeToByteArray()
            .also { require(it.size <= 1024) }
    }

    fun decodeManifest(bytes: ByteArray): LanFileManifest {
        require(bytes.size in 1..1024)
        return json.decodeFromString(
            LanFileManifest.serializer(),
            bytes.decodeToString(throwOnInvalidSequence = true),
        ).also { validateManifest(it) }
    }

    fun isValidManifest(manifest: LanFileManifest): Boolean =
        runCatching { validateManifest(manifest) }.isSuccess

    private fun validateManifest(manifest: LanFileManifest) {
        require(manifest.deviceName.length in 1..64 && manifest.deviceName.none { it.isISOControl() })
        require(hostPattern.matches(manifest.host))
        require(manifest.port in 1..65535)
        require(tokenPattern.matches(manifest.token))
        require(manifest.protocol == 1)
    }

    private fun validate(batch: LanLibraryBatch, includeWorks: Boolean) {
        require(batch.version == LanLibraryBatch.CURRENT_VERSION)
        require(batch.categories.size <= MAX_ENTRIES)
        require(batch.favourites.size <= MAX_ENTRIES)
        require(batch.bookmarks.size <= MAX_ENTRIES)
        val categoryNames = HashSet<String>()
        batch.categories.forEach { category ->
            require(category.name.length in 1..128 && category.name.isNotBlank() && category.name.none { it.isISOControl() })
            require(categoryNames.add(category.name))
            require(category.sortKey in -1_000_000..1_000_000)
            require(category.createdAt >= 0 && category.deletedAt >= 0)
            require((category.order?.length ?: 0) <= 64)
        }
        val favouriteKeys = HashSet<Triple<String, String, String>>()
        batch.favourites.forEach { favourite ->
            require(LanProgressCodec.isSupportedIdentity(favourite.source, favourite.publicUrl))
            require(favouriteKeys.add(Triple(favourite.source, favourite.publicUrl, favourite.categoryName)))
            require(favourite.categoryName.length in 1..128 && favourite.categoryName.none { it.isISOControl() })
            require(favourite.sortKey in -1_000_000..1_000_000)
            require(favourite.createdAt >= 0 && favourite.deletedAt >= 0 && favourite.updatedAt >= 0)
            require((favourite.folder?.length ?: 0) <= 256)
            validateWork(favourite.work, includeWorks)
        }
        val bookmarkKeys = HashSet<Pair<String, Long>>()
        batch.bookmarks.forEach { bookmark ->
            require(LanProgressCodec.isSupportedIdentity(bookmark.source, bookmark.publicUrl))
            require(bookmarkKeys.add(bookmark.publicUrl to bookmark.pageId))
            require(bookmark.page >= 0 && bookmark.scroll >= 0 && bookmark.createdAt >= 0)
            require(bookmark.percent.isFinite())
            require(bookmark.imageUrl.length <= 4096 && bookmark.imageUrl.none { it.isISOControl() })
            validateWork(bookmark.work, includeWorks)
        }
    }

    private fun validateWork(work: LanWork?, includeWorks: Boolean) {
        work?.let {
            require(includeWorks)
            require(it.title.length in 1..256 && it.title.isNotBlank() && it.title.none { c -> c.isISOControl() })
            require((it.contentType?.length ?: 0) <= 32 && (it.contentRating?.length ?: 0) <= 32)
        }
    }

}
