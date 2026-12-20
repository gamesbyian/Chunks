package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Consent lasts for one native registration and one pause. Process loss cannot replay it. */
internal class LocalStallRecovery {
    data class Sample(val downloaded: Long, val done: Long, val wanted: Long, val managed: Boolean)
    data class Watch(
        val sample: Sample? = null, val since: Long = 0, val last: Long = 0,
        val pending: Boolean = false, val outcome: LocalCommandOutcome? = null
    ) {
        fun canArm(now: Long) = outcome != null && !pending && now - last >= COOLDOWN
    }

    private val records = MutableStateFlow<Map<LocalFolderOwner, Watch>>(emptyMap())
    val watches = records.asStateFlow()

    fun arm(owner: LocalFolderOwner, now: Long) = records.update { all ->
        if (all[owner]?.canArm(now) == false) all else all + (owner to Watch())
    }

    fun cancel(owner: LocalFolderOwner) = records.update { all ->
        if (all[owner]?.let { !it.pending && it.outcome == null } == true) all - owner else all
    }

    private fun sample(row: LocalTransferStatus, owner: LocalFolderOwner): Sample? {
        if (row.state != LocalTransferState.DOWNLOADING || row.stopped || row.waitingForSlot ||
            row.uploadOnly || row.uploadOnlyChosen || row.stopsAfterCheck || row.selectionHeld ||
            row.error != null || row.peers <= 0 || row.downloadPayloadRateBytesPerSecond != 0 ||
            row.payloadDownloadedBytes < 0 || row.doneBytes !in 0L until row.wantedBytes ||
            row.nativeReviewToken != owner.token || row.savePath != owner.place ||
            localTransferKey(row)?.identity != owner.identity) return null
        return Sample(row.payloadDownloadedBytes, row.doneBytes, row.wantedBytes, row.automaticallyManaged)
    }

    /** Single service poll lane. Never hold a consent lock while calling the engine. */
    fun poll(engine: LocalTorrentEngine?, rows: List<LocalTransferStatus>?, now: Long, permitted: () -> Boolean) {
        for ((owner, watch) in records.value) {
            val row = rows?.singleOrNull { it.infoHash == owner.identity.legacyLocator() }
            if (rows != null && (row == null || row.nativeReviewToken != owner.token || row.savePath != owner.place)) {
                records.update { if (it[owner] === watch) it - owner else it }
                continue
            }
            if (watch.pending || watch.outcome != null) continue
            val current = row?.let { sample(it, owner) }?.takeIf {
                engine != null && runCatching { permitted() && engine.requestingPayload(owner) }.getOrDefault(false)
            }
            val since = if (current != watch.sample || now - watch.last !in 1L..MAX_GAP) now else watch.since
            val due = current != null && now - since >= WINDOW
            val next = Watch(current, since, now, pending = due)
            records.update { if (it[owner] === watch) it + (owner to next) else it }
            if (!due || records.value[owner] !== next || row == null || engine == null) continue
            val outcome = try {
                val result = engine.pauseIfMatching(row, readbackTimeoutMs = 2_000) { fresh ->
                    sample(fresh, owner) == current && engine.requestingPayload(owner) && permitted()
                }
                val after = result.status
                if (result.outcome == LocalCommandOutcome.VERIFIED &&
                    (after == null || !after.stopped || after.automaticallyManaged || after.savePath != owner.place ||
                        localTransferKey(after)?.identity != owner.identity)) LocalCommandOutcome.UNCERTAIN
                else result.outcome
            } catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
            records.update { if (it[owner] === next) it + (owner to next.copy(pending = false, outcome = outcome)) else it }
        }
    }

    companion object {
        const val WINDOW = 5 * 60_000L
        const val COOLDOWN = 10 * 60_000L
        const val MAX_GAP = 10_000L
        val session = LocalStallRecovery()
    }
}
