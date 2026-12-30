package io.github.gamesbyian.chunks.seeding

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.legacySeedingLocator
import io.github.gamesbyian.chunks.engine.seedingIdentity
import io.github.gamesbyian.chunks.engine.seedingFacts
import io.github.gamesbyian.chunks.engine.seedingFactsBestEffort
import io.github.gamesbyian.chunks.model.EnvironmentId
import org.json.JSONArray
import org.json.JSONObject

/** The local engine as a [SeedingController.EnginePort]. */
class LocalSeedingPort(
    private val engine: LocalTorrentEngine,
    private val rows: () -> List<LocalTransferStatus> = engine::baseInventory,
    private val current: () -> Boolean = { true }
) : SeedingController.EnginePort {
    private val registrations = mutableMapOf<String, LocalTransferStatus>()

    override fun mayMutate() = current()

    override suspend fun transfers(): List<SeedingController.Facts> {
        registrations.clear()
        return seedingFactsBestEffort(rows()) { row ->
            val owner = row.seedingIdentity() ?: return@seedingFactsBestEffort null
            if (!current() || !engine.registrationCurrent(row)) return@seedingFactsBestEffort null
            registrations[owner] = row
            row.seedingFacts(owner)
        }
    }

    override suspend fun details(facts: SeedingController.Facts): SeedingController.Facts =
        registrations[facts.infoHash]?.takeIf { current() }?.let(engine::seedingDetails) ?: facts

    override suspend fun observe(infoHash: String) =
        registrations[infoHash]?.let { engine.withSeedingRegistration(it, engine::seedingObservation) }
    override suspend fun uploadLimit(infoHash: String) =
        registrations[infoHash]?.let { engine.withSeedingRegistration(it, engine::uploadLimit) }
    override suspend fun setUploadLimit(infoHash: String, bytesPerSecond: Long?) =
        registrations[infoHash]?.let { row ->
            engine.withSeedingRegistration(row) { current() && engine.setUploadLimit(it, bytesPerSecond) }
        } == true

    override suspend fun pause(infoHash: String): Boolean {
        val row = registrations[infoHash] ?: return false
        if (!current() || !engine.registrationCurrent(row)) return false
        val result = engine.pauseIfMatching(row) { observed ->
            current() && observed.seedingIdentity() == infoHash && observed.savePath == row.savePath &&
                engine.registrationCurrent(row)
        }
        return result.outcome == LocalCommandOutcome.VERIFIED && result.status?.seedingIdentity() == infoHash &&
            engine.registrationCurrent(row)
    }
}

/** Device-private per-transfer policy snapshots for the local device. Never holds tracker URLs. */
class PreferencesAssignmentStore(
    context: Context,
    /** Null: the local device's existing store. Otherwise one exact remote account's own store. */
    environment: String? = null
) : SeedingController.AssignmentStore {
    private val local = environment == null
    private val prefs = context.applicationContext.getSharedPreferences(
        if (environment == null) "chunks_seeding_assignments"
        else "chunks_seeding_assignments_" + digest(environment), Context.MODE_PRIVATE)

    companion object {
        private const val REMOTE_BASELINE = "remote_baseline_complete_v1"
        private val remoteActivationLock = Any()
        private val v1Hash = Regex("[0-9a-f]{40}")
        private const val REMOTE_FULL_BASELINE = "remote_full_identity_baseline_v1"
        private val fullDigest = Regex("[0-9a-f]{64}")
        /** A stable, non-reversible file/key name for an environment ID (no endpoint or user in storage names). */
        internal fun digest(environment: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(environment.toByteArray()).toHexString(0, 16)
    }
    /**
     * A corrupt/wrong-type epoch must never crash the service poll or be
     * treated as a new activation: doing so could apply rules to old jobs.
     * An unreadable existing key is preserved so setEpoch refuses to reset
     * the eligibility boundary without a separate explicit recovery action.
     */
    override fun epoch(): Long? = try {
        prefs.getLong("epoch", -1L).takeIf { it >= 0 }
    } catch (_: RuntimeException) { null }

    override fun setEpoch(ms: Long): Boolean {
        if (ms < 0L) return false
        return try {
            if (prefs.contains("epoch")) false
            else prefs.edit().putLong("epoch", ms).commit()
        } catch (_: RuntimeException) { false }
    }

    internal fun remoteBaselineComplete(): Boolean = try {
        prefs.getBoolean(REMOTE_BASELINE, false) && epoch() != null
    } catch (_: RuntimeException) { false }

    /**
     * Preserve every occupied assignment, including unreadable records and
     * unresolved Stop markers. Publish the exact baseline and epoch together.
     */
    internal fun establishRemoteBaseline(ms: Long, roster: List<String>, ownerCurrent: () -> Boolean): Boolean {
        if (ms < 0L || !ownerCurrent() || roster.any { !v1Hash.matches(it) } ||
            roster.toSet().size != roster.size) return false
        return synchronized(remoteActivationLock) {
            try {
                if (prefs.contains(REMOTE_BASELINE) || !ownerCurrent()) return@synchronized false
                val now = epoch()
                if (now == null && prefs.contains("epoch")) return@synchronized false
                val transaction = prefs.edit().putBoolean(REMOTE_BASELINE, true)
                if (now == null) transaction.putLong("epoch", ms)
                val unmanaged = encode(SeedingController.Assignment(null, null, null))
                for (hash in roster) {
                    val key = "a:$hash"
                    if (!prefs.contains(key)) transaction.putString(key, unmanaged)
                }
                ownerCurrent() && transaction.commit()
            } catch (_: RuntimeException) { false }
        }
    }

    internal fun fullBaselineComplete(): Boolean = try {
        prefs.getBoolean(REMOTE_FULL_BASELINE, false)
    } catch (_: RuntimeException) { false }

    /**
     * v2 and hybrid jobs present when Smart Seeding first sees them stay unmanaged.
     * This needs no clock, and also covers accounts whose v1 baseline is older.
     */
    internal fun establishFullBaseline(roster: List<String>, ownerCurrent: () -> Boolean): Boolean {
        if (!ownerCurrent() || roster.toSet().size != roster.size || roster.any {
                io.github.gamesbyian.chunks.model.TorrentIdentity.decode(it)?.storedIdentity() != it &&
                    !fullDigest.matches(it) }) return false
        return synchronized(remoteActivationLock) {
            try {
                if (prefs.contains(REMOTE_FULL_BASELINE) || !ownerCurrent()) return@synchronized false
                val transaction = prefs.edit().putBoolean(REMOTE_FULL_BASELINE, true)
                val unmanaged = encode(SeedingController.Assignment(null, null, null))
                for (hash in roster) if (!prefs.contains("a:$hash")) transaction.putString("a:$hash", unmanaged)
                ownerCurrent() && transaction.commit()
            } catch (_: RuntimeException) { false }
        }
    }

    private fun ambiguousLegacy(owner: String): Boolean =
        local && legacySeedingLocator(owner)?.let { prefs.contains("a:$it") } == true

    override fun get(infoHash: String): SeedingController.Assignment? {
        if (ambiguousLegacy(infoHash)) return SeedingController.Assignment(null, null, null,
            note = "An older seeding record has only a short identifier. Automatic changes are blocked for this transfer.")
        val key = "a:" + infoHash.lowercase(java.util.Locale.ROOT)
        // An occupied but unreadable record may contain a previously
        // committed Pause attempt. Treating it as "no assignment" would
        // permit a new policy snapshot and repeat an uncertain engine write.
        // Fail closed for this transfer; preserve the original corrupt bytes.
        val raw = try { prefs.getString(key, null) }
            catch (_: RuntimeException) { return unreadableAssignment() }
            ?: return if (prefs.contains(key)) unreadableAssignment() else null
        return try {
            val o = JSONObject(raw)
            SeedingController.Assignment(
                policy = if (o.isNull("policy")) null else SeedingRuleStore.policy(o.getJSONObject("policy")),
                source = if (o.isNull("source")) null else SeedingResolution.Source.valueOf(o.getString("source")),
                ruleId = if (o.isNull("ruleId")) null else o.getString("ruleId"),
                reasons = o.optJSONArray("reasons")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                // Absent in assignments saved before ties were recorded: none known, never invented.
                conflicts = o.optJSONArray("conflicts")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
                stoppedByRule = if (o.isNull("stopped")) null else o.getString("stopped"),
                note = if (o.isNull("note")) null else o.getString("note"),
                stopAttemptedReason = if (o.isNull("stopAttempt")) null else o.getString("stopAttempt"),
                capPending = if (!o.has("capPending")) o.opt("note") == CAP_UNCONFIRMED
                    else o.get("capPending") as Boolean)
        } catch (_: Exception) { unreadableAssignment() }
    }

    /**
     * Chunks' own record of what one rule was frozen for on this exact environment, read without
     * contacting any client. Bounded; unreadable records are counted, never guessed.
     */
    internal fun lastKnownForRule(ruleId: String, limit: Int = 10_000): SeedingLastKnown {
        val keys = try { prefs.all.keys.filter { it.startsWith("a:") } } catch (_: RuntimeException) {
            return SeedingLastKnown(0, emptyMap(), 0, 0, 0, complete = false) }
        val policies = linkedMapOf<SeedingPolicy, Int>()
        var count = 0; var stopped = 0; var uncertain = 0; var unreadable = 0
        for (key in keys.take(limit)) {
            val a = get(key.removePrefix("a:"))
            if (a == null || (a.policy == null && a.source == null && a.note != null)) { unreadable++; continue }
            if (a.ruleId != ruleId || a.source != SeedingResolution.Source.RULE) continue
            val policy = a.policy ?: continue
            count++
            policies[policy] = (policies[policy] ?: 0) + 1
            if (a.stoppedByRule != null) stopped++
            else if (a.stopAttemptedReason != null) uncertain++
        }
        return SeedingLastKnown(count, policies, stopped, uncertain, unreadable, complete = keys.size <= limit)
    }

    private fun unreadableAssignment() = SeedingController.Assignment(
        policy = null, source = null, ruleId = null,
        note = "Saved seeding assignment could not be read; this transfer was left unchanged."
    )

    override fun replace(infoHash: String, expected: SeedingController.Assignment?, next: SeedingController.Assignment) =
        synchronized(remoteActivationLock) { get(infoHash) == expected && put(infoHash, next) }

    override fun put(infoHash: String, assignment: SeedingController.Assignment) = try {
        !ambiguousLegacy(infoHash) && prefs.edit().putString("a:" + infoHash.lowercase(), encode(assignment)).commit()
    } catch (_: RuntimeException) { false }

    private fun encode(assignment: SeedingController.Assignment): String =
        JSONObject()
            .put("policy", assignment.policy?.let { SeedingRuleStore.policy(it) } ?: JSONObject.NULL)
            .put("source", assignment.source?.name ?: JSONObject.NULL)
            .put("ruleId", assignment.ruleId ?: JSONObject.NULL)
            .put("reasons", JSONArray(assignment.reasons))
            .put("conflicts", JSONArray(assignment.conflicts))
            .put("stopped", assignment.stoppedByRule ?: JSONObject.NULL)
            .put("note", assignment.note ?: JSONObject.NULL)
            .put("capPending", assignment.capPending)
            .put("stopAttempt", assignment.stopAttemptedReason ?: JSONObject.NULL)
            .toString()
}

/** One controller step for the local device, from the foreground service poll. Unreadable rules mean no change. */
object LocalSeeding {
    const val ENVIRONMENT = EnvironmentId.LOCAL_VALUE

    suspend fun tick(context: Context, engine: LocalTorrentEngine, rows: List<LocalTransferStatus>, current: () -> Boolean,
                     nowMs: Long = System.currentTimeMillis()) {
        val snapshot = SeedingRuleStore(context).load()
        if (snapshot.unreadable) return
        SeedingController(LocalSeedingPort(engine, { rows }, current), PreferencesAssignmentStore(context))
            .tick(ENVIRONMENT, snapshot.rules, snapshot.defaults[ENVIRONMENT] ?: SeedingPolicy(), nowMs)
    }
}

/** One rule's frozen assignments on one environment, as Chunks last recorded them. */
data class SeedingLastKnown(
    val transfers: Int,
    /** The limits those transfers were given, by count. */
    val policies: Map<SeedingPolicy, Int>,
    /** Confirmed paused by this rule. */
    val stoppedByRule: Int,
    /** A Pause was sent but never confirmed; it is never sent again. */
    val uncertainStops: Int,
    val unreadable: Int,
    /** False when the bound applied or the records couldn't be listed. */
    val complete: Boolean
)
