package io.github.gamesbyian.chunks

import android.app.Notification
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.gamesbyian.chunks.l10n.tr

internal object WatchedFolderNotice {
    const val ID = 4112

    fun available(context: Context): Boolean = AppNoticeChannel.WATCHED.mayPost(context)

    fun clear(context: Context) {
        try { context.getSystemService(NotificationManager::class.java).cancel(ID) }
        catch (_: RuntimeException) { /* Revocation still prevents future notices. */ }
    }

    fun post(context: Context, count: Int, current: () -> Boolean) {
        if (count !in 1..LocalWatchedFolder.MAX_MATCHES || !current() || !available(context)) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            AppNoticeChannel.WATCHED.register(manager)
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, AppNoticeChannel.WATCHED.id)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(if (count == 1) tr("watched_folder_notice.1_new_file_to_review", "1 new file to review") else tr("watched_folder_notice.new_files_to_review",
                    "{count} new files to review",
                    count))
                .setContentText(tr("watched_folder_notice.open_watched_folder_in_options_nothing_was",
                    "Open Watched folder in Options. Nothing was added."))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setContentIntent(open).setAutoCancel(true).build()
            if (current()) TransferPrivacyPolicyStore(context).postIfLocalVisible {
                manager.notify(ID, notice)
            }
        } catch (_: RuntimeException) {
            // The baseline has already committed. Keep pending matches without replaying a notice.
        }
    }
}
