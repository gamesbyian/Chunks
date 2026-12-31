package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.model.UniversalAddSource
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.engine.LocalVerifiedInfohashes
import io.github.gamesbyian.chunks.model.TorrentIdentity
import androidx.compose.runtime.mutableIntStateOf
import io.github.gamesbyian.chunks.model.AliasReviewWrite
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.model.TransferDisplayNames
import java.security.MessageDigest
import java.util.Locale

/**
 * Device-local, Chunks-owned aliases. Preference keys are fingerprints of the connected endpoint
 * and infohash, never torrent names, credentials, metainfo or remote paths.
 * The UI includes the authenticated account name in the scope so two accounts at one RPC URL
 * cannot accidentally share aliases. The scope itself is fingerprinted, not persisted directly.
 *
 * Protocol profiles can also use their exact stable scope. Alias edits only change Chunks display names.
 */
internal class TransferAliasStore(context: Context) {
    companion object {
        private val currentRevision = mutableIntStateOf(0)
        // All UI/store instances share the same preferences file. A Move's
        // "copy only if target is absent" must be atomic against manual edits.
        private val aliasWriteLock = Any()
        val revision: Int get() = currentRevision.intValue
        private fun changed() { currentRevision.intValue++ }
    }

    private val preferences = context.applicationContext.getSharedPreferences(
        "chunks_display_aliases_v1", Context.MODE_PRIVATE
    )

    private fun pendingAlias(scope: String, hash: String, storageKey: String): String? =
        if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && hash.startsWith("1:"))
            "pending_topics_$storageKey" else null

    fun get(endpoint: String, hash: String): String? {
        val storageKey = key(endpoint, hash)
        val stored = preferences.getString(storageKey, null)
            ?: pendingAlias(endpoint, hash, storageKey)?.let { preferences.getString(it, null) }
            ?: return null
        return runCatching { TransferDisplayNames.validateAlias(stored) }.getOrNull()
    }

    /**
     * One preferences snapshot for a scoped set of transfer identities. This
     * can hash thousands of keys, so callers MUST run it off the UI thread.
     * Malformed persisted aliases are ignored rather than displayed.
     */
    fun getBatch(requests: Set<CombinedAliasRequest>, checkActive: () -> Unit = {}): Map<CombinedAliasRequest, String> =
        readBatch(requests, checkActive) { stored, request, digest ->
            storedAlias(stored, request.aliasScope, request.key.storedIdentity(), digest)
        }

    /** One view of the stored aliases for an authenticated inventory, keyed by its original hash spellings. */
    fun getBatch(scope: String, hashes: Set<String>, checkActive: () -> Unit): Map<String, String> {
        if (scope.isBlank()) return emptyMap()
        return readBatch(hashes, checkActive) { stored, hash, digest -> storedAlias(stored, scope, hash, digest) }
    }

    private fun <K> readBatch(
        requests: Set<K>,
        checkActive: () -> Unit,
        aliasOf: (Map<String, *>, K, MessageDigest) -> String?
    ): Map<K, String> {
        if (requests.isEmpty()) return emptyMap()
        val stored = preferences.all
        if (stored.isEmpty()) return emptyMap()
        val digest = MessageDigest.getInstance("SHA-256")
        return buildMap {
            requests.forEach { request ->
                checkActive()
                aliasOf(stored, request, digest)?.let { put(request, it) }
            }
        }
    }

    private fun storedAlias(stored: Map<String, *>, scope: String, hash: String, digest: MessageDigest): String? {
        val storageKey = key(scope, hash, digest)
        val value = stored[storageKey] as? String
            ?: pendingAlias(scope, hash, storageKey)?.let { stored[it] as? String }
            ?: return null
        return runCatching { TransferDisplayNames.validateAlias(value) }.getOrNull()
    }

    /** A null alias clears the override. A write failure must not be called a saved change. */
    fun save(endpoint: String, hash: String, alias: String?): Boolean = synchronized(aliasWriteLock) {
        val preferenceKey = key(endpoint, hash)
        val editor = preferences.edit()
        pendingAlias(endpoint, hash, preferenceKey)?.let { editor.remove(it) }
        if (alias == null) editor.remove(preferenceKey)
        else editor.putString(preferenceKey, TransferDisplayNames.validateAlias(alias))
        val committed = editor.commit()
        if (committed) changed()
        committed
    }

    /** A new Add may preselect a Chunks-only display name. It may *never*
     * overwrite an existing manual alias, even if that alias was edited while
     * the torrent's network readback was pending. No torrent/backend mutation.
     * Caller supplies an independently verified NEW registration exact hash
     * from the existing local/remote coordinator. */
    fun saveVerifiedNewAddAlias(scope: String, hash: String, input: String): Boolean =
        saveIfAbsent(scope, hash, input, proposed = false)

    /** A magnet's two proposed topics confer no authority. Only a subsequently
     * verified row with both digests can find the staged label. */
    fun stageMagnetAlias(topics: TorrentIdentity, input: String): Boolean =
        topics.v1 != null && topics.v2 != null &&
            saveIfAbsent(TransferCollectionStore.LOCAL_ENGINE_SCOPE, topics.encode(), input, proposed = true)

    /** A suggestion only. Legacy values never become lookup fallbacks for a pair. */
    class EarlierAlias internal constructor(val owner: LocalVerifiedInfohashes, val label: String) {
        override fun toString() = "Reviewed earlier Local alias"
    }

    fun earlierAlias(owner: LocalVerifiedInfohashes): EarlierAlias? = synchronized(aliasWriteLock) {
        val v1 = owner.earlierV1 ?: return@synchronized null
        val pair = owner.identity
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        try {
            val identity = pair.encode()
            val target = key(scope, identity)
            if (preferences.contains(target) ||
                preferences.contains(requireNotNull(pendingAlias(scope, identity, target)))) return@synchronized null
            get(scope, v1)?.let { EarlierAlias(owner, it) }
        } catch (_: RuntimeException) { null }
    }

    /** Caller re-reads the exact native owner. Compare both keys under the same lock as manual edits. */
    fun copyEarlierAlias(review: EarlierAlias, current: LocalVerifiedInfohashes?, allowed: () -> Boolean = { true }): Boolean =
        synchronized(aliasWriteLock) {
            current == review.owner && earlierAlias(review.owner)?.label == review.label && allowed() &&
                saveVerifiedLocalBep52Alias(review.owner.identity, review.label)
        }

    /** No overwrite, including a magnet proposal or an intervening edit. */
    fun saveVerifiedLocalBep52Alias(identity: TorrentIdentity, alias: String): Boolean {
        val second = identity.v2 ?: return false
        val hash = if (identity.v1 == null) second else identity.encode()
        val scope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        return saveIfAbsent(scope, hash, alias, proposed = false, verifiedBep52 = true) &&
            try { get(scope, hash) == alias } catch (_: RuntimeException) { false }
    }

    /** Only after the coordinator verifies a NEW document against qBittorrent's private export. */
    fun saveVerifiedProtocolDocumentAlias(
        profile: EnvironmentId, source: UniversalAddSource, observed: TorrentIdentity?, alias: String
    ): Boolean {
        if (source.kind != UniversalAddSource.Kind.TORRENT_METAINFO || observed?.v2 == null ||
            source.reviewedIdentity != observed || source.expectedInfoHash != observed.v2) return false
        return saveVerifiedRestoredAlias(profile, observed, alias)
    }

    /** Only for a NEW registration just verified with exactly this complete identity. */
    fun saveVerifiedRestoredAlias(profile: EnvironmentId, observed: TorrentIdentity, alias: String): Boolean {
        if (observed.v2 == null) return false
        val scope = ProtocolAliasScope.of(profile.value)
        val owner = UnifiedTransferKey.verified(profile, observed).storedIdentity()
        return saveIfAbsent(scope, owner, alias, proposed = false, verifiedBep52 = true) &&
            try { get(scope, owner) == alias } catch (_: RuntimeException) { false }
    }

    private fun saveIfAbsent(scope: String, hash: String, input: String, proposed: Boolean,
                             verifiedBep52: Boolean = false): Boolean =
        synchronized(aliasWriteLock) {
            val hybrid = (verifiedBep52 || scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE) &&
                TorrentIdentity.decode(hash)?.let { it.v1 != null && it.v2 != null } == true
            val pure = verifiedBep52 && !proposed &&
                Regex("[0-9a-f]{64}").matches(hash)
            if (scope.isBlank() || (!hybrid && !pure && !Regex("[0-9a-fA-F]{40}").matches(hash))) return@synchronized false
            val normalized = runCatching {
                io.github.gamesbyian.chunks.model.TransferDisplayNames.validateAlias(input)
            }.getOrNull() ?: return@synchronized false
            val storageKey = runCatching { key(scope, hash) }.getOrNull()
                ?: return@synchronized false
            try {
                val pending = pendingAlias(scope, hash, storageKey)
                if (preferences.contains(storageKey) || pending?.let(preferences::contains) == true)
                    return@synchronized false
                val target = if (proposed) requireNotNull(pending) else storageKey
                val saved = preferences.edit().putString(target, normalized).commit()
                if (saved) changed()
                saved
            } catch (_: RuntimeException) {
                false
            }
        }

    /** Chunks-only display label carried after independent destination Add readback.
     * Caller must already have checked the exact Move journal, target hash and
     * explicit original Move review. Never reads/metainfo, calls engines, alters
     * filenames, or sends the alias over rTorrent. Target manual edits win. */
    enum class MoveAliasCarry { COPIED, SOURCE_UNSET, TARGET_ALREADY_SET, FAILED }

    fun carryVerifiedMoveAlias(
        sourceScope: String, targetScope: String, infoHash: String
    ): MoveAliasCarry = synchronized(aliasWriteLock) {
        try {
            // A v1 hash, or the complete stored identity of a v2 or hybrid job.
            if (!Regex("[0-9a-fA-F]{40}|[0-9a-f]{64}").matches(infoHash) &&
                TorrentIdentity.decode(infoHash)?.storedIdentity() != infoHash)
                return@synchronized MoveAliasCarry.FAILED
            val from = key(sourceScope, infoHash)
            val to = key(targetScope, infoHash)
            if (from == to) return@synchronized MoveAliasCarry.TARGET_ALREADY_SET
            // Even a malformed existing target value is user state, never
            // silent permission for an automated Move to overwrite it.
            // O(1) exact-key reads: never scan the full alias map on the
            // Compose click path, which may contain thousands of labels.
            if (preferences.contains(to)) return@synchronized MoveAliasCarry.TARGET_ALREADY_SET
            val alias = runCatching { preferences.getString(from, null) }.getOrNull()
                ?.let { runCatching { TransferDisplayNames.validateAlias(it) }.getOrNull() }
                ?: return@synchronized MoveAliasCarry.SOURCE_UNSET
            if (!preferences.edit().putString(to, alias).commit())
                MoveAliasCarry.FAILED
            else {
                changed()
                MoveAliasCarry.COPIED
            }
        } catch (_: RuntimeException) { MoveAliasCarry.FAILED }
    }

    /**
     * One local preferences transaction for a reviewed batch. A fresh existing
     * alias, including a malformed legacy value, prevents every write rather
     * than allowing a partial overwrite of someone's manual label.
     */
    fun saveReviewedBatch(endpoint: String, writes: List<AliasReviewWrite>,
                          validIdentity: (String) -> Boolean = AliasReviewPlanner::isV1Hash,
                          authorize: () -> Boolean = { true }): Boolean = synchronized(aliasWriteLock) {
        if (!authorize() || endpoint.isBlank() || writes.isEmpty() ||
            writes.size > AliasReviewPlanner.MAX_REVIEW_ITEMS) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val keys = writes.map { entry ->
            require(validIdentity(entry.hash))
            require(TransferDisplayNames.validateAlias(entry.alias) == entry.alias)
            require(entry.alias != entry.originalName)
            val target = key(endpoint, entry.hash, digest)
            // A staged label is already a name; a batch never replaces it.
            if (pendingAlias(endpoint, entry.hash, target)?.let(preferences::contains) == true) return false
            target
        }
        if (keys.toSet().size != keys.size || keys.any(preferences::contains)) return false
        val editor = preferences.edit()
        writes.forEachIndexed { i, entry -> editor.putString(keys[i], entry.alias) }
        val committed = authorize() && editor.commit()
        if (committed) changed()
        return committed
    }

    /**
     * Undo only while every currently stored alias still matches the exact
     * batch that Chunks applied. Never erase a newer manually edited alias.
     */
    fun undoReviewedBatch(endpoint: String, writes: List<AliasReviewWrite>,
        authorize: () -> Boolean = { true }): Boolean = synchronized(aliasWriteLock) {
        if (!authorize() || endpoint.isBlank() || writes.isEmpty() ||
            writes.size > AliasReviewPlanner.MAX_REVIEW_ITEMS) return false
        val digest = MessageDigest.getInstance("SHA-256")
        val keys = writes.map { key(endpoint, it.hash, digest) }
        if (keys.toSet().size != keys.size ||
            writes.indices.any { i -> preferences.getString(keys[i], null) != writes[i].alias })
            return false
        val editor = preferences.edit()
        keys.forEach(editor::remove)
        val committed = authorize() && editor.commit()
        if (committed) changed()
        return committed
    }

    private fun key(endpoint: String, hash: String, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): String {
        require(endpoint.isNotBlank() && hash.isNotBlank()) { "Missing transfer identity" }
        // The server scope is endpoint + NUL + the *exact* authenticated
        // username. Trimming the entire scope silently drops trailing spaces
        // from usernames, potentially projecting one account's private alias
        // onto another account on the same RPC endpoint.
        val separator = endpoint.indexOf('\u0000')
        val scope = if (separator < 0) endpoint.trim() else {
            require(separator > 0 && separator == endpoint.lastIndexOf('\u0000')) {
                "Invalid exact server account scope"
            }
            endpoint.substring(0, separator).trim() + '\u0000' +
                endpoint.substring(separator + 1)
        }
        require(scope.isNotBlank()) { "Missing transfer scope" }
        if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && hash.startsWith("1:"))
            return "alias_" + privateTransferRecordKey(scope, hash, digest)
        val identity = scope + "\u0000" + hash.trim().uppercase(Locale.ROOT)
        val bytes = digest.digest(identity.toByteArray(Charsets.UTF_8))
        return "alias_" + bytes.toHexString()
    }
}
