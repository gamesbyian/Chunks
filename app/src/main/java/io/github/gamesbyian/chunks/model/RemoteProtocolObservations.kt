package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.lifecycleState
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc

/**
 * Protocol DTOs into the ONE existing Chunks transfers-list model.
 *
 * These conversions intentionally provide observations ONLY, without
 * EnvironmentAvailability, trusted timestamps or mutation capabilities.
 * An authenticated, exact-client, complete inventory must be established
 * separately before the reader constructs a LIVE EnvironmentTransferSnapshot,
 * which checks the projected identities together.
 * Never use an infohash by itself as a global command address.
 */
internal object RemoteProtocolObservations {
    fun bigly(environment: EnvironmentId, snapshot: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Snapshot) =
        snapshot.jobs.map { row ->
            val identity = requireNotNull(row.catalogIdentity)
            require(row.metadataKnown && identity.v2 == null && identity.v1 == row.reportedHash.lowercase())
            // Selected bytes are not the full payload on a partially wanted torrent.
            val done = validCompletedBytes(row.totalBytes,
                row.selectedCompletedBytes.takeIf { row.selectedBytes == row.totalBytes })
            val swarm = snapshot.swarms[row.nativeId]
            UnifiedTransferObservation(
                key = UnifiedTransferKey.verified(environment, identity),
                displayName = row.name, originalName = row.name,
                sizeBytes = row.totalBytes, progressPpm = progress(row.totalBytes, done),
                started = row.lifecycleState.started,
                waitingToDownload = row.reportedStatus == 3 && row.nativeState == 75,
                checkingExistingData = row.reportedStatus == 2,
                downloadBytesPerSecond = row.downloadBytesPerSecond, uploadBytesPerSecond = row.uploadBytesPerSecond,
                peers = swarm?.connectedPeers, swarm = swarm,
                addedAtEpochMillis = requireNotNull(row.registeredAt) * 1000L,
                hasError = requireNotNull(row.hasError), metadataPending = false,
                reportedSaveFolder = row.reportedDirectory, completedPayloadBytes = done,
                remainingWantedBytes = row.selectedCompletedBytes?.let { got -> row.selectedBytes?.minus(got)?.takeIf { it >= 0 } },
                // The rank is present only when BiglyBT has one queue with every job in it.
                uploadedBytes = snapshot.uploadedBytes[row.nativeId], clientQueuePlace = row.queuePosition
            )
        }

    fun aria2(
        environment: EnvironmentId,
        snapshot: Aria2Rpc.Snapshot
    ): List<UnifiedTransferObservation> = snapshot.torrents.map { row ->
        val completed = validCompletedBytes(row.totalBytes, row.completedBytes)
        // GIDs address daemon jobs, never a torrent or an account.
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, row.infoHash),
            displayName = row.name,
            originalName = row.name,
            sizeBytes = row.totalBytes?.takeIf { it > 0 },
            progressPpm = progress(row.totalBytes, completed),
            started = when (row.state) {
                Aria2Rpc.State.ACTIVE -> true
                Aria2Rpc.State.WAITING -> null
                else -> false
            },
            downloadBytesPerSecond = row.downloadBytesPerSecond,
            uploadBytesPerSecond = row.uploadBytesPerSecond,
            peers = null,
            uploadedBytes = row.uploadedBytes.takeIf { it >= 0 }, clientQueuePlace = row.waitingPosition,
            hasError = row.state == Aria2Rpc.State.ERROR,
            metadataPending = true.takeIf { row.metadataPending },
            reportedSaveFolder = row.reportedDirectory.takeIf { it.isNotBlank() },
            waitingToDownload = row.state == Aria2Rpc.State.WAITING && row.seeder != true,
            completedPayloadBytes = completed,
            // aria2 narrows both lengths to the selected files (measured on 1.37.0).
            remainingWantedBytes = completed?.takeIf { !row.metadataPending }?.let { requireNotNull(row.totalBytes) - it }
        )
    }

    fun transmission(
        environment: EnvironmentId,
        snapshot: TransmissionReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = snapshot.torrents.map { transfer ->
        val completed = validCompletedBytes(transfer.totalBytes, transfer.completedBytes)
        val progress = progress(transfer.totalBytes, completed)
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, transfer.hash),
            displayName = transfer.name,
            originalName = transfer.name,
            sizeBytes = transfer.totalBytes.takeIf { it > 0 },
            progressPpm = progress,
            started = when (transfer.nativeStatus) {
                0 -> false // TR_STATUS_STOPPED
                4, 6 -> true // active download or seed only
                else -> null
            },
            downloadBytesPerSecond = transfer.downloadBytesPerSecond,
            uploadBytesPerSecond = transfer.uploadBytesPerSecond,
            peers = transfer.swarm?.connectedPeers,
            swarm = transfer.swarm,
            ratioThousandths = transfer.ratioThousandths,
            clientLabels = transfer.labels,
            uploadedBytes = transfer.uploadedBytes, lastActiveAtEpochMillis = transfer.lastActiveAtEpochMillis,
            clientQueuePlace = transfer.queuePlace,
            addedAtEpochMillis = transfer.addedAtEpochMillis,
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis, progress),
            metadataPending = false.takeIf { transfer.totalBytes > 0 },
            // The server's directory is presentation evidence, never Place
            // authorization or proof that any path exists on this device.
            reportedSaveFolder = transfer.reportedDirectory.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.nativeStatus == 2 },
            waitingToDownload = transfer.nativeStatus == 3,
            waitingToSeed = transfer.nativeStatus == 5,
            completedPayloadBytes = completed,
            // leftUntilDone covers wanted files only, so this difference is exact.
            remainingWantedBytes = (transfer.totalBytes - transfer.completedBytes).takeIf { transfer.totalBytes > 0 }
        )
    }

    fun qbittorrent(
        environment: EnvironmentId,
        snapshot: QBittorrentReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = snapshot.torrents.map { transfer ->
        val completed = validCompletedBytes(transfer.selectedSizeBytes, transfer.completedBytes)
        val progress = progress(transfer.selectedSizeBytes, completed)
        UnifiedTransferObservation(
            key = transfer.reported?.let { owner ->
                require(owner.locator == transfer.hash && owner.place == transfer.reportedSavePath)
                UnifiedTransferKey.verified(environment, owner.identity)
            } ?: UnifiedTransferKey.of(environment, transfer.hash),
            qbittorrentRegistration = transfer.reported,
            qbittorrentLookupActive = transfer.reported != null && transfer.state == "metaDL" && transfer.hasMetadata == false &&
                transfer.selectedSizeBytes == 0L && transfer.completedBytes == 0L,
            displayName = transfer.name,
            originalName = transfer.name,
            sizeBytes = transfer.selectedSizeBytes.takeIf { it > 0 },
            // QBT reports selected size and downloaded bytes independently.
            // An overrun must remain unknown rather than become "100%".
            progressPpm = progress,
            started = when (transfer.state) {
                "downloading", "uploading", "stalledDL", "stalledUP",
                "forcedDL", "forcedUP" -> true
                "pausedDL", "pausedUP", "stoppedDL", "stoppedUP" -> false
                else -> null
            },
            downloadBytesPerSecond = transfer.downloadBytesPerSecond,
            uploadBytesPerSecond = transfer.uploadBytesPerSecond,
            peers = transfer.swarm?.connectedPeers,
            swarm = transfer.swarm,
            ratioThousandths = transfer.ratioThousandths,
            clientLabels = transfer.labels,
            uploadedBytes = transfer.uploadedBytes, lastActiveAtEpochMillis = transfer.lastActiveAtEpochMillis,
            clientQueuePlace = transfer.queuePlace,
            addedAtEpochMillis = transfer.addedAtEpochMillis,
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis, progress),
            hasError = transfer.state == "error" || transfer.state == "missingFiles",
            metadataPending = when {
                transfer.hasMetadata == false || transfer.state == "metaDL" || transfer.state == "forcedMetaDL" -> true
                (transfer.totalSizeBytes ?: 0) > 0 -> false
                else -> null
            },
            reportedSaveFolder = transfer.reportedSavePath?.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.state == "checkingDL" || transfer.state == "checkingUP" },
            waitingToDownload = transfer.state == "queuedDL",
            waitingToSeed = transfer.state == "queuedUP",
            completedPayloadBytes = completed,
            // Both counters cover the selected files.
            remainingWantedBytes = transfer.completedBytes?.let { transfer.selectedSizeBytes - it }
                ?.takeIf { transfer.selectedSizeBytes > 0 && it >= 0 }
        )
    }

    fun deluge(
        environment: EnvironmentId,
        snapshot: DelugeReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = snapshot.torrents.map { transfer ->
        val completed = validCompletedBytes(transfer.totalSizeBytes, transfer.completedBytes)
        val progress = progress(transfer.totalSizeBytes, completed)
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, transfer.hash),
            displayName = transfer.name,
            originalName = transfer.name,
            sizeBytes = transfer.totalSizeBytes?.takeIf { it > 0 },
            progressPpm = progress,
            started = when (transfer.state) {
                "Downloading", "Seeding" -> true
                "Paused" -> false
                else -> null
            },
            downloadBytesPerSecond = transfer.downloadBytesPerSecond,
            uploadBytesPerSecond = transfer.uploadBytesPerSecond,
            peers = transfer.swarm?.connectedPeers,
            swarm = transfer.swarm,
            ratioThousandths = transfer.ratioThousandths,
            clientLabels = transfer.labels,
            uploadedBytes = transfer.uploadedBytes, lastActiveAtEpochMillis = transfer.lastActiveAtEpochMillis,
            clientQueuePlace = transfer.queuePlace,
            addedAtEpochMillis = transfer.addedAtEpochMillis,
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis, progress),
            hasError = transfer.state == "Error",
            metadataPending = false.takeIf { (transfer.totalSizeBytes ?: 0) > 0 },
            reportedSaveFolder = transfer.reportedSavePath?.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.state == "Checking" },
            waitingToDownload = transfer.state == "Queued" &&
                completed?.let {
                    it < requireNotNull(transfer.totalSizeBytes)
                } == true,
            waitingToSeed = transfer.state == "Queued" && transfer.totalSizeBytes?.let { it > 0 && it == transfer.completedBytes } == true,
            completedPayloadBytes = completed,
            remainingWantedBytes = transfer.remainingWantedBytes?.takeIf { (transfer.totalSizeBytes ?: 0) > 0 }
        )
    }

    /** Compute progress only from a validated completed-byte observation. */
    private fun progress(total: Long?, completed: Long?): Int? =
        completed?.let { (it.toDouble() / requireNotNull(total) * 1_000_000.0).toInt().coerceIn(0, 1_000_000) }

    private fun validCompletedBytes(total: Long?, completed: Long?): Long? =
        completed?.takeIf { total != null && total > 0 && it in 0..total }
}
