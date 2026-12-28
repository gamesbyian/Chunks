package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client

/**
 * O150: one registered setting of a remote client, bound to the typed definition its editor, comparison and settings
 * file already use. Like a device setting it has a stable ID and one home, and it keeps no value of its own: [value]
 * comes from the section's current reading, and only that section's reviewed editor can change it.
 */
internal class ClientSetting(val section: Client, val key: String, val descriptor: SettingDescriptor) {
    fun value(readings: Map<Client, Map<String, Long>>): Long? = readings[section]?.get(key)?.takeIf(::accepts)
    fun accepts(value: Long) = PortableNativeSettings.accepts(section, key, value)
    fun describe(value: Long): String? = value.takeIf(::accepts)?.let { PortableNativeSettings.display(section, key, it) }
}

internal object ClientSettings {
    /** Local Device's own queue numbers are device settings. They share the comparison format only. */
    val all: List<ClientSetting> by lazy {
        Client.entries.filter { it != Client.LOCAL_QUEUE }.flatMap { section ->
            NativeSettingSearch.labels(section).map { (key, label) ->
                ClientSetting(section, key, SettingDescriptor("client." + identifier(section.wire) + "." + identifier(key),
                    label.replaceFirstChar(Char::uppercase), PortableNativeSettings.control(section, key),
                    if (section.wire.endsWith("-transfer")) SettingScope.TRANSFER else SettingScope.CLIENT,
                    OptionsCategory.CONNECTIONS, NativeSettingSearch.nativeNames(section, key)))
            }
        }
    }

    private fun identifier(name: String) = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        .mapIndexed { at, part -> if (at == 0) part.replaceFirstChar(Char::lowercase) else part.replaceFirstChar(Char::uppercase) }
        .joinToString("")

    /** What to look for on the client that Options opens, or null when [query] does not name one of its settings. */
    fun destination(query: String): String? = query.trim().take(80)
        .takeIf { it.isNotEmpty() && (NativeSettingSearch.knows(it) || find(it).isNotEmpty()) }

    fun find(query: String): List<ClientSetting> = findNamed(all, query) { it.descriptor }
}

/** Settings whose own name has every word of [query], the whole phrase first. Two letters find nothing. */
internal fun <T> findNamed(settings: List<T>, query: String, descriptor: (T) -> SettingDescriptor): List<T> {
    val phrase = NativeSettingSearch.plain(query)
    if (phrase.length < 3) return emptyList()
    val words = phrase.split(' ')
    return settings.mapNotNull { setting ->
        val name = NativeSettingSearch.plain(descriptor(setting).label)
        val named = name.split(' ')
        when {
            name == phrase || descriptor(setting).searchAliases.any { NativeSettingSearch.plain(it) == phrase } -> setting to 0
            phrase in name -> setting to 1
            words.all { word -> named.any { it.startsWith(word) } } -> setting to 2
            else -> null
        }
    }.sortedBy { it.second }.map { it.first }
}

/** O150: the Options route that shows a registered device setting. */
internal val SettingDescriptor.shortcut: LocalOptionsShortcut get() = when (this) {
    SettingsRegistry.appTheme -> LocalOptionsShortcut.APP_THEME
    SettingsRegistry.clientColours -> LocalOptionsShortcut.CLIENT_COLOURS
    SettingsRegistry.interfaceColours, SettingsRegistry.ratioColours -> LocalOptionsShortcut.INTERFACE_COLOURS
    SettingsRegistry.remoteRefresh -> LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH
    SettingsRegistry.localDht -> LocalOptionsShortcut.DHT
    SettingsRegistry.localAnonymousMode -> LocalOptionsShortcut.ANONYMOUS_MODE
    SettingsRegistry.localTrackerPolicy -> LocalOptionsShortcut.TRACKER_POLICY
    SettingsRegistry.localPeerExchange -> LocalOptionsShortcut.PEER_EXCHANGE
    SettingsRegistry.localPeerTransports -> LocalOptionsShortcut.PEER_TRANSPORTS
    SettingsRegistry.localWebSeedLimit -> LocalOptionsShortcut.WEB_SEED_LIMIT
    SettingsRegistry.localListenPort -> LocalOptionsShortcut.PEER_LISTEN_PORT
    SettingsRegistry.vpnRequired -> LocalOptionsShortcut.VPN_REQUIRED
    SettingsRegistry.originalTorrent -> LocalOptionsShortcut.ORIGINAL_TORRENT_FILES
    SettingsRegistry.localCountSlow -> LocalOptionsShortcut.QUEUE_ACTIVITY
    else -> when {
        id.startsWith("artwork.") -> LocalOptionsShortcut.MEDIA
        id.startsWith("queue.") -> LocalOptionsShortcut.QUEUE_ACTIVITY
        id.startsWith("peer.") -> LocalOptionsShortcut.CONNECTION_PRESET
        id.startsWith("conditions.") -> LocalOptionsShortcut.TRANSFER_CONDITIONS
        id.startsWith("downloads.finishInOrder") -> LocalOptionsShortcut.FINISH_IN_ORDER
        id.startsWith("downloads.") -> LocalOptionsShortcut.STORAGE_AND_DATA
        else -> LocalOptionsShortcut.SPEED_LIMITS
    }
}
