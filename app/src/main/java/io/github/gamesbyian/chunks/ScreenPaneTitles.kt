package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.tr

/**
 * The accessibility pane title for the visible route. Compose announces a
 * pane-title change to TalkBack as a window-state change, so moving between
 * local, a server, All environments, Add and Options screens is spoken
 * without stealing focus or announcing scroll positions. Titles name the
 * screen and environment only, never a transfer, path or credential, so a
 * privacy lock still redacts content.
 */
internal object ScreenPaneTitles {
    fun of(sectionName: String, sectionLabel: String, connectedServerLabel: String?): String =
        when (sectionName) {
            "LOCAL" -> tr("common.transfers_on_this_device", "Transfers on this device")
            "LOCAL_ADD" -> tr("common.add_on_this_device", "Add on this device")
            "OPTIONS" -> tr("common.options", "Options")
            "COMBINED" -> tr("common.all_clients", "All clients")
            "TRANSFERS" -> if (connectedServerLabel == null) tr("common.connect_to_a_remote_client", "Connect to a remote client")
                else tr("screen_pane_titles.transfers_on", "Transfers on {connectedServerLabel}", connectedServerLabel)
            "ADD" -> if (connectedServerLabel == null) tr("common.add_torrent", "Add torrent")
                else tr("screen_pane_titles.add_torrent_on", "Add torrent on {connectedServerLabel}", connectedServerLabel)
            else -> sectionLabel
        }
}
