package io.github.gamesbyian.chunks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.os.UserHandle
import io.github.gamesbyian.chunks.LocalCompletionHistoryStore.Receipt
import io.github.gamesbyian.chunks.LocalCompletionWatches.Outcome
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

internal data class CompletionRecipient(
    val component: ComponentName, val uid: Int, val updated: Long, val version: Long, val signers: Set<String>
)

internal fun completionSummary(receipt: Receipt) =
    tr("local_completion_handoff.selected_files_verified_complete_on_this_device",
        "Selected files verified complete on this device. Notice time: {recordedAt}",
        Instant.ofEpochMilli(receipt.recordedAt))

private fun textIntent() = Intent(Intent.ACTION_SEND).setType("text/plain")

private data class RecipientPackage(val uid: Int, val updated: Long, val version: Long, val signers: Set<String>)

@Suppress("DEPRECATION")
private fun PackageManager.completionPackage(name: String): RecipientPackage? = try {
    val pkg = getPackageInfo(name, PackageManager.GET_SIGNING_CERTIFICATES)
    val app = pkg.applicationInfo
    val signatures = pkg.signingInfo?.apkContentsSigners
    if (app == null || signatures.isNullOrEmpty()) null
    else {
        val digest = MessageDigest.getInstance("SHA-256")
        RecipientPackage(app.uid, pkg.lastUpdateTime, pkg.longVersionCode,
            signatures.mapTo(mutableSetOf()) { digest.digest(it.toByteArray()).toHexString() })
    }
} catch (_: PackageManager.NameNotFoundException) {
    null
} catch (_: RuntimeException) {
    null
}

internal fun completionRecipients(context: Context, only: ComponentName? = null): List<CompletionRecipient> {
    val manager = context.packageManager
    val matches = try {
        manager.queryIntentActivities(textIntent().setPackage(only?.packageName), PackageManager.MATCH_DEFAULT_ONLY)
    } catch (_: RuntimeException) {
        return emptyList()
    }
    val packages = mutableMapOf<String, RecipientPackage?>()
    val user = Process.myUserHandle()
    return matches.asSequence().mapNotNull { match ->
        val info = match.activityInfo ?: return@mapNotNull null
        val app = info.applicationInfo ?: return@mapNotNull null
        if (!info.exported || !info.enabled || !app.enabled || info.permission != null ||
            info.packageName == context.packageName || info.packageName == "android" ||
            app.packageName != info.packageName || UserHandle.getUserHandleForUid(app.uid) != user)
            return@mapNotNull null
        val component = ComponentName(info.packageName, info.name)
        if (only != null && component != only) return@mapNotNull null
        val signed = if (info.packageName in packages) packages[info.packageName]
            else manager.completionPackage(info.packageName).also { packages[info.packageName] = it }
        if (signed == null || signed.uid != app.uid) return@mapNotNull null
        CompletionRecipient(component, app.uid, signed.updated, signed.version, signed.signers)
    }.distinctBy { it.component }.take(if (only == null) 32 else 1).toList()
}

/** Call from the foreground UI. Reserve before crossing the Android boundary, never replay. */
internal suspend fun submitCompletionHandoff(
    context: Context, receipt: Receipt, target: CompletionRecipient, current: () -> Boolean,
    resolve: () -> List<CompletionRecipient> = { completionRecipients(context, target.component) },
    now: () -> Long = System::currentTimeMillis,
    launch: (Intent) -> Unit = { context.startActivity(it) }
): String = settleCompletionDelivery(context, receipt, CompletionDelivery.APP, current) { reservation, settle ->
    val available = withContext(Dispatchers.IO) {
        target in resolve() && LocalCompletionNotices.readHistory(context)?.contains(reservation) == true
    }
    currentCoroutineContext().ensureActive()
    if (available && current() && LocalCompletionNotices.activityVisible(context) &&
        LocalCompletionNotices.reservedHandoff(receipt) && reservation.currentAt(now())) {
        val intent = textIntent().setComponent(target.component)
            .putExtra(Intent.EXTRA_TEXT, completionSummary(receipt))
        settle(Outcome.HANDOFF_UNCERTAIN)
        try {
            launch(intent)
            settle(Outcome.HANDOFF_SUBMITTED)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: RuntimeException) {
            // Entering Android makes delivery uncertain until it returns.
        }
    }
}
