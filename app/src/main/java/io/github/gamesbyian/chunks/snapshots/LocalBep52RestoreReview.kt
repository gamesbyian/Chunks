package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.ResponsiveActionGroup
import io.github.gamesbyian.chunks.GlyphLabel
import io.github.gamesbyian.chunks.R
import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.LocalDownloadPlace
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalBep52RestoreReview(
    archive: SnapshotManifestV1.Verified,
    observed: List<SnapshotRestorePreviewV1.LocalObservation>,
    generation: Long,
    place: LocalDownloadPlace,
    submit: (LocalBep52Restore.Review, Boolean) -> Unit,
    applyAlias: ((LocalBep52Restore.Review) -> Unit)? = null,
    ready: Boolean = true,
    reviewPriorities: ((LocalBep52Restore.Review) -> Unit)? = null
) {
    val rows = archive.manifest.bep52.filter { it.hasDefinition }
    if (rows.isEmpty()) return
    var index by remember(archive) { mutableIntStateOf(0) }
    val row = rows[index]
    val review = remember(archive, observed, generation, row, place) {
        LocalBep52Restore.Review(archive, row, observed.toList(), generation)
    }
    var expanded by remember(review) { mutableStateOf(false) }
    val touch = Modifier.heightIn(min = 48.dp)
    Text(tr("snapshots.local_bep52_restore_review.verified_v2_or_hybrid_definition_of",
        "Verified v2 or hybrid definition {index} of {rowsCount}",
        index + 1, rows.size))
    Text(row.originalName)
    row.identity.v1?.let { Text(tr("common.v1_4", "v1 {value}", it)) }
    Text(tr("common.v2_2", "v2 {v2}", row.identity.v2))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (index > 0) OutlinedButton(onClick = { index-- }, modifier = place) { Text(tr("snapshots.local_bep52_restore_review.previous_definition",
            "Previous definition")) }
        if (index < rows.lastIndex) OutlinedButton(onClick = { index++ }, modifier = place) { Text(tr("snapshots.local_bep52_restore_review.next_definition",
            "Next definition")) }
    }
    if (!review.eligible) {
        Text(tr("snapshots.local_bep52_restore_review.an_identity_could_not_be_confirmed_or",
            "An identity could not be confirmed or overlaps another registration. Restore is unavailable."))
        return
    }
    if (row.filePriorities != null) {
        Text(tr("snapshots.local_bep52_restore_review.saved_file_priorities_files",
            "Saved file priorities · {filePrioritiesCount} files",
            row.filePriorities.size))
        if (review.present && reviewPriorities != null) {
            OutlinedButton(onClick = { reviewPriorities(review) }, enabled = ready, modifier = touch) {
                Text(tr("snapshots.local_bep52_restore_review.check_current_local_file_priorities", "Check current Local file priorities"))
            }
        } else Text(tr("snapshots.local_bep52_restore_review.compare_again_after_adding_the_definition_to",
            "Compare again after adding the definition to review file priorities."))
    }
    if (row.displayAlias != null) {
        Text(tr("snapshots.local_bep52_restore_review.saved_display_alias", "Saved display alias · {displayAlias}", row.displayAlias))
        if (review.present && applyAlias != null) {
            Text(tr("snapshots.local_bep52_restore_review.apply_only_this_name_on_this_device",
                "Apply only this name on this device. An existing alias will be kept. Files stay unchanged."))
            OutlinedButton(onClick = { applyAlias(review) }, modifier = touch) { Text(tr("snapshots.local_bep52_restore_review.apply_saved_display_alias",
                "Apply saved display alias")) }
        } else Text(tr("snapshots.local_bep52_restore_review.compare_again_after_registering_the_definition_to",
            "Compare again after registering the definition to review the alias separately."))
    }
    if (!expanded) {
        OutlinedButton(onClick = { expanded = true }, modifier = touch) {
            Text(if (review.present) tr("snapshots.local_bep52_restore_review.review_previous_stopped_restore",
                "Review previous stopped restore") else tr("snapshots.local_bep52_restore_review.review_stopped_restore",
                "Review stopped restore"))
        }
        return
    }
    Text(tr("snapshots.local_bep52_restore_review.this_device", "This device · {placeTitle}\n{path}", place.title, place.root.path))
    Text(tr("snapshots.local_bep52_restore_review.only_the_original_torrent_definition_is_restored",
        "Only the original torrent definition is restored. It may contain private tracker addresses and passkeys. Historical paths, " +
        "payload files and settings are excluded. No download or Start is requested."))
    if (!review.present) {
        Text(tr("snapshots.local_bep52_restore_review.a_durable_record_is_saved_before_the",
            "A durable record is saved before the Add. An interrupted Add is never repeated automatically."))
        OutlinedButton(modifier = touch, onClick = { expanded = false; submit(review, false) }) {
            GlyphLabel(R.drawable.chunks_glyph_restore, tr("snapshots.local_bep52_restore_review.restore_this_definition_stopped",
                "Restore this definition stopped"))
        }
    }
    Text(tr("snapshots.local_bep52_restore_review.check_an_earlier_attempt_against_the_current",
        "Check an earlier attempt against the current identity and folder without sending another Add."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(modifier = place, onClick = { expanded = false; submit(review, true) }) {
            Text(tr("snapshots.local_bep52_restore_review.check_previous_restore_only", "Check previous restore only"))
        }
        OutlinedButton(modifier = place, onClick = { expanded = false }) { Text(tr("snapshots.local_bep52_restore_review.cancel_restore_review",
            "Cancel restore review")) }
    }
}

@Composable
internal fun LocalBep52GroupReview(
    archive: SnapshotManifestV1.Verified,
    observed: List<SnapshotRestorePreviewV1.LocalObservation>,
    generation: Long,
    place: LocalDownloadPlace,
    ready: Boolean,
    submit: (LocalBep52Restore.Group, Boolean) -> Unit
) {
    val group = remember(archive, observed, generation, place) {
        LocalBep52Restore.Group(archive, observed, generation)
    }
    val touch = Modifier.heightIn(min = 48.dp)
    if (group.canInspect) {
        Text(tr("snapshots.local_bep52_restore_review.check_all_v2_and_hybrid_definitions_against",
            "Check all {definitionsCount} v2 and hybrid definitions against previous restores in {path}, including transfers already " +
            "present. No Add or file changes.",
            group.definitions.size, place.root.path))
        OutlinedButton(enabled = ready, modifier = touch, onClick = {
            if (ready) submit(group, true)
        }) { Text(tr("snapshots.local_bep52_restore_review.check_previous_restores_only", "Check previous restores only")) }
    }
    if (!group.eligible) return
    var expanded by remember(group) { mutableStateOf(false) }
    if (!expanded) {
        OutlinedButton(enabled = ready, modifier = touch, onClick = { expanded = true }) {
            Text(tr("snapshots.local_bep52_restore_review.review_missing_v2_and_hybrid_definitions",
                "Review {rowsCount} missing v2 and hybrid definitions",
                group.rows.size))
        }
        return
    }
    Text(tr("snapshots.local_bep52_restore_review.restore_stopped_on_this_device",
        "Restore stopped on this device · {placeTitle}\n{path}",
        place.title, place.root.path))
    for ((index, row) in group.rows.withIndex()) {
        Text("${index + 1}. ${row.originalName}")
        row.identity.v1?.let { Text(tr("common.v1", "v1 · {value}", it)) }
        Text(tr("common.v2", "v2 · {v2}", row.identity.v2))
    }
    Text(tr("snapshots.local_bep52_restore_review.these_definitions_may_contain_private_trackers_and",
        "These definitions may contain private trackers and passkeys. Choose a folder without existing targets. No files, historical " +
        "paths, settings or Start commands are included."))
    Text(tr("snapshots.local_bep52_restore_review.each_transfer_is_checked_separately_if_one",
        "Each transfer is checked separately. If one cannot be confirmed, earlier registrations remain. Compare again and check " +
        "previous restores individually. No automatic retry."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = ready, modifier = place, onClick = {
            if (expanded && ready) {
                expanded = false
                submit(group, false)
            }
        }) { Text(tr("snapshots.local_bep52_restore_review.restore_these_definitions_stopped",
            "Restore these {rowsCount} definitions stopped",
            group.rows.size)) }
        OutlinedButton(modifier = place, onClick = { expanded = false }) { Text(tr("snapshots.local_bep52_restore_review.cancel_group_review",
            "Cancel group review")) }
    }
}
