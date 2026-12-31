package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.l10n.tr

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
    val all: List<ClientSetting> by localized {
        Client.entries.filter { it != Client.LOCAL_QUEUE }.flatMap { section ->
            NativeSettingSearch.settings(section).map { setting ->
                val key = setting.key
                ClientSetting(section, key, SettingDescriptor("client.${identifier(section.wire)}.${identifier(key)}",
                    setting.label, PortableNativeSettings.control(section, key),
                    if (section.wire.endsWith("-transfer")) SettingScope.TRANSFER else SettingScope.CLIENT,
                    OptionsCategory.CONNECTIONS, setting.nativeNames))
            }
        }
    }

    private fun identifier(name: String) = name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        .mapIndexed { at, part -> if (at == 0) part.replaceFirstChar(Char::lowercase) else part.replaceFirstChar(Char::uppercase) }
        .joinToString("")

    /** What to look for on the client that Options opens, or null when [query] does not name one of its settings. */
    fun destination(query: String): String? = query.trim().take(80)
        .takeIf { it.isNotEmpty() && (NativeSettingSearch.knows(it) || find(it).isNotEmpty()) }

    private val names by localized { SettingsNameIndex(all) { it.descriptor } }

    fun find(query: String): List<ClientSetting> = names.find(query)
}

/** A presentation index for fixed device or client setting descriptors. */
internal class SettingsNameIndex<T>(settings: List<T>, descriptor: (T) -> SettingDescriptor) {
    private class Entry<T>(val setting: T, val name: String, val aliases: Set<String>) {
        val words = name.split(' ')
    }

    private val entries = settings.map { setting ->
        val definition = descriptor(setting)
        Entry(setting, plainSettingSearch(definition.label), definition.searchAliases.mapTo(HashSet(), ::plainSettingSearch))
    }

    /** Exact names and aliases first, then phrase and word-prefix matches, in original order within each group. */
    fun find(query: String): List<T> {
        val phrase = plainSettingSearch(query)
        if (phrase.length < 3) return emptyList()
        val words = phrase.split(' ')
        val exact = mutableListOf<T>()
        val partial = mutableListOf<T>()
        val prefixes = mutableListOf<T>()
        for (entry in entries) {
            when {
                entry.name == phrase || phrase in entry.aliases -> exact.add(entry.setting)
                phrase in entry.name -> partial.add(entry.setting)
                words.all { word -> entry.words.any { it.startsWith(word) } } -> prefixes.add(entry.setting)
            }
        }
        return buildList(exact.size + partial.size + prefixes.size) {
            addAll(exact)
            addAll(partial)
            addAll(prefixes)
        }
    }
}

/** O150: the Options route that shows a registered device setting. */
internal val SettingDescriptor.shortcut: LocalOptionsShortcut get() = when (this) {
    SettingsRegistry.appTheme -> LocalOptionsShortcut.APP_THEME
    SettingsRegistry.language -> LocalOptionsShortcut.LANGUAGE
    SettingsRegistry.clientColours -> LocalOptionsShortcut.CLIENT_COLOURS
    SettingsRegistry.clientStripe, SettingsRegistry.clientName -> LocalOptionsShortcut.TRANSFER_CARDS
    SettingsRegistry.footerColoured, SettingsRegistry.footerHighlight -> LocalOptionsShortcut.NAVIGATION_FOOTER
    SettingsRegistry.namingReminder -> LocalOptionsShortcut.TRANSFER_NAMES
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
