package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.gamesbyian.chunks.l10n.tr

/** Best-effort, read-only enrichment of already verified definitions and exact-scope aliases. */
internal class SnapshotSettingsCapture(
    private val readAlias: ((String) -> String?)? = null,
    private val readFiles: (suspend (String) -> List<SnapshotFilePriorities.Observation>?)? = null
) {
    suspend fun collect(
        manifest: SnapshotManifestV1.Manifest,
        metainfo: Map<String, ByteArray>,
        stillCurrent: () -> Boolean = { true }
    ): SnapshotManifestV1.Manifest {
        var bytesLeft = SnapshotManifestV1.remainingManifestBytes(manifest)
        var filesLeft = SnapshotFilePriorities.MAX_TOTAL_FILES
        // Prefer both settings. If they do not fit, preserve exact priorities before an alias.
        fun fit(alias: String?, priorities: List<SnapshotFilePriorities.Level>?): SnapshotManifestV1.Settings? {
            fun spend(settings: SnapshotManifestV1.Settings): SnapshotManifestV1.Settings? {
                val cost = SnapshotManifestV1.encodeSettings(settings).toByteArray(Charsets.UTF_8).size
                if (cost > bytesLeft) return null
                bytesLeft -= cost
                filesLeft -= settings.filePriorities?.size ?: 0
                return settings
            }
            if (alias != null && priorities != null)
                spend(SnapshotManifestV1.Settings(alias, priorities))?.let { return it }
            if (priorities != null)
                spend(SnapshotManifestV1.Settings(filePriorities = priorities))?.let { return it }
            return alias?.let { spend(SnapshotManifestV1.Settings(displayAlias = it)) }
        }

        suspend fun checkSource() {
            currentCoroutineContext().ensureActive()
            check(stillCurrent()) { tr("snapshots.snapshot_settings_capture.snapshot_source_changed_during_settings_capture",
                "Snapshot source changed during settings capture") }
        }

        val items = manifest.items.sortedBy { it.infoHashV1 }.map { item ->
            checkSource()
            val hash = item.infoHashV1
            val alias = if (manifest.source == SnapshotManifestV1.Source.QBITTORRENT && hash !in metainfo) null
                else readOrUnavailable { readAlias?.invoke(hash)?.let(SnapshotManifestV1::validateAlias) }
            val bytes = metainfo[hash]
            val priorities = if (readFiles == null || bytes == null || filesLeft == 0) null else {
                val preview = TorrentMetainfoReader.preview(bytes)
                readOrUnavailable {
                    SnapshotFilePriorities.capture(preview, manifest.source, filesLeft) { readFiles(hash) }
                }
            }
            checkSource()
            fit(alias, priorities)?.let { item.copy(settings = it) } ?: item
        }
        val inventory = manifest.bep52.map { row ->
            currentCoroutineContext().ensureActive()
            if (!row.hasDefinition) return@map row
            checkSource()
            val key = if (row.identity.v1 == null) requireNotNull(row.identity.v2) else row.identity.encode()
            val alias = readOrUnavailable { readAlias?.invoke(key)?.let(SnapshotManifestV1::validateAlias) }
                ?.takeUnless { it == row.originalName }
            val priorities = if (readFiles == null || filesLeft == 0) null else readOrUnavailable {
                val bytes = metainfo[row.identity.v2] ?: return@readOrUnavailable null
                val rows = readFiles(key) ?: return@readOrUnavailable null
                if (rows.size > filesLeft || !SnapshotFilePriorities.bep52Files(bytes, row.identity, rows.map { it.file }))
                    return@readOrUnavailable null
                rows.map { file ->
                    SnapshotFilePriorities.Level.entries.singleOrNull { it.local == file.priority }
                        ?: return@readOrUnavailable null
                }
            }
            checkSource()
            fit(alias, priorities)?.let { row.copy(displayAlias = it.displayAlias, filePriorities = it.filePriorities) } ?: row
        }
        return manifest.copy(items = items, bep52 = inventory)
    }

    private suspend fun <T> readOrUnavailable(read: suspend () -> T?): T? = try {
        read()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }
}
