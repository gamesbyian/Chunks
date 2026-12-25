package io.github.gamesbyian.chunks

import android.content.Context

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
     * Turns remembering off, which erases every saved login of every kind of client, and then what was kept on this
     * device for those accounts.
     */
    fun all(context: Context, vault: RememberedRemoteLogin, roster: RememberedRemoteProfileRoster,
            typed: RememberedRemoteProtocolProfiles): Boolean = synchronized(RemoteCredentialLock.monitor) {
        val clients = roster.list()
        val others = typed.list()
        if (!vault.setRememberingEnabled(false)) return@synchronized false
        for (profile in clients) keepNothing(context, profile.id, RemoteVerifiedUiIdentity.aliasScopeOf(profile.credentials))
        for (profile in others) keepNothing(context, profile.id, CombinedReadOnlyProtocolAdmission.accountPrivacyScope(profile.backend, profile.id))
        true
    }

    /** The folders, pins and recent transfers kept on this device for one forgotten account. */
    fun keepNothing(context: Context, id: String, scope: String?) {
        scope?.let { RecentRemotePlaceStore(context).forgetAccount(it) }
        TransferShortcuts(context).forgetAccounts(setOf(id))
    }
}
