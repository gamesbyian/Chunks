package io.github.gamesbyian.chunks.connections

import io.github.gamesbyian.chunks.RememberedRemoteProfileRoster
import io.github.gamesbyian.chunks.RemoteVerifiedUiIdentity
import io.github.gamesbyian.chunks.UniversalAddRouteTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials

/** The account that is wanted now: the one chosen in Add, otherwise the last one that was signed in to. */
internal class WantedAccount(
    addDestination: UniversalAddRouteTarget,
    savedProfiles: List<RememberedRemoteProfileRoster.Profile>,
    remembered: RemoteCredentials?
) {
    /** The account chosen in Add, and its saved profile if it still has one. */
    val addScope: String? = (addDestination as? UniversalAddRouteTarget.RTorrent)?.accountScope
    val addProfile = savedProfiles.firstOrNull { RemoteVerifiedUiIdentity.aliasScopeOf(it.credentials) == addScope }
    val login: RemoteCredentials? = if (addProfile != null) addProfile.credentials else remembered
    val scope: String? = login?.let(RemoteVerifiedUiIdentity::aliasScopeOf)
    val name: String? = savedProfiles.firstOrNull { it.credentials == login }?.label
}
