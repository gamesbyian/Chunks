package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.engine.LocalResumeFileReader
import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.readNativeResume
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.Instant
import org.libtorrent4j.AddTorrentParams

/**
 * Bounded, read-only v1 metainfo recovery from Chunks' already-persisted native
 * resume records. This is NOT a fresh save_resume_data command and never
 * requests a libtorrent session mutation, opens payload paths, discovers peers
 * or changes a source torrent. Must run on an IO worker (JNI, disk).
 *
 * SnapshotInventoryCaptureV1 provides the authoritative fresh transfer list.
 * Recovered bytes are never trusted on the basis of their filename: the exact
 * original v1 SHA-1 infohash AND torrent name must match that fresh observation,
 * with SnapshotManifestV1 independently re-verifying the assembled archive.
 */
internal object LocalResumeMetainfoSourceV1 {
    private const val MAX_RESUME = 16L * 1024 * 1024
    private const val MAX_META = SnapshotArchiveV1.MAX_TORRENT_BYTES
    // Never accumulate 512 * 10 MiB native results before ZIP's global guard.
    private const val MAX_TOTAL_META = 32 * 1024 * 1024
    private val identity = Regex("[a-f0-9]{40}")

    private fun legacyDefinition(file: File, item: SnapshotManifestV1.Item, unavailable: (Unavailable) -> Unit): ByteArray? {
        fun refuse(reason: Unavailable): ByteArray? {
            unavailable(reason)
            return null
        }
        val packed = LocalResumeFileReader.read(file, MAX_RESUME)
            ?: return refuse(Unavailable.MISSING_OR_UNSAFE_RECORD)
        return try {
            readNativeResume(packed) { raw ->
                val params = AddTorrentParams(raw)
                if (params.torrentInfo?.isValid != true) return refuse(Unavailable.MISSING_NATIVE_INFO)
                val torrent = LocalResumeIdentity.exportNativeMetainfo(params)?.takeIf { it.size <= MAX_META }
                    ?: return refuse(Unavailable.OVERSIZED_OR_MISMATCHED_TORRENT)
                val preview = TorrentMetainfoReader.preview(torrent)
                if (preview.infoHashV1 != item.infoHashV1 || preview.name != item.originalName)
                    return refuse(Unavailable.OVERSIZED_OR_MISMATCHED_TORRENT)
                torrent
            } ?: refuse(Unavailable.INVALID_RESUME)
        } catch (_: Exception) {
            refuse(Unavailable.INVALID_RESUME)
        }
    }

    enum class Unavailable {
        MISSING_OR_UNSAFE_RECORD, INVALID_RESUME, MISSING_NATIVE_INFO,
        OVERSIZED_OR_MISMATCHED_TORRENT
    }

    data class Recovery(
        val manifest: SnapshotManifestV1.Manifest,
        val sourceCount: Int,
        val omittedCount: Int,
        val metainfoByHash: Map<String, ByteArray>,
        val unavailableByHash: Map<String, Unavailable>
    ) {
        val verifiedRestorableCount: Int get() = manifest.items.count { it.recovery == SnapshotManifestV1.Recovery.METAINFO }
        val definitionCount: Int get() = metainfoByHash.size
        val inventoryOnlyCount: Int get() = manifest.size - metainfoByHash.size
        fun toArchive(): ByteArray =
            SnapshotManifestV1.encode(manifest, metainfoByHash)
    }

    fun capture(
        root: File,
        transfers: List<LocalTransferStatus>,
        createdAt: Instant,
        includeHistoricalDirectories: Boolean = false,
        checkActive: () -> Unit = {},
        retainedDefinition: (LocalTransferStatus) -> ByteArray? = { null }
    ): Recovery {
        val inventory = SnapshotInventoryCaptureV1.local(
            transfers, createdAt, includeHistoricalDirectories)
        val safeRoot = try {
            Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) { false }
        val metadata = LinkedHashMap<String, ByteArray>()
        var metainfoBytes = 0L
        val failures = LinkedHashMap<String, Unavailable>()
        val upgraded = inventory.manifest.items.map { item ->
            checkActive()
            val hash = item.infoHashV1
            val bytes = if (!safeRoot || !identity.matches(hash)) {
                failures[hash] = Unavailable.MISSING_OR_UNSAFE_RECORD
                null
            } else {
                legacyDefinition(File(root, "$hash.resume"), item) { failures[hash] = it }
            }
            if (bytes == null) item else if (bytes.size.toLong() >
                MAX_TOTAL_META - metainfoBytes) {
                failures[hash] = Unavailable.OVERSIZED_OR_MISMATCHED_TORRENT
                item // Remains honest inventory-only; never exceeds the export budget.
            } else {
                metainfoBytes += bytes.size
                metadata[hash] = bytes
                item.copy(recovery = SnapshotManifestV1.Recovery.METAINFO)
            }
        }
        // Keep the original verified definition, including binary piece layers. Do not
        // rebuild from a truncated resume key, transport magnet or incomplete export.
        val byOwner = if (inventory.manifest.bep52.isEmpty()) emptyMap()
            else transfers.filter { it.verifiedV2Identity != null }.groupBy { it.verifiedV2Identity }
        val bep52 = inventory.manifest.bep52.map { row ->
            checkActive()
            val status = byOwner[row.identity]?.singleOrNull() ?: return@map row
            if (!safeRoot || status.identityUnresolved || status.nativeReviewToken.isBlank() ||
                !status.metadataKnown || status.infoHash != row.identity.legacyLocator()) return@map row
            val bytes = retainedDefinition(status)?.takeIf {
                it.size in 1..MAX_META && it.size <= MAX_TOTAL_META - metainfoBytes
            }?.copyOf() ?: return@map row
            val preview = try { TorrentMetainfoReader.reviewLocalFile(bytes) }
            catch (_: IllegalArgumentException) { return@map row }
            catch (_: IllegalStateException) { return@map row }
            if (preview.identity != row.identity || preview.name != row.originalName) return@map row
            metainfoBytes += bytes.size
            metadata[requireNotNull(row.identity.v2)] = bytes
            row.copy(hasDefinition = true)
        }
        checkActive()
        val upgradedManifest = inventory.manifest.copy(items = upgraded, bep52 = bep52)
        // The archive's higher-level schema enforces identical metainfo set,
        // name and exact hash before any result is exposed as verified.
        SnapshotManifestV1.verifyExport(upgradedManifest, metadata)
        return Recovery(upgradedManifest, inventory.sourceCount, inventory.omitted.size,
            metadata, failures)
    }
}
