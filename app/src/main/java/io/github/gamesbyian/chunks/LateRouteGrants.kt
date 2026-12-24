package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.rpc.ClientJobTransfer
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.LateRoute
import io.github.gamesbyian.chunks.rpc.LocalJobRegistration
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
    val state: State = State.WAITING, val settledAt: Long = 0
) {
    enum class State(val text: String) {
        WAITING("Waiting for metadata"),
        SENT("Sent, but the result was not recorded. Check the client. Nothing is sent again"),
        COPIED("Copied"),
        REFUSED("Not copied: the client refused it, or the job, rule or client no longer matched what you allowed"),
        UNCONFIRMED("May have been copied. Check the client. Nothing is sent again"),
        ENDED("Ended: the transfer, client or rules changed"),
        EXPIRED("Ended: metadata did not arrive in time")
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
    fun read(): List<LateRouteGrant>? = synchronized(LOCK) {
        try {
            JSONArray(prefs.getString(K_GRANTS, null) ?: return@synchronized emptyList())
                .let { a -> (0 until a.length()).map { decode(a.getJSONObject(it)) } }
        } catch (_: Exception) { null }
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

    private fun replace(expected: LateRouteGrant, next: LateRouteGrant) = change { rows ->
        if (rows.none { it == expected }) null else rows.map { if (it == expected) next else it }
    }

    private fun change(edit: (List<LateRouteGrant>) -> List<LateRouteGrant>?): Boolean = synchronized(LOCK) {
        val next = edit(read() ?: return@synchronized false) ?: return@synchronized false
        val before = prefs.getString(K_GRANTS, null)
        val saved = try {
            prefs.edit().putString(K_GRANTS, JSONArray().apply { next.forEach { put(encode(it)) } }.toString()).commit()
        } catch (_: RuntimeException) { false }
        // A failed commit can still change the cache; never let an unsaved permission or claim be read back as saved.
        if (!saved) prefs.edit().putString(K_GRANTS, before).commit()
        revision.value++
        saved
    }

    companion object {
        private val LOCK = Any()
        private const val K_GRANTS = "grants"
        const val MAX = 32
        private val KEEP = setOf(LateRouteGrant.State.SENT, LateRouteGrant.State.UNCONFIRMED)
        val revision = MutableStateFlow(0L)

        private fun encode(g: LateRouteGrant) = JSONObject().put("id", g.id).put("hash", g.hash).put("place", g.place)
            .put("added", g.addedAt).put("target", g.targetId).put("binding", g.targetBinding).put("directory", g.directory)
            .put("policy", g.policyRevision).put("rule", g.ruleId).put("at", g.grantedAt).put("until", g.expiresAt)
            .put("state", g.state.name).put("settled", g.settledAt)

        private fun decode(o: JSONObject) = LateRouteGrant(o.getString("id"), o.getString("hash"), o.getString("place"),
            o.getLong("added"), o.getString("target"), o.getString("binding"), o.getString("directory"), o.getLong("policy"),
            o.getString("rule"), o.getLong("at"), o.getLong("until"), LateRouteGrant.State.valueOf(o.getString("state")),
            o.getLong("settled"))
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
            val row = running.status(grant.hash) ?: continue
            if (row.infoHash != grant.hash || row.savePath != grant.place || row.addedAtEpochMillis != grant.addedAt) {
                store.settle(grant, LateRouteGrant.State.ENDED, now)
                continue
            }
            if (!row.metadataKnown || row.nativeReviewToken.isBlank()) continue
            // Started here: this device is downloading it, so the stopped copy no longer applies.
            if (row.payloadDownloadedBytes > 0) { store.settle(grant, LateRouteGrant.State.ENDED, now); continue }
            if (!row.stopped || row.stopsAfterCheck) continue
            if (copy(context, target, grant, policy, LocalJobRegistration(row.nativeReviewToken, row.savePath), running, engine,
                    source, store, policies, receipts, localAllowed, ownerCurrent, clock)) attempted++
        }
        attempted
    }

    private suspend fun copy(
        context: Context, target: ProtocolMoveTarget, grant: LateRouteGrant, policy: SmartRoutingPolicyStore.Read.Ready,
        registration: LocalJobRegistration, running: LocalTorrentEngine, engine: () -> LocalTorrentEngine?,
        source: () -> ClientOperations, store: LateRouteGrantStore, policies: SmartRoutingPolicyStore,
        receipts: ProtocolOperationReceiptOwner?, localAllowed: () -> Boolean, ownerCurrent: () -> Boolean, clock: () -> Long
    ): Boolean {
        val owner = receipts ?: run { ProtocolOperationReceipts.install(context); ProtocolOperationReceipts.owner }
        val targetScope = target.aliasScope ?: return false
        val localScope = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val current = { ownerCurrent() && localAllowed() && clock() in 1 until grant.expiresAt && engine() === running &&
            policies.read() == policy }
        if (!current()) return false
        val ticket = owner.begin(ProtocolOperationReceiptOwner.Key(target.id, grant.hash),
            RemoteCredentialLock.capture().toString(), ProtocolOperationKind.COPY_TARGET) ?: return false
        ticket.rule = TransferActionOrigin.ROUTING
        try {
            if (!store.claim(grant)) return false
            val claimed = grant.copy(state = LateRouteGrant.State.SENT)
            val history = RoutingHistory(context.noBackupFilesDir, localScope, targetScope, grant.hash)
            val entry = history.begin(RoutingHistory.Match.AUTOMATIC)
            if (entry == null) { store.settle(claimed, LateRouteGrant.State.REFUSED, clock()); return false }
            val late = LateRoute(grant.hash, registration, target.id, grant.directory, policy, grant.ruleId, prepareLookup = {
                current() && io.github.gamesbyian.chunks.media.ChunksMedia.get(context).controller.prepareLateCopy(grant.hash, target.id)
            }, current = current)
            val attempt = performJobCopy(context, owner, ticket, source(), EnvironmentSnapshots.LOCAL.value, target, grant.hash,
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
            return true
        } finally { owner.cancel(ticket) }
    }

    fun grant(hash: String, place: String, addedAt: Long, targetId: String, binding: String, directory: String,
              policyRevision: Long, ruleId: String, now: Long = System.currentTimeMillis()) =
        LateRouteGrant(UUID.randomUUID().toString(), hash, place, addedAt, targetId, binding, directory, policyRevision, ruleId,
            now, now + LateRouteGrant.LIFETIME_MS)
}
