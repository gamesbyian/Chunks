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
import androidx.compose.runtime.derivedStateOf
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
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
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
    private val protocolStore: RememberedRemoteProtocolProfiles
) {
    val remembered = mutableStateOf<RemoteCredentials?>(null)
    val rTorrent = mutableStateOf<List<RememberedRemoteProfileRoster.Profile>>(emptyList())
    val protocols = mutableStateOf<List<RememberedRemoteProtocolProfiles.Profile>>(emptyList())
    val protocolsById by derivedStateOf { protocols.value.associateBy { it.id } }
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

    suspend fun reload() {
        edits.awaitSettled()
        val revision = edits.snapshotRevision()
        val roster = withContext(Dispatchers.IO) { readRoster() }
        if (edits.isLatest(revision)) publishRoster(roster)
    }

    fun catalogProtocolOwner(
        expectedTransient: CombinedReadOnlyProtocolProfile?,
        currentTransient: () -> CombinedReadOnlyProtocolProfile?,
        active: () -> Boolean
    ): (CombinedReadOnlyProtocolProfile) -> Boolean {
        val expectedSaved = protocolsById
        return { candidate ->
            active() && RemoteProtocolCombinedProfiles.ownerCurrent(
                candidate, expectedSaved[candidate.id], protocolsById[candidate.id],
                expectedTransient, currentTransient
            )
        }
    }

    fun lateProtocolCopyTargets(profiles: List<CombinedReadOnlyProtocolProfile>): List<ProtocolMoveTarget> =
        RemoteProtocolCombinedProfiles.copyTargets(profiles) { protocolsById[it] }

    suspend fun rememberProtocol(verified: RemoteProtocolConnect.Verified, ticket: Long, label: String?) =
        rememberProtocol(verified.read.environment.value) {
            val config = verified.configuration
            protocolStore.saveVerified(config.backend, config.credentials, config.delugeDaemonHostId,
                verified.read.snapshot, verified.read.capabilities, ticket, label)
        }

    suspend fun rememberInventory(read: BiglyAccount.Read, ticket: Long) =
        rememberProtocol(read.owner.id) { protocolStore.saveInventory(read, ticket, read.owner.label) }

    private suspend fun rememberProtocol(id: String, write: () -> Boolean) = withContext(Dispatchers.IO) {
        synchronized(RemoteCredentialLock.monitor) {
            if (writeSafely(write)) protocolStore.list().takeIf { roster -> roster.any { it.id == id } }
            else null
        }
    }

    suspend fun renameRTorrent(id: String, label: String): Boolean =
        rename { rTorrentStore.rename(id, label) }

    suspend fun renameProtocol(id: String, label: String): Boolean =
        rename { protocolStore.rename(id, label) }

    private suspend fun rename(write: () -> Boolean): Boolean {
        val revision = edits.snapshotRevision()
        val roster = withContext(Dispatchers.IO) {
            synchronized(RemoteCredentialLock.monitor) {
                if (writeSafely(write)) readRoster() else null
            }
        }
        if (roster != null && edits.isLatest(revision)) publishRoster(roster)
        return roster != null
    }

    fun forgetRTorrent(
        scope: CoroutineScope,
        profile: RememberedRemoteProfileRoster.Profile,
        onRemoved: () -> Unit
    ) {
        if (remembered.value == profile.credentials) remembered.value = null
        RemoteCredentialLock.invalidate()
        queueEdit(scope, {
            RemoteProfileForget.forget(rTorrentStore, vault, profile).also { removed ->
                if (removed) {
                    val account = RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials)
                    RemoteProfileForget.keepNothing(context, account,
                        EnvironmentSnapshots.serverIdOfAliasScope(account))
                }
            }
        }) { removed, _ ->
            if (removed) onRemoved()
            notice.value = if (removed) "Saved profile forgotten on this device."
                else "Could not confirm full credential removal. Review saved profiles."
        }
    }

    fun forgetProtocol(scope: CoroutineScope, profile: RememberedRemoteProtocolProfiles.Profile) {
        RemoteCredentialLock.invalidate()
        // A late inventory result cannot reuse this profile while its durable forget is in flight.
        protocols.value = protocols.value.filterNot { it.id == profile.id }
        queueEdit(scope, {
            protocolStore.forget(profile.id).also { forgotten ->
                if (forgotten) RemoteProfileForget.keepNothing(context,
                    CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id),
                    EnvironmentId(profile.id))
            }
        }) { removed, _ ->
            notice.value = if (removed) "Saved connection forgotten on this device."
                else "Could not confirm credential removal. Review saved connections."
        }
    }

    private fun queueEdit(
        scope: CoroutineScope,
        write: () -> Boolean,
        onSettled: (Boolean, Roster) -> Unit
    ) {
        edits.submit(scope) { revision ->
            val (confirmed, roster) = withContext(Dispatchers.IO) { writeSafely(write) to readRoster() }
            if (edits.isLatest(revision)) {
                publishRoster(roster)
                onSettled(confirmed, roster)
            }
        }
    }

    private fun writeSafely(write: () -> Boolean): Boolean = try {
        write()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** Revoke pending saves when tapped. Both connection screens share the same ordered durable edit. */
    fun forgetAll(scope: CoroutineScope, onSettled: (Boolean) -> Unit) {
        RemoteCredentialLock.invalidate()
        remembering.value = false
        remembered.value = null
        queueEdit(scope, { changeRemembering(false) }) { cleared, _ -> onSettled(cleared) }
    }

    fun setRemembering(scope: CoroutineScope, enabled: Boolean) {
        RemoteCredentialLock.invalidate()
        remembering.value = enabled
        remembered.value = null
        queueEdit(scope, { changeRemembering(enabled) }) { persisted, roster ->
            remembering.value = roster.remembering
            notice.value = when {
                !persisted -> "Could not save the credential remembering preference. Retry this change."
                !enabled -> "Login remembering disabled across restarts; saved credentials erased."
                else -> "Login remembering enabled. Credentials are saved after your next successful Connect."
            }
        }
    }

    private fun changeRemembering(enabled: Boolean): Boolean =
        if (!enabled) RemoteProfileForget.all(context, vault, rTorrentStore, protocolStore)
        else (vault.rememberingEnabled() || rTorrentStore.clearAll()) && vault.setRememberingEnabled(true)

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
