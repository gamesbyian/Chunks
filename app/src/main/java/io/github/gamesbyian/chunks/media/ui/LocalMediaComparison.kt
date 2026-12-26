package io.github.gamesbyian.chunks.media.ui

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.DetailCopyOwner
import io.github.gamesbyian.chunks.LocalCompletedMediaFiles
import io.github.gamesbyian.chunks.SelectableInformation
import io.github.gamesbyian.chunks.media.MediaFileHint
import io.github.gamesbyian.chunks.media.inspection.MediaTechnicalInfo
import io.github.gamesbyian.chunks.media.inspection.MediaTrackInspector
import io.github.gamesbyian.chunks.rememberInformationClipboard
import kotlinx.coroutines.launch

/** A bounded foreground comparison of two files from the already reviewed Local inventory. */
@Composable
internal fun LocalMediaComparison(
    source: LocalCompletedMediaFiles, options: List<MediaFileHint>, owner: DetailCopyOwner?, readAllowed: () -> Boolean
) {
    val scope = rememberCoroutineScope()
    var page by remember(source) { mutableStateOf(0) }
    var selected by remember(source) { mutableStateOf(emptyList<MediaFileHint>()) }
    var running by remember(source) { mutableStateOf(false) }
    var observed by remember(source) { mutableStateOf<List<Pair<MediaFileHint, MediaTechnicalInfo?>>?>(null) }
    val comparison = observed
    val action = Modifier.heightIn(min = 48.dp)
    if (comparison == null) {
        Text("Choose two completed files. Chunks reads their container headers on this device.")
        Text("${selected.size} of 2 files selected", modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        MediaFileChoices(options, page, onPage = { page = it }, labelFor = { file ->
            if (file in selected) "Remove from comparison · ${file.path}" else "Add to comparison · ${file.path}"
        },
            canChoose = { !running && readAllowed() && (it in selected || selected.size < 2) }) { file ->
            if (!running && readAllowed()) {
                if (file in selected) selected = selected - file
                else if (selected.size < 2) selected = selected + file
            }
        }
        OutlinedButton(onClick = {
            if (!readAllowed() || running || selected.size != 2) return@OutlinedButton
            val reviewed = selected
            running = true
            scope.launch {
                try {
                    val readback = reviewed.map { file -> file to inspectReviewedMedia(readAllowed) { source.open(file) } }
                    if (readAllowed() && selected == reviewed) observed = readback
                } finally {
                    running = false
                }
            }
        }, enabled = !running && selected.size == 2 && readAllowed(), modifier = action) {
            Text(if (running) "Reading the two files…" else "Read both file headers")
        }
    } else {
        val report = remember(comparison) { comparisonReport(comparison) }
        if (owner == null) Text(report)
        else {
            val clipboard = rememberInformationClipboard(owner.generation to report, sensitive = true) {
                readAllowed() && owner.current() && observed === comparison
            }
            SelectableInformation(clipboard) {
                Text(report, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = action) { Text("Copy media comparison") }
        }
        OutlinedButton(onClick = { observed = null }, modifier = action) { Text("Change compared files") }
    }
}

private fun comparisonReport(results: List<Pair<MediaFileHint, MediaTechnicalInfo?>>): String = buildList {
    add("Local media comparison")
    results.forEach { (file, info) ->
        add("")
        add(file.path)
        file.sizeBytes?.let { add("File length · $it bytes") }
        if (info == null) add("Technical media details unavailable")
        else {
            add("Container · ${info.container}")
            info.durationMs?.let { add("Header duration · $it ms") }
            val shown = info.tracks.take(MAX_REPORT_TRACKS)
            add(MediaTrackInspector.summary(info.copy(tracks = shown)))
            if (shown.size < info.tracks.size) add("First ${shown.size} of ${info.tracks.size} tracks summarized")
            if (info.partial) add("Partial header reading")
        }
    }
}.joinToString("\n")
