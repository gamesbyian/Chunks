package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumComparison.State
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime

/** Historical observations only. These tools never establish a new delivery receipt. */
internal fun deliveryManifest(rows: List<Pending>): String? {
    val first = rows.firstOrNull() ?: return null
    if (rows.size > 5 || rows.distinctBy { it.name }.size != rows.size) return null
    val safe = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,180}")
    if (rows.any {
            it.source != first.source || it.place != first.place || !safe.matches(it.name) ||
                !Regex("[a-f0-9]{64}").matches(it.digest)
        }) return null
    return rows.joinToString("\n", postfix = "\n") { "${it.digest}  ${it.name}" }
}

@Composable
internal fun DeliveryChecksums(rows: List<Pending>, enabled: Boolean, current: () -> Boolean) {
    val text = remember(rows) { deliveryManifest(rows) } ?: return
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var expanded by remember(rows, foreground) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { if (current()) expanded = !expanded }, enabled = enabled, modifier = button) {
        Text(if (expanded) "Hide checksum tools" else "Compare or copy this page’s checksums")
    }
    if (!expanded) return
    Text("Only these previously verified names and SHA-256 values are included. Use Recheck to read a current WebDAV file.")
    Text(text)
    val clipboard = rememberInformationClipboard(rows, sensitive = true) {
        expanded && enabled && current() && TransferPrivacyRuntime.lifecycleRevision == foreground
    }
    OutlinedButton(onClick = { clipboard.copy(text) }, enabled = enabled, modifier = button) {
        Text("Copy SHA256SUMS for this page")
    }
    var supplied by remember(rows, foreground) { mutableStateOf("") }
    OutlinedTextField(supplied, { supplied = it.take(LocalChecksumComparison.MAX_INPUT + 1) },
        enabled = enabled, singleLine = true, label = { Text("Paste SHA-256 or one named checksum row") })
    val input = supplied.removeSuffix("\n").removeSuffix("\r")
    if (input.isBlank()) return
    val comparisons = rows.map { it to LocalChecksumComparison.compare(Algorithm.SHA256, it.digest, input, it.name) }
    when {
        comparisons.any { it.second == State.INVALID } -> Text("Enter 64 hexadecimal digits or a single SHA256SUMS row.")
        comparisons.all { it.second == State.WRONG_FILE } -> Text("That filename is not on this page.")
        else -> comparisons.forEach { (row, state) ->
            if (state == State.MATCHES) Text("Matches saved checksum · ${row.name}")
            if (state == State.DIFFERS) Text("Differs from saved checksum · ${row.name}")
        }
    }
}
