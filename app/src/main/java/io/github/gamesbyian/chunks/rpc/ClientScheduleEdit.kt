package io.github.gamesbyian.chunks.rpc

/**
 * The client's alternative-speed schedule: while [enabled], the client switches between its normal
 * and alternative limits by clock. The window ([fromMinute], [toMinute], minutes after midnight in
 * the client's own time zone) and [days] are shown only; only the switch is edited here.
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

/** The schedule switch through the shared [ClientSettingEdit] workflow. */
internal class ClientScheduleEditor(
    private val client: TorrentClient,
    readbackAttempts: Int = 6,
    readbackDelayMillis: Long = 500
) {
    private val edit = ClientSettingEdit(object : ClientSettingFamily<NativeSchedule, Unit, Boolean> {
        override suspend fun read() = client.nativeSchedule()
        override suspend fun write(reviewed: NativeSchedule, field: Unit, target: Boolean) =
            client.setNativeScheduleEnabled(reviewed, target)
        override fun representable(reviewed: NativeSchedule, field: Unit, target: Boolean): String? = null
        override fun satisfies(observed: NativeSchedule, field: Unit, target: Boolean) = observed.enabled == target
        override fun unchangedExcept(reviewed: NativeSchedule, observed: NativeSchedule, field: Unit) =
            observed.copy(enabled = reviewed.enabled) == reviewed
    }, readbackAttempts, readbackDelayMillis)

    suspend fun apply(reviewed: NativeSchedule, on: Boolean): SettingEditOutcome<NativeSchedule> = edit.apply(reviewed, Unit, on)
}
