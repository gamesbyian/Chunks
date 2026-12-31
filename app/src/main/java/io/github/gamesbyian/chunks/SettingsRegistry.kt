package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Declarative metadata for existing preferences. This catalog does not own values, persistence
 * or remote operations. [DevicePreferences] binds each device setting to the store that owns it,
 * and [ClientSettings] binds each remote client setting to the definition its editor uses.
 *
 * This is the incremental foundation described in docs/SETTINGS-REGISTRY.md. Do not wire a
 * generic renderer until typed domain bindings can preserve the actual effective value.
 */
internal enum class SettingScope { GLOBAL, CLIENT, TRANSFER }
/** [REPORTED] is shown only: the client does not let it be set. */
internal enum class SettingControl { SWITCH, CHOICE, SLIDER, TEXT, ACTION, REPORTED }

internal data class SettingDescriptor(
    val id: String,
    val label: String,
    val control: SettingControl,
    val scope: SettingScope,
    val canonicalHome: OptionsCategory,
    val searchAliases: Set<String> = emptySet()
) {
    init {
        require(id.matches(Regex("[a-z][a-z0-9]*(\\.[a-z][a-zA-Z0-9]*)+"))) {
            tr("settings_registry.setting_ids_must_be_stable_dotted_identifiers", "Setting IDs must be stable dotted identifiers: {id}", id)
        }
        require(label.isNotBlank())
    }
}

internal data class SettingsPageDefinition(
    val category: OptionsCategory,
    val settingIds: List<String>
)

/** Only register settings confirmed to exist. No speculative/inactive controls. */
internal object SettingsRegistry {
    val language by localized { SettingDescriptor(
        "display.language", tr("settings_registry.language", "Language"), SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.APPEARANCE,
        setOf("language", "translation", "translate", "locale", "english", "pack", "import", "right to left", "rtl")
    ) }

    val appTheme by localized { SettingDescriptor(
        "display.appTheme", tr("settings_registry.app_theme", "App theme"), SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.APPEARANCE,
        setOf("theme", "dark", "light", "night", "day", "mode", "system", "appearance", "background", "colour", "color")
    ) }

    val localTrackerPolicy by localized { SettingDescriptor(
        "network.localTrackerPolicy", tr("settings_registry.tracker_announces", "Tracker announces"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("tracker", "trackers", "announce", "announces", "tier", "tiers", "udp", "preference", "fallback", "dht",
            "read-only", "lookups", "obscure", "privacy", "bootstrap", "nodes")
    ) }

    val localCountSlow by localized { SettingDescriptor(
        "queue.localCountSlow", tr("settings_registry.slow_transfers", "Slow transfers"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.SEEDING,
        setOf("slow", "automatic", "slots", "exemptions", tr("settings_registry.queue_next", "queue next"), "dont_count_slow_torrents")
    ) }

    val localDownloadLimit by localized { SettingDescriptor("speed.localDownload", tr("common.download_limit_2", "Download limit"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "bandwidth", "throttle")) }
    val localUploadLimit by localized { SettingDescriptor("speed.localUpload", tr("common.upload_limit_2", "Upload limit"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "bandwidth", "throttle")) }
    val localDht by localized { SettingDescriptor("network.localDht", tr("settings_registry.dht_peer_discovery", "DHT peer discovery"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("dht", "peer", "peers", "discovery", "trackerless", "magnet", "distributed", "hash", "table")) }
    val localAnonymousMode by localized { SettingDescriptor("network.localAnonymousMode", tr("common.anonymous_mode", "Anonymous mode"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("anonymous", "anonymity", "identity", "identify", "fingerprint", "user", "agent", "useragent", "client",
            "version", "hide", "privacy", "peer", "id", "tracker")) }
    val remoteRefresh by localized { SettingDescriptor("network.remoteRefresh", tr("common.remote_transfer_refresh", "Remote transfer refresh"),
        SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.PRIVACY,
        setOf("remote", "foreground", "inventory", "refresh", "polling", "update", "interval", "adaptive", "manual",
            "automatic", "reconnect", "list")) }

    private fun tuning(id: String, label: String, nativeKey: String, control: SettingControl) =
        SettingDescriptor(id, label, control, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf(nativeKey))

    val preferSeeds by localized { tuning("queue.preferSeeds", tr("settings_registry.seed_priority", "Seed priority"),
        "auto_manage_prefer_seeds", SettingControl.CHOICE) }
    val downloadThreshold by localized { tuning("queue.downloadThreshold", tr("settings_registry.slow_download_threshold_b_s",
        "Slow download threshold (B/s)"),
        "inactive_down_rate", SettingControl.TEXT) }
    val uploadThreshold by localized { tuning("queue.uploadThreshold", tr("settings_registry.slow_upload_threshold_b_s", "Slow upload threshold (B/s)"),
        "inactive_up_rate", SettingControl.TEXT) }
    val startupDelay by localized { tuning("queue.startupDelay", tr("settings_registry.inactivity_delay_seconds", "Inactivity delay (seconds)"),
        "auto_manage_startup", SettingControl.TEXT) }
    val queueInterval by localized { tuning("queue.queueInterval", tr("settings_registry.queue_interval_seconds", "Queue interval (seconds)"),
        "auto_manage_interval", SettingControl.TEXT) }
    val checkingTarget by localized { tuning("queue.checkingTarget", tr("settings_registry.file_checking_target_blocks", "File checking target (blocks)"),
        "checking_mem_usage", SettingControl.TEXT) }
    val outgoingAttempts by localized { tuning("peer.outgoingAttempts", tr("settings_registry.outgoing_attempts_per_second",
        "Outgoing attempts per second"),
        "connection_speed", SettingControl.TEXT) }
    val connectTimeout by localized { tuning("peer.connectTimeout", tr("settings_registry.connect_timeout_seconds", "Connect timeout (seconds)"),
        "peer_connect_timeout", SettingControl.TEXT) }
    val idleTimeout by localized { tuning("peer.idleTimeout", tr("settings_registry.idle_peer_timeout_seconds", "Idle peer timeout (seconds)"),
        "peer_timeout", SettingControl.TEXT) }
    val trafficBalance by localized { tuning("peer.trafficBalance", tr("settings_registry.mixed_tcp_and_utp_traffic", "Mixed TCP and uTP traffic"),
        "mixed_mode_algorithm", SettingControl.CHOICE) }
    val partialPieces by localized { tuning("peer.partialPieces", tr("settings_registry.prefer_partial_pieces", "Prefer partial pieces"),
        "prioritize_partial_pieces", SettingControl.CHOICE) }
    val uploadSlots by localized { tuning("peer.uploadSlots", tr("settings_registry.upload_slot_policy", "Upload slot policy"),
        "choking_algorithm", SettingControl.CHOICE) }
    val seedRotation by localized { tuning("peer.seedRotation", tr("settings_registry.seeding_preference", "Seeding preference"),
        "seed_choking_algorithm", SettingControl.CHOICE) }
    val strictEndGame by localized { tuning("peer.strictEndGame", tr("settings_registry.strict_end_game", "Strict end game"),
        "strict_end_game_mode", SettingControl.CHOICE) }
    val groupPieces by localized { tuning("peer.groupPieces", tr("settings_registry.group_nearby_pieces", "Group nearby pieces"),
        "piece_extent_affinity", SettingControl.CHOICE) }
    val requestWindow by localized { tuning("peer.requestWindow", tr("settings_registry.request_window_seconds", "Request window (seconds)"),
        "request_queue_time", SettingControl.TEXT) }
    val wholePiece by localized { tuning("peer.wholePiece", tr("settings_registry.whole_piece_threshold_seconds", "Whole piece threshold (seconds)"),
        "whole_pieces_threshold", SettingControl.TEXT) }
    val runningPeers by localized { tuning("peer.runningPeers", tr("settings_registry.running_peer_list", "Running peer list"),
        "max_peerlist_size", SettingControl.TEXT) }
    val incomingRequests by localized { tuning("peer.incomingRequests", tr("settings_registry.upload_requests_per_peer", "Upload requests per peer"),
        "max_allowed_in_request_queue", SettingControl.TEXT) }
    val outgoingRequests by localized { tuning("peer.outgoingRequests", tr("settings_registry.download_requests_per_peer", "Download requests per peer"),
        "max_out_request_queue", SettingControl.TEXT) }
    val pieceSeconds by localized { tuning("peer.pieceSeconds", tr("settings_registry.piece_stall_timeout_s", "Piece stall timeout (s)"),
        "piece_timeout", SettingControl.TEXT) }
    val requestSeconds by localized { tuning("peer.requestSeconds", tr("settings_registry.block_request_timeout_cap_s", "Block request timeout cap (s)"),
        "request_timeout", SettingControl.TEXT) }
    val handshakeSeconds by localized { tuning("peer.handshakeSeconds", tr("settings_registry.handshake_timeout_s", "Handshake timeout (s)"),
        "handshake_timeout", SettingControl.TEXT) }
    val inactiveSeconds by localized { tuning("peer.inactiveSeconds", tr("settings_registry.mutual_inactivity_timeout_s",
        "Mutual inactivity timeout (s)"),
        "inactivity_timeout", SettingControl.TEXT) }
    val unchokeSeconds by localized { tuning("peer.unchokeSeconds", tr("settings_registry.upload_slot_review_interval_s",
        "Upload slot review interval (s)"),
        "unchoke_interval", SettingControl.TEXT) }
    val optimisticSeconds by localized { tuning("peer.optimisticSeconds", tr("settings_registry.optimistic_unchoke_interval_s",
        "Optimistic unchoke interval (s)"),
        "optimistic_unchoke_interval", SettingControl.TEXT) }
    val minimumKiB by localized { tuning("peer.minimumKiB", tr("settings_registry.minimum_upload_buffer_target_kib",
        "Minimum upload buffer target (KiB)"),
        "send_buffer_low_watermark", SettingControl.TEXT) }
    val maximumKiB by localized { tuning("peer.maximumKiB", tr("settings_registry.maximum_upload_buffer_target_kib",
        "Maximum upload buffer target (KiB)"),
        "send_buffer_watermark", SettingControl.TEXT) }
    val bufferFactor by localized { tuning("peer.bufferFactor", tr("settings_registry.recent_upload_rate_factor", "Recent upload rate factor (%)"),
        "send_buffer_watermark_factor", SettingControl.TEXT) }
    val reconnectSeconds by localized { tuning("peer.reconnectSeconds", tr("settings_registry.peer_reconnect_delay_s", "Peer reconnect delay (s)"),
        "min_reconnect_time", SettingControl.TEXT) }
    val failureLimit by localized { tuning("peer.failureLimit", tr("settings_registry.peer_failure_limit", "Peer failure limit"),
        "max_failcount", SettingControl.TEXT) }
    val portFirst by localized { tuning("peer.portFirst", tr("settings_registry.first_outgoing_tcp_port", "First outgoing TCP port"), "outgoing_port", SettingControl.TEXT) }
    val portLast by localized { tuning("peer.portLast", tr("settings_registry.last_outgoing_tcp_port", "Last outgoing TCP port"), "num_outgoing_ports", SettingControl.TEXT) }
    val dscp by localized { tuning("peer.dscp", tr("settings_registry.peer_dscp", "Peer DSCP"), "peer_dscp", SettingControl.TEXT) }
    val dhtBytes by localized { tuning("peer.dhtBytes", tr("settings_registry.dht_upload_limit_bytes_s", "DHT upload limit (bytes/s)"), "dht_upload_rate_limit", SettingControl.TEXT) }
    val countOverhead by localized { tuning("peer.countOverhead", tr("settings_registry.include_estimated_tcp_ip_overhead",
        "Include estimated TCP/IP overhead"), "rate_limit_ip_overhead", SettingControl.SWITCH) }
    val limitLan by localized { tuning("peer.limitLan", tr("settings_registry.apply_global_limits_to_lan_peers", "Apply global limits to LAN peers"), "peer_class_filter", SettingControl.SWITCH) }
    val pausedPeers by localized { tuning("peer.pausedPeers", tr("settings_registry.paused_peer_list", "Paused peer list"),
        "max_paused_peerlist_size", SettingControl.TEXT) }

    val queueTuning by localized { listOf(preferSeeds, downloadThreshold, uploadThreshold, startupDelay, queueInterval, checkingTarget) }
    val peerTuning by localized { listOf(outgoingAttempts, connectTimeout, idleTimeout, trafficBalance, partialPieces, uploadSlots,
        seedRotation, strictEndGame, groupPieces, requestWindow, wholePiece, runningPeers, pausedPeers,
        incomingRequests, outgoingRequests, pieceSeconds, requestSeconds,
        handshakeSeconds, inactiveSeconds, unchokeSeconds, optimisticSeconds,
        minimumKiB, maximumKiB, bufferFactor, reconnectSeconds, failureLimit,
        portFirst, portLast, dscp, dhtBytes, countOverhead, limitLan) }

    val localPeerExchange by localized { SettingDescriptor(
        "network.localPeerExchange", tr("common.peer_exchange", "Peer exchange"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("PEX", "discovery", tr("settings_registry.peer_addresses", "peer addresses"), "ut_pex")
    ) }

    val localPeerTransports by localized { SettingDescriptor(
        "network.localPeerTransports", tr("settings_registry.peer_transports", "Peer transports"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("TCP", "uTP", "UDP", "incoming", "outgoing", tr("settings_registry.peer_connections", "peer connections"), "encryption", "MSE", "RC4")
    ) }

    val localWebSeedLimit by localized { SettingDescriptor(
        "network.localWebSeedLimit", tr("settings_registry.web_seed_connections", "Web seed connections"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("webseed", tr("settings_registry.web_seeds", "web seeds"), "mirrors", "http", "https", "limit", "connections", "BEP 19")
    ) }

    val localListenPort by localized { SettingDescriptor(
        "network.localListenPort", tr("settings_registry.local_peer_listening_port", "Local peer listening port"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("port", "incoming", "listen", "listening", "socket", "tcp", "nat", "router", "forward", "p2p")
    ) }

    val originalTorrent by localized { SettingDescriptor("downloads.originalTorrent", tr("common.original_torrent_file_after_a_verified_add",
        "Original .torrent file after a verified Add"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("original", "source", "keep", "archive", "delete")) }
    val finishInOrderDefault by localized { SettingDescriptor("downloads.finishInOrderDefault", tr("settings_registry.finish_in_order_on_new_multi_file",
        "Finish in Order on new multi-file Adds"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("order", "episodes", "sequential")) }
    val lowSpaceGuard by localized { SettingDescriptor("downloads.lowSpaceGuard", tr("common.pause_downloads_when_storage_runs_low",
        "Pause downloads when storage runs low"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("storage", "disk", tr("settings_registry.free_space",
            "free space"))) }
    val lowSpaceFloor by localized { SettingDescriptor("downloads.lowSpaceFloor", tr("settings_registry.free_space_to_keep", "Free space to keep"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("storage", "disk", "floor")) }
    val lowSpaceSavedLimits by localized { SettingDescriptor("downloads.lowSpaceSavedLimits", tr("common.pause_downloads_that_would_pass_my_storage",
        "Pause downloads that would pass my storage limits"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("quota", tr("settings_registry.folder_limit",
            "folder limit"))) }
    val dataBudget by localized { SettingDescriptor("downloads.dataBudget", tr("common.pause_transfers_at_a_monthly_data_limit",
        "Pause transfers at a monthly data limit"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "cap", "budget", "mobile")) }
    val dataBudgetLimit by localized { SettingDescriptor("downloads.dataBudgetLimit", tr("settings_registry.monthly_data_limit", "Monthly data limit"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "cap", "budget")) }
    val dataBudgetResetDay by localized { SettingDescriptor("downloads.dataBudgetResetDay", tr("settings_registry.data_limit_reset_day",
        "Data limit reset day"),
        SettingControl.SLIDER, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "month", "billing")) }
    val dataBudgetMeteredOnly by localized { SettingDescriptor("downloads.dataBudgetMeteredOnly", tr("settings_registry.networks_the_data_limit_counts",
        "Networks the data limit counts"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", "mobile", "wifi")) }

    val requireWifi by localized { SettingDescriptor("conditions.requireWifi", tr("common.require_wi_fi", "Require Wi-Fi"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("wifi", "network", "pause")) }
    val requireUnmetered by localized { SettingDescriptor("conditions.requireUnmetered", tr("common.require_an_unmetered_connection",
        "Require an unmetered connection"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", tr("common.mobile_data", "mobile data"), "pause")) }
    val requireCharging by localized { SettingDescriptor("conditions.requireCharging", tr("common.require_charging", "Require charging"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("power", "battery", "pause")) }
    val minimumBattery by localized { SettingDescriptor("conditions.minimumBattery", tr("common.minimum_battery_percent", "Minimum battery percent"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("power", "battery", "pause")) }
    val activityWindow by localized { SettingDescriptor("conditions.activityWindow", tr("settings_registry.weekly_activity_window",
        "Weekly activity window"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("schedule", "hours", "pause")) }
    val speedCalendar by localized { SettingDescriptor("speed.calendar", tr("settings_registry.speed_calendar", "Speed calendar"),
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "schedule", "bandwidth")) }
    val vpnRequired by localized { SettingDescriptor("network.localVpnRequired", tr("common.vpn_required", "VPN required"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY, setOf("vpn", "leak", "network")) }
    val clientColours by localized { SettingDescriptor("display.clientColours", tr("common.show_client_colours", "Show client colours"),
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("colour", "color", "hue", "badge")) }
    val interfaceColours by localized { SettingDescriptor("display.interfaceColours", tr("settings_registry.interface_colours", "Interface colours"),
        SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("colour", "color", "status", "badge", "progress",
            "rate", "piece", "storage", "switch", "slider", "checkbox", "accent", "palette")) }
    val ratioColours by localized { SettingDescriptor("display.ratioColours", tr("settings_registry.colour_ratios", "Colour ratios"),
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("ratio", "colour", "color", "green", "red")) }
    private fun look(id: String, label: String, vararg aliases: String) = SettingDescriptor("display.$id", label,
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, aliases.toSet())
    val clientStripe by localized { look("clientStripe", tr("settings_registry.show_client_colour_stripe", "Show client colour stripe"), "card", "stripe", "band", "client", "colour", "color", "edge") }
    val clientName by localized { look("clientName", tr("settings_registry.show_client_name_and_coloured_dot", "Show client name and coloured dot"), "card", "client", "name", "dot", "label", "colour", "color") }
    val footerColoured by localized { look("footerColoured", tr("settings_registry.coloured_buttons", "Coloured buttons"), "navigation", "footer", "buttons", "colour", "color", "bar") }
    val footerHighlight by localized { look("footerHighlight", tr("settings_registry.highlight_active_button", "Highlight active button"), "navigation", "footer", "selected", "current", "outline", "bar") }
    val namingReminder by localized { look("namingReminder", tr("settings_registry.show_automatic_naming_reminder", "Show automatic naming reminder"), "auto-name", "automatic", "names", "rename",
        "reminder", "confirm", "pencil", "undo") }
    val display by localized { listOf(clientStripe, clientName, footerColoured, footerHighlight, namingReminder) }
    val rollingWarning by localized { SettingDescriptor("downloads.rollingWarning", tr("settings_registry.rolling_data_warning", "Rolling data warning"),
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "usage")) }
    val rollingWarningLimit by localized { SettingDescriptor("downloads.rollingWarningLimit", tr("settings_registry.rolling_data_warning_threshold",
        "Rolling data warning threshold"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "usage")) }
    val rollingWarningDays by localized { SettingDescriptor("downloads.rollingWarningDays", tr("settings_registry.rolling_data_warning_window",
        "Rolling data warning window"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "days")) }
    val rollingWarningMeteredOnly by localized { SettingDescriptor("downloads.rollingWarningMeteredOnly", tr("settings_registry.networks_the_rolling_warning_counts",
        "Networks the rolling warning counts"),
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", "mobile", "wifi")) }
    val rolling by localized { listOf(rollingWarning, rollingWarningLimit, rollingWarningDays, rollingWarningMeteredOnly) }

    /** Finish in Order defaults for one kind of content, in [FinishOrderCategory] order. */
    val finishInOrderKinds: List<SettingDescriptor> by localized { FinishOrderCategory.entries.map { kind ->
        SettingDescriptor("downloads.finishInOrder.${kind.name.lowercase(java.util.Locale.ROOT)}",
            tr("settings_registry.finish_in_order_on_new_adds", "Finish in Order on new Adds · {kindLabel}", kind.label), SettingControl.CHOICE, SettingScope.CLIENT,
            OptionsCategory.DOWNLOADS, setOf("order", "sequential", "category"))
    } }


    /** How many transfers the queue runs at once, in [LocalSlot] order. */
    val queueSlots: List<SettingDescriptor> by localized { listOf("downloads" to tr("common.active_downloads", "Active downloads"), "seeds" to tr("common.active_seeds", "Active seeds"),
        "overall" to tr("common.all_active_transfers", "All active transfers"), "checking" to tr("settings_registry.transfers_checked_at_once", "Transfers checked at once")).map { (id, label) ->
        SettingDescriptor("queue.slots.$id", label, SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING,
            setOf("queue", "slots", "limit", "active"))
    } }
    val storageAndAdd by localized { listOf(originalTorrent, finishInOrderDefault, lowSpaceGuard, lowSpaceFloor, lowSpaceSavedLimits,
        dataBudget, dataBudgetLimit, dataBudgetResetDay, dataBudgetMeteredOnly,
        requireWifi, requireUnmetered, requireCharging, minimumBattery,
        activityWindow) + finishInOrderKinds + rolling }

    /** Download then upload limit for each kind of network, in [LocalNetworkKind] order. */
    val networkSpeed: List<SettingDescriptor> by localized { LocalNetworkKind.entries.flatMap { kind ->
        listOf("download" to tr("common.download", "Download"), "upload" to tr("common.upload", "Upload")).map { (id, direction) ->
            SettingDescriptor("speed.network.${kind.name.lowercase(java.util.Locale.ROOT)}.$id",
                tr("settings_registry.limit", "{direction} limit · {kindLabel}", direction, kind.label), SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING,
                setOf("speed", "bandwidth", "throttle", "network", "wifi", "metered", "vpn"))
        }
    } }

    val descriptors: List<SettingDescriptor> by localized { listOf(
        SettingDescriptor(
            "artwork.automaticLookup", tr("settings_registry.automatically_identify_transfers", "Automatically identify transfers"),
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("metadata", tr("settings_registry.online_lookup", "online lookup"))
        ),
        SettingDescriptor(
            "artwork.showArtwork", tr("common.show_artwork", "Show artwork"),
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("posters", "covers")
        ),
        SettingDescriptor(
            "artwork.downloadArtwork", tr("common.download_artwork", "Download artwork"),
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("images", "posters")
        ),
        language, appTheme, clientColours, interfaceColours, ratioColours, localDownloadLimit, localUploadLimit, localDht, localAnonymousMode, remoteRefresh,
        localCountSlow, localTrackerPolicy, localPeerExchange, localPeerTransports, localWebSeedLimit, localListenPort, vpnRequired, speedCalendar
    ) + display + queueSlots + queueTuning + peerTuning + storageAndAdd + networkSpeed }

    private val byId: Map<String, SettingDescriptor> by localized { descriptors.associateBy { it.id } }

    /** Ordered IDs only. A future page may reference an ID already shown in another page. */
    val pages: List<SettingsPageDefinition> = listOf(
        SettingsPageDefinition(
            OptionsCategory.ARTWORK,
            listOf("artwork.automaticLookup", "artwork.showArtwork", "artwork.downloadArtwork")
        ),
        SettingsPageDefinition(OptionsCategory.SEEDING,
            listOf(localDownloadLimit.id, localUploadLimit.id, localCountSlow.id, speedCalendar.id) + (queueSlots + queueTuning + peerTuning + networkSpeed).map { it.id }),
        SettingsPageDefinition(OptionsCategory.APPEARANCE, listOf(language.id, appTheme.id) + display.map { it.id } + listOf(interfaceColours.id, ratioColours.id, clientColours.id)),
        SettingsPageDefinition(OptionsCategory.PRIVACY, listOf(remoteRefresh.id, localDht.id, localAnonymousMode.id, localTrackerPolicy.id, localPeerExchange.id, localPeerTransports.id, localWebSeedLimit.id, localListenPort.id, vpnRequired.id)),
        SettingsPageDefinition(OptionsCategory.DOWNLOADS, storageAndAdd.map { it.id })
    )

    /** Remote client settings. Their values stay with the exact connected client; see [ClientSetting]. */
    val clientSettings: List<ClientSetting> get() = ClientSettings.all
    private val clientById by localized {
        ClientSettings.all.associate { it.descriptor.id to it.descriptor }.also {
            require(it.size == ClientSettings.all.size) { tr("settings_registry.duplicate_client_setting_ids",
                "Duplicate client setting IDs") }
        }
    }

    fun definition(id: String): SettingDescriptor? = byId[id] ?: clientById[id]

    fun pageSettings(page: SettingsPageDefinition): List<SettingDescriptor> =
        page.settingIds.map { id ->
            requireNotNull(definition(id)) { tr("settings_registry.unknown_setting_reference", "Unknown setting reference: {id}", id) }
        }

    init {
        require(byId.size == descriptors.size) { tr("settings_registry.duplicate_setting_descriptor_ids",
            "Duplicate setting descriptor IDs") }
        require(pages.map { it.category }.distinct().size == pages.size) {
            tr("settings_registry.duplicate_page_definitions_combine_ordered_entries_for",
                "Duplicate page definitions; combine ordered entries for a category")
        }
        pages.forEach { page ->
            require(page.settingIds.distinct().size == page.settingIds.size) {
                tr("settings_registry.duplicate_setting_within_page", "Duplicate setting within page: {category}", page.category)
            }
            pageSettings(page)
        }
        val placed = pages.flatMap { it.settingIds }.toSet()
        require(descriptors.all { it.id in placed }) { tr("settings_registry.unplaced_registered_setting", "Unplaced registered setting") }
        require(descriptors.all { descriptor ->
            pages.any { it.category == descriptor.canonicalHome && descriptor.id in it.settingIds }
        }) { tr("settings_registry.missing_canonical_setting_home", "Missing canonical setting home") }
    }
}
