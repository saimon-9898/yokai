package org.skepsun.kototoro.core.model

import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType

/**
 * Built-in Hentai2Read (hentai2read.com) reading source.
 *
 * The site was redesigned (series now live under /doujinshi/<id>-<slug>, reader under
 * /reader/<slug>/<chapterId>/page-1), which broke the legacy Mihon extension that
 * targeted the old structure — hence a built-in repository verified against the
 * current site instead of depending on the broken extension.
 */
data object Hentai2ReadSource : ContentSource {
    override val name: String = "Hentai2Read"
    override val locale: String = "en"

    override val contentType: ContentType
        get() = ContentType.HENTAI_MANGA
}
