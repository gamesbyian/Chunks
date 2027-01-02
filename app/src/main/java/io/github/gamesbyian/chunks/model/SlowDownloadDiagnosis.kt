package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * F08.12 "Diagnose slow download": a user-started, cancellable, staged check of one exact transfer. Apart from the
 * free space and [SlowDownloadDiagnosis.Reported] reads of a remote client, it sends no request. It watches CURRENT Details reads the app already makes, for at least
 * the chosen [Window] and [MIN_READS] reads, then reports each stage as TESTED (read from the client now),
 * INFERRED (a likely cause drawn from tested facts) or UNKNOWN (the client does not report it). It never runs a
 * remote write to "test" anything, never contacts a speed-test or other external server, and never says a
 * cause is proven when it is only likely.
 */
object SlowDownloadDiagnosis {
    const val MIN_READS = 2
    const val TIMEOUT_MILLIS = 120_000L
    private const val MAX_GAP_MILLIS = 30_000L

    enum class Window(val seconds: Int) {
        TEN_SECONDS(10), THIRTY_SECONDS(30), SIXTY_SECONDS(60);

        val millis: Long get() = seconds * 1_000L
    }

    enum class Evidence(private val labelMessage: Message) { TESTED(message("model.slow_download_diagnosis.tested", "Tested")), INFERRED(message("model.slow_download_diagnosis.inferred", "Inferred")), UNKNOWN(message("common.unknown_2", "Unknown"));
        val label: String get() = labelMessage.text }

    enum class Stage(private val labelMessage: Message) {
        READ(message("model.slow_download_diagnosis.current_read", "Current read")),
        STATE(message("model.slow_download_diagnosis.transfer_state", "Transfer state")),
        PEERS(message("common.connected_peers", "Connected peers")),
        TRACKERS(message("common.trackers", "Trackers")),
        AVAILABILITY(message("model.slow_download_diagnosis.piece_availability", "Piece availability")),
        RECEIVED(message("model.slow_download_diagnosis.received_payload", "Received payload")),
        BYTES(message("model.slow_download_diagnosis.completed_bytes", "Completed bytes")),
        STORAGE(message("model.slow_download_diagnosis.free_space", "Free space"));
        val label: String get() = labelMessage.text
    }

    /**
     * Free space where the transfer saves, read by the caller off the main thread from this device's own
     * filesystem, or by the remote client itself. [NotReported] when that client does not report this disk.
     */
    sealed interface FreeSpace {
        data object NotReported : FreeSpace
        data object Unreadable : FreeSpace
        data class Bytes(val available: Long) : FreeSpace {
            init { require(available >= 0) }
        }
    }

    /** What the client was asked for this check, beyond the reads Details already receives. Each is null when unreported. */
    data class Reported(val trackers: TrackerFacts? = null, val connectedPeers: Int? = null, val checking: Boolean? = null,
                        val asked: Boolean = false)

    data class Finding(val stage: Stage, val evidence: Evidence, val text: String, val nextAction: String? = null)

    /** One watched read: when the client observed it, and its completed bytes and reported rate. */
    data class Sample(
        val atEpochMillis: Long, val completedBytes: Long?, val downloadBytesPerSecond: Long?,
        val estimated: Boolean = false, val sizeBytes: Long? = null, val addedAt: Long? = null,
        val registration: String? = null, val received: Long? = null, val place: String? = null
    )

    /** Prefer the client's byte counter; some observation sources report only progress and size. */
    fun completedBytes(observation: UnifiedTransferObservation): Long? {
        if (observation.metadataPending == true) return null
        observation.completedPayloadBytes?.let { done ->
            return done.takeIf { observation.sizeBytes == null || done <= observation.sizeBytes }
        }
        val size = observation.sizeBytes ?: return null
        val ppm = observation.progressPpm ?: return null
        return size / 1_000_000L * ppm + size % 1_000_000L * ppm / 1_000_000L
    }

    /** Only a CURRENT read with its own observation time becomes a sample. */
    fun sample(detail: UnifiedTransferDetail): Sample? {
        val observation = detail.observation ?: return null
        val at = detail.observedAtEpochMillis ?: return null
        if (detail.readState != TransferDetailReadState.CURRENT) return null
        val done = completedBytes(observation)
        return Sample(at, done, observation.downloadBytesPerSecond,
            estimated = done != null && observation.completedPayloadBytes == null,
            sizeBytes = observation.sizeBytes, addedAt = observation.addedAtEpochMillis,
            registration = observation.localRegistration, place = observation.reportedSaveFolder,
            received = observation.localPayloadTraffic?.takeIf {
                !observation.localIdentityUnresolved && it.nativeGeneration.isNotBlank() &&
                    it.nativeGeneration == observation.localRegistration && it.downloaded >= 0
            }?.downloaded)
    }

    /** A long gap cannot supply evidence for the missing part of the window. */
    fun watch(samples: List<Sample>, next: Sample?, maximumGapMillis: Long = MAX_GAP_MILLIS): List<Sample> {
        if (next == null) return samples
        val last = samples.lastOrNull() ?: return listOf(next)
        val elapsed = next.atEpochMillis - last.atEpochMillis
        return when {
            elapsed <= 0 -> samples
            elapsed > maximumGapMillis || !last.samePayload(next) -> listOf(next)
            else -> samples + next
        }
    }

    private fun Sample.samePayload(other: Sample) = sizeBytes == other.sizeBytes && addedAt == other.addedAt &&
        registration == other.registration && place == other.place

    fun watchDetail(samples: List<Sample>, detail: UnifiedTransferDetail): List<Sample> {
        val continuity = detail.readContinuity
        val next = sample(detail)
        if (next != null) return watch(samples, next, continuity?.maximumGapMillis ?: MAX_GAP_MILLIS)
        return if (continuity?.pending == true && detail.readState == TransferDetailReadState.STALE &&
            samples.lastOrNull()?.atEpochMillis == detail.observedAtEpochMillis) samples else emptyList()
    }

    fun enoughWatched(samples: List<Sample>, window: Window = Window.TEN_SECONDS): Boolean =
        samples.size >= MIN_READS && samples.last().atEpochMillis - samples.first().atEpochMillis >= window.millis

    private fun complete(observation: UnifiedTransferObservation) =
        observation.metadataPending != true && observation.progressPpm == 1_000_000

    private enum class EndState(private val make: () -> Finding) {
        COMPLETE({ Finding(Stage.STATE, Evidence.TESTED, tr("model.slow_download_diagnosis.this_transfer_is_complete_nothing_is_left",
            "This transfer is complete. Nothing is left to download.")) }),
        ERROR({ Finding(Stage.STATE, Evidence.TESTED, tr("common.the_client_reports_an_error_for_this",
            "The client reports an error for this transfer."),
            tr("model.slow_download_diagnosis.read_the_clients_message_for_this_transfer",
                "Read the client's message for this transfer before changing anything.")) }),
        STOPPED({ Finding(Stage.STATE, Evidence.TESTED, tr("model.slow_download_diagnosis.this_transfer_is_stopped_so_it_is",
            "This transfer is stopped, so it is not downloading."),
            tr("model.slow_download_diagnosis.start_it_if_you_want_it_to", "Start it if you want it to download.")) }),
        CHECKING({ Finding(Stage.STATE, Evidence.TESTED, tr("model.slow_download_diagnosis.the_client_is_checking_data_already_on",
            "The client is checking data already on disk. Downloading continues after the check."),
            tr("model.slow_download_diagnosis.wait_for_the_check_to_finish", "Wait for the check to finish.")) }),
        QUEUED({ Finding(Stage.STATE, Evidence.TESTED, tr("model.slow_download_diagnosis.the_client_reports_that_this_transfer_is",
            "The client reports that this transfer is waiting in its download queue."),
            tr("model.slow_download_diagnosis.wait_for_an_active_download_slot_or",
                "Wait for an active download slot or review the client's queue settings.")) });

        val finding: Finding get() = make()
    }

    private fun endState(observation: UnifiedTransferObservation, reportedChecking: Boolean = false): EndState? = when {
        complete(observation) -> EndState.COMPLETE
        observation.hasError -> EndState.ERROR
        observation.started == false -> EndState.STOPPED
        observation.checkingExistingData == true || reportedChecking -> EndState.CHECKING
        observation.waitingToDownload -> EndState.QUEUED
        else -> null
    }

    /** A read with a conclusive state can be explained immediately. */
    fun conclusiveNow(observation: UnifiedTransferObservation): Boolean = endState(observation) != null

    /** The same exact, current inventory facts used by the interactive diagnosis. */
    internal fun contextualReason(detail: UnifiedTransferDetail, quiet: List<Sample>): String? {
        if (detail.readState != TransferDetailReadState.CURRENT) return null
        val row = detail.observation ?: return null
        return when {
            row.hasError -> EndState.ERROR.finding.text
            row.checkingExistingData == true || row.waitingToSeed || complete(row) -> null
            row.waitingToDownload -> tr("model.slow_download_diagnosis.waiting_for_download_slot",
                "Waiting for a download slot.")
            row.started != true -> null
            row.metadataPending == true -> tr("model.slow_download_diagnosis.waiting_for_file_list",
                "Waiting for another participant to send the file list.")
            !enoughWatched(quiet) || !quiet.all { it.downloadBytesPerSecond == 0L } -> null
            quiet.last() != sample(detail) -> null
            quiet.first().completedBytes == null || quiet.any { it.completedBytes != quiet.first().completedBytes } -> null
            quiet.any { it.received != quiet.first().received } -> null
            row.trackers?.let { it.total > 0 && it.failing == it.total } == true ->
                tr("model.slow_download_diagnosis.all_trackers_report_errors",
                    "All reported trackers have errors. Check how this transfer finds other participants.")
            (row.swarm?.connectedPeers ?: row.peers) == 0 ->
                tr("model.slow_download_diagnosis.no_current_peer_connections",
                    "No other participants are connected right now.")
            else -> tr("model.slow_download_diagnosis.no_progress_cause_unknown",
                "The download hasn’t progressed in recent checks. The cause is still unknown.")
        }
    }

    internal fun watchContext(samples: List<Sample>, detail: UnifiedTransferDetail): List<Sample> {
        val row = detail.observation ?: return emptyList()
        if (row.started != true || row.hasError || row.checkingExistingData == true || row.waitingToDownload ||
            row.waitingToSeed || row.metadataPending == true || complete(row) || row.downloadBytesPerSecond != 0L)
            return emptyList()
        val watched = watchDetail(samples, detail)
        val first = watched.firstOrNull() ?: return watched
        val last = watched.last()
        if (first.completedBytes != last.completedBytes || first.received != last.received) return listOf(last)
        return if (watched.size > MIN_READS) listOf(first, last) else watched
    }

    private data class CounterProgress(val growth: Long, val reset: Boolean)

    private inline fun List<Sample>.counterProgress(value: (Sample) -> Long?): CounterProgress? {
        if (size < MIN_READS) return null
        val first = value(first()) ?: return null
        var previous = first
        var reset = false
        for (index in 1 until size) {
            val next = value(this[index]) ?: return null
            if (next < previous) reset = true
            previous = next
        }
        return CounterProgress(previous - first, reset)
    }

    /** Bytes still to download; null when the size or progress is not reported. */
    private fun remainingBytes(observation: UnifiedTransferObservation): Long? {
        val size = observation.sizeBytes ?: return null
        val done = completedBytes(observation) ?: return null
        return (size - done).coerceAtLeast(0)
    }

    /** The storage stage, or null when the caller supplied no free-space reading. */
    private fun storage(observation: UnifiedTransferObservation, freeSpace: FreeSpace?): Finding? = when (freeSpace) {
        null -> null
        FreeSpace.NotReported -> Finding(Stage.STORAGE, Evidence.UNKNOWN, tr("model.slow_download_diagnosis.this_client_did_not_report_the_free",
            "This client did not report the free space where this transfer saves."))
        FreeSpace.Unreadable -> Finding(Stage.STORAGE, Evidence.UNKNOWN,
            tr("model.slow_download_diagnosis.the_free_space_where_this_transfer_saves",
                "The free space where this transfer saves could not be read."))
        is FreeSpace.Bytes -> {
            val remaining = remainingBytes(observation)
            when {
                remaining != null && remaining > 0 && freeSpace.available < remaining &&
                    observation.key.environment != EnvironmentSnapshots.LOCAL -> Finding(Stage.STORAGE,
                    // A client that reserves space first can already hold the room for the rest.
                    if (freeSpace.available == 0L) Evidence.TESTED else Evidence.INFERRED,
                    tr("model.slow_download_diagnosis.the_client_reports_free_where_this_transfer",
                        "The client reports {available} free where this transfer saves, but {remaining} is still to download. Unless " +
                        "the client already reserved that space, the download stops when the disk is full. Some clients, such as " +
                        "rTorrent, then show no error.",
                        Units.bytes(freeSpace.available), Units.bytes(remaining)),
                    tr("model.slow_download_diagnosis.free_up_space_on_the_clients_disk",
                        "Free up space on the client's disk, or move this transfer to a folder with more room."))
                remaining != null && observation.completedPayloadBytes == null -> Finding(Stage.STORAGE, Evidence.INFERRED,
                    tr("model.slow_download_diagnosis.is_free_reported_progress_suggests_about_left",
                        "{available} is free. Reported progress suggests about {remaining} left to download.",
                        Units.bytes(freeSpace.available), Units.bytes(remaining)),
                    if (freeSpace.available < remaining) tr("model.slow_download_diagnosis.check_space_on_the_download_volume",
                        "Check space on the download volume.") else null)
                remaining != null && freeSpace.available < remaining -> Finding(Stage.STORAGE, Evidence.TESTED,
                    tr("model.slow_download_diagnosis.only_is_free_where_this_transfer_saves",
                        "Only {available} is free where this transfer saves, but {remaining} is still to download. The download stops " +
                        "with an error when space runs out.",
                        Units.bytes(freeSpace.available), Units.bytes(remaining)),
                    tr("model.slow_download_diagnosis.free_up_space_on_this_device_or",
                        "Free up space on this device, or choose a Place with more room."))
                remaining != null -> Finding(Stage.STORAGE, Evidence.TESTED,
                    tr("model.slow_download_diagnosis.is_free_where_this_transfer_saves_is",
                        "{available} is free where this transfer saves; {remaining} is still to download.",
                        Units.bytes(freeSpace.available), Units.bytes(remaining)))
                else -> Finding(Stage.STORAGE, Evidence.TESTED,
                    tr("model.slow_download_diagnosis.is_free_where_this_transfer_saves",
                        "{available} is free where this transfer saves.",
                        Units.bytes(freeSpace.available)))
            }
        }
    }

    fun diagnose(latest: UnifiedTransferDetail, samples: List<Sample>, freeSpace: FreeSpace? = null,
                 reported: Reported = Reported()): List<Finding> {
        val observation = latest.observation
        if (latest.readState != TransferDetailReadState.CURRENT || observation == null || samples.isEmpty())
            return listOf(Finding(Stage.READ, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.no_current_read_of_this_transfer_so",
                    "No current read of this transfer, so nothing could be checked. {explanation}",
                    latest.readState.explanation),
                tr("model.slow_download_diagnosis.reconnect_to_this_client_then_run_the",
                    "Reconnect to this client, then run the check again.")))
        val findings = mutableListOf(Finding(Stage.READ, Evidence.TESTED,
            tr("model.slow_download_diagnosis.watched_current_reads_over_s",
                "Watched {samplesCount} current reads over {atEpochMillis}s. {run}",
                samples.size, (samples.last().atEpochMillis - samples.first().atEpochMillis) / 1000, run {
                    val space = freeSpace is FreeSpace.Bytes && observation.key.environment != EnvironmentSnapshots.LOCAL
                    when {
                        space && reported.asked -> tr("model.slow_download_diagnosis.the_client_was_also_asked_for_its",
                            "The client was also asked for its free space and what its list leaves out.")
                        space -> tr("model.slow_download_diagnosis.the_only_extra_request_asked_the_client",
                            "The only extra request asked the client for its free space.")
                        reported.asked -> tr("model.slow_download_diagnosis.the_client_was_also_asked_for_what",
                            "The client was also asked for what its list leaves out.")
                        else -> tr("model.slow_download_diagnosis.no_extra_request_was_sent", "No extra request was sent.")
                    }
                })))

        val stopped = endState(observation, reported.checking == true)
        if (stopped != null) {
            findings += stopped.finding
            if (stopped == EndState.ERROR) storage(observation, freeSpace)?.let(findings::add)
            return findings
        }
        findings += when {
            observation.metadataPending == true -> Finding(Stage.STATE, Evidence.TESTED,
                tr("model.slow_download_diagnosis.waiting_for_metadata_a_magnet_link_needs",
                    "Waiting for metadata. A magnet link needs a connected peer that has the torrent's metadata."))
            // A torrent always has a size, so none on a started transfer is a magnet still without its metadata.
            observation.started == true && observation.metadataPending == null && observation.sizeBytes == null ->
                Finding(Stage.STATE, Evidence.INFERRED, tr("model.slow_download_diagnosis.started_but_the_client_reports_no_size",
                    "Started, but the client reports no size yet. A magnet link stays like this until a connected peer sends the " +
                    "torrent's metadata."))
            observation.started == true -> Finding(Stage.STATE, Evidence.TESTED, tr("model.slow_download_diagnosis.started_and_not_complete",
                "Started and not complete."))
            else -> Finding(Stage.STATE, Evidence.UNKNOWN, tr("model.slow_download_diagnosis.the_client_does_not_report_whether_this",
                "The client does not report whether this transfer is started."))
        }

        // Stage: peers.
        val swarm = observation.swarm
        val connected = swarm?.connectedPeers ?: observation.peers ?: reported.connectedPeers
        findings += when {
            connected == null -> Finding(Stage.PEERS, Evidence.UNKNOWN, tr("model.slow_download_diagnosis.the_client_does_not_report_connected_peers",
                "The client does not report connected peers."))
            connected > 0 -> Finding(Stage.PEERS, Evidence.TESTED,
                tr("model.slow_download_diagnosis.connected_to_peers",
                    "Connected to {connected} peers{connectedSeeds}",
                    connected, (swarm?.connectedSeeds?.let { tr("model.slow_download_diagnosis.of_them_seeds",
                    ", {value} of them seeds.",
                    it) } ?: ".")))
            swarm?.trackerReportedSeeds == 0 -> Finding(Stage.PEERS, Evidence.INFERRED,
                tr("model.slow_download_diagnosis.connected_to_no_peers_and_the_tracker",
                    "Connected to no peers, and the tracker reports no seeds. The swarm may have no complete copy online."),
                tr("model.slow_download_diagnosis.keep_the_transfer_started_and_check_again",
                    "Keep the transfer started and check again later, or find another source for the same content."))
            (swarm?.knownPeerAddresses ?: 0) > 0 -> Finding(Stage.PEERS, Evidence.INFERRED,
                tr("model.slow_download_diagnosis.connected_to_no_peers_although_peer_addresses",
                    "Connected to no peers, although {knownPeerAddresses} peer addresses are known. Those peers may be offline, or " +
                    "incoming and outgoing connections may be blocked on this network.",
                    swarm?.knownPeerAddresses),
                tr("model.slow_download_diagnosis.check_that_this_clients_network_allows_peer",
                    "Check that this client's network allows peer connections."))
            else -> Finding(Stage.PEERS, Evidence.INFERRED,
                tr("model.slow_download_diagnosis.connected_to_no_peers_and_no_peer",
                    "Connected to no peers, and no peer addresses are reported. The tracker may be unreachable or the swarm empty."),
                tr("model.slow_download_diagnosis.check_the_transfers_trackers_in_the_client",
                    "Check the transfer's trackers in the client."))
        }

        // Stage: trackers, from the announce outcomes the engine already reports (no announce is sent).
        val trackers = observation.trackers ?: reported.trackers
        val noPeers = connected == 0
        findings += when {
            trackers == null -> Finding(Stage.TRACKERS, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.the_client_does_not_report_tracker_announce",
                    "The client does not report tracker announce results here."))
            trackers.total == 0 -> Finding(Stage.TRACKERS, Evidence.TESTED,
                tr("model.slow_download_diagnosis.this_transfer_has_no_trackers_so_peers",
                    "This transfer has no trackers, so peers can come only from DHT, peer exchange or local discovery."),
                if (noPeers) tr("model.slow_download_diagnosis.if_the_original_torrent_lists_trackers_add",
                    "If the original .torrent lists trackers, add them back from it.") else null)
            trackers.working > 0 -> Finding(Stage.TRACKERS, Evidence.TESTED,
                tr("model.slow_download_diagnosis.of_trackers_answered_their_latest_announce",
                    "{working} of {total} trackers answered their latest announce.",
                    trackers.working, trackers.total))
            trackers.failing == trackers.total -> Finding(Stage.TRACKERS, Evidence.TESTED,
                tr("model.slow_download_diagnosis.all_trackers_failed_their_latest_announce_so",
                    "All {total} trackers failed their latest announce, so no new peers are coming from trackers.",
                    trackers.total),
                tr("model.slow_download_diagnosis.check_this_clients_network_connection_and_whether",
                    "Check this client's network connection and whether the tracker is up. Do not re-add the transfer."))
            else -> Finding(Stage.TRACKERS, Evidence.TESTED,
                tr("model.slow_download_diagnosis.no_tracker_has_answered_yet_announcing_failed",
                    "No tracker has answered yet: {updating} announcing, {failing} failed, {notContacted} not contacted yet.",
                    trackers.updating, trackers.failing, trackers.notContacted),
                if (noPeers) tr("model.slow_download_diagnosis.keep_the_transfer_started_the_first_announce",
                    "Keep the transfer started; the first announce can take a minute.") else null)
        }

        // Stage: availability among connected peers.
        val availability = swarm?.availabilityThousandths
        findings += when {
            availability == null -> Finding(Stage.AVAILABILITY, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.the_client_does_not_report_piece_availability",
                    "The client does not report piece availability for this transfer."))
            availability < 1000 && (connected ?: 0) > 0 -> Finding(Stage.AVAILABILITY, Evidence.INFERRED,
                tr("model.slow_download_diagnosis.connected_peers_hold_less_than_one_full",
                    "Connected peers hold less than one full copy between them, so some pieces may not be available now."),
                tr("model.slow_download_diagnosis.keep_the_transfer_started_pieces_can_arrive",
                    "Keep the transfer started; pieces can arrive when a seed connects."))
            availability < 1000 -> Finding(Stage.AVAILABILITY, Evidence.TESTED,
                tr("model.slow_download_diagnosis.the_client_reports_piece_availability_below_one",
                    "The client reports piece availability below one full copy."))
            else -> Finding(Stage.AVAILABILITY, Evidence.TESTED,
                tr("model.slow_download_diagnosis.connected_peers_hold_at_least_one_full",
                    "Connected peers hold at least one full copy between them."))
        }

        // Stage: completed-byte growth across the watched reads.
        val counts = samples.counterProgress { it.completedBytes }
        val span = (samples.last().atEpochMillis - samples.first().atEpochMillis) / 1000
        if (observation.key.environment == EnvironmentSnapshots.LOCAL) {
            val received = samples.counterProgress { it.received }
            findings += when {
                received == null ||
                    samples.any { it.registration == null || it.registration != observation.localRegistration ||
                        !samples.first().samePayload(it) } ->
                    Finding(Stage.RECEIVED, Evidence.UNKNOWN, tr("model.slow_download_diagnosis.no_continuous_payload_counter_for_this_registration",
                        "No continuous payload counter for this registration."))
                received.reset ->
                    Finding(Stage.RECEIVED, Evidence.UNKNOWN, tr("model.slow_download_diagnosis.the_payload_counter_reset_during_this_check",
                        "The payload counter reset during this check."))
                received.growth > 0 ->
                    Finding(Stage.RECEIVED, Evidence.TESTED,
                        tr("model.slow_download_diagnosis.received_payload_bytes_in_s_a_piece",
                            "Received {growth} payload bytes in {span}s. A piece can still be incomplete.",
                            received.growth, span))
                else -> Finding(Stage.RECEIVED, Evidence.TESTED, tr("model.slow_download_diagnosis.no_new_payload_bytes_in_s",
                    "No new payload bytes in {span}s.",
                    span))
            }
        }
        findings += when {
            counts == null -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.completed_bytes_are_not_reported_so_growth",
                    "Completed bytes are not reported, so growth could not be measured."))
            samples.any { !samples.first().samePayload(it) || it.estimated != samples.first().estimated } ->
                Finding(Stage.BYTES, Evidence.UNKNOWN,
                    tr("model.slow_download_diagnosis.the_transfer_or_its_byte_reporting_changed",
                        "The transfer or its byte reporting changed during the check. Run a new check to measure growth."))
            counts.reset -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.the_completed_byte_count_went_down_during",
                    "The completed byte count went down during the check. Run a new check to measure growth."))
            samples.first().estimated && counts.growth > 0 -> Finding(Stage.BYTES, Evidence.INFERRED,
                tr("model.slow_download_diagnosis.reported_progress_suggests_about_of_growth_in",
                    "Reported progress suggests about {growth} of growth in {span}s.",
                    Units.bytes(counts.growth), span))
            samples.first().estimated -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                tr("model.slow_download_diagnosis.reported_progress_stayed_flat_in_s_rounding",
                    "Reported progress stayed flat in {span}s. Rounding can hide small changes in completed bytes.",
                    span),
                tr("model.slow_download_diagnosis.try_a_longer_check_or_review_piece",
                    "Try a longer check or review piece states in Details."))
            counts.growth > 0 -> Finding(Stage.BYTES, Evidence.TESTED,
                tr("model.slow_download_diagnosis.completed_bytes_grew_by_in_s",
                    "Completed bytes grew by {growth} in {span}s.",
                    Units.bytes(counts.growth), span))
            samples.any { (it.downloadBytesPerSecond ?: 0) > 0 } -> Finding(Stage.BYTES, Evidence.TESTED,
                tr("model.slow_download_diagnosis.the_client_reported_download_traffic_but_completed",
                    "The client reported download traffic, but completed bytes did not grow in {span}s.",
                    span))
            else -> Finding(Stage.BYTES, Evidence.TESTED, tr("model.slow_download_diagnosis.completed_bytes_did_not_grow_in_s",
                "Completed bytes did not grow in {span}s.",
                span))
        }
        storage(observation, freeSpace)?.let { findings += it }
        return findings
    }
}
