package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TransferAnnotationsSection(scope: String, hash: String, owner: DetailCopyOwner, token: String?) =
    key(scope, hash, owner.generation, token) {
        var open by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { if (owner.current()) open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) "Hide private annotations" else "Private annotations…")
        }
        if (open) TransferAnnotationEditor(scope, hash, owner, token)
    }

private data class AnnotationDraft(
    val index: Int? = null, val name: String = "", val type: AnnotationType = AnnotationType.TEXT,
    val value: String = ""
)

@Composable
private fun TransferAnnotationEditor(scope: String, hash: String, owner: DetailCopyOwner, token: String?) {
    val context = LocalContext.current
    val store = remember(context) { TransferNotesStore(context) }
    val latestOwner by rememberUpdatedState(owner)
    val work = rememberCoroutineScope()
    val revision by TransferNotesStore.exportRevision.collectAsState()
    var saved by remember { mutableStateOf<TransferNotesStore.Annotations?>(null) }
    var allowed by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<AnnotationDraft?>(null) }
    var removal by remember { mutableStateOf<Int?>(null) }
    var review by remember { mutableStateOf<Pair<String, Long>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var unavailable by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    fun current() = latestOwner.generation == owner.generation && latestOwner.current()

    LaunchedEffect(reload) {
        draft = null
        removal = null
        review = null
        unavailable = false
        saved = null
        try {
            val observed = withContext(Dispatchers.IO) { store.readAnnotations(scope, hash) }
            if (current()) saved = observed
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            unavailable = true
        }
    }
    LaunchedEffect(revision, reload) {
        if (review?.second != revision) review = null
        allowed = false
        val permission = withContext(Dispatchers.IO) {
            try {
                store.annotationExportAllowed(scope)
            } catch (_: ClassCastException) {
                false
            }
        }
        if (current() && TransferNotesStore.exportRevision.value == revision) allowed = permission
    }

    fun perform(message: String, action: suspend () -> Boolean) {
        if (busy || !current()) return
        busy = true
        notice = null
        work.launch {
            try {
                notice = if (action()) null else message
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                notice = message
            } finally {
                busy = false
            }
        }
    }

    fun save(shown: List<TransferAnnotation>, proposed: List<TransferAnnotation>) {
        perform("The annotation change could not be confirmed. Review the current saved values.") {
            try {
                val (status, observed) = withContext(Dispatchers.IO) {
                    val result = store.saveAnnotations(scope, hash, shown, proposed, ::current)
                    result to store.readAnnotations(scope, hash)
                }
                if (!current()) return@perform false
                saved = observed
                draft = null
                removal = null
                status == TransferNotesStore.SaveStatus.VERIFIED
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                unavailable = true
                false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val observed = saved
        when {
            unavailable -> {
                Text("Saved annotations are unavailable.")
                AnnotationAction("Reload annotations", !busy) { reload++ }
            }
            observed == null -> Text("Reading saved annotations…")
            observed.writeUnverified -> {
                Text("The annotation change is awaiting verification.")
                AnnotationAction("Confirm observed annotations", !busy) { save(observed.values, observed.values) }
                AnnotationAction("Reload annotations", !busy) { reload++ }
            }
            else -> {
                val shown = observed.values
                val editing = draft
                val removeIndex = removal
                val export = review?.takeIf { it.second == revision }
                when {
                    editing != null -> AnnotationFields(editing, !busy, { draft = it }, onCancel = { draft = null }) { candidate ->
                        val next = shown.toMutableList()
                        if (editing.index == null) next.add(candidate) else next[editing.index] = candidate
                        if (TransferAnnotation.accepts(next)) save(shown, next)
                        else notice = "Use a different annotation name."
                    }
                    removeIndex != null -> {
                        Text("Remove ${shown[removeIndex].name} from the saved annotations?")
                        LocalTransferConfirmationActions(
                            confirmLabel = "Remove annotation", cancelLabel = "Cancel", enabled = !busy,
                            onConfirm = { save(shown, shown.filterIndexed { index, _ -> index != removeIndex }) },
                            onCancel = { removal = null }
                        )
                    }
                    export != null -> {
                        val clipboard = rememberInformationClipboard(owner.generation to export.second, sensitive = true) {
                            current() && TransferNotesStore.exportRevision.value == export.second && review == export
                        }
                        SelectableInformation(clipboard) { Text(export.first) }
                        AnnotationAction("Copy annotation JSON", !busy) { clipboard.copy(export.first) }
                        AnnotationAction("Choose app to share annotations", !busy) {
                            perform("The annotations or permission changed. Review them again.") {
                                fun sameReview() = store.annotationReviewStillCurrent(scope, hash, shown, export.second)
                                shareReviewedPrivateDocument(context, "transfer-annotations.json",
                                    { export.first.takeIf { sameReview() }?.toByteArray(Charsets.UTF_8) },
                                    reviewStillCurrent = ::sameReview) { uri ->
                                    if (!current() || TransferNotesStore.exportRevision.value != export.second)
                                        throw IOException("Annotation review expired")
                                    OwnedDiagnosticShare.openChooser(context, uri, "application/json", "transfer annotations")
                                }
                            }
                        }
                        AnnotationAction("Done reviewing export", !busy) { review = null }
                    }
                    else -> {
                        if (shown.isEmpty()) {
                            Text("No private annotations")
                            if (!busy && scope == TransferCollectionStore.LOCAL_ENGINE_SCOPE && !token.isNullOrBlank()) {
                                EarlierLocalRecordReview(hash, token, owner, "annotations", store::earlierAnnotations,
                                    store::copyEarlierAnnotations, { reload++ }) { earlier ->
                                    for (row in earlier.rows) Text("${row.name} · ${row.type.label} · ${row.displayValue}")
                                }
                            }
                        }
                        shown.forEachIndexed { index, row ->
                            Text(row.name, style = MaterialTheme.typography.titleSmall)
                            Text("${row.type.label} · ${row.displayValue}")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                AnnotationAction("Edit ${row.name}", !busy) {
                                    draft = AnnotationDraft(index, row.name, row.type, row.value)
                                }
                                AnnotationAction("Remove ${row.name}…", !busy) { removal = index }
                            }
                        }
                        if (shown.size < TransferAnnotation.MAX_ROWS) AnnotationAction("Add annotation", !busy) {
                            draft = AnnotationDraft()
                        }
                        AnnotationAction(if (allowed) "Turn off annotation export for this client"
                            else "Allow annotation export for this client", !busy) {
                            val requested = !allowed
                            perform("Annotation export permission could not be confirmed.") {
                                val verified = withContext(Dispatchers.IO) {
                                    current() && store.setAnnotationExportAllowed(scope, requested)
                                }
                                allowed = verified && requested
                                verified
                            }
                        }
                        if (allowed && shown.isNotEmpty()) AnnotationAction("Review annotation export…", !busy) {
                            perform("The saved annotations or export permission changed.") {
                                val confirmed = withContext(Dispatchers.IO) { store.reviewedAnnotations(scope, hash, shown) }
                                if (!current() || confirmed == null) false
                                else { review = confirmed; true }
                            }
                        }
                    }
                }
            }
        }
        notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

@Composable
private fun AnnotationFields(
    draft: AnnotationDraft, enabled: Boolean, edit: (AnnotationDraft) -> Unit, onCancel: () -> Unit,
    save: (TransferAnnotation) -> Unit
) {
    OutlinedTextField(draft.name, { if (it.length <= TransferAnnotation.MAX_NAME) edit(draft.copy(name = it)) },
        label = { Text("Annotation name") }, singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth())
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AnnotationType.entries.forEach { type ->
            FilterChip(selected = type == draft.type, onClick = {
                if (type != draft.type) edit(draft.copy(type = type, value = if (type == AnnotationType.FLAG) "false" else ""))
            }, enabled = enabled, label = { Text(type.label) }, modifier = Modifier.heightIn(min = 48.dp))
        }
    }
    if (draft.type == AnnotationType.FLAG) {
        FilterChip(selected = draft.value == "true", onClick = {
            edit(draft.copy(value = (draft.value != "true").toString()))
        }, enabled = enabled, label = { Text(if (draft.value == "true") "Yes" else "No") },
            modifier = Modifier.heightIn(min = 48.dp))
    } else OutlinedTextField(draft.value,
        { if (it.length <= TransferAnnotation.MAX_VALUE) edit(draft.copy(value = it)) },
        label = { Text(if (draft.type == AnnotationType.DATE) "Date (YYYY-MM-DD)" else "Annotation value") },
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth()
    )
    val candidate = TransferAnnotation.draft(draft.name, draft.type, draft.value)
    AnnotationAction("Save annotation", enabled && candidate != null) { candidate?.let(save) }
    AnnotationAction("Cancel edit", enabled, onCancel)
}

@Composable
private fun AnnotationAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
}
