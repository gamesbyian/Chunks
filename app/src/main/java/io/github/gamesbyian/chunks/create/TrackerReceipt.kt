package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import android.util.AtomicFile
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.activity.compose.LocalActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.privacy.*
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.storage.readBoundedRecord
import io.github.gamesbyian.chunks.storage.writeVerifiedRecord
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Last explicitly saved observation. Never an invitation, seed grant or recipient record. */
internal data class TrackerReceipt(val hash: String, val address: String, val port: Int, val observed: Instant,
                                   val once: Boolean, val sent: Boolean, val attempted: Boolean) {
    init {
        require(hash.matches(Regex("[0-9a-f]{40}")) && port in 1024..65535)
        val parts = address.split('.')
        require(parts.size == 4 && parts.all { it.matches(Regex("[0-9]{1,3}")) && it.toInt() <= 255 })
    }
    override fun toString() = "Private LAN tracker receipt"

    fun summary() = tr("create.tracker_receipt.local_tracker_one_reply_attempt_download_current",
        "Local tracker · {observed}\n{hash}\n{address}:{port} · {once, select, yes {one reply attempt} other {multiple replies " +
        "allowed}}\n{detail}. Download, current listener and seed status unknown.",
        observed, hash, address, port, once, (if (sent) tr("create.tracker_receipt.seed_reply_written", "Seed reply written") else if (attempted) tr("create.tracker_receipt.reply_attempted_delivery_uncertain",
            "Reply attempted, delivery uncertain") else tr("create.tracker_receipt.no_completed_seed_reply_observed",
            "No completed seed reply observed")))

    companion object {
        // The longest Instant is at most 40 bytes. The remaining fields are bounded ASCII.
        private const val MAX_RECORD_BYTES = 128
        private fun file(dir: File) = AtomicFile(File(dir, "lan-tracker-observation-v1"))

        @Synchronized fun read(dir: File): TrackerReceipt? = try {
            val values = file(dir).readBoundedRecord(MAX_RECORD_BYTES).decodeToString().split('\n')
            require(values.size == 7)
            TrackerReceipt(values[0], values[1], values[2].toInt(), Instant.parse(values[3]),
                values[4].toBooleanStrict(), values[5].toBooleanStrict(), values[6].toBooleanStrict())
        } catch (_: Exception) { null }

        @Synchronized fun replace(dir: File, expected: TrackerReceipt?, next: TrackerReceipt?): Boolean {
            if (read(dir) != expected) return false
            val target = file(dir)
            if (next == null) {
                target.delete()
                return !target.baseFile.exists() && read(dir) == null
            }
            return try {
                target.writeVerifiedRecord(with(next) {
                    listOf(hash, address, port, observed, once, sent, attempted).joinToString("\n").encodeToByteArray()
                })
                true
            } catch (_: Exception) { false }
        }
    }
}

private enum class ReceiptAction { SHOW, SAVE, DELETE, IDLE }

@Composable
internal fun TrackerHistory(sample: TrackerReceipt?, current: () -> Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = LocalActivity.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val policy = TransferPrivacyPolicyStore.revision
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val active by rememberUpdatedState(current)
    key(activity, lifecycle, policy, foreground, visibility, sample) {
        var saved by remember { mutableStateOf<TrackerReceipt?>(null) }
        var opened by remember { mutableStateOf(false) }
        var action by remember { mutableStateOf(ReceiptAction.IDLE) }
        var error by remember { mutableStateOf(false) }
        fun allowed() = activity != null && active() && lifecycle.currentState == Lifecycle.State.RESUMED &&
            policy == TransferPrivacyPolicyStore.revision && foreground == TransferPrivacyRuntime.lifecycleRevision &&
            visibility == TransferPrivacyRuntime.visibilityRevision &&
            TransferPrivacyVisibility.current(app, activity, TransferCollectionStore.LOCAL_ENGINE_SCOPE).mayShow
        if (!opened) {
            OutlinedButton({
                if (allowed()) { opened = true; action = ReceiptAction.SHOW } else error = true
            }) { Text(if (sample == null) tr("create.tracker_receipt.last_saved_lan_tracker_receipt", "Last saved LAN tracker receipt") else tr("create.tracker_receipt.review_lan_tracker_receipt",
                "Review LAN tracker receipt")) }
        } else {
            SecureWindowFlag.Protect(activity)
            LaunchedEffect(action) {
                val op = action
                if (op == ReceiptAction.IDLE) return@LaunchedEffect
                val previous = saved
                val result = withContext(Dispatchers.IO) {
                    val dir = app.noBackupFilesDir
                    if (!allowed()) return@withContext null
                    if (op == ReceiptAction.SHOW) return@withContext Result.success(TrackerReceipt.read(dir))
                    val replacement = if (op == ReceiptAction.SAVE) sample else null
                    if (TrackerReceipt.replace(dir, previous, replacement)) Result.success(replacement) else null
                }
                if (allowed()) {
                    saved = result?.getOrNull()
                    error = result == null
                } else opened = false
                action = ReceiptAction.IDLE
            }
            if (action == ReceiptAction.IDLE && allowed()) {
                val receipt = saved
                if (receipt != null) {
                    Text(tr("create.tracker_receipt.saved_on_this_device", "Saved on this device"))
                    Text(receipt.summary())
                    val clipboard = rememberInformationClipboard(receipt, sensitive = true) {
                        opened && saved == receipt && action == ReceiptAction.IDLE && allowed()
                    }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ clipboard.copy(receipt.summary()) }, modifier = place) { Text(tr("create.tracker_receipt.copy_tracker_receipt",
                            "Copy tracker receipt")) }
                        OutlinedButton({ action = ReceiptAction.DELETE }, modifier = place) { Text(tr("create.tracker_receipt.forget_tracker_receipt",
                            "Forget tracker receipt")) }
                    }
                } else if (!error) Text(tr("create.tracker_receipt.no_readable_saved_receipt", "No readable saved receipt."))
                if (sample != null && sample != receipt) {
                    Text(tr("create.tracker_receipt.latest_observation", "Latest observation"))
                    Text(sample.summary())
                    OutlinedButton({ action = ReceiptAction.SAVE }) {
                        Text(if (receipt == null) tr("create.tracker_receipt.save_observation_on_this_device",
                            "Save observation on this device") else tr("create.tracker_receipt.replace_saved_observation",
                            "Replace saved observation"))
                    }
                }
            }
            OutlinedButton({ opened = false; saved = null; error = false; action = ReceiptAction.IDLE }) { Text(tr("create.tracker_receipt.close_receipt",
                "Close receipt")) }
        }
        if (error) Text(tr("create.tracker_receipt.check_local_access_and_reopen_the_tracker",
            "Check Local access and reopen the tracker receipt."))
    }
}
