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
    Text("Verified v2 or hybrid definition ${index + 1} of ${rows.size}")
    Text(row.originalName)
    row.identity.v1?.let { Text("v1 $it") }
    Text("v2 ${row.identity.v2}")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        if (index > 0) OutlinedButton(onClick = { index-- }, modifier = place) { Text("Previous definition") }
        if (index < rows.lastIndex) OutlinedButton(onClick = { index++ }, modifier = place) { Text("Next definition") }
    }
    if (!review.eligible) {
        Text("An identity could not be confirmed or overlaps another registration. Restore is unavailable.")
        return
    }
    if (row.filePriorities != null) {
        Text("Saved file priorities · ${row.filePriorities.size} files")
        if (review.present && reviewPriorities != null) {
            OutlinedButton(onClick = { reviewPriorities(review) }, enabled = ready, modifier = touch) {
                Text("Check current Local file priorities")
            }
        } else Text("Compare again after adding the definition to review file priorities.")
    }
    if (row.displayAlias != null) {
        Text("Saved display alias · ${row.displayAlias}")
        if (review.present && applyAlias != null) {
            Text("Apply only this name on this device. An existing alias will be kept. Files stay unchanged.")
            OutlinedButton(onClick = { applyAlias(review) }, modifier = touch) { Text("Apply saved display alias") }
        } else Text("Compare again after registering the definition to review the alias separately.")
    }
    if (!expanded) {
        OutlinedButton(onClick = { expanded = true }, modifier = touch) {
            Text(if (review.present) "Review previous stopped restore" else "Review stopped restore")
        }
        return
    }
    Text("This device · ${place.title}\n${place.root.path}")
    Text("Only the original torrent definition is restored. It may contain private tracker addresses and passkeys. " +
        "Historical paths, payload files and settings are excluded. No download or Start is requested.")
    if (!review.present) {
        Text("A durable record is saved before the Add. An interrupted Add is never repeated automatically.")
        OutlinedButton(modifier = touch, onClick = { expanded = false; submit(review, false) }) {
            GlyphLabel(R.drawable.chunks_glyph_restore, "Restore this definition stopped")
        }
    }
    Text("Check an earlier attempt against the current identity and folder without sending another Add.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(modifier = place, onClick = { expanded = false; submit(review, true) }) {
            Text("Check previous restore only")
        }
        OutlinedButton(modifier = place, onClick = { expanded = false }) { Text("Cancel restore review") }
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
        Text("Check all ${group.definitions.size} v2 and hybrid definitions against previous restores " +
            "in ${place.root.path}, including transfers already present. No Add or file changes.")
        OutlinedButton(enabled = ready, modifier = touch, onClick = {
            if (ready) submit(group, true)
        }) { Text("Check previous restores only") }
    }
    if (!group.eligible) return
    var expanded by remember(group) { mutableStateOf(false) }
    if (!expanded) {
        OutlinedButton(enabled = ready, modifier = touch, onClick = { expanded = true }) {
            Text("Review ${group.rows.size} missing v2 and hybrid definitions")
        }
        return
    }
    Text("Restore stopped on this device · ${place.title}\n${place.root.path}")
    for ((index, row) in group.rows.withIndex()) {
        Text("${index + 1}. ${row.originalName}")
        row.identity.v1?.let { Text("v1 · $it") }
        Text("v2 · ${row.identity.v2}")
    }
    Text("These definitions may contain private trackers and passkeys. Choose a folder without existing targets. " +
        "No files, historical paths, settings or Start commands are included.")
    Text("Each transfer is checked separately. If one cannot be confirmed, earlier registrations remain. " +
        "Compare again and check previous restores individually. No automatic retry.")
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(enabled = ready, modifier = place, onClick = {
            if (expanded && ready) {
                expanded = false
                submit(group, false)
            }
        }) { Text("Restore these ${group.rows.size} definitions stopped") }
        OutlinedButton(modifier = place, onClick = { expanded = false }) { Text("Cancel group review") }
    }
}
