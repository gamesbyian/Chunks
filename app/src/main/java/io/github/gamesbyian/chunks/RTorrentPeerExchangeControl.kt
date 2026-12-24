package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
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
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.RTorrentPeerExchange
import io.github.gamesbyian.chunks.rpc.RTorrentPeerExchangeEditor
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** O218: read one rTorrent transfer's peer exchange, then switch it after that review. */
@Composable
internal fun RTorrentPeerExchangeControl(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, acquire: () -> Boolean, settle: () -> Unit
) {
    if (job.metadataPending == true) return
    val policy = TransferPrivacyPolicyStore.revision
    val ticket = RemoteCredentialLock.capture()
    key(remote, job.hash, job.name, job.directory, policy, ticket) {
        PeerExchangeReview(remote, job, permitted, policy, ticket, acquire, settle)
    }
}

@Composable
private fun PeerExchangeReview(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, policy: Int, ticket: Long,
    acquire: () -> Boolean, settle: () -> Unit
) {
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    val allowed by rememberUpdatedState(permitted)
    val scope = rememberCoroutineScope()
    val editor = remember { RTorrentPeerExchangeEditor(remote, job) }
    var busy by remember { mutableStateOf(false) }
    var shown by remember(lifecycle) { mutableStateOf<RTorrentPeerExchange?>(null) }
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
                val fresh = withTimeoutOrNull(30_000) { editor.read() }
                if (owned()) { shown = fresh; if (fresh == null) message = "rTorrent did not report peer exchange for this transfer." }
            } finally { busy = false }
        }
    }
    fun change(before: RTorrentPeerExchange) {
        if (!available() || shown !== before || !acquire()) return
        shown = null
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withTimeoutOrNull(60_000) {
                    withContext(RemoteWriteOwnerFence { owned() }) { editor.set(before, !before.enabled) }
                }
                message = when (result) {
                    is SettingEditOutcome.Verified -> { shown = result.observed; "Verified. Peers already connected stay connected." }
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
            null -> OutlinedButton(::read, enabled = available()) { Text(if (busy) "Checking peer exchange…" else "Check peer exchange") }
            else -> if (now.private) Text("Peer exchange is off. This torrent is private, so its peers may come only from its own tracker.")
            else {
                Text("Peer exchange is ${if (now.enabled) "on" else "off"} for this transfer. Peers tell each other about more peers. " +
                    "Loading the transfer again may return it to the client's default.")
                OutlinedButton({ change(now) }, enabled = available()) {
                    Text(if (now.enabled) "Turn off peer exchange for this transfer" else "Turn on peer exchange for this transfer")
                }
            }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}
