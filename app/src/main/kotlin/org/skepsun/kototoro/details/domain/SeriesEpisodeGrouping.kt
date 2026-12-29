package org.skepsun.kototoro.details.domain

/**
 * Generic grouping for sources that expose one series as separate numbered entries
 * (e.g. HentaiRead lists "Hametsu no Itte 1" .. "... 7" as individual manga instead
 * of one manga with chapters), including multi-language variants of the same work.
 * Pure functions only, so the merge rules can be unit-tested without Android or a
 * live source.
 */
data class EpisodeTitle(
    /** Title with the trailing episode marker (and any language marker) removed. */
    val baseTitle: String,
    val episodeNumber: Float,
)

/** A language detected from a title/url marker, e.g. "[English]", "(EN)", a flag emoji, "/en/". */
data class DetectedLanguage(
    val code: String,
    val label: String,
)

/** One matched sibling episode: its parsed number, language (when detected), and candidate. */
data class GroupedEpisode<T>(
    val episodeNumber: Float,
    val candidate: T,
    val language: DetectedLanguage? = null,
)

/** Episode number assigned to the unnumbered base entry ("Hametsu no Itte") of a series. */
const val SERIES_BASE_ENTRY_NUMBER = 0f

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

    private val LANGUAGE_NAMES: Map<String, List<String>> = mapOf(
        "en" to listOf("english", "eng"),
        "ja" to listOf("japanese", "jpn", "jp"),
        "ko" to listOf("korean", "kor", "kr"),
        "zh" to listOf("chinese", "zho", "chi"),
        "fr" to listOf("french", "fra", "fre"),
        "de" to listOf("german", "deu", "ger"),
        "es" to listOf("spanish", "spa", "esp"),
        "pt" to listOf("portuguese", "por"),
        "ru" to listOf("russian", "rus"),
        "it" to listOf("italian", "ita"),
        "th" to listOf("thai"),
        "id" to listOf("indonesian", "ind"),
        "vi" to listOf("vietnamese", "vie"),
        "tr" to listOf("turkish", "tur"),
        "ar" to listOf("arabic", "ara"),
        "hi" to listOf("hindi", "hin"),
        "pl" to listOf("polish", "pol"),
        "nl" to listOf("dutch", "nld", "dut"),
    )

    private val LANGUAGE_TOKENS: Map<String, DetectedLanguage> = listOf(
        "en" to DetectedLanguage("en", "English"),
        "ja" to DetectedLanguage("ja", "Japanese"),
        "ko" to DetectedLanguage("ko", "Korean"),
        "zh" to DetectedLanguage("zh", "Chinese"),
        "fr" to DetectedLanguage("fr", "French"),
        "de" to DetectedLanguage("de", "German"),
        "es" to DetectedLanguage("es", "Spanish"),
        "pt" to DetectedLanguage("pt", "Portuguese"),
        "ru" to DetectedLanguage("ru", "Russian"),
        "it" to DetectedLanguage("it", "Italian"),
        "th" to DetectedLanguage("th", "Thai"),
        "id" to DetectedLanguage("id", "Indonesian"),
        "vi" to DetectedLanguage("vi", "Vietnamese"),
        "tr" to DetectedLanguage("tr", "Turkish"),
        "ar" to DetectedLanguage("ar", "Arabic"),
        "hi" to DetectedLanguage("hi", "Hindi"),
        "pl" to DetectedLanguage("pl", "Polish"),
        "nl" to DetectedLanguage("nl", "Dutch"),
    ).flatMap { (code, language) ->
        val aliases = LANGUAGE_NAMES[code].orEmpty() + code
        aliases.map { it.lowercase() to language }
    }.toMap()

    private fun flagEmoji(code: String): String {
        val first = 0x1F1E6 + (code[0] - 'a')
        val second = 0x1F1E6 + (code[1] - 'a')
        return String(intArrayOf(first, second), 0, 2)
    }

    private val LANGUAGE_FLAGS: Map<String, DetectedLanguage> = mapOf(
        "gb" to "en", "us" to "en", "au" to "en", "ca" to "en",
        "jp" to "ja", "kr" to "ko", "cn" to "zh", "tw" to "zh", "hk" to "zh",
        "fr" to "fr", "de" to "de", "es" to "es", "pt" to "pt", "br" to "pt",
        "ru" to "ru", "it" to "it", "th" to "th", "id" to "id", "vn" to "vi",
        "tr" to "tr", "sa" to "ar", "ae" to "ar", "in" to "hi",
        "pl" to "pl", "nl" to "nl",
    ).mapKeys { (country, _) -> flagEmoji(country) }
        .mapValues { (_, code) -> LANGUAGE_TOKENS.getValue(code) }

    private val BRACKET_GROUP = Regex("""[\(\[]\s*([^\]\)]{1,24})\s*[\)\]]""")
    private val LANGUAGE_TOKEN_ALTERNATION = LANGUAGE_TOKENS.keys
        .sortedByDescending { it.length }
        .joinToString("|") { Regex.escape(it) }
    private val LEADING_LANGUAGE = Regex(
        """(?i)^\s*(?:$LANGUAGE_TOKEN_ALTERNATION)\s*[-:]\s+""",
    )
    private val TRAILING_LANGUAGE = Regex(
        """(?i)[\s\-:]+(?:$LANGUAGE_TOKEN_ALTERNATION)\s*$""",
    )

    /**
     * Detects the translation language of an entry from, in order: a flag emoji in the
     * title, a bracketed/parenthesised marker ("[English]", "(EN)"), a language segment
     * or fragment in the url ("/en/", "-english-"), or a leading/trailing standalone
     * language word in the title. Returns null when nothing recognisable is present.
     */
    fun detectLanguage(title: String, url: String = ""): DetectedLanguage? {
        for ((flag, language) in LANGUAGE_FLAGS) {
            if (title.contains(flag)) return language
        }
        for (match in BRACKET_GROUP.findAll(title)) {
            languageFromTokenContent(match.groupValues[1])?.let { return it }
        }
        if (url.isNotBlank()) {
            for (segment in url.lowercase().split('/', '-', '_', '.', '?', '&', '=', '#')) {
                LANGUAGE_TOKENS[segment]?.let { return it }
            }
        }
        val words = title.lowercase().split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
        words.firstOrNull()?.let { LANGUAGE_TOKENS[it]?.let { language -> return language } }
        words.lastOrNull()?.let { LANGUAGE_TOKENS[it]?.let { language -> return language } }
        return null
    }

    private fun languageFromTokenContent(content: String): DetectedLanguage? {
        val normalized = content.trim().lowercase()
        LANGUAGE_TOKENS[normalized]?.let { return it }
        return normalized.split(Regex("\\s+")).firstOrNull()?.let { LANGUAGE_TOKENS[it] }
    }

    /**
     * Removes language markers (flags, bracketed markers, leading/trailing language
     * words) so titles of different language versions normalize to the same base.
     * Non-language bracketed text ("[2024]", "[Completed]") is left untouched.
     */
    fun stripLanguageMarkers(title: String): String {
        var result = title
        for (flag in LANGUAGE_FLAGS.keys) {
            result = result.replace(flag, " ")
        }
        result = BRACKET_GROUP.replace(result) { match ->
            if (languageFromTokenContent(match.groupValues[1]) != null) " " else match.value
        }
        result = LEADING_LANGUAGE.replace(result, "")
        // Trailing marker only when other title text remains before it.
        val trailing = TRAILING_LANGUAGE.find(result)
        if (trailing != null && result.substring(0, trailing.range.first).isNotBlank()) {
            result = result.substring(0, trailing.range.first)
        }
        return result.replace(Regex("\\s+"), " ").trim()
    }

    fun parseEpisodeSuffix(title: String): EpisodeTitle? {
        val trimmed = stripLanguageMarkers(title)
        if (trimmed.isEmpty()) return null
        val match = SERIES_EPISODE_SUFFIX.find(trimmed) ?: return null
        val base = trimmed.substring(0, match.range.first).trim().trimEnd('-', ':', '#', '(', '[').trim()
        if (base.isEmpty()) return null
        val number = match.groupValues[1].toFloatOrNull() ?: return null
        if (number.isNaN() || number.isInfinite()) return null
        return EpisodeTitle(baseTitle = base, episodeNumber = number)
    }

    /** Base title for searching siblings: parsed suffix base, or the stripped title itself. */
    fun seriesBaseTitle(title: String): String {
        return parseEpisodeSuffix(title)?.baseTitle
            ?: stripLanguageMarkers(title).trim().trimEnd('-', ':', '#', '(', '[').trim()
    }

    fun normalizeSeriesTitle(value: String): String {
        return value.lowercase()
            .replace('\u00A0', ' ')
            .replace(Regex("[\\s\\p{Punct}]+"), " ")
            .trim()
    }

    /**
     * Groups [candidates] that are episodes of the same work as the current item,
     * across language versions. Strong-signal only, to avoid merging different works
     * with similar names: every candidate's stripped base must normalize-equal the
     * current item's base, the current item itself must be among the candidates
     * (matched by url, then id), and at least two episodes must remain after dedup
     * (distinct numbers, or distinct languages). An unnumbered entry whose stripped
     * title equals the base counts as episode [SERIES_BASE_ENTRY_NUMBER]. When the
     * current item has a detected language and at least two same-language episodes
     * exist, only that language group is returned; otherwise all languages are
     * returned (each tagged, so the caller can branch the chapter list by language).
     * Returns episodes sorted by number then language, or null when no safe grouping.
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
        val currentLanguage = detectLanguage(currentTitle, currentUrl)
        val normalizedBase = normalizeSeriesTitle(seriesBaseTitle(currentTitle))
        if (normalizedBase.isEmpty()) return null

        var currentPresent = false
        val seenIdentities = HashSet<String>()
        val seenNumberLanguage = HashSet<Pair<Float, String>>()
        val matched = ArrayList<GroupedEpisode<T>>()
        for (candidate in candidates) {
            val url = urlOf(candidate)
            val id = idOf(candidate)
            if (url.isNotBlank() && url == currentUrl) currentPresent = true
            if (id == currentId && currentId != 0L) currentPresent = true

            val title = titleOf(candidate)
            val language = detectLanguage(title, url)
            val parsed = parseEpisodeSuffix(title)
            val number = when {
                parsed != null && normalizeSeriesTitle(parsed.baseTitle) == normalizedBase ->
                    parsed.episodeNumber
                parsed == null && normalizeSeriesTitle(stripLanguageMarkers(title)) == normalizedBase ->
                    SERIES_BASE_ENTRY_NUMBER
                else -> continue
            }
            val identity = url.takeIf { it.isNotBlank() }?.let { "url:$it" } ?: "id:$id"
            if (!seenIdentities.add(identity)) continue
            if (!seenNumberLanguage.add(number to (language?.code ?: ""))) continue
            matched.add(GroupedEpisode(episodeNumber = number, candidate = candidate, language = language))
        }
        if (!currentPresent) return null

        val sameLanguage = if (currentLanguage != null) {
            matched.filter { it.language?.code == currentLanguage.code }
        } else {
            emptyList()
        }
        val pool = if (sameLanguage.size >= 2) sameLanguage else matched
        if (pool.size < 2) return null
        val distinctNumbers = pool.map { it.episodeNumber }.distinct()
        val distinctLanguages = pool.mapNotNull { it.language?.code }.distinct()
        if (distinctNumbers.size < 2 && distinctLanguages.size < 2) return null
        return pool.sortedWith(compareBy<GroupedEpisode<T>> { it.episodeNumber }.thenBy { it.language?.label ?: "" })
    }
}
