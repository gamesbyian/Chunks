package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.BatchMagnetHandoff
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import io.github.gamesbyian.chunks.privacy.LocalPrivacyScope
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val magnetExportTimestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

/**
 * Explicitly selected and reviewed identity-only handoff for both engines.
 * A destination client MAY discover metadata later; no payload copy or
 * source erasure is performed or offered here.
 */
@Composable
internal fun BatchMagnetExportPanel(
    rows: List<BatchMagnetHandoff.Row>,
    stale: Boolean,
    sourceLabel: String,
    currentLocal: ((BatchMagnetHandoff.Row) -> Boolean)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val privacy = LocalPrivacyScope.current
    val latestRows by rememberUpdatedState(rows)
    val latestStale by rememberUpdatedState(stale)
    val latestPrivacy by rememberUpdatedState(privacy)
    val latestLocalRead by rememberUpdatedState(currentLocal)
    var expanded by remember { mutableStateOf(false) }
    var selected by remember(rows, stale, privacy) { mutableStateOf<Set<String>>(emptySet()) }
    var includeTitles by remember(privacy) { mutableStateOf(false) }
    var reviewed by remember(rows, stale, privacy) { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var verified by remember { mutableStateOf(false) }

    LaunchedEffect(stale) {
        if (stale) {
            expanded = false
            includeTitles = false
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(onClick = {
                expanded = !expanded
                selected = emptySet()
                includeTitles = false
                reviewed = false
                feedback = null
            }, enabled = !saving && !stale && rows.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(if (expanded) "Close batch magnet export" else "Export multiple magnet identities")
            }
            if (expanded) {
                Text("Batch identity-only handoff", style = MaterialTheme.typography.titleMedium)
                Text("Selected: ${selected.size}. Sources will not be stopped or deleted. " +
                    "This file contains no torrent payload, verified pieces, directories, " +
                    "trackers, passkeys or resume state. An importing client may have to " +
                    "re-download every byte. Private/tracker-only torrents may not work.",
                    style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val matches = rows.map { it.infoHash.lowercase(Locale.ROOT) }.toSet()
                        if (matches.size > BatchMagnetHandoff.MAX_ITEMS) {
                            feedback = "More than 512 visible transfers. Narrow the search."
                        } else {
                            selected = matches
                            reviewed = false
                            feedback = null
                        }
                    }, enabled = !saving && rows.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text("Select shown (${rows.size})")
                    }
                    OutlinedButton(onClick = {
                        selected = emptySet()
                        reviewed = false
                    }, enabled = !saving && selected.isNotEmpty(),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                        Text("Clear")
                    }
                }
                rows.take(20).forEach { row ->
                    val key = row.infoHash.lowercase(Locale.ROOT)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                            value = key in selected, enabled = !saving,
                            role = Role.Checkbox,
                            onValueChange = { checked ->
                                selected = if (checked) {
                                    if (selected.size >= BatchMagnetHandoff.MAX_ITEMS) selected
                                    else selected + key
                                } else selected - key
                                reviewed = false
                            }),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox("BatchMagnetExportPanel.1", checked = key in selected, onCheckedChange = null)
                        Text(row.originalName, modifier = Modifier.weight(1f), maxLines = 2)
                    }
                }
                if (rows.size > 20)
                    Text("Individual controls show the first 20 matches. Use Select shown " +
                        "for all currently filtered records.", style = MaterialTheme.typography.bodySmall)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = includeTitles, enabled = !saving,
                        role = Role.Checkbox, onValueChange = {
                            includeTitles = it
                            reviewed = false
                        }),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox("BatchMagnetExportPanel.2", checked = includeTitles, onCheckedChange = null)
                    Text("Include original titles (may expose private information)")
                }
                if (reviewed) Text(
                    "Confirm export of supported magnet links for the selected transfers. " +
                        "No tracker URLs or account credentials are copied. " +
                        "The receiving torrent client must independently discover metadata.")
                Button(onClick = {
                    if (!reviewed) {
                        reviewed = true
                        feedback = null
                    } else {
                        val picked = selected
                        val titles = includeTitles
                        val foreground = TransferPrivacyRuntime.lifecycleRevision
                        val policy = TransferPrivacyPolicyStore.revision
                        fun current(): Boolean = expanded && reviewed && !latestStale &&
                            latestRows == rows && latestPrivacy == privacy && selected == picked &&
                            lifecycle.currentState == Lifecycle.State.RESUMED &&
                            foreground == TransferPrivacyRuntime.lifecycleRevision && policy == TransferPrivacyPolicyStore.revision &&
                            (privacy == null || TransferPrivacyRuntime.session.mayAct(privacy))
                        if (!current()) return@Button
                        saving = true
                        verified = false
                        feedback = null
                        scope.launch {
                            try {
                                val report = withContext(Dispatchers.Default) {
                                    BatchMagnetHandoff.prepare(rows, picked, titles)
                                }
                                if (report == null) {
                                    feedback = "No supported selected magnet identities, or source selection changed. Nothing was saved."
                                    return@launch
                                }
                                if (!current()) return@launch
                                val name = "chunks-magnet-handoff-${magnetExportTimestamp.format(Instant.now())}.txt"
                                val handedOff = shareReviewedPrivateDocument(
                                    context, name, { report.bytes },
                                    reviewStillCurrent = { report.localRows.all { latestLocalRead?.invoke(it) == true } },
                                    mayHandoff = ::current
                                ) { uri -> OwnedDiagnosticShare.openChooser(context, uri, "text/plain", "magnet identity handoff") }
                                if (handedOff) {
                                    verified = true
                                    feedback = "Prepared ${report.exported} trackerless magnets from " +
                                        sourceLabel + " for sharing. ${report.unsupported} unsupported " +
                                        "entries omitted. No receiving app has saved them yet."
                                } else {
                                    feedback = "The reviewed transfers or session changed. Nothing was shared."
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (error: Exception) {
                                feedback = "Cannot prepare safe magnet handoff: " +
                                    (error.message ?: "Private export unavailable") +
                                    ". No existing document was changed."
                            } finally {
                                reviewed = false
                                includeTitles = false
                                saving = false
                            }
                        }
                    }
                }, enabled = !saving && !stale && selected.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (reviewed) "Share reviewed magnet identities"
                        else "Review magnet identity export")
                }
                feedback?.let {
                    Text(it, color = if (verified) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
