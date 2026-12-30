package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionRule
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientSpeedModeEditor
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import io.github.gamesbyian.chunks.rpc.TorrentClient
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

/** One change to an exact saved client that Chunks settles at a chosen time; all of them share [TemporarySpeedMode]'s pass. */
internal interface TimedClientChange {
    val profileId: String
    val binding: String
    val nextTryMillis: Long
    /** Nothing was sent; look again later. */
    fun later(now: Long)
    /** The saved client is gone or is another account now. */
    fun gone(now: Long)
    suspend fun settle(now: Long, owner: () -> Boolean, client: TorrentClient)
}

/**
 * O043: a saved client's alternative limits switched on for a chosen time. At the end, a fresh read must show the
 * alternative mode still on with every limit as it was after the switch; only then is the mode switched back. If the
 * person or the client's own schedule changed anything meanwhile, Chunks leaves the client as it is. A lost reply is
 * only ever settled by a later read, never by sending the switch again.
 */
internal object TemporarySpeedMode {
    const val JOB_ID = 4114
    const val RETRY_MS = 15L * 60_000
    const val MIN_DELAY_MS = 60_000L
    val DURATIONS = listOf(30L * 60_000 to "30 minutes", 60L * 60_000 to "1 hour", 3L * 60 * 60_000 to "3 hours")

    data class Override(
        val profileId: String,
        /** [CompletionHandoff.clientBinding] of the saved client: the same server and account. */
        val binding: String,
        val revertAtMillis: Long,
        /** The client as read right after the switch. */
        val expected: NativeBandwidth,
        val nextTryMillis: Long = revertAtMillis,
        /** A switch back was sent and its reply was lost: only a read may settle it. */
        val sent: Boolean = false
    )

    data class Result(val profileId: String, val atMillis: Long, val text: String)

    class Store(context: Context) {
        private val prefs = context.applicationContext.getSharedPreferences("chunks_temporary_speed_mode_v1", Context.MODE_PRIVATE)

        /** Null when the saved overrides cannot be read: nothing is switched until they are reset. */
        fun overridesOrNull(): List<Override>? = synchronized(LOCK) {
            try {
                val raw = prefs.getString(K_OVERRIDES, null) ?: return@synchronized emptyList()
                JSONArray(raw).let { a -> (0 until a.length()).map { decode(a.getJSONObject(it)) } }
            } catch (_: Exception) { null }
        }

        fun results(): List<Result> = synchronized(LOCK) {
            try {
                val a = JSONArray(prefs.getString(K_RESULTS, "[]"))
                (0 until a.length()).map { a.getJSONObject(it).let { o -> Result(o.getString("p"), o.getLong("t"), o.getString("x")) } }
            } catch (_: Exception) { emptyList() }
        }

        /** One override per client; a new one replaces the earlier one. */
        fun put(o: Override): Boolean = synchronized(LOCK) {
            val all = overridesOrNull() ?: return@synchronized false
            write(all.filter { it.profileId != o.profileId } + o, null)
        }

        /** Replaces [expected] only if it is still the saved override for its client. */
        fun replace(expected: Override, next: Override): Boolean = synchronized(LOCK) {
            val all = overridesOrNull() ?: return@synchronized false
            if (expected !in all) return@synchronized false
            write(all.map { if (it == expected) next else it }, null)
        }

        /** Ends [expected] with a result the person can read, if it is still the saved override. */
        fun finish(expected: Override, at: Long, text: String): Boolean = synchronized(LOCK) {
            val all = overridesOrNull() ?: return@synchronized false
            if (expected !in all) return@synchronized false
            write(all - expected, Result(expected.profileId, at, text))
        }

        /** Chunks itself changed a normal limit from [before] to [after]; that is not someone else's change. */
        fun adopt(profileId: String, binding: String, before: NativeBandwidth, after: NativeBandwidth) = synchronized(LOCK) {
            val pending = overridesOrNull()?.singleOrNull { it.profileId == profileId && it.binding == binding && it.expected == before }
            if (pending != null) replace(pending, pending.copy(expected = after))
        }

        /** The person cancels: nothing is switched later. */
        fun cancel(profileId: String): Boolean = synchronized(LOCK) {
            val all = overridesOrNull() ?: return@synchronized false
            write(all.filter { it.profileId != profileId }, null)
        }

        fun reset(): Boolean = synchronized(LOCK) {
            try { prefs.edit().clear().commit() } catch (_: RuntimeException) { false }
        }

        private fun write(all: List<Override>, result: Result?): Boolean = try {
            val edit = prefs.edit().putString(K_OVERRIDES, JSONArray().apply { all.forEach { put(encode(it)) } }.toString())
            if (result != null) {
                val kept = (results().filter { it.profileId != result.profileId } + result).takeLast(MAX_RESULTS)
                edit.putString(K_RESULTS, JSONArray().apply {
                    kept.forEach { put(JSONObject().put("p", it.profileId).put("t", it.atMillis).put("x", it.text)) }
                }.toString())
            }
            edit.commit()
        } catch (_: RuntimeException) { false }

        private companion object {
            val LOCK = Any()
            const val K_OVERRIDES = "overrides"
            const val K_RESULTS = "results"
            const val MAX_RESULTS = 20
        }
    }

    private fun encode(o: Override) = JSONObject().put("p", o.profileId).put("b", o.binding).put("at", o.revertAtMillis)
        .put("next", o.nextTryMillis).put("sent", o.sent).put("bw", encode(o.expected))

    private fun decode(o: JSONObject) = Override(o.getString("p"), o.getString("b"), o.getLong("at"),
        decodeBandwidth(o.getJSONObject("bw")), o.getLong("next"), o.getBoolean("sent"))

    private fun encode(l: NativeBandwidth.Limit) = JSONObject().put("e", l.enabled).put("r", l.bytesPerSecond)
        .apply { l.unlimitedWireValue?.let { put("u", it) } }

    private fun decodeLimit(o: JSONObject) = NativeBandwidth.Limit(o.getBoolean("e"), o.getLong("r"),
        if (o.has("u")) o.getLong("u") else null)

    private fun encode(b: NativeBandwidth) = JSONObject().put("d", encode(b.download)).put("u", encode(b.upload)).apply {
        b.alternate?.let { put("a", JSONObject().put("e", it.enabled).put("d", it.downloadBytesPerSecond)
            .put("u", it.uploadBytesPerSecond).put("z", it.zeroIsUnlimited)) }
        b.nativeStepBytes?.let { put("s", it) }
    }

    private fun decodeBandwidth(o: JSONObject) = NativeBandwidth(decodeLimit(o.getJSONObject("d")), decodeLimit(o.getJSONObject("u")),
        o.optJSONObject("a")?.let { NativeBandwidth.Alternate(it.getBoolean("e"), it.getLong("d"), it.getLong("u"), it.getBoolean("z")) },
        if (o.has("s")) o.getLong("s") else null)

    /**
     * Settles [o] if it is due: reads the client, then switches back once, only while [owner] holds. Returns true when a
     * switch was sent. A read failure or a stop before sending leaves the override for a later try.
     */
    suspend fun revert(store: Store, o: Override, now: Long, owner: () -> Boolean, client: TorrentClient): Boolean {
        if (now < o.nextTryMillis) return false
        val later = o.copy(nextTryMillis = now + RETRY_MS)
        if (!owner()) { store.replace(o, later); return false }
        val current = try {
            client.nativeBandwidth()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) { null }
        val alternate = current?.alternate
        when {
            current == null -> { store.replace(o, later); return false }
            alternate == null || !alternate.enabled -> {
                store.finish(o, now, if (o.sent) "Switched back to normal limits." else "Already on normal limits; nothing was changed.")
                return false
            }
            o.sent -> {
                // Never send the switch twice: an unconfirmed switch that did not take is left to the person.
                store.finish(o, now, "Could not confirm the switch back to normal limits. Check the client.")
                return false
            }
            !ClientSpeedModeEditor.unchangedExceptMode(o.expected, current) -> {
                store.finish(o, now, "Limits changed since the switch, so they were left as they are.")
                return false
            }
        }
        val reviewed = current ?: return false
        val sent = o.copy(sent = true, nextTryMillis = now + RETRY_MS)
        // Record the send at the last moment before the request, so a stop before it leaves nothing marked sent.
        var dispatched = false
        val boundary = ClientOperationWriteBoundary {
            if (!store.replace(o, sent)) throw CancellationException("The switch back could not be recorded")
            dispatched = true
        }
        val outcome = try {
            kotlinx.coroutines.withContext(RemoteWriteOwnerFence(owner) + boundary) {
                ClientSpeedModeEditor(client).apply(reviewed, false)
            }
        } catch (cancel: CancellationException) {
            if (!dispatched) store.replace(o, later)
            throw cancel
        } catch (_: Exception) {
            SettingEditOutcome.Uncertain("No confirmed reply")
        }
        val saved = if (dispatched) sent else o
        when (outcome) {
            is SettingEditOutcome.Verified, is SettingEditOutcome.Unchanged -> store.finish(saved, now, "Switched back to normal limits.")
            // A failed read before the write sent nothing.
            is SettingEditOutcome.ChangedSinceReview -> if (outcome.observed == null) store.replace(saved, later)
                else store.finish(saved, now, "Limits changed since the switch, so they were left as they are.")
            is SettingEditOutcome.Refused -> store.finish(saved, now, "The client refused the switch back: ${outcome.reason}")
            // Pending or uncertain: the next read settles it.
            is SettingEditOutcome.Pending, is SettingEditOutcome.Uncertain -> if (!dispatched) store.replace(o, later)
        }
        return dispatched
    }

    private class Change(private val store: Store, private val saved: Override) : TimedClientChange {
        override val profileId get() = saved.profileId
        override val binding get() = saved.binding
        override val nextTryMillis get() = saved.nextTryMillis
        override fun later(now: Long) { store.replace(saved, saved.copy(nextTryMillis = now + RETRY_MS)) }
        override fun gone(now: Long) {
            store.finish(saved, now, "This client changed or is no longer saved, so its limits were not switched back.")
        }
        override suspend fun settle(now: Long, owner: () -> Boolean, client: TorrentClient) { revert(store, saved, now, owner, client) }
    }

    /** Everything Chunks still has to settle: timed limits (O043) and timed peer bans (O075). */
    private fun changes(context: Context): List<TimedClientChange> {
        val speed = Store(context)
        val bans = TimedPeerBans.Store(context)
        return speed.overridesOrNull().orEmpty().map { Change(speed, it) } +
            bans.bansOrNull().orEmpty().map { TimedPeerBans.Change(bans, it) } +
            remoteTimedLimits(context).map { TimedLimits.Change(context, it) }
    }

    /** One foreground pass for an exact saved client, from the policy loop. */
    suspend fun tick(context: Context, profileId: String, binding: String, owner: () -> Boolean, client: () -> TorrentClient) {
        // O040: a phone rule takes, renews or ends its lease first, so an ended one is settled in this same pass.
        if (PhoneSpeedRules.tick(context, profileId, binding, owner, client).changed) sync(context)
        val now = System.currentTimeMillis()
        val due = changes(context).filter { it.profileId == profileId && it.binding == binding && now >= it.nextTryMillis }
        if (due.isEmpty()) return
        try {
            val session = client()
            kotlinx.coroutines.withContext(TransferActionRule(TransferActionOrigin.TIMER)) {
                due.forEach { it.settle(System.currentTimeMillis(), owner, session) }
            }
        } finally {
            sync(context)
        }
    }

    private val jobOwnerLock = Any()
    @Volatile private var jobOwner: Any? = null

    internal fun startScheduledRun(owner: Any) {
        synchronized(jobOwnerLock) { jobOwner = owner }
    }

    internal fun retireScheduledRun(owner: Any): Boolean = synchronized(jobOwnerLock) {
        if (jobOwner !== owner) return@synchronized false
        jobOwner = null
        true
    }

    /** The one-shot Android job at the earliest due change, or none. */
    fun sync(context: Context): Boolean {
        if (jobOwner != null) return true
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return false
        return try {
            synchronized(jobOwnerLock) {
                if (jobOwner != null) return true
                // Read inside the scheduling lock so a late caller cannot install an older deadline.
                val next = listOfNotNull(
                    Store(context).overridesOrNull()?.minOfOrNull { it.nextTryMillis },
                    TimedPeerBans.Store(context).bansOrNull()?.minOfOrNull { it.nextTryMillis },
                    remoteTimedLimits(context).minOfOrNull { it.nextTryMillis }
                ).minOrNull()
                if (next == null) { scheduler.cancel(JOB_ID); return true }
                // Never back to back, even if a pass could not record its next try.
                val delay = (next - System.currentTimeMillis()).coerceAtLeast(MIN_DELAY_MS)
                scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, TemporarySpeedModeJobService::class.java))
                    .setMinimumLatency(delay)
                    .setOverrideDeadline(delay + RETRY_MS)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build()) == JobScheduler.RESULT_SUCCESS
            }
        } catch (_: RuntimeException) { false }
    }

    private fun remoteTimedLimits(context: Context): Sequence<TimedLimits.Timed> =
        TimedLimits.Store(context).limitsOrNull().orEmpty().asSequence().filterNot { it.rTorrent }

    private fun readableProfiles(context: Context): List<RememberedRemoteProtocolProfiles.Profile>? =
        synchronized(RemoteCredentialLock.monitor) {
            val roster = RememberedRemoteProtocolProfiles(context)
            roster.list().takeUnless { roster.unreadable }
        }

    /** Background pass: each due change with its saved client, under the login generation at the start. */
    suspend fun runOnce(
        context: Context,
        cancelled: () -> Boolean = { false },
        profiles: () -> List<RememberedRemoteProtocolProfiles.Profile>? = { readableProfiles(context) },
        clientFor: (RememberedRemoteProtocolProfiles.Profile) -> TorrentClient = {
            OverallRateClient.of(it) ?: RemoteTorrentClients.create(it.backend, it.credentials, it.delugeDaemonHostId)
        },
        locked: (RememberedRemoteProtocolProfiles.Profile) -> Boolean = { p ->
            val scope = CombinedReadOnlyProtocolAdmission.accountPrivacyScope(p.backend, p.id)
            scope == null || TransferPrivacyPolicyStore(context).mode(scope) != TransferLockMode.NEVER
        },
        now: () -> Long = System::currentTimeMillis
    ) {
        val generation = RemoteCredentialLock.capture()
        val snapshotTime = now()
        val due = changes(context).filter { it.nextTryMillis <= snapshotTime }.groupBy { it.profileId }
        if (due.isEmpty() || cancelled()) return
        val saved = profiles()?.associateBy { it.id } ?: return
        fun active() = !cancelled() && RemoteCredentialLock.current(generation)
        for ((id, pending) in due) {
            currentCoroutineContext().ensureActive()
            if (!active()) return
            val profile = saved[id]
            if (profile == null ||
                !RemoteBackgroundMonitor.automatable(profile) && !AdditionalClientFeedIntake.serves(profile) ||
                !RemoteBackgroundMonitor.eligible(profile)) {
                pending.forEach { it.gone(now()) }
                continue
            }
            val binding = CompletionHandoff.clientBinding(profile)
            val (matching, differentAccount) = pending.partition { it.binding == binding }
            differentAccount.forEach { it.gone(now()) }
            if (matching.isEmpty()) continue
            val lease = if (locked(profile)) null else AutomationGate.tryAcquire(id)
            if (lease == null) {
                matching.forEach { it.later(now()) }
                continue
            }
            try {
                val owner = { active() && !locked(profile) && profiles()?.firstOrNull { it.id == id } == profile }
                if (!owner()) continue
                val client = try {
                    clientFor(profile)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    matching.forEach { it.later(now()) }
                    continue
                }
                kotlinx.coroutines.withContext(TransferActionRule(TransferActionOrigin.TIMER)) {
                    for (change in matching) {
                        currentCoroutineContext().ensureActive()
                        if (!owner()) break
                        try {
                            change.settle(now(), owner, client)
                        } catch (cancel: CancellationException) {
                            currentCoroutineContext().ensureActive()
                            if (!active()) throw cancel
                            if (!owner()) break
                        } catch (_: Exception) {
                            change.later(now())
                        }
                    }
                }
            } finally {
                lease.close()
            }
        }
    }
}

/** Android-scheduled end of timed limits and timed peer bans. */
class TemporarySpeedModeJobService : JobService() {
    private val scheduleOwner = Any()
    private val job = ScheduledJobRun(this) {
        if (TemporarySpeedMode.retireScheduledRun(scheduleOwner)) {
            val context = applicationContext
            // Read durable retry deadlines after the exact Android run has retired.
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { TemporarySpeedMode.sync(context) }
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        TemporarySpeedMode.startScheduledRun(scheduleOwner)
        return job.start(params) { active, _ ->
            TemporarySpeedMode.runOnce(applicationContext, cancelled = { !active() })
        }
    }

    override fun onStopJob(params: JobParameters): Boolean = job.stop(params)

    override fun onDestroy() {
        job.close()
        super.onDestroy()
    }
}
