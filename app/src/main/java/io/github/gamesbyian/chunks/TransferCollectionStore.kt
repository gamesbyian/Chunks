package io.github.gamesbyian.chunks

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.CollectionMembershipRules
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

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

        private fun validatedStored(value: Any?): Set<String> {
            if (value == null) return emptySet()
            check(value is Set<*> && value.size <= CollectionMembershipRules.MAX_PER_TRANSFER) {
                tr("transfer_collection_store.invalid_stored_collection_membership", "Invalid stored collection membership")
            }
            val keys = HashSet<String>(value.size)
            for (member in value) {
                check(member is String && CollectionMembershipRules.cleanName(member) == member &&
                    keys.add(CollectionMembershipRules.nameKey(member))) { tr("transfer_collection_store.invalid_stored_collection_membership",
                        "Invalid stored collection membership") }
            }
            // Android's stored sets are borrowed read-only. Edits always take a copy.
            @Suppress("UNCHECKED_CAST")
            return value as Set<String>
        }

        private fun orderedStored(value: Any?): List<String> = validatedStored(value).sortedWith(String.CASE_INSENSITIVE_ORDER)

        private inline fun orderedOrEmpty(value: () -> Any?): List<String> =
            try { orderedStored(value()) } catch (_: ClassCastException) { emptyList() }
            catch (_: IllegalStateException) { emptyList() }

        /** Separate from every URL+account scope; no engine side effects. */
        const val LOCAL_ENGINE_SCOPE = "\u0001chunks-local-private-v1"
    }

    data class Observation(val names: List<String>, val writeUnverified: Boolean)

    private val prefs = context.applicationContext.getSharedPreferences(
        "chunks_collection_memberships_v1", Context.MODE_PRIVATE
    )

    /** Best-effort read-only projection for aggregate collection views; never edit authority. */
    fun forTransfer(scope: String, infoHash: String): List<String> =
        synchronized(editLock) { orderedOrEmpty { prefs.getStringSet(key(scope, infoHash), null) } }

    /** One detached preference observation for a cancellable Local, rTorrent or Combined projection. */
    internal class Inventory(private val entries: Map<String, *>) {
        private val digest by lazy(LazyThreadSafetyMode.NONE) { MessageDigest.getInstance("SHA-256") }

        fun forTransfer(scope: String, identity: String): List<String> {
            if (entries.isEmpty()) return emptyList()
            val key = "membership_" + privateTransferRecordKey(scope, identity, digest)
            return orderedOrEmpty { entries[key] }
        }
    }

    internal fun inventory(): Inventory = synchronized(editLock) { Inventory(prefs.all) }

    /** Strict observation; missing is empty, invalid data is unavailable, uncertain writes are flagged. */
    fun observeForEdit(scope: String, infoHash: String): Observation = synchronized(editLock) {
        val key = key(scope, infoHash)
        Observation(orderedStored(prefs.getStringSet(key, null)), key in unverifiedKeys)
    }

    /** Confirmed read only; callers must not mistake an uncertain cached value for a durable one. */
    fun readForEdit(scope: String, infoHash: String): List<String> = observeForEdit(scope, infoHash).let {
        check(!it.writeUnverified) { tr("transfer_collection_store.membership_write_not_verified", "Membership write not verified") }
        it.names
    }

    fun add(scope: String, infoHash: String, name: String, authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key in unverifiedKeys) return@synchronized false
        val original = readOrNull(key) ?: return@synchronized false
        val clean = CollectionMembershipRules.cleanName(name) ?: return@synchronized false
        val updated = original.toMutableSet()
        if (!CollectionMembershipRules.addValidatedName(updated, clean)) return@synchronized false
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
        val v1 = owner.earlierV1 ?: return@synchronized null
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
        val after = before.filterNotTo(LinkedHashSet()) { saved -> removals.any { it.equals(saved, ignoreCase = true) } }
        for (addition in additions) {
            val clean = CollectionMembershipRules.cleanName(addition) ?: return@synchronized false
            if (!CollectionMembershipRules.addValidatedName(after, clean)) return@synchronized false
        }
        if (!authorized()) return@synchronized false
        after == before || commit(mapOf(key to after))
    }

    /**
     * Validate every reviewed member before opening an editor. An invalid or
     * uncertain member refuses the whole batch without silently applying a subset.
     * Success confirms existing memberships while holding the edit lock and
     * freshly reads back every changed set after commit.
     */
    fun addBatch(scope: String, hashes: Collection<String>, proposedName: String): Boolean =
        addBatch(hashes.map { CollectionMembershipOwner(scope, it.trim()) }, proposedName)

    fun addBatch(owners: Collection<CollectionMembershipOwner>, proposedName: String,
                 authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        if (owners.isEmpty() || owners.size > 512 || owners.any { it.scope.isBlank() }) return@synchronized false
        val collection = CollectionMembershipRules.cleanName(proposedName) ?: return@synchronized false
        val keys = try {
            val digest = MessageDigest.getInstance("SHA-256")
            owners.map { "membership_" + privateTransferRecordKey(it.scope, it.identity, digest) }
        } catch (_: IllegalArgumentException) {
            return@synchronized false
        }
        if (keys.distinct().size != keys.size) return@synchronized false

        val updates = LinkedHashMap<String, Set<String>>()
        for (key in keys) {
            if (key in unverifiedKeys) return@synchronized false
            val before = readOrNull(key) ?: return@synchronized false
            val after = before.toMutableSet()
            if (!CollectionMembershipRules.addValidatedName(after, collection)) return@synchronized false
            if (after != before) updates[key] = after
        }
        if (!authorized()) return@synchronized false
        if (updates.isEmpty()) return@synchronized true
        commit(updates)
    }

    fun remove(scope: String, infoHash: String, name: String, authorized: () -> Boolean = { true }): Boolean = synchronized(editLock) {
        val key = key(scope, infoHash)
        if (key in unverifiedKeys) return@synchronized false
        val original = readOrNull(key) ?: return@synchronized false
        if (original.none { it.equals(name, ignoreCase = true) }) return@synchronized false
        if (!authorized()) return@synchronized false
        commit(mapOf(key to CollectionMembershipRules.removeValidatedName(original, name)))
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

    private fun read(key: String): Set<String> = validatedStored(prefs.getStringSet(key, null))

    private fun readOrNull(key: String): Set<String>? =
        try { read(key) } catch (_: ClassCastException) { null } catch (_: IllegalStateException) { null }

    private fun key(scope: String, infoHash: String): String =
        "membership_" + privateTransferRecordKey(scope, infoHash)
}
