package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.LocalSearchQuery

/**
 * Words people search for in Options, mapped to the existing screen that
 * already holds that setting or tool. This is an index, not a second settings
 * system: a result only opens an existing, already-authorized route, and never
 * changes a value, a server, a login or an Add target.
 */
internal enum class OptionsShortcut(val title: String, val where: String, private val words: String) {
    SEEDING_RULES("Seeding rules", "Ratio and seeding-time rules · opens Seeding rules",
        "seeding seed ratio share sharing time rule rules stop upload goal"),
    LOCAL_SETTINGS("Device settings", "Speed limits and DHT are in Options; per-transfer download location is in Add · opens Options on this device",
        "speed limit limits bandwidth throttle rate dht peer peers discovery download location place local device storage"),
    ENVIRONMENT_COLOURS("Client colours", "Show or hide them, and the Local colour, in Appearance; each remote client has its own in Connections",
        "colour colours color colors palette client clients environment environments identity combined all"),
    MEDIA("Artwork & media info", "Online lookup consent, providers, artwork downloads and cache · opens Artwork & info",
        "artwork art poster cover image picture media metadata info identify identification match provider providers tmdb key tvmaze musicbrainz lookup online cache consent rule rules future category categories automatic wikidata"),
    NAMES("Names", "Display names (aliases) for transfers · opens Names",
        "name names rename alias aliases title titles display label"),
    BACKUP("Inventory backup", "Export a list of this remote client's transfers · opens Inventory backup",
        "backup export snapshot inventory save list"),
    INSPECT_BACKUP("Inspect backup", "Review a saved inventory backup · opens Inspect backup",
        "inspect import restore open backup snapshot review"),
    PRIVACY("Privacy & authentication", "Lock and hide transfer names · shown at the end of this Options panel",
        "privacy private lock unlock pin password biometric fingerprint hide screenshot recents authentication secure");

    companion object {
        fun search(rawQuery: String): List<OptionsShortcut> =
            rankedOptions(entries, rawQuery, { it.title }, { it.words }, { it.where })
    }
}

internal fun optionsWordsMatch(title: String, words: String, rawQuery: String): Boolean {
    val query = LocalSearchQuery(rawQuery, LocalSearchQuery.Domain.OPTIONS)
    return !query.isBlank && query.cost(title, words) != null
}

/** Keep existing index order for equal relevance and return each scoped route once. */
private fun <T> rankedOptions(
    entries: List<T>,
    rawQuery: String,
    title: (T) -> String,
    aliases: (T) -> String,
    description: (T) -> String
): List<T> {
    val query = LocalSearchQuery(rawQuery, LocalSearchQuery.Domain.OPTIONS)
    if (query.isBlank) return emptyList()
    return entries.mapNotNull { entry ->
        val label = title(entry)
        val words = aliases(entry)
        val byTitle = query.cost(label)
        val rank = when {
            byTitle == 0 -> 0
            byTitle == 1 -> 1
            query.matchesAlias(words) -> 2
            byTitle == 2 -> 3
            else -> query.cost(label, words)?.let { 4 + it }
                ?: query.cost(label, words, description(entry))?.let { 1_024 + it }
        }
        rank?.let { entry to it }
    }.sortedBy { it.second }.map { it.first }
}

/**
 * The same index for Local options: each entry names a panel or tool that already exists on the
 * local screen. A result opens that tool or scrolls to that panel; it never changes a value, starts
 * an engine command or picks a Place.
 */
internal enum class LocalOptionsShortcut(val title: String, val where: String, private val words: String) {
    CONNECTIONS("Clients & connections", "Manage device and remote client connections · opens Connections",
        "clients client connections connection server remote local account accounts login endpoint profile profiles password authentication"),
    REMOTE_INVENTORY_REFRESH(SettingsRegistry.remoteRefresh.label, "Foreground inventory reads · in Privacy & network",
        SettingsRegistry.remoteRefresh.searchAliases.joinToString(" ")),
    COMMAND_HISTORY("Command history", "What Chunks asked each client to do, and changes seen there · in Privacy & network",
        "command commands history audit log record action actions activity requested confirmed clear export changes seen observed inferred outside elsewhere other app removed"),
    REMOTE_CLIENT_SETTINGS("Remote client settings",
        "Bandwidth, speed schedule, queue, seeding limits, network and download defaults of a verified remote client · opens the connected client's settings, or Connections",
        "remote client server settings setting native bandwidth speed limit limits queue queueing active slots checking " +
            "schedule scheduling scheduler days alternate alternative alt-speed-time-day scheduler_days " +
            "seeding seed ratio time idle network dht pex lsd peer peers connections port forwarding upnp preallocate " +
            "reserve disk paused partial suffix cache memory io threads hashing open files file pool " +
            "transmission qbittorrent deluge rtorrent aria2 biglybt"),
    SERVER_PLACES("Remote folders & destinations", "Folders on the authenticated remote client · opens Remote places",
        "remote client connection server place places folder folders directory directories destination path save"),
    SERVER_ORGANIZE("Remote collections", "Organize transfers on the authenticated remote client · opens Organize",
        "remote client connection server collection collections organize organizing grouping groups"),
    SERVER_NAMES("Remote transfer names", "Edit display aliases on the authenticated remote client · opens Names",
        "remote client connection server alias aliases name names rename title"),
    SERVER_BACKUP("Remote inventory backup", "Export the authenticated remote inventory · opens Inventory backup",
        "remote client connection server snapshot backup export inventory"),
    SPEED_LIMITS("Speed limits", "Download and upload limits for this device · in Options",
        "speed limit limits bandwidth throttle rate download upload kib mib unlimited schedule calendar alternate overnight timezone override low traffic network mobile data cellular metered wifi vpn"),
    QUEUE_ACTIVITY("Queue activity", "Native limits and observed activity on this device · in Seeding & limits",
        "local device queue queueing downloads seeding checking slots active limits automatic management slow transfers exemptions queue next prefer seeds priority thresholds inactivity delay queue interval reassessment checking memory disk read file checking blocks recheck"),
    CONNECTION_PRESET("Connection preset", "Connection preset for this device · in Seeding & limits",
        "connection connections peers peer slots unchoke upload slots preset tuning tune optimize battery performance connection attempts speed timeout idle mixed mode balance TCP uTP partial pieces fixed rate based choking seed rotation round robin fastest upload anti leech block request window whole pieces grouping extent affinity strict end game duplicate requests known peers running paused peer list memory"),
    DHT(SettingsRegistry.localDht.label, "Find peers without trackers · in Options",
        SettingsRegistry.localDht.searchAliases.joinToString(" ")),
    CLIPBOARD_PREFILL("Clipboard prefill", "Fill an empty Add source from the clipboard · in Options",
        "clipboard copied copy paste magnet link links prefill auto fill empty source privacy"),
    PEER_BLOCKLIST("Peer blocklist", "Refuse peers listed in a file you choose · in Privacy & network",
        "blocklist block list ban banned ip filter ipfilter peers peer p2p dat emule level1 range ranges"),
    PEER_PROXY("Peer proxy", "SOCKS5 or HTTP proxy for peers and trackers on this device · in Privacy & network",
        "proxy socks socks5 http connect vpn tunnel route routing peers peer tracker trackers anonymous ip hide"),
    VPN_REQUIRED("VPN required", "Hold this device's transfers unless they can use a VPN · in Privacy & network",
        "vpn required kill switch killswitch bind interface tunnel wireguard openvpn leak hold wait network"),
    PEER_EXCHANGE(SettingsRegistry.localPeerExchange.label, "Block PEX at engine start · in Privacy & network",
        SettingsRegistry.localPeerExchange.searchAliases.joinToString(" ")),
    PEER_TRANSPORTS(SettingsRegistry.localPeerTransports.label, "Choose TCP and uTP directions · in Privacy & network",
        SettingsRegistry.localPeerTransports.searchAliases.joinToString(" ")),
    WEB_SEED_LIMIT(SettingsRegistry.localWebSeedLimit.label, "Limit web mirrors per transfer · in Privacy & network",
        SettingsRegistry.localWebSeedLimit.searchAliases.joinToString(" ")),
    TRACKER_POLICY(SettingsRegistry.localTrackerPolicy.label, "Choose tracker tiers and UDP preference · in Privacy & network",
        SettingsRegistry.localTrackerPolicy.searchAliases.joinToString(" ")),
    ANONYMOUS_MODE(SettingsRegistry.localAnonymousMode.label, "Send less identifying detail to peers and public trackers · in Privacy & network",
        SettingsRegistry.localAnonymousMode.searchAliases.joinToString(" ")),
    PEER_LISTEN_PORT(SettingsRegistry.localListenPort.label, "Set the next Local session port · in Privacy & network",
        SettingsRegistry.localListenPort.searchAliases.joinToString(" ")),
    DOWNLOAD_SIGNINS("Download sign-ins", "Token or cookie for sites whose torrent links need sign-in · in Privacy & network",
        "sign in signin login log account cookie token header authorization api key private tracker passkey download link"),
    DOWNLOAD_LOCATION("Download location", "Where new downloads are saved on this device · in Add",
        "download location place folder storage save path directory downloads"),
    STORAGE_AND_DATA("Storage and data limits", "Low-space pause, monthly data limit and rolling warning · in Downloads & storage",
        "storage space free low pause data limit monthly rolling warning cap quota metered reset day"),
    FINISH_IN_ORDER("Finish in Order default", "Choose it while adding a multi-file download · opens Add",
        "finish order sequential in-order default new adds episodes videos audio books comics"),
    TRANSFER_CONDITIONS("Transfer conditions", "Local transfer pause rules · in Downloads & storage",
        "pause policy network power battery charging wifi wi-fi metered unmetered local conditions"),
    SEEDING_RULES("Seeding rules", "Ratio and seeding-time rules · opens Seeding rules",
        "seeding seed ratio share sharing time rule rules stop upload goal"),
    MEDIA("Artwork & media info", "Online lookup consent, providers, artwork downloads and cache · opens Artwork & info",
        "artwork art poster cover image picture media metadata info identify identification match provider providers tmdb key tvmaze musicbrainz lookup online cache consent similar rule rules future category categories automatic wikidata"),
    PRIVACY("Privacy & authentication", "Lock and hide transfer names · in Options",
        "privacy private lock unlock pin password biometric fingerprint hide screenshot recents authentication secure"),
    SNAPSHOT_RESTORE("Restore from a snapshot", "Compare a saved device snapshot and review a stopped restore · in Options",
        "snapshot restore backup import compare recover"),
    CREATE_TORRENT("Create a torrent", "Make a .torrent from files on this device · opens Create",
        "create make new torrent metainfo share publish"),
    AUTOMATIC_ARCHIVES("Automatic archive extraction", "On this device · in Downloads & storage",
        "auto archives extract extraction unpack rar early completed before finishes torrent"),
    SWARM_COMPARISON("Stopped swarm comparison", "Find matching files on this device · in Downloads & storage",
        "local swarm merge merging compare stopped sources piece recovery matching hashes donor files"),
    DOWNLOAD_EXPORT_RECEIPTS("Downloads export receipts", "Review and verify a saved export · in Downloads & storage",
        "download downloads export save publication archive receipt receipts recovery verify"),
    DISCOVER("Discover", "Enable Discovery and read RSS or Atom feeds; results open in Add · in Downloads & storage",
        "discover discovery rss atom feed feeds subscribe subscription subscriptions search indexer find new releases"),
    AUTOMATION("Completion rules", "Review Local completion notices and session history · in Automation",
        "automation completion notify notification when if then rule history dry run deliver delivery every download server"),
    WATCHED_FOLDER("Watched folder", "Scan a folder for .torrent files to review in Add · in Downloads & storage",
        "watched watch folder directory scan torrent files intake"),
    ZIP_REVIEW("Review ZIP archives", "Inspect and extract downloaded ZIP files · opens ZIP review",
        "zip archive archives extract unzip unpack compressed"),
    DEVICE_PREFERENCES("Device preferences", "Export, compare or reset this device's settings · in About Chunks",
        "preferences settings setting export import backup copy move transfer migrate phone compare default defaults reset restore changed"),
    EXPORTS("Snapshots and exports", "Inventory snapshot, health export and magnet links · in Advanced tools",
        "snapshot export backup inventory health report magnet magnets links copy list"),
    ORIGINAL_TORRENT_FILES("Original .torrent files", "Keep, archive or delete opened .torrent files after Add · in Downloads & storage",
        "original source torrent file files document keep archive delete opened shared open with after add"),
    COLLECTION_NAMES("Collection names", "Rename or remove collection names · in Options",
        "collection collections group groups name names rename label"),
    APP_THEME(SettingsRegistry.appTheme.label, "Dark, light or follow system · in Appearance",
        SettingsRegistry.appTheme.searchAliases.joinToString(" ")),
    CLIENT_COLOURS("Client colours", "Show or hide client colours · in Appearance",
        "client colour colours color colors environment"),
    INTERFACE_COLOURS("Colours", "Status, progress, rate, ratio and other colours · in Appearance",
        (SettingsRegistry.interfaceColours.searchAliases + SettingsRegistry.ratioColours.searchAliases).joinToString(" ")),
    TRANSFER_NAMES("Transfer names", "Review list names for transfers on this device · in Appearance",
        "transfer alias aliases name names rename title clean cleanup tidy display list label identified");

    companion object {
        // Search exact native names without initializing JNI or changing ordinary fuzzy rankings.
        fun search(rawQuery: String): List<LocalOptionsSearchResult> {
            val key = rawQuery.trim()
            if (key.isEmpty()) return emptyList()
            val deviceSettings = findNamed(SettingsRegistry.descriptors, key) { it }
                .groupBy { it.shortcut }
            val ranked = (rankedOptions(entries, rawQuery, { it.title }, { it.words }, { it.where }) +
                deviceSettings.keys).distinct()
            val clientSettings = ClientSettings.find(key)
            val withClient = when {
                NativeSettingSearch.knows(key) -> listOf(REMOTE_CLIENT_SETTINGS) + (ranked - REMOTE_CLIENT_SETTINGS)
                REMOTE_CLIENT_SETTINGS !in ranked && clientSettings.isNotEmpty() -> ranked + REMOTE_CLIENT_SETTINGS
                else -> ranked
            }
            val localNativeRoute = if ('_' in key) localNativeRoute(key) else null
            val routes = if (localNativeRoute == null) withClient else listOf(localNativeRoute) + (withClient - localNativeRoute)
            return routes.map { shortcut ->
                val labels = if (shortcut == REMOTE_CLIENT_SETTINGS) {
                    clientSettings.map { it.section.title + ": " + it.descriptor.label }
                } else {
                    deviceSettings[shortcut].orEmpty().mapNotNull { it.label.takeUnless { label -> label == shortcut.title } }
                }
                LocalOptionsSearchResult(shortcut, labels)
            }
        }

        private fun localNativeRoute(key: String): LocalOptionsShortcut? {
            fun matches(field: SettingDescriptor) = field.searchAliases.any { it.equals(key, ignoreCase = true) }
            return when {
                matches(SettingsRegistry.localCountSlow) || SettingsRegistry.queueTuning.any(::matches) -> QUEUE_ACTIVITY
                SettingsRegistry.peerTuning.any(::matches) -> CONNECTION_PRESET
                else -> null
            }
        }
    }
}

/** A route plus the existing settings that matched under that route. */
internal data class LocalOptionsSearchResult(val shortcut: LocalOptionsShortcut, val settingLabels: List<String>)
