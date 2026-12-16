package io.github.gamesbyian.chunks

import android.app.Notification
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal object WatchedFolderNotice {
    private const val CHANNEL = "watched_folder_arrivals"
    const val ID = 4112

    fun available(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    } catch (_: RuntimeException) { false }

    fun clear(context: Context) {
        try { context.getSystemService(NotificationManager::class.java).cancel(ID) }
        catch (_: RuntimeException) { /* Revocation still prevents future notices. */ }
    }

    fun post(context: Context, count: Int, current: () -> Boolean) {
        if (count !in 1..LocalWatchedFolder.MAX_MATCHES || !current() || !available(context)) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Watched folder", NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(if (count == 1) "1 new file to review" else "$count new files to review")
                .setContentText("Open Watched folder in Options. Nothing was added.")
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
