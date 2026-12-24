package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager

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
        fun ensure(manager: NotificationManager) {
            val before = manager.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.importance
            entries.filter { manager.getNotificationChannel(it.id) == null }.forEach { channel ->
                manager.createNotificationChannel(NotificationChannel(channel.id, channel.label,
                    if (before == NotificationManager.IMPORTANCE_NONE) before
                    else maxOf(before ?: 0, NotificationManager.IMPORTANCE_DEFAULT)).apply { description = channel.about })
            }
        }

        fun open(manager: NotificationManager, channel: LocalNoticeChannel): Boolean {
            ensure(manager)
            return manager.getNotificationChannel(channel.id)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}
