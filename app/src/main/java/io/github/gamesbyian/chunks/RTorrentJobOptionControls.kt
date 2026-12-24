package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RTorrentPeerExchange
import io.github.gamesbyian.chunks.rpc.RTorrentPeerExchangeEditor
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RTorrentTransferPriority
import io.github.gamesbyian.chunks.rpc.RTorrentTransferPriorityEditor
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the shared review reads and shows for one option of one rTorrent transfer. */
private class RTorrentJobOption<S>(
    val name: String, val verified: String, val read: suspend () -> S?,
    /** The current state and its choices; each choice hands over the one write to send. */
    val content: @Composable (S, Boolean, (suspend () -> SettingEditOutcome<S>) -> Unit) -> Unit
)

/** O218: read one rTorrent transfer's peer exchange, then switch it after that review. */
@Composable
internal fun RTorrentPeerExchangeControl(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, acquire: () -> Boolean, settle: () -> Unit
) = RTorrentJobOptionReview(remote, job, permitted, acquire, settle) {
    val editor = RTorrentPeerExchangeEditor(remote, job)
    RTorrentJobOption("peer exchange", "Peers already connected stay connected.", editor::read) { now: RTorrentPeerExchange, enabled, change ->
        if (now.private) Text("Peer exchange is off. This torrent is private, so its peers may come only from its own tracker.")
        else {
            Text("Peer exchange is ${if (now.enabled) "on" else "off"} for this transfer. Peers tell each other about more peers. " +
                "Loading the transfer again may return it to the client's default.")
            OutlinedButton({ change { editor.set(now, !now.enabled) } }, enabled = enabled) {
                Text(if (now.enabled) "Turn off peer exchange for this transfer" else "Turn on peer exchange for this transfer")
            }
        }
    }
}

/** O029: read one rTorrent transfer's priority, then choose another after that review. */
@Composable
internal fun RTorrentTransferPriorityControl(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, acquire: () -> Boolean, settle: () -> Unit
) = RTorrentJobOptionReview(remote, job, permitted, acquire, settle) {
    val editor = RTorrentTransferPriorityEditor(remote, job)
    RTorrentJobOption("priority", "rTorrent shares its slots by priority from now on.", editor::read) { now: RTorrentTransferPriority, enabled, change ->
        Text("Priority for this transfer: ${now.level.label}. rTorrent has no download queue. When its slots or speed limits are full, " +
            "a higher priority gets a larger share. Nothing stops or starts.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RTorrentTransferPriority.Level.entries.filter { it != RTorrentTransferPriority.Level.OFF }.forEach { level ->
                FilterChip(now.level == level, { if (now.level != level) change { editor.set(now, level) } }, { Text(level.label) },
                    enabled = enabled, modifier = Modifier.heightIn(min = 48.dp))
            }
        }
    }
}

@Composable
private fun <S : Any> RTorrentJobOptionReview(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, acquire: () -> Boolean, settle: () -> Unit,
    option: () -> RTorrentJobOption<S>
) {
    if (job.metadataPending == true) return
    val policy = TransferPrivacyPolicyStore.revision
    val ticket = RemoteCredentialLock.capture()
    key(remote, job.hash, job.name, job.directory, policy, ticket) {
        JobOptionReview(remember { option() }, permitted, policy, ticket, acquire, settle)
    }
}

@Composable
private fun <S : Any> JobOptionReview(
    option: RTorrentJobOption<S>, permitted: Boolean, policy: Int, ticket: Long, acquire: () -> Boolean, settle: () -> Unit
) {
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val allowed by rememberUpdatedState(permitted)
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var shown by remember(lifecycle) { mutableStateOf<S?>(null) }
    var message by remember(lifecycle) { mutableStateOf("") }
    fun owned() = policy == TransferPrivacyPolicyStore.revision &&
        lifecycle == TransferPrivacyRuntime.lifecycleRevision && RemoteCredentialLock.current(ticket)
    fun available() = allowed && owned() && !busy
    fun read() {
        if (!available()) return
        busy = true
        message = ""
        scope.launch {
            try {
                val fresh = withTimeoutOrNull(30_000) { option.read() }
                if (owned()) { shown = fresh; if (fresh == null) message = "rTorrent did not report ${option.name} for this transfer." }
            } finally { busy = false }
        }
    }
    fun change(before: S, write: suspend () -> SettingEditOutcome<S>) {
        if (!available() || shown !== before || !acquire()) return
        shown = null
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withTimeoutOrNull(60_000) {
                    withContext(RemoteWriteOwnerFence { owned() }) { write() }
                }
                message = when (result) {
                    is SettingEditOutcome.Verified -> { shown = result.observed; "Verified. " + option.verified }
                    is SettingEditOutcome.Unchanged -> "Already set."
                    is SettingEditOutcome.ChangedSinceReview, is SettingEditOutcome.Refused -> "Nothing sent. Check it again."
                    else -> "Change unconfirmed. Check it again before retrying."
                }
            } finally {
                busy = false
                settle()
            }
        }
    }
    Column {
        when (val now = shown) {
            null -> OutlinedButton(::read, enabled = available()) { Text(if (busy) "Checking ${option.name}…" else "Check ${option.name}") }
            else -> option.content(now, available()) { write -> change(now, write) }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
