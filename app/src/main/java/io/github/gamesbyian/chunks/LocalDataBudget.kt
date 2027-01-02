package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.defaultNetworkCapabilities
import io.github.gamesbyian.chunks.storage.ExactPreferenceRecord
import android.content.Context
import android.net.NetworkCapabilities
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject

/**
 * Monthly data limit for This device (F05.05). Opt-in. It counts torrent payload bytes that
 * transfers on this device download and upload: the sum of libtorrent's per-transfer all-time
 * payload counters, taken as deltas between observations on the service poll lane. Protocol
 * overhead, DHT, tracker traffic and other apps are not counted, so a carrier's meter reads
 * higher. Counting can be limited to metered networks, as Android reports them at each
 * observation. When the period's total reaches the limit, each running transfer is paused
 * at most once through a durable journal, the same way as the low-storage hold. Resuming a
 * transfer is the person's override, respected until the period resets. Chunks never resumes
 * anything by itself, not even at the reset.
 */
internal object LocalDataBudgetPolicy {
    data class Settings(
        val enabled: Boolean = false,
        val limitBytes: Long = DEFAULT_LIMIT,
        /** Day of the month the period starts, 1–28, at local midnight. */
        val resetDay: Int = 1,
        val meteredOnly: Boolean = true
    )

    enum class Mark { ATTEMPT, HELD, OVERRIDE }

    data class Usage(
        val periodStartMillis: Long,
        val usedBytes: Long,
        /** Transfer identity → download + upload payload counter at the last observation. */
        val counters: Map<String, Long>,
        val lastObservedMillis: Long?,
        /** When counting began in this period: the period start, or later if enabled mid-period. */
        val countingSinceMillis: Long,
        /** Optional for pre-upgrade combined baselines. Negative totals denote an observation gap. */
        val downloads: Map<String, Long> = emptyMap(),
        val incomplete: Boolean = false
    )

    data class Plan(val hold: List<String>, val marks: Map<String, Mark>)

    const val GIB = 1024L * 1024 * 1024
    const val DEFAULT_LIMIT = 5 * GIB
    val LIMITS = listOf(1 * GIB, 2 * GIB, 5 * GIB, 10 * GIB, 20 * GIB, 50 * GIB)

    fun periodStart(now: Long, resetDay: Int, zone: ZoneId): Long {
        val day = resetDay.coerceIn(1, 28)
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        var start = today.withDayOfMonth(day)
        if (start.isAfter(today)) start = start.minusMonths(1)
        return start.atStartOfDay(zone).toInstant().toEpochMilli()
    }

    fun nextReset(periodStart: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(periodStart).atZone(zone).toLocalDate().plusMonths(1).atStartOfDay(zone).toInstant().toEpochMilli()

    class PayloadObservation private constructor(
        val counters: Map<String, Long>, val downloads: Map<String, Long>, val addedAt: Map<String, Long>
    ) {
        companion object {
            fun read(rows: List<LocalTransferStatus>): PayloadObservation {
                val counters = LinkedHashMap<String, Long>()
                val downloads = LinkedHashMap<String, Long>()
                val addedAt = HashMap<String, Long>()
                for (row in rows) {
                    val owner = row.pauseJournalKey()
                    val down = row.payloadDownloadedBytes
                    val up = row.payloadUploadedBytes
                    if (owner in counters || down < 0 || up < 0 || down > Long.MAX_VALUE - up) {
                        // An ambiguous reading is a gap, never a zero baseline.
                        counters[owner] = -1
                        downloads.remove(owner)
                        addedAt.remove(owner)
                    } else {
                        counters[owner] = down + up
                        downloads[owner] = down
                        row.addedAtEpochMillis?.let { addedAt[owner] = it }
                    }
                }
                return PayloadObservation(counters, downloads, addedAt)
            }
        }
    }

    /**
     * Fold one complete observation into the period's total. A transfer seen for the first
     * time counts in full only when libtorrent reports it was added after the previous
     * observation; otherwise its counters become the baseline, so history before counting
     * began is never charged. A counter that went down (the transfer was removed and added
     * again) counts its new value. [metered] null (unknown) is counted: the limit errs high.
     */
    fun account(settings: Settings, usage: Usage?, observed: PayloadObservation, now: Long,
        metered: Boolean?, zone: ZoneId): Usage {
        val start = periodStart(now, settings.resetDay, zone)
        val samePeriod = usage != null && usage.periodStartMillis == start
        var used = if (samePeriod) usage!!.usedBytes else 0L
        val since = when {
            samePeriod -> usage!!.countingSinceMillis
            usage == null -> now
            else -> start
        }
        val counting = !settings.meteredOnly || metered != false
        var incomplete = samePeriod && usage?.incomplete == true
        val last = usage?.lastObservedMillis
        fun delta(current: Long, prior: Long) = if (current < prior) current else current - prior
        for ((owner, total) in observed.counters) {
            val down = observed.downloads[owner]
            if (down == null) {
                incomplete = true
                continue
            }
            val up = total - down
            val prev = usage?.counters?.get(owner)
            val priorDown = usage?.downloads?.get(owner)
            val added = observed.addedAt[owner]
            val increase = when {
                prev == null -> if (last != null && added != null && added in last..now) total else 0L
                prev < 0 -> { incomplete = true; 0L }
                priorDown == null -> delta(total, prev)
                priorDown !in 0L..prev -> { incomplete = true; 0L }
                else -> delta(down, priorDown) + delta(up, prev - priorDown)
            }
            if (counting) used += minOf(increase, Long.MAX_VALUE - used)
        }
        return Usage(start, used, observed.counters, now, since, observed.downloads, incomplete)
    }

    /** Running and moving or able to move payload; a check-only or stopped job is left alone. */
    fun holdable(t: LocalTransferStatus) = !t.stopped && !t.stopsAfterCheck &&
        (t.state == LocalTransferState.DOWNLOADING || t.state == LocalTransferState.SEEDING ||
            t.state == LocalTransferState.FINISHED || t.state == LocalTransferState.DOWNLOADING_METADATA)

    /**
     * One decision from one complete observation. A held transfer seen running again was
     * resumed by the person (override); a missing transfer leaves the journal. New holds only
     * while the limit is reached and, when only metered data counts, only on a metered network.
     */
    fun plan(settings: Settings, usage: Usage?, marks: Map<String, Mark>, observed: List<LocalTransferStatus>,
        metered: Boolean?): Plan {
        val byOwner = if (marks.isEmpty()) emptyMap() else observed.associateBy { it.pauseJournalKey() }
        val next = LinkedHashMap<String, Mark>()
        marks.forEach { (hash, mark) ->
            val t = byOwner[hash] ?: return@forEach
            next[hash] = when (mark) {
                Mark.ATTEMPT, Mark.HELD -> if (t.stopped) Mark.HELD else Mark.OVERRIDE
                Mark.OVERRIDE -> Mark.OVERRIDE
            }
        }
        val reached = usage != null && usage.usedBytes >= settings.limitBytes
        val enforce = settings.enabled && reached && (!settings.meteredOnly || metered == true)
        val hold = if (!enforce) emptyList() else observed.mapNotNull { row ->
            if (holdable(row)) row.pauseJournalKey().takeUnless { it in next } else null
        }
        return Plan(hold, next)
    }
}

internal interface LocalDataBudgetJournal {
    fun read(): LocalDataBudgetStore.State
    /** Commits only while the observed policy and journal are still current. */
    fun writeIfCurrent(
        expected: LocalDataBudgetStore.State,
        usage: LocalDataBudgetPolicy.Usage?,
        marks: Map<String, LocalDataBudgetPolicy.Mark>
    ): Boolean
}

/** Device-private settings, the period's count and the at-most-once hold journal. */
internal class LocalDataBudgetStore(context: Context) : LocalDataBudgetJournal {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val savedMarks = ExactPreferenceRecord(prefs, K_MARKS, "{}") { source ->
        val marksJson = JSONObject(source)
        marksJson.keys().asSequence().mapNotNull { hash ->
            runCatching { hash to LocalDataBudgetPolicy.Mark.valueOf(marksJson.getString(hash)) }.getOrNull()
        }.toMap()
    }
    private val savedUsage = ExactPreferenceRecord(prefs, K_USAGE) { text ->
        val o = JSONObject(text)
        val c = o.getJSONObject("counters")
        val downloads = o.optJSONObject("downloads") ?: JSONObject()
        LocalDataBudgetPolicy.Usage(o.getLong("start"), o.getLong("used").also { require(it >= 0) },
            c.keys().asSequence().associateWith { c.getLong(it) },
            o.optLong("last", -1).takeIf { it >= 0 }, o.getLong("since"),
            downloads.keys().asSequence().associateWith { downloads.getLong(it) }, o.optBoolean("incomplete"))
    }

    data class State(
        val settings: LocalDataBudgetPolicy.Settings,
        val usage: LocalDataBudgetPolicy.Usage?,
        val marks: Map<String, LocalDataBudgetPolicy.Mark>,
        val settingsRevision: Long = 0
    ) {
        val held get() = marks.count { it.value != LocalDataBudgetPolicy.Mark.OVERRIDE }
        val unconfirmed get() = marks.count { it.value == LocalDataBudgetPolicy.Mark.ATTEMPT }
    }

    override fun read(): State = synchronized(journalLock) { readLocked() }

    private fun readLocked(): State = try {
        val settings = LocalDataBudgetPolicy.Settings(
            enabled = prefs.getBoolean(K_ENABLED, false),
            limitBytes = prefs.getLong(K_LIMIT, LocalDataBudgetPolicy.DEFAULT_LIMIT).coerceIn(256L * 1024 * 1024, 10_000 * LocalDataBudgetPolicy.GIB),
            resetDay = prefs.getInt(K_DAY, 1).coerceIn(1, 28),
            meteredOnly = prefs.getBoolean(K_METERED, true))
        val marks = requireNotNull(savedMarks.read())
        val usage = savedUsage.readOrThrow()
        State(settings, usage, marks, settingsRevision)
    } catch (_: Exception) {
        // An unreadable journal reports the limit off with no marks: nothing new is paused
        // and nothing is resumed.
        State(LocalDataBudgetPolicy.Settings(enabled = false), null, emptyMap(), settingsRevision)
    }

    /** Apply a field edit or exact reviewed replacement under the same lock as the journal. */
    fun updateSettings(change: (LocalDataBudgetPolicy.Settings) -> LocalDataBudgetPolicy.Settings?): Boolean =
        synchronized(journalLock) {
            val settings = change(readLocked().settings) ?: return@synchronized false
            saveSettings(settings)
        }

    private fun saveSettings(settings: LocalDataBudgetPolicy.Settings): Boolean {
        val wasEnabled = prefs.getBoolean(K_ENABLED, false)
        val edit = prefs.edit().putBoolean(K_ENABLED, settings.enabled).putLong(K_LIMIT, settings.limitBytes)
            .putInt(K_DAY, settings.resetDay.coerceIn(1, 28)).putBoolean(K_METERED, settings.meteredOnly)
        // Begin a new count after enabling, without charging traffic from the disabled period.
        if (settings.enabled != wasEnabled) edit.remove(K_USAGE)
        // SharedPreferences can update its in-memory state even when commit fails.
        // Invalidate work based on an earlier policy before attempting the write.
        settingsRevision++
        return edit.commit()
    }

    override fun writeIfCurrent(
        expected: State,
        usage: LocalDataBudgetPolicy.Usage?,
        marks: Map<String, LocalDataBudgetPolicy.Mark>
    ): Boolean = synchronized(journalLock) {
        if (readLocked() != expected) return@synchronized false
        val m = JSONObject(); marks.forEach { (k, v) -> m.put(k, v.name) }
        val edit = prefs.edit().putString(K_MARKS, m.toString())
        if (usage == null) edit.remove(K_USAGE) else {
            val c = JSONObject(); usage.counters.forEach { (k, v) -> c.put(k, v) }
            val downloads = JSONObject()
            usage.downloads.forEach { (k, v) -> downloads.put(k, v) }
            edit.putString(K_USAGE, JSONObject().put("downloads", downloads).put("incomplete", usage.incomplete).put("start", usage.periodStartMillis).put("used", usage.usedBytes)
                .put("counters", c).put("last", usage.lastObservedMillis ?: -1).put("since", usage.countingSinceMillis).toString())
        }
        edit.commit()
    }

    companion object {
        const val PREFS = "chunks_local_data_budget_v1"
        private val journalLock = Any()
        private var settingsRevision = 0L
        private const val K_ENABLED = "enabled"; private const val K_LIMIT = "limit_bytes"; private const val K_DAY = "reset_day"
        private const val K_METERED = "metered_only"; private const val K_USAGE = "usage"; private const val K_MARKS = "marks"
    }
}

internal object LocalDataBudget {
    fun interface Port {
        fun pause(reviewed: LocalTransferStatus): LocalCommandOutcome
    }

    const val PERSIST_EVERY_MS = 30_000L

    data class TickResult(val newlyHeld: Int, val usage: LocalDataBudgetPolicy.Usage?, val limitBytes: Long)

    /** Android's view of the default network: null when unknown. Off the main thread. */
    fun metered(context: Context): Boolean? =
        context.defaultNetworkCapabilities()?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)?.not()

    fun mayPause(
        store: LocalDataBudgetJournal, current: LocalTransferStatus, now: Long, metered: Boolean?,
        zone: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        val state = store.read()
        val usage = state.usage ?: return false
        val settings = state.settings
        return settings.enabled && state.marks[current.pauseJournalKey()] == LocalDataBudgetPolicy.Mark.ATTEMPT &&
            LocalDataBudgetPolicy.holdable(current) && usage.usedBytes >= settings.limitBytes &&
            usage.periodStartMillis == LocalDataBudgetPolicy.periodStart(now, settings.resetDay, zone) &&
            (!settings.meteredOnly || metered == true)
    }

    /** One step from the foreground-service poll lane, after a complete inventory read. */
    fun tick(
        store: LocalDataBudgetJournal,
        port: Port,
        observed: List<LocalTransferStatus>,
        now: Long,
        readMetered: () -> Boolean?,
        zone: ZoneId = ZoneId.systemDefault(),
        payload: () -> LocalDataBudgetPolicy.PayloadObservation = { LocalDataBudgetPolicy.PayloadObservation.read(observed) }
    ): TickResult {
        val state = store.read()
        val settings = state.settings
        if (!settings.enabled && state.marks.isEmpty()) return TickResult(0, state.usage, settings.limitBytes)
        val metered = if (settings.enabled && settings.meteredOnly) readMetered() else null
        val usage = if (settings.enabled) LocalDataBudgetPolicy.account(settings, state.usage, payload(), now, metered, zone)
            else state.usage
        // A new period forgets overrides and holds; held transfers stay paused until resumed.
        val newPeriod = usage != null && state.usage != null && usage.periodStartMillis != state.usage.periodStartMillis
        val priorMarks = if (newPeriod) emptyMap() else state.marks
        val plan = LocalDataBudgetPolicy.plan(settings, usage, priorMarks, observed, metered)
        val marks = LinkedHashMap(plan.marks)
        val targets = reviewedPauseTargets(observed, plan.hold)
        if (targets.isEmpty()) {
            // The meter is sampled per observation. Keep a changed baseline even for an
            // unmetered read so a later metered poll cannot charge its already observed bytes.
            val meteredBaselineChanged = settings.meteredOnly &&
                (usage?.counters != state.usage?.counters || usage?.downloads != state.usage?.downloads)
            val stale = usage != null && (state.usage == null || newPeriod ||
                usage.incomplete != state.usage.incomplete ||
                usage.counters.any { (key, value) -> (value < 0) != ((state.usage.counters[key] ?: 0) < 0) } ||
                now - (state.usage.lastObservedMillis ?: 0L) >= PERSIST_EVERY_MS || usage.counters.keys != state.usage.counters.keys)
            if (marks != state.marks || stale || meteredBaselineChanged || (usage == null) != (state.usage == null))
                store.writeIfCurrent(state, usage, marks.toMap())
            return TickResult(0, usage, settings.limitBytes)
        }
        targets.forEach { marks[it.pauseJournalKey()] = LocalDataBudgetPolicy.Mark.ATTEMPT }
        // Record every attempt before dispatching any Pause; if that fails, send nothing.
        val reserved = state.copy(usage = usage, marks = marks.toMap())
        if (!store.writeIfCurrent(state, reserved.usage, reserved.marks)) return TickResult(0, usage, settings.limitBytes)
        var held = 0
        targets.forEach { reviewed ->
            val hash = reviewed.pauseJournalKey()
            val outcome = try { port.pause(reviewed) } catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
            when (outcome) {
                LocalCommandOutcome.VERIFIED -> { marks[hash] = LocalDataBudgetPolicy.Mark.HELD; held++ }
                LocalCommandOutcome.NOT_FOUND, LocalCommandOutcome.REFUSED -> marks.remove(hash)
                // Possibly paused: remains ATTEMPT and is never sent again; the next read decides.
                LocalCommandOutcome.UNCERTAIN -> Unit
            }
        }
        val settled = store.writeIfCurrent(reserved, usage, marks.toMap())
        return TickResult(if (settled) held else 0, usage, settings.limitBytes)
    }
}
