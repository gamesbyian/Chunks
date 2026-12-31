package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import io.github.gamesbyian.chunks.Checkbox
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticShare
import io.github.gamesbyian.chunks.rememberInformationClipboard
import io.github.gamesbyian.chunks.exports.shareReviewedPrivateDocument
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.l10n.tr

/** Independent saved entries remain available after leaving or recreating the Create screen. */
@Composable
internal fun SavedPublicSharesPanel(isCurrent: () -> Boolean, suppliedStore: PublicShareCollectionStore? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestCurrent by rememberUpdatedState(isCurrent)
    val store = remember(context.applicationContext, suppliedStore) { suppliedStore ?: PublicShareCollectionStore(context) }
    var expanded by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf<PublicShareCollectionStore.Snapshot?>(null) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var mode by remember { mutableStateOf(ShareCollectionMode.SELECT) }
    var revised by remember { mutableStateOf<PublicShareManifest?>(null) }
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    fun resetReview() {
        selected = emptySet()
        mode = ShareCollectionMode.SELECT
        revised = null
        title = ""
        description = ""
    }
    fun reload() {
        resetReview()
        observed = null
        busy = true
        notice = null
        scope.launch {
            try {
                observed = withContext(Dispatchers.IO) { store.observe() }
                if (observed == null) notice = tr("create.saved_public_shares_panel.saved_entries_could_not_be_verified_restart",
                    "Saved entries could not be verified. Restart Chunks to inspect persisted state.")
            } finally { busy = false }
        }
    }
    fun mutate(snapshot: PublicShareCollectionStore.Snapshot,
               operation: () -> PublicShareCollectionStore.Result) {
        if (!latestCurrent() || observed !== snapshot || !store.current(snapshot)) {
            resetReview()
            notice = tr("common.the_saved_collection_changed_reload_and_review", "The saved collection changed. Reload and review again.")
            return
        }
        busy = true
        notice = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { operation() }
                resetReview()
                // Observe the actual committed revision, never assume the old roster can be edited.
                observed = withContext(Dispatchers.IO) { store.observe() }
                notice = publicShareSaveMessage(result)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                resetReview()
                observed = null
                notice = tr("create.saved_public_shares_panel.the_saved_change_could_not_be_confirmed",
                    "The saved change could not be confirmed. Reload before further actions.")
            } finally { busy = false }
        }
    }

    OutlinedButton(onClick = {
        expanded = !expanded
        if (expanded) reload() else {
            resetReview()
            observed = null
            notice = null
        }
    }, enabled = !busy, modifier = button) {
        Text(if (expanded) tr("create.saved_public_shares_panel.hide_saved_public_shares", "Hide saved public shares") else tr("create.saved_public_shares_panel.manage_saved_public_shares",
            "Manage saved public shares"))
    }
    if (!expanded) return

    Text(tr("create.saved_public_shares_panel.only_entries_you_explicitly_saved_on_this",
        "Only entries you explicitly saved on this device are shown. They are not published and may not be seeding."))
    OutlinedButton(onClick = { reload() }, enabled = !busy, modifier = button) {
        Text(tr("create.saved_public_shares_panel.reload_saved_entries", "Reload saved entries"))
    }
    val snapshot = observed
    if (snapshot != null) {
        Text(tr("create.saved_public_shares_panel.saved_public_entries", "Saved public entries: {entriesCount}", snapshot.entries.size))
        if (snapshot.entries.isEmpty()) Text(tr("create.saved_public_shares_panel.create_and_review_a_public_torrent_to",
            "Create and review a public torrent to save your first entry."))
        val chosen = snapshot.entries.filter { it.shareId in selected }
        val only = chosen.singleOrNull()

        when (mode) {
            ShareCollectionMode.SELECT -> {
                for (entry in snapshot.entries) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = entry.shareId in selected, enabled = !busy, role = Role.Checkbox,
                        onValueChange = { checked ->
                            selected = if (checked) selected + entry.shareId else selected - entry.shareId
                        }
                    ), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox("SavedPublicSharesPanel.1", checked = entry.shareId in selected, onCheckedChange = null)
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(entry.title)
                            Text(entry.shareId)
                        }
                    }
                }
                if (chosen.isNotEmpty()) {
                    OutlinedButton(onClick = { mode = ShareCollectionMode.EXPORT; notice = null },
                        enabled = !busy, modifier = button) {
                        Text(tr("create.saved_public_shares_panel.review_selected_public_entries",
                            "Review selected public entries ({chosenCount})",
                            chosen.size))
                    }
                }
                if (only != null) {
                    ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton(onClick = {
                            title = only.title; description = only.description; revised = null
                            mode = ShareCollectionMode.REVISE; notice = null
                        }, enabled = !busy, modifier = place) { Text(tr("create.saved_public_shares_panel.revise_selected_public_entry",
                            "Revise selected public entry")) }
                        OutlinedButton(onClick = { mode = ShareCollectionMode.REMOVE; notice = null },
                            enabled = !busy, modifier = place) { Text(tr("create.saved_public_shares_panel.review_removal_of_selected_entry",
                                "Review removal of selected entry")) }
                    }
                }
            }
            ShareCollectionMode.EXPORT -> {
                Text(tr("create.saved_public_shares_panel.review_exactly_these_public_entries_for_export",
                    "Review exactly these {chosenCount} public entries for export",
                    chosen.size))
                val clipboard = rememberInformationClipboard(snapshot, sensitive = true) {
                    latestCurrent() && expanded && observed === snapshot &&
                        mode == ShareCollectionMode.EXPORT && store.current(snapshot)
                }
                SelectableInformation(clipboard) {
                    Column { chosen.forEach { SavedPublicEntrySummary(it) } }
                }
                if (only != null) PublicReleaseListingPanel(only, !busy) {
                    latestCurrent() && expanded && observed === snapshot &&
                        mode == ShareCollectionMode.EXPORT && store.current(snapshot)
                }
                val atom = remember(store, snapshot, selected) {
                    AtomDelivery.ReviewedRevision.select(store, snapshot, selected)
                }
                if (atom != null) {
                    val atomCurrent = {
                        latestCurrent() && expanded && observed === snapshot &&
                            mode == ShareCollectionMode.EXPORT && store.current(snapshot)
                    }
                    AtomDeliveryPanel(atom, !busy, atomCurrent)
                    HostedAtomPanel(!busy, atom, current = atomCurrent)
                }
                Text(tr("create.saved_public_shares_panel.this_creates_a_new_read_only_manifest",
                    "This creates a new read-only manifest for Android sharing. Availability and hosting are unverified."))
                for (format in PublicShareExportFormat.entries) {
                    OutlinedButton(onClick = {
                        val ids = selected.toSet()
                        if (!latestCurrent() || !store.current(snapshot) || observed !== snapshot) {
                            resetReview()
                            notice = tr("create.saved_public_shares_panel.the_saved_collection_changed_nothing_was_shared",
                                "The saved collection changed. Nothing was shared. Reload and review again.")
                        } else {
                            busy = true
                            notice = null
                            scope.launch {
                                try {
                                    val handedOff = shareReviewedPrivateDocument(context, format.fileName,
                                        {
                                            if (format == PublicShareExportFormat.ATOM) atom?.currentPayload()?.bytes
                                            else store.reviewedBytes(snapshot, ids, format)
                                        },
                                        reviewStillCurrent = { store.reviewStillCurrent(snapshot) }) { uri ->
                                        check(latestCurrent() && expanded && observed === snapshot &&
                                            mode == ShareCollectionMode.EXPORT && selected == ids && store.current(snapshot))
                                        OwnedDiagnosticShare.openChooser(context, uri, format.mime, format.label)
                                    }
                                    if (handedOff) notice = tr("create.saved_public_shares_panel.selected_feed_file_handed_to_android_no",
                                        "Selected feed file handed to Android. No feed was published.")
                                    else {
                                        resetReview()
                                        notice = tr("create.saved_public_shares_panel.the_saved_review_changed_nothing_was_shared",
                                            "The saved review changed. Nothing was shared.")
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    resetReview()
                                    notice = tr("create.saved_public_shares_panel.android_handoff_could_not_be_confirmed_no",
                                        "Android handoff could not be confirmed. No automatic retry.")
                                } finally { busy = false }
                            }
                        }
                    }, enabled = !busy && chosen.isNotEmpty(), modifier = button) {
                        Text(if (format == PublicShareExportFormat.JSON) tr("create.saved_public_shares_panel.export_selected_public_entries",
                            "Export selected public entries") else tr("create.saved_public_shares_panel.export_selected_atom_feed",
                            "Export selected Atom feed"))
                    }
                }
            }
            ShareCollectionMode.REVISE -> if (only != null) {
                Text(tr("create.saved_public_shares_panel.same_torrent_identity", "Same torrent identity: {shareId}", only.shareId))
                OutlinedTextField(value = title, onValueChange = {
                    revised = null
                    if (it.length <= PublicShareManifest.MAX_TITLE) { title = it; notice = null }
                    else notice = tr("common.public_title_is_limited_to_256_characters", "Public title is limited to 256 characters.")
                }, label = { Text(tr("create.saved_public_shares_panel.revised_public_title", "Revised public title")) }, singleLine = true, enabled = !busy,
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = description, onValueChange = {
                    revised = null
                    if (it.length <= PublicShareManifest.MAX_DESCRIPTION) { description = it; notice = null }
                    else notice = tr("common.public_description_is_limited_to_1_024", "Public description is limited to 1,024 characters.")
                }, label = { Text(tr("create.saved_public_shares_panel.revised_public_description", "Revised public description")) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = {
                    revised = null
                    try { revised = only.revise(title, description, Instant.now()); notice = null }
                    catch (failure: IllegalArgumentException) { notice = failure.message }
                }, enabled = !busy && title.isNotBlank(), modifier = button) { Text(tr("create.saved_public_shares_panel.review_revised_entry",
                    "Review revised entry")) }
                revised?.let { review ->
                    val clipboard = rememberInformationClipboard(review, sensitive = true) {
                        latestCurrent() && observed === snapshot && store.current(snapshot) &&
                            mode == ShareCollectionMode.REVISE && revised === review
                    }
                    SelectableInformation(clipboard) { Column { SavedPublicEntrySummary(review) } }
                    Text(tr("create.saved_public_shares_panel.this_changes_only_the_saved_entry_previously",
                        "This changes only the saved entry. Previously exported files are unchanged."))
                    OutlinedButton(onClick = {
                        mutate(snapshot) {
                            store.revise(snapshot, only.shareId, review) {
                                latestCurrent() && expanded && observed === snapshot &&
                                    mode == ShareCollectionMode.REVISE && revised === review
                            }
                        }
                    }, enabled = !busy, modifier = button) { Text(tr("create.saved_public_shares_panel.save_reviewed_revision",
                        "Save reviewed revision")) }
                }
            }
            ShareCollectionMode.REMOVE -> if (only != null) {
                val clipboard = rememberInformationClipboard(only, sensitive = true) {
                    latestCurrent() && observed === snapshot && store.current(snapshot) &&
                        mode == ShareCollectionMode.REMOVE && selected == setOf(only.shareId)
                }
                SelectableInformation(clipboard) { Column { SavedPublicEntrySummary(only) } }
                Text(tr("create.saved_public_shares_panel.remove_only_this_entry_from_the_saved",
                    "Remove only this entry from the saved collection. This does not stop or remove a torrent, delete shared files or " +
                    "revoke copies already delivered."))
                OutlinedButton(onClick = {
                    mutate(snapshot) {
                        store.remove(snapshot, only.shareId) {
                            latestCurrent() && expanded && observed === snapshot &&
                                mode == ShareCollectionMode.REMOVE && selected == setOf(only.shareId)
                        }
                    }
                }, enabled = !busy, modifier = button) { Text(tr("create.saved_public_shares_panel.remove_reviewed_saved_entry",
                    "Remove reviewed saved entry")) }
            }
        }
        if (mode != ShareCollectionMode.SELECT) {
            OutlinedButton(onClick = { resetReview(); notice = null }, enabled = !busy, modifier = button) {
                Text(tr("create.saved_public_shares_panel.cancel_saved_entry_review", "Cancel saved entry review"))
            }
        }
    }
    notice?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
}

private enum class ShareCollectionMode { SELECT, EXPORT, REVISE, REMOVE }

@Composable
private fun SavedPublicEntrySummary(entry: PublicShareManifest) {
    Text(tr("create.saved_public_shares_panel.title", "Title: {entryTitle}", entry.title))
    Text(tr("create.saved_public_shares_panel.description", "Description: {entryDescription}", entry.description.ifEmpty { "(none)" }))
    Text(tr("common.share_id", "Share ID: {shareId}", entry.shareId))
    Text(tr("common.magnet_2", "Magnet: {magnet}", entry.magnet))
    Text(tr("common.reviewed", "Reviewed: {reviewedAt}", entry.reviewedAt))
    Text(tr("common.public_created_in_chunks_availability_unverified", "Public · Created in Chunks · Availability unverified"))
}
