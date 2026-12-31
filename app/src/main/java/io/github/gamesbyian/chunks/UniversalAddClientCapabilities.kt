package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.ClientCapability
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientSessionInfo
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * What the ONE Universal Add form may offer for the selected exact client.
 * A client is a destination with capabilities, not a separate journey: the
 * shared form shows, explains in place, or withholds each control from this
 * descriptor. It never authorizes a write; admission, tickets and the
 * engine's own preflight stay authoritative. Unknown means not offered.
 */
internal data class UniversalAddClientCapabilities(
    val magnet: Boolean,
    val torrentFile: Boolean,
    /** Can add without starting payload (required for Start off and for pre-Start file choices). */
    val stoppedAdd: Boolean,
    /** An exact folder other than the client's default. */
    val customFolder: Boolean,
    /** Per-file Skip at Add, applied before any Start. */
    val fileChoices: Boolean,
    /** Add-time Low/High levels the client stores exactly (never a silent Normal). */
    val priorityLevels: Set<ClientFilePriority>,
    /** Finish in Order can be chosen in the Add form. */
    val finishInOrderAtAdd: Boolean,
    /** A Chunks display name is stored and shown for this client's transfers. */
    val displayName: Boolean,
    /** The per-Add artwork consent choice applies to this client. */
    val artworkChoice: Boolean,
    /** The global original-.torrent Keep/Archive/Delete policy is applied after a verified new Add. */
    val originalSourcePolicy: Boolean,
    /** A saved Smart Seeding rule can be chosen for this transfer in the Add form. */
    val seedingRuleAtAdd: Boolean = false,
    /** This source is registered stopped, whatever Start says. */
    val stoppedOnly: Boolean = false
) {
    /** Engine-neutral explanation when this client cannot take the reviewed source, or null. */
    fun refusal(isMagnet: Boolean, startNow: Boolean, clientLabel: String): String? = when {
        isMagnet && !magnet -> tr("universal_add_client_capabilities.cannot_add_magnet_links",
            "{clientLabel} cannot add magnet links.",
            clientLabel)
        !isMagnet && !torrentFile -> tr("universal_add_client_capabilities.cannot_add_torrent_files",
            "{clientLabel} cannot add .torrent files.",
            clientLabel)
        startNow && stoppedOnly -> tr("universal_add_client_capabilities.turn_off_start_to_register_stopped_in",
            "Turn off Start to register stopped in {clientLabel}.",
            clientLabel)
        !startNow && !stoppedAdd -> tr("universal_add_client_capabilities.cannot_add_this_kind_of_source_stopped",
            "{clientLabel} cannot add this kind of source stopped.",
            clientLabel)
        else -> null
    }

    companion object {
        private val BOTH_LEVELS = setOf(ClientFilePriority.LOW, ClientFilePriority.HIGH)

        /** The device's own libtorrent: every Add choice, from its one native sequence. */
        val LOCAL = UniversalAddClientCapabilities(
            magnet = true, torrentFile = true, stoppedAdd = true, customFolder = true,
            fileChoices = true, priorityLevels = BOTH_LEVELS, finishInOrderAtAdd = true,
            displayName = true, artworkChoice = true, originalSourcePolicy = true,
            seedingRuleAtAdd = true)

        /** An authenticated rTorrent account through its stopped-first load and checked priorities. */
        val RTORRENT = UniversalAddClientCapabilities(
            magnet = true, torrentFile = true, stoppedAdd = true, customFolder = true,
            fileChoices = true, priorityLevels = setOf(ClientFilePriority.HIGH), finishInOrderAtAdd = true,
            displayName = true, artworkChoice = true, originalSourcePolicy = true,
            seedingRuleAtAdd = true)

        /**
         * A typed remote profile from its own authenticated
         * session probe. Before the probe answers, nothing is offered.
         */
        fun protocol(session: ClientSessionInfo?): UniversalAddClientCapabilities {
            val caps = session?.capabilities.orEmpty()
            val stopped = ClientCapability.ADD_STOPPED in caps
            return UniversalAddClientCapabilities(
                magnet = ClientCapability.ADD_MAGNET in caps,
                torrentFile = ClientCapability.ADD_TORRENT_FILE in caps,
                stoppedAdd = stopped,
                customFolder = ClientCapability.ADD_TO_DIRECTORY in caps,
                fileChoices = session?.canSelectFilesAtAdd == true,
                priorityLevels = BOTH_LEVELS.filter { it in session?.filePriorities.orEmpty() }.toSet(),
                // Shared-port clients with a stopped Add, High priority and the foreground policy owner.
                finishInOrderAtAdd = session?.kind in setOf(TorrentClientKind.TRANSMISSION,
                    TorrentClientKind.QBITTORRENT, TorrentClientKind.DELUGE) &&
                    session?.canSelectFilesAtAdd == true && ClientFilePriority.HIGH in session.filePriorities,
                // Stored under the exact profile's ProtocolAliasScope after a verified new Add.
                displayName = true,
                artworkChoice = true,
                originalSourcePolicy = true,
                seedingRuleAtAdd = session?.kind in setOf(TorrentClientKind.TRANSMISSION,
                    TorrentClientKind.QBITTORRENT, TorrentClientKind.DELUGE, TorrentClientKind.ARIA2))
        }
    }
}
