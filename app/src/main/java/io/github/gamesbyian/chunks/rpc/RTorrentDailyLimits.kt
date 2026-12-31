package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.ClockMinute
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O037: rTorrent has no timetable setting, but its own scheduler can set the limits at two times of day. Chunks keeps
 * those two tasks under fixed names and records what they do in a private rTorrent string beside them. rTorrent holds
 * the tasks and the record in memory only, so a restart clears both together and the record never outlives the tasks.
 * [stored] is whether this rTorrent already has the record; [window] is null when no daily change is set.
 */
internal data class RTorrentDailyLimits(val stored: Boolean, val window: Window?) {
    /** KiB/s for both directions; 0 is unlimited, as in rTorrent. */
    data class Rates(val downKiB: Long, val upKiB: Long) {
        val valid get() = downKiB in 0..MAX_KIB && upKiB in 0..MAX_KIB
    }

    /** Minutes of the server's day. [during] applies from [from] until [to], and [after] from [to] until the next [from]. */
    data class Window(val from: Int, val to: Int, val during: Rates, val after: Rates) {
        val valid get() = from in 0 until DAY && to in 0 until DAY && from != to && during.valid && after.valid && during != after

        fun record() = "$VERSION $from $to ${during.downKiB} ${during.upKiB} ${after.downKiB} ${after.upKiB}"

        /** The two named tasks and the record, in that order, for one request. */
        fun calls(stored: Boolean, commands: Commands): List<Pair<String, List<Any>>> = listOf(
            commands.set to listOf("", TASK_START, clock(from), "24:00:00", command(during)),
            commands.set to listOf("", TASK_END, clock(to), "24:00:00", command(after)), record(stored, record()))
    }

    /** rTorrent 0.16 renamed its scheduler commands and later stopped listing the old names. */
    enum class Commands(val set: String, val remove: String) {
        NUMBERED("schedule2", "schedule_remove2"), DOTTED("schedule", "schedule.remove");

        companion object {
            /** Null when this rTorrent lists no complete set, so nothing is offered. */
            fun of(methods: Collection<*>): Commands? = if (!methods.containsAll(METHODS)) null
                else entries.firstOrNull { it.set in methods && it.remove in methods }
        }
    }

    companion object {
        const val RECORD = "chunks.daily_limits"
        const val TASK_START = "chunks_daily_limits_start"
        const val TASK_END = "chunks_daily_limits_end"
        const val OFF = "off"
        const val DAY = 24 * 60
        const val MAX_KIB = Int.MAX_VALUE / 1024L
        private const val VERSION = "v1"
        /** Without all of these, and one pair of [Commands], nothing is offered. */
        val METHODS = setOf("method.insert", "throttle.global_down.max_rate.set_kb",
            "throttle.global_up.max_rate.set_kb")

        fun parse(record: String): RTorrentDailyLimits? {
            if (record == OFF) return RTorrentDailyLimits(true, null)
            val parts = record.split(' ').takeIf { it.size == 7 && it[0] == VERSION } ?: return null
            val values = parts.drop(1).map { it.toLongOrNull() ?: return null }
            if (values[0] !in 0 until DAY || values[1] !in 0 until DAY) return null
            val window = Window(values[0].toInt(), values[1].toInt(), Rates(values[2], values[3]), Rates(values[4], values[5]))
            return RTorrentDailyLimits(true, window).takeIf { window.valid && window.record() == record }
        }

        fun offCalls(stored: Boolean, commands: Commands): List<Pair<String, List<Any>>> = listOf(
            commands.remove to listOf("", TASK_START), commands.remove to listOf("", TASK_END), record(stored, OFF))

        private fun record(stored: Boolean, value: String): Pair<String, List<Any>> =
            if (stored) "$RECORD.set" to listOf("", value) else "method.insert" to listOf("", RECORD, "string", value)

        private fun clock(minutes: Int) = ClockMinute.format(minutes) + ":00"

        /** Numbers only: nothing a person types reaches rTorrent's command language. */
        private fun command(rates: Rates) =
            "throttle.global_down.max_rate.set_kb=${rates.downKiB} ; throttle.global_up.max_rate.set_kb=${rates.upKiB}"
    }
}

internal data class RTorrentDailyLimitsTarget(val window: RTorrentDailyLimits.Window?)

/** The daily change as one reviewed setting through the shared [ClientSettingEdit] workflow. */
internal class RTorrentDailyLimitsEditor(private val remote: RTorrentRemote, readbackAttempts: Int = 6, readbackDelayMillis: Long = 500) {
    suspend fun read() = remote.dailyLimits()

    private val edit = ClientSettingEdit(object : ClientSettingFamily<RTorrentDailyLimits, Unit, RTorrentDailyLimitsTarget> {
        override suspend fun read() = remote.dailyLimits()
        override suspend fun write(reviewed: RTorrentDailyLimits, field: Unit, target: RTorrentDailyLimitsTarget) =
            remote.setDailyLimits(reviewed.stored, target.window)
        override fun representable(reviewed: RTorrentDailyLimits, field: Unit, target: RTorrentDailyLimitsTarget) =
            if (target.window?.valid != false) null else tr("rpc.r_torrent_daily_limits.choose_two_different_times_and_two_different",
                "Choose two different times and two different sets of limits")
        override fun satisfies(observed: RTorrentDailyLimits, field: Unit, target: RTorrentDailyLimitsTarget) = observed.window == target.window
        override fun unchangedExcept(reviewed: RTorrentDailyLimits, observed: RTorrentDailyLimits, field: Unit) = true
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_SCHEDULE) { remote.actionEnvironment })

    suspend fun apply(reviewed: RTorrentDailyLimits, target: RTorrentDailyLimitsTarget): SettingEditOutcome<RTorrentDailyLimits> =
        edit.apply(reviewed, Unit, target)
}
