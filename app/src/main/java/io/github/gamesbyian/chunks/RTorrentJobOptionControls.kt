package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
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
import io.github.gamesbyian.chunks.rpc.RTorrentFolder
import io.github.gamesbyian.chunks.rpc.RTorrentFolderEditor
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
import io.github.gamesbyian.chunks.l10n.tr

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
    RTorrentJobOption(tr("common.peer_exchange_2", "peer exchange"), tr("r_torrent_job_option_controls.peers_already_connected_stay_connected",
        "Peers already connected stay connected."), editor::read) { now: RTorrentPeerExchange, enabled, change ->
        if (now.private) Text(tr("r_torrent_job_option_controls.peer_exchange_is_off_this_torrent_is",
            "Peer exchange is off. This torrent is private, so its peers may come only from its own tracker."))
        else {
            Text(tr("r_torrent_job_option_controls.peer_exchange_is_on_for_this_transfer",
                "Peer exchange is {enabled, select, yes {on} other {off}} for this transfer. Peers tell each other about more peers. " +
                "Loading the transfer again may return it to the client's default.",
                now.enabled))
            OutlinedButton({ change { editor.set(now, !now.enabled) } }, enabled = enabled) {
                Text(if (now.enabled) tr("r_torrent_job_option_controls.turn_off_peer_exchange_for_this_transfer",
                    "Turn off peer exchange for this transfer") else tr("r_torrent_job_option_controls.turn_on_peer_exchange_for_this_transfer",
                    "Turn on peer exchange for this transfer"))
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
    RTorrentJobOption("priority", tr("r_torrent_job_option_controls.rtorrent_shares_its_slots_by_priority_from",
        "rTorrent shares its slots by priority from now on."), editor::read) { now: RTorrentTransferPriority, enabled, change ->
        Text(tr("r_torrent_job_option_controls.priority_for_this_transfer_rtorrent_has_no",
            "Priority for this transfer: {levelLabel}. rTorrent has no download queue. When its slots or speed limits are full, a " +
            "higher priority gets a larger share. Nothing stops or starts.",
            now.level.label))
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
    var shown by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<S?>(null) }
    var message by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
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
                if (owned()) { shown = fresh; if (fresh == null) message = tr("r_torrent_job_option_controls.rtorrent_did_not_report_for_this_transfer",
                    "rTorrent did not report {optionName} for this transfer.",
                    option.name) }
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
                    is SettingEditOutcome.Verified -> { shown = result.observed; (tr("r_torrent_job_option_controls.verified",
                        "Verified. {verified}",
                        option.verified)).trim() }
                    is SettingEditOutcome.Unchanged -> tr("common.already_set_2", "Already set.")
                    is SettingEditOutcome.ChangedSinceReview, is SettingEditOutcome.Refused -> tr("r_torrent_job_option_controls.nothing_sent_check_it_again",
                        "Nothing sent. Check it again.")
                    else -> tr("r_torrent_job_option_controls.change_unconfirmed_check_it_again_before_retrying",
                        "Change unconfirmed. Check it again before retrying.")
                }
            } finally {
                busy = false
                settle()
            }
        }
    }
    Column {
        when (val now = shown) {
            null -> OutlinedButton(::read, enabled = available()) { Text(if (busy) tr("r_torrent_job_option_controls.checking",
                "Checking {optionName}…",
                option.name) else tr("r_torrent_job_option_controls.check",
                "Check {optionName}",
                option.name)) }
            else -> option.content(now, available()) { write -> change(now, write) }
        }
        if (message.isNotEmpty()) Text(message, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

/**
 * F03: the files of one stopped rTorrent transfer are in another folder on the client, for example after a move in
 * ruTorrent or over FTP. The person chooses that folder; rTorrent then checks what is there.
 */
@Composable
internal fun RTorrentFolderControl(
    remote: RTorrentRemote, job: RemoteTransfer, permitted: Boolean, acquire: () -> Boolean, settle: () -> Unit
) {
    // The new folder replaces the reviewed row, so what happened is kept outside that review.
    var done by remember(remote, job.hash) { mutableStateOf("") }
    RTorrentJobOptionReview(remote, job, permitted, acquire, settle) {
        val editor = RTorrentFolderEditor(remote, job)
        RTorrentJobOption("folder", "", editor::read) { now: RTorrentFolder, enabled, change ->
            FolderChoice(remote, now, enabled) { chosen ->
                done = ""
                change {
                    editor.set(now, chosen).also { result ->
                        if (result is SettingEditOutcome.Verified) done = tr("r_torrent_job_option_controls.this_transfer_now_uses_rtorrent_is_checking",
                            "This transfer now uses {directory}. {check, select, yes {rTorrent is checking the files there. Start the " +
                            "transfer when the check is done.} other {The check of its files is not confirmed. Check the files before " +
                            "you start the transfer.}}",
                            result.observed.directory, editor.check(result.observed))
                        else if (result is SettingEditOutcome.Refused) done = result.reason
                    }
                }
            }
        }
    }
    if (done.isNotEmpty()) Text(done, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun FolderChoice(remote: RTorrentRemote, now: RTorrentFolder, enabled: Boolean, use: (String) -> Unit) {
    var picking by remember(now) { mutableStateOf(false) }
    var chosen by remember(now) { mutableStateOf<String?>(null) }
    Text(tr("r_torrent_job_option_controls.rtorrent_looks_for_this_transfers_files_in",
        "rTorrent looks for this transfer’s files in {directory}.",
        now.directory))
    val target = chosen
    when {
        !now.stopped -> Text(tr("r_torrent_job_option_controls.if_the_files_are_now_in_another",
            "If the files are now in another folder on the client, stop the transfer first. Then check its folder again."))
        target == null -> OutlinedButton({ picking = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("r_torrent_job_option_controls.the_files_are_in_another_folder", "The files are in another folder…"))
        }
        else -> {
            val path = now.within(target)
            Text(if (path == null) tr("r_torrent_job_option_controls.this_folder_cannot_be_used_choose_another",
                "This folder cannot be used. Choose another one.")
                else tr("r_torrent_job_option_controls.rtorrent_will_look_in_and_check_every",
                    "rTorrent will look in {path} and check every piece there. Nothing is moved, copied or deleted. Pieces that are " +
                    "not there count as missing, and starting the transfer would download them again.",
                    path))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (path != null) OutlinedButton({ use(target) }, enabled = enabled && path != now.directory,
                    modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("r_torrent_job_option_controls.use_this_folder_and_check",
                        "Use this folder and check")) }
                OutlinedButton({ picking = true }, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("r_torrent_job_option_controls.choose_again",
                    "Choose again")) }
            }
        }
    }
    if (picking) RemoteFolderPicker(remote = remote, connectionName = "rTorrent", initialFolder = now.directory.substringBeforeLast('/').ifEmpty { "/" },
        onChoose = { chosen = it; picking = false }, onDismiss = { picking = false })
}
