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
import io.github.gamesbyian.chunks.l10n.tr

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
        Text(tr("ui.local_media_comparison.choose_two_completed_files_chunks_reads_their",
            "Choose two completed files. Chunks reads their container headers on this device."))
        Text(tr("ui.local_media_comparison.of_2_files_selected", "{selectedCount} of 2 files selected", selected.size), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        MediaFileChoices(options, page, onPage = { page = it }, labelFor = { file ->
            if (file in selected) tr("ui.local_media_comparison.remove_from_comparison", "Remove from comparison · {path}", file.path) else tr("ui.local_media_comparison.add_to_comparison",
                "Add to comparison · {path}",
                file.path)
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
            Text(if (running) tr("ui.local_media_comparison.reading_the_two_files", "Reading the two files…") else tr("ui.local_media_comparison.read_both_file_headers", "Read both file headers"))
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
            OutlinedButton(onClick = { clipboard.copy(report) }, modifier = action) { Text(tr("ui.local_media_comparison.copy_media_comparison",
                "Copy media comparison")) }
        }
        OutlinedButton(onClick = { observed = null }, modifier = action) { Text(tr("ui.local_media_comparison.change_compared_files",
            "Change compared files")) }
    }
}

private fun comparisonReport(results: List<Pair<MediaFileHint, MediaTechnicalInfo?>>): String = buildList {
    add(tr("ui.local_media_comparison.local_media_comparison", "Local media comparison"))
    results.forEach { (file, info) ->
        add("")
        add(file.path)
        file.sizeBytes?.let { add(tr("ui.local_media_comparison.file_length_bytes", "File length · {value} bytes", it)) }
        if (info == null) add(tr("ui.local_media_comparison.technical_media_details_unavailable", "Technical media details unavailable"))
        else {
            add("Container · ${info.container}")
            info.durationMs?.let { add(tr("ui.local_media_comparison.header_duration_ms", "Header duration · {value} ms", it)) }
            val shown = info.tracks.take(MAX_REPORT_TRACKS)
            add(MediaTrackInspector.summary(info.copy(tracks = shown)))
            if (shown.size < info.tracks.size) add(tr("ui.local_media_comparison.first_of_tracks_summarized",
                "First {shownCount} of {tracksCount} tracks summarized",
                shown.size, info.tracks.size))
            if (info.partial) add(tr("ui.local_media_comparison.partial_header_reading", "Partial header reading"))
        }
    }
}.joinToString("\n")
