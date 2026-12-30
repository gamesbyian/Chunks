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

    private val prefs = context.applicationContext.getSharedPreferences("chunks-transfer-shortcuts-v1", Context.MODE_PRIVATE)

    fun read(): Snapshot? = synchronized(lock) { readLocked() }

    fun setPinned(key: UnifiedTransferKey, pinned: Boolean, authorized: () -> Boolean): Boolean = synchronized(lock) {
        val current = readLocked() ?: return false
        if (!TransferListSortStore.validEnvironment(key.environment.value) || !authorized()) return false
        val present = key in current.pins
        if (present == pinned) return true
        if (pinned && current.pins.size == MAX_PINS) return false
        writeLocked(current.copy(pins = if (pinned) current.pins + key else current.pins - key))
    }

    fun recordOpened(key: UnifiedTransferKey, authorized: () -> Boolean): Boolean = synchronized(lock) {
        val current = readLocked() ?: return false
        if (!TransferListSortStore.validEnvironment(key.environment.value) || !authorized()) return false
        val recent = (listOf(key) + (current.recent - key)).take(MAX_RECENT)
        if (recent == current.recent) true else writeLocked(current.copy(recent = recent))
    }

    fun clearRecents(): Boolean = synchronized(lock) {
        val current = readLocked() ?: return false
        writeLocked(current.copy(recent = emptyList()))
    }

    /** F07.10: a forgotten account leaves no pinned or recent transfer behind. Other accounts are untouched. */
    fun forgetAccount(environment: EnvironmentId): Boolean = synchronized(lock) {
        val current = readLocked() ?: return false
        val next = Snapshot(current.pins.filterNot { it.environment == environment },
            current.recent.filterNot { it.environment == environment })
        next == current || writeLocked(next)
    }

    fun removePinned(reviewed: List<UnifiedTransferKey>, observedUnavailable: () -> Boolean): Boolean = synchronized(lock) {
        val current = readLocked() ?: return false
        if (reviewed.isEmpty() || !current.pins.containsAll(reviewed) || !observedUnavailable()) return false
        writeLocked(current.copy(pins = current.pins - reviewed.toSet()))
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

    private fun writeLocked(value: Snapshot): Boolean {
        // After a failed durable commit SharedPreferences can still expose the attempted
        // value in memory. Keep the last confirmed snapshot until the next successful commit.
        val confirmed = readLocked() ?: return false
        return try {
            val saved = prefs.edit().putString("pins", encode(value.pins))
                .putString("recent", encode(value.recent)).commit()
            if (saved) pendingCommit.remove(prefs) else pendingCommit[prefs] = confirmed
            saved
        } catch (_: RuntimeException) {
            pendingCommit[prefs] = confirmed
            false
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
