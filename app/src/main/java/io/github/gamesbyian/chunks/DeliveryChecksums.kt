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
    var supplied by remember(rows, foreground, expanded) { mutableStateOf("") }
    OutlinedTextField(supplied, { supplied = it.take(LocalChecksumComparison.MAX_INPUT + 1) },
        enabled = enabled, maxLines = 6, label = { Text("Paste SHA-256 or SHA256SUMS rows") })
    val report = remember(rows, supplied) { compareSavedChecksums(rows, supplied) }
    report.forEach { Text(it) }
}

internal fun compareSavedChecksums(rows: List<Pending>, supplied: String): List<String> {
    if (supplied.isEmpty() || deliveryManifest(rows) == null) return emptyList()
    if (supplied.length > LocalChecksumComparison.MAX_INPUT)
        return listOf("Paste up to 4,096 characters. Nothing was compared.")
    if (supplied.isBlank()) return emptyList()
    val input = supplied.removeSuffix("\n").removeSuffix("\r")
    if (LocalChecksumComparison.validLine(input) && Regex("[a-fA-F0-9]{64}").matches(input.trim())) {
        return rows.map { describeChecksum(it, input) }
    }
    val parsed = LocalChecksumManifest.parse(input, Algorithm.SHA256, emptyList())
    if (parsed is LocalChecksumManifest.ReviewResult.Refused) return listOf(parsed.reason)
    val entries = (parsed as LocalChecksumManifest.ReviewResult.Ready).plan.entries.associateBy { it.row.path }
    val outside = entries.keys.count { name -> rows.none { it.name == name } }
    return buildList {
        if (outside > 0) add("Names outside this page · $outside")
        rows.forEach { row ->
            val digest = entries[row.name]?.row?.digest
            add(if (digest == null) "No supplied checksum · ${row.name}" else describeChecksum(row, digest))
        }
    }
}

private fun describeChecksum(row: Pending, digest: String): String =
    if (LocalChecksumComparison.compare(Algorithm.SHA256, row.digest, digest, row.name) == State.MATCHES)
        "Matches saved checksum · ${row.name}"
    else "Differs from saved checksum · ${row.name}"
