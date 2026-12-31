package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientFileCheck
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.l10n.tr

/** O102: what Details still has to learn about one transfer's files after a command was accepted. */
internal class ClientFileCheckState {
    var request by mutableIntStateOf(0)
        private set
    /** The client reports the new folder, but nothing has shown that the files are whole there. */
    var moved by mutableStateOf(false)
        private set
    var text by mutableStateOf<String?>(null)
    /** The last request that was followed to its end. A new registration in Details does not follow it again. */
    internal var followed = 0

    fun settled(kind: ProtocolOperationKind, outcome: ClientOperationOutcome) {
        val accepted = outcome is ClientOperationOutcome.Pending && !outcome.registrationAbsent
        when (kind) {
            ProtocolOperationKind.RECHECK, ProtocolOperationKind.QBITTORRENT_RECOVERY -> if (accepted) { moved = false; request++ }
            ProtocolOperationKind.MOVE_FILES, ProtocolOperationKind.QBITTORRENT_MOVE -> { text = null; moved = accepted }
            else -> Unit
        }
    }
}

/** Follows an accepted check to its end with reads only, and offers one after the client moved the files. */
@Composable
internal fun ClientFileCheckPanel(state: ClientFileCheckState, client: TorrentClient, hash: String, clientLabel: String,
                                  canCheck: Boolean, enabled: Boolean, ownerCurrent: () -> Boolean, check: () -> Unit, finished: () -> Unit) {
    val request = state.request
    val current by rememberUpdatedState(ownerCurrent)
    val onFinished by rememberUpdatedState(finished)
    LaunchedEffect(state, request, client, hash) {
        if (request == state.followed) return@LaunchedEffect
        fun ownsCheck() = state.request == request && current()
        state.text = tr("client_file_check_panel.waiting_for_to_check_the_files",
            "Waiting for {clientLabel} to check the files…",
            clientLabel)
        val result = ClientFileCheck.follow(client, hash, ::ownsCheck) { row ->
            val total = row.totalBytes?.takeIf { it > 0 }
            val done = row.completedBytes?.takeIf { total != null }
            state.text = tr("client_file_check_panel.is_checking_the_files",
                "{clientLabel} is checking the files{detail}",
                clientLabel, if (total == null || done == null) "…" else tr("client_file_check_panel.found_so_far",
                ". Found so far: {done}%",
                done * 100 / total))
        }
        if (!ownsCheck()) return@LaunchedEffect
        state.text = ClientFileCheck.text(result, clientLabel)
        state.followed = request
        onFinished()
    }
    state.text?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    if (state.moved && canCheck) {
        Text(tr("client_file_check_panel.reports_the_new_folder_to_make_sure",
            "{clientLabel} reports the new folder. To make sure every file arrived whole, let it check them there. Until then, do not " +
            "remove anything from the old folder.",
            clientLabel))
        OutlinedButton(onClick = check, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text(tr("client_file_check_panel.check_the_files_in_the_new_folder", "Check the files in the new folder"))
        }
    }
}
