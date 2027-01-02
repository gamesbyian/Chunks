package io.github.gamesbyian.chunks.seeding

import android.content.Context
import io.github.gamesbyian.chunks.engine.legacySeedingLocator
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** Device-private policy snapshots for the local engine or one exact remote account. */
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
        /** Which activation each baseline belongs to. Absent: the one from before activations were named. */
        private const val REMOTE_ACTIVATION = "remote_baseline_activation_v1"
        private const val REMOTE_FULL_ACTIVATION = "remote_full_baseline_activation_v1"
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

    /** Whether the jobs already present when [activation] began have been recorded as not to be managed. */
    internal fun remoteBaselineComplete(activation: String): Boolean =
        baselineComplete(REMOTE_BASELINE, REMOTE_ACTIVATION, activation) && epoch() != null

    private fun baselineComplete(done: String, owner: String, activation: String): Boolean = try {
        prefs.getBoolean(done, false) &&
            (prefs.getString(owner, null) ?: RemoteSeeding.EnforcementSwitch.UNNAMED_ACTIVATION) == activation
    } catch (_: RuntimeException) { false }

    /**
     * Each activation applies only to jobs that arrive after it. Every job present now and never recorded before is
     * kept unmanaged. Preserve every occupied assignment, including unreadable records and
     * unresolved Stop markers. Publish the exact baseline and epoch together.
     */
    internal fun establishRemoteBaseline(ms: Long, roster: List<String>, activation: String, ownerCurrent: () -> Boolean): Boolean {
        if (ms < 0L || !ownerCurrent() || roster.any { !v1Hash.matches(it) } ||
            roster.toSet().size != roster.size) return false
        return synchronized(remoteActivationLock) {
            try {
                // An earlier baseline that cannot be read throws here and is never replaced.
                prefs.getBoolean(REMOTE_BASELINE, false)
                if (remoteBaselineComplete(activation) || !ownerCurrent()) return@synchronized false
                val now = epoch()
                if (now == null && prefs.contains("epoch")) return@synchronized false
                val transaction = prefs.edit().putBoolean(REMOTE_BASELINE, true).putString(REMOTE_ACTIVATION, activation)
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

    internal fun fullBaselineComplete(activation: String): Boolean =
        baselineComplete(REMOTE_FULL_BASELINE, REMOTE_FULL_ACTIVATION, activation)

    /**
     * v2 and hybrid jobs present when Smart Seeding first sees them in [activation] stay unmanaged.
     * This needs no clock, and also covers accounts whose v1 baseline is older.
     */
    internal fun establishFullBaseline(roster: List<String>, activation: String, ownerCurrent: () -> Boolean): Boolean {
        if (!ownerCurrent() || roster.toSet().size != roster.size || roster.any {
                io.github.gamesbyian.chunks.model.TorrentIdentity.decode(it)?.storedIdentity() != it &&
                    !fullDigest.matches(it) }) return false
        return synchronized(remoteActivationLock) {
            try {
                prefs.getBoolean(REMOTE_FULL_BASELINE, false)
                if (fullBaselineComplete(activation) || !ownerCurrent()) return@synchronized false
                val transaction = prefs.edit().putBoolean(REMOTE_FULL_BASELINE, true).putString(REMOTE_FULL_ACTIVATION, activation)
                val unmanaged = encode(SeedingController.Assignment(null, null, null))
                for (hash in roster) if (!prefs.contains("a:$hash")) transaction.putString("a:$hash", unmanaged)
                ownerCurrent() && transaction.commit()
            } catch (_: RuntimeException) { false }
        }
    }

    private fun ambiguousLegacy(owner: String): Boolean =
        local && legacySeedingLocator(owner)?.let { prefs.contains("a:$it") } == true

    override fun get(infoHash: String): SeedingController.Assignment? {
        if (ambiguousLegacy(infoHash)) return ambiguousAssignment()
        val key = assignmentKey(infoHash)
        // An occupied but unreadable record may contain a previously
        // committed Pause attempt. Treating it as "no assignment" would
        // permit a new policy snapshot and repeat an uncertain engine write.
        // Fail closed for this transfer; preserve the original corrupt bytes.
        val raw = try { prefs.getString(key, null) }
            catch (_: RuntimeException) { return unreadableAssignment() }
            ?: return if (prefs.contains(key)) unreadableAssignment() else null
        return decode(raw)
    }

    private fun decode(raw: String): SeedingController.Assignment = try {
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
            capPending = if (!o.has("capPending")) o.opt("note") == CAP_UNCONFIRMED.english
                else o.get("capPending") as Boolean)
    } catch (_: Exception) { unreadableAssignment() }

    private fun assignmentKey(owner: String) = "a:" + owner.lowercase(java.util.Locale.ROOT)

    private fun ambiguousAssignment() = SeedingController.Assignment(null, null, null,
        note = tr("seeding.preferences_assignment_store.an_older_seeding_record_has_only_a",
            "An older seeding record has only a short identifier. Automatic changes are blocked for this transfer."))

    /**
     * Chunks' own record of what one rule was frozen for on this exact environment, read without
     * contacting any client. Bounded; unreadable records are counted, never guessed.
     */
    internal fun lastKnownForRule(ruleId: String, limit: Int = 10_000): SeedingLastKnown {
        require(limit >= 0)
        val snapshot = try { prefs.all } catch (_: RuntimeException) {
            return SeedingLastKnown(0, emptyMap(), 0, 0, 0, complete = false)
        }
        val policies = linkedMapOf<SeedingPolicy, Int>()
        var listed = 0
        var count = 0
        var stopped = 0
        var uncertain = 0
        var unreadable = 0
        for (key in snapshot.keys) {
            if (!key.startsWith("a:")) continue
            if (++listed > limit) break
            val owner = key.removePrefix("a:")
            val legacy = if (local) legacySeedingLocator(owner) else null
            val value = if (legacy != null && "a:$legacy" in snapshot) null else snapshot[assignmentKey(owner)]
            val a = (value as? String)?.let(::decode)
            if (a == null || (a.policy == null && a.source == null && a.note != null)) {
                unreadable++
                continue
            }
            if (a.ruleId != ruleId || a.source != SeedingResolution.Source.RULE) continue
            val policy = a.policy ?: continue
            count++
            policies[policy] = (policies[policy] ?: 0) + 1
            if (a.stoppedByRule != null) stopped++
            else if (a.stopAttemptedReason != null) uncertain++
        }
        return SeedingLastKnown(count, policies, stopped, uncertain, unreadable, complete = listed <= limit)
    }

    private fun unreadableAssignment() = SeedingController.Assignment(
        policy = null, source = null, ruleId = null,
        note = tr("seeding.preferences_assignment_store.saved_seeding_assignment_could_not_be_read",
            "Saved seeding assignment could not be read; this transfer was left unchanged.")
    )

    override fun replace(infoHash: String, expected: SeedingController.Assignment?, next: SeedingController.Assignment) =
        synchronized(remoteActivationLock) { get(infoHash) == expected && put(infoHash, next) }

    override fun put(infoHash: String, assignment: SeedingController.Assignment) = try {
        !ambiguousLegacy(infoHash) && prefs.edit().putString(assignmentKey(infoHash), encode(assignment)).commit()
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
