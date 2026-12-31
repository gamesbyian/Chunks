package io.github.gamesbyian.chunks.discovery

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.gamesbyian.chunks.AppNoticeChannel
import io.github.gamesbyian.chunks.MainActivity
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.l10n.tr

/** O027/O165: tells the person that a feed rule they asked about added something. Counts only, never names or sources. */
internal object FeedIntakeNotice {
    const val ID = 4132
    private const val ADDED = "chunks.added"
    private const val UNCONFIRMED = "chunks.unconfirmed"

    fun available(context: Context): Boolean = AppNoticeChannel.FEEDS.mayPost(context)

    fun clear(context: Context) {
        try { context.getSystemService(NotificationManager::class.java).cancel(ID) }
        catch (_: RuntimeException) { /* The records stay in Discover either way. */ }
    }

    /** Adds one result to the counts still unread in the shade, alerting once. */
    fun post(context: Context, confirmed: Boolean, local: Boolean) {
        if (!available(context)) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            AppNoticeChannel.FEEDS.register(manager)
            val unread = manager.activeNotifications.firstOrNull { it.id == ID }?.notification?.extras
            val added = (unread?.getInt(ADDED) ?: 0) + if (confirmed) 1 else 0
            val unconfirmed = (unread?.getInt(UNCONFIRMED) ?: 0) + if (confirmed) 0 else 1
            val (title, text) = words(added, unconfirmed)
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, AppNoticeChannel.FEEDS.id).setSmallIcon(android.R.drawable.stat_notify_more)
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
        fun transfers(count: Int) = if (count == 1) "1 transfer" else tr("common.transfers_2", "{count} transfers", count)
        val review = tr("discovery.feed_intake_notice.discover_lists_what_your_feed_rules_did", "Discover lists what your feed rules did.")
        return when {
            unconfirmed == 0 -> tr("discovery.feed_intake_notice.added_by_feed_rules", "{transfers} added by feed rules", transfers(added)) to review
            added == 0 -> tr("discovery.feed_intake_notice.from_feed_rules_not_confirmed",
                "{transfers} from feed rules not confirmed",
                transfers(unconfirmed)) to tr("discovery.feed_intake_notice.check_the_client_nothing_is_sent_again",
                "Check the client. Nothing is sent again. {review}",
                review)
            else -> tr("discovery.feed_intake_notice.added_by_feed_rules", "{transfers} added by feed rules", transfers(added)) to tr("discovery.feed_intake_notice.more_not_confirmed_check_the_client",
                "{unconfirmed} more not confirmed. Check the client. {review}",
                unconfirmed, review)
        }
    }
}
