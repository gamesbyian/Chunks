package io.github.gamesbyian.chunks.rpc

/**
 * O042 / F05.09: a bounded connection preset for a remote client. A preset moves only the client's own peer limits
 * and, where the client reports them, its upload slots; every other setting is left exactly as reviewed. Values are
 * fixed and stated with their reason, never inferred or tuned automatically.
 */
internal enum class ClientConnectionPreset(
    val label: String,
    val reason: String,
    /** More only ever raises a limit and leaves an unlimited one alone; Lighter only ever lowers. */
    private val raises: Boolean,
    private val peersGlobal: Long,
    private val peersPerTorrent: Long,
    private val slotsGlobal: Long,
    private val slotsPerTorrent: Long
) {
    LIGHTER("Lighter on the client", "Fewer connections and upload slots: less load on the client's CPU, memory " +
        "and network. Large swarms are usually slower.", false, 100, 30, 8, 3),
    MORE("More connections", "More connections and upload slots: can help large swarms on a fast connection, and " +
        "uses more of the client's CPU, memory and network.", true, 800, 150, 30, 8);

    /**
     * The changes this preset makes to [reviewed], in a fixed order, for the limits the client has and only in the
     * preset's direction: a limit already at or past the preset's value is left as it is. Where the client keeps its
     * own minimum under a limit (stock rTorrent asks for at least 100 peers), Lighter stops there and keeps the minimum.
     */
    fun changes(reviewed: NativeNetwork): List<Pair<NetworkField, NetworkTarget>> = ORDER.mapNotNull { field ->
        val limit = ClientNetworkEditor.limitOf(reviewed, field) ?: return@mapNotNull null
        val preset = when (field) {
            NetworkField.PEERS_GLOBAL -> peersGlobal
            NetworkField.PEERS_PER_TORRENT -> peersPerTorrent
            NetworkField.UPLOAD_SLOTS_GLOBAL -> slotsGlobal
            else -> slotsPerTorrent
        }
        val value = maxOf(preset, ClientNetworkEditor.lowest(reviewed, field))
        val moves = if (raises) limit.limited && limit.count < value else !limit.limited || limit.count > value
        if (moves) field to NetworkTarget.Count(value) else null
    }

    companion object {
        /** The fields a preset or its reversal may change; nothing else. */
        val ORDER = listOf(NetworkField.PEERS_GLOBAL, NetworkField.PEERS_PER_TORRENT,
            NetworkField.UPLOAD_SLOTS_GLOBAL, NetworkField.UPLOAD_SLOTS_PER_TORRENT)

        /** Whether [reviewed] has anything a preset can change. */
        fun available(reviewed: NativeNetwork) = ORDER.any { ClientNetworkEditor.present(reviewed, it) }

        /** The changes that put [current] back to the exact values of [before], unlimited included. */
        fun reversal(before: NativeNetwork, current: NativeNetwork): List<Pair<NetworkField, NetworkTarget>> =
            ORDER.mapNotNull { field ->
                val limit = ClientNetworkEditor.limitOf(before, field) ?: return@mapNotNull null
                if (!ClientNetworkEditor.present(current, field)) return@mapNotNull null
                field to (if (limit.limited) NetworkTarget.Count(limit.count) else NetworkTarget.Unlimited)
            }.filterNot { (field, target) -> ClientNetworkEditor.satisfies(current, field, target) }
    }
}

/**
 * Applies several network changes as a sequence of single verified edits. Each step is compared against the state
 * the previous step read back, so nothing is written over a change made elsewhere, and the run stops at the first
 * step that is not verified: later steps are never sent after an unconfirmed one, and nothing is retried.
 */
internal class ClientConnectionPresetRunner(private val editor: ClientNetworkEditor) {
    data class Run(
        /** The fields the client confirmed changing, in order. */
        val applied: List<NetworkField>,
        /** The step that was not verified, or null when every step was. */
        val stoppedAt: NetworkField?,
        /** That step's outcome; for a complete run, the last confirmed reading. */
        val outcome: SettingEditOutcome<NativeNetwork>
    )

    suspend fun run(
        reviewed: NativeNetwork, changes: List<Pair<NetworkField, NetworkTarget>>, progress: (Run) -> Unit = {}
    ): Run {
        var current = reviewed
        val applied = mutableListOf<NetworkField>()
        for ((field, target) in changes) {
            when (val outcome = editor.apply(current, field, target)) {
                is SettingEditOutcome.Verified -> { applied += field; current = outcome.observed }
                is SettingEditOutcome.Unchanged -> current = outcome.observed
                else -> return Run(applied.toList(), field, outcome).also(progress)
            }
            progress(Run(applied.toList(), null, SettingEditOutcome.Verified(current)))
        }
        val last: SettingEditOutcome<NativeNetwork> =
            if (applied.isEmpty()) SettingEditOutcome.Unchanged(current) else SettingEditOutcome.Verified(current)
        return Run(applied.toList(), null, last)
    }
}

/**
 * O042: the exact values a client reported before its last confirmed connection preset, kept for
 * this app process only, so Go back is still offered after leaving and reopening the client's
 * settings. Keys name one exact verified client (a reconnect or re-verification starts afresh), and
 * nothing is written to disk: after Chunks closes, Go back is no longer offered.
 */
internal object ConnectionPresetJournal {
    private val earlier = HashMap<String, NativeNetwork>()

    @Synchronized fun earlier(key: String): NativeNetwork? = earlier[key]

    @Synchronized fun record(key: String, values: NativeNetwork?) {
        if (values == null) earlier.remove(key) else earlier[key] = values
    }

    @Synchronized internal fun clearForTest() = earlier.clear()
}
