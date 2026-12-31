package io.github.gamesbyian.chunks.snapshots

import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/** Bounded, read-only catalog navigation for a verified offline .chunksnap. */
internal object SnapshotInspectCatalogV1 {
    private const val PAGE_SIZE = 20

    data class Page(
        val items: List<SnapshotManifestV1.Item>,
        val matchingCount: Int,
        val totalCount: Int,
        val firstIndex: Int,
        val lastIndex: Int,
        val pageIndex: Int,
        val hasPrevious: Boolean,
        val hasNext: Boolean,
        val bep52: List<SnapshotManifestV1.Bep52Inventory> = emptyList()
    )

    fun select(
        items: List<SnapshotManifestV1.Item>,
        search: String,
        recovery: SnapshotManifestV1.Recovery?,
        requestedPage: Int,
        bep52: List<SnapshotManifestV1.Bep52Inventory> = emptyList()
    ): Page {
        require(items.size + bep52.size <= 512) { tr("snapshots.snapshot_inspect_catalog_v1.snapshot_catalog_exceeds_bounded_schema",
            "Snapshot catalog exceeds bounded schema") }
        val needle = search.trim().lowercase(Locale.ROOT)
        val filtered = items.filter { item ->
            (recovery == null || item.recovery == recovery) &&
                (needle.isEmpty() ||
                    item.originalName.lowercase(Locale.ROOT).contains(needle) ||
                    item.infoHashV1.contains(needle))
        }
        val extra = bep52.filter { row ->
            (recovery == null || recovery == (if (row.hasDefinition) SnapshotManifestV1.Recovery.METAINFO
                else SnapshotManifestV1.Recovery.INVENTORY)) &&
                (row.originalName.lowercase(Locale.ROOT).contains(needle) ||
                    row.identity.v1?.contains(needle) == true || row.identity.v2?.contains(needle) == true)
        }
        val matches = filtered.size + extra.size
        val lastPage = (matches - 1).coerceAtLeast(0) / PAGE_SIZE
        val index = requestedPage.coerceIn(0, lastPage)
        val start = index * PAGE_SIZE
        val shown = filtered.drop(start).take(PAGE_SIZE)
        val additional = extra.drop((start - filtered.size).coerceAtLeast(0)).take(PAGE_SIZE - shown.size)
        return Page(
            items = shown,
            matchingCount = matches,
            totalCount = items.size + bep52.size,
            firstIndex = if (matches == 0) 0 else start + 1,
            lastIndex = start + shown.size + additional.size,
            pageIndex = index,
            hasPrevious = index > 0,
            hasNext = index < lastPage, bep52 = additional
        )
    }
}
