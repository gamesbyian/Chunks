package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteProbe
import io.github.gamesbyian.chunks.rpc.RTorrentNetworkMethod
import io.github.gamesbyian.chunks.l10n.localized
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only grading of what this rTorrent build *advertises* for each Chunks
 * feature (Smart Connect #464). Advertised is not authorized: a gateway or
 * proxy can still refuse a method, so every mutation keeps its own readback.
 * When system.listMethods is unavailable everything is UNKNOWN, never assumed.
 */
internal object RemoteCapabilities {
    enum class Status { ADVERTISED, MISSING, UNKNOWN }

    data class Feature(val label: String, val methods: List<String>, val operation: EnvironmentOperation? = null)
    data class Graded(val feature: Feature, val status: Status, val missing: List<String>)

    val features by localized { listOf(
        Feature(tr("common.transfer_list", "Transfer list"), listOf("d.multicall2", "d.hash", "d.name"), EnvironmentOperation.LIST),
        // These are separate protocol routes, not an all-or-nothing Add bundle.
        // The ruTorrent HTTP upload form cannot be inferred from XML-RPC introspection.
        Feature(tr("model.remote_capabilities.add_magnet_via_xml_rpc", "Add magnet via XML-RPC"), listOf("d.multicall2", "d.name", "load.verbose"), EnvironmentOperation.ADD_MAGNET),
        Feature(tr("model.remote_capabilities.add_torrent_via_xml_rpc", "Add .torrent via XML-RPC"), listOf("d.multicall2", "d.name", "load.raw_verbose"), EnvironmentOperation.ADD_TORRENT_FILE),
        Feature(tr("model.remote_capabilities.use_remote_default_add_folder", "Use remote default Add folder"), listOf("directory.default"), EnvironmentOperation.SERVER_DEFAULT_ADD_FOLDER),
        // Acknowledged d.state alone cannot verify either lifecycle direction:
        // both Start and Stop inspect the independent engine-active getter.
        Feature(tr("common.start_and_stop", "Start and stop"), listOf("d.open", "d.start", "d.resume", "d.stop", "d.close", "d.state", "d.is_active"), EnvironmentOperation.START_STOP),
        Feature(tr("common.file_list_and_priorities", "File list and priorities"), listOf("f.multicall", "f.priority.set", "d.update_priorities"), EnvironmentOperation.FILE_PRIORITIES),
        Feature(tr("common.tracker_health", "Tracker health"), listOf("d.hash", "d.tracker_size", "t.multicall"), EnvironmentOperation.TRACKER_HEALTH),
        // Erase requires main-view preflight and exact d.hash readback,
        // not merely an advertised d.erase setter.
        Feature(tr("model.remote_capabilities.remove_from_remote_session", "Remove from remote session"), listOf("d.multicall2", "d.hash", "d.erase"), EnvironmentOperation.SESSION_REMOVE),
        // Announced/bound address getters are optional; the web hostname can be a fallback.
        Feature(tr("common.copy_files_to_this_device", "Copy files to this device"), listOf("network.listen.port", "d.is_private", "d.is_active"), EnvironmentOperation.COPY_TO_LOCAL),
        Feature(tr("common.finish_in_order_2", "Finish in Order"), listOf("d.hash", "f.multicall", "f.priority.set", "d.update_priorities", "d.bitfield", "d.size_chunks"), EnvironmentOperation.FINISH_IN_ORDER)
    ) }

    // Presentation only. Never turn advertised setters into EnvironmentOperation grants.
    private val rates = listOf(RTorrentNetworkMethod.DOWNLOAD_RATE.getter, RTorrentNetworkMethod.UPLOAD_RATE.getter)
    private val network = listOf(RTorrentNetworkMethod.PEER_EXCHANGE.getter,
        RTorrentNetworkMethod.NORMAL_PEERS.getter, RTorrentNetworkMethod.PORT_RANGE.getter)
    private val disk = listOf("pieces.memory.max", "network.max_open_files")
    private val downloads = listOf("directory.default", "system.file.allocate")
    private val ceilings = listOf(RTorrentNetworkMethod.GLOBAL_UPLOAD_CEILING.getter, RTorrentNetworkMethod.GLOBAL_DOWNLOAD_CEILING.getter)
    val settingKeys = rates + network + disk + downloads + ceilings + listOf(
        RTorrentNetworkMethod.UPLOAD_SLOTS.getter, RTorrentNetworkMethod.DOWNLOAD_SLOTS.getter,
        RTorrentNetworkMethod.SEED_PEERS.getter, RTorrentNetworkMethod.SEED_MINIMUM.getter,
        RTorrentNetworkMethod.NORMAL_MINIMUM.getter, RTorrentNetworkMethod.MINIMUM_UPLOAD_SLOTS.getter,
        RTorrentNetworkMethod.MINIMUM_DOWNLOAD_SLOTS.getter)

    fun panel(probe: RemoteProbe): List<Graded> {
        val settings = buildList {
            fun family(label: String, getters: List<String>, vararg edits: Pair<String, String>) {
                val read = listOf("system.multicall") + getters
                add(Feature(label, read))
                edits.forEach { (name, setter) -> add(Feature(name, read + setter)) }
            }
            family(tr("model.remote_capabilities.read_bandwidth_limits", "Read bandwidth limits"), rates,
                tr("model.remote_capabilities.edit_download_limit", "Edit download limit") to RTorrentNetworkMethod.DOWNLOAD_RATE.setter,
                tr("model.remote_capabilities.edit_upload_limit", "Edit upload limit") to RTorrentNetworkMethod.UPLOAD_RATE.setter)
            family(tr("model.remote_capabilities.read_network_settings", "Read network settings"), network,
                tr("model.remote_capabilities.edit_peer_exchange", "Edit peer exchange") to RTorrentNetworkMethod.PEER_EXCHANGE.setter,
                tr("model.remote_capabilities.edit_download_peer_limit", "Edit download peer limit") to RTorrentNetworkMethod.NORMAL_PEERS.setter)
            val peerRead = listOf("system.multicall") + network + listOf(RTorrentNetworkMethod.SEED_PEERS.getter,
                RTorrentNetworkMethod.SEED_MINIMUM.getter, RTorrentNetworkMethod.NORMAL_MINIMUM.getter)
            add(Feature(tr("model.remote_capabilities.edit_minimum_peers_per_transfer", "Edit minimum peers per transfer"), peerRead + RTorrentNetworkMethod.NORMAL_MINIMUM.setter))
            add(Feature(tr("model.remote_capabilities.edit_seed_peer_minimum", "Edit seed peer minimum"), peerRead + RTorrentNetworkMethod.SEED_MINIMUM.setter))
            add(Feature(tr("model.remote_capabilities.edit_seed_peer_default", "Edit seed peer default"), peerRead + RTorrentNetworkMethod.SEED_PEERS.setter))
            fun slots(direction: String, minimum: RTorrentNetworkMethod, maximum: RTorrentNetworkMethod,
                      ceiling: RTorrentNetworkMethod) {
                add(Feature(tr("model.remote_capabilities.edit_global_slot_ceiling", "Edit global {direction} slot ceiling", direction), listOf("system.multicall") + network + rates +
                    ceilings + ceiling.setter))
                val read = listOf("system.multicall") + network + listOf(minimum.getter, maximum.getter)
                add(Feature(tr("model.remote_capabilities.edit_default_slots", "Edit default {direction} slots", direction), read + maximum.setter))
                add(Feature(tr("model.remote_capabilities.edit_minimum_slots", "Edit minimum {direction} slots", direction), read + minimum.setter))
            }
            slots("download", RTorrentNetworkMethod.MINIMUM_DOWNLOAD_SLOTS, RTorrentNetworkMethod.DOWNLOAD_SLOTS,
                RTorrentNetworkMethod.GLOBAL_DOWNLOAD_CEILING)
            slots("upload", RTorrentNetworkMethod.MINIMUM_UPLOAD_SLOTS, RTorrentNetworkMethod.UPLOAD_SLOTS,
                RTorrentNetworkMethod.GLOBAL_UPLOAD_CEILING)
            family(tr("model.remote_capabilities.read_download_defaults", "Read download defaults"), downloads, tr("model.remote_capabilities.edit_default_folder", "Edit default folder") to "directory.default.set",
                tr("model.remote_capabilities.edit_disk_space_reservation", "Edit disk space reservation") to "system.file.allocate.set")
            family(tr("model.remote_capabilities.read_disk_settings", "Read disk settings"), disk, tr("model.remote_capabilities.edit_piece_memory_limit", "Edit piece memory limit") to "pieces.memory.max.set")
            if (io.github.gamesbyian.chunks.rpc.openFileLimitReadOnlyReason(probe.version) == null)
                add(Feature(tr("model.remote_capabilities.edit_open_file_limit", "Edit open-file limit"), listOf("system.multicall") + disk + "network.max_open_files.set"))
        }
        return gradeList(probe, features + settings)
    }

    fun grade(probe: RemoteProbe): List<Graded> = gradeList(probe, features)

    private fun gradeList(probe: RemoteProbe, checks: List<Feature>): List<Graded> {
        val methods = probe.advertisedMethods
        return checks.map { feature ->
            if (methods == null) Graded(feature, Status.UNKNOWN, emptyList())
            else {
                val missing = feature.methods.filter { it !in methods }
                Graded(feature, if (missing.isEmpty()) Status.ADVERTISED else Status.MISSING, missing)
            }
        }
    }

    fun summary(probe: RemoteProbe, graded: List<Graded>): String = when {
        probe.advertisedMethods == null ->
            tr("model.remote_capabilities.rtorrent_does_not_list_its_methods_so",
                "rTorrent {version} does not list its methods, so Chunks cannot pre-check features. Each action is still verified " +
                "when you use it.",
                probe.version)
        graded.all { it.status == Status.ADVERTISED } ->
            tr("model.remote_capabilities.rtorrent_advertises_every_method_checked_here_a",
                "rTorrent {version} advertises every method checked here. A proxy may still refuse some. Each action is verified when " +
                "you use it.",
                probe.version)
        else -> tr("model.remote_capabilities.rtorrent_feature_s_look_unavailable_on_this",
            "rTorrent {version}: {gradedCount} feature(s) look unavailable on this remote client.",
            probe.version, graded.count { it.status == Status.MISSING })
    }
}
