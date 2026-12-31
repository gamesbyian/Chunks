package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.l10n.tr

/** O113: what an automatic rule does on this device instead of sending something. Nothing here changes a transfer. */
internal object CompletionRuleHere {
    private const val ID = 4133
    private const val COUNT = "chunks.count"

    fun available(context: Context, error: Boolean): Boolean = try {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.areNotificationsEnabled() && AppNoticeChannel.canPostLocalEvent(manager, AppNoticeChannel.localEvent(error))
    } catch (_: RuntimeException) { false }

    /** One notification per rule, with the rule's own name and a count. It never names a transfer or a client. */
    fun notify(context: Context, rule: CompletionHandoff.Rule): Boolean {
        if (!available(context, rule.onError)) return false
        return try {
            val manager = context.getSystemService(NotificationManager::class.java)
            val count = 1 + (manager.activeNotifications.firstOrNull { it.tag == rule.id && it.id == ID }?.notification?.extras?.getInt(COUNT) ?: 0)
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            val notice = Notification.Builder(context, AppNoticeChannel.localEvent(rule.onError).id)
                .setSmallIcon(if (rule.onError) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
                .setContentTitle(rule.label).setContentText(words(rule, count)).setVisibility(Notification.VISIBILITY_PRIVATE)
                .addExtras(android.os.Bundle().apply { putInt(COUNT, count) })
                .setContentIntent(open).setAutoCancel(true).build()
            if (rule.device) TransferPrivacyPolicyStore(context).postIfLocalVisible { manager.notify(rule.id, ID, notice) }
            else { manager.notify(rule.id, ID, notice); true }
        } catch (_: RuntimeException) { false }
    }

    fun words(rule: CompletionHandoff.Rule, count: Int) = (if (count == 1) "1 transfer" else tr("common.transfers_2",
        "{count} transfers",
        count)) +
        (if (rule.onError) tr("completion_rule_here.stopped_with_an_error", " stopped with an error") else tr("completion_rule_here.finished", " finished")) + if (rule.device) tr("completion_rule_here.on_this_device",
            " on this device") else tr("completion_rule_here.on_a_remote_client",
            " on a remote client")

    fun collect(context: Context, rule: CompletionHandoff.Rule, identity: String, current: () -> Boolean): Boolean {
        val collections = TransferCollectionStore(context)
        if (!rule.device) {
            val scope = scope(RemoteBackgroundMonitor.savedClients(context), rule) ?: return false
            return collections.add(scope, identity, rule.label, current)
        }
        var added = false
        TransferPrivacyPolicyStore(context).postIfLocalVisible {
            added = collections.placeAfterCompletion(identity, rule.label, current)
        }
        return added
    }

    /** Where Transfers keeps the Collections of the rule's exact client and account. */
    fun scope(clients: List<RememberedRemoteProtocolProfiles.Profile>, rule: CompletionHandoff.Rule): String? {
        val saved = clients.singleOrNull { it.id == rule.profileId }
            ?.takeIf { CompletionHandoff.clientBinding(it) == rule.clientBinding } ?: return null
        return if (saved.backend == RemoteBackendKind.RTORRENT) RemoteVerifiedUiIdentity.aliasScopeOf(saved.credentials)
            else ProtocolAliasScope.of(saved.id)
    }
}
