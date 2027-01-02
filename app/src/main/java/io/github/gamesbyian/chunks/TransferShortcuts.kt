package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** Device-local navigation only. It stores exact identities and sequence, never observed names,
 * paths, timestamps or engine settings. The host application disables Android backup. */
internal class TransferShortcuts(context: Context) {
    data class Snapshot(val pins: List<UnifiedTransferKey> = emptyList(), val recent: List<UnifiedTransferKey> = emptyList())
    data class Edit(val saved: Boolean, val snapshot: Snapshot?)

    private val prefs = context.applicationContext.getSharedPreferences("chunks-transfer-shortcuts-v1", Context.MODE_PRIVATE)

    fun read(): Snapshot? = persistence.read(prefs, ::read)

    /** What is stored now and after every later change, whichever part of the app made it. Null while it cannot be read. */
    fun observe(): Flow<Snapshot?> = callbackFlow {
        val changed = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        prefs.registerOnSharedPreferenceChangeListener(changed)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(changed) }
    }.conflate().map { read() }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun setPinned(key: UnifiedTransferKey, pinned: Boolean, authorized: () -> Boolean): Edit = edit { current ->
        when {
            !EnvironmentId.isStoredKey(key.environment.value) || !authorized() -> null
            (key in current.pins) == pinned -> current
            pinned && current.pins.size == MAX_PINS -> null
            else -> current.copy(pins = if (pinned) current.pins + key else current.pins - key)
        }
    }

    fun recordOpened(key: UnifiedTransferKey, authorized: () -> Boolean): Edit = edit { current ->
        when {
            !EnvironmentId.isStoredKey(key.environment.value) || !authorized() -> null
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

    private fun edit(update: (Snapshot) -> Snapshot?): Edit {
        val result = persistence.edit(prefs, ::read, update, write)
        return Edit(result.saved, result.snapshot)
    }

    companion object {
        const val MAX_PINS = 24
        const val MAX_RECENT = 12
        private val persistence = ConfirmedPreferenceEdits<Snapshot>()
        private val write: SharedPreferences.Editor.(Snapshot?, Snapshot) -> Unit = { before, after ->
            if (before?.pins != after.pins) putString("pins", encode(after.pins))
            if (before?.recent != after.recent) putString("recent", encode(after.recent))
        }

        private fun read(prefs: SharedPreferences): Snapshot? {
            return try {
                val pins = decode(prefs.getString("pins", null), MAX_PINS) ?: return null
                val recent = decode(prefs.getString("recent", null), MAX_RECENT) ?: return null
                Snapshot(pins, recent)
            } catch (_: ClassCastException) {
                null
            }
        }

        private fun encode(values: List<UnifiedTransferKey>): String =
            values.joinToString("\n") { "${it.environment.value} ${it.storedIdentity()}" }

        private fun decode(value: String?, limit: Int): List<UnifiedTransferKey>? {
            if (value.isNullOrEmpty()) return emptyList()
            if (value.length > limit * 173) return null
            val lines = value.split('\n')
            if (lines.size > limit) return null
            val keys = lines.map { line ->
                val parts = line.split(' ')
                if (parts.size != 2 || !EnvironmentId.isStoredKey(parts[0])) return null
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
                    if (!source.canClaimCompleteLiveInventory ||
                        EnvironmentSnapshots.serverInventoryIsOutOfDate(source.observedAtEpochMillis, now)) continue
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
