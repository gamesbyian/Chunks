package io.github.gamesbyian.chunks.model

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

    enum class Evidence(val label: String) { TESTED("Tested"), INFERRED("Inferred"), UNKNOWN("Unknown") }

    enum class Stage(val label: String) {
        READ("Current read"),
        STATE("Transfer state"),
        PEERS("Connected peers"),
        TRACKERS("Trackers"),
        AVAILABILITY("Piece availability"),
        RECEIVED("Received payload"),
        BYTES("Completed bytes"),
        STORAGE("Free space")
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

    private enum class EndState(val finding: Finding) {
        COMPLETE(Finding(Stage.STATE, Evidence.TESTED, "This transfer is complete. Nothing is left to download.")),
        ERROR(Finding(Stage.STATE, Evidence.TESTED, "The client reports an error for this transfer.",
            "Read the client's message for this transfer before changing anything.")),
        STOPPED(Finding(Stage.STATE, Evidence.TESTED, "This transfer is stopped, so it is not downloading.",
            "Start it if you want it to download.")),
        CHECKING(Finding(Stage.STATE, Evidence.TESTED, "The client is checking data already on disk. Downloading continues after the check.",
            "Wait for the check to finish.")),
        QUEUED(Finding(Stage.STATE, Evidence.TESTED, "The client reports that this transfer is waiting in its download queue.",
            "Wait for an active download slot or review the client's queue settings."))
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
        FreeSpace.NotReported -> Finding(Stage.STORAGE, Evidence.UNKNOWN, "This client did not report the free space where this transfer saves.")
        FreeSpace.Unreadable -> Finding(Stage.STORAGE, Evidence.UNKNOWN,
            "The free space where this transfer saves could not be read.")
        is FreeSpace.Bytes -> {
            val remaining = remainingBytes(observation)
            when {
                remaining != null && remaining > 0 && freeSpace.available < remaining &&
                    observation.key.environment != EnvironmentSnapshots.LOCAL -> Finding(Stage.STORAGE,
                    // A client that reserves space first can already hold the room for the rest.
                    if (freeSpace.available == 0L) Evidence.TESTED else Evidence.INFERRED,
                    "The client reports ${Units.bytes(freeSpace.available)} free where this transfer saves, but " +
                        "${Units.bytes(remaining)} is still to download. Unless the client already reserved that space, the " +
                        "download stops when the disk is full. Some clients, such as rTorrent, then show no error.",
                    "Free up space on the client's disk, or move this transfer to a folder with more room.")
                remaining != null && observation.completedPayloadBytes == null -> Finding(Stage.STORAGE, Evidence.INFERRED,
                    "${Units.bytes(freeSpace.available)} is free. Reported progress suggests about " +
                        "${Units.bytes(remaining)} left to download.",
                    if (freeSpace.available < remaining) "Check space on the download volume." else null)
                remaining != null && freeSpace.available < remaining -> Finding(Stage.STORAGE, Evidence.TESTED,
                    "Only ${Units.bytes(freeSpace.available)} is free where this transfer saves, but " +
                        "${Units.bytes(remaining)} is still to download. The download stops with an error when space runs out.",
                    "Free up space on this device, or choose a Place with more room.")
                remaining != null -> Finding(Stage.STORAGE, Evidence.TESTED,
                    "${Units.bytes(freeSpace.available)} is free where this transfer saves; " +
                        "${Units.bytes(remaining)} is still to download.")
                else -> Finding(Stage.STORAGE, Evidence.TESTED,
                    "${Units.bytes(freeSpace.available)} is free where this transfer saves.")
            }
        }
    }

    fun diagnose(latest: UnifiedTransferDetail, samples: List<Sample>, freeSpace: FreeSpace? = null,
                 reported: Reported = Reported()): List<Finding> {
        val observation = latest.observation
        if (latest.readState != TransferDetailReadState.CURRENT || observation == null || samples.isEmpty())
            return listOf(Finding(Stage.READ, Evidence.UNKNOWN,
                "No current read of this transfer, so nothing could be checked. ${latest.readState.explanation}",
                "Reconnect to this client, then run the check again."))
        val findings = mutableListOf(Finding(Stage.READ, Evidence.TESTED,
            "Watched ${samples.size} current reads over ${(samples.last().atEpochMillis - samples.first().atEpochMillis) / 1000}s. " +
                run {
                    val space = freeSpace is FreeSpace.Bytes && observation.key.environment != EnvironmentSnapshots.LOCAL
                    when {
                        space && reported.asked -> "The client was also asked for its free space and what its list leaves out."
                        space -> "The only extra request asked the client for its free space."
                        reported.asked -> "The client was also asked for what its list leaves out."
                        else -> "No extra request was sent."
                    }
                }))

        val stopped = endState(observation, reported.checking == true)
        if (stopped != null) {
            findings += stopped.finding
            if (stopped == EndState.ERROR) storage(observation, freeSpace)?.let(findings::add)
            return findings
        }
        findings += when {
            observation.metadataPending == true -> Finding(Stage.STATE, Evidence.TESTED,
                "Waiting for metadata. A magnet link needs a connected peer that has the torrent's metadata.")
            // A torrent always has a size, so none on a started transfer is a magnet still without its metadata.
            observation.started == true && observation.metadataPending == null && observation.sizeBytes == null ->
                Finding(Stage.STATE, Evidence.INFERRED, "Started, but the client reports no size yet. A magnet link " +
                    "stays like this until a connected peer sends the torrent's metadata.")
            observation.started == true -> Finding(Stage.STATE, Evidence.TESTED, "Started and not complete.")
            else -> Finding(Stage.STATE, Evidence.UNKNOWN, "The client does not report whether this transfer is started.")
        }

        // Stage: peers.
        val swarm = observation.swarm
        val connected = swarm?.connectedPeers ?: observation.peers ?: reported.connectedPeers
        findings += when {
            connected == null -> Finding(Stage.PEERS, Evidence.UNKNOWN, "The client does not report connected peers.")
            connected > 0 -> Finding(Stage.PEERS, Evidence.TESTED,
                "Connected to $connected peers" + (swarm?.connectedSeeds?.let { ", $it of them seeds." } ?: "."))
            swarm?.trackerReportedSeeds == 0 -> Finding(Stage.PEERS, Evidence.INFERRED,
                "Connected to no peers, and the tracker reports no seeds. The swarm may have no complete copy online.",
                "Keep the transfer started and check again later, or find another source for the same content.")
            (swarm?.knownPeerAddresses ?: 0) > 0 -> Finding(Stage.PEERS, Evidence.INFERRED,
                "Connected to no peers, although ${swarm?.knownPeerAddresses} peer addresses are known. Those peers may be " +
                    "offline, or incoming and outgoing connections may be blocked on this network.",
                "Check that this client's network allows peer connections.")
            else -> Finding(Stage.PEERS, Evidence.INFERRED,
                "Connected to no peers, and no peer addresses are reported. The tracker may be unreachable or the swarm empty.",
                "Check the transfer's trackers in the client.")
        }

        // Stage: trackers, from the announce outcomes the engine already reports (no announce is sent).
        val trackers = observation.trackers ?: reported.trackers
        val noPeers = connected == 0
        findings += when {
            trackers == null -> Finding(Stage.TRACKERS, Evidence.UNKNOWN,
                "The client does not report tracker announce results here.")
            trackers.total == 0 -> Finding(Stage.TRACKERS, Evidence.TESTED,
                "This transfer has no trackers, so peers can come only from DHT, peer exchange or local discovery.",
                if (noPeers) "If the original .torrent lists trackers, add them back from it." else null)
            trackers.working > 0 -> Finding(Stage.TRACKERS, Evidence.TESTED,
                "${trackers.working} of ${trackers.total} trackers answered their latest announce.")
            trackers.failing == trackers.total -> Finding(Stage.TRACKERS, Evidence.TESTED,
                "All ${trackers.total} trackers failed their latest announce, so no new peers are coming from trackers.",
                "Check this client's network connection and whether the tracker is up. Do not re-add the transfer.")
            else -> Finding(Stage.TRACKERS, Evidence.TESTED,
                "No tracker has answered yet: ${trackers.updating} announcing, ${trackers.failing} failed, " +
                    "${trackers.notContacted} not contacted yet.",
                if (noPeers) "Keep the transfer started; the first announce can take a minute." else null)
        }

        // Stage: availability among connected peers.
        val availability = swarm?.availabilityThousandths
        findings += when {
            availability == null -> Finding(Stage.AVAILABILITY, Evidence.UNKNOWN,
                "The client does not report piece availability for this transfer.")
            availability < 1000 && (connected ?: 0) > 0 -> Finding(Stage.AVAILABILITY, Evidence.INFERRED,
                "Connected peers hold less than one full copy between them, so some pieces may not be available now.",
                "Keep the transfer started; pieces can arrive when a seed connects.")
            availability < 1000 -> Finding(Stage.AVAILABILITY, Evidence.TESTED,
                "The client reports piece availability below one full copy.")
            else -> Finding(Stage.AVAILABILITY, Evidence.TESTED,
                "Connected peers hold at least one full copy between them.")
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
                    Finding(Stage.RECEIVED, Evidence.UNKNOWN, "No continuous payload counter for this registration.")
                received.reset ->
                    Finding(Stage.RECEIVED, Evidence.UNKNOWN, "The payload counter reset during this check.")
                received.growth > 0 ->
                    Finding(Stage.RECEIVED, Evidence.TESTED,
                        "Received ${received.growth} payload bytes in ${span}s. A piece can still be incomplete.")
                else -> Finding(Stage.RECEIVED, Evidence.TESTED, "No new payload bytes in ${span}s.")
            }
        }
        findings += when {
            counts == null -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                "Completed bytes are not reported, so growth could not be measured.")
            samples.any { !samples.first().samePayload(it) || it.estimated != samples.first().estimated } ->
                Finding(Stage.BYTES, Evidence.UNKNOWN,
                    "The transfer or its byte reporting changed during the check. Run a new check to measure growth.")
            counts.reset -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                "The completed byte count went down during the check. Run a new check to measure growth.")
            samples.first().estimated && counts.growth > 0 -> Finding(Stage.BYTES, Evidence.INFERRED,
                "Reported progress suggests about ${Units.bytes(counts.growth)} of growth in ${span}s.")
            samples.first().estimated -> Finding(Stage.BYTES, Evidence.UNKNOWN,
                "Reported progress stayed flat in ${span}s. Rounding can hide small changes in completed bytes.",
                "Try a longer check or review piece states in Details.")
            counts.growth > 0 -> Finding(Stage.BYTES, Evidence.TESTED,
                "Completed bytes grew by ${Units.bytes(counts.growth)} in ${span}s.")
            samples.any { (it.downloadBytesPerSecond ?: 0) > 0 } -> Finding(Stage.BYTES, Evidence.TESTED,
                "The client reported download traffic, but completed bytes did not grow in ${span}s.")
            else -> Finding(Stage.BYTES, Evidence.TESTED, "Completed bytes did not grow in ${span}s.")
        }
        storage(observation, freeSpace)?.let { findings += it }
        return findings
    }
}
