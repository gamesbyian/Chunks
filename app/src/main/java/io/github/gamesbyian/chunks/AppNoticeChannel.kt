package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Android's stable channel IDs and descriptions, shared by notification producers and Settings. */
internal enum class AppNoticeChannel(
    val id: String, val label: String, val optionsDescription: String?,
    private val description: String? = null,
    private val defaultImportance: Int = NotificationManager.IMPORTANCE_DEFAULT
) {
    STATUS("local-engine", "Downloads on this device", "The status shown while Chunks downloads or shares.",
        "Shown while Chunks is downloading or sharing on this device", NotificationManager.IMPORTANCE_LOW),
    FINISHED("local-finished", "Finished downloads", "Downloads you chose to be told about in Automation.",
        "Downloads you asked Chunks to announce on this device"),
    PROBLEMS("local-problems", "Download problems",
        "Errors you chose to be told about, and downloads paused for space, a data limit or Android's time limit.",
        "Errors, and downloads paused for space, a data limit or Android's time limit"),
    REMOTE("chunks_remote_monitor", "Remote client monitoring", "Background checks you turned on for a saved client.",
        "Finished transfers, errors and lost connections on clients you chose to monitor"),
    WATCHED("watched_folder_arrivals", "Watched folder", "New files waiting for review."),
    FEEDS("feed_intake_adds", "Automatic feed adds", "Transfers a feed rule added.", "Transfers that your feed rules added"),
    DISCOVERY("chunks_discovery", "Discovery", null, "New items in sources you chose to check");

    fun register(manager: NotificationManager) = manager.createNotificationChannel(androidChannel(defaultImportance))

    enum class Access { AVAILABLE, APP_BLOCKED, CHANNEL_BLOCKED, UNAVAILABLE }

    /** Android creates a missing channel when this feature first posts. */
    fun mayPost(context: Context): Boolean = access(context) == Access.AVAILABLE

    fun access(context: Context): Access = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        when {
            manager == null -> Access.UNAVAILABLE
            !manager.areNotificationsEnabled() -> Access.APP_BLOCKED
            manager.getNotificationChannel(id)?.importance == NotificationManager.IMPORTANCE_NONE -> Access.CHANNEL_BLOCKED
            else -> Access.AVAILABLE
        }
    } catch (_: RuntimeException) { Access.UNAVAILABLE }

    private fun androidChannel(importance: Int) =
        NotificationChannel(id, label, importance).apply { description = this@AppNoticeChannel.description }

    companion object {
        private val localEvents = listOf(FINISHED, PROBLEMS)

        /** The category of a notice about [error]. */
        fun localEvent(error: Boolean) = if (error) PROBLEMS else FINISHED

        /**
         * Creates the missing categories. These notices once shared the status category, so a new one starts blocked if
         * the person had blocked that one. Android keeps every later choice.
         */
        fun ensureLocalEvents(manager: NotificationManager): Map<String, Int> {
            val current = manager.notificationChannels.associate { it.id to it.importance }
            val before = current[STATUS.id]
            val missing = localEvents.filter { it.id !in current }.map { channel ->
                channel.androidChannel(
                    if (before == NotificationManager.IMPORTANCE_NONE) before
                    else maxOf(before ?: 0, channel.defaultImportance))
            }
            if (missing.isEmpty()) return current
            manager.createNotificationChannels(missing)
            return manager.notificationChannels.associate { it.id to it.importance }
        }

        /** Read one existing event channel directly. Only a missing channel needs legacy migration. */
        fun canPostLocalEvent(manager: NotificationManager, channel: AppNoticeChannel?): Boolean {
            if (channel != null) {
                manager.getNotificationChannel(channel.id)?.let {
                    return it.importance != NotificationManager.IMPORTANCE_NONE
                }
            }
            val current = ensureLocalEvents(manager)
            return if (channel != null) current[channel.id] != NotificationManager.IMPORTANCE_NONE
            else localEvents.any { current[it.id] != NotificationManager.IMPORTANCE_NONE }
        }
    }
}



internal fun openNotificationSettings(context: Context, channel: String?): String? = try {
    val intent = if (channel == null) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        else Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, channel)
    context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
    null
} catch (_: RuntimeException) { "Android notification settings could not be opened." }
