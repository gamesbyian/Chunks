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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class CompletionRecipient(
    val component: ComponentName, val uid: Int, val updated: Long, val version: Long, val signers: Set<String>
)

internal fun completionSummary(receipt: Receipt) =
    "Selected files verified complete on this device. Notice time: ${Instant.ofEpochMilli(receipt.recordedAt)}"

private fun textIntent() = Intent(Intent.ACTION_SEND).setType("text/plain")

@Suppress("DEPRECATION")
internal fun completionRecipients(context: Context): List<CompletionRecipient> {
    val manager = context.packageManager
    val matches = try {
        manager.queryIntentActivities(textIntent(), PackageManager.MATCH_DEFAULT_ONLY)
    } catch (_: RuntimeException) {
        return emptyList()
    }
    return matches.asSequence().mapNotNull { match ->
        val info = match.activityInfo ?: return@mapNotNull null
        val app = info.applicationInfo ?: return@mapNotNull null
        if (!info.exported || !info.enabled || !app.enabled || info.permission != null ||
            info.packageName == context.packageName || info.packageName == "android" ||
            app.packageName != info.packageName || UserHandle.getUserHandleForUid(app.uid) != Process.myUserHandle())
            return@mapNotNull null
        try {
            val pkg = manager.getPackageInfo(info.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            if (pkg.applicationInfo?.uid != app.uid) return@mapNotNull null
            val signatures = pkg.signingInfo?.apkContentsSigners ?: return@mapNotNull null
            if (signatures.isEmpty()) return@mapNotNull null
            CompletionRecipient(ComponentName(info.packageName, info.name), app.uid, pkg.lastUpdateTime,
                pkg.longVersionCode, signatures.map {
                    MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).contentToString()
                }.toSet())
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }.distinctBy { it.component }.take(32).toList()
}

/** Call from the foreground UI. Reserve before crossing the Android boundary, never replay. */
internal suspend fun submitCompletionHandoff(
    context: Context, receipt: Receipt, target: CompletionRecipient, current: () -> Boolean,
    resolve: () -> List<CompletionRecipient> = { completionRecipients(context) },
    now: () -> Long = System::currentTimeMillis,
    launch: (Intent) -> Unit = { context.startActivity(it) }
): String {
    if (!current()) return "Review expired. Nothing sent."
    val reserved = withContext(Dispatchers.IO) {
        LocalCompletionNotices.transitionHandoff(context, receipt, Outcome.HANDOFF_UNCERTAIN)
    }
    if (!reserved) return "Could not reserve this handoff. Nothing sent."
    val reservation = receipt.copy(outcome = Outcome.HANDOFF_UNCERTAIN)
    var result = Outcome.HANDOFF_BLOCKED
    val confirmed: Boolean
    try {
        val available = withContext(Dispatchers.IO) {
            target in resolve() && LocalCompletionNotices.readHistory(context)?.contains(reservation) == true
        }
        currentCoroutineContext().ensureActive()
        if (available && current() && LocalCompletionNotices.activityVisible(context) &&
            LocalCompletionNotices.reservedHandoff(receipt) && reservation.currentAt(now())) {
            val intent = textIntent().setComponent(target.component)
                .putExtra(Intent.EXTRA_TEXT, completionSummary(receipt))
            result = Outcome.HANDOFF_UNCERTAIN
            try {
                launch(intent)
                result = Outcome.HANDOFF_SUBMITTED
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: RuntimeException) {
                // Never infer non-delivery after entering Android.
            }
        }
    } finally {
        confirmed = result == Outcome.HANDOFF_UNCERTAIN || withContext(NonCancellable + Dispatchers.IO) {
            LocalCompletionNotices.transitionHandoff(context, reservation, result)
        }
    }
    return if (confirmed) result.description else "Handoff result could not be saved. Do not resend."
}
