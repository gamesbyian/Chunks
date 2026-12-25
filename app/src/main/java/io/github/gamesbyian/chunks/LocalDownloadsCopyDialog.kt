package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.Units

/** The review before several finished files are copied to Downloads: which files, and what each will be called. */
internal object LocalDownloadsCopyDialog {
    const val RESULTS_SHOWN = 20
    private const val FILES_SHOWN = 50

    /** Everything that fits one copy, or nothing yet when there is more than that to choose from. */
    fun initiallySkipped(names: Map<String, String>): Set<String> =
        if (names.size <= LocalMultiLibraryMediaStoreCopy.MAX_FILES) emptySet() else names.keys

    @Composable
    fun Dialog(source: LocalLibraryCopySource, targets: Map<String, String>, dismiss: () -> Unit,
               confirm: (Set<String>, Boolean) -> Unit) {
        var skipped by remember(source) { mutableStateOf(initiallySkipped(targets)) }
        var find by remember(source) { mutableStateOf("") }
        val shownSkipped = skipped
        val chosen = remember(source, shownSkipped) { source.files.filter { it.outputPath in targets && it.outputPath !in shownSkipped } }
        val other = remember(source) { source.files.filter { it.outputPath !in targets }.map { it.outputPath } }
        val proposed = remember(source, chosen) {
            if (!source.allWanted) null else LocalMultiLibraryMediaStoreCopy.plexNames(source.sourceRoot.name,
                chosen.map { it.outputPath }, source.files.map { it.outputPath })
        }
        var plex by remember(source, shownSkipped) { mutableStateOf(false) }
        val shownPlex = plex
        val names = remember(source, find) { DeliveryFileFinder.matchingPaths(targets.keys.toList(), find) }
        ReviewableAlertDialog(
            onDismissRequest = dismiss,
            title = { Text("Keep both or skip files") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Checked files get unique names in Downloads/Chunks Exports. Uncheck a file to skip it. Existing files stay unchanged.")
                    if (source.files.any { '/' in it.outputPath }) {
                        Text("All copies go into one folder. Subfolders are omitted. Review each source path and proposed name below.")
                    }
                    Text("${chosen.size} of ${targets.size} files · ${Units.bytes(chosen.sumOf { it.sizeBytes })}")
                    if (chosen.size > LocalMultiLibraryMediaStoreCopy.MAX_FILES)
                        Text("Choose up to ${LocalMultiLibraryMediaStoreCopy.MAX_FILES} files at a time.")
                    if (proposed != null) {
                        Text("Subtitle tags such as .en and .eng.forced follow the shared suffix.")
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(shownPlex, role = Role.Checkbox) { plex = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = shownPlex, onCheckedChange = null)
                            Text("Use Plex names and a shared unique suffix for matching videos and subtitles")
                        }
                    }
                    DeliveryFileFinder.Field(targets.size, find, true) { find = it }
                    if (DeliveryFileFinder.offered(targets.size)) Row {
                        OutlinedButton({ skipped = skipped - names.toSet() }, Modifier.heightIn(min = 48.dp)) { Text("Include ${names.size}") }
                        OutlinedButton({ skipped = skipped + names }, Modifier.padding(start = 8.dp).heightIn(min = 48.dp)) { Text("Skip ${names.size}") }
                    }
                    names.take(FILES_SHOWN).forEach { name ->
                        val include = name !in shownSkipped
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(include, role = Role.Checkbox) { checked ->
                                skipped = if (checked) skipped - name else skipped + name
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = include, onCheckedChange = null)
                            val target = targets.getValue(name)
                            val label = if (shownPlex && include) "$name\nCopy as ${proposed?.get(name)} with the shared suffix"
                                else if (target != name) "$name\nCopy as $target with a unique suffix" else name
                            Text(label, Modifier.padding(start = 8.dp))
                        }
                    }
                    if (names.size > FILES_SHOWN) Text("${FILES_SHOWN} of ${names.size} files shown. Type part of a name to find another.")
                    if (other.isNotEmpty()) {
                        Text("Not copied · ${other.size}. They are empty, or two would get the same name.")
                        other.take(RESULTS_SHOWN).forEach { Text(it, Modifier.padding(start = 8.dp)) }
                        if (other.size > RESULTS_SHOWN) Text("${other.size - RESULTS_SHOWN} more.", Modifier.padding(start = 8.dp))
                    }
                }
            },
            confirmButton = {
                OutlinedButton(onClick = {
                    if (skipped == shownSkipped && plex == shownPlex) confirm(shownSkipped, shownPlex)
                }, enabled = chosen.size in 1..LocalMultiLibraryMediaStoreCopy.MAX_FILES, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Copy selected (${chosen.size})")
                }
            },
            dismissButton = { OutlinedButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel") } }
        )
    }
}
