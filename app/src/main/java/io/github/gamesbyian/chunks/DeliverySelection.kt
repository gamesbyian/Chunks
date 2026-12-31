package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.l10n.tr

/** Keep credentials, endpoint URLs and protocol objects out of selectable content. */
@Composable
internal fun DeliverySelection(
    sources: List<LocalWebDavDelivery.Source>, enabled: Boolean, current: () -> Boolean
) {
    if (sources.isEmpty()) return
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val fence = remember(sources) { LocalMutationFence.revision.snapshot() }
    var selecting by remember(sources, visibility, enabled) { mutableStateOf(false) }
    fun allowed() = enabled && current() && TransferPrivacyRuntime.lifecycleRevision == foreground &&
        TransferPrivacyRuntime.visibilityRevision == visibility && LocalMutationFence.revision.isCurrent(fence)
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ if (allowed()) selecting = true }, enabled = enabled, modifier = button) {
        Text(tr("delivery_selection.select_file_text", "Select file text"))
    }
    if (!selecting) return
    // A separate modal leaves the page, checks and scroll position in place.
    ReviewableAlertDialog(onDismissRequest = { selecting = false }, title = { Text(tr("delivery_selection.reviewed_file_details",
        "Reviewed file details")) },
        text = {
            val clipboard = rememberInformationClipboard(sources, sensitive = true) { selecting && allowed() }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                sources.forEachIndexed { index, source ->
                    val path = source.memberPath
                    val bytes = source.size.toString()
                    SelectableInformation(clipboard) {
                        Text("${index + 1}. $path")
                        Text(tr("delivery_selection.bytes", "{bytes} bytes", bytes))
                    }
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ clipboard.copy(path) }, modifier = place) { Text(tr("delivery_selection.copy_path",
                            "Copy path {index}",
                            index + 1)) }
                        OutlinedButton({ clipboard.copy(bytes) }, modifier = place) { Text(tr("delivery_selection.copy_byte_count",
                            "Copy byte count {index}",
                            index + 1)) }
                    }
                }
                val transfer = sources.first().transfer
                val identity = transfer.verifiedV2Identity
                if (!transfer.identityUnresolved) {
                    val values = listOfNotNull(
                        (if (identity == null) transfer.infoHash else identity.v1)?.let { "v1" to it },
                        identity?.v2?.let { "v2" to it })
                    values.forEach { (kind, hash) ->
                        SelectableInformation(clipboard) { Text("$kind · $hash") }
                        OutlinedButton({ clipboard.copy(hash) }, modifier = button) { Text(tr("delivery_selection.copy_hash",
                            "Copy {kind} hash",
                            kind)) }
                    }
                }
            }
        },
        confirmButton = { OutlinedButton({ selecting = false }, modifier = button) { Text(tr("common.done_selecting", "Done selecting")) } })
}
