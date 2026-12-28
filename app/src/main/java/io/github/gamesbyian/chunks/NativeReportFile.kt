package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.PortableNativeSettings.Client
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.SaveFile
import io.github.gamesbyian.chunks.exports.SaveFileNotice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One existing numeric report, with no profile, job identifier or durable URI permission. */
@Composable
internal fun NativeReportFile(
    client: Client, open: Boolean, values: Map<String, Long>, lifecycle: Int, current: () -> Boolean,
    compared: (Map<String, Long>?) -> Unit
) {
    val request = remember { ReportRequest() }
    val visible by rememberUpdatedState(open)
    if (!open && !request.pending) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    var sharing by remember(lifecycle) { mutableStateOf(false) }
    var notice by remember(lifecycle) { mutableStateOf("") }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val exact = PortableNativeSettings.export(client, values)
    val latestText by rememberUpdatedState(exact)
    fun unchanged() = visible && latest() && latestText == exact && lifecycle == TransferPrivacyRuntime.lifecycleRevision
    if (open) {
        val file = "chunks-${client.wire}.txt"
        OutlinedButton(onClick = { if (unchanged()) SaveFile.start(context, file, "text/plain", exact.toByteArray(Charsets.US_ASCII)) },
            enabled = !sharing && !request.pending, modifier = target) { Text("Save file · ${client.title}") }
        SaveFileNotice(file)
        OutlinedButton(onClick = {
            if (!sharing && unchanged()) {
                sharing = true
                scope.launch {
                    try {
                        check(PortableNativeSettings.parse(client, exact) == values)
                        OwnedDiagnosticShare.shareReviewed(context, file,
                            exact.toByteArray(Charsets.US_ASCII), "text/plain", "settings report", ::unchanged)
                        notice = "Opened sharing. Saving depends on the receiving app."
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = "Could not share this report. Review the current settings again."
                    } finally { sharing = false }
                }
            }
        }, enabled = !sharing && !request.pending, modifier = target) {
            Text("Share report · ${client.title}")
        }
        if (notice.isNotEmpty()) Text(notice)
    }
    // The dedicated BiglyBT connection closes on STOP, including a trip to the picker.
    if (client == Client.BIGLYBT) {
        Text("Leaving this screen closes the BiglyBT connection. Paste a report below or open a file from Manage before connecting to a saved account.")
        return
    }
    ReportPicker(client, lifecycle, current, open, !sharing, request, { notice = it }, compared)
}

@Composable
private fun ReportPicker(
    client: Client, lifecycle: Int, current: () -> Boolean, open: Boolean, enabled: Boolean,
    request: ReportRequest,
    notice: (String) -> Unit, compared: (Map<String, Long>?) -> Unit
) {
    val context = LocalContext.current
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val contract = remember { ActivityResultContracts.OpenDocument() }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        if (request.awaiting) request.selected = uri
        request.awaiting = false
    }
    val uri = request.selected
    if (uri != null) LaunchedEffect(uri, lifecycle) {
        try {
            if (!current()) return@LaunchedEffect
            val report = withContext(Dispatchers.IO) {
                require(uri.scheme == "content")
                context.contentResolver.openInputStream(uri)?.let(NativeSettingsGroup::readText)
                    ?.let { PortableNativeSettings.parse(client, it) }
            }
            if (current() && lifecycle == TransferPrivacyRuntime.lifecycleRevision) compared(report)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (current() && lifecycle == TransferPrivacyRuntime.lifecycleRevision) compared(null)
        } finally { request.selected = null }
    }
    if (open) OutlinedButton(onClick = {
        if (enabled && !request.pending && current() && lifecycle == TransferPrivacyRuntime.lifecycleRevision) {
            request.awaiting = true
            notice("")
            try { picker.launch(arrayOf("text/plain", "application/octet-stream")) }
            catch (_: android.content.ActivityNotFoundException) {
                request.awaiting = false
                notice("No document picker available.")
            }
        }
    }, enabled = enabled && !request.pending, modifier = target) {
        Text(if (uri != null) "Reading settings…" else "Open report · ${client.title}")
    }
}

private class ReportRequest {
    var awaiting by mutableStateOf(false)
    var selected by mutableStateOf<Uri?>(null)
    val pending get() = awaiting || selected != null
}

/** The authenticated screen closes on STOP. Pick first and require an explicit reconnect afterward. */
@Composable
internal fun BiglyReportImport(owner: Any, enabled: Boolean, open: (BiglyAccount.Panel) -> Unit) {
    key(owner, RemoteCredentialLock.capture(), io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore.revision) {
        val request = remember { ReportRequest() }
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        var notice by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf("") }
        val active by rememberUpdatedState(enabled)
        var report by remember(TransferPrivacyRuntime.visibilityRevision) { mutableStateOf<Map<String, Long>?>(null) }
        ReportPicker(Client.BIGLYBT, lifecycle, { active }, true, enabled, request, {
            report = null
            notice = it
        }) {
            report = it
            notice = if (it == null) "Choose a valid BiglyBT settings report."
                else "Report ready. Connect to compare these settings, then review each change separately."
        }
        if (notice.isNotEmpty()) Text(notice)
        report?.let { values ->
            OutlinedButton(onClick = {
                if (active && !request.pending && lifecycle == TransferPrivacyRuntime.lifecycleRevision && report === values) {
                    report = null
                    notice = ""
                    open(BiglyAccount.Panel.Compare(values))
                }
            }, enabled = enabled && !request.pending, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Connect and compare BiglyBT settings")
            }
        }
    }
}
