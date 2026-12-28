package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import android.app.Activity
import android.content.ContextWrapper
import android.util.AtomicFile
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.privacy.*
import io.github.gamesbyian.chunks.rememberInformationClipboard
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Last explicitly saved observation. Never an invitation, seed grant or recipient record. */
internal data class TrackerReceipt(val hash: String, val address: String, val port: Int, val observed: Instant,
                                   val once: Boolean, val sent: Boolean, val attempted: Boolean) {
    init {
        require(hash.matches(Regex("[0-9a-f]{40}")) && port in 1024..65535)
        val parts = address.split('.')
        require(parts.size == 4 && parts.all { it.matches(Regex("[0-9]{1,3}")) && it.toInt() <= 255 })
    }
    override fun toString() = "Private LAN tracker receipt"

    fun summary() = "Local tracker · $observed\n$hash\n$address:$port · " +
        (if (once) "one reply attempt" else "multiple replies allowed") + "\n" +
        (if (sent) "Seed reply written" else if (attempted) "Reply attempted, delivery uncertain" else "No completed seed reply observed") +
        ". Download, current listener and seed status unknown."

    companion object {
        private fun file(dir: File) = AtomicFile(File(dir, "lan-tracker-observation-v1"))

        @Synchronized fun read(dir: File): TrackerReceipt? = try {
            val values = file(dir).readFully().decodeToString().split('\n')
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
                val stream = target.startWrite()
                try {
                    stream.write(with(next) {
                        listOf(hash, address, port, observed, once, sent, attempted).joinToString("\n").encodeToByteArray()
                    })
                    target.finishWrite(stream)
                } catch (e: Exception) {
                    target.failWrite(stream)
                    throw e
                }
                read(dir) == next
            } catch (_: Exception) { false }
        }
    }
}

private enum class ReceiptAction { SHOW, SAVE, DELETE, IDLE }

@Composable
internal fun TrackerHistory(sample: TrackerReceipt?, current: () -> Boolean) {
    val context = LocalContext.current
    val app = context.applicationContext
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext?.takeIf { base -> base !== it } }
            .filterIsInstance<Activity>().firstOrNull()
    }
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
            }) { Text(if (sample == null) "Last saved LAN tracker receipt" else "Review LAN tracker receipt") }
        } else {
            DisposableEffect(activity) {
                SecureWindowFlag.acquire(activity)
                onDispose { SecureWindowFlag.release(activity) }
            }
            LaunchedEffect(action) {
                val op = action
                if (op == ReceiptAction.IDLE) return@LaunchedEffect
                val previous = saved
                val result = withContext(Dispatchers.IO) {
                    val dir = app.noBackupFilesDir
                    if (!allowed()) return@withContext null
                    val ok = op == ReceiptAction.SHOW ||
                        TrackerReceipt.replace(dir, previous, if (op == ReceiptAction.SAVE) sample else null)
                    if (ok) TrackerReceipt.read(dir) to true else null
                }
                if (allowed()) {
                    saved = result?.first
                    error = result == null
                } else opened = false
                action = ReceiptAction.IDLE
            }
            if (action == ReceiptAction.IDLE && allowed()) {
                val receipt = saved
                if (receipt != null) {
                    Text("Saved on this device")
                    Text(receipt.summary())
                    val clipboard = rememberInformationClipboard(receipt, sensitive = true) {
                        opened && saved == receipt && action == ReceiptAction.IDLE && allowed()
                    }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ clipboard.copy(receipt.summary()) }, modifier = place) { Text("Copy tracker receipt") }
                        OutlinedButton({ action = ReceiptAction.DELETE }, modifier = place) { Text("Forget tracker receipt") }
                    }
                } else if (!error) Text("No readable saved receipt.")
                if (sample != null && sample != receipt) {
                    Text("Latest observation")
                    Text(sample.summary())
                    OutlinedButton({ action = ReceiptAction.SAVE }) {
                        Text(if (receipt == null) "Save observation on this device" else "Replace saved observation")
                    }
                }
            }
            OutlinedButton({ opened = false; saved = null; error = false; action = ReceiptAction.IDLE }) { Text("Close receipt") }
        }
        if (error) Text("Check Local access and reopen the tracker receipt.")
    }
}
