package org.skepsun.kototoro.details.domain

/**
 * Generic grouping for sources that expose one series as separate numbered entries
 * (e.g. HentaiRead lists "boku no kaa-san, boku no suki na hito 1" .. "... 9" as
 * individual manga instead of one manga with chapters). Pure functions only, so the
 * merge rules can be unit-tested without Android or a live source.
 */
data class EpisodeTitle(
    /** Title with the trailing episode marker removed. */
    val baseTitle: String,
    val episodeNumber: Float,
)

/** One matched sibling episode: its parsed number and the original candidate. */
data class GroupedEpisode<T>(
    val episodeNumber: Float,
    val candidate: T,
)

object SeriesEpisodeGrouping {

    /**
     * Trailing episode marker: an optional keyword (Episode/Ep/Ch/Chapter/Part/Vol/No/#)
     * and a number, at the very end of the title, preceded by a separator (or a bracket).
     * The separator requirement keeps mid-title numbers and glued-on digits (years in a
     * slug-like title) from being treated as episode numbers.
     */
    private val SERIES_EPISODE_SUFFIX = Regex(
        "(?:^|[\\s\\-\\:#\\(\\[])(?:episode|ep|ch(?:apter)?|part|vol(?:ume)?|no\\.?|#)?\\s*(\\d+(?:\\.\\d+)?)\\s*[\\)\\]]?$",
        RegexOption.IGNORE_CASE,
    )

    fun parseEpisodeSuffix(title: String): EpisodeTitle? {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return null
        val match = SERIES_EPISODE_SUFFIX.find(trimmed) ?: return null
        val base = trimmed.substring(0, match.range.first).trim().trimEnd('-', ':', '#', '(', '[').trim()
        if (base.isEmpty()) return null
        val number = match.groupValues[1].toFloatOrNull() ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        return EpisodeTitle(baseTitle = base, episodeNumber = number)
    }

    fun normalizeSeriesTitle(value: String): String {
        return value.lowercase()
            .replace('\u00A0', ' ')
            .replace(Regex("[\\s\\p{Punct}]+"), " ")
            .trim()
    }

    /**
     * Groups [candidates] that are numbered episodes of the same work as the current
     * item. Strong-signal only, to avoid merging different works with similar names:
     * every candidate's parsed base must normalize-equal the current item's base, the
     * current item itself must be among the candidates (matched by url, then id), and
     * at least two distinct episode numbers must remain after dedup. Returns episodes
     * sorted ascending by number, or null when no safe grouping exists.
     */
    fun <T> groupEpisodes(
        currentTitle: String,
        currentUrl: String,
        currentId: Long,
        candidates: List<T>,
        titleOf: (T) -> String,
        urlOf: (T) -> String,
        idOf: (T) -> Long,
    ): List<GroupedEpisode<T>>? {
        val current = parseEpisodeSuffix(currentTitle) ?: return null
        val normalizedBase = normalizeSeriesTitle(current.baseTitle)
        if (normalizedBase.isEmpty()) return null

        val seenIdentities = HashSet<String>()
        val seenNumbers = HashSet<Float>()
        val grouped = ArrayList<GroupedEpisode<T>>()
        var currentPresent = false
        for (candidate in candidates) {
            val url = urlOf(candidate)
            val id = idOf(candidate)
            if (url.isNotBlank() && url == currentUrl) currentPresent = true
            if (id == currentId && currentId != 0L) currentPresent = true

            val parsed = parseEpisodeSuffix(titleOf(candidate)) ?: continue
            if (normalizeSeriesTitle(parsed.baseTitle) != normalizedBase) continue
            val identity = url.takeIf { it.isNotBlank() }?.let { "url:$it" } ?: "id:$id"
            if (!seenIdentities.add(identity)) continue
            if (!seenNumbers.add(parsed.episodeNumber)) continue
            grouped.add(GroupedEpisode(episodeNumber = parsed.episodeNumber, candidate = candidate))
        }
        if (!currentPresent) return null
        if (grouped.size < 2) return null
        return grouped.sortedBy { it.episodeNumber }
    }
}
