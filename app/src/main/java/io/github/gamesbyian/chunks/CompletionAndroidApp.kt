package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import java.security.MessageDigest
import java.util.Locale

internal object CompletionAndroidApp {
    data class Recipient(
        val component: ComponentName,
        val label: String,
        val version: Long,
        val updatedAt: Long,
        val signerDigests: List<String>
    )

    private fun textRequest() = Intent(Intent.ACTION_SEND).setType("text/plain")

    @Suppress("DEPRECATION")
    fun recipients(context: Context): List<Recipient> {
        val packages = context.packageManager
        return packages.queryIntentActivities(textRequest(), PackageManager.MATCH_DEFAULT_ONLY)
            .mapNotNull { recipient(context, it) }.distinctBy { it.component }
            .sortedWith(compareBy({ it.label.lowercase(Locale.ROOT) }, { it.component.flattenToString() }))
    }

    @Suppress("DEPRECATION")
    fun stillInstalled(context: Context, reviewed: Recipient): Boolean = context.packageManager.queryIntentActivities(
        textRequest().setPackage(reviewed.component.packageName), PackageManager.MATCH_DEFAULT_ONLY
    ).any { info -> info.activityInfo?.name == reviewed.component.className && recipient(context, info) == reviewed }

    @Suppress("DEPRECATION")
    private fun recipient(context: Context, match: ResolveInfo): Recipient? {
        val app = match.activityInfo ?: return null
        val permission = app.permission
        if (app.packageName == context.packageName || !app.exported || !app.enabled || !app.applicationInfo.enabled ||
            (permission != null && context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)) return null
        val packages = context.packageManager
        val identity = try { packages.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES) }
            catch (_: PackageManager.NameNotFoundException) { return null }
        val signers = identity.signingInfo?.apkContentsSigners?.takeIf { it.size in 1..8 } ?: return null
        val hashes = signers.map { signer ->
            MessageDigest.getInstance("SHA-256").digest(signer.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }.sorted()
        val label = match.loadLabel(packages).toString().take(120)
            .filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim()
        return Recipient(ComponentName(app.packageName, app.name), label.ifEmpty { app.packageName },
            identity.longVersionCode, identity.lastUpdateTime, hashes)
    }

    internal fun reviewedIntent(offer: CompletionHandoffOffer, recipient: Recipient): Intent? {
        if (offer.kind != CompletionHandoffKind.ANDROID_APP) return null
        val text = offer.payload()
        // Supply a text-only clip so Android need not migrate ACTION_SEND extras into a grant-bearing clip.
        return textRequest().setComponent(recipient.component).putExtra(Intent.EXTRA_TEXT, text).apply {
            clipData = ClipData.newPlainText(null, text)
        }
    }

    /** The caller has durably consumed the offer and just rechecked the reviewed recipient. */
    fun submit(context: Context, offer: CompletionHandoffOffer, recipient: Recipient, stillAllowed: () -> Boolean):
        LocalCompletionWatches.Outcome {
        val intent = reviewedIntent(offer, recipient)
        if (intent == null || !stillAllowed()) return LocalCompletionWatches.Outcome.ANDROID_APP_NOT_STARTED
        return try {
            context.startActivity(intent)
            LocalCompletionWatches.Outcome.ANDROID_APP_SUBMITTED
        } catch (_: ActivityNotFoundException) {
            LocalCompletionWatches.Outcome.ANDROID_APP_NOT_STARTED
        } catch (_: SecurityException) {
            LocalCompletionWatches.Outcome.ANDROID_APP_NOT_STARTED
        } catch (_: RuntimeException) {
            LocalCompletionWatches.Outcome.ANDROID_APP_SUBMISSION_UNVERIFIED
        }
    }
}
