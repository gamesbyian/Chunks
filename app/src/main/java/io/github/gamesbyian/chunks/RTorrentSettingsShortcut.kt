package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.RTorrentRemote

/** A roster shortcut may open only the same challenged transport shown in this row. */
internal fun currentRTorrentSettingsTarget(
    remote: RTorrentRemote?, profileId: String?, verified: Boolean, protocolId: String?
): NativeClientSettingsTarget.RTorrent? {
    if (protocolId != null || remote == null || !verified) return null
    if (profileId != null && !SavedProfileIdentity.matches(profileId, remote.addAccountScope())) return null
    return NativeClientSettingsTarget.capture(null, remote, true) as? NativeClientSettingsTarget.RTorrent
}
