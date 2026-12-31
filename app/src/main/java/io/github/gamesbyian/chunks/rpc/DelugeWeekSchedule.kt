package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import org.json.JSONArray
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O037: Deluge's own bundled Scheduler plugin. Each hour of the week, in the server's local time, uses the normal
 * limits, the plugin's slow limits, or stops every transfer. [hours] is null while the plugin is off, because Deluge
 * then does not report it.
 */
internal data class DelugeWeekSchedule(val hours: List<List<Mode>>?, val slow: Slow?) {
    enum class Mode(private val labelMessage: Message, val wire: Int) { NORMAL(message("common.normal", "Normal"), 0), SLOW(message("rpc.deluge_week_schedule.slow", "Slow"), 1), STOPPED(message("common.stopped_2", "Stopped"), 2);
        val label: String get() = labelMessage.text }

    /** KiB/s; null is unlimited. The active counts are the plugin's own and are only shown. */
    data class Slow(val down: Double?, val up: Double?, val active: Long?, val downloading: Long?, val seeding: Long?)

    val on get() = hours != null

    /**
     * One mode for the same hours on each of [isoDays]. An end at or before the start runs into the next day, so
     * Friday 22 to 6 covers Friday evening and Saturday morning.
     */
    fun with(isoDays: Set<Int>, from: Int, to: Int, mode: Mode): List<List<Mode>>? {
        val current = hours ?: return null
        if (isoDays.isEmpty() || isoDays.any { it !in 1..DAYS } || from !in 0 until HOURS || to !in 1..HOURS || from == to) return null
        val next = current.map { it.toMutableList() }
        val length = if (to > from) to - from else HOURS - from + to
        for (day in isoDays) repeat(length) { step ->
            val hour = from + step
            next[hour % HOURS][(day - 1 + hour / HOURS) % DAYS] = mode
        }
        return next
    }

    companion object {
        const val PLUGIN = "Scheduler"
        const val HOURS = 24
        const val DAYS = 7
        /** The largest limit Deluge can hand to its engine in bytes per second. */
        const val MAX_KIB = 2_097_151L

        fun grid(value: Any?): List<List<Mode>>? {
            val rows = (value as? JSONArray)?.takeIf { it.length() == HOURS } ?: return null
            return (0 until HOURS).map { hour ->
                val row = (rows.opt(hour) as? JSONArray)?.takeIf { it.length() == DAYS } ?: return null
                (0 until DAYS).map { day ->
                    val wire = exactWireInteger(row.opt(day)) ?: return null
                    Mode.entries.firstOrNull { it.wire.toLong() == wire } ?: return null
                }
            }
        }

        fun wire(hours: List<List<Mode>>): JSONArray =
            JSONArray(hours.map { row -> JSONArray(row.map { it.wire }) })

        fun parse(config: JSONObject): DelugeWeekSchedule? {
            val hours = grid(config.opt("button_state")) ?: return null
            fun rate(key: String): Double? = (config.opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() }
            val down = rate("low_down") ?: return null
            val up = rate("low_up") ?: return null
            fun count(key: String) = exactWireInteger(config.opt(key))
            // The plugin multiplies by 1024 and hands the result to libtorrent, where zero or less means no limit.
            return DelugeWeekSchedule(hours, Slow(down.takeIf { it > 0 }, up.takeIf { it > 0 },
                count("low_active"), count("low_active_down"), count("low_active_up")))
        }
    }
}

internal enum class DelugeScheduleField { PLUGIN, HOURS, SLOW_DOWN, SLOW_UP }

internal sealed interface DelugeScheduleTarget {
    data class Plugin(val on: Boolean) : DelugeScheduleTarget
    data class Hours(val hours: List<List<DelugeWeekSchedule.Mode>>) : DelugeScheduleTarget
    /** KiB/s; null is unlimited. */
    data class Limit(val kib: Long?) : DelugeScheduleTarget
}

/** One reviewed change at a time through the shared [ClientSettingEdit] workflow. */
internal class DelugeScheduleEditor(private val client: DelugeClient, readbackAttempts: Int = 6, readbackDelayMillis: Long = 500) {
    suspend fun read() = client.weekSchedule()
    /** What the plugin applies this hour. It changes by itself, so it is never part of a review. */
    suspend fun now() = client.weekScheduleNow()

    private val edit = ClientSettingEdit(object : ClientSettingFamily<DelugeWeekSchedule, DelugeScheduleField, DelugeScheduleTarget> {
        override suspend fun read() = client.weekSchedule()
        override suspend fun write(reviewed: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget) =
            client.setWeekSchedule(field, target)
        override fun representable(reviewed: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget) =
            Companion.representable(reviewed, field, target)
        override fun satisfies(observed: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget) = when (field) {
            DelugeScheduleField.PLUGIN -> (target as? DelugeScheduleTarget.Plugin)?.on == observed.on
            DelugeScheduleField.HOURS -> (target as? DelugeScheduleTarget.Hours)?.hours == observed.hours
            DelugeScheduleField.SLOW_DOWN -> observed.slow.let { it != null && it.down == (target as? DelugeScheduleTarget.Limit)?.kib?.toDouble() }
            DelugeScheduleField.SLOW_UP -> observed.slow.let { it != null && it.up == (target as? DelugeScheduleTarget.Limit)?.kib?.toDouble() }
        }
        override fun unchangedExcept(reviewed: DelugeWeekSchedule, observed: DelugeWeekSchedule, field: DelugeScheduleField) = when (field) {
            // Deluge reports the timetable only while the plugin is on.
            DelugeScheduleField.PLUGIN -> true
            DelugeScheduleField.HOURS -> observed.slow == reviewed.slow
            DelugeScheduleField.SLOW_DOWN -> observed.hours == reviewed.hours && observed.slow?.copy(down = reviewed.slow?.down) == reviewed.slow
            DelugeScheduleField.SLOW_UP -> observed.hours == reviewed.hours && observed.slow?.copy(up = reviewed.slow?.up) == reviewed.slow
        }
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_SCHEDULE) { client.actionEnvironment })

    suspend fun apply(reviewed: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget): SettingEditOutcome<DelugeWeekSchedule> =
        edit.apply(reviewed, field, target)

    companion object {
        fun representable(reviewed: DelugeWeekSchedule, field: DelugeScheduleField, target: DelugeScheduleTarget): String? = when {
            field == DelugeScheduleField.PLUGIN -> if (target is DelugeScheduleTarget.Plugin) null else tr("common.choose_on_or_off",
                "Choose on or off")
            !reviewed.on -> tr("rpc.deluge_week_schedule.turn_the_schedule_on_first", "Turn the schedule on first")
            field == DelugeScheduleField.HOURS -> if ((target as? DelugeScheduleTarget.Hours)?.hours?.let {
                    it.size == DelugeWeekSchedule.HOURS && it.all { row -> row.size == DelugeWeekSchedule.DAYS } } == true) null
                else tr("common.choose_the_days_and_hours", "Choose the days and hours")
            else -> if (target is DelugeScheduleTarget.Limit && (target.kib == null || target.kib in 1..DelugeWeekSchedule.MAX_KIB)) null
                else tr("rpc.deluge_week_schedule.enter_1_to_kib_s_or_choose",
                    "Enter 1 to {maxKIB} KiB/s, or choose unlimited",
                    DelugeWeekSchedule.MAX_KIB)
        }
    }
}
