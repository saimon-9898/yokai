package org.skepsun.kototoro.core.source

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.core.source.MihonFilterRules
import org.skepsun.kototoro.core.source.SourceFilterKind
import org.skepsun.kototoro.core.source.SourceFilterNode
import org.skepsun.kototoro.core.source.SourceFilterValue
import org.skepsun.kototoro.core.source.SourceTriState
import org.skepsun.kototoro.mihon.MihonFilterMapper
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import sun.misc.Unsafe

class MihonFilterMapperCompatibilityTest {
    @Test
    fun `unknown binary filter subclasses are skipped without crashing sealed dispatch`() {
        // MockK substitutes a known sealed child, so it cannot exercise the external-binary fallback.
        // Emit a constructor-free JVM 11 subtype; this checks dispatch, not extension construction compatibility.
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use {
            it.writeInt(0xCAFEBABE.toInt()); it.writeShort(0); it.writeShort(55); it.writeShort(5)
            it.writeByte(1); it.writeUTF("fixture/UnknownFilter")
            it.writeByte(7); it.writeShort(1)
            it.writeByte(1); it.writeUTF("eu/kanade/tachiyomi/source/model/Filter")
            it.writeByte(7); it.writeShort(3)
            it.writeShort(0x21); it.writeShort(2); it.writeShort(4)
            repeat(4) { _ -> it.writeShort(0) } // interfaces, fields, methods, attributes
        }
        val bytes = output.toByteArray()
        val loader = object : ClassLoader(Filter::class.java.classLoader) {
            fun subtype() = defineClass(null, bytes, 0, bytes.size)
        }
        val allocator = Unsafe::class.java.getDeclaredField("theUnsafe").let {
            it.isAccessible = true
            it.get(null) as Unsafe
        }
        val custom = allocator.allocateInstance(loader.subtype()) as Filter<*>
        Filter::class.java.getDeclaredField("name").also { it.isAccessible = true }.set(custom, "Custom")
        assertTrue(MihonFilterMapper.mapOptions(FilterList(custom), protocolTestSource).availableTags.isEmpty())
        MihonFilterMapper.updateMihonFilters(FilterList(custom), ContentListFilter(), protocolTestSource)
    }
    private val flag = object : Filter.CheckBox("Flag", true) {}
    private val genre = object : Filter.TriState("Genre") {}
    private val choice = object : Filter.Select<String>("Choice",
        arrayOf("ThemeInfo(name=爱情, key=a)", "key=fragment)", "Second")) {}
    private val order = object : Filter.Sort("Order", arrayOf("Name", "Date"), Filter.Sort.Selection(0, true)) {}
    private val author = object : Filter.Text("Author", "default") {}
    private val extra = object : Filter.Text("AuthorExtra", "extra") {}
    private val nested = object : Filter.CheckBox("NestedFlag") {}
    private val group = object : Filter.Group<Filter<*>>("Group", listOf(
        object : Filter.Group<Filter<*>>("Nested", listOf(nested)) {})) {}
    private val filters = FilterList(Filter.Header("General"), flag, genre, choice, order, author, extra, group)
    private fun tag(key: String) = ContentTag(key, key, protocolTestSource)

    @Test
    fun `Android options retain persisted tag keys cleaned choices and grouping`() {
        val options = MihonFilterMapper.mapOptions(filters, protocolTestSource)
        assertEquals(listOf("General", "Choice", "Order", "Author", "AuthorExtra", "Group"),
            options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.single { it.title == "Choice" }.isExclusive)
        assertTrue(options.tagGroups.single { it.title == "Order" }.isExclusive)
        assertEquals(setOf("top:Flag", "top:Genre", "top:Choice/爱情", "top:Choice/Second", "sort:top:Order/Name",
            "sort:top:Order/Date", "sort-desc:top:Order/Name", "sort-desc:top:Order/Date",
            "text:top:Author", "text:top:AuthorExtra", "Group/Nested/NestedFlag"),
            options.availableTags.map { it.key }.toSet())
        assertTrue(options.availableTags.all { it.source === protocolTestSource })
    }

    @Test
    fun `Android adapter preserves explicit sort direction and manually entered fields`() {
        val chapters = object : Filter.Text("Min chapters") {}
        MihonFilterMapper.updateMihonFilters(FilterList(order, author, chapters), ContentListFilter(tags = setOf(
            tag("sort-desc:top:Order/Date"), tag("text:top:Author=Writer"), tag("text:top:Min chapters=25"),
        )), protocolTestSource)
        assertEquals(Filter.Sort.Selection(1, false), order.state)
        assertEquals("Writer", author.state)
        assertEquals("25", chapters.state)
    }

    @Test
    fun `Android state adapter applies legacy tags to original subclasses and native indices`() {
        MihonFilterMapper.updateMihonFilters(filters, ContentListFilter(tags = setOf(tag("top:Choice/Second"),
            tag("sort:top:Order/Date"), tag("Group/Nested/NestedFlag")), tagsExclude = setOf(tag("top:Genre"))), protocolTestSource)
        assertFalse(flag.state)
        assertEquals(Filter.TriState.STATE_EXCLUDE, genre.state)
        assertEquals(2, choice.state)
        assertEquals(Filter.Sort.Selection(1, true), order.state)
        assertTrue(nested.state)
    }

    @Test
    fun `text prefix collisions no longer overwrite sibling control state`() {
        MihonFilterMapper.updateMihonFilters(filters,
            ContentListFilter(tags = setOf(tag("text:top:AuthorExtra=中文=+&"))), protocolTestSource)
        assertEquals("default", author.state)
        assertEquals("中文=+&", extra.state)
    }

    @Test
    fun `legacy defaults and permissive stale keys retain existing Android behavior`() {
        MihonFilterMapper.updateMihonFilters(filters, ContentListFilter(tags = setOf(tag("stale"))), protocolTestSource)
        assertFalse(flag.state)
        assertEquals(Filter.TriState.STATE_IGNORE, genre.state)
        assertEquals(0, choice.state)
        assertEquals(Filter.Sort.Selection(0, true), order.state)
        assertEquals("default", author.state)
    }

    @Test
    fun `details tag titles resolve to native checkbox keys by title`() {
        val doujinshi = object : Filter.CheckBox("Doujinshi", false) {}
        val multiWork = object : Filter.CheckBox("Multi-Work Series", false) {}
        val types = object : Filter.Group<Filter<*>>("Types", listOf(doujinshi, multiWork)) {}
        // Details tags carry slug keys, not native filter keys (see toKotoContent).
        val detailsTag = ContentTag("Multi-Work Series", "multi-work_series", protocolTestSource)
        MihonFilterMapper.updateMihonFilters(FilterList(types),
            ContentListFilter(tags = setOf(detailsTag)), protocolTestSource)
        assertFalse(doujinshi.state)
        assertTrue(multiWork.state)
    }

    private fun node(index: Int, name: String, kind: SourceFilterKind,
        state: SourceFilterValue? = null, values: List<String> = emptyList(),
        children: List<SourceFilterNode> = emptyList()) =
        SourceFilterNode(MihonFilterRules.nodeId(listOf(index), kind, name), name, kind, state, values, children)

    @Test
    fun `draft diff converts back to identical legacy tag keys for every kind`() {
        val flagId = MihonFilterRules.nodeId(listOf(1), SourceFilterKind.CHECKBOX, "Flag")
        val genreId = MihonFilterRules.nodeId(listOf(2), SourceFilterKind.TRISTATE, "Genre")
        val choiceId = MihonFilterRules.nodeId(listOf(3), SourceFilterKind.SELECT, "Choice")
        val sortId = MihonFilterRules.nodeId(listOf(4), SourceFilterKind.SORT, "Order")
        val tagsId = MihonFilterRules.nodeId(listOf(5), SourceFilterKind.TEXT, "Tags")
        val doujinshiId = MihonFilterRules.nodeId(listOf(6, 0), SourceFilterKind.CHECKBOX, "Doujinshi")
        val mangaId = MihonFilterRules.nodeId(listOf(6, 1), SourceFilterKind.CHECKBOX, "Manga")
        val original = listOf(
            node(0, "General", SourceFilterKind.HEADER),
            node(1, "Flag", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(false)),
            node(2, "Genre", SourceFilterKind.TRISTATE, SourceFilterValue.TriState(SourceTriState.IGNORE)),
            node(3, "Choice", SourceFilterKind.SELECT, SourceFilterValue.Choice(0), listOf("Alpha", "Beta")),
            node(4, "Order", SourceFilterKind.SORT, SourceFilterValue.Sort(0, true), listOf("Name", "Date")),
            node(5, "Tags", SourceFilterKind.TEXT, SourceFilterValue.Text("")),
            node(6, "Types", SourceFilterKind.GROUP, children = listOf(
                SourceFilterNode(doujinshiId, "Doujinshi", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(false)),
                SourceFilterNode(MihonFilterRules.nodeId(listOf(6, 1), SourceFilterKind.CHECKBOX, "Manga"),
                    "Manga", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(true)),
            )),
        )
        val draft = listOf(
            original[0],
            node(1, "Flag", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(true)),
            node(2, "Genre", SourceFilterKind.TRISTATE, SourceFilterValue.TriState(SourceTriState.EXCLUDE)),
            node(3, "Choice", SourceFilterKind.SELECT, SourceFilterValue.Choice(1), listOf("Alpha", "Beta")),
            node(4, "Order", SourceFilterKind.SORT, SourceFilterValue.Sort(1, false), listOf("Name", "Date")),
            node(5, "Tags", SourceFilterKind.TEXT, SourceFilterValue.Text("Some Tag")),
            node(6, "Types", SourceFilterKind.GROUP, children = listOf(
                SourceFilterNode(doujinshiId, "Doujinshi", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(true)),
                SourceFilterNode(MihonFilterRules.nodeId(listOf(6, 1), SourceFilterKind.CHECKBOX, "Manga"),
                    "Manga", SourceFilterKind.CHECKBOX, SourceFilterValue.Toggle(false)),
            )),
        )

        val diff = MihonFilterRules.diffDynamicFilters(original, draft)
        assertEquals(setOf(flagId, genreId, choiceId, sortId, tagsId, doujinshiId, mangaId),
            diff.map { it.id }.toSet())

        val (selected, excluded) = MihonFilterRules.keysForDynamicChanges(original, diff)
        assertEquals(setOf("top:Flag", "top:Choice/Beta", "sort-desc:top:Order/Date",
            "text:top:Tags=Some Tag", "Types/Doujinshi"), selected)
        assertEquals(setOf("top:Genre"), excluded)

        // The legacy path must read those keys back into the same typed states.
        val legacy = MihonFilterRules.changes(original, selected, excluded).associateBy { it.id }
        assertEquals(SourceFilterValue.Toggle(true), legacy.getValue(flagId).value)
        assertEquals(SourceFilterValue.TriState(SourceTriState.EXCLUDE), legacy.getValue(genreId).value)
        assertEquals(SourceFilterValue.Choice(1), legacy.getValue(choiceId).value)
        assertEquals(SourceFilterValue.Sort(1, false), legacy.getValue(sortId).value)
        assertEquals(SourceFilterValue.Text("Some Tag"), legacy.getValue(tagsId).value)
        assertEquals(SourceFilterValue.Toggle(true), legacy.getValue(doujinshiId).value)
    }

    @Test
    fun `diff handles very large select lists and ignores shape changes`() {
        val values = (0 until 1500).map { "Option $it" }
        val original = listOf(node(0, "Big", SourceFilterKind.SELECT, SourceFilterValue.Choice(0), values))
        val draft = listOf(node(0, "Big", SourceFilterKind.SELECT, SourceFilterValue.Choice(1499), values))
        val (selected, _) = MihonFilterRules.keysForDynamicChanges(
            original, MihonFilterRules.diffDynamicFilters(original, draft))
        assertEquals(setOf("top:Big/Option 1499"), selected)

        val reshaped = listOf(node(0, "Big", SourceFilterKind.TEXT, SourceFilterValue.Text("x")))
        assertTrue(MihonFilterRules.diffDynamicFilters(original, reshaped).isEmpty())
        assertTrue(MihonFilterRules.diffDynamicFilters(original, original).isEmpty())
    }

    @Test
    fun `unmatched details tags fall back to the tag text filter by title`() {
        val tags = object : Filter.Text("Tags", "") {}
        val artists = object : Filter.Text("Artists", "") {}
        val detailsTag = ContentTag("Some Tag", "some_tag", protocolTestSource)
        MihonFilterMapper.updateMihonFilters(FilterList(tags, artists),
            ContentListFilter(tags = setOf(detailsTag)), protocolTestSource)
        assertEquals("Some Tag", tags.state)
        assertEquals("", artists.state)
    }
}
