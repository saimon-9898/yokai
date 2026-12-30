# Universal Source/Plugin Adaptation Plan

## Context (user request, 2026-12-29)

The APK is customized around specific plugins/extensions. Goal: make the app adapt to ANY media/content website/plugin/extension (video, manga, manhwa, novel) without per-plugin APK modifications.

## Goals / Acceptance Criteria

### G1 — Universal filter/sort (all sources)
- Built-in filter/sort must be 100% functional for whatever source is open.
- Filters/sorts must auto-update from the active source (not hardcoded).
- When a source is browsed, that source's search/filter/sort must be fully available in the APK.
- Every tag/category/filter/sort option the source exposes must be supported.
- When the extension/source changes, filter UI/state resets and reloads from the new source automatically.
- Applies to video, manga, manhwa, novel sources.

### G2 — Video source UX (wowxxx/sextb as reference behavior)
- When a video extension is opened, show the content list on the page (not as an episode list).
- When an actress/tag/category is opened, show the content list on the same page (not on episode list / not on another wrong page).
- Tag/filter/category should update live on the same page.
- Any video plugin/source must adapt like wowxxx/sextb: open pages with supported source contents, filters, models, actress, tags, categories.
- No per-plugin APK changes required for new video plugins.

### G3 — Manhwa metadata (PornhwaDB default)
- For manhwa/pornhwa content, default built-in metadata source is PornhwaDB.
- Media source is whatever source/plugin/extension is selected/opened.
- Load content details from PornhwaDB: episode list, tags, actress, episode tags, all data PornhwaDB provides.
- Reference: saimon-9898/mihon-pornhwadb (works the same).
- Filter/sorting must also be adaptive to whatever the source supports.

### G4 — Manga episode grouping (Hentairead case)
- For manga sources, no forced external metadata.
- Manga loads from selected source.
- Problem: multi-episode series (e.g. "boku no kaa-san de, boku no suki na hito" with 9 episodes on source) shows as separate entries (…1, …2, …3) with no episode list.
- Goal: show the full manga as one page and load episodes in the episode list in order/serial.
- Must work generically for sources that expose collection/series episodes.

### G5 — Delivery
- Analyze sources/plan first; do not assume done until goals are met.
- Update AGENTS.md and implementation plans/GOALS so context persists.
- Compile on GitHub (CI/build).

## Architecture notes (from analysis)

- `source-host/` contains Mihon/Aniyomi runtime (`MihonSourceRuntime`, `MihonNativeFilters`, `AniyomiSourceRuntime`). Dynamic filters are already projected in `MihonNativeFilters` and exposed via `SourceRuntime.getDynamicFilters()` / `describe().isDynamicFilteringSupported`.
- `core-source/` defines `SourceDynamicFilters`, `SourceFilterNode`, `SourceFilterCapabilities`, `MihonFilterRules`.
- App filter UI: `filter/ui/sheet/FilterSheetRoute.kt` (FilterCoordinator-driven) and `main/ui/compose/SearchFilterSheet.kt` (search overlay). Need to confirm these render dynamic filter nodes from source, not only static fields.
- Video support: `cloudstream-shared/`, `app/.../video/`, `AniyomiSourceRuntime`. "wowxxx/sextb" are likely Cloudstream/Aniyomi video extensions.
- Details UI: `details/ui/compose/*`, chapters/episodes pager. Tag/author clicks route through `DetailsAction.SearchTagOnSource` / `SearchAuthorOnSource`.
- PornhwaDB: no in-repo string found; likely external Mihon extension/metadata source. Need integration point (metadata provider / scrobbling-like enrichment / source-specific resolver).

## Status (latest)
- 2026-12-29 addendum (keiyoushi repo crash + HentaiRead episodes):
  - **Browse crash with keiyoushi plugins fixed:** extensions-lib 1.6 conversion calls `SManga.setContentRating(null)` for sources declaring no rating (verified in the HentaiRead jar bytecode); the host setter was non-null and threw `Parameter specified as non-null is null: ... SMangaImpl.setContentRating`. Host `SManga.contentRating` is now nullable (matching lib 1.6), snapshot copies in Mihon/Tsundoku repositories and source-host (`copyFields`, `MihonModelAdapter.manga`) skip a single bad field instead of aborting the whole list. Regression test: `SMangaContentRatingCompatTest`.
  - **HentaiRead episode grouping fixed:** numbered entries return exactly one native chapter, so the previous empty-chapters-only merge never triggered. Merge now triggers on <= 1 native chapter, searches siblings with pagination (OFFSET/PAGE_INDEX aware, bounded), requires exact normalized base + >= 2 distinct numbers + current item present, and resolves each episode through the sibling's own details (single native chapter reused) with a url-derived chapter fallback. Pure rules in `SeriesEpisodeGrouping` with `SeriesEpisodeGroupingTest`. The unnumbered base entry counts as episode 0 when numbered siblings exist, and language markers ([English], (EN), flags, /en/ urls) are auto-detected: chapters are tagged with the language as their branch, preferring the current item's language group when it has >= 2 episodes.
  - Still needs real-device validation: HentaiRead "boku no kaa-san, boku no suki na hito" (9 episodes) end-to-end episode opening, plus wowxxx/sextb same-page flow.
- 2026-12-29 addendum (in-app update from GitHub CI builds):
  - Fork update channel enabled: `github_updates_repo` now points at `saimon-9898/yokai` and `AppUpdateRepository.isUpdateSupported()` is true (upstream releases can never install over this fork's applicationId).
  - CI debug builds already publish dated prereleases (`debug-*`, body carries the full commit SHA); the app parses them, ABI-guards the asset, and offers the latest only when its SHA differs from `BuildConfig.GIT_SHA` (CI passes `-PgitSha=${{ github.sha }}`).
  - A visible update button now sits in the Home top bar (between the search pill and the action group) whenever an update is available, opening the existing update screen (DownloadManager download + installer), instead of the previous ⋮-menu badge dot only.
- 2026-12-30 addendum (in-app update install conflict):
  - Symptom: updater downloaded the new build, installer reported "package conflicts with an existing package".
  - Root cause: the `YOKAI_DEBUG_KEYSTORE_B64` secret was missing, so every CI run signed with a fresh runner-generated debug key (verified: three recent builds, three different certs). Every build therefore conflicted with the previous install.
  - Fix: generated one stable debug keystore (SHA-256 `D3:38:8A:C3:99:87:C0:1B:58:0E:F2:2E:15:61:40:FF:92:FC:89:65:95:85:6F:9A:F1:F4:8B:7C:86:08:18:DB`, kept in the phone's Termux home outside the repo) and set it as the repo secret. All future CI builds (debug + TV) now share one signature, so in-app updates install over cleanly with data intact. One-time transition: builds signed by the old ephemeral keys still conflict once — export an app backup first, then uninstall/reinstall/restore.
- Branch: `codex/universal-source-adaptation`
- Latest green GitHub build: https://github.com/saimon-9898/yokai/actions/runs/52556667642 (success)
- Implemented (generic): G4 details-time split-series merge; G2 tag/actress/category opens source-filtered content list; G3 PornhwaDB metadata auto-merge fallback for hentai manga when installed; G1 Aniyomi filter mapping refreshed from source + exclusive select/sort groups; CI compile blockers fixed.
- Still needs real plugin/device validation: wowxxx/sextb same-page in-place live category flow, full dynamic-filter-node UI bridge for every source type, explicit metadata-source selector UI.


- 2026-12-30 addendum (PornhwaDB chapter-list/reader integration + filters + hentai2read):
  - PornhwaDB scene meta (tags, characters with images, Standard/Uncensored type) is now attached to REAL chapter rows (`ChapterListItem.pornhwa*`) via `PornhwaDbCache` (populated by `PornhwaDbMetadataService`, API-key + SSR). Clicking a tag/character chip filters the SAME chapter list in place (`ChaptersPagesViewModel.pornhwaFilter`, shared `PornhwaChapterSelection` holder); long-press enters multi-select with ✅/Reset bar; skeleton rows only while meta loads. Details panel is header-only now (no duplicate chapter list) and no longer shows the bogus "Characters" entry (parser sanitizes heading links).
  - Reader: current-chapter characters/tags overlay fades with the reader controls; tap/long-press multi-selects, ✅ applies the shared selection and opens the chapters panel filtered.
  - Filters: all filter option flows are now Eagerly preloaded in `FilterCoordinator`; dynamic-node loading is failure-isolated so one bad source call can't blank the sheet forever; auto-saved filters apply on first real emission instead of a stale empty read. Mihon `invalidateFilterOptions` already cleared dynamic cache.
  - hentai2read: root cause is the site redesign (series moved to /doujinshi/<id>-<slug>, reader to /reader/<slug>/<chapterId>/page-1 with embedded JSON images) — the legacy extension targets the dead structure. Added built-in `Hentai2Read` source verified against the live site (search `/search?q=&page=`, embedded-JSON chapters/images). NOTE: UI features above are compiled APK code and require this build; source selectors can later live-update via extension/rule-pack updates without recompiling.

- 2026-12-30 addendum (local downloads SAF/MediaStore denial):
  - Downloads under /storage/emulated/0/Yokai/downloads failed to open with `com.android.externalstorage has no access to content://media/external_primary/file/<id>` (owner-less MediaStore rows from a previous install signature). Completed the file-path fallback: new `ContentResolver.openInputStreamCompat/openSourceCompat` + `Uri.resolvePrimaryFilePathOrNull()` in `UniFileCompat.kt`; importer `copyUriTo`/`DocumentFile.source()`, `LocalNovelRepository`, `HlsResumeSupport`, `DownloadWorker` partial-file copy, and `PageSaveHelper` now use it. Importer verified copy-to-staging only (never deletes/moves sources; guard comment added).
  - **WARNING for agents/hardware ops: NEVER run `adb shell content delete` on MediaStore paths under downloads** — MediaProvider delete unlinks the underlying files (lost ~18GB / 976 chapters on 2026-12-30 during diagnosis; empty trash). Recovery is re-download only. Inventories/checklist live in the device home (outside repo): `yokai-downloads-inventory.md`, `yokai-redownload-map.md`, `yokai-redownload-checklist.md` (~808/976 chapters mapped to original source+URL).
  - Local Gradle compile is blocked under Termux (`SystemInfo is not available` on Android kernel); verify via GitHub CI on branch `dynamic`.
- 2026-12-30 addendum (PornhwaDB panel missing on details — anonymous-source gate):
  - Root cause: details content restored from DB/cache carries a name-reconstructed source; anonymous MIHON sources always report `ContentType.MANGA`, so every `getContentType() == HENTAI_MANGA` gate (details panel, metadata enrichment, chapter auto-fetch) silently disabled PornhwaDB features, even though live repository loads (real NSFW source) enriched fine. Reproduced with Secret Class on hentai20 (`MIHON_7114409483685920616`): stored content reports MANGA while the enabled source reports HENTAI_MANGA.
  - Fix: shared `ContentSource.isPornhwaMetadataEligible()` (HENTAI_MANGA/MANHWA or NSFW-flagged MANGA); panel also honours the already-resolved `resolvedContentType`; `DetailsLoadUseCase` resolves the real source by name via enabled sources and falls back to built-in PornhwaDB when the extension path finds nothing; chapter auto-fetch uses a protected hook overridden in `DetailsViewModel` with `resolveDetailsSource()`. `PornhwaDbCache` accepts a content-title alias so chapter/reader lookups hit canonical PornhwaDB entries. API slug misses now resolve via title search (`GET /api/v1/pornhwa?search=...`) before SSR. Panel fetch failures now log (`PornhwaDbPanel`) instead of vanishing silently.
  - Tests: `PornhwaDbApiTest` (search parse/pick), cache-alias test in `PornhwaDbHtmlParserTest`. Local Gradle still blocked under Termux (`SystemInfo` unavailable) — verify on GitHub CI (branch `dynamic`) + device.

## Work plan

### Phase A — Analysis (do first)
- [ ] Map filter data flow: SourceRuntime.getDynamicFilters/FilterOptions -> repository -> FilterCoordinator/ViewModel -> FilterSheet UI.
- [ ] Map video source browsing flow (Cloudstream/Aniyomi): extension open -> list screen -> category/tag click -> result rendering.
- [ ] Map details chapter/episode rendering for video vs manga.
- [ ] Locate Cloudstream source adapter and how it maps categories/actress/tags to filters/lists.
- [ ] Locate manga chapter grouping/merge logic (Kototoro has chapter dedup/grouping; check for series-episode grouping).
- [ ] Inspect mihon-pornhwadb extension structure (external) for metadata fields.

### Phase B — Universal dynamic filters
- [ ] Ensure app fetches `getDynamicFilters()` when `isDynamicFilteringSupported` is true.
- [ ] Render all `SourceFilterNode` kinds (HEADER/SEPARATOR/CHECKBOX/TRISTATE/SELECT/SORT/TEXT/GROUP) generically.
- [ ] Apply changes via `SourceFilter.dynamicFilters` and re-query source.
- [ ] Reset filter state on source change; cache per-source.
- [ ] Ensure search/browse both use same source-driven filter set.
- [x] (partial) Aniyomi filter mapper: sort selection defaults to ascending when unset (stability fix).
- [x] (partial) Text input filter support already wired via `text:` tag keys + FilterSheet text dialog.

### Phase C — Video content-list UX
- [ ] Identify where actress/tag/category results render as episode list; change to content grid/list page.
- [ ] Ensure category/tag navigation keeps user on same browse page context and reloads list live.
- [ ] Make decision data-driven (content items vs playable episodes) not plugin-name-based.
- [ ] Verify with wowxxx/sextb-like patterns (Cloudstream video sources).
- [x] (partial) Tag click from details opens source content list with real tag filter (`openList(tag)`) instead of plain text query; author opens source list query. Applied in Compose handler + DetailsActivity.

### Phase D — PornhwaDB metadata for manhwa
- [ ] Add metadata provider abstraction (default PornhwaDB for HENTAI_MANGA/MANHWA content type or when source is pornhwa-like).
- [ ] Merge PornhwaDB metadata (tags, authors/actress, episode tags, description, cover, chapters) with selected media source.
- [ ] Keep media source selectable; metadata default PornhwaDB.
- [ ] Make filter/sort adaptive from active source.
- [ ] (todo) Detect installed PornhwaDB extension and auto-select as default metadata provider for HENTAI_MANGA when no manual selection exists.

### Phase E — Manga series episode grouping
- [x] (partial) Generic details-time fallback: when a manga has no chapters and title ends with episode number, search same source for base title and merge sibling numbered entries into ordered chapter list (conservative: requires >=2 matches and current item present). Implemented in `DetailsLoadUseCase`.
- [ ] Prefer source-provided collection/season structure when available.
- [ ] Improve list-level grouping/dedup for browse/search results.
- [ ] Avoid false merges (different works with similar names) — require strong signal.

### Phase F — Verification & build
- [ ] Unit tests for filter mapping/grouping logic.
- [ ] `./gradlew :app:compileDebugKotlin`
- [ ] `./gradlew :app:testDebugUnitTest --no-daemon` (targeted)
- [ ] Push branch and compile on GitHub Actions.

## Risks / constraints
- AGP 9 / JDK 17+ required.
- Keep changes minimal and feature-scoped per AGENTS.md.
- No new deps unless required.
- Do not break existing manga/novel/video sources.
- Cloudstream plugin behavior varies; avoid name-based hacks.
