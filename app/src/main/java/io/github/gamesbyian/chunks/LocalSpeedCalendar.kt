package io.github.gamesbyian.chunks

import android.content.Context
import android.util.AtomicFile
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.io.DataInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import org.json.JSONObject

internal data class LocalSpeedCalendar(
    val enabled: Boolean,
    val name: String,
    val zone: ZoneId,
    val days: Set<DayOfWeek>,
    val start: LocalTime,
    val end: LocalTime,
    val limits: LocalRateLimits
) {
    init {
        require(name.isNotBlank() && name.length <= 50 && '\u0000' !in name)
        require(days.isNotEmpty() && start != end && start.second == 0 && end.second == 0 &&
            start.nano == 0 && end.nano == 0 && limits != LocalRateLimits())
    }

    fun windowAt(now: Instant): LocalCalendarWindow? =
        if (enabled) activeLocalCalendarWindow(now, zone, days, start, end) else null
}

internal data class LocalCalendarWindow(val start: Instant, val end: Instant) {
    init { require(start < end) }
}

/** Overnight windows belong to their starting day. Overlaps include both occurrences. */
internal fun activeLocalCalendarWindow(
    now: Instant, zone: ZoneId, days: Set<DayOfWeek>, start: LocalTime, end: LocalTime
): LocalCalendarWindow? {
    val date = now.atZone(zone).toLocalDate()
    return listOf(date.minusDays(1), date).mapNotNull { day ->
        localCalendarWindowStartingOn(day, zone, days, start, end)?.takeIf { now >= it.start && now < it.end }
    }.maxByOrNull { it.end }
}

internal fun localCalendarWindowStartingOn(
    day: LocalDate, zone: ZoneId, days: Set<DayOfWeek>, start: LocalTime, end: LocalTime
): LocalCalendarWindow? {
    if (day.dayOfWeek !in days) return null
    // A time inside a spring gap moves forward by the gap's length.
    val from = day.atTime(start).atZone(zone).withEarlierOffsetAtOverlap().toInstant()
    val lastDay = if (end < start) day.plusDays(1) else day
    val until = lastDay.atTime(end).atZone(zone).withLaterOffsetAtOverlap().toInstant()
    return if (from < until) LocalCalendarWindow(from, until) else null
}

internal data class LocalSpeedCalendarState(
    val calendar: LocalSpeedCalendar? = null,
    val overrideWindow: LocalCalendarWindow? = null
) {
    init { require(overrideWindow == null || calendar?.enabled == true) }

    fun effective(normal: LocalRateLimits, now: Instant): LocalRateLimits {
        val selected = calendar ?: return normal
        val window = selected.windowAt(now)
        return if (window != null && window != overrideWindow) selected.limits else normal
    }
}

internal data class LocalSpeedStatus(
    val calendar: LocalSpeedCalendarState?,
    val networkLimits: LocalNetworkSpeedLimits?,
    val networks: Set<LocalNetworkKind>?,
    val now: Instant,
    val expectedLimits: LocalRateLimits?,
    val hasLiveEngine: Boolean,
    val liveLimits: LocalRateLimits?
)

/** The aggregate is committed together so a saved override cannot outlive its reviewed schedule. */
internal class LocalSpeedCalendarStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "local-speed-calendar.json"))

    fun read(): LocalSpeedCalendarState? = synchronized(fileAccess) {
        try {
            file.openRead().use { input ->
                val size = input.channel.size()
                require(size in 1..4096)
                val bytes = ByteArray(size.toInt())
                val stream = DataInputStream(input)
                stream.readFully(bytes)
                require(stream.read() == -1)
                decode(JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)))
            }
        } catch (_: FileNotFoundException) {
            if (Files.notExists(file.baseFile.toPath())) LocalSpeedCalendarState() else null
        } catch (_: Exception) { null }
    }

    fun save(state: LocalSpeedCalendarState): Boolean = synchronized(fileAccess) {
        val output = try { file.startWrite() } catch (_: Exception) { return@synchronized false }
        try {
            output.write(encode(state).toString().encodeToByteArray())
            file.finishWrite(output)
        } catch (_: Exception) {
            file.failWrite(output)
            return@synchronized false
        }
        read() == state
    }

    private companion object {
        // AtomicFile.openRead can remove a pending write. Every instance uses
        // the same lock across the file operation and its independent readback.
        val fileAccess = Any()
    }

    private fun encode(state: LocalSpeedCalendarState) = JSONObject().put("version", 1).apply {
        state.calendar?.let { calendar ->
            put("name", calendar.name)
            put("enabled", calendar.enabled)
            put("zone", calendar.zone.id)
            put("days", calendar.days.sumOf { 1 shl it.ordinal })
            put("start", calendar.start.toString())
            put("end", calendar.end.toString())
            put("download", calendar.limits.downloadBytesPerSecond)
            put("upload", calendar.limits.uploadBytesPerSecond)
        }
        state.overrideWindow?.let {
            put("overrideStart", it.start.toString())
            put("overrideEnd", it.end.toString())
        }
    }

    private fun decode(saved: JSONObject): LocalSpeedCalendarState {
        require(saved.get("version") == 1)
        if (saved.length() == 1) return LocalSpeedCalendarState()
        val mask = saved.get("days") as Int
        require(mask in 1..127)
        val calendar = LocalSpeedCalendar(saved.get("enabled") as Boolean, saved.get("name") as String,
            ZoneId.of(saved.get("zone") as String), DayOfWeek.values().filter { mask and (1 shl it.ordinal) != 0 }.toSet(),
            LocalTime.parse(saved.get("start") as String), LocalTime.parse(saved.get("end") as String),
            LocalRateLimits(saved.get("download") as Int, saved.get("upload") as Int))
        val override = if (saved.has("overrideStart") || saved.has("overrideEnd")) {
            LocalCalendarWindow(Instant.parse(saved.get("overrideStart") as String), Instant.parse(saved.get("overrideEnd") as String))
        } else null
        return LocalSpeedCalendarState(calendar, override)
    }
}

/** Serial owner only. A failed write can be corroborated by a later read, with no blind redispatch. */
internal class LocalSpeedCalendarEnforcement {
    private var verified: LocalRateLimits? = null
    private var attempted: LocalRateLimits? = null

    fun confirm(limits: LocalRateLimits) {
        verified = limits
        attempted = null
    }

    fun reconcile(limits: LocalRateLimits, explicit: Boolean = false,
        read: () -> LocalRateLimits, apply: (LocalRateLimits) -> LocalRateLimits): Boolean {
        if (!explicit && verified == limits) return true
        val observed = read()
        if (observed == limits) {
            confirm(limits)
            return true
        }
        verified = null
        if (!explicit && attempted == limits) return false
        return applyReviewed(limits, apply) == limits
    }

    fun applyReviewed(limits: LocalRateLimits, apply: (LocalRateLimits) -> LocalRateLimits): LocalRateLimits {
        verified = null
        attempted = limits
        return apply(limits).also { if (it == limits) confirm(limits) }
    }
}
