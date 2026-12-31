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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun TransferAnnotationsSection(scope: String, hash: String, owner: DetailCopyOwner, token: String?) =
    key(scope, hash, owner.generation, token) {
        var open by remember { mutableStateOf(false) }
        OutlinedButton(onClick = { if (owner.current()) open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (open) tr("transfer_annotations_section.hide_private_annotations", "Hide private annotations") else tr("transfer_annotations_section.private_annotations", "Private annotations…"))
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
        perform(tr("transfer_annotations_section.the_annotation_change_could_not_be_confirmed",
            "The annotation change could not be confirmed. Review the current saved values.")) {
            try {
                val (status, observed) = withContext(Dispatchers.IO) {
                    store.saveAnnotations(scope, hash, shown, proposed, ::current)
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
                Text(tr("transfer_annotations_section.saved_annotations_are_unavailable", "Saved annotations are unavailable."))
                AnnotationAction(tr("transfer_annotations_section.reload_annotations", "Reload annotations"), !busy) { reload++ }
            }
            observed == null -> Text(tr("transfer_annotations_section.reading_saved_annotations", "Reading saved annotations…"))
            observed.writeUnverified -> {
                Text(tr("transfer_annotations_section.the_annotation_change_is_awaiting_verification",
                    "The annotation change is awaiting verification."))
                AnnotationAction(tr("transfer_annotations_section.confirm_observed_annotations", "Confirm observed annotations"), !busy) { save(observed.values, observed.values) }
                AnnotationAction(tr("transfer_annotations_section.reload_annotations", "Reload annotations"), !busy) { reload++ }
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
                        else notice = tr("transfer_annotations_section.use_a_different_annotation_name", "Use a different annotation name.")
                    }
                    removeIndex != null -> {
                        Text(tr("transfer_annotations_section.remove_from_the_saved_annotations",
                            "Remove {shownName} from the saved annotations?",
                            shown[removeIndex].name))
                        LocalTransferConfirmationActions(
                            confirmLabel = tr("transfer_annotations_section.remove_annotation", "Remove annotation"), cancelLabel = tr("common.cancel", "Cancel"), enabled = !busy,
                            onConfirm = { save(shown, shown.filterIndexed { index, _ -> index != removeIndex }) },
                            onCancel = { removal = null }
                        )
                    }
                    export != null -> {
                        val clipboard = rememberInformationClipboard(owner.generation to export.second, sensitive = true) {
                            current() && TransferNotesStore.exportRevision.value == export.second && review == export
                        }
                        SelectableInformation(clipboard) { Text(export.first) }
                        AnnotationAction(tr("transfer_annotations_section.copy_annotation_json", "Copy annotation JSON"), !busy) { clipboard.copy(export.first) }
                        AnnotationAction(tr("transfer_annotations_section.choose_app_to_share_annotations",
                            "Choose app to share annotations"), !busy) {
                            perform(tr("transfer_annotations_section.the_annotations_or_permission_changed_review_them",
                                "The annotations or permission changed. Review them again.")) {
                                fun sameReview() = store.annotationReviewStillCurrent(scope, hash, shown, export.second)
                                shareReviewedPrivateDocument(context, "transfer-annotations.json",
                                    { export.first.takeIf { sameReview() }?.toByteArray(Charsets.UTF_8) },
                                    reviewStillCurrent = ::sameReview,
                                    mayHandoff = { current() && TransferNotesStore.exportRevision.value == export.second }) { uri ->
                                    OwnedDiagnosticShare.openChooser(context, uri, "application/json", tr("transfer_annotations_section.transfer_annotations",
                                        "transfer annotations"))
                                }
                            }
                        }
                        AnnotationAction(tr("transfer_annotations_section.done_reviewing_export", "Done reviewing export"), !busy) { review = null }
                    }
                    else -> {
                        if (shown.isEmpty()) {
                            Text(tr("transfer_annotations_section.no_private_annotations", "No private annotations"))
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
                                AnnotationAction(tr("transfer_annotations_section.edit", "Edit {rowName}", row.name), !busy) {
                                    draft = AnnotationDraft(index, row.name, row.type, row.value)
                                }
                                AnnotationAction(tr("transfer_annotations_section.remove", "Remove {rowName}…", row.name), !busy) { removal = index }
                            }
                        }
                        if (shown.size < TransferAnnotation.MAX_ROWS) AnnotationAction(tr("transfer_annotations_section.add_annotation",
                            "Add annotation"), !busy) {
                            draft = AnnotationDraft()
                        }
                        AnnotationAction(if (allowed) tr("transfer_annotations_section.turn_off_annotation_export_for_this_client",
                            "Turn off annotation export for this client")
                            else tr("transfer_annotations_section.allow_annotation_export_for_this_client",
                                "Allow annotation export for this client"), !busy) {
                            val requested = !allowed
                            perform(tr("transfer_annotations_section.annotation_export_permission_could_not_be_confirmed",
                                "Annotation export permission could not be confirmed.")) {
                                val verified = withContext(Dispatchers.IO) {
                                    current() && store.setAnnotationExportAllowed(scope, requested)
                                }
                                allowed = verified && requested
                                verified
                            }
                        }
                        if (allowed && shown.isNotEmpty()) AnnotationAction(tr("transfer_annotations_section.review_annotation_export",
                            "Review annotation export…"), !busy) {
                            perform(tr("transfer_annotations_section.the_saved_annotations_or_export_permission_changed",
                                "The saved annotations or export permission changed.")) {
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
        label = { Text(tr("transfer_annotations_section.annotation_name", "Annotation name")) }, singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth())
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
        }, enabled = enabled, label = { Text(if (draft.value == "true") tr("common.yes", "Yes") else tr("common.no", "No")) },
            modifier = Modifier.heightIn(min = 48.dp))
    } else OutlinedTextField(draft.value,
        { if (it.length <= TransferAnnotation.MAX_VALUE) edit(draft.copy(value = it)) },
        label = { Text(if (draft.type == AnnotationType.DATE) tr("transfer_annotations_section.date_yyyy_mm_dd", "Date (YYYY-MM-DD)") else tr("transfer_annotations_section.annotation_value",
            "Annotation value")) },
        singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth()
    )
    val candidate = TransferAnnotation.draft(draft.name, draft.type, draft.value)
    AnnotationAction(tr("transfer_annotations_section.save_annotation", "Save annotation"), enabled && candidate != null) { candidate?.let(save) }
    AnnotationAction(tr("common.cancel_edit", "Cancel edit"), enabled, onCancel)
}

@Composable
private fun AnnotationAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
}
