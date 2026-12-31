package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import java.net.URI
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O066: a client's own list of peer addresses it refuses. Transmission and Deluge (its bundled Blocklist plugin) download
 * the list from an address themselves. qBittorrent reads a file on its own server.
 *
 * [source] can carry a list account's sign-in, so it is shown only as a host. It is null where the client does not say.
 */
internal data class ClientPeerFilter(
    val on: Boolean, val source: String?, val sourceIsFile: Boolean,
    /** qBittorrent: whether the list also applies to trackers. */
    val trackers: Boolean? = null,
    /** Deluge: whether the list is loaded again when the daemon starts. */
    val onStart: Boolean? = null,
    /** Whether the client can be asked to download its list again now. */
    val updates: Boolean = false,
    /** BiglyBT: a new address is downloaded at once, and there is no separate request for it. */
    val loadsAtOnce: Boolean = false
) {
    /** What the client last loaded. Both change by themselves, so neither is part of a review. */
    var rules: Long? = null
        private set
    var loadedAt: Double? = null
        private set
    fun loaded(rules: Long?, at: Double? = null) = also { it.rules = rules; it.loadedAt = at }

    /** Where the list is, without the rest of a web address. */
    val shownSource: String? get() = source?.takeIf { it.isNotEmpty() }?.let { value ->
        if (sourceIsFile) value else runCatching { URI(value).host }.getOrNull() ?: tr("common.an_unreadable_address",
            "an unreadable address")
    }
    override fun toString() = "ClientPeerFilter(on=$on, redacted)"

    companion object {
        const val PLUGIN = "Blocklist"
        const val MAX_SOURCE = 2048
        private val files = listOf(".dat", ".p2p", ".p2b")

        /** Why the client could not use this address or file, or null. */
        fun sourceProblem(value: String, file: Boolean): String? {
            if (value.length !in 1..MAX_SOURCE || value.any(Char::isISOControl)) return tr("rpc.client_peer_filter.enter_where_the_list_is",
                "Enter where the list is")
            if (file) return if ((value.startsWith("/") || Regex("[A-Za-z]:[/\\\\].+").matches(value)) &&
                files.any { value.endsWith(it, ignoreCase = true) }) null else tr("rpc.client_peer_filter.enter_the_full_path_of_a_dat",
                    "Enter the full path of a .dat, .p2p or .p2b file on the device that runs that client")
            val uri = try { URI(value) } catch (_: Exception) { null }
            return if (uri?.scheme?.lowercase() in setOf("http", "https") && !uri?.host.isNullOrBlank() && uri?.fragment == null) null
                else tr("rpc.client_peer_filter.enter_a_full_http_or_https_address", "Enter a full http or https address")
        }
    }
}

internal enum class PeerFilterField { ON, SOURCE, TRACKERS, ON_START, UPDATE }

internal sealed interface PeerFilterTarget {
    data class Switch(val on: Boolean) : PeerFilterTarget
    class Source(val value: String) : PeerFilterTarget { override fun toString() = "Source(redacted)" }
    data object Now : PeerFilterTarget
}

internal interface PeerFilterClient : TorrentClient {
    /** Null when this client has no such list. */
    suspend fun peerFilter(): ClientPeerFilter?
    suspend fun setPeerFilter(field: PeerFilterField, target: PeerFilterTarget)
    /** Asks once for a new download. The answer tells from a later read whether that download worked. */
    suspend fun updatePeerFilter(reviewed: ClientPeerFilter): (ClientPeerFilter) -> Boolean =
        throw ClientRefusedException(tr("rpc.client_peer_filter.this_client_has_no_list_to_download", "This client has no list to download"))
}

/** One reviewed change at a time through the shared [ClientSettingEdit] workflow. */
internal class PeerFilterEditor(private val client: PeerFilterClient, readbackAttempts: Int = 10, readbackDelayMillis: Long = 500) {
    private var updated: ((ClientPeerFilter) -> Boolean)? = null

    suspend fun read() = client.peerFilter()

    private val edit = ClientSettingEdit(object : ClientSettingFamily<ClientPeerFilter, PeerFilterField, PeerFilterTarget> {
        override suspend fun read() = client.peerFilter()
        override suspend fun write(reviewed: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget) {
            if (field == PeerFilterField.UPDATE) updated = client.updatePeerFilter(reviewed)
            else client.setPeerFilter(field, target)
        }
        override fun representable(reviewed: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget): Boolean {
            val wanted = (target as? PeerFilterTarget.Switch)?.on
            return when (field) {
                PeerFilterField.ON -> observed.on == wanted
                PeerFilterField.TRACKERS -> observed.trackers == wanted && wanted != null
                PeerFilterField.ON_START -> observed.onStart == wanted && wanted != null
                PeerFilterField.SOURCE -> observed.source == (target as? PeerFilterTarget.Source)?.value
                PeerFilterField.UPDATE -> updated?.invoke(observed) == true
            }
        }
        override fun unchangedExcept(reviewed: ClientPeerFilter, observed: ClientPeerFilter, field: PeerFilterField) = when (field) {
            // Deluge says nothing about the list while the plugin is off.
            PeerFilterField.ON -> reviewed.source == null || observed.source == null || observed == reviewed.copy(on = observed.on)
            PeerFilterField.TRACKERS -> observed == reviewed.copy(trackers = observed.trackers)
            PeerFilterField.ON_START -> observed == reviewed.copy(onStart = observed.onStart)
            PeerFilterField.SOURCE -> observed == reviewed.copy(source = observed.source)
            PeerFilterField.UPDATE -> observed == reviewed
        }
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_CONNECTION) { client.actionEnvironment })

    suspend fun apply(reviewed: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget): SettingEditOutcome<ClientPeerFilter> {
        updated = null
        return edit.apply(reviewed, field, target)
    }

    companion object {
        fun representable(reviewed: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget): String? = when (field) {
            PeerFilterField.ON -> if (target is PeerFilterTarget.Switch) null else tr("common.choose_on_or_off", "Choose on or off")
            PeerFilterField.TRACKERS -> if (target is PeerFilterTarget.Switch && reviewed.trackers != null) null else tr("common.this_client_has_no_such_switch",
                "This client has no such switch")
            PeerFilterField.ON_START -> if (target is PeerFilterTarget.Switch && reviewed.onStart != null) null else tr("common.this_client_has_no_such_switch",
                "This client has no such switch")
            PeerFilterField.SOURCE -> if (reviewed.source == null) tr("rpc.client_peer_filter.turn_the_list_on_first",
                "Turn the list on first")
                else ClientPeerFilter.sourceProblem((target as? PeerFilterTarget.Source)?.value.orEmpty(), reviewed.sourceIsFile)
            PeerFilterField.UPDATE -> when {
                !reviewed.updates -> tr("rpc.client_peer_filter.this_client_has_no_list_to_download", "This client has no list to download")
                reviewed.source.isNullOrEmpty() -> tr("rpc.client_peer_filter.set_the_address_of_a_list_first",
                    "Set the address of a list first")
                else -> null
            }
        }
    }
}
