package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Upgrade an explicitly selected remote inventory export only when an
 * authenticated read-only source provider returns the exact original v1
 * metainfo. Every unavailable/mismatching definition remains inventory-only.
 * No guessed magnets, file payloads, server mutation or implicit source path.
 *
 * The original inventory revision/account must stay current throughout.
 * The overall raw-definition budget limits on-device memory use, independently
 * of the archive's stricter 64 MiB decompression/ZIP validation.
 */
internal object SnapshotRemoteMetainfoCaptureV1 {
    private const val MAX_EMBEDDED_BYTES = 32 * 1024 * 1024

    data class Result(
        val archive: ByteArray,
        val recovered: Int,
        val unavailable: Int,
        val sizeLimited: Int,
        val inspected: Int,
        val aliasesCaptured: Int,
        val prioritiesCaptured: Int
    )

    suspend fun collect(
        capture: SnapshotInventoryCaptureV1.Capture,
        readOriginal: suspend (String) -> ByteArray?,
        stillCurrent: () -> Boolean = { true },
        settingsCapture: SnapshotSettingsCapture? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): Result {
        require(capture.manifest.source == SnapshotManifestV1.Source.RTORRENT ||
            capture.manifest.source == SnapshotManifestV1.Source.QBITTORRENT) {
            tr("snapshots.snapshot_remote_metainfo_capture_v1.remote_source_capture_requires_a_remote_inventory",
                "Remote source capture requires a remote inventory")
        }
        val items = ArrayList<SnapshotManifestV1.Item>(capture.manifest.items.size)
        val definitions = LinkedHashMap<String, ByteArray>()
        var unavailable = 0
        var tooLarge = 0
        var used = 0L
        val total = capture.manifest.items.size
        for ((index, item) in capture.manifest.items.withIndex()) {
            currentCoroutineContext().ensureActive()
            check(stillCurrent()) { tr("snapshots.snapshot_remote_metainfo_capture_v1.the_remote_inventory_or_account_changed_during",
                "The remote inventory or account changed during export") }
            val candidate = try {
                readOriginal(item.infoHashV1)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            }
            check(stillCurrent()) { tr("snapshots.snapshot_remote_metainfo_capture_v1.the_remote_inventory_or_account_changed_during",
                "The remote inventory or account changed during export") }
            // Parser and archive both cap an original at 10 MiB. Previously
            // the parser rejected larger responses as simply "unavailable",
            // concealing the actionable size limit. Classify size first and
            // keep the other independently recoverable definitions intact.
            // Never truncate or alter a private tracker-bearing .torrent.
            if (candidate != null &&
                candidate.size > SnapshotArchiveV1.MAX_TORRENT_BYTES) {
                tooLarge++
                items += item
            } else {
                val preview = if (candidate == null) null else withContext(Dispatchers.Default) {
                    runCatching { TorrentMetainfoReader.preview(candidate) }.getOrNull()
                }
                val verified = candidate != null && preview != null &&
                    preview.infoHashV1 == item.infoHashV1 &&
                    preview.name == item.originalName
                if (!verified) {
                    unavailable++
                    items += item
                } else if (used + candidate!!.size > MAX_EMBEDDED_BYTES) {
                    // A set of valid originals can exceed the archive's
                    // bounded in-memory definition budget. Keep the other
                    // definitions instead of failing the entire batch.
                    tooLarge++
                    items += item
                } else {
                    definitions[item.infoHashV1] = candidate!!.copyOf()
                    used += candidate.size
                    items += item.copy(recovery = SnapshotManifestV1.Recovery.METAINFO)
                }
            }
            onProgress(index + 1, total)
        }
        check(stillCurrent()) { tr("snapshots.snapshot_remote_metainfo_capture_v1.the_remote_inventory_or_account_changed_during",
            "The remote inventory or account changed during export") }
        val definitionsOnly = capture.manifest.copy(items = items)
        val complete = if (settingsCapture == null) definitionsOnly else withContext(Dispatchers.IO) {
            settingsCapture.collect(definitionsOnly, definitions, stillCurrent)
        }
        // ZIP encoding and SHA-256/metadata verification can be sizable.
        // Never block Compose's main thread while assembling the archive.
        val archive = withContext(Dispatchers.Default) {
            SnapshotManifestV1.encode(complete, definitions)
        }
        check(stillCurrent()) { tr("snapshots.snapshot_remote_metainfo_capture_v1.the_remote_inventory_or_account_changed_during",
            "The remote inventory or account changed during export") }
        return Result(archive, definitions.size, unavailable, tooLarge, total,
            complete.items.count { it.settings?.displayAlias != null },
            complete.items.count { it.settings?.filePriorities != null })
    }
}
