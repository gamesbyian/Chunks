package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.rpc.ClientScheduleEditor
import io.github.gamesbyian.chunks.rpc.NativeSchedule
import io.github.gamesbyian.chunks.rpc.ScheduleField
import io.github.gamesbyian.chunks.rpc.ScheduleTarget

/** Minutes in the destination client's time zone. The day code belongs to the named client family. */
internal object PortableScheduleSettings {
    fun client(kind: String) = when (kind) {
        "Transmission" -> Client.TRANSMISSION_SCHEDULE
        "qBittorrent" -> Client.QBITTORRENT_SCHEDULE
        else -> null
    }

    fun days(client: Client, value: Long) = when (client) {
        Client.TRANSMISSION_SCHEDULE -> NativeSchedule.transmissionDays(value)
        Client.QBITTORRENT_SCHEDULE -> NativeSchedule.qbittorrentDays(value)
        else -> null
    }

    fun capture(client: Client, schedule: NativeSchedule): Map<String, Long> = buildMap {
        val code = when (client) {
            Client.TRANSMISSION_SCHEDULE -> ClientScheduleEditor.transmissionMask(schedule.days)
            Client.QBITTORRENT_SCHEDULE -> ClientScheduleEditor.qbittorrentDays(schedule.days)
            else -> return@buildMap
        }
        put("enabled", if (schedule.enabled) 1L else 0L)
        put("start", schedule.fromMinute.toLong())
        put("end", schedule.toMinute.toLong())
        if (code != null) put("days", code)
    }

    fun review(client: Client, schedule: NativeSchedule, key: String, value: Long): Pair<ScheduleField, ScheduleTarget>? {
        val current = capture(client, schedule)[key] ?: return null
        if (current == value) return null
        return when (key) {
            "enabled" -> if (value in 0L..1L) ScheduleField.ENABLED to ScheduleTarget.Switch(value == 1L) else null
            "start", "end" -> if (value in 0L..1439L)
                (if (key == "start") ScheduleField.START else ScheduleField.END) to ScheduleTarget.Minute(value.toInt()) else null
            "days" -> days(client, value)?.let { ScheduleField.DAYS to ScheduleTarget.Days(it) }
            else -> null
        }
    }
}
