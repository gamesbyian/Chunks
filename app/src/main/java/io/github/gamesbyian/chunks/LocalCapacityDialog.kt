package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.privacy.rememberSensitiveActionGate
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import io.github.gamesbyian.chunks.LocalCapacityStartReview.Approval
import io.github.gamesbyian.chunks.LocalCapacityStartReview.Request
import io.github.gamesbyian.chunks.LocalStartCapacity.Action
import io.github.gamesbyian.chunks.LocalStartCapacity.Slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Owned by the authenticated view, never by an evictable row. Consent does not survive recreation. */
internal class LocalCapacityDialog {
    private class Pending(val request: Request, val result: CompletableDeferred<Approval?>)
    private var pending by mutableStateOf<Pending?>(null)
    private var disposed = false

    suspend fun review(request: Request): Approval? = withContext(Dispatchers.Main.immediate) {
        if (disposed || pending != null) return@withContext null
        val prompt = Pending(request, CompletableDeferred())
        pending = prompt
        try { prompt.result.await() } finally { if (pending === prompt) pending = null }
    }

    @Composable
    fun Host() {
        DisposableEffect(this) {
            onDispose {
                disposed = true
                pending?.result?.complete(null)
            }
        }
        pending?.let { prompt ->
            LocalCapacityPrompt(prompt.request) { prompt.result.complete(it) }
        }
    }
}

@Composable
internal fun LocalCapacityPrompt(request: Request, finish: (Approval?) -> Unit) {
    val plan = request.plan
    if (request.heldFiles != null) {
        HeldMagnetFilesPrompt(request, finish)
        return
    }
    if (request.pending != null) {
        PendingCapacityPrompt(request, finish)
        return
    }
    var excluded by remember(request) { mutableStateOf(emptySet<String>()) }
    // Draft exclusions never alter the engine roster or the separate Queue next review.
    val draft = remember(plan, excluded) {
        if (excluded.isEmpty()) plan else LocalStartCapacity(plan.target, plan.roster, plan.limits, plan.protected + excluded)
    }
    var choices by remember(request) { mutableStateOf(emptyMap<String, Action>()) }
    var preview by remember(request) { mutableStateOf(false) }
    var waiting by remember(request) { mutableStateOf(false) }
    var deleting by remember(request) { mutableStateOf(false) }
    val deletes = choices.filterValues { it == Action.DELETE }.keys
    val selectedRows = plan.active.filter { it.infoHash in choices }
    fun available(action: Action, row: io.github.gamesbyian.chunks.engine.LocalTransferStatus) = when (action) {
        Action.RETURN -> plan.canReturn(row)
        Action.DELETE -> row.infoHash in request.deletionScopes && row.verifiedV2Identity?.let {
            val scope = request.deletionScopes.getValue(row.infoHash)
            it.legacyLocator() == row.infoHash && scope.owner == it && scope.registration == row.nativeReviewToken
        } != false
        else -> true
    }
    val confirmSensitive = rememberSensitiveActionGate(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
    val list = androidx.compose.runtime.key(preview, deleting) { rememberLazyListState() }
    val touch = Modifier.heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(state = list, modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text(when {
                        waiting -> "Review ${plan.queueLabel}"
                        deleting -> "Confirm permanent deletion"
                        preview -> "Review changes"
                        else -> "Queue full · This device"
                    }, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text("Start on this device · ${plan.target.name}")
                    Text(plan.target.queueTopics())
                    if (plan.category(plan.target) == null || plan.active.any { plan.activeSlot(it) == null })
                        Text("Some categories are unknown. Only the overall count includes those jobs. Make room is unavailable.")
                    if (plan.active.any { !it.metadataKnown && plan.activeSlot(it) == Slot.DOWNLOAD })
                        Text("Active metadata fetches count as downloads and stay protected. You can make room with other eligible transfers. File deletion waits for metadata.")
                    Text("Native automatic limits · observed → predicted. Manual starts may exceed these limits.")
                    plan.counts(plan.freed(choices)).forEach {
                        Text(if (waiting) it.copy(predicted = it.observed).line() else it.line())
                    }
                    if (waiting) Text("No active transfer will be stopped. This download waits in its current position and can start automatically when a slot opens. Stop cancels the wait. An engine restart restores it stopped.")
                    Text("${choices.size} selected of ${plan.active.size} active", Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                    })
                    if (!preview) {
                        Text("Choose any number. Pause and Stop both hold until resumed. Return to queue allows automatic starts until engine restart. It may keep running and frees no guaranteed slot. Restored jobs start stopped.")
                        plan.queueNextBlock()?.let { Text("${plan.queueLabel} unavailable. $it") }
                        if (excluded.isNotEmpty()) {
                            Text("${excluded.size} left out of this selection. Automatic queue rules still apply.")
                            OutlinedButton({ excluded = emptySet() }, touch) { Text("Clear exclusions") }
                        }
                        draft.remainingSlots(choices).forEach { line ->
                            Text(line, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        }
                        draft.suggestHolds(choices)?.let { proposal ->
                            Text("Keep your choices and add the fewest pauses needed. Within the required groups, prefer lower combined traffic and leave checks until last.")
                            OutlinedButton({ choices = proposal }, touch) {
                                Text("Suggest pauses · add ${proposal.size - choices.size}")
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton({ choices = draft.eligible.associate { it.infoHash to Action.HOLD } },
                                touch, enabled = draft.eligible.isNotEmpty()) { Text("Select all eligible for Pause") }
                            val groups = draft.eligible.mapNotNull(plan::category).distinct()
                            if (groups.size > 1) for (group in groups) {
                                val next = draft.addHolds(choices, group)
                                OutlinedButton({ choices = next }, touch, enabled = next != choices) {
                                    Text("Add unselected for Pause · ${group.label}")
                                }
                            }
                            OutlinedButton({ choices = emptyMap() }, touch) { Text("Clear selection") }
                            if (selectedRows.isNotEmpty()) {
                                for (action in Action.entries) {
                                    OutlinedButton({ choices = choices.mapValues { action } }, touch,
                                        enabled = selectedRows.all { available(action, it) }) {
                                        Text("All selected · ${action.label}")
                                    }
                                }
                            }
                        }
                    }
                    OutlinedButton({ finish(null) }, touch) { Text("Cancel") }
                }
                if (waiting && plan.waiters.isNotEmpty()) {
                    item { Text("Already waiting ahead of this download · ${plan.waiters.size}") }
                    items(plan.waiters, key = { it.infoHash }) { row ->
                        Text("${row.name} · Keep waiting\n${row.queueTopics()}")
                    }
                }
                items(if (preview && !waiting) selectedRows else plan.active, key = { it.infoHash }) { row ->
                    val id = row.infoHash
                    val chosen = choices[id]
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.name, Modifier.semantics { heading() })
                        Text("This device · ${row.queueTopics()}")
                        Text("${plan.activeSlot(row)?.label ?: "Other"} · Overall · ${row.progressPpm / 10_000}%")
                        Text("Down ${row.downloadPayloadRateBytesPerSecond} B/s · Up ${row.uploadPayloadRateBytesPerSecond} B/s")
                        if (row.payloadDownloadedBytes > 0) String.format(java.util.Locale.ROOT, "%.2f",
                            row.payloadUploadedBytes.toDouble() / row.payloadDownloadedBytes).let { Text("Ratio · $it",
                                color = RatioDisplay.color(it) ?: androidx.compose.ui.graphics.Color.Unspecified) }
                        if (preview) {
                            Text(if (waiting) "Keep downloading" else requireNotNull(chosen).label)
                            if (chosen == Action.DELETE) Text("Delete ${request.deletionScopes.getValue(id).files.size} files permanently")
                        } else if (id in plan.protected) {
                            Text("Unavailable · " + plan.protectionReason(row))
                        } else if (id in excluded) {
                            OutlinedButton({ excluded = excluded - id }, touch) { Text("Allow changes to ${row.name}") }
                        } else {
                            OutlinedButton({
                                choices = choices - id
                                excluded = excluded + id
                            }, touch) { Text("Leave ${row.name} unchanged") }
                            for (action in Action.entries) {
                                val enabled = available(action, row)
                                OutlinedButton(onClick = {
                                    choices = if (chosen == action) choices - id else choices + (id to action)
                                }, enabled = enabled, modifier = touch.semantics {
                                    selected = chosen == action
                                    contentDescription = "${action.label} · ${row.name} · This device"
                                }) {
                                    Text(if (chosen == action) "Selected · ${action.label}" else action.label)
                                }
                                if (!enabled && action == Action.RETURN)
                                    Text(requireNotNull(plan.returnBlock(row)))
                                if (!enabled && action == Action.DELETE)
                                    Text(request.unavailable[id] ?: "Deletion needs verified exclusive files and stable file identities.")
                            }
                        }
                    }
                }
                if (deleting) {
                    item {
                        Text("Permanent deletion stops seeding and removes the selected transfers and listed files from this device. " +
                            "Each file must have exclusive ownership. Changed or shared files block the request. Cancel sends no changes.")
                    }
                    for (id in deletes.sorted()) {
                        item { Text("Delete files for ${selectedRows.single { it.infoHash == id }.queueTopics()}", Modifier.semantics { heading() }) }
                        val scope = request.deletionScopes.getValue(id)
                        val transfer = selectedRows.single { it.infoHash == id }
                        item {
                            Text("This device · ${transfer.name}")
                            Text("Folder · ${transfer.savePath}")
                            Text("Files · ${scope.files.size} · ${scope.bytes} bytes at review")
                        }
                        items(scope.files) { file ->
                            Text(file.path)
                            Text("${file.bytes} bytes")
                        }
                    }
                }
                item {
                    if (!preview && choices.isNotEmpty() && !plan.approved(choices))
                        Text("Select transfers that free every required slot.")
                    if (!preview && choices.isEmpty() && plan.canQueueNext())
                        OutlinedButton({ waiting = true; preview = true }, touch) { Text(plan.queueLabel) }
                    if (!waiting && choices.isEmpty()) Text("Start anyway may exceed the automatic limits. No changes will be sent to other transfers.")
                    Button(onClick = {
                        when {
                            waiting -> finish(Approval(emptyMap(), emptySet(), false, queueNext = true))
                            !preview -> preview = true
                            deletes.isNotEmpty() && !deleting -> deleting = true
                            deletes.isNotEmpty() -> confirmSensitive("Delete the listed files") {
                                finish(Approval(choices, deletes, choices.isEmpty()))
                            }
                            else -> finish(Approval(choices, deletes, choices.isEmpty()))
                        }
                    }, enabled = choices.isEmpty() || plan.approved(choices), modifier = touch) {
                        Text(when {
                            waiting -> "Confirm ${plan.queueLabel}"
                            deleting -> "Delete listed files, apply changes and start"
                            preview && deletes.isNotEmpty() -> "Review permanent deletion"
                            preview && choices.isEmpty() -> "Start anyway"
                            preview -> "Apply changes and start"
                            choices.isEmpty() -> "Review Start anyway"
                            else -> "Review Make room and start"
                        })
                    }
                    if (preview) OutlinedButton({ preview = false; deleting = false; waiting = false }, touch) { Text("Edit choices") }
                    OutlinedButton({ finish(null) }, touch) { Text("Cancel without changes") }
                }
            }
        }
    }
}

private fun io.github.gamesbyian.chunks.engine.LocalTransferStatus.queueTopics(): String {
    val identity = verifiedV2Identity ?: return infoHash
    return listOfNotNull(identity.v1?.let { "v1 · $it" }, identity.v2?.let { "v2 · $it" }).joinToString("\n")
}

@Composable
private fun PendingCapacityPrompt(request: Request, finish: (Approval?) -> Unit) {
    val pending = requireNotNull(request.pending)
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text("Queue full · Fetch metadata?", Modifier.semantics { heading() },
                        style = MaterialTheme.typography.titleLarge)
                    Text(request.plan.target.name)
                    Text("Requested v1 · ${pending.v1}")
                    pending.proposedV2?.let { Text("Requested v2 · $it") }
                    Text("Folder · ${request.plan.target.savePath}")
                    pending.indices?.let { Text("Requested file numbers · $it") }
                    request.plan.counts().forEach { Text(it.line()) }
                    Text("This lookup can exceed the current limits. No other transfers will change. " +
                        "Payload download can start automatically when metadata arrives if the file, folder and queue checks pass.")
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ finish(null) }, place) { Text("Keep stopped") }
                        Button({ finish(Approval(emptyMap(), emptySet(), overrideLimit = true)) }, place) {
                            Text("Fetch metadata and request Start")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HeldMagnetFilesPrompt(request: Request, finish: (Approval?) -> Unit) {
    val files = requireNotNull(request.heldFiles)
    val target = request.plan.target
    val touch = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Dialog(onDismissRequest = { finish(null) }) {
        Surface(shape = MaterialTheme.shapes.large) {
            LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { SelectTextAction() }
                item {
                    Text("Review magnet files", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text(target.name)
                    Text(target.savePath)
                    target.deferredStartNotice?.let { Text(it) }
                    Text("Current selection · ${files.count { it.wanted }} of ${files.size} files")
                    Text("Keep stopped to change files in Details. Queue limits are checked separately.")
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ finish(null) }, place) { Text("Keep stopped") }
                        Button({ finish(Approval(emptyMap(), emptySet(), false, confirmFiles = true)) }, place) {
                            Text("Continue with current selection")
                        }
                    }
                }
                items(files, key = { it.index }) { file ->
                    Text("${if (file.wanted) "Download" else "Skip"} · ${file.index} · ${file.path}")
                }
            }
        }
    }
}
