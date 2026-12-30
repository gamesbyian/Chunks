package io.github.gamesbyian.chunks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.CollectionMembershipRules

/**
 * Explicit Collections remain exclusively on this device. The storage key is
 * scoped to endpoint + account + verified infohash, matching transfer aliases.
 * No remote RPC, path renaming, tracker disclosure or filesystem operation.
 *
 * Collection names are user-entered text, never inferred/saved automatically.
 */
internal class TransferCollectionStore(context: Context) {
    companion object {
        // Every instance addresses the same process-local preferences file.
        private val editLock = Any()
        private val changes = MutableStateFlow(0L)
        val membershipRevision = changes.asStateFlow()
        // SharedPreferences commit(false) may already have changed the process cache.
        // A cached membership is not durable evidence until explicitly re-committed.
        private val unverifiedKeys = mutableSetOf<String>()

        /** Separate from every URL+account scope; no engine side effects. */
        const val LOCAL_ENGINE_SCOPE = "\u0001chunks-local-private-v1"
    }

    data class Observation(val names: List<String>, val writeUnverified: Boolean)

    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_collection_memberships_v1", Context.MODE_PRIVATE
    )

    /** Best-effort read-only projection for aggregate collection views; never edit authority. */
    fun forTransfer(scope: String, infoHash: String): List<String> =
        synchronized(editLock) { CollectionMembershipRules.ordered(readOrNull(key(scope, infoHash)).orEmpty()) }

    /** Strict observation; missing is empty, invalid data is unavailable, uncertain writes are flagged. */
    fun observeForEdit(scope: String, infoHash: String): Observation = synchronized(editLock) {
        val key = key(scope, infoHash)
        Observation(CollectionMembershipRules.ordered(read(key)), key in unverifiedKeys)
    }

    /** Confirmed read only; callers must not mistake an uncertain cached value for a durable one. */
    fun readForEdit(scope: String, infoHash: String): List<String> = observeForEdit(scope, infoHash).let {
        check(!it.writeUnverified) { "Membership write not verified" }
        it.names
    }

    fun add(scope: String, infoHash: String, name: String, authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key in unverifiedKeys) return@synchronized false
        val original = readOrNull(key) ?: return@synchronized false
        val updated = CollectionMembershipRules.add(original, name) ?: return@synchronized false
        if (!authorized()) return@synchronized false
        if (updated == original) return@synchronized true
        commit(mapOf(key to updated))
    }

    internal data class EarlierMemberships(
        val owner: LocalVerifiedInfohashes, val earlier: List<String>, val existing: List<String>
    ) {
        val available = earlier.filterNot { name -> existing.any { it.equals(name, ignoreCase = true) } }
        override fun toString() = "Earlier Local collections"
    }

    fun earlierMemberships(owner: LocalVerifiedInfohashes): EarlierMemberships? = synchronized(editLock) {
        val v1 = owner.identity.v1 ?: return@synchronized null
        if (owner.identity.v2 == null || owner.nativeRegistration.isBlank()) return@synchronized null
        val prior = observeForEdit(LOCAL_ENGINE_SCOPE, v1)
        val active = observeForEdit(LOCAL_ENGINE_SCOPE, owner.identity.encode())
        if (prior.writeUnverified || active.writeUnverified ||
            active.names.size >= CollectionMembershipRules.MAX_PER_TRANSFER) return@synchronized null
        EarlierMemberships(owner, prior.names, active.names).takeIf { it.available.isNotEmpty() }
    }

    fun copyMembership(review: EarlierMemberships, owner: LocalVerifiedInfohashes, name: String,
                       authorized: () -> Boolean): Boolean = synchronized(editLock) {
        if (owner != review.owner || name !in review.available || earlierMemberships(owner) != review)
            return@synchronized false
        placeAfterCompletion(owner.identity.encode(), name, authorized)
    }

    /** Keep manual edits ordered with this one locally reviewed, additive membership change. */
    fun placeAfterCompletion(identity: String, name: String, authorized: () -> Boolean): Boolean =
        synchronized(editLock) {
            add(LOCAL_ENGINE_SCOPE, identity, name, authorized) &&
                readForEdit(LOCAL_ENGINE_SCOPE, identity).any { it.equals(name, ignoreCase = true) }
        }

    /** One reviewed draft updates one stored membership set. */
    fun save(scope: String, infoHash: String, expected: List<String>, removals: Set<String>, additions: Set<String>,
             authorized: () -> Boolean): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key in unverifiedKeys) return@synchronized false
        val before = readOrNull(key) ?: return@synchronized false
        if (before != expected.toSet() || removals.any { name -> before.none { it.equals(name, ignoreCase = true) } })
            return@synchronized false
        var after = before.filterNot { saved -> removals.any { it.equals(saved, ignoreCase = true) } }.toSet()
        for (addition in additions) {
            after = CollectionMembershipRules.add(after, addition) ?: return@synchronized false
        }
        if (!authorized()) return@synchronized false
        after == before || commit(mapOf(key to after))
    }

    /**
     * Validate every reviewed member before opening an editor. An invalid or
     * uncertain member refuses the whole batch without silently applying a subset.
     */
    fun addBatch(scope: String, hashes: Collection<String>, proposedName: String): Boolean = synchronized(editLock) {
        if (scope.isBlank() || hashes.isEmpty() || hashes.size > 512) return@synchronized false
        val collection = CollectionMembershipRules.cleanName(proposedName) ?: return@synchronized false
        val keys = try {
            hashes.map { key(scope, it.trim()) }
        } catch (_: IllegalArgumentException) {
            return@synchronized false
        }
        if (keys.distinct().size != keys.size) return@synchronized false

        val updates = LinkedHashMap<String, Set<String>>()
        for (key in keys) {
            if (key in unverifiedKeys) return@synchronized false
            val before = readOrNull(key) ?: return@synchronized false
            val after = CollectionMembershipRules.add(before, collection) ?: return@synchronized false
            if (after != before) updates[key] = after
        }
        if (updates.isEmpty()) return@synchronized true
        commit(updates)
    }

    fun remove(scope: String, infoHash: String, name: String, authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key in unverifiedKeys) return@synchronized false
        val original = readOrNull(key) ?: return@synchronized false
        if (original.none { it.equals(name, ignoreCase = true) }) return@synchronized false
        if (!authorized()) return@synchronized false
        commit(mapOf(key to CollectionMembershipRules.remove(original, name)))
    }

    /** Explicit recovery of the exact displayed set, never a stale automatic retry. */
    fun confirmObserved(scope: String, infoHash: String, expected: List<String>,
                        authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key !in unverifiedKeys) return@synchronized false
        val current = readOrNull(key) ?: return@synchronized false
        if (CollectionMembershipRules.ordered(current) != expected) return@synchronized false
        if (!authorized()) return@synchronized false
        commit(mapOf(key to current))
    }

    /** Called only under the shared edit lock; false/exception leaves each affected key fenced. */
    private fun commit(updates: Map<String, Set<String>>): Boolean {
        unverifiedKeys.addAll(updates.keys)
        return try {
            val editor = prefs.edit()
            for ((key, members) in updates) {
                if (members.isEmpty()) editor.remove(key)
                else editor.putStringSet(key, members.toHashSet())
            }
            val verified = editor.commit() && updates.all { (key, members) -> read(key) == members }
            if (verified) unverifiedKeys.removeAll(updates.keys)
            verified
        } catch (_: RuntimeException) {
            false
        } finally {
            // Even a failed commit can change the preferences cache.
            changes.value++
        }
    }

    private fun read(key: String): Set<String> {
        val stored = prefs.getStringSet(key, null)?.toSet().orEmpty()
        // Never normalize malformed stored state into a silently writable subset.
        check(stored.size <= CollectionMembershipRules.MAX_PER_TRANSFER &&
            stored.all { CollectionMembershipRules.cleanName(it) == it } &&
            CollectionMembershipRules.ordered(stored).size == stored.size) {
            "Invalid stored collection membership"
        }
        return stored
    }

    private fun readOrNull(key: String): Set<String>? =
        try { read(key) } catch (_: ClassCastException) { null } catch (_: IllegalStateException) { null }

    private fun key(scope: String, infoHash: String): String =
        "membership_" + privateTransferRecordKey(scope, infoHash)
}
