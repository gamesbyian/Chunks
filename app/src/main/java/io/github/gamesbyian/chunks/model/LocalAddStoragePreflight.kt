package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.tr

/**
 * Advisory-only projection for one reviewed local .torrent Add.
 *
 * A torrent's declared length is a worst-case *additional* allocation, not
 * observed physical growth: files may already exist or be sparse and a
 * multi-file download may store only selected files. Nothing here controls
 * native torrent writes, pauses, or deletes files.
 */
data class LocalAddStoragePreflight(
    val torrentBytes: Long,
    val existingLogicalBytes: Long?,
    val projectedLogicalMaximum: Long?,
    val folderCapBytes: Long?,
    val availableVolumeBytes: Long?,
    val projectedCapExceeded: Boolean?,
    val additionalBytesExceedFree: Boolean?,
    val volumeLimit: VolumeProjection? = null,
    val folderPercent: Int? = null
) {
    fun customWarnings(additional: Long, payload: String): List<String> = buildList {
        fun checkLimit(name: String, limit: Long?, used: Long?, percent: Int?) {
            if (limit == null || limit <= 0 || percent == null || percent !in 1..99) return
            val threshold = LocalCapInput.thresholdBytes(limit, percent)
            val label = tr("model.local_add_storage_preflight.warning_at_bytes",
                "{name} warning at {percent}% ({threshold} bytes)",
                name, percent, threshold)
            when {
                used == null || used < 0 || additional < 0 -> add(tr("model.local_add_storage_preflight.cannot_estimate_usage",
                    "{label} · cannot estimate usage",
                    label))
                used >= threshold -> add(tr("model.local_add_storage_preflight.already_reached", "{label} · already reached", label))
                additional >= threshold - used -> add(tr("model.local_add_storage_preflight.would_be_reached_if_needs_new_space",
                    "{label} · would be reached if {payload} needs new space",
                    label, payload))
            }
        }
        checkLimit(tr("common.folder", "Folder"), folderCapBytes, existingLogicalBytes, folderPercent)
        volumeLimit?.let { checkLimit(tr("common.volume", "Volume"), it.limit, it.allocated, it.percent) }
    }

    data class VolumeProjection(val limit: Long, val allocated: Long?, val percent: Int? = null) {
        init { require(limit > 0 && (allocated == null || allocated >= 0)) }

        fun wouldExceed(additional: Long): Boolean? {
            if (allocated == null || additional < 0) return null
            return additional > limit - allocated
        }
    }
}

object LocalAddStoragePlanner {
    fun assess(
        torrentBytes: Long,
        folder: LocalFolderInventory?,
        capBytes: Long?,
        availableVolumeBytes: Long?
    ): LocalAddStoragePreflight {
        require(torrentBytes >= 0L)
        val used = folder?.logicalBytes?.takeIf { folder.complete && it >= 0L }
        val projected = used?.let { before ->
            try { Math.addExact(before, torrentBytes) } catch (_: ArithmeticException) { null }
        }
        val cap = capBytes?.takeIf { it > 0 }
        val free = availableVolumeBytes?.takeIf { it >= 0 }
        // Overflow produces an unknown projection, never a false 'within cap'.
        return LocalAddStoragePreflight(
            torrentBytes = torrentBytes,
            existingLogicalBytes = used,
            projectedLogicalMaximum = projected,
            folderCapBytes = cap,
            availableVolumeBytes = free,
            projectedCapExceeded = if (cap != null && projected != null) projected > cap else null,
            additionalBytesExceedFree = free?.let { torrentBytes > it }
        )
    }
}
