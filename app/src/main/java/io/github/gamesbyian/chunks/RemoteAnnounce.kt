package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.rpc.ClientRefusedException
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O219 on a remote client: asks it to contact one exact running transfer's trackers now. Trackers answer later and
 * in their own time, so an accepted request is never reported as an answer. A lost reply is never retried.
 */
internal object RemoteAnnounce {
    const val WAIT_MS = 60_000L
    private const val MAX_KEPT = 512

    sealed interface Result {
        data object Accepted : Result
        data object Stopped : Result
        data class TooSoon(val seconds: Long) : Result
        data class Refused(val reason: String) : Result
        /** The client may have taken the request. */
        data object Uncertain : Result
    }

    /** When each exact client and transfer was last asked, shared by every screen of this process. */
    private val asked = LinkedHashMap<String, Long>()

    private fun claim(key: String, now: Long): Long? = synchronized(asked) {
        asked[key]?.let { last -> if (now - last in 0 until WAIT_MS) return (WAIT_MS - (now - last) + 999) / 1000 }
        asked.remove(key)
        asked[key] = now
        while (asked.size > MAX_KEPT) asked.remove(asked.keys.first())
        null
    }

    suspend fun ask(client: TorrentClient, environment: String, hash: String, ownerCurrent: () -> Boolean,
                    identity: String = hash, clock: () -> Long = android.os.SystemClock::elapsedRealtime): Result {
        if (!client.supportsAnnounce) return Result.Refused(tr("remote_announce.this_remote_client_takes_no_such_request",
            "This remote client takes no such request from Chunks."))
        val row = try { client.torrent(hash) } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) {
            return Result.Refused(tr("remote_announce.the_transfer_could_not_be_read_first",
                "The transfer could not be read first, so nothing was sent."))
        } ?: return Result.Refused(tr("remote_announce.this_transfer_is_no_longer_on_the",
            "This transfer is no longer on the remote client."))
        // A stopped transfer has nothing to announce; an unclear state is not guessed.
        when (row.runState.started) {
            true -> Unit
            false -> return Result.Stopped
            null -> return Result.Refused(tr("remote_announce.this_transfer_is_not_downloading_or_seeding",
                "This transfer is not downloading or seeding now, so nothing was sent."))
        }
        if (!ownerCurrent()) return Result.Refused(tr("remote_announce.the_connection_changed_so_nothing_was_sent",
            "The connection changed, so nothing was sent."))
        claim("$environment\u0000${hash.lowercase()}", clock())?.let { return Result.TooSoon(it) }
        return TransferActionLog.remote(environment, identity, TransferActionKind.ANNOUNCE, ::recorded) { beforeWrite ->
            try {
                withContext(RemoteWriteOwnerFence(ownerCurrent)) {
                    RemoteWriteOwnerFence.check()
                    beforeWrite()
                    client.reannounce(hash)
                }
                Result.Accepted
            } catch (cancel: CancellationException) { throw cancel }
            catch (refused: ClientRefusedException) { Result.Refused(tr("remote_announce.the_remote_client_refused_the_request",
                "The remote client refused the request.")) }
            catch (_: Exception) { Result.Uncertain }
        }
    }

    private fun recorded(result: Result): TransferActionResult = when (result) {
        Result.Accepted -> TransferActionResult.ACCEPTED
        Result.Uncertain -> TransferActionResult.UNCERTAIN
        else -> TransferActionResult.REFUSED
    }

    fun describe(result: Result, clientLabel: String): String = when (result) {
        Result.Accepted -> tr("remote_announce.took_the_request_it_may_wait_or",
            "{clientLabel} took the request. It may wait, or ignore it, if it contacted the trackers only a few minutes ago. Use " +
            "Check trackers to see the results.",
            clientLabel)
        Result.Stopped -> tr("remote_announce.this_transfer_is_stopped_on_so_it",
            "This transfer is stopped on {clientLabel}, so it does not contact trackers.",
            clientLabel)
        is Result.TooSoon -> tr("remote_announce.its_trackers_were_asked_less_than_a",
            "Its trackers were asked less than a minute ago. Try again in {resultSeconds} s.",
            result.seconds)
        is Result.Refused -> result.reason
        Result.Uncertain -> tr("remote_announce.the_reply_from_was_lost_so_it",
            "The reply from {clientLabel} was lost, so it may or may not have asked the trackers. Nothing was sent again.",
            clientLabel)
    }
}

/** One press sends one request for this exact transfer. [ownerCurrent] is checked again right before it is sent. */
@Composable
internal fun RemoteAnnounceControl(hash: String, clientLabel: String, environment: String, current: Boolean,
                                   client: TorrentClient, identity: String = hash, ownerCurrent: () -> Boolean) {
    if (!client.supportsAnnounce) return
    val scope = rememberCoroutineScope()
    val stillCurrent by rememberUpdatedState(current)
    val owner by rememberUpdatedState(ownerCurrent)
    val shown by rememberUpdatedState(Triple(hash, environment, client))
    var asking by remember(hash, environment, client) { mutableStateOf(false) }
    var message by remember(hash, environment, client) { mutableStateOf<String?>(null) }
    OutlinedButton(onClick = {
        if (!asking && current) {
            asking = true
            message = null
            val asked = Triple(hash, environment, client)
            scope.launch {
                try {
                    val result = withContext(Dispatchers.IO) {
                        RemoteAnnounce.ask(client, environment, hash, { shown == asked && stillCurrent && owner() },
                            identity = identity)
                    }
                    message = RemoteAnnounce.describe(result, clientLabel)
                } finally { asking = false }
            }
        }
    }, enabled = current && !asking,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ChunksSemantics.PROTOCOL_ANNOUNCE)) {
        Text(if (asking) tr("remote_announce.asking", "Asking {clientLabel}…", clientLabel) else tr("common.ask_trackers_for_peers", "Ask trackers for peers"))
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}
