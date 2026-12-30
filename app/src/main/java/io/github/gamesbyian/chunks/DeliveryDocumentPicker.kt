package io.github.gamesbyian.chunks

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.InputStream
import io.github.gamesbyian.chunks.storage.IndependentReadbackWitness

internal fun deliveryDocumentDigest(input: InputStream, expectedSize: Long, current: () -> Boolean): String? {
    if (expectedSize !in 1L..MAX_DAV_UPLOAD_BYTES.toLong()) return null
    return IndependentReadbackWitness.checkedDigest(input, expectedSize) { !current() }?.sha256
}

/** Selecting a document alone never reads it or contacts the reviewed WebDAV Place. */
@Composable
internal fun DeliveryDocumentPicker(rows: List<LocalWebDavReceiptJournal.Pending>, enabled: Boolean,
                                    current: () -> Boolean, compare: (Uri) -> Unit) {
    ComparisonDocumentPicker(rows, enabled, current,
        "Read the selected document once (${rows.first().size} bytes), verify Local and recheck ${rows.size} WebDAV copies against the receipts below.",
        "Compare document, Local and WebDAV", compare)
}

@Composable
internal fun ComparisonDocumentPicker(owner: Any, enabled: Boolean, current: () -> Boolean,
                                      explanation: String, action: String, compare: (Uri) -> Unit) {
    var choosing by remember(owner) { mutableStateOf(false) }
    var selected by remember(owner) { mutableStateOf<Uri?>(null) }
    var failed by remember(owner) { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (choosing) {
            choosing = false
            selected = uri?.takeIf { it.scheme == "content" && !it.authority.isNullOrBlank() }
            failed = uri != null && selected == null
        }
    }
    val button = Modifier.heightIn(min = 48.dp)
    val file = selected
    if (file == null) {
        OutlinedButton(enabled = enabled && !choosing, modifier = button, onClick = {
            if (enabled && !choosing && current()) {
                choosing = true
                failed = false
                try { picker.launch(arrayOf("*/*")) }
                catch (_: android.content.ActivityNotFoundException) { failed = true; choosing = false }
            }
        }) { Text("Choose another copy to compare…") }
        if (failed) Text("Choose a readable document from the Android file picker.")
    } else {
        Text("$explanation The document provider may download the file. No uploads or changes.")
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(enabled = enabled, modifier = place, onClick = {
                if (current() && enabled && selected == file) {
                    selected = null
                    compare(file)
                }
            }) { Text(action) }
            OutlinedButton(enabled = enabled, modifier = place, onClick = { selected = null }) { Text("Clear document") }
        }
    }
}
