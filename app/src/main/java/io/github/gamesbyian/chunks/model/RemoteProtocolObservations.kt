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
 * separately before a caller may construct a LIVE EnvironmentTransferSnapshot.
 * Never use an infohash by itself as a global command address.
 */
internal object RemoteProtocolObservations {
    fun bigly(environment: EnvironmentId, snapshot: io.github.gamesbyian.chunks.rpc.BiglyBtRpc.Snapshot) =
        checked(environment, snapshot.jobs.map { row ->
            val identity = requireNotNull(row.catalogIdentity)
            require(row.metadataKnown && identity.v2 == null && identity.v1 == row.reportedHash.lowercase())
            // Selected bytes are not the full payload on a partially wanted torrent.
            val done = row.selectedCompletedBytes.takeIf { row.selectedBytes == row.totalBytes }
            UnifiedTransferObservation(
                key = UnifiedTransferKey.verified(environment, identity),
                displayName = row.name, originalName = row.name,
                sizeBytes = row.totalBytes, progressPpm = progress(row.totalBytes, done),
                started = row.lifecycleState.started,
                waitingToDownload = row.reportedStatus == 3 && row.nativeState == 75,
                checkingExistingData = row.reportedStatus == 2,
                downloadBytesPerSecond = row.downloadBytesPerSecond, uploadBytesPerSecond = row.uploadBytesPerSecond,
                peers = snapshot.swarms[row.nativeId]?.connectedPeers, swarm = snapshot.swarms[row.nativeId],
                addedAtEpochMillis = requireNotNull(row.registeredAt) * 1000L,
                hasError = requireNotNull(row.hasError), metadataPending = false,
                reportedSaveFolder = row.reportedDirectory, completedPayloadBytes = validCompletedBytes(row.totalBytes, done),
                remainingWantedBytes = row.selectedCompletedBytes?.let { got -> row.selectedBytes?.minus(got)?.takeIf { it >= 0 } },
                // The rank is present only when BiglyBT has one queue with every job in it.
                uploadedBytes = snapshot.uploadedBytes[row.nativeId], clientQueuePlace = row.queuePosition
            )
        })

    fun aria2(
        environment: EnvironmentId,
        snapshot: Aria2Rpc.Snapshot
    ): List<UnifiedTransferObservation> = checked(environment, snapshot.torrents.map { row ->
        // GIDs address daemon jobs, never a torrent or an account.
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, row.infoHash),
            displayName = row.name,
            originalName = row.name,
            sizeBytes = row.totalBytes?.takeIf { it > 0 },
            progressPpm = progress(row.totalBytes, row.completedBytes),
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
            completedPayloadBytes = validCompletedBytes(row.totalBytes, row.completedBytes),
            // aria2 narrows both lengths to the selected files (measured on 1.37.0).
            remainingWantedBytes = validCompletedBytes(row.totalBytes, row.completedBytes)
                ?.takeIf { !row.metadataPending }?.let { requireNotNull(row.totalBytes) - it }
        )
    })

    fun transmission(
        environment: EnvironmentId,
        snapshot: TransmissionReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = checked(environment, snapshot.torrents.map { transfer ->
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, transfer.hash),
            displayName = transfer.name,
            originalName = transfer.name,
            sizeBytes = transfer.totalBytes.takeIf { it > 0 },
            progressPpm = progress(transfer.totalBytes, transfer.completedBytes),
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
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis,
                progress(transfer.totalBytes, transfer.completedBytes)),
            metadataPending = false.takeIf { transfer.totalBytes > 0 },
            // The server's directory is presentation evidence, never Place
            // authorization or proof that any path exists on this device.
            reportedSaveFolder = transfer.reportedDirectory.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.nativeStatus == 2 },
            waitingToDownload = transfer.nativeStatus == 3,
            waitingToSeed = transfer.nativeStatus == 5,
            completedPayloadBytes = validCompletedBytes(transfer.totalBytes, transfer.completedBytes),
            // leftUntilDone covers wanted files only, so this difference is exact.
            remainingWantedBytes = (transfer.totalBytes - transfer.completedBytes).takeIf { transfer.totalBytes > 0 }
        )
    })

    fun qbittorrent(
        environment: EnvironmentId,
        snapshot: QBittorrentReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = checked(environment, snapshot.torrents.map { transfer ->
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
            progressPpm = progress(transfer.selectedSizeBytes, transfer.completedBytes),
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
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis,
                progress(transfer.selectedSizeBytes, transfer.completedBytes)),
            hasError = transfer.state in setOf("error", "missingFiles"),
            metadataPending = when {
                transfer.hasMetadata == false || transfer.state in setOf("metaDL", "forcedMetaDL") -> true
                (transfer.totalSizeBytes ?: 0) > 0 -> false
                else -> null
            },
            reportedSaveFolder = transfer.reportedSavePath?.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.state == "checkingDL" || transfer.state == "checkingUP" },
            waitingToDownload = transfer.state == "queuedDL",
            waitingToSeed = transfer.state == "queuedUP",
            completedPayloadBytes = validCompletedBytes(transfer.selectedSizeBytes, transfer.completedBytes),
            // Both counters cover the selected files.
            remainingWantedBytes = transfer.completedBytes?.let { transfer.selectedSizeBytes - it }
                ?.takeIf { transfer.selectedSizeBytes > 0 && it >= 0 }
        )
    })

    fun deluge(
        environment: EnvironmentId,
        snapshot: DelugeReadOnlyRpc.Snapshot
    ): List<UnifiedTransferObservation> = checked(environment, snapshot.torrents.map { transfer ->
        UnifiedTransferObservation(
            key = UnifiedTransferKey.of(environment, transfer.hash),
            displayName = transfer.name,
            originalName = transfer.name,
            sizeBytes = transfer.totalSizeBytes?.takeIf { it > 0 },
            progressPpm = progress(transfer.totalSizeBytes, transfer.completedBytes),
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
            finishedAtEpochMillis = ReportedTransferFacts.finishedAt(transfer.finishedAtEpochMillis,
                progress(transfer.totalSizeBytes, transfer.completedBytes)),
            hasError = transfer.state == "Error",
            metadataPending = false.takeIf { (transfer.totalSizeBytes ?: 0) > 0 },
            reportedSaveFolder = transfer.reportedSavePath?.takeIf { it.isNotBlank() },
            checkingExistingData = true.takeIf { transfer.state == "Checking" },
            waitingToDownload = transfer.state == "Queued" &&
                validCompletedBytes(transfer.totalSizeBytes, transfer.completedBytes)?.let {
                    it < requireNotNull(transfer.totalSizeBytes)
                } == true,
            waitingToSeed = transfer.state == "Queued" && transfer.totalSizeBytes?.let { it > 0 && it == transfer.completedBytes } == true,
            completedPayloadBytes = validCompletedBytes(transfer.totalSizeBytes, transfer.completedBytes),
            remainingWantedBytes = transfer.remainingWantedBytes?.takeIf { (transfer.totalSizeBytes ?: 0) > 0 }
        )
    })

    /** Preserve exact client's identity and reject ambiguous constructed DTOs. */
    private fun checked(
        environment: EnvironmentId,
        rows: List<UnifiedTransferObservation>
    ): List<UnifiedTransferObservation> {
        require(environment != EnvironmentSnapshots.LOCAL) {
            "A remote protocol record cannot belong to the local engine"
        }
        require(rows.map { it.key }.toSet().size == rows.size) {
            "Duplicate same-environment torrent identity is ambiguous"
        }
        return rows
    }

    private fun progress(total: Long?, completed: Long?): Int? {
        val valid = validCompletedBytes(total, completed) ?: return null
        return (valid.toDouble() / requireNotNull(total) * 1_000_000.0)
            .toInt().coerceIn(0, 1_000_000)
    }

    private fun validCompletedBytes(total: Long?, completed: Long?): Long? =
        completed?.takeIf { total != null && total > 0 && it in 0..total }
}
