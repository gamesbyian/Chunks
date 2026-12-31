package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.time.Instant
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only, capability-honest snapshot capture from existing immutable list
 * observations. No RPC, libtorrent command, path mutation or disk I/O happens
 * here. Raw .torrent retrieval is NOT implied by a name and an infohash.
 */
internal object SnapshotInventoryCaptureV1 {
    private const val MAX_INPUTS = 512
    private val v1 = Regex("[0-9a-f]{40}")

    enum class OmissionReason { UNSUPPORTED_IDENTITY, UNSAFE_NAME }

    data class Omitted(val identity: String, val reason: OmissionReason)

    data class Capture(
        val manifest: SnapshotManifestV1.Manifest,
        val sourceCount: Int,
        val omitted: List<Omitted>,
        val omittedDirectoryHints: Int
    ) {
        val inventoriedCount: Int get() = manifest.size
        /** Metadata has not been retrieved; none can be represented as restorable. */
        val verifiedRestorableCount: Int get() = 0

        fun toArchive(): ByteArray = SnapshotManifestV1.encode(manifest, emptyMap())
    }

    /** Export just the selected registration. Keep other rows, paths and session IDs private. */
    fun selectedClient(source: SnapshotManifestV1.Source, hash: String, name: String, at: Instant): Capture {
        require(source.inventoryOnly && hash != "0".repeat(40))
        return capture(source, listOf(Row(hash, name, "")), at, false).also {
            require(it.inventoriedCount == 1 && it.omitted.isEmpty())
        }
    }

    /** Server RPC inventory does not provide raw metainfo on every host. */
    fun remote(
        transfers: List<RemoteTransfer>,
        createdAt: Instant,
        includeHistoricalDirectories: Boolean = false
    ): Capture = captureRTorrent(rTorrentRows(transfers), createdAt, includeHistoricalDirectories)

    fun rTorrentRows(transfers: List<RemoteTransfer>): List<Row> =
        transfers.map { Row(it.hash, it.name, it.directory) }

    fun captureRTorrent(
        rows: List<Row>,
        createdAt: Instant,
        includeHistoricalDirectories: Boolean
    ): Capture = capture(SnapshotManifestV1.Source.RTORRENT, rows, createdAt, includeHistoricalDirectories)

    /**
     * qBittorrent reports a v2-capable job under its truncated v2 digest. Hybrid and pure v2 jobs are left out rather
     * than flattened to a v1-only record. Folder fields are never recorded.
     */
    fun qBittorrent(transfers: List<ClientTorrent>, createdAt: Instant): Capture = capture(
        source = SnapshotManifestV1.Source.QBITTORRENT,
        entries = transfers.map { row -> Row(row.hash, row.name, "", unresolved = row.reportedBep52 != null) },
        createdAt = createdAt,
        includeHistoricalDirectories = false
    )

    /**
     * A client that gives no original definitions lists one hash per job, which can be a shortened v2 digest. Only the
     * hashes in [provenV1], which the client itself shows to be v1, are recorded.
     */
    fun listed(source: SnapshotManifestV1.Source, transfers: List<InventoryEntry>,
               provenV1: Set<String>, createdAt: Instant): Capture {
        require(source.listsInventory)
        return capture(source, transfers.map { Row(it.hash, it.name, "",
            unresolved = it.unresolved || it.hash !in provenV1 || it.hash == "0".repeat(40)) }, createdAt, false)
    }

    /** Restrict before reading any originals. Never silently widen a stale or empty selection. */
    fun selectedQBittorrent(fresh: Capture, selected: Map<String, String>): Capture? {
        if (fresh.manifest.source != SnapshotManifestV1.Source.QBITTORRENT || selected.isEmpty() ||
            fresh.manifest.bep52.isNotEmpty()) return null
        val items = fresh.manifest.items.filter { selected[it.infoHashV1] == it.originalName }
        if (items.size != selected.size || items.map { it.infoHashV1 }.toSet() != selected.keys ||
            fresh.omitted.any { it.identity.lowercase(Locale.ROOT) in selected }) return null
        return fresh.copy(manifest = fresh.manifest.copy(items = items))
    }

    /** Local status metadata alone also does not prove raw metainfo recoverability. */
    fun local(
        transfers: List<LocalTransferStatus>,
        createdAt: Instant,
        includeHistoricalDirectories: Boolean = false
    ): Capture = capture(
        source = SnapshotManifestV1.Source.LOCAL,
        entries = transfers.map { Row(it.infoHash, it.name, it.savePath,
            it.verifiedV2Identity, it.identityUnresolved || !it.metadataKnown) },
        createdAt = createdAt,
        includeHistoricalDirectories = includeHistoricalDirectories
    )

    /** What one snapshot file holds. */
    internal const val MAX_CLIENT_TRANSFERS = MAX_INPUTS
    /** How long a client's own list may be when only some of it goes into a snapshot. */
    internal const val MAX_LISTED = 20_000

    /** [items] in snapshot-sized parts, always split the same way whatever order the client lists them in. */
    internal fun <T> parts(items: List<T>, hash: (T) -> String): List<List<T>> =
        if (items.size <= MAX_CLIENT_TRANSFERS) listOf(items)
        else items.map { hash(it).lowercase(Locale.ROOT) to it }.sortedBy { it.first }
            .chunked(MAX_CLIENT_TRANSFERS) { part -> part.map { it.second } }

    /** Apply the inventory admission rules directly to the selection list. The archive is made after selection. */
    fun qBittorrentChoices(transfers: List<ClientTorrent>): List<Pair<String, String>> {
        val accepted = HashSet<String>()
        val part = HashSet<String>()
        return buildList {
            transfers.forEachIndexed { index, row ->
                // Archive capture rejects duplicate locators even when a name in that part is unsafe.
                if (index % MAX_CLIENT_TRANSFERS == 0) part.clear()
                val hash = observedV1(row.hash, row.reportedBep52 != null, part) ?: return@forEachIndexed
                if (validName(row.name)) {
                    require(accepted.add(hash)) { tr("snapshots.snapshot_inventory_capture_v1.duplicate_infohash_in_source_inventory",
                        "Duplicate infohash in source inventory") }
                    add(hash to row.name)
                }
            }
        }
    }

    private fun observedV1(raw: String, unresolved: Boolean, seen: MutableSet<String>): String? {
        if (unresolved) return null
        val hash = raw.lowercase(Locale.ROOT)
        if (!v1.matches(hash)) return null
        require(seen.add(hash)) { tr("snapshots.snapshot_inventory_capture_v1.duplicate_infohash_in_source_inventory",
            "Duplicate infohash in source inventory") }
        return hash
    }

    /** A display-only name can contain Unicode, with controls and malformed surrogate pairs refused. */
    private fun validName(name: String): Boolean = name != "." && name != ".." && validText(name, 1024)

    data class Row(val hash: String, val name: String, val directory: String, val identity: TorrentIdentity? = null,
                           val unresolved: Boolean = false)

    private fun capture(
        source: SnapshotManifestV1.Source,
        entries: List<Row>,
        createdAt: Instant,
        includeHistoricalDirectories: Boolean
    ): Capture {
        require(entries.size <= MAX_INPUTS) {
            tr("snapshots.snapshot_inventory_capture_v1.too_many_transfers_for_a_single_bounded",
                "Too many transfers for a single bounded snapshot: split the selection")
        }
        val seen = HashSet<String>()
        val items = ArrayList<SnapshotManifestV1.Item>()
        val inventory = ArrayList<SnapshotManifestV1.Bep52Inventory>()
        val omissions = ArrayList<Omitted>()
        var omittedHints = 0
        for (entry in entries) {
            val hash = observedV1(entry.hash, entry.unresolved, seen)
            if (hash == null) {
                omissions += Omitted(entry.hash.take(64), OmissionReason.UNSUPPORTED_IDENTITY)
                continue
            }
            if (!validName(entry.name)) {
                omissions += Omitted(hash, OmissionReason.UNSAFE_NAME)
                continue
            }
            val directory = if (includeHistoricalDirectories) {
                entry.directory.takeIf { validText(it, 4096) }.also { if (it == null) omittedHints++ }
            } else null
            if (entry.identity != null) {
                require(entry.identity.v2 != null && entry.identity.legacyLocator() == hash)
                inventory += SnapshotManifestV1.Bep52Inventory(entry.identity, entry.name, directory)
                continue
            }
            items += SnapshotManifestV1.Item(
                infoHashV1 = hash,
                originalName = entry.name,
                recovery = SnapshotManifestV1.Recovery.INVENTORY,
                sourceDirectoryHint = directory
            )
        }
        val manifest = SnapshotManifestV1.Manifest(
            producer = "chunks-android",
            createdAtUtc = createdAt.toString(),
            source = source,
            items = items, bep52 = inventory
        )
        return Capture(manifest, entries.size, omissions, omittedHints)
    }

    private fun validText(value: String, maxLength: Int): Boolean {
        if (value.length !in 1..maxLength) return false
        var i = 0
        while (i < value.length) {
            val char = value[i]
            when {
                char.code < 32 || char.code == 127 || char.isLowSurrogate() -> return false
                char.isHighSurrogate() -> {
                    i++
                    if (i >= value.length || !value[i].isLowSurrogate()) return false
                }
            }
            i++
        }
        return true
    }
}
