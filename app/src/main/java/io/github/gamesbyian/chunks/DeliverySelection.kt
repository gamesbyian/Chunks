package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime

/** Keep credentials, endpoint URLs and protocol objects out of selectable content. */
@Composable
internal fun DeliverySelection(
    sources: List<LocalWebDavDelivery.Source>, enabled: Boolean, current: () -> Boolean
) {
    if (sources.isEmpty()) return
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    val visibility = TransferPrivacyRuntime.visibilityRevision
    val fence = remember(sources) { LocalMutationFence.revision.snapshot() }
    var selecting by remember(sources, foreground, visibility, enabled) { mutableStateOf(false) }
    fun allowed() = enabled && current() && TransferPrivacyRuntime.lifecycleRevision == foreground &&
        TransferPrivacyRuntime.visibilityRevision == visibility && LocalMutationFence.revision.isCurrent(fence)
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton({ if (allowed()) selecting = true }, enabled = enabled, modifier = button) {
        Text("Select file text")
    }
    if (!selecting) return
    // A separate modal leaves the page, checks and scroll position in place.
    AlertDialog(onDismissRequest = { selecting = false }, title = { Text("Reviewed file details") },
        text = {
            val clipboard = rememberInformationClipboard(sources, sensitive = true) { selecting && allowed() }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                sources.forEachIndexed { index, source ->
                    val path = source.memberPath
                    val bytes = source.size.toString()
                    SelectableInformation(clipboard) {
                        Text("${index + 1}. $path")
                        Text("$bytes bytes")
                    }
                    OutlinedButton({ clipboard.copy(path) }, modifier = button) { Text("Copy path ${index + 1}") }
                    OutlinedButton({ clipboard.copy(bytes) }, modifier = button) { Text("Copy byte count ${index + 1}") }
                }
                val transfer = sources.first().transfer
                val identity = transfer.verifiedV2Identity
                if (!transfer.identityUnresolved) {
                    val values = listOfNotNull(
                        (if (identity == null) transfer.infoHash else identity.v1)?.let { "v1" to it },
                        identity?.v2?.let { "v2" to it })
                    values.forEach { (kind, hash) ->
                        SelectableInformation(clipboard) { Text("$kind · $hash") }
                        OutlinedButton({ clipboard.copy(hash) }, modifier = button) { Text("Copy $kind hash") }
                    }
                }
            }
        },
        confirmButton = { OutlinedButton({ selecting = false }, modifier = button) { Text("Done selecting") } })
}
