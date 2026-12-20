package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class LocalSettingsDocument : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** One existing numeric report, with no profile, job identifier or durable URI permission. */
@Composable
internal fun NativeReportFile(
    client: Client, open: Boolean, values: Map<String, Long>, current: () -> Boolean,
    compared: (Map<String, Long>?) -> Unit
) {
    var awaiting by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Uri?>(null) }
    val visible by rememberUpdatedState(open)
    if (!open && !awaiting && selected == null) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    val deliver by rememberUpdatedState(compared)
    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
    var sharing by remember(lifecycle) { mutableStateOf(false) }
    var notice by remember(lifecycle) { mutableStateOf("") }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val exact = PortableNativeSettings.export(client, values)
    val latestText by rememberUpdatedState(exact)
    fun unchanged() = visible && latest() && latestText == exact && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    if (open) {
        OutlinedButton(onClick = {
            if (!sharing && unchanged()) {
                sharing = true
                scope.launch {
                    try {
                        check(PortableNativeSettings.parse(client, exact) == values)
                        OwnedDiagnosticShare.shareReviewed(context, "chunks-${client.wire}.txt",
                            exact.toByteArray(Charsets.US_ASCII), "text/plain", "settings report", ::unchanged)
                        notice = "Opened sharing. Saving depends on the receiving app."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = "Could not share this report. Review the current settings again."
                    } finally { sharing = false }
                }
            }
        }, enabled = !sharing && !awaiting && selected == null, modifier = target) {
            Text("Share report · ${client.title}")
        }
        if (notice.isNotEmpty()) Text(notice)
    }
    // The dedicated BiglyBT connection closes on STOP, including a trip to the picker.
    if (client == Client.BIGLYBT) {
        Text("Leaving this screen closes the BiglyBT connection. Copy the saved file’s text before connecting, then paste it below.")
        return
    }
    val contract = remember { LocalSettingsDocument() }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        if (awaiting) selected = uri
        awaiting = false
    }
    val uri = selected
    if (uri != null) LaunchedEffect(uri, lifecycle) {
        try {
            if (!latest()) return@LaunchedEffect
            val report = withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                context.contentResolver.openInputStream(uri)?.let(NativeSettingsGroup::readText)
                    ?.let { PortableNativeSettings.parse(client, it) }
            }
            if (latest() && lifecycle == TransferPrivacyRuntime.lifecycleRevision) deliver(report)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (latest() && lifecycle == TransferPrivacyRuntime.lifecycleRevision) deliver(null)
        } finally { selected = null }
    }
    if (open) OutlinedButton(onClick = {
        if (!sharing && !awaiting && selected == null && unchanged()) {
            awaiting = true
            notice = ""
            try { picker.launch(arrayOf("text/plain", "application/octet-stream")) }
            catch (_: android.content.ActivityNotFoundException) {
                awaiting = false
                notice = "No document picker available."
            }
        }
    }, enabled = !sharing && !awaiting && selected == null, modifier = target) {
        Text(if (uri != null) "Reading settings…" else "Open report · ${client.title}")
    }
}
