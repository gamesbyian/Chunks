package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The client's alternative-speed schedule: while [enabled], the client switches between its normal
 * and alternative limits by clock. The window ([fromMinute], [toMinute], minutes after midnight in
 * the client's own time zone) and [days] are read back from the client.
 */
internal data class NativeSchedule(val enabled: Boolean, val fromMinute: Int, val toMinute: Int, val days: Days) {
    sealed interface Days {
        data object EveryDay : Days
        data object Weekdays : Days
        data object Weekends : Days
        /** ISO day numbers, Monday = 1 … Sunday = 7, in order. */
        data class Specific(val isoDays: List<Int>) : Days
    }

    companion object {
        /** Transmission's `alt-speed-time-day` bitmask: Sunday = 1 … Saturday = 64. */
        fun transmissionDays(mask: Long): Days? {
            if (mask !in 1..127) return null
            val iso = (1..7).filter { iso -> mask and (1L shl (iso % 7)) != 0L }
            return when (iso) {
                (1..7).toList() -> Days.EveryDay
                (1..5).toList() -> Days.Weekdays
                listOf(6, 7) -> Days.Weekends
                else -> Days.Specific(iso)
            }
        }

        /** qBittorrent's `scheduler_days`: 0 every day, 1 weekdays, 2 weekends, 3 Monday … 9 Sunday. */
        fun qbittorrentDays(value: Long): Days? = when (value) {
            0L -> Days.EveryDay
            1L -> Days.Weekdays
            2L -> Days.Weekends
            in 3..9 -> Days.Specific(listOf((value - 2).toInt()))
            else -> null
        }
    }
}

internal enum class ScheduleField { ENABLED, START, END, DAYS }

internal sealed interface ScheduleTarget {
    data class Switch(val on: Boolean) : ScheduleTarget
    /** Minutes after midnight, in the client's own time zone. */
    data class Minute(val minute: Int) : ScheduleTarget
    data class Days(val days: NativeSchedule.Days) : ScheduleTarget
}

/** The schedule switch, window and days through the shared [ClientSettingEdit] workflow. */
internal class ClientScheduleEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    val supportsCustomDaySets: Boolean get() = client.kind == TorrentClientKind.TRANSMISSION

    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeSchedule, ScheduleField, ScheduleTarget> {
        override suspend fun read() = client.nativeSchedule()
        override suspend fun write(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) =
            client.setNativeSchedule(reviewed, field, target)
        override fun representable(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) =
            Companion.representable(client.kind, field, target)
        override fun satisfies(observed: NativeSchedule, field: ScheduleField, target: ScheduleTarget) =
            Companion.satisfies(observed, field, target)
        override fun unchangedExcept(reviewed: NativeSchedule, observed: NativeSchedule, field: ScheduleField) =
            when (field) {
                ScheduleField.ENABLED -> observed.copy(enabled = reviewed.enabled)
                ScheduleField.START -> observed.copy(fromMinute = reviewed.fromMinute)
                ScheduleField.END -> observed.copy(toMinute = reviewed.toMinute)
                ScheduleField.DAYS -> observed.copy(days = reviewed.days)
            } == reviewed
    }, readbackAttempts, readbackDelayMillis, ClientSettingRecord(TransferActionKind.CLIENT_SCHEDULE) { client.actionEnvironment })

    suspend fun apply(reviewed: NativeSchedule, on: Boolean): SettingEditOutcome<NativeSchedule> =
        edit.apply(reviewed, ScheduleField.ENABLED, ScheduleTarget.Switch(on))

    suspend fun apply(reviewed: NativeSchedule, field: ScheduleField, target: ScheduleTarget): SettingEditOutcome<NativeSchedule> =
        edit.apply(reviewed, field, target)

    companion object {
        fun representable(kind: TorrentClientKind, field: ScheduleField, target: ScheduleTarget): String? = when (field) {
            ScheduleField.ENABLED -> if (target is ScheduleTarget.Switch) null else tr("common.choose_on_or_off", "Choose on or off")
            ScheduleField.START, ScheduleField.END ->
                if ((target as? ScheduleTarget.Minute)?.minute in 0..1439) null else tr("rpc.client_schedule_edit.choose_a_time_between_00_00_and",
                    "Choose a time between 00:00 and 23:59")
            ScheduleField.DAYS -> when (val days = (target as? ScheduleTarget.Days)?.days) {
                null -> tr("common.choose_days", "Choose days")
                is NativeSchedule.Days.Specific -> when {
                    days.isoDays.isEmpty() || days.isoDays.any { it !in 1..7 } || days.isoDays != days.isoDays.distinct().sorted() ->
                        tr("rpc.client_schedule_edit.choose_at_least_one_day", "Choose at least one day")
                    kind == TorrentClientKind.QBITTORRENT && days.isoDays.size != 1 ->
                        tr("common.qbittorrent_schedules_every_day_weekdays_weekends_or",
                            "qBittorrent schedules every day, weekdays, weekends or one day")
                    else -> null
                }
                else -> null
            }
        }

        fun satisfies(observed: NativeSchedule, field: ScheduleField, target: ScheduleTarget): Boolean = when (field) {
            ScheduleField.ENABLED -> (target as? ScheduleTarget.Switch)?.on == observed.enabled
            ScheduleField.START -> (target as? ScheduleTarget.Minute)?.minute == observed.fromMinute
            ScheduleField.END -> (target as? ScheduleTarget.Minute)?.minute == observed.toMinute
            ScheduleField.DAYS -> (target as? ScheduleTarget.Days)?.days?.let { normalized(it) == normalized(observed.days) } == true
        }

        /** Specific day sets that spell a named group compare equal to it. */
        fun normalized(days: NativeSchedule.Days): NativeSchedule.Days = when (days) {
            is NativeSchedule.Days.Specific -> when (days.isoDays) {
                (1..7).toList() -> NativeSchedule.Days.EveryDay
                (1..5).toList() -> NativeSchedule.Days.Weekdays
                listOf(6, 7) -> NativeSchedule.Days.Weekends
                else -> days
            }
            else -> days
        }

        fun transmissionMask(days: NativeSchedule.Days): Long = when (val d = normalized(days)) {
            NativeSchedule.Days.EveryDay -> 127
            NativeSchedule.Days.Weekdays -> 62
            NativeSchedule.Days.Weekends -> 65
            is NativeSchedule.Days.Specific -> d.isoDays.fold(0L) { mask, iso -> mask or (1L shl (iso % 7)) }
        }

        fun qbittorrentDays(days: NativeSchedule.Days): Long? = when (val d = normalized(days)) {
            NativeSchedule.Days.EveryDay -> 0
            NativeSchedule.Days.Weekdays -> 1
            NativeSchedule.Days.Weekends -> 2
            is NativeSchedule.Days.Specific -> d.isoDays.singleOrNull()?.let { it + 2L }
        }
    }
}
