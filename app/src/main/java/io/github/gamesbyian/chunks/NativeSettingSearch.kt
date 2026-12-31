package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.NetworkField
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

internal fun plainSettingSearch(text: String): String = buildString(text.length) {
    var boundary = false
    for (character in text.lowercase()) {
        if (character.isLetterOrDigit()) {
            if (boundary && isNotEmpty()) append(' ')
            append(character)
            boundary = false
        } else {
            boundary = true
        }
    }
}

/**
 * O150: one typed index over the settings a remote client reports. The label, value and section come from the same
 * definitions as its editors. [native] adds the name the client itself uses. Nothing here reads or writes a client.
 */
internal object NativeSettingSearch {
    /** [value] is null for a setting whose section shows it without a comparable number. */
    data class Match(val section: Client, val key: String, val label: String, val value: String?)

    data class Search(val total: Int, val shown: List<Match>)

    private const val MAX_SHOWN = 12

    private val network = mapOf(
        Client.TRANSMISSION_NETWORK to mapOf("dht" to "dht-enabled", "pex" to "pex-enabled", "lsd" to "lpd-enabled",
            "port_forwarding" to "port-forwarding-enabled", "peers_global" to "peer-limit-global",
            "peers_per_torrent" to "peer-limit-per-torrent"),
        Client.QBITTORRENT_NETWORK to mapOf("dht" to "dht", "pex" to "pex", "lsd" to "lsd", "port_forwarding" to "upnp",
            "peers_global" to "max_connec", "peers_per_torrent" to "max_connec_per_torrent",
            "upload_slots_global" to "max_uploads", "upload_slots_per_torrent" to "max_uploads_per_torrent",
            "attempts_per_second" to "connection_speed"),
        Client.DELUGE_NETWORK to mapOf("dht" to "dht", "pex" to "utpex", "lsd" to "lsd", "port_forwarding" to "upnp",
            "peers_global" to "max_connections_global", "peers_per_torrent" to "max_connections_per_torrent",
            "upload_slots_global" to "max_upload_slots_global", "upload_slots_per_torrent" to "max_upload_slots_per_torrent",
            "attempts_per_second" to "max_connections_per_second"),
        Client.RTORRENT_NETWORK to mapOf("pex" to "protocol.pex", "peers_per_torrent" to "throttle.max_peers.normal",
            "normal_minimum" to "throttle.min_peers.normal", "seed_peers" to "throttle.max_peers.seed",
            "seed_minimum" to "throttle.min_peers.seed", "min_upload_slots" to "throttle.min_uploads",
            "min_download_slots" to "throttle.min_downloads", "upload_slots_per_torrent" to "throttle.max_uploads",
            "download_slots_per_torrent" to "throttle.max_downloads", "global_upload_ceiling" to "throttle.max_uploads.global",
            "global_download_ceiling" to "throttle.max_downloads.global"))

    private val native: Map<Client, Map<String, String>> by localized { network + mapOf(
        Client.TRANSMISSION_BANDWIDTH to mapOf("download-policy" to "speed-limit-down-enabled", "upload-policy" to "speed-limit-up-enabled",
            "download-stored" to "speed-limit-down", "upload-stored" to "speed-limit-up", "alternate-download" to "alt-speed-down",
            "alternate-upload" to "alt-speed-up", "alternate-active" to "alt-speed-enabled"),
        Client.QBITTORRENT_BANDWIDTH to mapOf("download-policy" to "dl_limit", "upload-policy" to "up_limit",
            "alternate-download" to "alt_dl_limit", "alternate-upload" to "alt_up_limit"),
        Client.DELUGE_BANDWIDTH to mapOf("download-policy" to "max_download_speed", "upload-policy" to "max_upload_speed"),
        Client.RTORRENT_BANDWIDTH to mapOf("download-policy" to "throttle.global_down.max_rate",
            "upload-policy" to "throttle.global_up.max_rate"),
        Client.TRANSMISSION_QUEUE to mapOf("downloads" to "download-queue-size download-queue-enabled",
            "seeds" to "seed-queue-size seed-queue-enabled", "exempt_slow" to "queue-stalled-enabled",
            "stalled_minutes" to "queue-stalled-minutes"),
        Client.QBITTORRENT_QUEUE to mapOf("downloads" to "max_active_downloads", "seeds" to "max_active_uploads",
            "total" to "max_active_torrents", "queueing" to "queueing_enabled", "checking" to "max_active_checking_torrents",
            "exempt_slow" to "dont_count_slow_torrents", "slow_download" to "slow_torrent_dl_rate_threshold",
            "slow_upload" to "slow_torrent_ul_rate_threshold", "slow_seconds" to "slow_torrent_inactive_timer"),
        Client.DELUGE_QUEUE to mapOf("downloads" to "max_active_downloading", "seeds" to "max_active_seeding",
            "total" to "max_active_limit", "exempt_slow" to "dont_count_slow_torrents"),
        Client.TRANSMISSION_SEEDING to mapOf(PortableSeedingLimits.RATIO to "seedRatioLimit seedRatioLimited",
            PortableSeedingLimits.IDLE to "idle-seeding-limit idle-seeding-limit-enabled"),
        Client.QBITTORRENT_SEEDING to mapOf(PortableSeedingLimits.RATIO to "max_ratio max_ratio_enabled",
            PortableSeedingLimits.TIME to "max_seeding_time max_seeding_time_enabled",
            PortableSeedingLimits.IDLE to "max_inactive_seeding_time max_inactive_seeding_time_enabled"),
        Client.DELUGE_SEEDING to mapOf(PortableSeedingLimits.RATIO to "stop_seed_ratio stop_seed_at_ratio"),
        Client.TRANSMISSION_SCHEDULE to mapOf("enabled" to "alt-speed-time-enabled", "start" to "alt-speed-time-begin",
            "end" to "alt-speed-time-end", "days" to "alt-speed-time-day"),
        Client.QBITTORRENT_SCHEDULE to mapOf("enabled" to "scheduler_enabled", "start" to "schedule_from_hour schedule_from_min",
            "end" to "schedule_to_hour schedule_to_min", "days" to "scheduler_days"),
        Client.TRANSMISSION_DOWNLOADS to mapOf("add_paused" to "start-added-torrents", "partial_suffix" to "rename-partial-files"),
        Client.QBITTORRENT_DOWNLOADS to mapOf("add_paused" to "add_stopped_enabled start_paused_enabled",
            "preallocate" to "preallocate_all", "partial_suffix" to "incomplete_files_ext", "queue_new_first" to "add_to_top_of_queue"),
        Client.DELUGE_DOWNLOADS to mapOf("add_paused" to "add_paused", "preallocate" to "pre_allocate_storage",
            "queue_new_first" to "queue_new_to_top"),
        Client.RTORRENT_DOWNLOADS to mapOf("preallocate" to "system.file.allocate"),
        Client.TRANSMISSION_DISK to mapOf("cache_size" to "cache-size-mb"),
        Client.DELUGE_DISK to mapOf("cache_size" to "cache_size", "cache_expiry" to "cache_expiry"),
        Client.QBITTORRENT_DISK to io.github.gamesbyian.chunks.rpc.QBittorrentClient.diskSettingNames
            .mapKeys { it.key.name.lowercase() },
        Client.RTORRENT_DISK to mapOf("piece_memory_bytes" to "pieces.memory.max", "file_pool" to "network.max_open_files"),
        // Their own names are already the keys.
        Client.ARIA2 to PortableNativeSettings.labels(Client.ARIA2).mapValues { it.key },
        Client.BIGLYBT to PortableNativeSettings.labels(Client.BIGLYBT).mapValues { it.key }) +
        listOf(Client.TRANSMISSION_ADVANCED, Client.QBITTORRENT_ADVANCED, Client.DELUGE_ADVANCED, Client.RTORRENT_ADVANCED)
            .associateWith { section -> PortableNativeSettings.labels(section).mapValues { it.key } } }

    class Setting(
        val section: Client, val key: String, val label: String, val nativeNames: Set<String>, val comparable: Boolean
    ) {
        private val name = plainSettingSearch(label)
        private val aliases = nativeNames.map(::plainSettingSearch)
        val searchText = "$name ${plainSettingSearch(section.title)} ${aliases.joinToString(" ")}"
        fun rank(phrase: String): Int = when {
            phrase in aliases -> 0
            phrase in name -> 1
            else -> 2
        }
    }

    private val networkFields = NetworkField.entries.associateBy { it.name.lowercase() }
    private val index by localized {
        Client.entries.associateWith { section ->
            val portable = PortableNativeSettings.labels(section)
            val networkLabels = if (section in network) native[section].orEmpty().keys.mapNotNull { key ->
                networkFields[key]?.let { key to networkFieldName(it) }
            } else emptyList()
            (portable + networkLabels).map { (key, label) ->
                val names = native[section]?.get(key).orEmpty().split(' ').filter { it.isNotEmpty() }.toSet()
                Setting(section, key, label.replaceFirstChar(Char::uppercase), names, key in portable)
            }
        }
    }
    private val nativeAliases by localized {
        native.values.flatMap { fields -> fields.values.flatMap { names -> names.split(' ') } }.toSet()
    }

    fun settings(section: Client): List<Setting> = index.getValue(section)

    /** Indexed names without a setting behind them. */
    fun unknownKeys(section: Client): Set<String> = native[section].orEmpty().keys - settings(section).map { it.key }.toSet()

    /** Count every match, but format only the rows the current section can show. */
    fun find(readings: Map<Client, Map<String, Long>>, query: String): Search {
        val phrase = plainSettingSearch(query)
        if (phrase.isEmpty()) return Search(0, emptyList())
        val words = phrase.split(' ')
        // Stable priority order: native alias, label, then remaining words.
        val ranked = Array(3) { ArrayList<Setting>(MAX_SHOWN) }
        var total = 0
        for ((section, values) in readings) {
            for (setting in settings(section)) {
                if (setting.comparable && setting.key !in values) continue
                if (!words.all { it in setting.searchText }) continue
                total++
                val matches = ranked[setting.rank(phrase)]
                if (matches.size < MAX_SHOWN) matches.add(setting)
            }
        }
        val shown = ranked.asSequence().flatten().take(MAX_SHOWN).map { setting ->
            val section = setting.section
            val shownValue = if (setting.comparable) readings[section]?.get(setting.key)?.let { observed ->
                PortableNativeSettings.display(section, setting.key, observed)
            } else null
            Match(section, setting.key, setting.label, shownValue)
        }.toList()
        return Search(total, shown)
    }

    /** True for a client's own complete setting name, such as `max_active_downloads` or `alt-speed-down`. */
    fun knows(query: String): Boolean {
        val name = query.trim()
        return name.any { it == '_' || it == '-' || it == '.' } &&
            nativeAliases.any { it.equals(name, ignoreCase = true) }
    }
}

/** What an Options search named, so that the client it opens shows that setting. Never saved, and only a search text. */
internal val LocalRequestedClientSetting = androidx.compose.runtime.compositionLocalOf<androidx.compose.runtime.MutableState<String?>> { mutableStateOf(null) }

/** Search the sections of one client that are loaded now, and go to the section that edits a match. */
@Composable
internal fun NativeSettingSearchField(readings: Map<Client, Map<String, Long>>, current: () -> Boolean, show: (NativeSettingSearch.Match) -> Unit) {
    val requested = LocalRequestedClientSetting.current
    var query by remember { mutableStateOf(requested.value.orEmpty()) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(query, { if (current()) { query = it.take(80); requested.value = null } }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Text(tr("native_setting_search.find_a_setting_on_this_client", "Find a setting on this client")) })
        if (query.isBlank()) return@Column
        val found = remember(readings, query) { NativeSettingSearch.find(readings, query) }
        Text(when {
            found.total == 0 -> tr("native_setting_search.no_loaded_setting_matches_a_section_that",
                "No loaded setting matches. A section that is still loading or not reported is not searched.")
            found.total > found.shown.size -> tr("native_setting_search.showing_of_matches",
                "Showing {shownCount} of {total} matches",
                found.shown.size, found.total)
            else -> tr("native_setting_search.match", "{total} {total, plural, one {match} other {matches}}", found.total)
        }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        found.shown.forEach { match ->
            TextButton(onClick = { if (current()) show(match) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("${match.label} · ${match.value ?: tr("native_setting_search.see_section", "see section")} · ${match.section.title}", Modifier.fillMaxWidth())
            }
        }
    }
}
