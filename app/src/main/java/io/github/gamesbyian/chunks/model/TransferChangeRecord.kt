package io.github.gamesbyian.chunks.model

/**
 * F08.13 change record: the state changes Chunks itself SAW for one exact transfer, between consecutive CURRENT
 * Details reads while this process ran. It is an observation history only: it is not proof of who or what made a
 * change, a change and its reversal between two reads is never seen, and nothing is persisted or reconstructed.
 * An unreported fact (null) never produces a change; only a reported value that differs from the last reported
 * value does.
 */
data class ObservedTransferState(
    val started: Boolean?,
    val complete: Boolean?,
    val hasError: Boolean,
    val metadataPending: Boolean?,
    val checking: Boolean?
) {
    companion object {
        fun of(observation: UnifiedTransferObservation) = ObservedTransferState(
            started = observation.started,
            complete = if (observation.metadataPending == true) false
                else observation.progressPpm?.let { it == 1_000_000 },
            hasError = observation.hasError,
            metadataPending = observation.metadataPending,
            checking = observation.checkingExistingData)
    }
}

data class ObservedChange(val atEpochMillis: Long, val text: String)

class TransferChangeRecord(private val maxChanges: Int = MAX_CHANGES) {
    private var firstSeenAt: Long? = null
    private var lastAt: Long? = null
    private var last: ObservedTransferState? = null
    private val changes = ArrayDeque<ObservedChange>()
    private var dropped = 0

    /** False for a repeated or older observation time: one read is considered once. */
    @Synchronized fun record(atEpochMillis: Long, state: ObservedTransferState): Boolean {
        val previousAt = lastAt
        if (previousAt != null && atEpochMillis <= previousAt) return false
        val previous = last
        if (previous == null) firstSeenAt = atEpochMillis
        else differences(previous, state).forEach { text ->
            changes.addLast(ObservedChange(atEpochMillis, text))
            while (changes.size > maxChanges) { changes.removeFirst(); dropped++ }
        }
        // Keep the last REPORTED value of each fact, so an unreported read cannot hide or invent a later change.
        last = if (previous == null) state else ObservedTransferState(
            started = state.started ?: previous.started,
            complete = state.complete ?: previous.complete,
            hasError = state.hasError,
            metadataPending = state.metadataPending ?: previous.metadataPending,
            checking = state.checking ?: previous.checking)
        lastAt = atEpochMillis
        return true
    }

    data class Snapshot(val firstSeenAt: Long?, val lastReadAt: Long?, val changes: List<ObservedChange>, val dropped: Int)

    @Synchronized fun snapshot() = Snapshot(firstSeenAt, lastAt, changes.toList(), dropped)

    companion object {
        const val MAX_CHANGES = 50
        internal val changeLabels: Set<String> = run {
            val absent = ObservedTransferState(false, false, false, false, false)
            val present = ObservedTransferState(true, true, true, true, true)
            (differences(absent, present) + differences(present, absent)).toSet()
        }

        private fun changed(before: Boolean?, after: Boolean?) = before != null && after != null && before != after

        fun differences(before: ObservedTransferState, after: ObservedTransferState): List<String> = buildList {
            if (changed(before.started, after.started)) add(if (after.started == true) "Started" else "Stopped")
            if (changed(before.metadataPending, after.metadataPending))
                add(if (after.metadataPending == true) "Waiting for metadata again" else "Metadata received")
            if (changed(before.checking, after.checking))
                add(if (after.checking == true) "Checking data on disk began" else "Checking data on disk ended")
            if (changed(before.complete, after.complete))
                add(if (after.complete == true) "Completed" else "No longer complete")
            if (before.hasError != after.hasError) add(if (after.hasError) "Client reported an error" else "Error cleared")
        }
    }
}

internal data class TransferObservationOwner(val key: UnifiedTransferKey, val ownerScope: String?)

/** Process-only registry by exact transfer identity; the least recently recorded transfer is evicted. */
object TransferChangeRecords {
    const val MAX_TRANSFERS = 32
    private val records = LinkedHashMap<TransferObservationOwner, TransferChangeRecord>(16, 0.75f, true)

    @Synchronized fun of(key: UnifiedTransferKey, ownerScope: String? = null): TransferChangeRecord {
        val record = records.getOrPut(TransferObservationOwner(key, ownerScope)) { TransferChangeRecord() }
        while (records.size > MAX_TRANSFERS) records.remove(records.keys.first())
        return record
    }

    /** Only a CURRENT read with its own observation time is considered. */
    fun record(detail: UnifiedTransferDetail, ownerScope: String? = null): Boolean {
        val observation = detail.observation ?: return false
        val at = detail.observedAtEpochMillis ?: return false
        if (detail.readState != TransferDetailReadState.CURRENT || at < 0) return false
        return of(detail.key, ownerScope).record(at, ObservedTransferState.of(observation))
    }

    @Synchronized internal fun clearForTest() = records.clear()
}
