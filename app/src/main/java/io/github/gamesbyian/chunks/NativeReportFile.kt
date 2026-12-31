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
import kotlinx.coroutines.launch
import io.github.gamesbyian.chunks.l10n.tr

/** One existing numeric report, with no profile, job identifier or durable URI permission. */
@Composable
internal fun NativeReportFile(
    client: Client, exact: String?, values: Map<String, Long>, lifecycle: Int, current: () -> Boolean,
    compared: (Map<String, Long>?) -> Unit
) {
    val request = remember { ReportRequest() }
    if (exact == null && !request.pending) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(current)
    var sharing by remember(lifecycle) { mutableStateOf(false) }
    var notice by remember(lifecycle) { mutableStateOf("") }
    val target = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    val latestText by rememberUpdatedState(exact)
    if (exact != null) {
        fun unchanged() = latest() && latestText == exact && lifecycle == TransferPrivacyRuntime.lifecycleRevision
        val file = "chunks-${client.wire}.txt"
        OutlinedButton(onClick = { if (unchanged()) SaveFile.start(context, file, "text/plain", exact.toByteArray(Charsets.US_ASCII)) },
            enabled = !sharing && !request.pending, modifier = target) { Text(tr("native_report_file.save_file",
                "Save file · {clientTitle}",
                client.title)) }
        SaveFileNotice(file)
        OutlinedButton(onClick = {
            if (!sharing && unchanged()) {
                sharing = true
                scope.launch {
                    try {
                        check(PortableNativeSettings.parse(client, exact) == values)
                        OwnedDiagnosticShare.shareReviewed(context, file,
                            exact.toByteArray(Charsets.US_ASCII), "text/plain", tr("native_report_file.settings_report", "settings report"), ::unchanged)
                        notice = tr("common.opened_sharing_saving_depends_on_the_receiving",
                            "Opened sharing. Saving depends on the receiving app.")
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        notice = tr("native_report_file.could_not_share_this_report_review_the",
                            "Could not share this report. Review the current settings again.")
                    } finally { sharing = false }
                }
            }
        }, enabled = !sharing && !request.pending, modifier = target) {
            Text(tr("native_report_file.share_report", "Share report · {clientTitle}", client.title))
        }
        if (notice.isNotEmpty()) Text(notice)
    }
    // The dedicated BiglyBT connection closes on STOP, including a trip to the picker.
    if (client == Client.BIGLYBT) {
        Text(tr("native_report_file.leaving_this_screen_closes_the_biglybt_connection",
            "Leaving this screen closes the BiglyBT connection. Paste a report below or open a file from Manage before connecting to " +
            "a saved account."))
        return
    }
    ReportPicker(client, lifecycle, current, exact != null, !sharing, request, { notice = it }, compared)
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
            val report = SettingsReportInput.readDocument(context.contentResolver, uri) {
                PortableNativeSettings.parse(client, it)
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
                notice(tr("common.no_document_picker_available", "No document picker available."))
            }
        }
    }, enabled = enabled && !request.pending, modifier = target) {
        Text(if (uri != null) tr("common.reading_settings", "Reading settings…") else tr("native_report_file.open_report", "Open report · {clientTitle}", client.title))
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
            notice = if (it == null) tr("native_report_file.choose_a_valid_biglybt_settings_report",
                "Choose a valid BiglyBT settings report.")
                else tr("native_report_file.report_ready_connect_to_compare_these_settings",
                    "Report ready. Connect to compare these settings, then review each change separately.")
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
                Text(tr("native_report_file.connect_and_compare_biglybt_settings", "Connect and compare BiglyBT settings"))
            }
        }
    }
}
