package io.github.gamesbyian.chunks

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
            "Setting IDs must be stable dotted identifiers: $id"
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
    val appTheme = SettingDescriptor(
        "display.appTheme", "App theme", SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.APPEARANCE,
        setOf("theme", "dark", "light", "night", "day", "mode", "system", "appearance", "background", "colour", "color")
    )

    val localTrackerPolicy = SettingDescriptor(
        "network.localTrackerPolicy", "Tracker announces",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("tracker", "trackers", "announce", "announces", "tier", "tiers", "udp", "preference", "fallback", "dht",
            "read-only", "lookups", "obscure", "privacy", "bootstrap", "nodes")
    )

    val localCountSlow = SettingDescriptor(
        "queue.localCountSlow", "Slow transfers",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.SEEDING,
        setOf("slow", "automatic", "slots", "exemptions", "queue next", "dont_count_slow_torrents")
    )

    val localDownloadLimit = SettingDescriptor("speed.localDownload", "Download limit",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "bandwidth", "throttle"))
    val localUploadLimit = SettingDescriptor("speed.localUpload", "Upload limit",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "bandwidth", "throttle"))
    val localDht = SettingDescriptor("network.localDht", "DHT peer discovery",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("dht", "peer", "peers", "discovery", "trackerless", "magnet", "distributed", "hash", "table"))
    val localAnonymousMode = SettingDescriptor("network.localAnonymousMode", "Anonymous mode",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("anonymous", "anonymity", "identity", "identify", "fingerprint", "user", "agent", "useragent", "client",
            "version", "hide", "privacy", "peer", "id", "tracker"))
    val remoteRefresh = SettingDescriptor("network.remoteRefresh", "Remote transfer refresh",
        SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.PRIVACY,
        setOf("remote", "foreground", "inventory", "refresh", "polling", "update", "interval", "adaptive", "manual",
            "automatic", "reconnect", "list"))

    private fun tuning(id: String, label: String, nativeKey: String, control: SettingControl) =
        SettingDescriptor(id, label, control, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf(nativeKey))

    val preferSeeds = tuning("queue.preferSeeds", "Seed priority",
        "auto_manage_prefer_seeds", SettingControl.CHOICE)
    val downloadThreshold = tuning("queue.downloadThreshold", "Slow download threshold (B/s)",
        "inactive_down_rate", SettingControl.TEXT)
    val uploadThreshold = tuning("queue.uploadThreshold", "Slow upload threshold (B/s)",
        "inactive_up_rate", SettingControl.TEXT)
    val startupDelay = tuning("queue.startupDelay", "Inactivity delay (seconds)",
        "auto_manage_startup", SettingControl.TEXT)
    val queueInterval = tuning("queue.queueInterval", "Queue interval (seconds)",
        "auto_manage_interval", SettingControl.TEXT)
    val checkingTarget = tuning("queue.checkingTarget", "File checking target (blocks)",
        "checking_mem_usage", SettingControl.TEXT)
    val outgoingAttempts = tuning("peer.outgoingAttempts", "Outgoing attempts per second",
        "connection_speed", SettingControl.TEXT)
    val connectTimeout = tuning("peer.connectTimeout", "Connect timeout (seconds)",
        "peer_connect_timeout", SettingControl.TEXT)
    val idleTimeout = tuning("peer.idleTimeout", "Idle peer timeout (seconds)",
        "peer_timeout", SettingControl.TEXT)
    val trafficBalance = tuning("peer.trafficBalance", "Mixed TCP and uTP traffic",
        "mixed_mode_algorithm", SettingControl.CHOICE)
    val partialPieces = tuning("peer.partialPieces", "Prefer partial pieces",
        "prioritize_partial_pieces", SettingControl.CHOICE)
    val uploadSlots = tuning("peer.uploadSlots", "Upload slot policy",
        "choking_algorithm", SettingControl.CHOICE)
    val seedRotation = tuning("peer.seedRotation", "Seeding preference",
        "seed_choking_algorithm", SettingControl.CHOICE)
    val strictEndGame = tuning("peer.strictEndGame", "Strict end game",
        "strict_end_game_mode", SettingControl.CHOICE)
    val groupPieces = tuning("peer.groupPieces", "Group nearby pieces",
        "piece_extent_affinity", SettingControl.CHOICE)
    val requestWindow = tuning("peer.requestWindow", "Request window (seconds)",
        "request_queue_time", SettingControl.TEXT)
    val wholePiece = tuning("peer.wholePiece", "Whole piece threshold (seconds)",
        "whole_pieces_threshold", SettingControl.TEXT)
    val runningPeers = tuning("peer.runningPeers", "Running peer list",
        "max_peerlist_size", SettingControl.TEXT)
    val incomingRequests = tuning("peer.incomingRequests", "Upload requests per peer",
        "max_allowed_in_request_queue", SettingControl.TEXT)
    val outgoingRequests = tuning("peer.outgoingRequests", "Download requests per peer",
        "max_out_request_queue", SettingControl.TEXT)
    val pieceSeconds = tuning("peer.pieceSeconds", "Piece stall timeout (s)",
        "piece_timeout", SettingControl.TEXT)
    val requestSeconds = tuning("peer.requestSeconds", "Block request timeout cap (s)",
        "request_timeout", SettingControl.TEXT)
    val handshakeSeconds = tuning("peer.handshakeSeconds", "Handshake timeout (s)",
        "handshake_timeout", SettingControl.TEXT)
    val inactiveSeconds = tuning("peer.inactiveSeconds", "Mutual inactivity timeout (s)",
        "inactivity_timeout", SettingControl.TEXT)
    val unchokeSeconds = tuning("peer.unchokeSeconds", "Upload slot review interval (s)",
        "unchoke_interval", SettingControl.TEXT)
    val optimisticSeconds = tuning("peer.optimisticSeconds", "Optimistic unchoke interval (s)",
        "optimistic_unchoke_interval", SettingControl.TEXT)
    val minimumKiB = tuning("peer.minimumKiB", "Minimum upload buffer target (KiB)",
        "send_buffer_low_watermark", SettingControl.TEXT)
    val maximumKiB = tuning("peer.maximumKiB", "Maximum upload buffer target (KiB)",
        "send_buffer_watermark", SettingControl.TEXT)
    val bufferFactor = tuning("peer.bufferFactor", "Recent upload rate factor (%)",
        "send_buffer_watermark_factor", SettingControl.TEXT)
    val reconnectSeconds = tuning("peer.reconnectSeconds", "Peer reconnect delay (s)",
        "min_reconnect_time", SettingControl.TEXT)
    val failureLimit = tuning("peer.failureLimit", "Peer failure limit",
        "max_failcount", SettingControl.TEXT)
    val portFirst = tuning("peer.portFirst", "First outgoing TCP port", "outgoing_port", SettingControl.TEXT)
    val portLast = tuning("peer.portLast", "Last outgoing TCP port", "num_outgoing_ports", SettingControl.TEXT)
    val dscp = tuning("peer.dscp", "Peer DSCP", "peer_dscp", SettingControl.TEXT)
    val dhtBytes = tuning("peer.dhtBytes", "DHT upload limit (bytes/s)", "dht_upload_rate_limit", SettingControl.TEXT)
    val countOverhead = tuning("peer.countOverhead", "Include estimated TCP/IP overhead", "rate_limit_ip_overhead", SettingControl.SWITCH)
    val limitLan = tuning("peer.limitLan", "Apply global limits to LAN peers", "peer_class_filter", SettingControl.SWITCH)
    val pausedPeers = tuning("peer.pausedPeers", "Paused peer list",
        "max_paused_peerlist_size", SettingControl.TEXT)

    val queueTuning = listOf(preferSeeds, downloadThreshold, uploadThreshold, startupDelay, queueInterval, checkingTarget)
    val peerTuning = listOf(outgoingAttempts, connectTimeout, idleTimeout, trafficBalance, partialPieces, uploadSlots,
        seedRotation, strictEndGame, groupPieces, requestWindow, wholePiece, runningPeers, pausedPeers,
        incomingRequests, outgoingRequests, pieceSeconds, requestSeconds,
        handshakeSeconds, inactiveSeconds, unchokeSeconds, optimisticSeconds,
        minimumKiB, maximumKiB, bufferFactor, reconnectSeconds, failureLimit,
        portFirst, portLast, dscp, dhtBytes, countOverhead, limitLan)

    val localPeerExchange = SettingDescriptor(
        "network.localPeerExchange", "Peer exchange",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("PEX", "discovery", "peer addresses", "ut_pex")
    )

    val localPeerTransports = SettingDescriptor(
        "network.localPeerTransports", "Peer transports",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("TCP", "uTP", "UDP", "incoming", "outgoing", "peer connections", "encryption", "MSE", "RC4")
    )

    val localWebSeedLimit = SettingDescriptor(
        "network.localWebSeedLimit", "Web seed connections",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("webseed", "web seeds", "mirrors", "http", "https", "limit", "connections", "BEP 19")
    )

    val localListenPort = SettingDescriptor(
        "network.localListenPort", "Local peer listening port",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.PRIVACY,
        setOf("port", "incoming", "listen", "listening", "socket", "tcp", "nat", "router", "forward", "p2p")
    )

    val originalTorrent = SettingDescriptor("downloads.originalTorrent", "Original .torrent file after a verified Add",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("original", "source", "keep", "archive", "delete"))
    val finishInOrderDefault = SettingDescriptor("downloads.finishInOrderDefault", "Finish in Order on new multi-file Adds",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("order", "episodes", "sequential"))
    val lowSpaceGuard = SettingDescriptor("downloads.lowSpaceGuard", "Pause downloads when storage runs low",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("storage", "disk", "free space"))
    val lowSpaceFloor = SettingDescriptor("downloads.lowSpaceFloor", "Free space to keep",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("storage", "disk", "floor"))
    val lowSpaceSavedLimits = SettingDescriptor("downloads.lowSpaceSavedLimits", "Pause downloads that would pass my storage limits",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("quota", "folder limit"))
    val dataBudget = SettingDescriptor("downloads.dataBudget", "Pause transfers at a monthly data limit",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "cap", "budget", "mobile"))
    val dataBudgetLimit = SettingDescriptor("downloads.dataBudgetLimit", "Monthly data limit",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "cap", "budget"))
    val dataBudgetResetDay = SettingDescriptor("downloads.dataBudgetResetDay", "Data limit reset day",
        SettingControl.SLIDER, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "month", "billing"))
    val dataBudgetMeteredOnly = SettingDescriptor("downloads.dataBudgetMeteredOnly", "Networks the data limit counts",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", "mobile", "wifi"))

    val requireWifi = SettingDescriptor("conditions.requireWifi", "Require Wi-Fi",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("wifi", "network", "pause"))
    val requireUnmetered = SettingDescriptor("conditions.requireUnmetered", "Require an unmetered connection",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", "mobile data", "pause"))
    val requireCharging = SettingDescriptor("conditions.requireCharging", "Require charging",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("power", "battery", "pause"))
    val minimumBattery = SettingDescriptor("conditions.minimumBattery", "Minimum battery percent",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("power", "battery", "pause"))
    val activityWindow = SettingDescriptor("conditions.activityWindow", "Weekly activity window",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("schedule", "hours", "pause"))
    val speedCalendar = SettingDescriptor("speed.calendar", "Speed calendar",
        SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING, setOf("speed", "schedule", "bandwidth"))
    val vpnRequired = SettingDescriptor("network.localVpnRequired", "VPN required",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.PRIVACY, setOf("vpn", "leak", "network"))
    val clientColours = SettingDescriptor("display.clientColours", "Show client colours",
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("colour", "color", "hue", "badge"))
    val interfaceColours = SettingDescriptor("display.interfaceColours", "Interface colours",
        SettingControl.CHOICE, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("colour", "color", "status", "badge", "progress",
            "rate", "piece", "storage", "switch", "slider", "checkbox", "accent", "palette"))
    val ratioColours = SettingDescriptor("display.ratioColours", "Colour ratios",
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, setOf("ratio", "colour", "color", "green", "red"))
    private fun look(id: String, label: String, vararg aliases: String) = SettingDescriptor("display.$id", label,
        SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.APPEARANCE, aliases.toSet())
    val clientStripe = look("clientStripe", "Show client colour stripe", "card", "stripe", "band", "client", "colour", "color", "edge")
    val clientName = look("clientName", "Show client name and coloured dot", "card", "client", "name", "dot", "label", "colour", "color")
    val footerColoured = look("footerColoured", "Coloured buttons", "navigation", "footer", "buttons", "colour", "color", "bar")
    val footerHighlight = look("footerHighlight", "Highlight active button", "navigation", "footer", "selected", "current", "outline", "bar")
    val namingReminder = look("namingReminder", "Show automatic naming reminder", "auto-name", "automatic", "names", "rename",
        "reminder", "confirm", "pencil", "undo")
    val display = listOf(clientStripe, clientName, footerColoured, footerHighlight, namingReminder)
    val rollingWarning = SettingDescriptor("downloads.rollingWarning", "Rolling data warning",
        SettingControl.SWITCH, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "usage"))
    val rollingWarningLimit = SettingDescriptor("downloads.rollingWarningLimit", "Rolling data warning threshold",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "usage"))
    val rollingWarningDays = SettingDescriptor("downloads.rollingWarningDays", "Rolling data warning window",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("data", "warning", "days"))
    val rollingWarningMeteredOnly = SettingDescriptor("downloads.rollingWarningMeteredOnly", "Networks the rolling warning counts",
        SettingControl.CHOICE, SettingScope.CLIENT, OptionsCategory.DOWNLOADS, setOf("metered", "mobile", "wifi"))
    val rolling = listOf(rollingWarning, rollingWarningLimit, rollingWarningDays, rollingWarningMeteredOnly)

    /** Finish in Order defaults for one kind of content, in [FinishOrderCategory] order. */
    val finishInOrderKinds: List<SettingDescriptor> = FinishOrderCategory.entries.map { kind ->
        SettingDescriptor("downloads.finishInOrder.${kind.name.lowercase(java.util.Locale.ROOT)}",
            "Finish in Order on new Adds · ${kind.label}", SettingControl.CHOICE, SettingScope.CLIENT,
            OptionsCategory.DOWNLOADS, setOf("order", "sequential", "category"))
    }

    /** How many transfers the queue runs at once, in [LocalSlot] order. */
    val queueSlots: List<SettingDescriptor> = listOf("downloads" to "Active downloads", "seeds" to "Active seeds",
        "overall" to "All active transfers", "checking" to "Transfers checked at once").map { (id, label) ->
        SettingDescriptor("queue.slots.$id", label, SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING,
            setOf("queue", "slots", "limit", "active"))
    }
    val storageAndAdd = listOf(originalTorrent, finishInOrderDefault, lowSpaceGuard, lowSpaceFloor, lowSpaceSavedLimits,
        dataBudget, dataBudgetLimit, dataBudgetResetDay, dataBudgetMeteredOnly,
        requireWifi, requireUnmetered, requireCharging, minimumBattery,
        activityWindow) + finishInOrderKinds + rolling

    /** Download then upload limit for each kind of network, in [LocalNetworkKind] order. */
    val networkSpeed: List<SettingDescriptor> = LocalNetworkKind.entries.flatMap { kind ->
        listOf("Download", "Upload").map { direction ->
            SettingDescriptor("speed.network.${kind.name.lowercase(java.util.Locale.ROOT)}.${direction.lowercase(java.util.Locale.ROOT)}",
                "$direction limit · ${kind.label}", SettingControl.TEXT, SettingScope.CLIENT, OptionsCategory.SEEDING,
                setOf("speed", "bandwidth", "throttle", "network", "wifi", "metered", "vpn"))
        }
    }

    val descriptors: List<SettingDescriptor> = listOf(
        SettingDescriptor(
            "artwork.automaticLookup", "Automatically identify transfers",
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("metadata", "online lookup")
        ),
        SettingDescriptor(
            "artwork.showArtwork", "Show artwork",
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("posters", "covers")
        ),
        SettingDescriptor(
            "artwork.downloadArtwork", "Download artwork",
            SettingControl.SWITCH, SettingScope.GLOBAL, OptionsCategory.ARTWORK,
            setOf("images", "posters")
        ),
        appTheme, clientColours, interfaceColours, ratioColours, localDownloadLimit, localUploadLimit, localDht, localAnonymousMode, remoteRefresh,
        localCountSlow, localTrackerPolicy, localPeerExchange, localPeerTransports, localWebSeedLimit, localListenPort, vpnRequired, speedCalendar
    ) + display + queueSlots + queueTuning + peerTuning + storageAndAdd + networkSpeed

    private val byId: Map<String, SettingDescriptor> = descriptors.associateBy { it.id }

    /** Ordered IDs only. A future page may reference an ID already shown in another page. */
    val pages: List<SettingsPageDefinition> = listOf(
        SettingsPageDefinition(
            OptionsCategory.ARTWORK,
            listOf("artwork.automaticLookup", "artwork.showArtwork", "artwork.downloadArtwork")
        ),
        SettingsPageDefinition(OptionsCategory.SEEDING,
            listOf(localDownloadLimit.id, localUploadLimit.id, localCountSlow.id, speedCalendar.id) + (queueSlots + queueTuning + peerTuning + networkSpeed).map { it.id }),
        SettingsPageDefinition(OptionsCategory.APPEARANCE, listOf(appTheme.id) + display.map { it.id } + listOf(interfaceColours.id, ratioColours.id, clientColours.id)),
        SettingsPageDefinition(OptionsCategory.PRIVACY, listOf(remoteRefresh.id, localDht.id, localAnonymousMode.id, localTrackerPolicy.id, localPeerExchange.id, localPeerTransports.id, localWebSeedLimit.id, localListenPort.id, vpnRequired.id)),
        SettingsPageDefinition(OptionsCategory.DOWNLOADS, storageAndAdd.map { it.id })
    )

    /** Remote client settings. Their values stay with the exact connected client; see [ClientSetting]. */
    val clientSettings: List<ClientSetting> get() = ClientSettings.all
    private val clientById by lazy {
        ClientSettings.all.associate { it.descriptor.id to it.descriptor }.also {
            require(it.size == ClientSettings.all.size) { "Duplicate client setting IDs" }
        }
    }

    fun definition(id: String): SettingDescriptor? = byId[id] ?: clientById[id]

    fun pageSettings(page: SettingsPageDefinition): List<SettingDescriptor> =
        page.settingIds.map { id ->
            requireNotNull(definition(id)) { "Unknown setting reference: $id" }
        }

    init {
        require(byId.size == descriptors.size) { "Duplicate setting descriptor IDs" }
        require(pages.map { it.category }.distinct().size == pages.size) {
            "Duplicate page definitions; combine ordered entries for a category"
        }
        pages.forEach { page ->
            require(page.settingIds.distinct().size == page.settingIds.size) {
                "Duplicate setting within page: ${page.category}"
            }
            pageSettings(page)
        }
        val placed = pages.flatMap { it.settingIds }.toSet()
        require(descriptors.all { it.id in placed }) { "Unplaced registered setting" }
        require(descriptors.all { descriptor ->
            pages.any { it.category == descriptor.canonicalHome && descriptor.id in it.settingIds }
        }) { "Missing canonical setting home" }
    }
}
