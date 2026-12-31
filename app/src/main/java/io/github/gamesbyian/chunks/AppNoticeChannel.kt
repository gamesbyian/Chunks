package io.github.gamesbyian.chunks

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Android's stable channel IDs and descriptions, shared by notification producers and Settings. */
internal enum class AppNoticeChannel(
    val id: String, private val labelMessage: Message, private val optionsDescriptionMessage: Message?,
    private val descriptionMessage: Message? = null,
    private val defaultImportance: Int = NotificationManager.IMPORTANCE_DEFAULT
) {
    STATUS("local-engine", message("app_notice_channel.downloads_on_this_device", "Downloads on this device"), message("app_notice_channel.the_status_shown_while_chunks_downloads_or",
        "The status shown while Chunks downloads or shares."),
        message("app_notice_channel.shown_while_chunks_is_downloading_or_sharing",
            "Shown while Chunks is downloading or sharing on this device"), NotificationManager.IMPORTANCE_LOW),
    FINISHED("local-finished", message("app_notice_channel.finished_downloads", "Finished downloads"), message("app_notice_channel.downloads_you_chose_to_be_told_about",
        "Downloads you chose to be told about in Automation."),
        message("app_notice_channel.downloads_you_asked_chunks_to_announce_on", "Downloads you asked Chunks to announce on this device")),
    PROBLEMS("local-problems", message("app_notice_channel.download_problems", "Download problems"),
        message("app_notice_channel.errors_you_chose_to_be_told_about",
            "Errors you chose to be told about, and downloads paused for space, a data limit or Android's time limit."),
        message("app_notice_channel.errors_and_downloads_paused_for_space_a",
            "Errors, and downloads paused for space, a data limit or Android's time limit")),
    REMOTE("chunks_remote_monitor", message("app_notice_channel.remote_client_monitoring", "Remote client monitoring"), message("app_notice_channel.background_checks_you_turned_on_for_a",
        "Background checks you turned on for a saved client."),
        message("app_notice_channel.finished_transfers_errors_and_lost_connections_on",
            "Finished transfers, errors and lost connections on clients you chose to monitor")),
    WATCHED("watched_folder_arrivals", message("common.watched_folder", "Watched folder"), message("app_notice_channel.new_files_waiting_for_review",
        "New files waiting for review.")),
    FEEDS("feed_intake_adds", message("app_notice_channel.automatic_feed_adds", "Automatic feed adds"), message("app_notice_channel.transfers_a_feed_rule_added",
        "Transfers a feed rule added."), message("app_notice_channel.transfers_that_your_feed_rules_added",
        "Transfers that your feed rules added")),
    DISCOVERY("chunks_discovery", message("common.discovery", "Discovery"), null, message("app_notice_channel.new_items_in_sources_you_chose_to",
        "New items in sources you chose to check"));
    val label: String get() = labelMessage.text
    val optionsDescription: String? get() = optionsDescriptionMessage?.text
    private val description: String? get() = descriptionMessage?.text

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

        /** Gives the categories that Android already lists their names in the current language. Android keeps every other setting. */
        fun relabel(context: Context) {
            try {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                val known = manager.notificationChannels.associateBy { it.id }
                entries.forEach { channel -> known[channel.id]?.let { manager.createNotificationChannel(channel.androidChannel(it.importance)) } }
            } catch (_: RuntimeException) {}
        }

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
} catch (_: RuntimeException) { tr("app_notice_channel.android_notification_settings_could_not_be_opened",
    "Android notification settings could not be opened.") }
