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
import io.github.gamesbyian.chunks.l10n.tr

/** The app shell's saved connection state and ordered credential edits. Live sessions have their own owner. */
internal class SavedRemoteProfiles private constructor(
    private val context: Context,
    private val edits: RemoteCredentialActionQueue,
    val vault: RememberedRemoteLogin,
    private val rTorrentStore: RememberedRemoteProfileRoster,
    private val protocolStore: RememberedRemoteProtocolProfiles
) {
    val remembered = mutableStateOf<RemoteCredentials?>(null)
    val rTorrent = mutableStateOf<List<RememberedRemoteProfileRoster.Profile>>(emptyList())
    val protocols = mutableStateOf<List<RememberedRemoteProtocolProfiles.Profile>>(emptyList())
    val protocolsById by derivedStateOf { protocols.value.associateBy { it.id } }
    val remembering = mutableStateOf(false)
    private var hasStoredRTorrent by mutableStateOf(false)
    private var hasStoredProtocols by mutableStateOf(false)
    val hasSaved = derivedStateOf { hasStoredRTorrent || hasStoredProtocols }
    val notice = mutableStateOf<String?>(null)
    var signedOut = false
        private set

    private data class RTorrentRoster(
        val profiles: List<RememberedRemoteProfileRoster.Profile>,
        val hasLegacy: Boolean, val unavailable: Boolean
    )

    private data class Roster(
        val rTorrent: RTorrentRoster,
        val protocols: List<RememberedRemoteProtocolProfiles.Profile>,
        val remembering: Boolean,
        val protocolsUnavailable: Boolean
    )

    private fun readRTorrentRoster(): RTorrentRoster {
        val legacy = vault.hasSavedLogin()
        val profiles = rTorrentStore.list()
        return RTorrentRoster(profiles, legacy, rTorrentStore.unreadable)
    }

    private fun readRoster(): Roster = synchronized(RemoteCredentialLock.monitor) {
        val remember = vault.rememberingEnabled()
        val rTorrent = readRTorrentRoster()
        val protocols = protocolStore.list()
        Roster(rTorrent, protocols, remember, protocolStore.unreadable)
    }

    private fun publishRTorrent(roster: RTorrentRoster) {
        rTorrent.value = roster.profiles
        hasStoredRTorrent = roster.hasLegacy || roster.profiles.isNotEmpty() || roster.unavailable
    }

    fun publishVerifiedProtocols(profiles: List<RememberedRemoteProtocolProfiles.Profile>) {
        protocols.value = profiles
        hasStoredProtocols = profiles.isNotEmpty()
    }

    private fun publishRoster(roster: Roster) {
        publishRTorrent(roster.rTorrent)
        protocols.value = roster.protocols
        hasStoredProtocols = roster.protocols.isNotEmpty() || roster.protocolsUnavailable
    }

    data class VerifiedRTorrentSave(val persisted: Boolean, val savedLabel: String?)

    /** Settle one verified Connect and publish its confirmed roster while the UI still owns it. */
    suspend fun settleVerifiedRTorrent(
        credentials: RemoteCredentials, ticket: Long, label: String?,
        remember: Boolean, editRevision: Long, current: () -> Boolean
    ): VerifiedRTorrentSave? {
        val (persisted, roster) = withContext(Dispatchers.IO) {
            synchronized(RemoteCredentialLock.monitor) {
                val persisted = writeSafely {
                    if (remember) RemoteCredentialLock.saveVerifiedPairIfCurrent(vault, rTorrentStore, credentials, ticket, label)
                    else RemoteRememberChoice.declineIfCurrent(vault, ticket)
                }
                persisted to readRTorrentRoster()
            }
        }
        if (!current() || !edits.isLatest(editRevision)) return null
        publishRTorrent(roster)
        if (persisted && remember) remembered.value = credentials
        notice.value = when {
            !persisted -> tr("saved_remote_profiles.connected_but_login_remembering_settings_could_not",
                "Connected, but login remembering settings could not be saved. Confirm the preference before restarting.")
            !remember -> tr("saved_remote_profiles.connected_without_remembering_credentials_your_opt_out",
                "Connected without remembering credentials. Your opt-out persists across restarts.")
            else -> null
        }
        val scope = RemoteVerifiedUiIdentity.aliasScopeOf(credentials)
        val verifiedId = EnvironmentSnapshots.serverIdOfAliasScope(scope)?.value
        return VerifiedRTorrentSave(persisted, roster.profiles.firstOrNull { it.id == verifiedId }?.label)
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

    /** Saves one verified login beside the others. The current session and the login it reconnects with stay as they are. */
    suspend fun rememberRTorrent(credentials: RemoteCredentials, ticket: Long, label: String?): List<RememberedRemoteProfileRoster.Profile>? {
        val roster = withContext(Dispatchers.IO) {
            synchronized(RemoteCredentialLock.monitor) {
                if (vault.rememberingEnabled() && writeSafely { rTorrentStore.saveVerifiedIfCurrent(credentials, ticket, label) }) readRTorrentRoster() else null
            }
        }
        roster?.let(::publishRTorrent)
        return roster?.profiles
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
                    ClientWake.save(context, profile.id, null)
                    val account = RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials)
                    RemoteProfileForget.keepNothing(context, account,
                        EnvironmentSnapshots.serverIdOfAliasScope(account))
                }
            }
        }) { removed, _ ->
            if (removed) onRemoved()
            notice.value = if (removed) tr("saved_remote_profiles.saved_profile_forgotten_on_this_device",
                "Saved profile forgotten on this device.")
                else tr("saved_remote_profiles.could_not_confirm_full_credential_removal_review",
                    "Could not confirm full credential removal. Review saved profiles.")
        }
    }

    fun forgetProtocol(scope: CoroutineScope, profile: RememberedRemoteProtocolProfiles.Profile) {
        RemoteCredentialLock.invalidate()
        // A late inventory result cannot reuse this profile while its durable forget is in flight.
        protocols.value = protocols.value.filterNot { it.id == profile.id }
        queueEdit(scope, {
            protocolStore.forget(profile.id).also { forgotten ->
                if (forgotten) {
                    ClientWake.save(context, profile.id, null)
                    RemoteProfileForget.keepNothing(context,
                        CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id),
                        EnvironmentId(profile.id))
                }
            }
        }) { removed, _ ->
            notice.value = if (removed) tr("saved_remote_profiles.saved_connection_forgotten_on_this_device",
                "Saved connection forgotten on this device.")
                else tr("saved_remote_profiles.could_not_confirm_credential_removal_review_saved",
                    "Could not confirm credential removal. Review saved connections.")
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
                !persisted -> tr("saved_remote_profiles.could_not_save_the_credential_remembering_preference",
                    "Could not save the credential remembering preference. Retry this change.")
                !enabled -> tr("saved_remote_profiles.login_remembering_disabled_across_restarts_saved_credent",
                    "Login remembering disabled across restarts; saved credentials erased.")
                else -> tr("saved_remote_profiles.login_remembering_enabled_credentials_are_saved_after",
                    "Login remembering enabled. Credentials are saved after your next successful Connect.")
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
                    owner.remembered.value = login ?: roster.rTorrent.profiles.firstOrNull()?.credentials
                    owner.publishRoster(roster)
                    if (roster.rTorrent.unavailable || roster.protocolsUnavailable ||
                        (roster.rTorrent.hasLegacy && login == null)) {
                        owner.notice.value = tr("saved_remote_profiles.some_saved_connections_could_not_be_opened",
                            "Some saved connections could not be opened. Their saved records were kept.")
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
            Text(if (failed) tr("saved_remote_profiles.could_not_open_saved_connections", "Could not open saved connections.") else tr("saved_remote_profiles.loading_saved_connections",
                "Loading saved connections…"))
            if (failed) TextButton(onClick = { failed = false; retry++ }) { Text(tr("saved_remote_profiles.retry", "Retry")) }
        }
    }
    return owner
}
