# Liquid Glass Filter Studio — investigation & plan

## Investigation (2026-12-30)

- **Stack:** Jetpack Compose (CMP-shared direction), `FilterSheetRoute` (bottom sheet) +
  search-overlay sheet, both driven by `FilterCoordinator` over `ContentListFilter`
  (query + tag keys + states/ratings/locales). Glass primitives already exist
  (`TopBarControlSurface`, glass dropdowns) — reuse, don't reinvent.
- **Source API:** Mihon/Aniyomi `Filter<T>` sealed tree (Header, Separator, CheckBox,
  TriState, Select, Sort, Text, Group). Two host paths:
  - Android ABI (in-app APK extensions): `MihonFilterMapper.Snapshot` projects native
    filters to `SourceFilterNode`s, then `MihonFilterRules.options` flattens them into
    Kototoro tag groups (lossy: TEXT becomes a "📝 name" chip, Sort becomes ↑/↓ tags).
  - JVM source-host: `MihonNativeFilters` keeps native objects and applies typed
    `SourceFilterChange`s **by node id** — faithful, but the Android UI never consumes it.
- **Requests:** `MihonMangaRepository.getList` — any query/filter → `getSearchManga`
  with the native `FilterList` mutated from tag keys; else Latest (if supported) or
  Popular. Query and filters already travel together here.
- **Confirmed bugs fixed:**
  - Details tag clicks in Compose opened a title-*query* search (tag text finds
    nothing when it isn't a title) and details tags (slug keys) never matched native
    filter keys → `481b054` + `774ffc4`: open tag-filtered list, resolve by title,
    TEXT fallback to a tag-named text filter, keep `key=value` text keys.
  - Text taxonomies (HentaiRead Tags/Artists/…) have no preload/suggestions: the
    extension ajax-resolves exact names and throws on misses.

## Sync rules → implementation

1. UI built from the source's `SourceFilterNode` tree at runtime (no hardcoded names).
2. Draft = deep copy of the tree; only `state` fields mutate. Order/names/kinds/ids
   preserved; applied by id back onto a fresh native `FilterList` snapshot.
3. Selections travel by node id + typed value (index/direction), never by label.
4. Query + filters in one `ContentListFilter` request (existing repository path).
5. Popular/Latest unchanged; any query/filter uses search (existing `getList`).
6. Draft edits apply on "Show results", discard on close; Reset re-reads `getFilterList()`.
7. Filter list re-read on open and on Reset (sources may load tags late).
8. Unknown kinds render a fallback row ("Unsupported filter") and never crash.

## Architecture

- `parser-api` stays independent of `core-source` (no new dependency direction).
  The bridge lives in `MihonFilterRules` (core-source, pure):
  `diffDynamicFilters(original, draft)` → typed changes by id;
  `keysForDynamicChanges(nodes, changes)` → existing tag-key format
  (`text:<key>=<value>`, `sort-asc:<key>/<value>`, `<prefix><name>/<cleaned value>`),
  so old and new UI produce identical requests by construction.
- App layer: repositories expose their snapshot node tree
  (`MihonMangaRepository`/`TsundokuNovelRepository` via `MihonFilterMapper.Snapshot`);
  `FilterCoordinator` gains draft-tree state behind a settings flag
  (default off until parity tests pass; old sheet remains).
- Controls: Sort popover (tap selected to reverse), Select chips ≤5 else searchable
  lazy list, CheckBox toggle, TriState include/exclude/off (+/−, `#9AF0FF`/`#FFB3A1`),
  Text field with the source's own label (no splitting/negation unless confirmed),
  Group = searchable lazy section keeping child controls, Header helper text,
  Separator spacing. Page/date-range text filters stay text fields until a
  per-source adapter exists (HentaiRead Pages/Uploaded syntax stays `:text:`).
- Saved views per source **id**: query + per-node (id, kind, name, position, option
  names) states; unmatched entries skipped and reported to the user.
- Browse: search bar + removable active-filter chips + floating glass dock
  (Sort, Filters·count, Saved). Studio: left rail (General, one per Group/Text,
  Hide-in-library, language), rail hides when single entry, Reset/Show results pinned.

## Phases & acceptance

1. **Bridge (this change):** inverse mapping + diff in `MihonFilterRules`, round-trip
   tests (every kind, 1,000+ options, stale saved keys). — CI unit tests.
2. **Dynamic tree in app:** repositories expose snapshot nodes; coordinator draft
   state; parity test old-vs-new requests for identical selections (3 sources:
   HentaiRead-like text/select/sort, a TriState-heavy source, a no-filter source).
3. **Liquid Glass UI** behind flag: dock + sort popover + studio + saved views,
   skeletons exact to final layout, 48dp targets, contrast + a11y labels,
   reduced-transparency fallback to solid surfaces.
4. **Hentai2Read:** live MCP diagnosis (extension not in keiyoushi repo), fix host-side
   if our projection/loading is at fault.
5. **PornhwaDB built-in:** metadata provider (API v1 with user key via
   `X-API-Key`, SSR catalogue fallback), default for manhwa with selected media
   source; chapter scenes carry tags + characters (image/name) and Standard/
   Uncensored type; details chapter list shows them, reader Navigate tab shows
   current-chapter characters/tags with tap-to-filter-in-place, long-press
   multi-select + confirm button, skeleton-exact loading; PornhwaReader registered
   as a built-in reading source so `series/{readerId}/{slug}` + `?tag=` flows work.
