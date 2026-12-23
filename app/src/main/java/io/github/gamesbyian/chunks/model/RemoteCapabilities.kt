package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.RemoteProbe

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
    private val rates = listOf("throttle.global_down.max_rate", "throttle.global_up.max_rate")
    private val network = listOf("protocol.pex", "throttle.max_peers.normal", "network.port_range")
    private val disk = listOf("pieces.memory.max", "network.max_open_files")
    private val downloads = listOf("directory.default", "system.file.allocate")
    private val ceilings = listOf("throttle.max_uploads.global", "throttle.max_downloads.global")
    val settingKeys = rates + network + disk + downloads + ceilings + listOf("throttle.max_uploads", "throttle.max_downloads", "throttle.max_peers.seed", "throttle.min_peers.seed", "throttle.min_peers.normal", "throttle.min_uploads", "throttle.min_downloads")

    fun panel(probe: RemoteProbe): List<Graded> {
        val settings = buildList {
            fun family(label: String, getters: List<String>, vararg edits: Pair<String, String>) {
                val read = listOf("system.multicall") + getters
                add(Feature(label, read))
                edits.forEach { (name, setter) -> add(Feature(name, read + setter)) }
            }
            family("Read bandwidth limits", rates,
                "Edit download limit" to "throttle.global_down.max_rate.set_kb",
                "Edit upload limit" to "throttle.global_up.max_rate.set_kb")
            family("Read network settings", network,
                "Edit peer exchange" to "protocol.pex.set",
                "Edit download peer limit" to "throttle.max_peers.normal.set")
            add(Feature("Edit minimum peers per transfer", listOf("system.multicall") + network +
                listOf("throttle.max_peers.seed", "throttle.min_peers.seed", "throttle.min_peers.normal", "throttle.min_peers.normal.set")))
            add(Feature("Edit seed peer minimum", listOf("system.multicall") + network +
                listOf("throttle.max_peers.seed", "throttle.min_peers.seed", "throttle.min_peers.normal", "throttle.min_peers.seed.set")))
            add(Feature("Edit seed peer default", listOf("system.multicall") + network +
                listOf("throttle.max_peers.seed", "throttle.min_peers.seed", "throttle.min_peers.normal", "throttle.max_peers.seed.set")))
            for (direction in listOf("download", "upload")) {
                val minimum = "throttle.min_${direction}s"
                val maximum = "throttle.max_${direction}s"
                add(Feature("Edit global $direction slot ceiling", listOf("system.multicall") + network + rates +
                    ceilings + "$maximum.global.set"))
                val read = listOf("system.multicall") + network + listOf(minimum, maximum)
                add(Feature("Edit default $direction slots", read + "$maximum.set"))
                add(Feature("Edit minimum $direction slots", read + "$minimum.set"))
            }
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
