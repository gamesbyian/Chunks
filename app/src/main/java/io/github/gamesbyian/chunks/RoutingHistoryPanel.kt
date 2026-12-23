package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.media.TransferMediaController.CarriedArt
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.ClientOperations
import java.util.Date
import kotlinx.coroutines.*

@Composable
internal fun RoutingHistoryPanel(history: RoutingHistory, other: ProtocolMoveTarget, source: ClientOperations,
                                 hash: String, reverse: Boolean, enabled: Boolean, current: () -> Boolean) {
    RoutingHistoryPanel(history, other.label, reverse, enabled, current) { entry ->
        val otherClient = other.createOperations().client
        val from = if (reverse) otherClient else source.client
        val to = if (reverse) source.client else otherClient
        RoutingHistory.inspect(hash, current, { from.torrent(hash) }, { to.torrent(hash) }, entry.evidence)
    }
}

/** [inspect] reads both clients for this pair without changing either. */
@Composable
internal fun RoutingHistoryPanel(history: RoutingHistory, otherLabel: String, reverse: Boolean, enabled: Boolean,
                                 current: () -> Boolean,
                                 inspect: suspend (RoutingHistory.Entry) -> RoutingHistory.Check?) {
    val revision = RoutingHistory.revision.collectAsState().value
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var record by remember(history, revision) { mutableStateOf<RoutingHistory.Entry?>(null) }
    var earlier by remember { mutableStateOf<RoutingHistory.Entry?>(null) }
    LaunchedEffect(history, revision) {
        val result = withContext(Dispatchers.IO) { history.read() }
        record = result.getOrNull()
        val prior = withContext(Dispatchers.IO) { history.earlierAutomatic() }
        earlier = prior.getOrNull()
        failed = result.isFailure || prior.isFailure
    }
    if (failed) Text("Could not verify both job records. No command was repeated.")
    val entry = record ?: return
    val direction = if (reverse) "from" else "to"
    val action = when (entry.match) {
        RoutingHistory.Match.SUGGESTED -> "Accepted suggestion"
        RoutingHistory.Match.OVERRIDE -> "Chose another client"
        RoutingHistory.Match.MANUAL -> "Manual choice"
        RoutingHistory.Match.AUTOMATIC -> "Automatic stopped copy"
    }
    val result = when (entry.copy) {
        RoutingHistory.Copy.REQUESTED -> "Request recorded, result unknown"
        RoutingHistory.Copy.VERIFIED -> "Job copy confirmed"
        RoutingHistory.Copy.REFUSED -> "Copy refused"
        RoutingHistory.Copy.UNCONFIRMED -> "Copy unconfirmed"
    }
    Text("Last copy $direction $otherLabel · ${Date(entry.at)}\n$action · $result")
    earlier?.takeIf { it.id != entry.id }?.let { previous ->
        Text("Earlier automatic copy · ${Date(previous.at)} · further automatic copies blocked for this job and account pair.")
    }
    entry.evidence?.let { proof ->
        val kind = io.github.gamesbyian.chunks.model.SmartRoutingAddSuggestion.kindLabel(proof.kind)
        Text("Metadata match · $kind · ${proof.confidence}% confidence")
        Text("Policy revision ${proof.revision} · rule reference ${proof.ruleDigest.take(12)} · folder reference ${proof.placeDigest.take(12)}")
    }
    fun mayShowNames() = revision == RoutingHistory.revision.value && current()
    if (entry.pendingNames.isNotEmpty() && mayShowNames()) {
        key(entry.id, revision, io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.lifecycleRevision,
            io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime.visibilityRevision) {
            var show by remember { mutableStateOf(false) }
            OutlinedButton({ show = !show && mayShowNames() }, enabled = enabled) {
                Text(if (show) "Hide preferred filenames" else "Review ${entry.pendingNames.size} pending filenames")
            }
            if (show && mayShowNames()) {
                Text("Local preferences at copy time. No rename applied. Review destination files separately.")
                entry.pendingNames.forEach { Text("File ${it.index + 1} · ${it.original} → ${it.desired}") }
                OutlinedButton({
                    if (!running && current()) {
                        running = true
                        scope.launch {
                            try {
                                if (withContext(Dispatchers.IO) { history.forgetNames(entry, current) }) show = false
                                else failed = true
                            } finally { running = false }
                        }
                    }
                }, enabled = enabled && !running) { Text("Forget these preferred names only") }
            }
        }
    }
    entry.art?.let { Text(it.routingResult()) }
    entry.alias?.let { carry ->
        Text(when (carry) {
            TransferAliasStore.MoveAliasCarry.COPIED -> "Display name copied"
            TransferAliasStore.MoveAliasCarry.SOURCE_UNSET -> "No display name on the source"
            TransferAliasStore.MoveAliasCarry.TARGET_ALREADY_SET -> "Existing destination display name kept"
            TransferAliasStore.MoveAliasCarry.FAILED -> "Display name copy unconfirmed"
        })
    }
    if (entry.seen != RoutingHistory.Seen.UNCHECKED) {
        val state = when (entry.seen) {
            RoutingHistory.Seen.BOTH -> "Both clients reported this job"
            RoutingHistory.Seen.SOURCE_ONLY -> "Only the original client reported this job"
            RoutingHistory.Seen.TARGET_ONLY -> "Only the destination reported this job"
            else -> "Neither client reported this job"
        }
        entry.check?.let { check ->
            check.source?.let { Text("Original job · ${it.name.lowercase()}") }
            check.destination?.let { Text("Destination job · ${it.name.lowercase()}") }
            if (entry.evidence != null) Text(when (check.directory) {
                RoutingHistory.Directory.UNKNOWN -> "Destination folder unconfirmed"
                RoutingHistory.Directory.SAME -> "Reported destination folder matches the approved path"
                RoutingHistory.Directory.DIFFERENT -> "Reported destination path differs. Review it in Details."
            })
        }
        Text("$state · ${Date(entry.checkedAt)}. Separate reads cannot prove a move or where files are stored.")
    }
    OutlinedButton(enabled = enabled && !running, modifier = Modifier.heightIn(min = 48.dp), onClick = {
        if (!running && current()) {
            running = true
            scope.launch {
                try {
                    val state = inspect(entry)
                    failed = state == null || !current() || !withContext(Dispatchers.IO) {
                        current() && history.update(entry, state)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    failed = true
                } finally {
                    running = false
                }
            }
        }
    }) { Text("Check both clients without retrying") }
}

internal fun CarriedArt.routingResult() = when (this) {
    CarriedArt.MATCH -> "Chosen title and identity copied."
    CarriedArt.MATCH_WITH_IMPORT -> "Chosen title and identity copied. Imported image linked."
    CarriedArt.IMPORT -> "Imported image linked."
    CarriedArt.CATEGORY -> "Category tile copied."
    CarriedArt.ALREADY_SET -> "Destination artwork settings kept."
    CarriedArt.UNCONFIRMED -> "Artwork or identification copy unconfirmed."
    CarriedArt.NONE -> "No portable artwork or identification on the source."
}
