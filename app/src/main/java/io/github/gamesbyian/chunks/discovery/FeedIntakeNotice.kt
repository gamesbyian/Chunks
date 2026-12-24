package io.github.gamesbyian.chunks.discovery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore

/** O027/O165: tells the person that a feed rule they asked about added something. Counts only, never names or sources. */
internal object FeedIntakeNotice {
    private const val CHANNEL = "feed_intake_adds"
    const val ID = 4132
    private const val ADDED = "chunks.added"
    private const val UNCONFIRMED = "chunks.unconfirmed"

    fun available(context: Context): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    } catch (_: RuntimeException) { false }

    fun clear(context: Context) {
        try { context.getSystemService(NotificationManager::class.java).cancel(ID) }
        catch (_: RuntimeException) { /* The records stay in Discover either way. */ }
    }

    /** Adds one result to the counts still unread in the shade, alerting once. */
    fun post(context: Context, confirmed: Boolean, local: Boolean) {
        if (!available(context)) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Automatic feed adds", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Transfers that your feed rules added" })
            val unread = manager.activeNotifications.firstOrNull { it.id == ID }?.notification?.extras
            val added = (unread?.getInt(ADDED) ?: 0) + if (confirmed) 1 else 0
            val unconfirmed = (unread?.getInt(UNCONFIRMED) ?: 0) + if (confirmed) 0 else 1
            val (title, text) = words(added, unconfirmed)
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title).setContentText(text).setVisibility(Notification.VISIBILITY_SECRET)
                .addExtras(android.os.Bundle().apply { putInt(ADDED, added); putInt(UNCONFIRMED, unconfirmed) })
                .setOnlyAlertOnce(true).setContentIntent(open).setAutoCancel(true).build()
            if (local) TransferPrivacyPolicyStore(context).postIfLocalVisible { manager.notify(ID, notice) }
            else manager.notify(ID, notice)
        } catch (_: RuntimeException) {
            // The saved records in Discover still show what happened.
        }
    }

    fun words(added: Int, unconfirmed: Int): Pair<String, String> {
        fun transfers(count: Int) = if (count == 1) "1 transfer" else "$count transfers"
        val review = "Discover lists what your feed rules did."
        return when {
            unconfirmed == 0 -> "${transfers(added)} added by feed rules" to review
            added == 0 -> "${transfers(unconfirmed)} from feed rules not confirmed" to "Check the client. Nothing is sent again. $review"
            else -> "${transfers(added)} added by feed rules" to "$unconfirmed more not confirmed. Check the client. $review"
        }
    }
}
