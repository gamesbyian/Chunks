package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import org.json.JSONObject

/**
 * One less common native setting of one client (O062, O064, O069, O070). [key] is the client's own name.
 * A client version that does not report a key simply does not show it.
 */
internal data class AdvancedSetting(val key: String, val group: Group, val label: String, val shape: Shape, val note: String = "") {
    enum class Group(val title: String) {
        PEERS("Connections with peers"), SPEED("What speed limits count"), UPLOADS("Who gets uploads"),
        DISK("Memory and disk"), TRACKERS("Trackers"), TRANSFERS("New and finished transfers")
    }

    sealed interface Shape
    data object Switch : Shape
    /** Whole numbers. [none] is one more value that the client understands in its own way, called [noneName]. */
    data class Number(val range: LongRange, val unit: String = "", val none: Long? = null, val noneName: String = "No limit") : Shape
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
        is Choice -> shape.options[value] ?: "Another value ($value)"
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
        const val LARGEST_REQUEST = "Largest request accepted"

        /** Settings of a JSON reply that this client version has, by native name. */
        fun read(settings: List<AdvancedSetting>, reply: JSONObject): Map<String, Any> =
            settings.mapNotNull { setting -> setting.parse(reply.opt(setting.key))?.let { setting.key to it } }.toMap()

        val transmission = listOf(
            // Transmission 4.0.5 also reports tcp-enabled, but it accepts a change of that key and ignores it.
            AdvancedSetting("utp-enabled", Group.PEERS, "Use uTP", Switch, "uTP gives way to other traffic on the network. Without it, only TCP is used."),
            AdvancedSetting("trash-original-torrent-files", Group.TRANSFERS, "Delete a .torrent file after adding it", Switch,
                "This is about .torrent files that the client itself is given, not downloaded files."))

        val qBittorrent = listOf(
            AdvancedSetting("bittorrent_protocol", Group.PEERS, "Protocol for peers", Choice(mapOf(0L to "TCP and uTP", 1L to "TCP only", 2L to "uTP only"))),
            AdvancedSetting("utp_tcp_mixed_mode", Group.PEERS, "When TCP and uTP compete", Choice(mapOf(0L to "TCP first", 1L to "In proportion to peers"))),
            AdvancedSetting("anonymous_mode", Group.PEERS, "Anonymous mode", Switch,
                "qBittorrent then hides its name and version from peers and trackers. It does not hide the address, and some private trackers refuse it."),
            AdvancedSetting("enable_multi_connections_from_same_ip", Group.PEERS, "Several connections from one address", Switch),
            AdvancedSetting("block_peers_on_privileged_ports", Group.PEERS, "Refuse peers on ports below 1024", Switch),
            AdvancedSetting("resolve_peer_countries", Group.PEERS, "Look up the country of each peer", Switch),
            AdvancedSetting("peer_turnover", Group.PEERS, "Peers replaced each time", Number(0L..100L, "%")),
            AdvancedSetting("peer_turnover_cutoff", Group.PEERS, "Replace peers when this full", Number(0L..100L, "%")),
            AdvancedSetting("peer_turnover_interval", Group.PEERS, "Time between peer replacements", Number(30L..3_600L, "seconds")),
            AdvancedSetting("limit_utp_rate", Group.SPEED, "Limit uTP connections", Switch),
            AdvancedSetting("limit_tcp_overhead", Group.SPEED, "Count protocol overhead", Switch),
            AdvancedSetting("limit_lan_peers", Group.SPEED, "Limit peers on the local network", Switch),
            AdvancedSetting("upload_slots_behavior", Group.UPLOADS, "Number of upload slots", Choice(mapOf(0L to "Fixed", 1L to "Follows upload speed")),
                "When it follows the speed, the upload slot limits do not apply."),
            AdvancedSetting("upload_choking_algorithm", Group.UPLOADS, "Which peers are chosen when seeding",
                Choice(mapOf(0L to "Each in turn", 1L to "Fastest first", 2L to "Those just starting or nearly done"))),
            AdvancedSetting("enable_upload_suggestions", Group.UPLOADS, "Suggest pieces already in memory", Switch),
            AdvancedSetting("send_buffer_watermark", Group.DISK, "Largest send buffer", Number(1L..1_048_576L, "KiB")),
            AdvancedSetting("send_buffer_low_watermark", Group.DISK, "Smallest send buffer", Number(1L..1_048_576L, "KiB")),
            AdvancedSetting("send_buffer_watermark_factor", Group.DISK, "Send buffer compared with speed", Number(1L..1_000L, "%")),
            AdvancedSetting("request_queue_size", Group.DISK, "Requests waiting for one peer", Number(1L..100_000L)),
            AdvancedSetting("enable_piece_extent_affinity", Group.DISK, "Ask for neighbouring pieces together", Switch),
            AdvancedSetting("enable_coalesce_read_write", Group.DISK, "Join neighbouring reads and writes", Switch,
                "This applies to older engine versions. With libtorrent 2 it has no effect on most systems."),
            AdvancedSetting("disk_io_type", Group.DISK, "How files are read and written",
                Choice(mapOf(0L to "Chosen by qBittorrent", 1L to "Memory-mapped files", 2L to "Ordinary file calls")), "This takes effect when qBittorrent next starts."),
            AdvancedSetting("disk_io_read_mode", Group.DISK, "System cache for reading", Choice(mapOf(0L to "Off", 1L to "On"))),
            AdvancedSetting("disk_io_write_mode", Group.DISK, "System cache for writing",
                Choice(mapOf(0L to "Off", 1L to "On", 2L to "Write through at once"))),
            AdvancedSetting("save_resume_data_interval", Group.DISK, "Time between saves of transfer progress", Number(0L..10_080L, "minutes"),
                "0 turns the timed save off."),
            AdvancedSetting("announce_to_all_trackers", Group.TRACKERS, "Contact every tracker in a tier", Switch,
                "Some private trackers do not allow this."),
            AdvancedSetting("announce_to_all_tiers", Group.TRACKERS, "Contact every tier", Switch, "Some private trackers do not allow this."),
            AdvancedSetting("reannounce_when_address_changed", Group.TRACKERS, "Contact trackers when the address changes", Switch),
            AdvancedSetting("merge_trackers", Group.TRACKERS, "Add the trackers of a transfer that is added twice", Switch),
            AdvancedSetting("max_concurrent_http_announces", Group.TRACKERS, "Trackers contacted at the same time", Number(1L..10_000L)),
            AdvancedSetting("validate_https_tracker_certificate", Group.TRACKERS, "Check certificates of HTTPS trackers", Switch,
                "This checks who the tracker is. It is separate from encryption between peers. Without it, someone on the network can pose as the tracker."),
            AdvancedSetting("stop_tracker_timeout", Group.TRACKERS, "Wait for trackers when closing", Number(0L..600L, "seconds")),
            AdvancedSetting("torrent_content_layout", Group.TRANSFERS, "Folder for a new transfer",
                Choice(mapOf("Original" to "As in the torrent", "Subfolder" to "Always a folder", "NoSubfolder" to "Never a folder")),
                "This applies to transfers added from now on without their own choice."),
            AdvancedSetting("torrent_stop_condition", Group.TRANSFERS, "Stop a new transfer",
                Choice(mapOf("None" to "Never", "MetadataReceived" to "After its details arrive", "FilesChecked" to "After its files are checked")),
                "This applies to transfers added from now on without their own choice."),
            AdvancedSetting("recheck_completed_torrents", Group.TRANSFERS, "Check files again when a download finishes", Switch))

        /** rTorrent has no yes or no type: 0 is off and 1 is on. */
        val rTorrent = listOf(
            AdvancedSetting("network.send_buffer.size", Group.DISK, "Send buffer of a connection",
                Number(4_096L..67_108_864L, "bytes", none = 0, noneName = "Chosen by the system")),
            AdvancedSetting("network.receive_buffer.size", Group.DISK, "Receive buffer of a connection",
                Number(4_096L..67_108_864L, "bytes", none = 0, noneName = "Chosen by the system")),
            AdvancedSetting("pieces.preload.type", Group.DISK, "Read pieces ahead of sending",
                Choice(mapOf(0L to "Off", 1L to "Ask the system to", 2L to "rTorrent does it"))),
            AdvancedSetting("pieces.preload.min_size", Group.DISK, "Read ahead for pieces from", Number(0L..67_108_864L, "bytes")),
            AdvancedSetting("pieces.preload.min_rate", Group.DISK, "Read ahead for peers from", Number(0L..104_857_600L, "bytes a second")),
            AdvancedSetting("pieces.sync.always_safe", Group.DISK, "Wait for the disk after each piece", Switch, "This is safer when power fails, and slower."),
            AdvancedSetting("pieces.sync.timeout", Group.DISK, "Longest wait before writing to disk", Number(0L..86_400L, "seconds")),
            AdvancedSetting("pieces.sync.timeout_safe", Group.DISK, "Longest wait before a safe write to disk", Number(0L..86_400L, "seconds")),
            AdvancedSetting("network.max_open_files", Group.DISK, "Files open at the same time", Number(16L..65_536L)),
            AdvancedSetting("network.http.ssl_verify_peer", Group.TRACKERS, "Check certificates of HTTPS trackers", Switch,
                "This checks who the tracker is. It is separate from encryption between peers. Without it, someone on the network can pose as the tracker."),
            AdvancedSetting("network.http.ssl_verify_host", Group.TRACKERS, "Check the name in an HTTPS tracker's certificate", Switch),
            AdvancedSetting("trackers.use_udp", Group.TRACKERS, "Use UDP trackers", Switch),
            AdvancedSetting("trackers.numwant", Group.TRACKERS, "Peers asked for at a time", Number(1L..1_000L, none = -1, noneName = "Chosen by the tracker")),
            AdvancedSetting("network.http.max_open", Group.TRACKERS, "Web requests at the same time", Number(1L..1_000L)),
            AdvancedSetting("network.http.dns_cache_timeout", Group.TRACKERS, "Remember a tracker's address for", Number(0L..86_400L, "seconds")),
            AdvancedSetting("pieces.hash.on_completion", Group.TRANSFERS, "Check files again when a download finishes", Switch),
            AdvancedSetting("session.on_completion", Group.TRANSFERS, "Save progress when a download finishes", Switch),
            AdvancedSetting("network.xmlrpc.size_limit", Group.TRANSFERS, LARGEST_REQUEST, Number(524_288L..67_108_863L, "bytes"),
                "A .torrent file grows by a third when it is sent. This decides how large a file can be added. rTorrent returns to its own file's value when it restarts."))

        val deluge = listOf(
            AdvancedSetting("enc_level", Group.PEERS, "What is encrypted", Choice(mapOf(0L to "Only the start", 1L to "Everything", 2L to "Either"))),
            AdvancedSetting("natpmp", Group.PEERS, "NAT-PMP port mapping", Switch),
            AdvancedSetting("max_half_open_connections", Group.PEERS, "Connections being opened at once", Number(1L..10_000L, none = -1)),
            AdvancedSetting("rate_limit_ip_overhead", Group.SPEED, "Count protocol overhead", Switch),
            AdvancedSetting("ignore_limits_on_local_network", Group.SPEED, "No limit for the local network", Switch),
            AdvancedSetting("max_download_speed_per_torrent", Group.SPEED, "Download limit of a new transfer", Number(1L..10_000_000L, "KiB/s", none = -1),
                "This applies to transfers added from now on without their own limit."),
            AdvancedSetting("max_upload_speed_per_torrent", Group.SPEED, "Upload limit of a new transfer", Number(1L..10_000_000L, "KiB/s", none = -1),
                "This applies to transfers added from now on without their own limit."),
            AdvancedSetting("auto_managed", Group.TRANSFERS, "Deluge manages a new transfer's place in the queue", Switch),
            AdvancedSetting("auto_manage_prefer_seeds", Group.TRANSFERS, "Seeding goes before downloading in the queue", Switch),
            AdvancedSetting("super_seeding", Group.TRANSFERS, "Super seeding for a new transfer", Switch, "This is meant for the first seed of a transfer only."))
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
            field.key !in reviewed.values -> "This client version does not have that setting"
            !field.accepts(target) -> (field.shape as? AdvancedSetting.Number)?.range?.let { "Enter a number from ${it.first} to ${it.last}" } ?: "Choose one of the values"
            else -> null
        }
    }
}
