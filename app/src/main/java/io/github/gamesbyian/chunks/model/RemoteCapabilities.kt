package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteProbe
import io.github.gamesbyian.chunks.rpc.RTorrentNetworkMethod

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

    val features = listOf(
        Feature("Transfer list", listOf("d.multicall2", "d.hash", "d.name"), EnvironmentOperation.LIST),
        // These are separate protocol routes, not an all-or-nothing Add bundle.
        // The ruTorrent HTTP upload form cannot be inferred from XML-RPC introspection.
        Feature("Add magnet via XML-RPC", listOf("d.multicall2", "d.name", "load.verbose"), EnvironmentOperation.ADD_MAGNET),
        Feature("Add .torrent via XML-RPC", listOf("d.multicall2", "d.name", "load.raw_verbose"), EnvironmentOperation.ADD_TORRENT_FILE),
        Feature("Use remote default Add folder", listOf("directory.default"), EnvironmentOperation.SERVER_DEFAULT_ADD_FOLDER),
        // Acknowledged d.state alone cannot verify either lifecycle direction:
        // both Start and Stop inspect the independent engine-active getter.
        Feature("Start and stop", listOf("d.open", "d.start", "d.resume", "d.stop", "d.close", "d.state", "d.is_active"), EnvironmentOperation.START_STOP),
        Feature("File list and priorities", listOf("f.multicall", "f.priority.set", "d.update_priorities"), EnvironmentOperation.FILE_PRIORITIES),
        Feature("Tracker health", listOf("d.hash", "d.tracker_size", "t.multicall"), EnvironmentOperation.TRACKER_HEALTH),
        // Erase requires main-view preflight and exact d.hash readback,
        // not merely an advertised d.erase setter.
        Feature("Remove from remote session", listOf("d.multicall2", "d.hash", "d.erase"), EnvironmentOperation.SESSION_REMOVE),
        // Announced/bound address getters are optional; the web hostname can be a fallback.
        Feature("Copy files to this device", listOf("network.listen.port", "d.is_private", "d.is_active"), EnvironmentOperation.COPY_TO_LOCAL),
        Feature("Finish in Order", listOf("d.hash", "f.multicall", "f.priority.set", "d.update_priorities", "d.bitfield", "d.size_chunks"), EnvironmentOperation.FINISH_IN_ORDER)
    )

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
            family("Read bandwidth limits", rates,
                "Edit download limit" to RTorrentNetworkMethod.DOWNLOAD_RATE.setter,
                "Edit upload limit" to RTorrentNetworkMethod.UPLOAD_RATE.setter)
            family("Read network settings", network,
                "Edit peer exchange" to RTorrentNetworkMethod.PEER_EXCHANGE.setter,
                "Edit download peer limit" to RTorrentNetworkMethod.NORMAL_PEERS.setter)
            val peerRead = listOf("system.multicall") + network + listOf(RTorrentNetworkMethod.SEED_PEERS.getter,
                RTorrentNetworkMethod.SEED_MINIMUM.getter, RTorrentNetworkMethod.NORMAL_MINIMUM.getter)
            add(Feature("Edit minimum peers per transfer", peerRead + RTorrentNetworkMethod.NORMAL_MINIMUM.setter))
            add(Feature("Edit seed peer minimum", peerRead + RTorrentNetworkMethod.SEED_MINIMUM.setter))
            add(Feature("Edit seed peer default", peerRead + RTorrentNetworkMethod.SEED_PEERS.setter))
            fun slots(direction: String, minimum: RTorrentNetworkMethod, maximum: RTorrentNetworkMethod,
                      ceiling: RTorrentNetworkMethod) {
                add(Feature("Edit global $direction slot ceiling", listOf("system.multicall") + network + rates +
                    ceilings + ceiling.setter))
                val read = listOf("system.multicall") + network + listOf(minimum.getter, maximum.getter)
                add(Feature("Edit default $direction slots", read + maximum.setter))
                add(Feature("Edit minimum $direction slots", read + minimum.setter))
            }
            slots("download", RTorrentNetworkMethod.MINIMUM_DOWNLOAD_SLOTS, RTorrentNetworkMethod.DOWNLOAD_SLOTS,
                RTorrentNetworkMethod.GLOBAL_DOWNLOAD_CEILING)
            slots("upload", RTorrentNetworkMethod.MINIMUM_UPLOAD_SLOTS, RTorrentNetworkMethod.UPLOAD_SLOTS,
                RTorrentNetworkMethod.GLOBAL_UPLOAD_CEILING)
            family("Read download defaults", downloads, "Edit default folder" to "directory.default.set",
                "Edit disk space reservation" to "system.file.allocate.set")
            family("Read disk settings", disk, "Edit piece memory limit" to "pieces.memory.max.set")
            if (io.github.gamesbyian.chunks.rpc.openFileLimitReadOnlyReason(probe.version) == null)
                add(Feature("Edit open-file limit", listOf("system.multicall") + disk + "network.max_open_files.set"))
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
            "rTorrent ${probe.version} does not list its methods, so Chunks cannot pre-check features. " +
                "Each action is still verified when you use it."
        graded.all { it.status == Status.ADVERTISED } ->
            "rTorrent ${probe.version} advertises every method checked here. A proxy may still refuse some. " +
                "Each action is verified when you use it."
        else -> "rTorrent ${probe.version}: ${graded.count { it.status == Status.MISSING }} feature(s) look " +
            "unavailable on this remote client."
    }
}
