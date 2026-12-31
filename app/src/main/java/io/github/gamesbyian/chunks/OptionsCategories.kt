package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.ActiveLanguage
import io.github.gamesbyian.chunks.l10n.localized
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.offset
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentWithReceiverOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Navigation taxonomy only. Preferences remain in their existing single stores. */
internal enum class OptionsCategory(
    private val titleMessage: Message, private val summaryMessage: Message, val fill: Color, val disc: Color, val icon: Int,
    private val synonymsMessage: Message
) {
    CONNECTIONS(message("common.connections", "Connections"), message("options_categories.remote_clients_smart_connect_saved_profiles",
        "Remote clients, Smart Connect, saved profiles"), Color(0xFF653184), Color(0xFFC79BFF),
        R.drawable.chunks_glyph_connections, message("options_categories.clients_clients_connection_connections_server_remote_acc",
            "clients clients connection connections server remote account login endpoint profile password authentication")),
    DOWNLOADS(message("options_categories.downloads_storage", "Downloads & storage"), message("options_categories.save_to_archive_extraction_and_snapshot_recovery",
        "Save to, archive extraction and snapshot recovery"), Color(0xFF765A00), Color(0xFFFFD93D),
        R.drawable.chunks_glyph_storage, message("options_categories.files_place_folder_storage_save_path_directory",
            "files place folder storage save path directory downloads discover rss feed zip extract snapshot restore collection " +
            "original torrent archive keep delete source")),
    SEEDING(message("options_categories.seeding_limits", "Seeding & limits"), message("options_categories.ratio_rules_seeding_time_and_speed_limits",
        "Ratio rules, seeding time and speed limits"), Color(0xFF006C80), Color(0xFF4FE0FF),
        R.drawable.chunks_glyph_speed, message("options_categories.automation_seed_ratio_rules_bandwidth_throttle_upload",
            "automation seed ratio rules bandwidth throttle upload tracker priority")),
    ARTWORK(message("common.artwork_metadata", "Artwork & metadata"), message("options_categories.automatic_identification_posters_and_providers",
        "Automatic identification, posters and providers"), Color(0xFF376E0C), Color(0xFFA8EE5C),
        R.drawable.chunks_glyph_video, message("options_categories.media_intelligence_cover_image_lookup_consent_provider",
            "media intelligence cover image lookup consent provider tmdb cache")),
    NOTIFICATIONS(message("options_categories.notifications", "Notifications"), message("options_categories.android_notification_permissions_and_channels",
        "Android notification permissions and channels"), Color(0xFF8C2664), Color(0xFFFF8AD8),
        R.drawable.chunks_glyph_broadcast, message("options_categories.alerts_completion_background_channel_category_permission",
            "alerts completion background channel category permission sound silent error")),
    AUTOMATION(message("options_categories.automation", "Automation"), message("options_categories.completion_rules_and_recent_rule_activity",
        "Completion rules and recent rule activity"), Color(0xFF454B74), Color(0xFFB4BEFF),
        R.drawable.chunks_glyph_automation, message("options_categories.automation_when_then_completion_notify_rule_history",
            "automation when then completion notify rule history dry run")),
    APPEARANCE(message("options_categories.appearance_accessibility", "Appearance & accessibility"), message("options_categories.language_client_colours_artwork_size_and_display",
        "Language, client colours, artwork size and display"), Color(0xFF81500E), Color(0xFFFFB366),
        R.drawable.chunks_glyph_settings, message("options_categories.theme_font_motion_larger_touch_targets_colour",
            "language translation theme font motion larger touch targets colour color palette density widget display")),
    PRIVACY(message("options_categories.privacy_network", "Privacy & network"), message("options_categories.access_protection_dht_and_clipboard_preferences",
        "Access protection, DHT and clipboard preferences"), Color(0xFF006F70), Color(0xFF5CE6CF),
        R.drawable.chunks_glyph_privacy, message("options_categories.lock_biometric_authentication_wifi_wi_fi_network",
            "lock biometric authentication wifi wi-fi network permissions dht peers clipboard copied prefill")),
    ABOUT(message("options_categories.about_chunks", "About Chunks"), message("options_categories.version_help_diagnostics_and_advanced_tools",
        "Version, help, diagnostics and advanced tools"), Color(0xFF63358E), Color(0xFFE0A6FF),
        R.drawable.chunks_glyph_info, message("options_categories.help_about_version_licenses_credits_integrations_create",
            "help about version licenses credits integrations create export backup health report magnet session statistics counters " +
            "disk peers overhead"));
    val title: String get() = titleMessage.text
    val summary: String get() = summaryMessage.text
    private val synonyms: String get() = synonymsMessage.text

    val tag: String get() = "chunks.options.category.${name.lowercase(java.util.Locale.ROOT)}"
    private val searchableTitle by localized { LocalSearchQuery.OptionsText(title) }
    private val searchableDetails by localized {
        LocalSearchQuery.OptionsText("$summary $synonyms" + if (ActiveLanguage.current == null) "" else " ${titleMessage.english} ${synonymsMessage.english}")
    }
    fun matches(query: LocalSearchQuery): Boolean = !query.isBlank && query.cost(searchableTitle, searchableDetails) != null
}

/** Near-black in both themes: every disc is a bright tint of its card. */
private val OptionsDiscInk = Color(0xFF0B0F17)

@Composable
internal fun OptionsCategoryCard(category: OptionsCategory, onClick: () -> Unit) {
    Card(onClick = onClick, shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = category.fill, contentColor = Color.White),
        modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp).testTag(category.tag)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 14.dp, bottom = 14.dp, end = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).background(category.disc, CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(painterResource(category.icon), contentDescription = null,
                    tint = OptionsDiscInk, modifier = Modifier.size(28.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(category.title, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold)
                Text(category.summary, style = MaterialTheme.typography.bodySmall)
            }
            ChunksGlyph(R.drawable.chunks_glyph_chevron, 16.dp)
        }
    }
}

/** The open category's heading: its own disc and glyph, so a nested page still belongs to its card. */
@Composable
internal fun OptionsCategoryTitle(category: OptionsCategory, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).background(category.disc, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(category.icon), contentDescription = null,
                tint = OptionsDiscInk, modifier = Modifier.size(26.dp))
        }
        DisplayTextScale {
            Text(category.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f).semantics { heading() })
        }
    }
}

/**
 * The already large display face grows to half again its size, so one long word such as
 * "accessibility" still fits a narrow phone unbroken when body text is doubled.
 */
@Composable
internal fun DisplayTextScale(content: @Composable () -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
        androidx.compose.ui.unit.Density(density.density, density.fontScale.coerceAtMost(1.5f)), content = content)
}

/**
 * One setting or tool with its explanation and actions, set apart from the next. A section that
 * currently shows nothing draws no card, so callers need not know which options are available.
 * [raised] is for one record inside another card.
 */
@Composable
internal fun SettingsCard(modifier: Modifier = Modifier, raised: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().background(if (raised) ChunksColors.SurfaceRaised else ChunksColors.Surface, RoundedCornerShape(18.dp))
        .layout { measurable, constraints ->
            val inset = 14.dp.roundToPx()
            val body = measurable.measure(constraints.offset(horizontal = -2 * inset))
            if (body.height == 0) layout(constraints.minWidth, 0) { body.place(0, 0) }
            else layout(body.width + 2 * inset, body.height + 2 * inset) { body.place(inset, inset) }
        }, verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
}

/** The same path, with the file or folder's own name in bold. */
internal fun boldLeaf(path: String, suffix: String = "") = androidx.compose.ui.text.buildAnnotatedString {
    append(path)
    addStyle(androidx.compose.ui.text.SpanStyle(fontWeight = FontWeight.Bold),
        path.trimEnd('/').lastIndexOf('/') + 1, path.length)
    append(suffix)
}

/** Mount a category when first requested and keep its review state while hidden. */
@Composable
internal fun OptionsSettingsGroup(visible: Boolean, content: @Composable ColumnScope.() -> Unit) {
    var visited by remember { mutableStateOf(false) }
    if (!visible && !visited) return
    if (!visited) SideEffect { visited = true }
    val current by rememberUpdatedState(content)
    // Showing or hiding a group must not reset what it remembers.
    val stable = remember { movableContentWithReceiverOf<ColumnScope> { current() } }
    Column(Modifier.fillMaxWidth().then(if (visible) Modifier.padding(bottom = 12.dp)
        else Modifier.height(0.dp).clipToBounds().focusProperties { canFocus = false }
            .clearAndSetSemantics { }),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Text without height counts as beside every other text, and Compose's selection then cannot order the screen and
        // throws on a long press. So hidden text takes no part in selecting.
        if (visible) stable() else DisableSelection { stable() }
    }
}

internal val LocalOptionsShortcut.category: OptionsCategory get() = when (this) {
    LocalOptionsShortcut.CONNECTIONS, LocalOptionsShortcut.REMOTE_CLIENT_SETTINGS -> OptionsCategory.CONNECTIONS
    LocalOptionsShortcut.SPEED_LIMITS, LocalOptionsShortcut.CONNECTION_PRESET, LocalOptionsShortcut.QUEUE_ACTIVITY, LocalOptionsShortcut.SEEDING_RULES -> OptionsCategory.SEEDING
    LocalOptionsShortcut.MEDIA -> OptionsCategory.ARTWORK
    LocalOptionsShortcut.AUTOMATION -> OptionsCategory.AUTOMATION
    LocalOptionsShortcut.DHT, LocalOptionsShortcut.CLIPBOARD_PREFILL, LocalOptionsShortcut.PEER_BLOCKLIST,
    LocalOptionsShortcut.PEER_PROXY, LocalOptionsShortcut.VPN_REQUIRED, LocalOptionsShortcut.PEER_LISTEN_PORT,
    LocalOptionsShortcut.PEER_EXCHANGE, LocalOptionsShortcut.PEER_TRANSPORTS, LocalOptionsShortcut.WEB_SEED_LIMIT, LocalOptionsShortcut.TRACKER_POLICY, LocalOptionsShortcut.ANONYMOUS_MODE, LocalOptionsShortcut.DOWNLOAD_SIGNINS, LocalOptionsShortcut.PRIVACY,
    LocalOptionsShortcut.REMOTE_INVENTORY_REFRESH, LocalOptionsShortcut.COMMAND_HISTORY -> OptionsCategory.PRIVACY
    LocalOptionsShortcut.DOWNLOAD_LOCATION, LocalOptionsShortcut.STORAGE_AND_DATA, LocalOptionsShortcut.FINISH_IN_ORDER, LocalOptionsShortcut.TRANSFER_CONDITIONS, LocalOptionsShortcut.SNAPSHOT_RESTORE,
    LocalOptionsShortcut.ZIP_REVIEW, LocalOptionsShortcut.AUTOMATIC_ARCHIVES, LocalOptionsShortcut.DISCOVER, LocalOptionsShortcut.COLLECTION_NAMES,
    LocalOptionsShortcut.ORIGINAL_TORRENT_FILES, LocalOptionsShortcut.WATCHED_FOLDER, LocalOptionsShortcut.DOWNLOAD_EXPORT_RECEIPTS,
    LocalOptionsShortcut.SWARM_COMPARISON, LocalOptionsShortcut.SERVER_PLACES, LocalOptionsShortcut.SERVER_ORGANIZE -> OptionsCategory.DOWNLOADS
    LocalOptionsShortcut.SERVER_NAMES, LocalOptionsShortcut.TRANSFER_NAMES, LocalOptionsShortcut.APP_THEME, LocalOptionsShortcut.LANGUAGE, LocalOptionsShortcut.CLIENT_COLOURS, LocalOptionsShortcut.TRANSFER_CARDS,
    LocalOptionsShortcut.NAVIGATION_FOOTER,
    LocalOptionsShortcut.INTERFACE_COLOURS -> OptionsCategory.APPEARANCE
    else -> OptionsCategory.ABOUT
}

@Composable
internal fun SavedClientSettingsResults(
    results: List<SavedClientSettingsShortcut>, onChoose: (String) -> Unit
) {
    val expanded = remember(results) { mutableStateOf(false) }
    val pageSize = SavedClientSettingsShortcut.PAGE_SIZE
    val visible = if (expanded.value) results else results.take(pageSize)
    visible.forEach { saved ->
        OutlinedButton(onClick = { onChoose(saved.profileId) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Text(tr("options_categories.client_settings", "Client settings · {savedLabel}", saved.label), fontWeight = FontWeight.Bold)
                val reference = protocolAccountReference(saved.profileId)?.let { tr("common.account_3", " · Account {value}", it) }.orEmpty()
                Text(saved.clientName + reference, style = MaterialTheme.typography.bodySmall)
                Text(if (saved.clientName == "BiglyBT") tr("options_categories.open_this_connection_and_read_inventory_to",
                    "Open this connection and read inventory to review BiglyBT limits.")
                    else tr("options_categories.open_this_saved_connection_to_review_settings",
                        "Open this saved connection to review settings after connecting."),
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (results.size > pageSize) {
        OutlinedButton(onClick = { expanded.value = !expanded.value }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (expanded.value) tr("options_categories.show_fewer_connections", "Show fewer connections") else tr("options_categories.show_all_matching_connections",
                "Show all {resultsCount} matching connections",
                results.size))
        }
    }
}

/**
 * One saved remote connection that an Options search can open by its immutable profile ID.
 * Navigation only: it never connects, reads a setting or substitutes another profile.
 */
internal data class SavedClientSettingsShortcut(val profileId: String, val label: String, val clientName: String) {
    fun matches(query: String, settingsMatched: Boolean): Boolean {
        val words = query.trim().replace(whitespace, " ")
        if (words.length < 2) return settingsMatched
        if (label.contains(words, ignoreCase = true)) return true
        if (protocolAccountReference(profileId)?.replace(" ", "")?.equals(words.replace(" ", ""), true) == true)
            return true
        val engine = nativeKeys.keys.firstOrNull { words.equals(it, true) || words.startsWith("$it ", true) }
        if (engine != null && engine != clientName) return false
        val term = (if (engine == null) words else words.drop(engine.length)).trim()
        if (term.isEmpty() || clientName.contains(words, ignoreCase = true)) return true
        val terms = term.split(' ')
        if (terms.size > 1) {
            val exactKeys = terms.filter { token ->
                (token.any { it in "-_." } || token.startsWith("seedRatio", true)) &&
                    nativeKeys.values.any { token.lowercase(java.util.Locale.ROOT) in it }
            }
            if (exactKeys.isNotEmpty()) {
                return exactKeys.all { it.lowercase(java.util.Locale.ROOT) in nativeKeys[clientName].orEmpty() } &&
                    matchesAccountSearch(terms.filterNot { it in exactKeys }.joinToString(" "), label, clientName, profileId)
            }
        }
        if (matchesAccountSearch(term, label, clientName, profileId)) return true
        val key = term.lowercase(java.util.Locale.ROOT)
        // Plain words such as DHT are also general search terms across protocols.
        if (key.any { it in "-_." } || key.startsWith("seedratio")) {
            if (nativeKeys.values.any { key in it }) return key in nativeKeys[clientName].orEmpty()
        }
        return settingsMatched || nativeKeys[clientName].orEmpty().any {
            it.replace('-', ' ').replace('_', ' ').contains(key)
        }
    }

    companion object {
        const val PAGE_SIZE = 8
        private val whitespace = Regex("""\s+""")
        // Discovery only. The authenticated editor decides which options the live version supports.
        private val nativeKeys = mapOf(
            "aria2" to io.github.gamesbyian.chunks.rpc.Aria2Limit.entries.map { it.key },
            "BiglyBT" to listOf("seedratiolimit", "download-queue-enabled", "speed-limit-down-enabled", "speed-limit-up-enabled",
                "download-queue-size", "active-queue-size", "speed-limit-down", "speed-limit-up",
                "peer-limit-global", "peer-limit-per-torrent", "start-added-torrents", "rename-partial-files",
                "peer-port", "encryption") +
                io.github.gamesbyian.chunks.rpc.BiglyBtLimits.detailKeys.map { it.lowercase() },
            "Transmission" to listOf("queue-stalled-enabled", "queue-stalled-minutes", "download-queue-size", "seed-queue-size", "speed-limit-down", "speed-limit-up",
                "peer-limit-global", "peer-limit-per-torrent", "start-added-torrents", "rename-partial-files", "alt-speed-time-day",
                "alt-speed-time-enabled", "alt-speed-time-begin", "alt-speed-time-end", "alt-speed-enabled",
                "alt-speed-up", "alt-speed-down", "speed-limit-down-enabled", "speed-limit-up-enabled",
                "download-queue-enabled", "seed-queue-enabled", "seedratiolimit", "seedratiolimited",
                "idle-seeding-limit", "idle-seeding-limit-enabled", "download-dir", "incomplete-dir",
                "incomplete-dir-enabled", "cache-size-mb", "blocklist-enabled", "blocklist-url", "peer-port", "peer-port-random-on-start",
                "dht-enabled", "pex-enabled", "lpd-enabled", "port-forwarding-enabled", "encryption") +
                io.github.gamesbyian.chunks.rpc.AdvancedSetting.transmission.map { it.key },
            "qBittorrent" to io.github.gamesbyian.chunks.rpc.QueueField.entries.mapNotNull { it.thresholdKey } +
                listOf("dont_count_slow_torrents", "add_to_top_of_queue", "start_paused_enabled", "add_stopped_enabled",
                "max_active_downloads", "max_active_uploads", "max_active_torrents", "max_active_checking_torrents",
                "preallocate_all", "incomplete_files_ext", "max_uploads_per_torrent", "scheduler_days",
                "checking_memory_use", "disk_queue_size", "disk_cache", "disk_cache_ttl", "file_pool_size",
                "memory_working_set_limit", "ip_filter_enabled", "ip_filter_path", "ip_filter_trackers", "async_io_threads", "hashing_threads",
                "dl_limit", "up_limit", "alt_dl_limit", "alt_up_limit", "queueing_enabled",
                "scheduler_enabled", "schedule_from_hour", "schedule_from_min", "schedule_to_hour", "schedule_to_min",
                "max_ratio_enabled", "max_ratio", "max_ratio_act", "max_seeding_time_enabled", "max_seeding_time",
                "max_inactive_seeding_time_enabled", "max_inactive_seeding_time", "save_path", "temp_path",
                "temp_path_enabled", "listen_port", "encryption", "current_network_interface", "current_interface_address", "dht", "pex", "lsd", "upnp", "max_connec",
                "max_connec_per_torrent", "connection_speed", "max_uploads") +
                io.github.gamesbyian.chunks.rpc.AdvancedSetting.qBittorrent.map { it.key },
            "Deluge" to listOf("dont_count_slow_torrents", "queue_new_to_top", "add_paused", "pre_allocate_storage", "max_active_downloading",
                "max_active_seeding", "max_active_limit", "max_upload_slots_global", "max_upload_slots_per_torrent",
                "max_download_speed", "max_upload_speed", "stop_seed_at_ratio", "stop_seed_ratio", "remove_seed_at_ratio",
                "download_location", "move_completed", "move_completed_path", "listen_ports", "enc_in_policy", "enc_out_policy", "random_port", "listen_interface", "outgoing_interface",
                "dht", "utpex", "lsd", "upnp", "max_connections_global", "max_connections_per_torrent", "max_connections_per_second",
                "cache_size", "cache_expiry", "blocklist") +
                io.github.gamesbyian.chunks.rpc.AdvancedSetting.deluge.map { it.key },
            "rTorrent" to io.github.gamesbyian.chunks.model.RemoteCapabilities.settingKeys +
                io.github.gamesbyian.chunks.rpc.AdvancedSetting.rTorrent.map { it.key }
        )
    }
}

private const val MAX_NAMED_SETTINGS = 3

/** The registered settings behind this result that the search names. */
@Composable
private fun NamedSettings(named: List<String>) {
    if (named.isNotEmpty()) Text(tr("options_categories.includes",
        "Includes {named}{detail}",
        named.take(MAX_NAMED_SETTINGS).joinToString("; "), if (named.size > MAX_NAMED_SETTINGS) tr("options_categories.and_more", "; and {namedCount} more", named.size - MAX_NAMED_SETTINGS) else ""),
        style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun LocalOptionsShortcutResults(
    results: List<LocalOptionsSearchResult>, onChoose: (LocalOptionsShortcut) -> Unit
) {
    results.forEach { (shortcut, labels) ->
        OutlinedButton(onClick = { onChoose(shortcut) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Column(Modifier.fillMaxWidth()) {
                Text(shortcut.title, fontWeight = FontWeight.Bold)
                Text(shortcut.where, style = MaterialTheme.typography.bodySmall)
                NamedSettings(labels)
            }
        }
    }
}
