package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** Device-local navigation only. It stores exact identities and sequence, never observed names,
 * paths, timestamps or engine settings. The host application disables Android backup. */
internal class TransferShortcuts(context: Context) {
    data class Snapshot(val pins: List<UnifiedTransferKey> = emptyList(), val recent: List<UnifiedTransferKey> = emptyList())
    data class Edit(val saved: Boolean, val snapshot: Snapshot?)

    private val prefs = context.applicationContext.getSharedPreferences("chunks-transfer-shortcuts-v1", Context.MODE_PRIVATE)

    fun read(): Snapshot? = synchronized(lock) { readLocked() }

    fun setPinned(key: UnifiedTransferKey, pinned: Boolean, authorized: () -> Boolean): Edit = edit { current ->
        when {
            !TransferListSortStore.validEnvironment(key.environment.value) || !authorized() -> null
            (key in current.pins) == pinned -> current
            pinned && current.pins.size == MAX_PINS -> null
            else -> current.copy(pins = if (pinned) current.pins + key else current.pins - key)
        }
    }

    fun recordOpened(key: UnifiedTransferKey, authorized: () -> Boolean): Edit = edit { current ->
        when {
            !TransferListSortStore.validEnvironment(key.environment.value) || !authorized() -> null
            current.recent.firstOrNull() == key -> current
            else -> current.copy(recent = (listOf(key) + (current.recent - key)).take(MAX_RECENT))
        }
    }

    fun clearRecents(): Edit = edit { it.copy(recent = emptyList()) }

    /** F07.10: a forgotten account leaves no pinned or recent transfer behind. Other accounts are untouched. */
    fun forgetAccount(environment: EnvironmentId): Boolean = edit { current ->
        Snapshot(current.pins.filterNot { it.environment == environment },
            current.recent.filterNot { it.environment == environment })
    }.saved

    fun removePinned(reviewed: List<UnifiedTransferKey>, observedUnavailable: () -> Boolean): Edit = edit { current ->
        if (reviewed.isEmpty() || !current.pins.containsAll(reviewed) || !observedUnavailable()) null
        else current.copy(pins = current.pins - reviewed.toSet())
    }

    private fun readLocked(): Snapshot? {
        return try {
            pendingCommit[prefs] ?: run {
                val pins = decode(prefs.getString("pins", null), MAX_PINS) ?: return null
                val recent = decode(prefs.getString("recent", null), MAX_RECENT) ?: return null
                Snapshot(pins, recent)
            }
        } catch (_: ClassCastException) {
            null
        }
    }

    private fun edit(update: (Snapshot) -> Snapshot?): Edit = synchronized(lock) {
        val current = readLocked() ?: return@synchronized Edit(false, null)
        val next = update(current) ?: return@synchronized Edit(false, current)
        // A failed commit can change the preferences cache. Repair both keys from the confirmed
        // before-image on the next accepted edit. Ordinary edits encode only their changed keys.
        val repair = prefs in pendingCommit
        if (next == current && !repair) return@synchronized Edit(true, current)
        val saved = try {
            prefs.edit().apply {
                if (repair || next.pins != current.pins) putString("pins", encode(next.pins))
                if (repair || next.recent != current.recent) putString("recent", encode(next.recent))
            }.commit()
        } catch (_: RuntimeException) { false }
        if (saved) {
            pendingCommit.remove(prefs)
            Edit(true, next)
        } else {
            pendingCommit[prefs] = current
            Edit(false, current)
        }
    }

    companion object {
        const val MAX_PINS = 24
        const val MAX_RECENT = 12
        private val lock = Any()
        private val pendingCommit = java.util.WeakHashMap<android.content.SharedPreferences, Snapshot>()

        private fun encode(values: List<UnifiedTransferKey>): String =
            values.joinToString("\n") { "${it.environment.value} ${it.storedIdentity()}" }

        private fun decode(value: String?, limit: Int): List<UnifiedTransferKey>? {
            if (value.isNullOrEmpty()) return emptyList()
            if (value.length > limit * 173) return null
            val lines = value.split('\n')
            if (lines.size > limit) return null
            val keys = lines.map { line ->
                val parts = line.split(' ')
                if (parts.size != 2 || !TransferListSortStore.validEnvironment(parts[0])) return null
                try {
                    val key = UnifiedTransferKey.restore(EnvironmentId(parts[0]), parts[1])
                    if (key.storedIdentity() != parts[1]) return null
                    key
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            return keys.takeIf { it.size == it.toSet().size }
        }

        /** Only an exact, fresh owner observation supplies a label or a navigation target. */
        fun resolve(
            keys: Collection<UnifiedTransferKey>,
            sources: List<EnvironmentTransferSnapshot>,
            now: Long
        ): Map<UnifiedTransferKey, UnifiedTransferObservation> {
            if (keys.isEmpty()) return emptyMap()
            val wanted = keys.toSet()
            val byEnvironment = sources.groupBy { it.environment }
            return buildMap {
                val ambiguous = mutableSetOf<UnifiedTransferKey>()
                for (environment in wanted.mapTo(mutableSetOf()) { it.environment }) {
                    val source = byEnvironment[environment]?.singleOrNull() ?: continue
                    if (!source.canClaimCompleteLiveInventory || source.observedAtEpochMillis?.let {
                            it < 0L || it > now || now - it > EnvironmentSnapshots.SERVER_INVENTORY_FRESH_MS
                        } != false) continue
                    for (row in source.transfers) {
                        val key = row.privateRecordKey ?: continue
                        if (key in wanted && row.metadataPending != true) {
                            if (put(key, row) != null) ambiguous += key
                        }
                    }
                }
                for (key in ambiguous) remove(key)
            }
        }
    }
}
