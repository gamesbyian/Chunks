package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.localRecordIdentity
import android.content.Context
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.FinishInOrderRecord
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.samePriorityRoster
import java.security.MessageDigest
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Device-private Finish in Order policies for local transfers, keyed by the
 * local engine scope + verified infohash (the same identity rule as aliases
 * and Collections). Commits are synchronous: the runner's write-ahead journal
 * is only trusted after [save] returns true.
 */
internal class FinishInOrderStore(
    context: Context,
    /** LOCAL_ENGINE_SCOPE for the local device, or an rTorrent endpoint + account scope. */
    private val scope: String = TransferCollectionStore.LOCAL_ENGINE_SCOPE
) {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS, Context.MODE_PRIVATE)
    private val hashPattern = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

    /** A policy that cannot be decoded still owns its native priorities. */
    fun absent(owner: String): Boolean = try { !prefs.contains(key(owner)) } catch (_: RuntimeException) { false }

    fun get(infoHash: String): FinishInOrderRecord? = try {
        prefs.getString(key(infoHash), null)?.let(FinishInOrderRecord::decode)
    } catch (_: RuntimeException) { null }

    fun save(infoHash: String, record: FinishInOrderRecord): Boolean = synchronized(policyLock) {
        try {
            val key = key(infoHash)
            prefs.edit().putString(key, record.encode()).putString(ownerKey(key), scopeDigest).commit()
        } catch (_: RuntimeException) { false }
    }

    /** Delayed metadata or a new Add must never overwrite an interrupted journal. */
    fun saveNew(owner: String, record: FinishInOrderRecord): Boolean = synchronized(policyLock) {
        !prefs.contains(key(owner)) && save(owner, record)
    }

    /**
     * A new registration may take a new order when nothing is saved, or when the saved one has finished: that one
     * belonged to an earlier copy of the job. An unfinished, paused, interrupted or unreadable one still blocks.
     */
    fun openForNewAdd(owner: String): Boolean = absent(owner) || get(owner)?.let {
        it.finished && it.pending.isEmpty() && it.suspendedReason == null
    } == true

    fun saveForNewAdd(owner: String, record: FinishInOrderRecord): Boolean = synchronized(policyLock) {
        openForNewAdd(owner) && save(owner, record)
    }

    /** Runner writes never recreate a policy the user has just turned off. */
    fun update(infoHash: String, record: FinishInOrderRecord): Boolean = synchronized(policyLock) {
        prefs.contains(key(infoHash)) && save(infoHash, record)
    }

    /** Attribute keys observed on this exact owner without modifying policy or journal bytes. */
    fun rememberOwners(infoHashes: Collection<String>, ownerCurrent: () -> Boolean = { true }) {
        if (infoHashes.isEmpty() || !ownerCurrent()) return
        val observedKeys = infoHashes.mapNotNull { runCatching { key(it) }.getOrNull() }.toSet()
        rememberPolicyOwners(observedKeys, ownerCurrent)
    }

    private fun rememberPolicyOwners(observedKeys: Set<String>, ownerCurrent: () -> Boolean) {
        if (observedKeys.isEmpty()) return
        synchronized(policyLock) {
            try {
                val unattributed = observedKeys.filter { policyKey ->
                    prefs.contains(policyKey) && !prefs.contains(ownerKey(policyKey))
                }
                if (unattributed.isEmpty() || !ownerCurrent()) return
                val transaction = prefs.edit()
                unattributed.forEach { transaction.putString(ownerKey(it), scopeDigest) }
                if (ownerCurrent()) transaction.commit()
            } catch (_: RuntimeException) {
                // Discovery is optional. The unmodified policy remains eligible for discovery later.
            }
        }
    }

    /** Current inventory candidates only. The runner rechecks the policy under its write lock. */
    fun localScheduled(
        transfers: List<LocalTransferStatus>, ownerCurrent: () -> Boolean
    ): List<Pair<String, LocalTransferStatus>> {
        if (transfers.isEmpty() || !ownerCurrent()) return emptyList()
        val all = try { prefs.all } catch (_: RuntimeException) { return emptyList() }
        val localOwner = scopeDigest
        val hasLocalRecords = all.any { (key, value) ->
            if (!key.startsWith(POLICY_KEY) || value !is String) return@any false
            val owner = all[ownerKey(key)] as? String
            owner == null || owner == localOwner || !digestPattern.matches(owner)
        }
        if (!hasLocalRecords) return emptyList()
        val digest = MessageDigest.getInstance("SHA-256")
        val unattributed = mutableSetOf<String>()
        val scheduled = buildList {
            for (row in transfers) {
                val identity = localTransferKey(row)?.storedIdentity() ?: continue
                val key = key(identity, digest)
                val record = (all[key] as? String)?.let(FinishInOrderRecord::decode) ?: continue
                if (!all.containsKey(ownerKey(key))) unattributed += key
                if (!row.selectionHeld && record.isScheduled()) add(identity to row)
            }
        }
        rememberPolicyOwners(unattributed, ownerCurrent)
        return scheduled
    }

    /** Keep proposed topics separate from policy ownership until metadata verifies the pair. */
    fun requestAfterMetadata(infoHash: String, expectedV2: String? = null, orderId: String? = null): Boolean = synchronized(policyLock) {
        try {
            val locator = infoHash.lowercase(Locale.ROOT)
            require(hashPattern.matches(locator))
            val topics = expectedV2?.let { TorrentIdentity(locator, it).encode() } ?: locator
            require(orderId == null || Regex("[0-9a-f]{32}").matches(orderId))
            val request = if (orderId == null) topics else "$orderId|$topics"
            val existing = pendingRequests()
            if (existing.any { pendingLocator(it) == locator && it != request }) return false
            prefs.edit().putStringSet(AFTER_METADATA, (existing + request).toHashSet()).commit()
        } catch (_: RuntimeException) { false }
    }

    /** An older key may veto a new priority vector but cannot select its owner. */
    fun holdsSnapshotPriorities(locator: String, full: TorrentIdentity?): Boolean = synchronized(policyLock) {
        try {
            val candidates = setOfNotNull(locator, full?.v1, full?.v2, full?.v2?.take(40),
                full?.takeIf { it.v1 != null && it.v2 != null }?.encode())
            candidates.any { prefs.contains(key(it)) } || pendingRequests().any { pendingLocator(it) in candidates }
        } catch (_: RuntimeException) { true }
    }

    private fun pendingRequests() = prefs.getStringSet(AFTER_METADATA, emptySet()).orEmpty().toSet()

    private fun pendingLocator(request: String): String {
        val topics = request.substringAfter('|')
        return TorrentIdentity.decode(topics)?.v1 ?: topics
    }

    /** A locator can block conflicting work but cannot authorize a hybrid policy. */
    fun afterMetadataRequests(): Set<String> = try {
        pendingRequests().mapTo(mutableSetOf(), ::pendingLocator)
    } catch (_: RuntimeException) { emptySet() }

    fun matchingRequest(locator: String, verified: TorrentIdentity?, orderId: String? = null): String? = try {
        pendingRequests().singleOrNull { pendingLocator(it) == locator }?.takeIf { request ->
            if (request.substringBefore('|', "") != orderId.orEmpty()) return@takeIf false
            val topics = request.substringAfter('|')
            val pair = TorrentIdentity.decode(topics)
            if (pair != null) pair.v2 != null && pair == verified
            else topics == locator && (verified == null || verified.v1 == locator)
        }
    } catch (_: RuntimeException) { null }

    /** Drops requests for [locator] whose order ID differs from the settled registration's own. */
    fun clearUnmatchable(locator: String, orderId: String): Boolean = synchronized(policyLock) {
        try {
            val saved = pendingRequests()
            val now = saved.filterNotTo(mutableSetOf()) {
                pendingLocator(it) == locator && it.substringBefore('|', "") != orderId
            }
            now == saved || prefs.edit().putStringSet(AFTER_METADATA, now.toHashSet()).commit()
        } catch (_: RuntimeException) { false }
    }

    fun clearAfterMetadata(request: String): Boolean = synchronized(policyLock) {
        try {
            val now = pendingRequests() - request
            prefs.edit().putStringSet(AFTER_METADATA, now.toHashSet()).commit()
        } catch (_: RuntimeException) { false }
    }

    /**
     * A magnet's "once the file list arrives" choice on a saved client. Kept per client and apart
     * from the Local engine's requests, whose inventory cleanup must never see these.
     */
    fun requestClientOrder(hash: String): Boolean = synchronized(policyLock) {
        try {
            require(hashPattern.matches(hash) || TorrentIdentity.decode(hash)?.v2 != null)
            prefs.edit().putStringSet(clientOrderKey, (clientOrderRequests() + hash.lowercase(Locale.ROOT)).toHashSet())
                .commit()
        } catch (_: RuntimeException) { false }
    }

    fun clientOrderRequests(): Set<String> = try {
        prefs.getStringSet(clientOrderKey, emptySet()).orEmpty().toSet()
    } catch (_: RuntimeException) { emptySet() }

    fun clearClientOrder(hash: String): Boolean = synchronized(policyLock) {
        try {
            val saved = clientOrderRequests()
            val kept = saved - hash.lowercase(Locale.ROOT)
            kept == saved || prefs.edit().putStringSet(clientOrderKey, kept.toHashSet()).commit()
        } catch (_: RuntimeException) { false }
    }

    private val clientOrderKey get() = CLIENT_ORDER + scopeDigest

    /** Jobs whose files arrived without an order Chunks recognises. Shown with the job's order controls until settled. */
    fun unordered(owner: String): Boolean = try {
        owner.lowercase(Locale.ROOT) in prefs.getStringSet(unorderedKey, emptySet()).orEmpty()
    } catch (_: RuntimeException) { false }

    fun setUnordered(owner: String, unordered: Boolean): Boolean = synchronized(policyLock) {
        try {
            val saved = prefs.getStringSet(unorderedKey, emptySet()).orEmpty()
            val id = owner.lowercase(Locale.ROOT)
            val next = if (unordered) (saved + id).toList().takeLast(MAX_UNORDERED).toHashSet() else (saved - id).toHashSet()
            next == saved || prefs.edit().putStringSet(unorderedKey, next).commit()
        } catch (_: RuntimeException) { false }
    }

    private val unorderedKey get() = UNORDERED + scopeDigest

    /** A partial service poll is never evidence that a pending magnet was removed. */
    fun removeAbsentRequests(engine: LocalTorrentEngine) = synchronized(engine) {
        val observed = engine.completeIdentityInventory()?.toSet() ?: return@synchronized
        synchronized(policyLock) {
            try {
                val saved = pendingRequests()
                val retained = saved.filterTo(mutableSetOf()) { pendingLocator(it) in observed }
                if (retained != saved) prefs.edit().putStringSet(AFTER_METADATA, retained).commit()
            } catch (_: RuntimeException) { /* Preserve the pending request on an unreadable store. */ }
        }
    }

    fun remove(infoHash: String): Boolean = synchronized(policyLock) {
        try {
            val key = key(infoHash)
            prefs.edit().remove(key).remove(ownerKey(key)).commit()
        } catch (_: RuntimeException) { false }
    }

    /**
     * Opt-in preference: pre-tick Finish in Order on *new* multi-file Add
     * reviews in this scope. Off by default. It never touches existing
     * transfers, and each Add can still be unticked.
     */
    fun defaultForNewAdds(): Boolean = try {
        prefs.getBoolean(DEFAULT_NEW_ADDS + scope, false)
    } catch (_: RuntimeException) { false }

    @Synchronized
    fun setDefaultForNewAdds(enabled: Boolean): Boolean = try {
        prefs.edit().putBoolean(DEFAULT_NEW_ADDS + scope, enabled).commit()
    } catch (_: RuntimeException) { false }

    private fun categoryKey(category: FinishOrderCategory) = "category_v1:$scopeDigest:${category.name}"

    private fun readCategoryDefault(category: FinishOrderCategory): Boolean? {
        val key = categoryKey(category)
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    }

    fun categoryDefault(category: FinishOrderCategory): Boolean? = synchronized(policyLock) {
        try { readCategoryDefault(category) } catch (_: RuntimeException) { null }
    }

    fun categoryDefaults(): Map<FinishOrderCategory, Boolean>? = synchronized(policyLock) {
        try {
            buildMap {
                for (category in FinishOrderCategory.entries)
                    readCategoryDefault(category)?.let { put(category, it) }
            }
        } catch (_: RuntimeException) { null }
    }

    fun forReview(category: FinishOrderCategory?, fallback: Boolean): Boolean =
        category?.let(::categoryDefault) ?: fallback

    fun saveCategoryDefault(category: FinishOrderCategory, expected: Boolean?, next: Boolean?): Boolean =
        saveCategoryDefaults(listOf(category), mapOf(category to expected), mapOf(category to next))

    fun saveCategoryDefaults(expected: Map<FinishOrderCategory, Boolean>, next: Map<FinishOrderCategory, Boolean>): Boolean =
        saveCategoryDefaults(FinishOrderCategory.entries, expected, next)

    private fun saveCategoryDefaults(
        categories: List<FinishOrderCategory>,
        expected: Map<FinishOrderCategory, Boolean?>,
        next: Map<FinishOrderCategory, Boolean?>
    ): Boolean = synchronized(policyLock) {
        try {
            if (categories.any { readCategoryDefault(it) != expected[it] }) return@synchronized false
            val changed = categories.filter { next[it] != expected[it] }
            if (changed.isEmpty()) return@synchronized true
            val edit = prefs.edit()
            for (category in changed) {
                val key = categoryKey(category)
                val value = next[category]
                if (value == null) edit.remove(key) else edit.putBoolean(key, value)
            }
            edit.commit() && categories.all { readCategoryDefault(it) == next[it] }
        } catch (_: RuntimeException) { false }
    }

    internal data class ScheduledPolicies(
        val unattributed: Boolean,
        val ownerDigests: Set<String>
    ) {
        fun mayHaveWork(scope: String): Boolean = unattributed || digest(scope) in ownerDigests
    }

    companion object {
        private const val PREFS = "chunks_finish_in_order_v1"
        private const val AFTER_METADATA = "after_metadata_v1"
        private const val CLIENT_ORDER = "client_after_metadata_v1:"
        private const val UNORDERED = "after_metadata_unordered_v1:"
        private const val MAX_UNORDERED = 512
        private const val DEFAULT_NEW_ADDS = "default_new_adds_v1:"
        private const val POLICY_KEY = "policy_"
        private const val OWNER_KEY = "owner_"
        private const val HEX = "0123456789abcdef"
        private val digestPattern = Regex("[0-9a-f]{64}")
        private val policyLock = Any()

        /** One local scan for every connected profile, before starting network work. */
        fun scheduledPolicies(context: Context): ScheduledPolicies = synchronized(policyLock) {
            val all = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
            val owners = mutableSetOf<String>()
            var unattributed = false
            for ((key, value) in all) {
                if (key.startsWith(CLIENT_ORDER) && (value as? Set<*>)?.isNotEmpty() == true)
                    owners += key.removePrefix(CLIENT_ORDER)
                if (!key.startsWith(POLICY_KEY) || !digestPattern.matches(key.removePrefix(POLICY_KEY))) continue
                val record = (value as? String)?.let(FinishInOrderRecord::decode) ?: continue
                if (!record.isScheduled()) continue
                val owner = all[ownerKey(key)] as? String
                if (owner != null && digestPattern.matches(owner)) owners += owner else unattributed = true
            }
            ScheduledPolicies(unattributed, owners.toSet())
        }

        private fun ownerKey(key: String) = OWNER_KEY + key.removePrefix(POLICY_KEY)

        private fun digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return String(CharArray(bytes.size * 2) { index ->
                val byte = bytes[index / 2].toInt() and 0xff
                HEX[if (index % 2 == 0) byte ushr 4 else byte and 0xf]
            })
        }
    }

    private val scopeDigest by lazy { digest(scope) }

    private fun key(infoHash: String, localDigest: MessageDigest? = null): String {
        if (scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE)
            return POLICY_KEY + privateTransferRecordKey(scope, infoHash, localDigest ?: MessageDigest.getInstance("SHA-256"))
        // A hybrid job's policy is kept under both of its digests.
        require(hashPattern.matches(infoHash) || TorrentIdentity.decode(infoHash)?.v2 != null) { tr("common.invalid_transfer_identity",
            "Invalid transfer identity") }
        return POLICY_KEY + digest(scope + "\u0000" + infoHash.uppercase(Locale.ROOT))
    }
}

internal fun FinishInOrderRecord.isScheduled() =
    suspendedReason == null && (!finished || pending.isNotEmpty())

/**
 * Drives every enabled policy from the foreground service's single poll lane
 * (and once immediately after the user enables or resumes one). Steps are
 * throttled per transfer so priorities never churn on every tick; a change is
 * only ever written when a file completes, a peer-availability blocker
 * appears or clears, or the user edits the policy.
 */
internal object FinishInOrderController {
    private const val MIN_INTERVAL_MS = 10_000L
    private val lastStep = HashMap<String, Long>()
    private val lock = kotlinx.coroutines.sync.Mutex()

    /** Serializes scheduler steps with user enable/resume/turn-off edits. */
    suspend fun <T> exclusive(block: suspend () -> T): T = lock.withLock { block() }

    /** A stale Files screen must never replace a later policy or its pending journal. */
    suspend fun saveReviewed(
        engine: LocalTorrentEngine, store: FinishInOrderStore, row: LocalTransferStatus,
        files: List<io.github.gamesbyian.chunks.engine.LocalTransferFile>,
        expected: FinishInOrderRecord?, next: FinishInOrderRecord
    ): Boolean = exclusive {
        val owner = localTransferKey(row)?.storedIdentity() ?: return@exclusive false
        synchronized(engine) {
            // A schedule in force sets these priorities itself, also while its files are on screen. What was reviewed then
            // is the saved order, compared below. A new, stopped or unresolved one acts on the priorities shown.
            val now = engine.files(row.infoHash).orEmpty().let { observed ->
                if (expected == null || expected.suspendedReason != null || expected.pending.isNotEmpty() ||
                    observed.size != files.size) observed
                else observed.mapIndexed { at, file -> file.copy(priority = files[at].priority) }
            }
            if (!engine.registrationCurrent(row) || row.selectionHeld || files.isEmpty() || !now.samePriorityRoster(files))
                return@synchronized false
            if (expected == null) store.saveNew(owner, next)
            else store.get(owner) == expected && store.update(owner, next)
        }
    }

    /** One-time priority edits cannot compete with a rolling policy or a pending scheduler step. */
    fun focusOnce(store: FinishInOrderStore, plan: LocalEpisodeFocusPlanner.Plan,
                  change: () -> LocalFileBatchOutcome): LocalFileBatchOutcome? {
        val owner = plan.firstEpisode.registration ?: return LocalFileBatchOutcome.STALE_REVIEW
        val key = UnifiedTransferKey.verified(EnvironmentSnapshots.LOCAL, owner.identity).storedIdentity()
        if (!lock.tryLock()) return null
        return try {
            if (store.absent(key)) change() else null
        } finally {
            lock.unlock()
        }
    }

    fun runner(engine: LocalTorrentEngine, store: FinishInOrderStore, row: LocalTransferStatus) =
        FinishInOrderRunner(object : FinishInOrderRunner.Port {
            private fun current(hash: String) = hash == row.infoHash && engine.registrationCurrent(row)
            override suspend fun observe(infoHash: String) =
                if (current(infoHash)) engine.observeFinishInOrder(infoHash)?.takeIf { current(infoHash) } else null
            override suspend fun confirmRecovered(infoHash: String, files: List<io.github.gamesbyian.chunks.engine.LocalTransferFile>) =
                current(infoHash) && engine.confirmRecoveredOrder(row, files)
            override suspend fun apply(infoHash: String, record: FinishInOrderRecord,
                               changes: List<io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Change>) =
                engine.applyFinishInOrder(infoHash, record, changes, registration = row)
            override fun save(infoHash: String, record: FinishInOrderRecord) =
                current(infoHash) && store.update(row.localRecordIdentity(), record)
            override val supportsSequential get() = true
            override suspend fun sequential(infoHash: String) =
                if (current(infoHash)) engine.sequentialDownload(infoHash) else null
            override suspend fun setSequential(infoHash: String, on: Boolean) =
                infoHash == row.infoHash && engine.setSequentialDownload(row, on) && engine.saveOrderState(row, on)
        })

    /**
     * Turn a local policy off. Priorities stay exactly as they are; only the
     * Sequential Playback flag Chunks itself manages is cleared (with
     * readback) before the policy is forgotten. Null means not removed.
     */
    suspend fun turnOff(context: Context, row: LocalTransferStatus): String? {
        return turnOff(FinishInOrderStore(context), LocalEngineHolder.current() ?: return null, row)
    }

    internal suspend fun turnOff(store: FinishInOrderStore, engine: LocalTorrentEngine, row: LocalTransferStatus): String? = exclusive {
        val infoHash = row.infoHash
        val owner = localTransferKey(row)?.storedIdentity() ?: return@exclusive null
        val record = store.get(owner) ?: return@exclusive null
        if (!engine.registrationCurrent(row)) return@exclusive null
        val flagOn = engine.sequentialDownload(infoHash) ?: return@exclusive null
        if (record.policy.mode == io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK) {
            // Suspend first. An interrupted turn-off must never let the next scheduler tick re-enable it.
            val pending = record.copy(suspendedReason =
                tr("finish_in_order_controller.turning_off_sequential_playback_was_not_confirmed",
                    "Turning off Sequential Playback was not confirmed. Review the files before turning off or resuming."))
            if (!store.update(owner, pending)) return@exclusive null
            if (flagOn && !engine.setSequentialDownload(row, false)) return@exclusive null
            if (!engine.saveOrderState(row, sequential = false)) return@exclusive null
        }
        if (!engine.registrationCurrent(row) || !store.remove(owner)) null
        else tr("finish_in_order_controller.finish_in_order_is_off_current_file",
            "Finish in Order is off. Current file priorities were left exactly as they are.{flagOn, select, yes { Sequential Playback " +
            "is off.} other {}}",
            flagOn && record.policy.mode == io.github.gamesbyian.chunks.engine.FinishInOrderPlanner.Mode.SEQUENTIAL_PLAYBACK)
    }

    /** Called off the main thread. Never starts an engine. */
    fun tick(context: Context, engine: LocalTorrentEngine, transfers: List<LocalTransferStatus>) {
        if (LocalEngineHolder.current() !== engine) return
        val store = FinishInOrderStore(context)
        // Magnet Adds that asked for Finish in Order: set it up once the file list exists.
        val requested = store.afterMetadataRequests()
        if (requested.isNotEmpty()) for (t in transfers) {
            val hash = t.infoHash.lowercase(Locale.ROOT)
            if (t.selectionHeld || hash !in requested || localTransferKey(t) == null) continue
            // A request without this registration's own ID (older requests, or a re-add) can never
            // apply; it must not keep blocking snapshot priorities or a new ordered Add.
            val checkpoint = engine.orderCheckpoint(t) ?: continue
            store.clearUnmatchable(hash, checkpoint.orderId.orEmpty())
            val orderId = checkpoint.confirmedId ?: continue
            val request = store.matchingRequest(hash, t.verifiedV2Identity, orderId) ?: continue
            if (!engine.registrationCurrent(t)) continue
            var refusal: AddOrderRefusal? = null
            val note = try { kotlinx.coroutines.runBlocking { enableFinishInOrderAfterAdd(context, engine, t) { refusal = it } } }
                catch (failure: Exception) { BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_ORDER, failure); null }
            if (refusal == AddOrderRefusal.NO_ORDER) localTransferKey(t)?.let { store.setUnordered(it.storedIdentity(), true) }
            if (note != null && refusal != AddOrderRefusal.FILES_UNREADABLE) store.clearAfterMetadata(request)
        }
        if (requested.any { pending -> transfers.none { it.infoHash == pending } } &&
            LocalEngineHolder.current() === engine) store.removeAbsentRequests(engine)
        val now = System.nanoTime() / 1_000_000L
        synchronized(lastStep) { lastStep.entries.removeIf { now - it.value >= MIN_INTERVAL_MS } }
        val scheduled = store.localScheduled(transfers) { LocalEngineHolder.current() === engine }
        for ((owner, row) in scheduled) {
            val hash = row.infoHash
            synchronized(lastStep) {
                val previous = lastStep[owner]
                if (previous != null && now - previous < MIN_INTERVAL_MS) return@synchronized null
                lastStep[owner] = now
                Unit
            } ?: continue
            try {
                // The service poll lane is a plain worker thread.
                kotlinx.coroutines.runBlocking {
                    exclusive {
                        // Re-read under the lock: the user may have edited it.
                        store.get(owner)?.takeIf { it.isScheduled() }
                            ?.let { runner(engine, store, row).step(hash, it) }
                    }
                }
            } catch (failure: Exception) { BackgroundFaults.note(context, BackgroundFaults.Step.LOCAL_ORDER, failure) }
        }
    }

    /** An explicit user action (enable/resume) runs one step immediately. */
    suspend fun stepNow(context: Context, infoHash: String): FinishInOrderRunner.Step? {
        val row = LocalEngineHolder.current()?.status(infoHash) ?: return null
        return stepNow(context, row)
    }

    suspend fun stepNow(context: Context, row: LocalTransferStatus): FinishInOrderRunner.Step? {
        val owner = localTransferKey(row)?.storedIdentity() ?: return null
        val engine = LocalEngineHolder.current() ?: return null
        val store = FinishInOrderStore(context)
        synchronized(lastStep) { lastStep[owner] = System.nanoTime() / 1_000_000L }
        return exclusive {
            store.get(owner)?.let { runner(engine, store, row).step(row.infoHash, it) }
        }
    }
}
