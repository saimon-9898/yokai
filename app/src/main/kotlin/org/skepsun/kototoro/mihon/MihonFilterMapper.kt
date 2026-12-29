package org.skepsun.kototoro.mihon

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import org.skepsun.kototoro.core.source.MihonFilterRules
import org.skepsun.kototoro.core.source.SourceFilterChange
import org.skepsun.kototoro.core.source.SourceFilterKind
import org.skepsun.kototoro.core.source.SourceFilterNode
import org.skepsun.kototoro.core.source.SourceFilterValue
import org.skepsun.kototoro.core.source.SourceRef
import org.skepsun.kototoro.core.source.SourceTriState
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentListFilterOptions
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentTagGroup

/** Android ABI adapter; tag/group/state rules are shared with the JVM source host. */
object MihonFilterMapper {
    fun mapOptions(mihonFilters: FilterList, source: ContentSource): ContentListFilterOptions =
        mapOptions(snapshot(mihonFilters).nodes, source)

    internal fun snapshot(mihonFilters: FilterList): Snapshot = Snapshot(mihonFilters)

    fun mapOptions(nodes: List<SourceFilterNode>, source: ContentSource): ContentListFilterOptions {
        val projected = MihonFilterRules.options(nodes,
            SourceRef(source.name, source.locale, source.contentType.name))
        fun tags(values: Set<org.skepsun.kototoro.core.source.SourceTag>) =
            values.mapTo(linkedSetOf()) { ContentTag(it.title, it.key, source) }
        return ContentListFilterOptions(
            availableTags = tags(projected.availableTags),
            tagGroups = projected.tagGroups.map { ContentTagGroup(it.title, tags(it.tags), it.isExclusive) },
        )
    }

    fun updateMihonFilters(mihonFilters: FilterList, kotoFilter: ContentListFilter, source: ContentSource) {
        val snapshot = Snapshot(mihonFilters)
        // Details-page tags carry display titles with slug keys, not native filter keys.
        // Resolve them against the projected options by title; unmatched tags fall back
        // to a TEXT filter (preferring a tag-named one), which is how tag taxonomies are
        // entered on sources whose filters are free-text (e.g. HentaiRead "Tags").
        val projected = MihonFilterRules.options(snapshot.nodes,
            SourceRef(source.name, source.locale, source.contentType.name))
        val knownKeys = projected.availableTags.mapTo(HashSet()) { it.key }
        val keysByTitle = projected.availableTags.groupBy({ it.title.lowercase() }, { it.key })
        fun resolve(tags: Set<ContentTag>): Set<String> {
            val resolved = linkedSetOf<String>()
            for (tag in tags) {
                // Text-input tags carry their entered value as "<key>=<value>".
                if (tag.key in knownKeys || knownKeys.any { tag.key.startsWith("$it=") }) {
                    resolved += tag.key
                    continue
                }
                val byTitle = keysByTitle[tag.title.lowercase()]
                if (!byTitle.isNullOrEmpty()) {
                    resolved += byTitle
                    continue
                }
                snapshot.textFilterForTag()?.let { resolved += "$it=${tag.title}" }
            }
            return resolved
        }
        MihonFilterRules.changes(snapshot.nodes, resolve(kotoFilter.tags),
            resolve(kotoFilter.tagsExclude)).forEach(snapshot::apply)
    }

    internal class Snapshot(filters: FilterList) {
        private val native = linkedMapOf<String, Filter<*>>()
        val nodes = filters.mapIndexed { index, filter -> project(filter, listOf(index)) }

        /** "text:<prefix><name>" base keys of TEXT nodes in tree order (prefix mirrors MihonFilterRules.changes). */
        private val textFilterKeys: List<Pair<String, String>> = run {
            val out = mutableListOf<Pair<String, String>>()
            fun walk(node: SourceFilterNode, parent: String?) {
                val prefix = parent?.let { "$it/" } ?: "top:"
                when (node.kind) {
                    SourceFilterKind.TEXT -> out += node.name to "text:$prefix${node.name}"
                    SourceFilterKind.GROUP -> node.children.forEach { child ->
                        walk(child, if (parent == null) node.name else "$parent/${node.name}")
                    }
                    else -> Unit
                }
            }
            nodes.forEach { walk(it, null) }
            out
        }

        /**
         * Base key of the TEXT filter a details tag should be entered into, if any.
         * Only a tag-named TEXT filter qualifies; falling back to any text field would
         * leak unmatched/stale tag keys into unrelated inputs (author, pages, ...).
         */
        fun textFilterForTag(): String? =
            textFilterKeys.firstOrNull { it.first.contains("tag", ignoreCase = true) }?.second

        private fun project(filter: Filter<*>, path: List<Int>): SourceFilterNode {
            val kind = when (filter) {
                is Filter.Header -> SourceFilterKind.HEADER
                is Filter.Separator -> SourceFilterKind.SEPARATOR
                is Filter.CheckBox -> SourceFilterKind.CHECKBOX
                is Filter.TriState -> SourceFilterKind.TRISTATE
                is Filter.Select<*> -> SourceFilterKind.SELECT
                is Filter.Sort -> SourceFilterKind.SORT
                is Filter.Text -> SourceFilterKind.TEXT
                is Filter.Group<*> -> SourceFilterKind.GROUP
                // External JARs can contain direct subclasses absent from this Android ABI's sealed declaration.
                else -> SourceFilterKind.UNSUPPORTED
            }
            val id = MihonFilterRules.nodeId(path, kind, filter.name)
            native[id] = filter
            val state = when (filter) {
                is Filter.CheckBox -> SourceFilterValue.Toggle(filter.state)
                is Filter.TriState -> SourceFilterValue.TriState(SourceTriState.entries[filter.state])
                is Filter.Select<*> -> SourceFilterValue.Choice(filter.state)
                is Filter.Sort -> filter.state?.let { SourceFilterValue.Sort(it.index, it.ascending) }
                is Filter.Text -> SourceFilterValue.Text(filter.state)
                else -> null
            }
            val values = when (filter) {
                is Filter.Select<*> -> filter.values.map { it?.toString().orEmpty() }
                is Filter.Sort -> filter.values.toList()
                else -> emptyList()
            }
            val children = if (filter is Filter.Group<*>) filter.state.mapIndexedNotNull { index, child ->
                (child as? Filter<*>)?.let { project(it, path + index) }
            } else emptyList()
            return SourceFilterNode(id, filter.name, kind, state, values, children)
        }

        @Suppress("UNCHECKED_CAST")
        fun apply(change: SourceFilterChange) {
            val value: Any? = when (val state = change.value) {
                is SourceFilterValue.Toggle -> state.value
                is SourceFilterValue.TriState -> state.value.ordinal
                is SourceFilterValue.Choice -> state.index
                is SourceFilterValue.Sort -> Filter.Sort.Selection(state.index, state.ascending)
                is SourceFilterValue.Text -> state.value
                null -> null
            }
            (native.getValue(change.id) as Filter<Any?>).state = value
        }
    }
}
