# Local search matching — Android v1 contract

Owner direction 2026-12-04. Applies to Options, individual and combined Transfers, per-transfer files and explicit Find files across selected transfers. [PRODUCT](PRODUCT.md) and [UX](UX.md) govern outcomes; [WORK-QUEUE](WORK-QUEUE.md) alone determines priority. Planned enhancement, not accepted implementation.

## Existing foundations

OptionsSettingIndex.kt and OptionsCategories.kt provide case-insensitive independent word-prefix matching and curated aliases. InventorySearch.kt and SelectedFileSearch.kt use the shared file-path matcher. InventorySearch.kt owns the query-scoped background result for cached inventories; SelectedFileSearch.kt separately owns explicitly requested reads and checks their authorization. model/TransferCatalog.kt and model/UnifiedTransferCatalog.kt search names, aliases, media titles and hashes; individual catalog also searches directory. Inspect all live callers and tests before changes; source audit is not runtime acceptance.

## Shared matcher and domain policies

Implement one pure Kotlin matching core with domain policies and deterministic match quality. No network, LLM, implicit remote scan or new dependency without demonstrated need. Normalization is search-only; retain original strings, provider positions and identifiers.

- Preserve literal case-insensitive substring/prefix behavior and prioritize exact matches. Normalize Unicode consistently, recognizing whitespace and common release-name separators (periods, underscores, hyphens); retain literal punctuation matching. Independent query words may match in any order; require all words within one candidate's authorized fields.
- Use bounded adjacent-transposition-aware edit distance (e.g. optimal string alignment) for human-language tokens, including incomplete prefixes. Initial maximum edits by token length: 1–3 zero; 4–7 one; 8–12 two; 13+ three for Options only. Files at most one, Transfers at most two; tune using false-positive tests. No approximate numeric-only terms, hashes, episode codes, extensions or other recognized exact identifiers. Preserve literal partial hash search and exact hash navigation.
- Options: title, canonical/native terminology, descriptions and curated aliases, abbreviations and spelling variants. Prefer exact title, title prefix, exact alias, literal partial title, then fuzzy title/alias and description; stable ties. Audit every available setting for coverage and direct navigation/focus. Deduplicate repeated placements by authoritative scoped identity. Do not expose locked or unsupported controls as actionable.
- Files: observed path/name only, normalized release names and independent words; conservative fuzziness for ordinary words. Preserve literal extension and episode filtering. No broad semantic expansion or invented file existence. Maintain original provider index and exact path; never use filtered position for mutation.
- Transfers: existing authorized original/display/media names, existing directory fields and literal hashes. Normalized independent words and moderate fuzzy matching for readable fields, not identity. Preserve client subset, filters, collections, aliases and distinct same-hash jobs. Do not infer cross-client directory coverage or add unapproved sources.
- Rank Options by relevance. Files and Transfers retain explicit user-selected ordering, including existing provider order where applicable. Exact matches receive highest match quality; use relevance only where compatible with existing default ordering or as an explicitly chosen sort.

## Interaction, cost and authority

Keep typed text unchanged; show tolerant results without spelling confirmation. Retain clear, focus, keyboard, back and query persistence. Empty/no-match, locked, stale, loading and incomplete coverage remain distinct. Search never grants mutation permission or changes settings, selections, filters or clients. Results resolve through existing exact scoped navigation and review. Preserve revocation, pre/post read authorization and cancellation; no searching hidden/locked inventory, implicit RPCs or stale results. No Compose-time I/O.

Keep selected-file limits (24 transfers, 4096 files per transfer, 20000 total, existing path/query/timeout ceilings) and paging. Bound edit-distance work, precompute reusable normalized fields where useful, avoid unbounded caches and main-thread bulk scans, cancel superseded work and discard stale results. Measure representative large inventories and rapid typing; document latency and memory without inventing a device SLA.

### Implemented: selecting transfers to search (O202)

**Select all shown** selects the whole filtered list at once when it is within the 24 transfer limit. A running search and its results stay when the list only changes the order of its rows, as a list sorted by speed does all the time; before, that ended the search.

### Implemented: change the priority of found files (O202)

Results of **Find files across selected transfers** can be chosen one by one or with **Choose all matches** (up to 1,000 files), given one priority and reviewed per transfer. Searching and choosing change nothing. After confirmation each transfer is a separate change through the shared `ClientOperations` file workflow and the same receipts as Details: its files are read again and must match the search exactly, one write is sent, and the result is read back. Each file reports changed, already set, not yet confirmed, unknown, not changed or not sent. Nothing is retried, and one transfer's refusal does not affect another. **Stop after this transfer** lets the current change settle. v2 and hybrid jobs keep their own reviews in Details.

## Qualification

1. Inventory callers, scopes, tests and registry coverage. Test exact, prefix, transposed/missing/extra/substituted characters, case, Unicode, multi-word order, punctuation, aliases, short terms, deterministic ties and false positives. Examples: bandwdith, throtle, subtitels, The Office S02E04 against The.Office.S02E04.1080p.mkv. Wrong episode/extension/hash must never match by approximation.
2. Integrate Options; test all available settings, canonical/native labels, deduplication, exact client navigation, back/focus, hidden/unavailable controls and no writes.
3. Integrate both file paths and both transfer catalogs; retain selected sort, scope and identities. Test same-hash different client, sparse/duplicate paths, original indices, locked/revoked/stale sources, bounded/cancelled scans, no additional RPCs or implicit selection/mutation.
4. Run affected JVM and installed API29/API35 journeys, accessibility (TalkBack/keyboard, 48dp, large text), physical Pixel and assembled release qualification as applicable. Record functional and experience evidence separately in owning PR/issue. Preserve real-client evidence; run affected real-client tests if admission/read behavior changes. No acceptance from docs or unit tests alone.

Out of scope: external indexer/Discover search, media-provider lookup, changing names or hashes, broad inventory admission, discretionary visual atlas work.
