package io.github.gamesbyian.chunks

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalCapResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTrackerRequestOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** F05.11: one consented response to a sustained stall. Each is chosen separately and bounded by [runs]. */
internal enum class StallAction(private val labelMessage: Message, val runs: Int, private val explanationMessage: Message, private val doneMessage: Message) {
    PAUSE(message("local_stall_recovery.pause_once", "Pause once"), 1, message("local_stall_recovery.pauses_it_and_takes_it_out_of",
        "Pauses it and takes it out of the automatic queue. Start it again yourself."),
        message("local_stall_recovery.stall_pause_verified", "Stall pause verified")),
    REQUEUE(message("local_stall_recovery.let_others_go_first", "Let others go first"), 3, message("local_stall_recovery.moves_it_to_the_back_of_this",
        "Moves it to the back of this device's queue when another download is waiting for a slot. Works only for transfers in the " +
        "automatic queue."), message("local_stall_recovery.moved_to_the_back_of_the_queue",
            "Moved to the back of the queue")),
    REANNOUNCE(message("common.ask_trackers_for_peers", "Ask trackers for peers"), 3, message("local_stall_recovery.asks_its_trackers_for_peers_again_within",
        "Asks its trackers for peers again, within each tracker's own limits. Also used when no peers are connected."), message("common.trackers_asked_for_peers", "Trackers asked for peers")),
    THROTTLE(message("local_stall_recovery.limit_its_speed", "Limit its speed"), 1, message("local_stall_recovery.limits_it_to_64_kib_s_so",
        "Limits it to 64 KiB/s so other transfers have priority if it recovers. Change it under Download limit for this transfer."), message("local_stall_recovery.limited_to_64_kib_s", "Limited to 64 KiB/s"));
    val label: String get() = labelMessage.text
    val explanation: String get() = explanationMessage.text
    val done: String get() = doneMessage.text
}

/**
 * Consent lasts for one native registration and a bounded number of runs of one [StallAction]. It is kept for
 * this session only, so process loss cannot replay it. An unconfirmed or refused action ends the watch.
 */
internal class LocalStallRecovery {
    data class Sample(val downloaded: Long, val done: Long, val wanted: Long, val managed: Boolean)
    data class Watch(
        val action: StallAction = StallAction.PAUSE,
        val sample: Sample? = null, val since: Long = 0, val last: Long = 0,
        val pending: Boolean = false, val outcome: LocalCommandOutcome? = null,
        val runs: Int = 0, val actedAt: Long? = null
    ) {
        val finished get() = outcome != null && (outcome != LocalCommandOutcome.VERIFIED || runs >= action.runs)

        /** 10, 20, 40 minutes after each run. */
        val readyAt: Long get() = actedAt?.let { it + (COOLDOWN shl (runs - 1).coerceIn(0, 4)) } ?: Long.MIN_VALUE

        fun canArm(now: Long) = finished && !pending && now >= readyAt
    }

    private val records = MutableStateFlow<Map<LocalFolderOwner, Watch>>(emptyMap())
    val watches = records.asStateFlow()

    fun arm(owner: LocalFolderOwner, now: Long, action: StallAction = StallAction.PAUSE) = records.update { all ->
        if (all[owner]?.canArm(now) == false) all else all + (owner to Watch(action))
    }

    fun cancel(owner: LocalFolderOwner) = records.update { all ->
        if (all[owner]?.let { !it.pending && !it.finished } == true) all - owner else all
    }

    private fun sample(row: LocalTransferStatus, owner: LocalFolderOwner, action: StallAction): Sample? {
        if (row.state != LocalTransferState.DOWNLOADING || row.stopped || row.waitingForSlot ||
            row.uploadOnly || row.uploadOnlyChosen || row.stopsAfterCheck || row.selectionHeld ||
            row.error != null || row.peers < 0 || row.peers == 0 && action != StallAction.REANNOUNCE ||
            row.downloadPayloadRateBytesPerSecond != 0 ||
            row.payloadDownloadedBytes < 0 || row.doneBytes !in 0L until row.wantedBytes ||
            row.nativeReviewToken != owner.token || row.savePath != owner.place ||
            localTransferKey(row)?.identity != owner.identity) return null
        return Sample(row.payloadDownloadedBytes, row.doneBytes, row.wantedBytes, row.automaticallyManaged)
    }

    /** Null means current conditions held the action before native dispatch; nothing was spent. */
    private fun act(engine: LocalTorrentEngine, owner: LocalFolderOwner, action: StallAction, row: LocalTransferStatus,
                    stillStalled: (LocalTransferStatus) -> Boolean): LocalCommandOutcome? = when (action) {
        StallAction.PAUSE -> {
            val result = engine.pauseIfMatching(row, readbackTimeoutMs = 2_000) { stillStalled(it) }
            val after = result.status
            if (result.outcome == LocalCommandOutcome.VERIFIED &&
                (after == null || !after.stopped || after.automaticallyManaged || after.savePath != owner.place ||
                    localTransferKey(after)?.identity != owner.identity)) LocalCommandOutcome.UNCERTAIN
            else result.outcome
        }
        StallAction.REQUEUE -> engine.requeueStalled(row) { engine.status(row.infoHash)?.let(stillStalled) == true }
        StallAction.REANNOUNCE -> when (engine.reannounceStalled(row) {
            engine.status(row.infoHash)?.let(stillStalled) == true
        }) {
            LocalTrackerRequestOutcome.REQUESTED -> LocalCommandOutcome.VERIFIED
            LocalTrackerRequestOutcome.BACKOFF, LocalTrackerRequestOutcome.TOO_SOON -> null
            LocalTrackerRequestOutcome.UNCONFIRMED -> LocalCommandOutcome.UNCERTAIN
            LocalTrackerRequestOutcome.NOT_FOUND -> LocalCommandOutcome.NOT_FOUND
            LocalTrackerRequestOutcome.STOPPED, LocalTrackerRequestOutcome.NO_TRACKERS -> LocalCommandOutcome.REFUSED
        }
        StallAction.THROTTLE -> {
            val cap = engine.transferCap(owner)
            if (cap == null || cap.bytes in 1..THROTTLE_BYTES) LocalCommandOutcome.REFUSED
            else when (engine.applyTransferCap(cap, THROTTLE_BYTES) {
                engine.status(row.infoHash)?.let(stillStalled) == true
            }) {
                LocalCapResult.SAVED, LocalCapResult.LIVE -> LocalCommandOutcome.VERIFIED
                LocalCapResult.REFUSED, LocalCapResult.UNCHANGED -> LocalCommandOutcome.REFUSED
                LocalCapResult.UNKNOWN -> LocalCommandOutcome.UNCERTAIN
            }
        }
    }

    /** Single service poll lane. Never hold a consent lock while calling the engine. */
    fun poll(engine: LocalTorrentEngine?, rows: List<LocalTransferStatus>?, now: Long, permitted: () -> Boolean) {
        for ((owner, watch) in records.value) {
            val row = rows?.singleOrNull { it.infoHash == owner.identity.legacyLocator() }
            if (rows != null && (row == null || row.nativeReviewToken != owner.token || row.savePath != owner.place)) {
                records.update { if (it[owner] === watch) it - owner else it }
                continue
            }
            if (watch.pending || watch.finished) continue
            val action = watch.action
            fun unanswered(status: LocalTransferStatus): Boolean =
                status.peers == 0 && action == StallAction.REANNOUNCE || engine?.requestingPayload(owner) == true
            val current = row?.let { sample(it, owner, action) }?.takeIf {
                engine != null && runCatching { permitted() && unanswered(row) }.getOrDefault(false)
            }
            val since = if (current != watch.sample || now - watch.last !in 1L..MAX_GAP) now else watch.since
            val due = current != null && now - since >= WINDOW && now >= watch.readyAt &&
                (action != StallAction.REQUEUE || current.managed && rows.any { it.waitingForSlot && it !== row })
            val next = watch.copy(sample = current, since = since, last = now, pending = due)
            records.update { if (it[owner] === watch) it + (owner to next) else it }
            if (!due || records.value[owner] !== next || row == null || engine == null) continue
            val outcome = try {
                TransferActionLog.by(TransferActionOrigin.STALL) {
                    act(engine, owner, action, row) { fresh ->
                        sample(fresh, owner, action) == current && unanswered(fresh) && permitted()
                    }
                }
            } catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
            val settled = if (outcome == null) next.copy(pending = false, since = now)
                else next.copy(pending = false, outcome = outcome, runs = next.runs + 1, actedAt = now, since = now)
            records.update { if (it[owner] === next) it + (owner to settled) else it }
        }
    }

    companion object {
        const val WINDOW = 5 * 60_000L
        const val COOLDOWN = 10 * 60_000L
        const val MAX_GAP = 10_000L
        const val THROTTLE_BYTES = 64 * 1024
        val session = LocalStallRecovery()
    }
}

internal fun stallStatus(watch: LocalStallRecovery.Watch?): String {
    if (watch == null) return tr("common.off", "Off")
    val action = watch.action
    val used = if (action.runs > 1 && watch.runs > 0) tr("common.used_of_times", " Used {runs} of {runs2} times.", watch.runs, action.runs) else ""
    return when {
        watch.pending -> tr("local_stall_recovery.checking", "Checking: {actionLabel}", action.label.lowercase())
        watch.outcome == LocalCommandOutcome.UNCERTAIN -> tr("local_stall_recovery.was_not_confirmed_check_the_transfer",
            "{actionLabel} was not confirmed. Check the transfer.{used}",
            action.label, used)
        watch.outcome != null && watch.outcome != LocalCommandOutcome.VERIFIED ->
            tr("local_stall_recovery.was_refused_review_the_transfer",
                "{actionLabel} was refused. Review the transfer.{used}",
                action.label, used)
        watch.finished -> action.done + "." + used
        watch.outcome != null && watch.last < watch.readyAt ->
            tr("common.watching_again_in_minutes",
                "{done}. Watching again in {readyAt} minutes.{used}",
                action.done, (watch.readyAt - watch.last + 59_999) / 60_000, used)
        watch.sample == null -> tr("common.watching_waiting_for_a_download_without_progress",
            "Watching. Waiting for a download without progress.{used}",
            used)
        else -> tr("local_stall_recovery.watching_no_progress_for_minutes",
            "Watching. No progress for {watchLast} minutes.{used}",
            (watch.last - watch.since) / 60_000, used)
    }
}

/** Local Details: consent to one bounded response if this exact download stalls. */
@Composable
internal fun StallRecoveryControl(owner: LocalFolderOwner, running: Boolean, access: DetailCopyOwner,
                                  recovery: LocalStallRecovery = LocalStallRecovery.session) {
    val records by recovery.watches.collectAsState()
    val watch = records[owner]
    if (!running && watch == null) return
    var chosen by rememberSaveable { mutableStateOf(StallAction.PAUSE) }
    var ready by remember(watch) { mutableStateOf(watch == null) }
    LaunchedEffect(watch) {
        if (watch?.finished == true) {
            delay((watch.readyAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            ready = true
        }
    }
    val active = watch != null && !watch.finished
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(tr("local_stall_recovery.if_this_download_stalls", "If this download stalls"), style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.semantics { heading() })
        Text(tr("local_stall_recovery.optional_for_this_session_a_stall_is",
            "Optional, for this session. A stall is 5 minutes on a working network with no download progress while connected peers " +
            "owe data. Chunks then does only what you choose here."),
            style = MaterialTheme.typography.bodySmall)
        if (!active && running) StallAction.entries.forEach { action ->
            FilterChip(selected = chosen == action, onClick = { chosen = action }, label = { Text(action.label) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("$STALL_TAG.${action.name}"))
        }
        Text((if (active) watch.action else chosen).explanation, style = MaterialTheme.typography.bodySmall)
        Text(stallStatus(watch), Modifier.testTag("$STALL_TAG.state").semantics { liveRegion = LiveRegionMode.Polite })
        val cancel = active && !watch.pending
        OutlinedButton(enabled = cancel || running && ready, modifier = Modifier.heightIn(min = 48.dp).testTag(STALL_TAG),
            onClick = {
                if (access.current() && recovery.watches.value[owner] === watch) {
                    if (cancel) recovery.cancel(owner)
                    else if (!LocalMutationFence.revision.blocksMutations())
                        recovery.arm(owner, SystemClock.elapsedRealtime(), chosen)
                }
            }) { Text(if (active) tr("local_stall_recovery.stop_watching_for_stalls", "Stop watching for stalls") else tr("local_stall_recovery.watch_for_stalls", "Watch for stalls")) }
    }
}

internal const val STALL_TAG = "chunks.details.local.stall"
