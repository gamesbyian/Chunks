package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One less common native setting of one client (O062, O064, O069, O070). [key] is the client's own name.
 * A client version that does not report a key simply does not show it.
 */
internal data class AdvancedSetting(val key: String, val group: Group, val label: String, val shape: Shape, val note: String = "") {
    enum class Group(private val titleMessage: Message) {
        PEERS(message("rpc.client_advanced_settings.connections_with_peers", "Connections with peers")), SPEED(message("rpc.client_advanced_settings.what_speed_limits_count", "What speed limits count")), UPLOADS(message("rpc.client_advanced_settings.who_gets_uploads",
            "Who gets uploads")),
        DISK(message("rpc.client_advanced_settings.memory_and_disk", "Memory and disk")), TRACKERS(message("common.trackers", "Trackers")), TRANSFERS(message("rpc.client_advanced_settings.new_and_finished_transfers",
            "New and finished transfers"));
        val title: String get() = titleMessage.text
    }

    sealed interface Shape
    data object Switch : Shape
    /** Whole numbers. [none] is one more value that the client understands in its own way, called [noneName]. */
    data class Number(val range: LongRange, val unit: String = "", val none: Long? = null, val noneName: String = tr("common.no_limit",
        "No limit")) : Shape
    data class Choice(val options: Map<Any, String>) : Shape

    /** The value in this setting's own type, or null when it is something else. */
    fun parse(value: Any?): Any? = when (shape) {
        Switch -> value as? Boolean
        is Number -> whole(value)
        is Choice -> if (shape.options.keys.first() is String) value as? String else whole(value)
    }

    fun accepts(value: Any): Boolean = when (shape) {
        Switch -> value is Boolean
        is Number -> value is Long && (value in shape.range || value == shape.none)
        is Choice -> value in shape.options
    }

    fun show(value: Any): String = when (shape) {
        Switch -> if (value == true) "On" else "Off"
        is Number -> if (value == shape.none) shape.noneName else "$value ${shape.unit}".trim()
        is Choice -> shape.options[value] ?: tr("rpc.client_advanced_settings.another_value", "Another value ({value})", value)
    }

    /** The value as one number for a settings snapshot, or null when the table does not know it. A text choice is its place in the table. */
    fun number(value: Any): Long? = when {
        !accepts(value) -> null
        value is Boolean -> if (value) 1L else 0L
        value is Long -> value
        else -> (shape as Choice).options.keys.indexOf(value).toLong()
    }

    /** The reverse of [number], or null for a number that is not one of this setting's values. */
    fun value(number: Long): Any? = when {
        shape is Switch -> when (number) { 0L -> false; 1L -> true; else -> null }
        shape is Choice && shape.options.keys.first() is String -> shape.options.keys.elementAtOrNull(number.takeIf { it in 0L..99L }?.toInt() ?: -1)
        else -> number.takeIf(::accepts)
    }

    private fun whole(value: Any?): Long? = exactWireInteger(value)
        ?: (value as? kotlin.Number)?.toDouble()?.takeIf { it % 1.0 == 0.0 && it in -1e9..1e9 }?.toLong()

    companion object {
        val LARGEST_REQUEST: String get() = tr("rpc.client_advanced_settings.largest_request_accepted", "Largest request accepted")

        /** Settings of a JSON reply that this client version has, by native name. */
        fun read(settings: List<AdvancedSetting>, reply: JSONObject): Map<String, Any> =
            settings.mapNotNull { setting -> setting.parse(reply.opt(setting.key))?.let { setting.key to it } }.toMap()

        val transmission by localized { listOf(
            // Transmission 4.0.5 also reports tcp-enabled, but it accepts a change of that key and ignores it.
            AdvancedSetting("utp-enabled", Group.PEERS, tr("rpc.client_advanced_settings.use_utp", "Use uTP"), Switch, tr("rpc.client_advanced_settings.utp_gives_way_to_other_traffic_on",
                "uTP gives way to other traffic on the network. Without it, only TCP is used.")),
            AdvancedSetting("trash-original-torrent-files", Group.TRANSFERS, tr("rpc.client_advanced_settings.delete_a_torrent_file_after_adding_it",
                "Delete a .torrent file after adding it"), Switch,
                tr("rpc.client_advanced_settings.this_is_about_torrent_files_that_the",
                    "This is about .torrent files that the client itself is given, not downloaded files."))) }

        val qBittorrent by localized { listOf(
            AdvancedSetting("bittorrent_protocol", Group.PEERS, tr("rpc.client_advanced_settings.protocol_for_peers", "Protocol for peers"), Choice(mapOf(0L to tr("common.tcp_and_utp",
                "TCP and uTP"), 1L to tr("rpc.client_advanced_settings.tcp_only",
                "TCP only"), 2L to tr("rpc.client_advanced_settings.utp_only",
                "uTP only")))),
            AdvancedSetting("utp_tcp_mixed_mode", Group.PEERS, tr("rpc.client_advanced_settings.when_tcp_and_utp_compete",
                "When TCP and uTP compete"), Choice(mapOf(0L to tr("rpc.client_advanced_settings.tcp_first",
                "TCP first"), 1L to tr("rpc.client_advanced_settings.in_proportion_to_peers",
                "In proportion to peers")))),
            AdvancedSetting("anonymous_mode", Group.PEERS, tr("common.anonymous_mode", "Anonymous mode"), Switch,
                tr("rpc.client_advanced_settings.qbittorrent_then_hides_its_name_and_version",
                    "qBittorrent then hides its name and version from peers and trackers. It does not hide the address, and some " +
                    "private trackers refuse it.")),
            AdvancedSetting("enable_multi_connections_from_same_ip", Group.PEERS, tr("rpc.client_advanced_settings.several_connections_from_one_address",
                "Several connections from one address"), Switch),
            AdvancedSetting("block_peers_on_privileged_ports", Group.PEERS, tr("rpc.client_advanced_settings.refuse_peers_on_ports_below_1024",
                "Refuse peers on ports below 1024"), Switch),
            AdvancedSetting("resolve_peer_countries", Group.PEERS, tr("rpc.client_advanced_settings.look_up_the_country_of_each_peer",
                "Look up the country of each peer"), Switch),
            AdvancedSetting("peer_turnover", Group.PEERS, tr("rpc.client_advanced_settings.peers_replaced_each_time",
                "Peers replaced each time"), Number(0L..100L, "%")),
            AdvancedSetting("peer_turnover_cutoff", Group.PEERS, tr("rpc.client_advanced_settings.replace_peers_when_this_full",
                "Replace peers when this full"), Number(0L..100L, "%")),
            AdvancedSetting("peer_turnover_interval", Group.PEERS, tr("rpc.client_advanced_settings.time_between_peer_replacements",
                "Time between peer replacements"), Number(30L..3_600L, "seconds")),
            AdvancedSetting("limit_utp_rate", Group.SPEED, tr("rpc.client_advanced_settings.limit_utp_connections", "Limit uTP connections"), Switch),
            AdvancedSetting("limit_tcp_overhead", Group.SPEED, tr("rpc.client_advanced_settings.count_protocol_overhead",
                "Count protocol overhead"), Switch),
            AdvancedSetting("limit_lan_peers", Group.SPEED, tr("rpc.client_advanced_settings.limit_peers_on_the_local_network",
                "Limit peers on the local network"), Switch),
            AdvancedSetting("upload_slots_behavior", Group.UPLOADS, tr("rpc.client_advanced_settings.number_of_upload_slots",
                "Number of upload slots"), Choice(mapOf(0L to "Fixed", 1L to tr("rpc.client_advanced_settings.follows_upload_speed",
                "Follows upload speed"))),
                tr("rpc.client_advanced_settings.when_it_follows_the_speed_the_upload",
                    "When it follows the speed, the upload slot limits do not apply.")),
            AdvancedSetting("upload_choking_algorithm", Group.UPLOADS, tr("rpc.client_advanced_settings.which_peers_are_chosen_when_seeding",
                "Which peers are chosen when seeding"),
                Choice(mapOf(0L to tr("rpc.client_advanced_settings.each_in_turn", "Each in turn"), 1L to tr("common.fastest_first", "Fastest first"), 2L to tr("rpc.client_advanced_settings.those_just_starting_or_nearly_done",
                    "Those just starting or nearly done")))),
            AdvancedSetting("enable_upload_suggestions", Group.UPLOADS, tr("rpc.client_advanced_settings.suggest_pieces_already_in_memory",
                "Suggest pieces already in memory"), Switch),
            AdvancedSetting("send_buffer_watermark", Group.DISK, tr("rpc.client_advanced_settings.largest_send_buffer",
                "Largest send buffer"), Number(1L..1_048_576L, "KiB")),
            AdvancedSetting("send_buffer_low_watermark", Group.DISK, tr("rpc.client_advanced_settings.smallest_send_buffer",
                "Smallest send buffer"), Number(1L..1_048_576L, "KiB")),
            AdvancedSetting("send_buffer_watermark_factor", Group.DISK, tr("rpc.client_advanced_settings.send_buffer_compared_with_speed",
                "Send buffer compared with speed"), Number(1L..1_000L, "%")),
            AdvancedSetting("request_queue_size", Group.DISK, tr("rpc.client_advanced_settings.requests_waiting_for_one_peer",
                "Requests waiting for one peer"), Number(1L..100_000L)),
            AdvancedSetting("enable_piece_extent_affinity", Group.DISK, tr("rpc.client_advanced_settings.ask_for_neighbouring_pieces_together",
                "Ask for neighbouring pieces together"), Switch),
            AdvancedSetting("enable_coalesce_read_write", Group.DISK, tr("rpc.client_advanced_settings.join_neighbouring_reads_and_writes",
                "Join neighbouring reads and writes"), Switch,
                tr("rpc.client_advanced_settings.this_applies_to_older_engine_versions_with",
                    "This applies to older engine versions. With libtorrent 2 it has no effect on most systems.")),
            AdvancedSetting("disk_io_type", Group.DISK, tr("rpc.client_advanced_settings.how_files_are_read_and_written",
                "How files are read and written"),
                Choice(mapOf(0L to tr("rpc.client_advanced_settings.chosen_by_qbittorrent", "Chosen by qBittorrent"), 1L to tr("rpc.client_advanced_settings.memory_mapped_files",
                    "Memory-mapped files"), 2L to tr("rpc.client_advanced_settings.ordinary_file_calls",
                    "Ordinary file calls"))), tr("rpc.client_advanced_settings.this_takes_effect_when_qbittorrent_next_starts",
                    "This takes effect when qBittorrent next starts.")),
            AdvancedSetting("disk_io_read_mode", Group.DISK, tr("rpc.client_advanced_settings.system_cache_for_reading",
                "System cache for reading"), Choice(mapOf(0L to "Off", 1L to "On"))),
            AdvancedSetting("disk_io_write_mode", Group.DISK, tr("rpc.client_advanced_settings.system_cache_for_writing",
                "System cache for writing"),
                Choice(mapOf(0L to "Off", 1L to "On", 2L to tr("rpc.client_advanced_settings.write_through_at_once",
                    "Write through at once")))),
            AdvancedSetting("save_resume_data_interval", Group.DISK, tr("rpc.client_advanced_settings.time_between_saves_of_transfer_progress",
                "Time between saves of transfer progress"), Number(0L..10_080L, "minutes"),
                tr("rpc.client_advanced_settings.0_turns_the_timed_save_off", "0 turns the timed save off.")),
            AdvancedSetting("announce_to_all_trackers", Group.TRACKERS, tr("rpc.client_advanced_settings.contact_every_tracker_in_a_tier",
                "Contact every tracker in a tier"), Switch,
                tr("rpc.client_advanced_settings.some_private_trackers_do_not_allow_this", "Some private trackers do not allow this.")),
            AdvancedSetting("announce_to_all_tiers", Group.TRACKERS, tr("rpc.client_advanced_settings.contact_every_tier",
                "Contact every tier"), Switch, tr("rpc.client_advanced_settings.some_private_trackers_do_not_allow_this",
                "Some private trackers do not allow this.")),
            AdvancedSetting("reannounce_when_address_changed", Group.TRACKERS, tr("rpc.client_advanced_settings.contact_trackers_when_the_address_changes",
                "Contact trackers when the address changes"), Switch),
            AdvancedSetting("merge_trackers", Group.TRACKERS, tr("rpc.client_advanced_settings.add_the_trackers_of_a_transfer_that",
                "Add the trackers of a transfer that is added twice"), Switch),
            AdvancedSetting("max_concurrent_http_announces", Group.TRACKERS, tr("rpc.client_advanced_settings.trackers_contacted_at_the_same_time",
                "Trackers contacted at the same time"), Number(1L..10_000L)),
            AdvancedSetting("validate_https_tracker_certificate", Group.TRACKERS, tr("rpc.client_advanced_settings.check_certificates_of_https_trackers",
                "Check certificates of HTTPS trackers"), Switch,
                tr("rpc.client_advanced_settings.this_checks_who_the_tracker_is_it",
                    "This checks who the tracker is. It is separate from encryption between peers. Without it, someone on the network " +
                    "can pose as the tracker.")),
            AdvancedSetting("stop_tracker_timeout", Group.TRACKERS, tr("rpc.client_advanced_settings.wait_for_trackers_when_closing",
                "Wait for trackers when closing"), Number(0L..600L, "seconds")),
            AdvancedSetting("torrent_content_layout", Group.TRANSFERS, tr("rpc.client_advanced_settings.folder_for_a_new_transfer",
                "Folder for a new transfer"),
                Choice(mapOf("Original" to tr("rpc.client_advanced_settings.as_in_the_torrent", "As in the torrent"), "Subfolder" to tr("rpc.client_advanced_settings.always_a_folder",
                    "Always a folder"), "NoSubfolder" to tr("rpc.client_advanced_settings.never_a_folder",
                    "Never a folder"))),
                tr("rpc.client_advanced_settings.this_applies_to_transfers_added_from_now",
                    "This applies to transfers added from now on without their own choice.")),
            AdvancedSetting("torrent_stop_condition", Group.TRANSFERS, tr("rpc.client_advanced_settings.stop_a_new_transfer",
                "Stop a new transfer"),
                Choice(mapOf("None" to "Never", "MetadataReceived" to tr("rpc.client_advanced_settings.after_its_details_arrive",
                    "After its details arrive"), "FilesChecked" to tr("rpc.client_advanced_settings.after_its_files_are_checked",
                    "After its files are checked"))),
                tr("rpc.client_advanced_settings.this_applies_to_transfers_added_from_now",
                    "This applies to transfers added from now on without their own choice.")),
            AdvancedSetting("recheck_completed_torrents", Group.TRANSFERS, tr("rpc.client_advanced_settings.check_files_again_when_a_download_finishes",
                "Check files again when a download finishes"), Switch)) }

        /** rTorrent has no yes or no type: 0 is off and 1 is on. */
        val rTorrent by localized { listOf(
            AdvancedSetting("network.send_buffer.size", Group.DISK, tr("rpc.client_advanced_settings.send_buffer_of_a_connection",
                "Send buffer of a connection"),
                Number(4_096L..67_108_864L, "bytes", none = 0, noneName = tr("rpc.client_advanced_settings.chosen_by_the_system",
                    "Chosen by the system"))),
            AdvancedSetting("network.receive_buffer.size", Group.DISK, tr("rpc.client_advanced_settings.receive_buffer_of_a_connection",
                "Receive buffer of a connection"),
                Number(4_096L..67_108_864L, "bytes", none = 0, noneName = tr("rpc.client_advanced_settings.chosen_by_the_system",
                    "Chosen by the system"))),
            AdvancedSetting("pieces.preload.type", Group.DISK, tr("rpc.client_advanced_settings.read_pieces_ahead_of_sending",
                "Read pieces ahead of sending"),
                Choice(mapOf(0L to "Off", 1L to tr("rpc.client_advanced_settings.ask_the_system_to", "Ask the system to"), 2L to tr("rpc.client_advanced_settings.rtorrent_does_it",
                    "rTorrent does it")))),
            AdvancedSetting("pieces.preload.min_size", Group.DISK, tr("rpc.client_advanced_settings.read_ahead_for_pieces_from",
                "Read ahead for pieces from"), Number(0L..67_108_864L, "bytes")),
            AdvancedSetting("pieces.preload.min_rate", Group.DISK, tr("rpc.client_advanced_settings.read_ahead_for_peers_from",
                "Read ahead for peers from"), Number(0L..104_857_600L, tr("rpc.client_advanced_settings.bytes_a_second",
                "bytes a second"))),
            AdvancedSetting("pieces.sync.always_safe", Group.DISK, tr("rpc.client_advanced_settings.wait_for_the_disk_after_each_piece",
                "Wait for the disk after each piece"), Switch, tr("rpc.client_advanced_settings.this_is_safer_when_power_fails_and",
                "This is safer when power fails, and slower.")),
            AdvancedSetting("pieces.sync.timeout", Group.DISK, tr("rpc.client_advanced_settings.longest_wait_before_writing_to_disk",
                "Longest wait before writing to disk"), Number(0L..86_400L, "seconds")),
            AdvancedSetting("pieces.sync.timeout_safe", Group.DISK, tr("rpc.client_advanced_settings.longest_wait_before_a_safe_write_to",
                "Longest wait before a safe write to disk"), Number(0L..86_400L, "seconds")),
            AdvancedSetting("network.max_open_files", Group.DISK, tr("rpc.client_advanced_settings.files_open_at_the_same_time",
                "Files open at the same time"), Number(16L..65_536L)),
            AdvancedSetting("network.http.ssl_verify_peer", Group.TRACKERS, tr("rpc.client_advanced_settings.check_certificates_of_https_trackers",
                "Check certificates of HTTPS trackers"), Switch,
                tr("rpc.client_advanced_settings.this_checks_who_the_tracker_is_it",
                    "This checks who the tracker is. It is separate from encryption between peers. Without it, someone on the network " +
                    "can pose as the tracker.")),
            AdvancedSetting("network.http.ssl_verify_host", Group.TRACKERS, tr("rpc.client_advanced_settings.check_the_name_in_an_https_trackers",
                "Check the name in an HTTPS tracker's certificate"), Switch),
            AdvancedSetting("trackers.use_udp", Group.TRACKERS, tr("rpc.client_advanced_settings.use_udp_trackers", "Use UDP trackers"), Switch),
            AdvancedSetting("trackers.numwant", Group.TRACKERS, tr("rpc.client_advanced_settings.peers_asked_for_at_a_time",
                "Peers asked for at a time"), Number(1L..1_000L, none = -1, noneName = tr("rpc.client_advanced_settings.chosen_by_the_tracker",
                "Chosen by the tracker"))),
            AdvancedSetting("network.http.max_open", Group.TRACKERS, tr("rpc.client_advanced_settings.web_requests_at_the_same_time",
                "Web requests at the same time"), Number(1L..1_000L)),
            AdvancedSetting("network.http.dns_cache_timeout", Group.TRACKERS, tr("rpc.client_advanced_settings.remember_a_trackers_address_for",
                "Remember a tracker's address for"), Number(0L..86_400L, "seconds")),
            AdvancedSetting("pieces.hash.on_completion", Group.TRANSFERS, tr("rpc.client_advanced_settings.check_files_again_when_a_download_finishes",
                "Check files again when a download finishes"), Switch),
            AdvancedSetting("session.on_completion", Group.TRANSFERS, tr("rpc.client_advanced_settings.save_progress_when_a_download_finishes",
                "Save progress when a download finishes"), Switch),
            AdvancedSetting("network.xmlrpc.size_limit", Group.TRANSFERS, LARGEST_REQUEST, Number(524_288L..67_108_863L, "bytes"),
                tr("rpc.client_advanced_settings.a_torrent_file_grows_by_a_third",
                    "A .torrent file grows by a third when it is sent. This decides how large a file can be added. rTorrent returns " +
                    "to its own file's value when it restarts."))) }

        val deluge by localized { listOf(
            AdvancedSetting("enc_level", Group.PEERS, tr("rpc.client_advanced_settings.what_is_encrypted", "What is encrypted"), Choice(mapOf(0L to tr("rpc.client_advanced_settings.only_the_start",
                "Only the start"), 1L to "Everything", 2L to "Either"))),
            AdvancedSetting("natpmp", Group.PEERS, tr("rpc.client_advanced_settings.nat_pmp_port_mapping", "NAT-PMP port mapping"), Switch),
            AdvancedSetting("max_half_open_connections", Group.PEERS, tr("rpc.client_advanced_settings.connections_being_opened_at_once",
                "Connections being opened at once"), Number(1L..10_000L, none = -1)),
            AdvancedSetting("rate_limit_ip_overhead", Group.SPEED, tr("rpc.client_advanced_settings.count_protocol_overhead",
                "Count protocol overhead"), Switch),
            AdvancedSetting("ignore_limits_on_local_network", Group.SPEED, tr("rpc.client_advanced_settings.no_limit_for_the_local_network",
                "No limit for the local network"), Switch),
            AdvancedSetting("max_download_speed_per_torrent", Group.SPEED, tr("rpc.client_advanced_settings.download_limit_of_a_new_transfer",
                "Download limit of a new transfer"), Number(1L..10_000_000L, "KiB/s", none = -1),
                tr("rpc.client_advanced_settings.this_applies_to_transfers_added_from_now_2",
                    "This applies to transfers added from now on without their own limit.")),
            AdvancedSetting("max_upload_speed_per_torrent", Group.SPEED, tr("rpc.client_advanced_settings.upload_limit_of_a_new_transfer",
                "Upload limit of a new transfer"), Number(1L..10_000_000L, "KiB/s", none = -1),
                tr("rpc.client_advanced_settings.this_applies_to_transfers_added_from_now_2",
                    "This applies to transfers added from now on without their own limit.")),
            AdvancedSetting("auto_managed", Group.TRANSFERS, tr("rpc.client_advanced_settings.deluge_manages_a_new_transfers_place_in",
                "Deluge manages a new transfer's place in the queue"), Switch),
            AdvancedSetting("auto_manage_prefer_seeds", Group.TRANSFERS, tr("rpc.client_advanced_settings.seeding_goes_before_downloading_in_the_queue",
                "Seeding goes before downloading in the queue"), Switch),
            AdvancedSetting("super_seeding", Group.TRANSFERS, tr("rpc.client_advanced_settings.super_seeding_for_a_new_transfer",
                "Super seeding for a new transfer"), Switch, tr("rpc.client_advanced_settings.this_is_meant_for_the_first_seed",
                "This is meant for the first seed of a transfer only."))) }
    }
}

/** Native values by key, only for keys this client version has. */
internal data class ClientAdvancedSettings(val values: Map<String, Any>)

internal interface AdvancedSettingsClient : TorrentClient {
    val advancedSettings: List<AdvancedSetting>
    /** Null when the client cannot report them. */
    suspend fun advancedValues(): ClientAdvancedSettings?
    /** One write of exactly one key. */
    suspend fun setAdvanced(setting: AdvancedSetting, value: Any)
}

/** One reviewed change at a time through the shared [ClientSettingEdit] workflow. */
internal class AdvancedSettingsEditor(private val client: AdvancedSettingsClient, readbackAttempts: Int = 6, readbackDelayMillis: Long = 500) {
    val settings get() = client.advancedSettings
    suspend fun read() = client.advancedValues()

    private val edit = ClientSettingEdit(object : ClientSettingFamily<ClientAdvancedSettings, AdvancedSetting, Any> {
        override suspend fun read() = client.advancedValues()
        override suspend fun write(reviewed: ClientAdvancedSettings, field: AdvancedSetting, target: Any) = client.setAdvanced(field, target)
        override fun representable(reviewed: ClientAdvancedSettings, field: AdvancedSetting, target: Any) = Companion.representable(reviewed, field, target)
        override fun satisfies(observed: ClientAdvancedSettings, field: AdvancedSetting, target: Any) = observed.values[field.key] == target
        override fun unchangedExcept(reviewed: ClientAdvancedSettings, observed: ClientAdvancedSettings, field: AdvancedSetting) =
            observed.values - field.key == reviewed.values - field.key
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_CONNECTION) { client.actionEnvironment })

    suspend fun apply(reviewed: ClientAdvancedSettings, field: AdvancedSetting, target: Any): SettingEditOutcome<ClientAdvancedSettings> =
        edit.apply(reviewed, field, target)

    companion object {
        fun representable(reviewed: ClientAdvancedSettings, field: AdvancedSetting, target: Any): String? = when {
            field.key !in reviewed.values -> tr("rpc.client_advanced_settings.this_client_version_does_not_have_that",
                "This client version does not have that setting")
            !field.accepts(target) -> (field.shape as? AdvancedSetting.Number)?.range?.let { tr("rpc.client_advanced_settings.enter_a_number_from_to",
                "Enter a number from {first} to {last}",
                it.first, it.last) } ?: tr("rpc.client_advanced_settings.choose_one_of_the_values",
                "Choose one of the values")
            else -> null
        }
    }
}
