package io.github.gamesbyian.chunks

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import io.github.gamesbyian.chunks.rpc.RTorrentRemote

/** Keep the verified transport in memory only, including when the save result arrives later. */
internal data class VerifiedConnectionNotice(val label: String, val saved: Boolean?, private val remote: RTorrentRemote) {
    fun settings(session: RemoteSessionOwner): NativeClientSettingsTarget.RTorrent? {
        if (session.server.value !== remote || session.stale.value ||
            session.verifiedProtocolProfileId.value != null || session.aliasScope.value != remote.addAccountScope()) return null
        return NativeClientSettingsTarget.capture(null, remote, true) as? NativeClientSettingsTarget.RTorrent
    }

    override fun toString() = "Verified connection (redacted)"
}

@Composable
internal fun VerifiedConnectionDialog(
    notice: VerifiedConnectionNotice, session: RemoteSessionOwner,
    finish: (NativeClientSettingsTarget.RTorrent?) -> Unit
) {
    AlertDialog(
        onDismissRequest = { finish(null) },
        title = { Text("Connection verified") },
        text = {
            Text(when (notice.saved) {
                true -> "${notice.label} is connected and saved. Open its transfers from Connections."
                false -> "${notice.label} is connected, but a saved profile was not confirmed. Check the Remember setting before restarting."
                null -> "${notice.label} is connected. Chunks is still checking whether the login was saved."
            })
        },
        confirmButton = {
            TextButton(onClick = { finish(null) }) { Text("Continue to Connections") }
        },
        dismissButton = {
            if (notice.settings(session) != null) TextButton(onClick = {
                // Recheck after the tap. The destination also checks the same session and privacy gate.
                notice.settings(session)?.let(finish)
            }) { Text("Review client settings") }
        }
    )
}
