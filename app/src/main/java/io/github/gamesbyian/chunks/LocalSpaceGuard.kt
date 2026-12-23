package io.github.gamesbyian.chunks

import android.content.Context
import android.os.StatFs
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.json.JSONObject
import java.io.File

/**
 * Low-storage download hold for Local Device (STORAGE-AND-EXTRACTION "Storage accounting and
 * quotas", #70): when the volume a running, incomplete transfer writes to has less free space
 * than the person's chosen floor, Chunks pauses that transfer once. Completed transfers are
 * never paused, so seeding continues. Chunks never resumes a held transfer by itself; resuming
 * it in Transfers is the person's override and is respected until space recovers.
 *
 * Off by default: no floor is imposed without consent. The hold is a pause of new writes by
 * this app, not a guarantee against every concurrent write on the device.
 */
internal object LocalSpaceGuardPolicy {
    /** [enforceLimits]: also hold a download that would pass a saved folder or volume limit. */
    data class Settings(val enabled: Boolean = false, val floorBytes: Long = DEFAULT_FLOOR, val enforceLimits: Boolean = false)

    /** Journal states per exact transfer identity; ATTEMPT is written before the Pause and never re-sent. */
    enum class Mark { ATTEMPT, HELD, OVERRIDE }

    data class Plan(val hold: List<String>, val marks: Map<String, Mark>)

    const val GIB = 1024L * 1024 * 1024
    const val DEFAULT_FLOOR = 2 * GIB
    val FLOORS = listOf(1 * GIB, 2 * GIB, 5 * GIB, 10 * GIB)

    /** Space has recovered once it is a quarter above the floor (hysteresis). */
    fun recovered(free: Long, floor: Long) = free >= floor + floor / 4

    /** Writing payload or about to: metadata known and wanted bytes still missing. */
    fun incomplete(t: LocalTransferStatus) = t.metadataKnown && t.wantedBytes > 0 && t.doneBytes < t.wantedBytes

    /** Only a transfer actually downloading is held; a disk check or metadata fetch is left alone. */
    fun holdable(t: LocalTransferStatus) = !t.stopped && incomplete(t) &&
        t.state == io.github.gamesbyian.chunks.engine.LocalTransferState.DOWNLOADING

    /**
     * One decision from one complete observation. Unknown free space never causes a hold. A
     * transfer that is missing or complete leaves the journal; a held transfer seen running
     * again was resumed by the person (override); an override ends once space has recovered.
     */
    fun plan(
        settings: Settings,
        marks: Map<String, Mark>,
        observed: List<LocalTransferStatus>,
        limits: Map<String, LocalStorageLimits.Verdict> = emptyMap(),
        freeBytes: (String) -> Long?
    ): Plan {
        val next = LinkedHashMap<String, Mark>()
        val hold = ArrayList<String>()
        val byOwner = observed.associateBy { it.pauseJournalKey() }
        marks.forEach { (hash, mark) ->
            val t = byOwner[hash] ?: return@forEach
            if (!incomplete(t)) return@forEach
            val free = freeBytes(t.savePath)
            next[hash] = when (mark) {
                Mark.ATTEMPT, Mark.HELD -> if (t.stopped) Mark.HELD else Mark.OVERRIDE
                Mark.OVERRIDE -> {
                    val space = (settings.enforceLimits && !settings.enabled) || (free != null && recovered(free, settings.floorBytes))
                    val limit = !settings.enforceLimits || limits[hash] == LocalStorageLimits.Verdict.FITS
                    if (space && limit) return@forEach else Mark.OVERRIDE
                }
            }
        }
        if (settings.enabled || settings.enforceLimits) observed.forEach { t ->
            if (!holdable(t) || t.pauseJournalKey() in next) return@forEach
            val free = if (settings.enabled) freeBytes(t.savePath) else null
            val over = settings.enforceLimits && limits[t.pauseJournalKey()] == LocalStorageLimits.Verdict.OVER
            if (over || (free != null && free < settings.floorBytes)) hold += t.pauseJournalKey()
        }
        return Plan(hold, next)
    }
}

internal interface LocalSpaceGuardJournal {
    fun read(): LocalSpaceGuardStore.State
    /** Must return only after the marks are durable; false means nothing may be dispatched. */
    fun writeMarks(marks: Map<String, LocalSpaceGuardPolicy.Mark>, freeBytes: Long?): Boolean
}

/** Device-private settings and the at-most-once hold journal. */
internal class LocalSpaceGuardStore(context: Context) : LocalSpaceGuardJournal {
    private val prefs = context.applicationContext.getSharedPreferences("chunks_local_space_guard_v1", Context.MODE_PRIVATE)

    data class State(
        val settings: LocalSpaceGuardPolicy.Settings,
        val marks: Map<String, LocalSpaceGuardPolicy.Mark>,
        val lastFreeBytes: Long?
    ) {
        val held get() = marks.count { it.value != LocalSpaceGuardPolicy.Mark.OVERRIDE }
        val unconfirmed get() = marks.count { it.value == LocalSpaceGuardPolicy.Mark.ATTEMPT }
    }

    override fun read(): State = try {
        val json = JSONObject(prefs.getString(K_MARKS, "{}") ?: "{}")
        val marks = json.keys().asSequence().mapNotNull { hash ->
            runCatching { hash to LocalSpaceGuardPolicy.Mark.valueOf(json.getString(hash)) }.getOrNull()
        }.toMap()
        State(LocalSpaceGuardPolicy.Settings(prefs.getBoolean(K_ENABLED, false),
            prefs.getLong(K_FLOOR, LocalSpaceGuardPolicy.DEFAULT_FLOOR).coerceIn(256L * 1024 * 1024, 1024 * LocalSpaceGuardPolicy.GIB),
            prefs.getBoolean(K_LIMITS, false)),
            marks, prefs.getLong(K_FREE, -1).takeIf { it >= 0 })
    } catch (_: Exception) {
        // An unreadable journal must not drop a hold: report the guard off with no marks,
        // so nothing new is paused and nothing is resumed.
        State(LocalSpaceGuardPolicy.Settings(enabled = false), emptyMap(), null)
    }

    fun setSettings(settings: LocalSpaceGuardPolicy.Settings): Boolean =
        prefs.edit().putBoolean(K_ENABLED, settings.enabled).putLong(K_FLOOR, settings.floorBytes)
            .putBoolean(K_LIMITS, settings.enforceLimits).commit()

    /** Synchronous write: a hold is attempted only after its mark is durable. */
    override fun writeMarks(marks: Map<String, LocalSpaceGuardPolicy.Mark>, freeBytes: Long?): Boolean {
        val json = JSONObject(); marks.forEach { (k, v) -> json.put(k, v.name) }
        return prefs.edit().putString(K_MARKS, json.toString()).putLong(K_FREE, freeBytes ?: -1).commit()
    }

    private companion object {
        const val K_ENABLED = "enabled"; const val K_FLOOR = "floor_bytes"; const val K_MARKS = "marks"; const val K_FREE = "last_free"
        const val K_LIMITS = "enforce_limits"
    }
}

internal object LocalSpaceGuard {
    fun interface Port {
        fun pause(reviewed: LocalTransferStatus): LocalCommandOutcome
    }

    /** [limitHeld] of [newlyHeld] were held for a saved limit rather than for low free space. */
    data class TickResult(val newlyHeld: Int, val freeBytes: Long?, val limitHeld: Int = 0)

    /** Free bytes on the volume holding [path] (or its nearest existing parent); null when unknown. */
    fun freeBytes(path: String): Long? = try {
        var dir: File? = File(path)
        while (dir != null && !dir.exists()) dir = dir.parentFile
        dir?.let { StatFs(it.path).availableBytes }
    } catch (_: Exception) { null }

    fun mayPause(
        store: LocalSpaceGuardJournal, current: LocalTransferStatus,
        overLimit: (LocalTransferStatus) -> Boolean = { false }, free: (String) -> Long? = ::freeBytes
    ): Boolean {
        val state = store.read()
        fun low() = state.settings.enabled && free(current.savePath)?.let { it < state.settings.floorBytes } == true
        return state.marks[current.pauseJournalKey()] == LocalSpaceGuardPolicy.Mark.ATTEMPT &&
            LocalSpaceGuardPolicy.holdable(current) &&
            (low() || (state.settings.enforceLimits && overLimit(current)))
    }

    /** One step from the foreground-service poll lane, after a complete inventory read. */
    fun tick(
        store: LocalSpaceGuardJournal,
        port: Port,
        observed: List<LocalTransferStatus>,
        limits: Map<String, LocalStorageLimits.Verdict> = emptyMap(),
        free: (String) -> Long? = ::freeBytes
    ): TickResult {
        val state = store.read()
        if (!state.settings.enabled && !state.settings.enforceLimits && state.marks.isEmpty()) return TickResult(0, null)
        val cache = HashMap<String, Long?>()
        val cachedFree = { path: String -> cache.getOrPut(path) { free(path) } }
        val plan = LocalSpaceGuardPolicy.plan(state.settings, state.marks, observed, limits, cachedFree)
        val lowest = cache.values.filterNotNull().minOrNull()
        val marks = LinkedHashMap(plan.marks)
        // A full identity selects the journal entry. A non-unique native locator
        // must still refuse dispatch, even if each full identity is unique.
        val byOwner = observed.groupBy { it.pauseJournalKey() }
        val locators = observed.groupingBy { it.infoHash }.eachCount()
        val targets = plan.hold.distinct().mapNotNull { hash ->
            byOwner[hash]?.singleOrNull()?.takeIf {
                it.nativeReviewToken.isNotBlank() && locators[it.infoHash] == 1
            }
        }
        if (targets.isEmpty()) {
            if (marks != state.marks || lowest != state.lastFreeBytes) store.writeMarks(marks.toMap(), lowest)
            return TickResult(0, lowest)
        }
        targets.forEach { marks[it.pauseJournalKey()] = LocalSpaceGuardPolicy.Mark.ATTEMPT }
        // Record every attempt before dispatching any Pause; if that fails, send nothing.
        if (!store.writeMarks(marks.toMap(), lowest)) return TickResult(0, lowest)
        var held = 0
        var limitHeld = 0
        targets.forEach { reviewed ->
            val hash = reviewed.pauseJournalKey()
            val outcome = try { port.pause(reviewed) } catch (_: Exception) { LocalCommandOutcome.UNCERTAIN }
            when (outcome) {
                LocalCommandOutcome.VERIFIED -> { marks[hash] = LocalSpaceGuardPolicy.Mark.HELD; held++
                    val low = state.settings.enabled && cachedFree(reviewed.savePath)?.let { it < state.settings.floorBytes } == true
                    if (!low) limitHeld++ }
                // Gone or refused: nothing was paused by us. Keep no hold record.
                LocalCommandOutcome.NOT_FOUND, LocalCommandOutcome.REFUSED -> marks.remove(hash)
                // Possibly paused: remains ATTEMPT and is never sent again; the next read decides.
                LocalCommandOutcome.UNCERTAIN -> Unit
            }
        }
        store.writeMarks(marks.toMap(), lowest)
        return TickResult(held, lowest, limitHeld)
    }
}
