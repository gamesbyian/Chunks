package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.storage.ConfirmedPreferenceEdits
import android.content.Context
import android.content.SharedPreferences
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.FullIdentityJobPort
import io.github.gamesbyian.chunks.rpc.FullIdentityJobTransfer
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O153: the person's saved permission for ONE stopped job copy of ONE Local magnet to ONE exact saved client once its
 * metadata is here. It names the rule and the rule set's revision, so any later rule edit ends it. It is claimed on disk
 * before anything is sent, and a claimed permission is never used again, whatever became of the copy.
 */
internal data class LateRouteGrant(
    val id: String, val hash: String, val place: String,
    /** When libtorrent first added this job: the same registration keeps it across a restart of the app. */
    val addedAt: Long,
    val targetId: String,
    /** The saved server and account at consent ([io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding]). */
    val targetBinding: String,
    val directory: String, val policyRevision: Long, val ruleId: String,
    val grantedAt: Long, val expiresAt: Long,
    /** Separately allowed: once that client shows the copy, the job here is removed. Its files are always kept. */
    val removeHere: Boolean = false,
    /** Given by a [StandingRoute], and withdrawn with it while unused. */
    val standing: Boolean = false,
    val state: State = State.WAITING, val settledAt: Long = 0,
    /** Also give the copy this job's own speed limits and seeding rule. */
    val carryRules: Boolean = false
) {
    enum class State(private val textMessage: Message) {
        WAITING(message("common.waiting_for_metadata", "Waiting for metadata")),
        SENT(message("late_route_grants.sent_but_the_result_was_not_recorded",
            "Sent, but the result was not recorded. Check the client. Nothing is sent again")),
        COPIED(message("common.copied", "Copied")),
        RULES(message("late_route_grants.copied_but_not_every_speed_limit_or",
            "Copied, but not every speed limit or seeding rule was carried. The job here was kept. Compare both jobs")),
        MOVED(message("late_route_grants.copied_and_the_job_here_was_removed",
            "Copied, and the job here was removed. No files were deleted")),
        KEPT(message("late_route_grants.copied_the_job_here_was_not_confirmed",
            "Copied. The job here was not confirmed as removed. Check it in Transfers")),
        UNSUPPORTED(message("late_route_grants.not_copied_this_is_a_hybrid_v1",
            "Not copied: this is a hybrid (v1 and v2) torrent, and that client cannot take one by its full identity")),
        REFUSED(message("late_route_grants.not_copied_the_client_refused_it_or",
            "Not copied: the client refused it, or the job, rule or client no longer matched what you allowed")),
        UNCONFIRMED(message("late_route_grants.may_have_been_copied_check_the_client",
            "May have been copied. Check the client. Nothing is sent again")),
        ENDED(message("late_route_grants.ended_the_transfer_client_or_rules_changed", "Ended: the transfer, client or rules changed")),
        EXPIRED(message("late_route_grants.ended_unused_metadata_or_proof_of_the",
            "Ended unused: metadata, or proof of the full identity, did not arrive in time"));
        val text: String get() = textMessage.text
    }
    init {
        require(hash.matches(HASH) && id.isNotBlank() && place.isNotBlank() && addedAt > 0 && ruleId.isNotBlank())
        require(targetId.isNotBlank() && targetBinding.isNotBlank() && directory.isNotBlank() && policyRevision >= 0)
        require(grantedAt > 0 && expiresAt > grantedAt && (state == State.WAITING || state == State.SENT) == (settledAt == 0L))
    }
    fun live(now: Long) = state == State.WAITING && now in (grantedAt - CLOCK_SKEW_MS) until expiresAt

    companion object {
        const val LIFETIME_MS = 7L * 24 * 60 * 60_000
        private const val CLOCK_SKEW_MS = 60 * 60_000L
        private val HASH = Regex("[0-9a-f]{40}")
    }
}

internal class LateRouteGrantStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_late_routes_v1", Context.MODE_PRIVATE)

    /** Null when the saved permissions cannot be read: then none may act. */
    fun read(): List<LateRouteGrant>? = persistence.read(prefs, ::decode)

    private fun decode(prefs: SharedPreferences): List<LateRouteGrant>? =
        try { decodeRows(prefs.getString(K_GRANTS, null)) } catch (_: Exception) { null }

    private fun decodeRows(packed: String?): List<LateRouteGrant> {
        if (packed == null) return emptyList()
        val rows = JSONArray(packed)
        return List(rows.length()) { decode(rows.getJSONObject(it)) }
    }

    /** One waiting permission per magnet; a claimed one for the same magnet and client is never replaced. */
    fun add(grant: LateRouteGrant): Boolean = change { rows ->
        require(grant.state == LateRouteGrant.State.WAITING)
        if (rows.any { it.hash == grant.hash && (it.state == LateRouteGrant.State.WAITING ||
                it.targetId == grant.targetId && it.state in KEEP) }) return@change null
        val open = rows.count { it.state == LateRouteGrant.State.WAITING || it.state in KEEP }
        if (open >= MAX) return@change null
        rows.filterNot { it.hash == grant.hash && it.targetId == grant.targetId } + grant
    }

    fun claim(grant: LateRouteGrant): Boolean = replace(grant, grant.copy(state = LateRouteGrant.State.SENT))

    fun settle(grant: LateRouteGrant, state: LateRouteGrant.State, now: Long): Boolean =
        replace(grant, grant.copy(state = state, settledAt = now))

    /** Withdraws a waiting permission or forgets a finished one. Nothing is sent and no client changes. */
    fun remove(id: String): Boolean = change { rows -> rows.filterNot { it.id == id }.takeIf { it.size != rows.size } }

    /** Ends unused grants that a standing permission gave, in one edit, so a claimed one is never erased. */
    fun withdrawStanding(which: (LateRouteGrant) -> Boolean): Boolean =
        change(unreadableIsNoOp = true) { rows ->
            rows.filterNot { it.standing && it.state == LateRouteGrant.State.WAITING && which(it) }
        }

    private fun replace(expected: LateRouteGrant, next: LateRouteGrant) = change { rows ->
        if (rows.none { it == expected }) null else rows.map { if (it == expected) next else it }
    }

    private fun change(
        unreadableIsNoOp: Boolean = false, edit: (List<LateRouteGrant>) -> List<LateRouteGrant>?
    ): Boolean = synchronized(persistence) {
        // Withdrawals may finish without rewriting unreadable permissions that cannot act.
        val before = read() ?: return unreadableIsNoOp
        val result = persistence.edit(prefs, { before }, edit) { _, next ->
            putString(K_GRANTS, JSONArray().apply { next.forEach { put(encode(it)) } }.toString())
        }
        if (result.saved && before != result.snapshot) revision.value++
        result.saved
    }

    companion object {
        private val persistence = ConfirmedPreferenceEdits<List<LateRouteGrant>>()
        private const val K_GRANTS = "grants"
        const val MAX = 32
        private val KEEP = setOf(LateRouteGrant.State.SENT, LateRouteGrant.State.UNCONFIRMED)
        val revision = MutableStateFlow(0L)

        private fun encode(g: LateRouteGrant) = JSONObject().put("id", g.id).put("hash", g.hash).put("place", g.place)
            .put("added", g.addedAt).put("target", g.targetId).put("binding", g.targetBinding).put("directory", g.directory)
            .put("policy", g.policyRevision).put("rule", g.ruleId).put("at", g.grantedAt).put("until", g.expiresAt)
            .put("removeHere", g.removeHere).put("standing", g.standing).put("rules", g.carryRules)
            .put("state", g.state.name).put("settled", g.settledAt)

        private fun decode(o: JSONObject) = LateRouteGrant(o.getString("id"), o.getString("hash"), o.getString("place"),
            o.getLong("added"), o.getString("target"), o.getString("binding"), o.getString("directory"), o.getLong("policy"),
            o.getString("rule"), o.getLong("at"), o.getLong("until"), o.optBoolean("removeHere"), o.optBoolean("standing"), LateRouteGrant.State.valueOf(o.getString("state")),
            o.getLong("settled"), o.optBoolean("rules"))
    }
}

/** Uses saved permissions while Chunks is open on any screen, and in the background for clients whose automation is allowed there. */
internal object LateRouteGrants {
    /**
     * One pass for the exact saved client [target] whose connection [ownerCurrent] still holds. [localAllowed] is
     * false while this device's transfers are locked. Returns how many copies were attempted.
     */
    suspend fun tick(
        context: Context, target: ProtocolMoveTarget, binding: String, localAllowed: () -> Boolean, ownerCurrent: () -> Boolean,
        engine: () -> LocalTorrentEngine? = LocalEngineHolder::current,
        source: () -> ClientOperations = { ClientOperations(LocalTorrentClient.forApp(context)) },
        store: LateRouteGrantStore = LateRouteGrantStore(context),
        policies: SmartRoutingPolicyStore = SmartRoutingPolicyStore(context),
        receipts: ProtocolOperationReceiptOwner? = null,
        clock: () -> Long = System::currentTimeMillis
    ): Int = withContext(Dispatchers.IO) {
        var attempted = 0
        if (localAllowed() && ownerCurrent()) engine()?.let {
            StandingRoutes.arrivals(context, target.id, binding, it, policies, store, clock())
        }
        for (grant in store.read().orEmpty()) {
            if (grant.targetId != target.id || grant.state != LateRouteGrant.State.WAITING) continue
            if (!localAllowed() || !ownerCurrent()) return@withContext attempted
            val now = clock()
            if (!grant.live(now)) { store.settle(grant, LateRouteGrant.State.EXPIRED, now); continue }
            val policy = when (val read = policies.read()) {
                is SmartRoutingPolicyStore.Read.Ready -> read
                else -> continue
            }
            if (grant.targetBinding != binding || policy.revision != grant.policyRevision ||
                LateRoute.eligible(policy, target.id).none { it.id == grant.ruleId }) {
                store.settle(grant, LateRouteGrant.State.ENDED, now)
                continue
            }
            // The engine may still be loading this job after a restart; the permission waits.
            val running = engine() ?: return@withContext attempted
            val row = running.status(grant.hash, readAvailability = false, readTrackers = false) ?: continue
            if (row.infoHash != grant.hash || row.savePath != grant.place || row.addedAtEpochMillis != grant.addedAt) {
                store.settle(grant, LateRouteGrant.State.ENDED, now)
                continue
            }
            if (!row.metadataKnown || row.nativeReviewToken.isBlank()) continue
            // Started here: this device is downloading it, so the stopped copy no longer applies.
            if (row.payloadDownloadedBytes > 0) { store.settle(grant, LateRouteGrant.State.ENDED, now); continue }
            if (!row.stopped || row.stopsAfterCheck) continue
            // A hybrid whose v2 half is unproven, as after a v1-only link: neither identity may be sent until the engine binds it.
            if (row.identityUnresolved) continue
            if (copy(context, target, grant, policy, row.verifiedV2Identity, LocalJobRegistration(row.nativeReviewToken, row.savePath),
                    running, engine, source, store, policies, receipts, localAllowed, ownerCurrent, clock)) attempted++
        }
        attempted
    }

    private fun claimForCopy(context: Context, store: LateRouteGrantStore, grant: LateRouteGrant, now: Long): Boolean =
        if (grant.standing) StandingRouteStore(context).claim(grant, store, now) else store.claim(grant)

    private suspend fun copy(
        context: Context, target: ProtocolMoveTarget, grant: LateRouteGrant, policy: SmartRoutingPolicyStore.Read.Ready,
        full: TorrentIdentity?, registration: LocalJobRegistration, running: LocalTorrentEngine, engine: () -> LocalTorrentEngine?,
        source: () -> ClientOperations, store: LateRouteGrantStore, policies: SmartRoutingPolicyStore,
        receipts: ProtocolOperationReceiptOwner?, localAllowed: () -> Boolean, ownerCurrent: () -> Boolean, clock: () -> Long
    ): Boolean {
        val owner = receipts ?: run { ProtocolOperationReceipts.install(context); ProtocolOperationReceipts.owner }
        val targetScope = target.aliasScope ?: return false
        val localScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val current = { ownerCurrent() && localAllowed() && clock() in 1 until grant.expiresAt && engine() === running &&
            policies.read() == policy }
        if (!current()) return false
        val prepareLookup = {
            val media = io.github.gamesbyian.chunks.media.ChunksMedia.get(context).controller
            if (full == null) media.prepareLateCopy(grant.hash, target.id)
            else media.prepareJobCopy(full, EnvironmentSnapshots.LOCAL.value, target.id)
        }
        val late = LateRoute(grant.hash, registration, target.id, grant.directory, policy, grant.ruleId,
            prepareLookup = { current() && prepareLookup() }, current = current)
        if (full != null) return copyFull(context, target, grant, full, registration, running, late, prepareLookup, source, store, owner,
            current, clock)
        val ticket = owner.begin(ProtocolOperationReceiptOwner.Key(target.id, grant.hash),
            RemoteCredentialLock.capture().toString(), ProtocolOperationKind.COPY_TARGET) ?: return false
        ticket.rule = TransferActionOrigin.ROUTING
        try {
            if (!claimForCopy(context, store, grant, clock())) return false
            val claimed = grant.copy(state = LateRouteGrant.State.SENT)
            val history = RoutingHistory(context.noBackupFilesDir, localScope, targetScope, grant.hash)
            val entry = history.begin(RoutingHistory.Match.AUTOMATIC)
            if (entry == null) { store.settle(claimed, LateRouteGrant.State.REFUSED, clock()); return false }
            val here = source()
            val attempt = performJobCopy(context, owner, ticket, here, EnvironmentSnapshots.LOCAL.value, target, grant.hash,
                start = false, late = late, recordMatch = { proof -> current() && history.record(entry, proof) }, ownerCurrent = current)
            var alias: TransferAliasStore.MoveAliasCarry? = null
            var art: CarriedArt? = null
            if (attempt.result is ClientJobTransfer.CopyResult.Copied)
                carryJobPresentation(context, grant.hash, EnvironmentSnapshots.LOCAL.value, localScope, target, current)
                    ?.let { alias = it.first; art = it.second }
            settleJobCopyHistory(history, entry, attempt, alias, art, keepNames = false, originReviewed = { false }, ownerCurrent = current)
            store.settle(claimed, when (attempt.result) {
                is ClientJobTransfer.CopyResult.Copied -> LateRouteGrant.State.COPIED
                is ClientJobTransfer.CopyResult.Refused -> LateRouteGrant.State.REFUSED
                is ClientJobTransfer.CopyResult.NotCopied ->
                    if (attempt.outcome is io.github.gamesbyian.chunks.rpc.ClientOperationOutcome.Refused) LateRouteGrant.State.REFUSED
                    else LateRouteGrant.State.UNCONFIRMED
            }, clock())
            val copied = attempt.result as? ClientJobTransfer.CopyResult.Copied
            if (copied != null && carried(context, claimed, here, target, TorrentIdentity(grant.hash, null), store, current, clock)) removeHere(store, claimed, running, clock) {
                val record = attempt.record ?: return@removeHere null
                val device = here.client as? LocalTorrentClient ?: return@removeHere null
                val reviewed = attempt.transfer?.sourceOf(copied) ?: return@removeHere null
                val key = ProtocolOperationReceiptOwner.Key(EnvironmentSnapshots.LOCAL.value, grant.hash)
                val removal = owner.begin(key, RemoteCredentialLock.capture().toString(), ProtocolOperationKind.RETIRE_SOURCE)
                    ?: return@removeHere null
                removal.rule = TransferActionOrigin.ROUTING
                try {
                    finishJobMove(TransferMoveStore(context), owner, removal, record, reviewed, EnvironmentSnapshots.LOCAL.value,
                        target.id, { here to target.createOperations() }, { current() && neverStarted(running, device, grant, registration, null) })
                } finally { owner.cancel(removal) }
            }
            return true
        } finally { owner.cancel(ticket) }
    }

    /** The same one stopped copy for a magnet that turned out to be a hybrid torrent, under its complete identity on both sides. */
    private suspend fun copyFull(
        context: Context, target: ProtocolMoveTarget, grant: LateRouteGrant, identity: TorrentIdentity,
        registration: LocalJobRegistration, running: LocalTorrentEngine, late: LateRoute, prepareLookup: () -> Boolean, source: () -> ClientOperations,
        store: LateRouteGrantStore, owner: ProtocolOperationReceiptOwner, current: () -> Boolean, clock: () -> Long
    ): Boolean {
        val local = EnvironmentSnapshots.LOCAL.value
        val here = source().client as? LocalTorrentClient ?: return false
        val there = target.createOperations()
        val port = there.client as? FullIdentityJobPort
        if (port == null) { store.settle(grant, LateRouteGrant.State.UNSUPPORTED, clock()); return false }
        // A larger file's hashes can arrive after the metadata. The permission is not spent on a definition without them.
        val definition = try { here.fullJob(identity)?.let { here.fullDefinition(it) } }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { null }
        if (definition == null) return false
        val session = try { there.session(refresh = true) }
            catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { return false }
        if (!current()) return false
        val stored = identity.storedIdentity()
        val history = fullJobHistory(context, TransferCollectionStore.LOCAL_ENGINE_SCOPE, target.aliasScope, stored) ?: return false
        val ticket = owner.begin(ProtocolOperationReceiptOwner.Key(target.id, stored), RemoteCredentialLock.capture().toString(),
            ProtocolOperationKind.FULL_COPY_TARGET) ?: return false
        ticket.rule = TransferActionOrigin.ROUTING
        try {
            if (!claimForCopy(context, store, grant, clock())) return false
            val claimed = grant.copy(state = LateRouteGrant.State.SENT)
            val transfer = FullIdentityJobTransfer(here, port)
            var layout: List<TorrentMetainfoFile>? = null
            fun unchanged() = layout.let { it != null && here.stillStoppedAndWanted(grant.hash, registration, it, identity) }
            val moves = TransferMoveStore(context)
            val attempt = performFullJobCopy(moves, owner, ticket, transfer, identity, local, target.id,
                keepLookupChoice = { unchanged() && prepareLookup() && unchanged() }, history = history,
                approvedFolder = grant.directory,
                approve = { entry, job, exported ->
                    late.prepareFull(job, exported, target.id, session)?.let { match ->
                        layout = match.files
                        match.definition.takeIf { current() && history.record(entry, match.evidence) }
                    }
                }, ownerCurrent = current)
            val copied = attempt.result as? FullIdentityJobTransfer.CopyResult.Copied
            if (copied != null) carryFullJobNames(context, stored, local, TransferCollectionStore.LOCAL_ENGINE_SCOPE, target, current)
            store.settle(claimed, when (val result = attempt.result) {
                is FullIdentityJobTransfer.CopyResult.Copied -> LateRouteGrant.State.COPIED
                is FullIdentityJobTransfer.CopyResult.Refused -> LateRouteGrant.State.REFUSED
                is FullIdentityJobTransfer.CopyResult.NotCopied ->
                    if (result.outcome is ClientOperationOutcome.Refused) LateRouteGrant.State.REFUSED
                    else LateRouteGrant.State.UNCONFIRMED
            }, clock())
            if (copied != null && carried(context, claimed, source(), target, identity, store, current, clock)) removeHere(store, claimed, running, clock) {
                attempt.record?.let { finishFullJobMove(moves, owner, it, copied.source, transfer, local, target.id,
                    TransferActionOrigin.ROUTING) { current() && neverStarted(running, here, grant, registration, identity) } }
            }
            return true
        } finally { owner.cancel(ticket) }
    }

    /** False when a rule that was to be carried is not in place there: the job here, which still has it, is then kept. */
    private suspend fun carried(context: Context, claimed: LateRouteGrant, here: ClientOperations, target: ProtocolMoveTarget,
                                identity: TorrentIdentity, store: LateRouteGrantStore, current: () -> Boolean, clock: () -> Long): Boolean {
        if (!claimed.carryRules) return true
        val notes = CarryJobRules.carry(context, here.client, EnvironmentSnapshots.LOCAL.value, tr("common.this_device_2", "This device"), target, identity, current)
        if (notes.all { it.carried }) return true
        store.read()?.singleOrNull { it.id == claimed.id && it.state == LateRouteGrant.State.COPIED }
            ?.let { store.settle(it, LateRouteGrant.State.RULES, clock()) }
        return false
    }

    /** Only after a settled verified copy, and only when that was allowed too. Anything short of confirmed absence keeps the job listed. */
    private suspend fun removeHere(store: LateRouteGrantStore, claimed: LateRouteGrant, running: LocalTorrentEngine, clock: () -> Long,
                                   remove: suspend () -> ClientOperationOutcome?) {
        if (!claimed.removeHere) return
        val done = store.read()?.singleOrNull { it.id == claimed.id && it.state == LateRouteGrant.State.COPIED } ?: return
        // Saved first: an interrupted removal never reads as a plain copy.
        val asked = done.copy(state = LateRouteGrant.State.KEPT)
        if (!store.settle(done, asked.state, done.settledAt)) return
        if (!LocalMutationFence.awaitInventory(EnvironmentSnapshots.LOCAL.value)) return
        val removed = try { remove() } catch (cancel: CancellationException) {
            // The write fence also ends a removal that no longer applies. That is no reason to stop this client's other checks.
            currentCoroutineContext().ensureActive()
            null
        } finally {
            // No Local screen need be open to read the list again, and every later change on this device waits for that.
            val fence = LocalMutationFence.revision
            val revision = fence.snapshot()
            running.completeIdentityInventory()?.let { fence.acceptObservation(revision, it) }
        }
        if (removed is ClientOperationOutcome.Verified) store.settle(asked, LateRouteGrant.State.MOVED, clock())
    }

    /** A job the person started after the copy is kept. An absent one has nothing left to remove. */
    private fun neverStarted(running: LocalTorrentEngine, device: LocalTorrentClient, grant: LateRouteGrant,
                             registration: LocalJobRegistration, identity: TorrentIdentity?) =
        running.status(grant.hash, readAvailability = false, readTrackers = false).let {
            it == null || it.payloadDownloadedBytes == 0L && device.stillStoppedAndWanted(grant.hash, registration, null, identity)
        }

    fun grant(hash: String, place: String, addedAt: Long, targetId: String, binding: String, directory: String,
              policyRevision: Long, ruleId: String, now: Long = System.currentTimeMillis(), removeHere: Boolean = false,
              standing: Boolean = false, carryRules: Boolean = false) =
        LateRouteGrant(UUID.randomUUID().toString(), hash, place, addedAt, targetId, binding, directory, policyRevision, ruleId,
            now, now + LateRouteGrant.LIFETIME_MS, removeHere, standing, carryRules = carryRules)
}
