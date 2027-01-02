package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots

/**
 * One logical on-device Forget transaction across the encrypted saved-profile
 * roster and the legacy single-login vault.
 *
 * Both stores use the same process-wide monitor. The requested roster row
 * must be durably removed before its matching legacy login may be cleared.
 * No new verified Connect can save between those operations, and forgetting
 * one exact principal cannot erase another principal's login.
 */
internal object RemoteProfileForget {
    fun forget(
        roster: RememberedRemoteProfileRoster,
        vault: RememberedRemoteLogin,
        profile: RememberedRemoteProfileRoster.Profile
    ): Boolean = synchronized(RemoteCredentialLock.monitor) {
        val legacy = vault.load()
        if (!roster.forget(profile.id)) return@synchronized false
        if (RemoteVerifiedUiIdentity.samePrincipal(legacy, profile.credentials)) vault.clear()
        else true
    }

    /**
     * Turns remembering off and erases every saved login, whatever its client. Once they are gone, so are the pins,
     * recent transfers and folders that this device kept for those accounts.
     */
    fun all(context: Context, vault: RememberedRemoteLogin, roster: RememberedRemoteProfileRoster,
            protocols: RememberedRemoteProtocolProfiles): Boolean = synchronized(RemoteCredentialLock.monitor) {
        val clients = roster.list()
        val others = protocols.list()
        if (!vault.setRememberingEnabled(false)) return@synchronized false
        for (profile in clients) {
            ClientWake.save(context, profile.id, null)
            val account = RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials)
            keepNothing(context, account, EnvironmentSnapshots.serverIdOfAliasScope(account))
        }
        for (profile in others) {
            ClientWake.save(context, profile.id, null)
            keepNothing(context, CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id),
                EnvironmentId(profile.id))
        }
        true
    }

    /** Removes the folders, pins, recent transfers and daily limits kept here for one forgotten account. Nothing on its client changes. */
    fun keepNothing(context: Context, scope: String?, environment: EnvironmentId?) {
        scope?.let { RecentRemotePlaceStore(context).forgetAccount(it) }
        environment?.let {
            TransferShortcuts(context).forgetAccount(it)
            RTorrentDailyLimitsMemory.forget(context, it.value)
            KeptServerSignIns.forgetClient(context, it.value)
            RecoveryPlaceMemory(context).forgetClient(it.value)
        }
    }
}
