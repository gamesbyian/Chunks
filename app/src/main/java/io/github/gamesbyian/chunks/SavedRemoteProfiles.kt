package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Trace
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The app shell's saved connection state and ordered credential edits. Live sessions have their own owner. */
internal class SavedRemoteProfiles private constructor(
    private val context: Context,
    private val edits: RemoteCredentialActionQueue,
    val vault: RememberedRemoteLogin,
    val rTorrentStore: RememberedRemoteProfileRoster,
    val protocolStore: RememberedRemoteProtocolProfiles
) {
    val remembered = mutableStateOf<RemoteCredentials?>(null)
    val rTorrent = mutableStateOf<List<RememberedRemoteProfileRoster.Profile>>(emptyList())
    val protocols = mutableStateOf<List<RememberedRemoteProtocolProfiles.Profile>>(emptyList())
    val remembering = mutableStateOf(false)
    val hasSaved = mutableStateOf(false)
    val notice = mutableStateOf<String?>(null)
    var signedOut = false
        private set

    private data class Roster(
        val rTorrent: List<RememberedRemoteProfileRoster.Profile>,
        val protocols: List<RememberedRemoteProtocolProfiles.Profile>,
        val remembering: Boolean,
        val hasLegacy: Boolean,
        val unavailable: Boolean
    ) {
        val hasSaved: Boolean get() = hasLegacy || rTorrent.isNotEmpty() || protocols.isNotEmpty() || unavailable
    }

    private fun readRoster(): Roster = synchronized(RemoteCredentialLock.monitor) {
        val remember = vault.rememberingEnabled()
        val legacy = vault.hasSavedLogin()
        val rTorrent = rTorrentStore.list()
        val protocols = protocolStore.list()
        Roster(rTorrent, protocols, remember, legacy, rTorrentStore.unreadable || protocolStore.unreadable)
    }

    private fun publishRoster(roster: Roster) {
        rTorrent.value = roster.rTorrent
        protocols.value = roster.protocols
        hasSaved.value = roster.hasSaved
    }

    /** Revoke pending saves when tapped. Both connection screens share the same ordered durable edit. */
    fun forgetAll(scope: CoroutineScope, onSettled: (Boolean) -> Unit) {
        RemoteCredentialLock.invalidate()
        remembering.value = false
        remembered.value = null
        edits.submit(scope) { revision ->
            val (cleared, roster) = withContext(Dispatchers.IO) {
                val cleared = changeRemembering(false)
                cleared to readRoster()
            }
            if (edits.isLatest(revision)) {
                publishRoster(roster)
                onSettled(cleared)
            }
        }
    }

    fun setRemembering(scope: CoroutineScope, enabled: Boolean) {
        RemoteCredentialLock.invalidate()
        remembering.value = enabled
        remembered.value = null
        edits.submit(scope) { revision ->
            val (persisted, roster) = withContext(Dispatchers.IO) {
                val persisted = changeRemembering(enabled)
                persisted to readRoster()
            }
            if (edits.isLatest(revision)) {
                remembering.value = roster.remembering
                publishRoster(roster)
                notice.value = when {
                    !persisted -> "Could not save the credential remembering preference. Retry this change."
                    !enabled -> "Login remembering disabled across restarts; saved credentials erased."
                    else -> "Login remembering enabled. Credentials are saved after your next successful Connect."
                }
            }
        }
    }

    private fun changeRemembering(enabled: Boolean): Boolean = try {
        if (!enabled) RemoteProfileForget.all(context, vault, rTorrentStore, protocolStore)
        else (vault.rememberingEnabled() || rTorrentStore.clearAll()) && vault.setRememberingEnabled(true)
    } catch (_: RuntimeException) {
        false
    }

    companion object {
        /** One coherent vault snapshot before any saved account can be used by the UI. */
        fun load(context: Context, edits: RemoteCredentialActionQueue): SavedRemoteProfiles {
            val app = context.applicationContext
            Trace.beginSection("Chunks saved remote profiles")
            try {
                return synchronized(RemoteCredentialLock.monitor) {
                    val owner = SavedRemoteProfiles(app, edits, RememberedRemoteLogin(app),
                        RememberedRemoteProfileRoster(app), RememberedRemoteProtocolProfiles(app))
                    val roster = owner.readRoster()
                    val login = owner.vault.load()
                    owner.remembering.value = roster.remembering
                    owner.signedOut = owner.vault.signedOut()
                    owner.remembered.value = login ?: roster.rTorrent.firstOrNull()?.credentials
                    owner.publishRoster(roster)
                    if (roster.unavailable || (roster.hasLegacy && login == null)) {
                        owner.notice.value = "Some saved connections could not be opened. Their saved records were kept."
                    }
                    owner
                }
            } finally {
                Trace.endSection()
            }
        }
    }
}

@Composable
internal fun rememberSavedRemoteProfiles(edits: RemoteCredentialActionQueue): SavedRemoteProfiles? {
    val context = LocalContext.current.applicationContext
    var owner by remember(context, edits) { mutableStateOf<SavedRemoteProfiles?>(null) }
    var failed by remember(context, edits) { mutableStateOf(false) }
    var retry by remember(context, edits) { mutableIntStateOf(0) }
    LaunchedEffect(context, edits, retry) {
        try {
            edits.awaitSettled()
            owner = withContext(Dispatchers.IO) { SavedRemoteProfiles.load(context, edits) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            failed = true
        }
    }
    if (owner == null) {
        Column(
            Modifier.fillMaxSize().semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(if (failed) "Could not open saved connections." else "Loading saved connections…")
            if (failed) TextButton(onClick = { failed = false; retry++ }) { Text("Retry") }
        }
    }
    return owner
}
