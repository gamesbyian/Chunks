package io.github.gamesbyian.chunks

import android.content.Context
import android.content.SharedPreferences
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
import io.github.gamesbyian.chunks.l10n.tr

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
        private const val LAST_REVISION = "last_revision"
        private const val AUTOMATIC_BATCH = "automatic_batch"
        private const val AUTOMATIC_AT = "automatic_at"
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

    /** Each write of a name gets a number of its own, so a later write is told apart even when its text is the same. */
    private fun revisionKey(storageKey: String) = "revision_$storageKey"

    /** The person chose the original name for this transfer. Automatic naming leaves it alone from then on. */
    private fun originalKey(storageKey: String) = "original_$storageKey"

    private fun SharedPreferences.Editor.revise(storageKeys: List<String>): Long {
        val next = preferences.getLong(LAST_REVISION, 0L) + 1
        putLong(LAST_REVISION, next)
        storageKeys.forEach { putLong(revisionKey(it), next) }
        return next
    }

    /** True once the person restored the original name here and has not chosen another since. */
    fun keepsOriginal(endpoint: String, hash: String): Boolean = preferences.getBoolean(originalKey(key(endpoint, hash)), false)

    /**
     * A null alias restores the original name, which is itself a choice that automatic naming respects. A write failure
     * must not be called a saved change.
     */
    fun save(endpoint: String, hash: String, alias: String?): Boolean = synchronized(aliasWriteLock) {
        val preferenceKey = key(endpoint, hash)
        val editor = preferences.edit()
        pendingAlias(endpoint, hash, preferenceKey)?.let { editor.remove(it) }
        if (alias == null) editor.remove(preferenceKey).putBoolean(originalKey(preferenceKey), true)
        else editor.putString(preferenceKey, TransferDisplayNames.validateAlias(alias)).remove(originalKey(preferenceKey))
        editor.revise(listOf(preferenceKey))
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
                val saved = preferences.edit().putString(target, normalized).remove(originalKey(storageKey))
                    .apply { revise(listOf(storageKey)) }.commit()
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
            if (!preferences.edit().putString(to, alias).remove(originalKey(to)).apply { revise(listOf(to)) }.commit())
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
        writes.forEachIndexed { i, entry -> editor.putString(keys[i], entry.alias).remove(originalKey(keys[i])) }
        editor.revise(keys)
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
        editor.revise(keys)
        val committed = authorize() && editor.commit()
        if (committed) changed()
        return committed
    }

    /** One suggested name for one exact transfer of one exact account. */
    class AutomaticName(val scope: String, val identity: String, val originalName: String, val alias: String)

    data class AutomaticResult(val changed: Int, val skipped: Int, val failed: Boolean = false)

    /** When automatic naming last changed a name, or null. */
    fun lastAutomaticNaming(): Long? = preferences.getLong(AUTOMATIC_AT, 0L).takeIf { it > 0 }

    /** Whether there is a batch that [undoAutomatic] could look at. */
    fun hasAutomaticBatch(): Boolean = preferences.contains(AUTOMATIC_BATCH)

    /** Of these, the ones that still have the client's own name because nobody has chosen one, the original included. */
    fun withoutChoice(names: Collection<Pair<String, String>>): Set<Pair<String, String>> {
        val stored = preferences.all
        val digest = MessageDigest.getInstance("SHA-256")
        return names.filterTo(linkedSetOf()) { (scope, identity) -> unchosen(stored.keys, stored, scope, identity, key(scope, identity, digest)) }
    }

    private fun unchosen(present: Set<String>, stored: Map<String, *>, scope: String, identity: String, storageKey: String) =
        storageKey !in present && pendingAlias(scope, identity, storageKey)?.let { it in present } != true &&
            stored[originalKey(storageKey)] != true

    /**
     * Saves the names of transfers that still have no choice of their own, in one transaction, and remembers exactly this
     * batch until it is undone or another one changes something. A run that changes nothing leaves the earlier batch. The
     * record holds the same fingerprints as the names themselves, so it says neither which account nor which transfer.
     */
    fun saveAutomatic(names: List<AutomaticName>, now: Long, authorize: () -> Boolean = { true }): AutomaticResult =
        synchronized(aliasWriteLock) {
            val stored = preferences.all
            val digest = MessageDigest.getInstance("SHA-256")
            val writes = LinkedHashMap<String, String>()
            for (name in names) {
                val alias = runCatching { TransferDisplayNames.validateAlias(name.alias) }.getOrNull() ?: continue
                val storageKey = key(name.scope, name.identity, digest)
                if (alias == name.originalName || !unchosen(stored.keys, stored, name.scope, name.identity, storageKey)) continue
                writes.putIfAbsent(storageKey, alias)
            }
            if (writes.isEmpty()) return@synchronized AutomaticResult(0, names.size)
            val editor = preferences.edit()
            writes.forEach { (storageKey, alias) -> editor.putString(storageKey, alias) }
            val revision = editor.revise(writes.keys.toList())
            editor.putString(AUTOMATIC_BATCH, (listOf(revision.toString()) + writes.keys).joinToString("\n"))
                .putLong(AUTOMATIC_AT, now)
            if (!authorize() || !editor.commit()) return@synchronized AutomaticResult(0, names.size, failed = true)
            changed()
            AutomaticResult(writes.size, names.size - writes.size)
        }

    /**
     * Gives every transfer of the last automatic batch its state from before it, which was no name and no choice. One that
     * was named or reset since then has a newer revision and keeps it, even with the same words. Null without a batch.
     */
    fun undoAutomatic(authorize: () -> Boolean = { true }): AutomaticResult? = synchronized(aliasWriteLock) {
        val lines = preferences.getString(AUTOMATIC_BATCH, null)?.split('\n') ?: return@synchronized null
        val revision = lines.first().toLongOrNull()
        val members = lines.drop(1)
        val same = if (revision == null) emptyList() else members.filter {
            it.startsWith("alias_") && preferences.contains(it) && preferences.getLong(revisionKey(it), 0L) == revision
        }
        val editor = preferences.edit().remove(AUTOMATIC_BATCH)
        same.forEach(editor::remove)
        if (same.isNotEmpty()) editor.revise(same)
        if (!authorize() || !editor.commit()) return@synchronized AutomaticResult(0, members.size, failed = true)
        if (same.isNotEmpty()) changed()
        AutomaticResult(same.size, members.size - same.size)
    }

    private fun key(endpoint: String, hash: String, digest: MessageDigest = MessageDigest.getInstance("SHA-256")): String {
        require(endpoint.isNotBlank() && hash.isNotBlank()) { tr("transfer_alias_store.missing_transfer_identity",
            "Missing transfer identity") }
        // The server scope is endpoint + NUL + the *exact* authenticated
        // username. Trimming the entire scope silently drops trailing spaces
        // from usernames, potentially projecting one account's private alias
        // onto another account on the same RPC endpoint.
        val separator = endpoint.indexOf('\u0000')
        val scope = if (separator < 0) endpoint.trim() else {
            require(separator > 0 && separator == endpoint.lastIndexOf('\u0000')) {
                tr("transfer_alias_store.invalid_exact_server_account_scope", "Invalid exact server account scope")
            }
            endpoint.substring(0, separator).trim() + '\u0000' +
                endpoint.substring(separator + 1)
        }
        require(scope.isNotBlank()) { tr("transfer_alias_store.missing_transfer_scope", "Missing transfer scope") }
        if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && hash.startsWith("1:"))
            return "alias_" + privateTransferRecordKey(scope, hash, digest)
        val identity = scope + "\u0000" + hash.trim().uppercase(Locale.ROOT)
        val bytes = digest.digest(identity.toByteArray(Charsets.UTF_8))
        return "alias_" + bytes.toHexString()
    }
}
