package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * O165: Android categories for this device's event notices, apart from the quiet status shown while Chunks downloads.
 * Each one can be given a sound, silenced or blocked in Android without touching the others.
 */
internal enum class LocalNoticeChannel(val id: String, val label: String, private val about: String) {
    FINISHED("local-finished", "Finished downloads", "Downloads you asked Chunks to announce on this device"),
    PROBLEMS("local-problems", "Download problems", "Errors, and downloads paused for space, a data limit or Android's time limit");

    companion object {
        /** The category of a notice about [error]. */
        fun of(error: Boolean) = if (error) PROBLEMS else FINISHED

        /**
         * Creates the missing categories. These notices once shared the status category, so a new one starts blocked if
         * the person had blocked that one. Android keeps every later choice.
         */
        fun ensure(manager: NotificationManager): Map<String, Int> {
            val current = manager.notificationChannels.associate { it.id to it.importance }
            val before = current[LocalEngineService.CHANNEL_ID]
            val missing = entries.filter { it.id !in current }.map { channel ->
                NotificationChannel(channel.id, channel.label,
                    if (before == NotificationManager.IMPORTANCE_NONE) before
                    else maxOf(before ?: 0, NotificationManager.IMPORTANCE_DEFAULT)).apply { description = channel.about }
            }
            if (missing.isEmpty()) return current
            manager.createNotificationChannels(missing)
            return manager.notificationChannels.associate { it.id to it.importance }
        }

        /** Read one existing event channel directly. Only a missing channel needs legacy migration. */
        fun canPost(manager: NotificationManager, channel: LocalNoticeChannel?): Boolean {
            if (channel != null) {
                manager.getNotificationChannel(channel.id)?.let {
                    return it.importance != NotificationManager.IMPORTANCE_NONE
                }
            }
            val current = ensure(manager)
            return if (channel != null) current[channel.id] != NotificationManager.IMPORTANCE_NONE
            else entries.any { current[it.id] != NotificationManager.IMPORTANCE_NONE }
        }
    }
}

/** An uncreated category can still post its first notice. A blocked one cannot. */
internal fun Context.canPostNotice(channel: String): Boolean = try {
    val manager = getSystemService(NotificationManager::class.java)
    manager.areNotificationsEnabled() && manager.getNotificationChannel(channel)?.importance != NotificationManager.IMPORTANCE_NONE
} catch (_: RuntimeException) { false }
