package io.github.gamesbyian.chunks.media.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.CopyDetailValue
import io.github.gamesbyian.chunks.DetailCopyOwner
import io.github.gamesbyian.chunks.SelectableDetailText
import io.github.gamesbyian.chunks.media.PlexNameAnalyzer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Read-only Fix for Plex recommendations for a transfer's file names. It reads only the names
 * already shown in the list; it renames nothing, reads no file and contacts no server. The result
 * describes the file list as it was when the check ran and is cleared when the list changes.
 */
@Composable
internal fun PlexNameCheck(transferKey: String, paths: List<String>, copyOwner: DetailCopyOwner? = null) {
    var findings by remember(transferKey, paths, copyOwner?.generation) { mutableStateOf<List<PlexNameAnalyzer.Finding>?>(null) }
    var running by remember(transferKey, paths, copyOwner?.generation) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Column {
        OutlinedButton(
            onClick = {
                running = true
                val snapshot = paths
                scope.launch {
                    findings = try {
                        withContext(Dispatchers.Default) { snapshot.map(PlexNameAnalyzer::analyze) }
                    } finally {
                        running = false
                    }
                }
            },
            enabled = !running && paths.isNotEmpty(),
            modifier = Modifier.heightIn(min = 48.dp).testTag(TAG)
        ) { Text(if (running) tr("ui.plex_name_check.checking_names", "Checking names…") else tr("ui.plex_name_check.check_names_for_plex_preview_only",
            "Check names for Plex (preview only)")) }
        findings?.let { result ->
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("$TAG.result")) {
                Text(plexCheckSummary(result), style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("$TAG.summary"))
                Text(tr("ui.plex_name_check.nothing_was_renamed_suggestions_follow_plexs_published",
                    "Nothing was renamed. Suggestions follow Plex's published naming guide; they cannot promise that Plex will match " +
                    "a title, and renaming a transfer in Chunks' list does not change what Plex sees."),
                    style = MaterialTheme.typography.bodySmall)
                val shown = result.filter { it.bucket == PlexNameAnalyzer.Bucket.SAFE || it.bucket == PlexNameAnalyzer.Bucket.REVIEW }
                shown.take(MAX_LISTED).forEach { finding ->
                    Column(Modifier.padding(top = 8.dp).testTag("$TAG.row")) {
                        SelectableDetailText(copyOwner, finding) {
                            Column {
                                Text("${finding.bucket.label}: ${finding.raw}", style = MaterialTheme.typography.bodyMedium)
                                if (finding.changed) {
                                    Text(tr("ui.plex_name_check.suggested", "Suggested: {proposed}", finding.proposed), style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.testTag("$TAG.proposed"))
                                }
                                finding.reasons.forEach {
                                    Text(it.message, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                        if (finding.changed) {
                            CopyDetailValue(copyOwner, tr("ui.plex_name_check.copy_suggested_path", "Copy suggested path"), finding.proposed)
                        }
                    }
                }
                if (shown.size > MAX_LISTED) {
                    Text(tr("ui.plex_name_check.and_more", "…and {shownCount} more.", shown.size - MAX_LISTED), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

internal fun plexCheckSummary(findings: List<PlexNameAnalyzer.Finding>): String {
    val counts = PlexNameAnalyzer.Bucket.values().map { bucket -> bucket to findings.count { it.bucket == bucket } }
        .filter { it.second > 0 }
    return if (counts.isEmpty()) tr("common.no_files_to_check", "No files to check.") else counts.joinToString(" · ") { (bucket, n) -> "${bucket.label}: $n" }
}

private const val TAG = "chunks.details.plex_check"
private const val MAX_LISTED = 20
