package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.l10n.ActiveLanguage
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message

/**
 * The same index for Local options: each entry names a panel or tool that already exists on the
 * local screen. A result opens that tool or scrolls to that panel; it never changes a value, starts
 * an engine command or picks a Place.
 */
internal enum class LocalOptionsShortcut(private val titleMessage: Message, private val whereMessage: Message, private val wordsMessage: Message) {
    CONNECTIONS(message("options_setting_index.clients_connections", "Clients & connections"), message("options_setting_index.manage_device_and_remote_client_connections_opens",
        "Manage device and remote client connections · opens Connections"),
        message("options_setting_index.clients_client_connections_connection_server_remote_loca",
            "clients client connections connection server remote local account accounts login endpoint profile profiles password " +
            "authentication")),
    REMOTE_INVENTORY_REFRESH(Message { SettingsRegistry.remoteRefresh.label }, message("options_setting_index.foreground_inventory_reads_in_privacy_network",
        "Foreground inventory reads · in Privacy & network"),
        Message { SettingsRegistry.remoteRefresh.searchAliases.joinToString(" ") }),
    COMMAND_HISTORY(message("common.command_history", "Command history"), message("options_setting_index.what_chunks_asked_each_client_to_do",
        "What Chunks asked each client to do, and changes seen there · in Privacy & network"),
        message("options_setting_index.command_commands_history_audit_log_record_action",
            "command commands history audit log record action actions activity requested confirmed clear export changes seen observed " +
            "inferred outside elsewhere other app removed")),
    REMOTE_CLIENT_SETTINGS(message("options_setting_index.remote_client_settings", "Remote client settings"),
        message("options_setting_index.bandwidth_speed_schedule_queue_seeding_limits_network",
            "Bandwidth, speed schedule, queue, seeding limits, network and download defaults of a verified remote client · opens the " +
            "connected client's settings, or Connections"),
        message("options_setting_index.remote_client_server_settings_setting_native_bandwidth",
            "remote client server settings setting native bandwidth speed limit limits queue queueing active slots checking schedule " +
            "scheduling scheduler days alternate alternative alt-speed-time-day scheduler_days seeding seed ratio time idle network " +
            "dht pex lsd peer peers connections port forwarding upnp preallocate reserve disk paused partial suffix cache memory io " +
            "threads hashing open files file pool transmission qbittorrent deluge rtorrent aria2 biglybt")),
    SERVER_PLACES(message("common.remote_folders_destinations", "Remote folders & destinations"), message("options_setting_index.folders_on_the_authenticated_remote_client_opens",
        "Folders on the authenticated remote client · opens Remote places"),
        message("options_setting_index.remote_client_connection_server_place_places_folder",
            "remote client connection server place places folder folders directory directories destination path save")),
    SERVER_ORGANIZE(message("common.remote_collections", "Remote collections"), message("options_setting_index.organize_transfers_on_the_authenticated_remote_client",
        "Organize transfers on the authenticated remote client · opens Organize"),
        message("options_setting_index.remote_client_connection_server_collection_collections_o",
            "remote client connection server collection collections organize organizing grouping groups")),
    SERVER_NAMES(message("common.remote_transfer_names", "Remote transfer names"), message("options_setting_index.edit_display_aliases_on_the_authenticated_remote",
        "Edit display aliases on the authenticated remote client · opens Names"),
        message("options_setting_index.remote_client_connection_server_alias_aliases_name",
            "remote client connection server alias aliases name names rename title")),
    SERVER_BACKUP(message("common.remote_inventory_backup", "Remote inventory backup"), message("options_setting_index.export_the_authenticated_remote_inventory_opens_inventor",
        "Export the authenticated remote inventory · opens Inventory backup"),
        message("options_setting_index.remote_client_connection_server_snapshot_backup_export",
            "remote client connection server snapshot backup export inventory")),
    SPEED_LIMITS(message("common.speed_limits", "Speed limits"), message("options_setting_index.download_and_upload_limits_for_this_device",
        "Download and upload limits for this device · in Options"),
        message("options_setting_index.speed_limit_limits_bandwidth_throttle_rate_download",
            "speed limit limits bandwidth throttle rate download upload kib mib unlimited schedule calendar alternate overnight " +
            "timezone override low traffic network mobile data cellular metered wifi vpn")),
    QUEUE_ACTIVITY(message("common.queue_activity", "Queue activity"), message("options_setting_index.native_limits_and_observed_activity_on_this",
        "Native limits and observed activity on this device · in Seeding & limits"),
        message("options_setting_index.local_device_queue_queueing_downloads_seeding_checking",
            "local device queue queueing downloads seeding checking slots active limits automatic management slow transfers " +
            "exemptions queue next prefer seeds priority thresholds inactivity delay queue interval reassessment checking memory disk " +
            "read file checking blocks recheck")),
    CONNECTION_PRESET(message("common.connection_preset", "Connection preset"), message("options_setting_index.connection_preset_for_this_device_in_seeding",
        "Connection preset for this device · in Seeding & limits"),
        message("options_setting_index.connection_connections_peers_peer_slots_unchoke_upload",
            "connection connections peers peer slots unchoke upload slots preset tuning tune optimize battery performance connection " +
            "attempts speed timeout idle mixed mode balance TCP uTP partial pieces fixed rate based choking seed rotation round robin " +
            "fastest upload anti leech block request window whole pieces grouping extent affinity strict end game duplicate requests " +
            "known peers running paused peer list memory")),
    DHT(Message { SettingsRegistry.localDht.label }, message("options_setting_index.find_peers_without_trackers_in_options",
        "Find peers without trackers · in Options"),
        Message { SettingsRegistry.localDht.searchAliases.joinToString(" ") }),
    CLIPBOARD_PREFILL(message("options_setting_index.clipboard_prefill", "Clipboard prefill"), message("options_setting_index.fill_an_empty_add_source_from_the",
        "Fill an empty Add source from the clipboard · in Options"),
        message("options_setting_index.clipboard_copied_copy_paste_magnet_link_links",
            "clipboard copied copy paste magnet link links prefill auto fill empty source privacy")),
    PEER_BLOCKLIST(message("common.peer_blocklist", "Peer blocklist"), message("options_setting_index.refuse_peers_listed_in_a_file_you",
        "Refuse peers listed in a file you choose · in Privacy & network"),
        message("options_setting_index.blocklist_block_list_ban_banned_ip_filter",
            "blocklist block list ban banned ip filter ipfilter peers peer p2p dat emule level1 range ranges")),
    PEER_PROXY(message("common.peer_proxy", "Peer proxy"), message("options_setting_index.socks5_or_http_proxy_for_peers_and",
        "SOCKS5 or HTTP proxy for peers and trackers on this device · in Privacy & network"),
        message("options_setting_index.proxy_socks_socks5_http_connect_vpn_tunnel",
            "proxy socks socks5 http connect vpn tunnel route routing peers peer tracker trackers anonymous ip hide")),
    VPN_REQUIRED(message("common.vpn_required", "VPN required"), message("options_setting_index.hold_this_devices_transfers_unless_they_can",
        "Hold this device's transfers unless they can use a VPN · in Privacy & network"),
        message("options_setting_index.vpn_required_kill_switch_killswitch_bind_interface",
            "vpn required kill switch killswitch bind interface tunnel wireguard openvpn leak hold wait network")),
    PEER_EXCHANGE(Message { SettingsRegistry.localPeerExchange.label }, message("options_setting_index.block_pex_at_engine_start_in_privacy",
        "Block PEX at engine start · in Privacy & network"),
        Message { SettingsRegistry.localPeerExchange.searchAliases.joinToString(" ") }),
    PEER_TRANSPORTS(Message { SettingsRegistry.localPeerTransports.label }, message("options_setting_index.choose_tcp_and_utp_directions_in_privacy",
        "Choose TCP and uTP directions · in Privacy & network"),
        Message { SettingsRegistry.localPeerTransports.searchAliases.joinToString(" ") }),
    WEB_SEED_LIMIT(Message { SettingsRegistry.localWebSeedLimit.label }, message("options_setting_index.limit_web_mirrors_per_transfer_in_privacy",
        "Limit web mirrors per transfer · in Privacy & network"),
        Message { SettingsRegistry.localWebSeedLimit.searchAliases.joinToString(" ") }),
    TRACKER_POLICY(Message { SettingsRegistry.localTrackerPolicy.label }, message("options_setting_index.choose_tracker_tiers_and_udp_preference_in",
        "Choose tracker tiers and UDP preference · in Privacy & network"),
        Message { SettingsRegistry.localTrackerPolicy.searchAliases.joinToString(" ") }),
    ANONYMOUS_MODE(Message { SettingsRegistry.localAnonymousMode.label }, message("options_setting_index.send_less_identifying_detail_to_peers_and",
        "Send less identifying detail to peers and public trackers · in Privacy & network"),
        Message { SettingsRegistry.localAnonymousMode.searchAliases.joinToString(" ") }),
    PEER_LISTEN_PORT(Message { SettingsRegistry.localListenPort.label }, message("options_setting_index.set_the_next_local_session_port_in",
        "Set the next Local session port · in Privacy & network"),
        Message { SettingsRegistry.localListenPort.searchAliases.joinToString(" ") }),
    DOWNLOAD_SIGNINS(message("common.download_sign_ins", "Download sign-ins"), message("options_setting_index.token_or_cookie_for_sites_whose_torrent",
        "Token or cookie for sites whose torrent links need sign-in · in Privacy & network"),
        message("options_setting_index.sign_in_signin_login_log_account_cookie",
            "sign in signin login log account cookie token header authorization api key private tracker passkey download link")),
    DOWNLOAD_LOCATION(message("options_setting_index.download_location", "Download location"), message("options_setting_index.where_new_downloads_are_saved_on_this",
        "Where new downloads are saved on this device · in Add"),
        message("options_setting_index.download_location_place_folder_storage_save_path",
            "download location place folder storage save path directory downloads")),
    STORAGE_AND_DATA(message("options_setting_index.storage_and_data_limits", "Storage and data limits"), message("options_setting_index.low_space_pause_monthly_data_limit_and",
        "Low-space pause, monthly data limit and rolling warning · in Downloads & storage"),
        message("options_setting_index.storage_space_free_low_pause_data_limit",
            "storage space free low pause data limit monthly rolling warning cap quota metered reset day")),
    FINISH_IN_ORDER(message("options_setting_index.finish_in_order_default", "Finish in Order default"), message("options_setting_index.choose_it_while_adding_a_multi_file",
        "Choose it while adding a multi-file download · opens Add"),
        message("options_setting_index.finish_order_sequential_in_order_default_new",
            "finish order sequential in-order default new adds episodes videos audio books comics")),
    TRANSFER_CONDITIONS(message("common.transfer_conditions", "Transfer conditions"), message("options_setting_index.local_transfer_pause_rules_in_downloads_storage",
        "Local transfer pause rules · in Downloads & storage"),
        message("options_setting_index.pause_policy_network_power_battery_charging_wifi",
            "pause policy network power battery charging wifi wi-fi metered unmetered local conditions")),
    SEEDING_RULES(message("common.seeding_rules_2", "Seeding rules"), message("options_setting_index.ratio_and_seeding_time_rules_opens_seeding",
        "Ratio and seeding-time rules · opens Seeding rules"),
        message("options_setting_index.seeding_seed_ratio_share_sharing_time_rule",
            "seeding seed ratio share sharing time rule rules stop upload goal")),
    MEDIA(message("common.artwork_media_info", "Artwork & media info"), message("options_setting_index.online_lookup_consent_providers_artwork_downloads_and",
        "Online lookup consent, providers, artwork downloads and cache · opens Artwork & info"),
        message("options_setting_index.artwork_art_poster_cover_image_picture_media",
            "artwork art poster cover image picture media metadata info identify identification match provider providers tmdb key " +
            "tvmaze musicbrainz lookup online cache consent similar rule rules future category categories automatic wikidata")),
    PRIVACY(message("common.privacy_authentication", "Privacy & authentication"), message("options_setting_index.lock_and_hide_transfer_names_in_options",
        "Lock and hide transfer names · in Options"),
        message("options_setting_index.privacy_private_lock_unlock_pin_password_biometric",
            "privacy private lock unlock pin password biometric fingerprint hide screenshot recents authentication secure")),
    SNAPSHOT_RESTORE(message("common.restore_from_a_snapshot", "Restore from a snapshot"), message("options_setting_index.compare_a_saved_device_snapshot_and_review",
        "Compare a saved device snapshot and review a stopped restore · in Options"),
        message("options_setting_index.snapshot_restore_backup_import_compare_recover", "snapshot restore backup import compare recover")),
    CREATE_TORRENT(message("options_setting_index.create_a_torrent", "Create a torrent"), message("options_setting_index.make_a_torrent_from_files_on_this",
        "Make a .torrent from files on this device · opens Create"),
        message("options_setting_index.create_make_new_torrent_metainfo_share_publish", "create make new torrent metainfo share publish")),
    AUTOMATIC_ARCHIVES(message("options_setting_index.automatic_archive_extraction", "Automatic archive extraction"), message("options_setting_index.on_this_device_in_downloads_storage",
        "On this device · in Downloads & storage"),
        message("options_setting_index.auto_archives_extract_extraction_unpack_rar_early",
            "auto archives extract extraction unpack rar early completed before finishes torrent")),
    SWARM_COMPARISON(message("common.stopped_swarm_comparison", "Stopped swarm comparison"), message("options_setting_index.find_matching_files_on_this_device_in",
        "Find matching files on this device · in Downloads & storage"),
        message("options_setting_index.local_swarm_merge_merging_compare_stopped_sources",
            "local swarm merge merging compare stopped sources piece recovery matching hashes donor files")),
    DOWNLOAD_EXPORT_RECEIPTS(message("options_setting_index.downloads_export_receipts", "Downloads export receipts"), message("options_setting_index.review_and_verify_a_saved_export_in",
        "Review and verify a saved export · in Downloads & storage"),
        message("options_setting_index.download_downloads_export_save_publication_archive_recei",
            "download downloads export save publication archive receipt receipts recovery verify")),
    DISCOVER(message("common.discover", "Discover"), message("options_setting_index.enable_discovery_and_read_rss_or_atom",
        "Enable Discovery and read RSS or Atom feeds; results open in Add · in Downloads & storage"),
        message("options_setting_index.discover_discovery_rss_atom_feed_feeds_subscribe",
            "discover discovery rss atom feed feeds subscribe subscription subscriptions search indexer find new releases")),
    AUTOMATION(message("options_setting_index.completion_rules", "Completion rules"), message("options_setting_index.review_local_completion_notices_and_session_history",
        "Review Local completion notices and session history · in Automation"),
        message("options_setting_index.automation_completion_notify_notification_when_if_then",
            "automation completion notify notification when if then rule history dry run deliver delivery every download server")),
    WATCHED_FOLDER(message("common.watched_folder", "Watched folder"), message("options_setting_index.scan_a_folder_for_torrent_files_to",
        "Scan a folder for .torrent files to review in Add · in Downloads & storage"),
        message("options_setting_index.watched_watch_folder_directory_scan_torrent_files",
            "watched watch folder directory scan torrent files intake")),
    ZIP_REVIEW(message("options_setting_index.review_zip_archives", "Review ZIP archives"), message("options_setting_index.inspect_and_extract_downloaded_zip_files_opens",
        "Inspect and extract downloaded ZIP files · opens ZIP review"),
        message("options_setting_index.zip_archive_archives_extract_unzip_unpack_compressed",
            "zip archive archives extract unzip unpack compressed")),
    DEVICE_PREFERENCES(message("common.device_preferences", "Device preferences"), message("options_setting_index.export_compare_or_reset_this_devices_settings",
        "Export, compare or reset this device's settings · in About Chunks"),
        message("options_setting_index.preferences_settings_setting_export_import_backup_copy",
            "preferences settings setting export import backup copy move transfer migrate phone compare default defaults reset " +
            "restore changed")),
    EXPORTS(message("options_setting_index.snapshots_and_exports", "Snapshots and exports"), message("options_setting_index.inventory_snapshot_health_export_and_magnet_links",
        "Inventory snapshot, health export and magnet links · in Advanced tools"),
        message("options_setting_index.snapshot_export_backup_inventory_health_report_magnet",
            "snapshot export backup inventory health report magnet magnets links copy list")),
    ORIGINAL_TORRENT_FILES(message("options_setting_index.original_torrent_files", "Original .torrent files"), message("options_setting_index.keep_archive_or_delete_opened_torrent_files",
        "Keep, archive or delete opened .torrent files after Add · in Downloads & storage"),
        message("options_setting_index.original_source_torrent_file_files_document_keep",
            "original source torrent file files document keep archive delete opened shared open with after add")),
    COLLECTION_NAMES(message("common.collection_names", "Collection names"), message("options_setting_index.rename_or_remove_collection_names_in_options",
        "Rename or remove collection names · in Options"),
        message("options_setting_index.collection_collections_group_groups_name_names_rename",
            "collection collections group groups name names rename label")),
    APP_THEME(Message { SettingsRegistry.appTheme.label }, message("options_setting_index.dark_light_or_follow_system_in_appearance",
        "Dark, light or follow system · in Appearance"),
        Message { SettingsRegistry.appTheme.searchAliases.joinToString(" ") }),
    CLIENT_COLOURS(message("options_setting_index.client_colours", "Client colours"), message("options_setting_index.show_or_hide_client_colours_in_appearance",
        "Show or hide client colours · in Appearance"),
        message("options_setting_index.client_colour_colours_color_colors_environment", "client colour colours color colors environment")),
    LANGUAGE(Message { SettingsRegistry.language.label }, message("options_setting_index.language_where",
        "Use, import or make a language pack · in Appearance"),
        Message { SettingsRegistry.language.searchAliases.joinToString(" ") }),
    TRANSFER_CARDS(message("common.transfer_cards", "Transfer cards"), message("options_setting_index.client_colour_stripe_name_and_dot_in",
        "Client colour stripe, name and dot · in Appearance"),
        Message { (SettingsRegistry.clientStripe.searchAliases + SettingsRegistry.clientName.searchAliases).joinToString(" ") }),
    NAVIGATION_FOOTER(message("common.navigation_footer", "Navigation footer"), message("options_setting_index.coloured_buttons_and_the_active_highlight_in",
        "Coloured buttons and the active highlight · in Appearance"),
        Message { (SettingsRegistry.footerColoured.searchAliases + SettingsRegistry.footerHighlight.searchAliases).joinToString(" ") }),
    INTERFACE_COLOURS(message("common.colours", "Colours"), message("options_setting_index.status_progress_rate_ratio_and_other_colours",
        "Status, progress, rate, ratio and other colours · in Appearance"),
        Message { (SettingsRegistry.interfaceColours.searchAliases + SettingsRegistry.ratioColours.searchAliases).joinToString(" ") }),
    TRANSFER_NAMES(message("options_setting_index.transfer_names", "Transfer names"), message("options_setting_index.review_list_names_for_transfers_on_this",
        "Review list names for transfers on this device · in Appearance"),
        message("options_setting_index.transfer_alias_aliases_name_names_rename_title",
            "transfer alias aliases name names rename title clean cleanup tidy display list label identified"));
    val title: String get() = titleMessage.text
    val where: String get() = whereMessage.text
    private val words: String get() = wordsMessage.text

    private val titleText by localized { LocalSearchQuery.OptionsText(title) }
    /** The English words still find a setting in another language: help pages, settings files and habits use them. */
    private val aliasesText by localized {
        LocalSearchQuery.OptionsText(if (ActiveLanguage.current == null) words else "$words ${titleMessage.english} ${wordsMessage.english}")
    }
    private val locationText by localized { LocalSearchQuery.OptionsText(where) }

    private fun rank(query: LocalSearchQuery): Int? {
        val titleCost = query.cost(titleText)
        return when {
            titleCost == 0 -> 0
            titleCost == 1 -> 1
            query.matchesAlias(aliasesText) -> 2
            titleCost == 2 -> 3
            else -> query.cost(titleText, aliasesText)?.let { 4 + it }
                ?: query.cost(titleText, aliasesText, locationText)?.let { 1_024 + it }
        }
    }

    companion object {
        private val deviceNames by localized { SettingsNameIndex(SettingsRegistry.descriptors) { it } }

        // Search exact native names without initializing JNI or changing ordinary fuzzy rankings.
        fun search(
            rawQuery: String, query: LocalSearchQuery = LocalSearchQuery(rawQuery, LocalSearchQuery.Domain.OPTIONS)
        ): List<LocalOptionsSearchResult> {
            val key = rawQuery.trim()
            if (key.isEmpty()) return emptyList()
            val deviceSettings = deviceNames.find(key).groupBy { it.shortcut }
            val ranked = (entries.mapNotNull { entry -> entry.rank(query)?.let { entry to it } }
                .sortedBy { it.second }.map { it.first } + deviceSettings.keys).distinct()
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
