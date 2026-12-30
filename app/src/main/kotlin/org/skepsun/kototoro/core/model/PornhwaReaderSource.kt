package org.skepsun.kototoro.core.model

import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType

data object PornhwaReaderSource : ContentSource {
    override val name: String = "PornhwaReader"
    override val locale: String = "en"

    override val contentType: ContentType
        get() = ContentType.HENTAI_MANGA
}
