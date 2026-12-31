package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalChecksumComparison.Algorithm
import io.github.gamesbyian.chunks.LocalChecksumComparison.State
import io.github.gamesbyian.chunks.LocalWebDavReceiptJournal.Pending
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.l10n.tr

private val safeManifestName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,180}")
private val savedSha256 = Regex("[a-f0-9]{64}")
private val suppliedSha256 = Regex("[a-fA-F0-9]{64}")

/** Historical observations only. These tools never establish a new delivery receipt. */
internal fun deliveryManifest(rows: List<Pending>): String? {
    val first = rows.firstOrNull() ?: return null
    if (rows.size > 5 || rows.any { it.source != first.source }) return null
    return manifestText(rows)
}

internal fun matchedFolderReceipts(plan: List<DeliveryFolderCheck.Plan>, results: List<DeliveryFolderCheck.Result>): List<Pending>? {
    if (plan.size !in 1..32 || results.size != plan.size || results.any { !it.matched }) return null
    if (plan.distinctBy { it.member.scope }.size != plan.size) return null
    val rows = plan.mapIndexed { index, row ->
        val saved = row.receipt ?: return null
        if (results[index].recovered?.let { it != saved } == true) return null
        if (row.reason != null || saved.source != row.member.scope || saved.size != row.member.size) return null
        saved
    }
    return rows.takeIf(::validManifestRows)
}

private fun validManifestRows(rows: List<Pending>): Boolean {
    val first = rows.firstOrNull() ?: return false
    val names = HashSet<String>(rows.size)
    return rows.all {
        it.place == first.place && names.add(it.name) && safeManifestName.matches(it.name) && savedSha256.matches(it.digest)
    }
}

private fun manifestText(rows: List<Pending>): String? = rows.takeIf(::validManifestRows)
    ?.joinToString("\n", postfix = "\n") { "${it.digest}  ${it.name}" }

@Composable
internal fun DeliveryChecksums(rows: List<Pending>, enabled: Boolean, current: () -> Boolean) {
    val text = remember(rows) { deliveryManifest(rows) } ?: return
    ChecksumTools(rows, text, tr("delivery_checksums.this_page", "this page"), enabled, current)
}

/** Preserve the exact Local namespace when a provider has generated anonymous object names. */
internal fun checkedLocalPaths(plan: List<DeliveryFolderCheck.Plan>, results: List<DeliveryFolderCheck.Result>,
                               paths: Map<String, String>): List<LocalChecksumComparison.Row>? {
    val matched = matchedFolderReceipts(plan, results) ?: return null
    if (paths.size != matched.size) return null
    val rows = matched.map { LocalChecksumComparison.Row(paths[it.source] ?: return null, it.digest) }
    return rows.takeIf { PayloadChecksums.export(it) != null }
}

@Composable
internal fun FolderChecksumTools(plan: List<DeliveryFolderCheck.Plan>, results: List<DeliveryFolderCheck.Result>,
                                 paths: Map<String, String>, current: () -> Boolean) {
    val rows = remember(plan, results) { matchedFolderReceipts(plan, results) }
    if (rows == null) {
        Text(tr("delivery_checksums.a_checksum_list_needs_unique_webdav_names",
            "A checksum list needs unique WebDAV names and a match for every shown file."))
        return
    }
    val text = remember(rows) { requireNotNull(manifestText(rows)) }
    ChecksumTools(rows, text, tr("delivery_checksums.these_files", "these files"), true, current)
    val local = remember(plan, results, paths) { checkedLocalPaths(plan, results, paths) }
    if (local != null) PayloadChecksumTools(local, DetailCopyOwner(plan to local, current = current),
        tr("delivery_checksums.the_shown_local_paths", "the {localCount} shown Local paths", local.size),
        tr("delivery_checksums.includes_the_original_local_folder_and_file",
            "Includes the original Local folder and file names. Share only with someone who may see them. Compare with a full mapped " +
            "check using the same relative paths. Only the files shown here are included."))
}

@Composable
private fun ChecksumTools(rows: List<Pending>, text: String, scope: String, enabled: Boolean, current: () -> Boolean) {
    val limit = maxOf(LocalChecksumComparison.MAX_INPUT, rows.size * 256)
    val foreground = TransferPrivacyRuntime.lifecycleRevision
    var expanded by remember(rows, TransferPrivacyRuntime.visibilityRevision) { mutableStateOf(false) }
    val button = Modifier.heightIn(min = 48.dp)
    OutlinedButton(onClick = { if (current()) expanded = !expanded }, enabled = enabled, modifier = button) {
        Text(if (expanded) tr("delivery_checksums.hide_checksum_tools", "Hide checksum tools") else tr("common.compare_or_copy_checksums_for",
            "Compare or copy checksums for {scope}",
            scope))
    }
    if (!expanded) return
    Text(tr("delivery_checksums.these_webdav_names_and_sha_256_values",
        "These WebDAV names and SHA-256 values reflect the last verification. Compare again to check for changes."))
    val clipboard = rememberInformationClipboard(rows, sensitive = true) {
        expanded && enabled && current() && TransferPrivacyRuntime.lifecycleRevision == foreground
    }
    SelectableInformation(clipboard) { Text(text) }
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (rows.size == 1) OutlinedButton(onClick = { clipboard.copy(rows.single().digest) },
            enabled = enabled, modifier = place) { Text(tr("delivery_checksums.copy_sha_256_only", "Copy SHA-256 only")) }
        OutlinedButton(onClick = { clipboard.copy(text) }, enabled = enabled, modifier = place) {
            Text(tr("common.copy_sha256sums_for", "Copy SHA256SUMS for {scope}", scope))
        }
    }
    var supplied by remember(rows, TransferPrivacyRuntime.visibilityRevision, expanded) { mutableStateOf("") }
    OutlinedTextField(supplied, { supplied = it.take(limit + 1) },
        enabled = enabled, maxLines = 6, label = { Text(tr("delivery_checksums.paste_sha_256_or_sha256sums_rows",
            "Paste SHA-256 or SHA256SUMS rows")) })
    val report = remember(rows, supplied) { compareManifest(rows, supplied, limit, scope) }
    report.forEach { Text(it) }
}

internal fun compareManifest(rows: List<Pending>, supplied: String, limit: Int, scope: String): List<String> {
    if (supplied.length > limit)
        return listOf(tr("common.paste_up_to_characters_nothing_was_compared",
            "Paste up to {limit} characters. Nothing was compared.",
            limit))
    if (supplied.isBlank()) return emptyList()
    val input = supplied.removeSuffix("\n").removeSuffix("\r")
    if (LocalChecksumComparison.validLine(input) && suppliedSha256.matches(input.trim())) {
        return rows.map { describeChecksum(it, input) }
    }
    val parsed = LocalChecksumManifest.parse(input, Algorithm.SHA256, emptyList())
    if (parsed is LocalChecksumManifest.ReviewResult.Refused) return listOf(parsed.reason)
    val entries = (parsed as LocalChecksumManifest.ReviewResult.Ready).plan.entries.associateBy { it.row.path }
    val reviewedNames = rows.mapTo(HashSet()) { it.name }
    val outside = entries.keys.count { it !in reviewedNames }
    return buildList {
        if (outside > 0) add(tr("delivery_checksums.names_outside", "Names outside {scope} · {outside}", scope, outside))
        rows.forEach { row ->
            val digest = entries[row.name]?.row?.digest
            add(if (digest == null) tr("delivery_checksums.no_supplied_checksum", "No supplied checksum · {rowName}", row.name) else describeChecksum(row, digest))
        }
    }
}

private fun describeChecksum(row: Pending, digest: String): String =
    if (LocalChecksumComparison.compare(Algorithm.SHA256, row.digest, digest, row.name) == State.MATCHES)
        tr("delivery_checksums.matches_saved_checksum", "Matches saved checksum · {rowName}", row.name)
    else tr("delivery_checksums.differs_from_saved_checksum", "Differs from saved checksum · {rowName}", row.name)
