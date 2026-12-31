package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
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
import io.github.gamesbyian.chunks.l10n.tr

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
            if (!source.allWanted) null else LocalMultiLibraryMediaStoreCopy.plexTargets(source.sourceRoot.name,
                chosen.map { it.outputPath }, source.files.map { it.outputPath })
        }
        var plex by remember(source, shownSkipped) { mutableStateOf(false) }
        val shownPlex = plex
        val names = remember(source, find) { DeliveryFileFinder.matchingPaths(targets.keys.toList(), find) }
        ReviewableAlertDialog(
            onDismissRequest = dismiss,
            title = { Text(tr("local_downloads_copy_dialog.keep_both_or_skip_files", "Keep both or skip files")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr("local_downloads_copy_dialog.checked_files_get_unique_names_in_downloads",
                        "Checked files get unique names in Downloads/Chunks Exports. Uncheck a file to skip it. Existing files stay " +
                        "unchanged."))
                    if (source.files.any { '/' in it.outputPath }) {
                        Text(tr("local_downloads_copy_dialog.all_copies_go_into_one_folder_subfolders",
                            "All copies go into one folder. Subfolders are omitted. Review each source path and proposed name below."))
                    }
                    Text(tr("local_downloads_copy_dialog.of_files",
                        "{chosenCount} of {targetsCount} files · {sumOf}",
                        chosen.size, targets.size, Units.bytes(chosen.sumOf { it.sizeBytes })))
                    if (chosen.size > LocalMultiLibraryMediaStoreCopy.MAX_FILES)
                        Text(tr("common.choose_up_to_files_at_a_time",
                            "Choose up to {maxFILES} files at a time.",
                            LocalMultiLibraryMediaStoreCopy.MAX_FILES))
                    if (proposed != null) {
                        Text(tr("local_downloads_copy_dialog.subtitle_tags_such_as_en_and_eng",
                            "Subtitle tags such as .en and .eng.forced follow the shared suffix."))
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(shownPlex, role = Role.Checkbox) { plex = it },
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox("LocalDownloadsCopyDialog.1", checked = shownPlex, onCheckedChange = null)
                            Text(tr("local_downloads_copy_dialog.use_plex_names_and_a_shared_unique",
                                "Use Plex names and a shared unique suffix for matching videos and subtitles"))
                        }
                    }
                    DeliveryFileFinder.Field(targets.size, find, true) { find = it }
                    if (DeliveryFileFinder.offered(targets.size)) ResponsiveActionGroup(maxColumns = 2) { place ->
                        OutlinedButton({ skipped = skipped - names.toSet() }, place) { Text(tr("local_downloads_copy_dialog.include",
                            "Include {namesCount}",
                            names.size)) }
                        OutlinedButton({ skipped = skipped + names }, place) { Text(tr("local_downloads_copy_dialog.skip",
                            "Skip {namesCount}",
                            names.size)) }
                    }
                    names.take(FILES_SHOWN).forEach { name ->
                        val include = name !in shownSkipped
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(include, role = Role.Checkbox) { checked ->
                                skipped = if (checked) skipped - name else skipped + name
                            }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox("LocalDownloadsCopyDialog.2", checked = include, onCheckedChange = null)
                            val target = targets.getValue(name)
                            val label = if (shownPlex && include) tr("local_downloads_copy_dialog.copy_as_with_the_shared_suffix",
                                "{name}\nCopy as {getName} with the shared suffix",
                                name, proposed?.get(name)?.name)
                                else if (target != name) tr("local_downloads_copy_dialog.copy_as_with_a_unique_suffix",
                                    "{name}\nCopy as {target} with a unique suffix",
                                    name, target) else name
                            Text(label, Modifier.padding(start = 8.dp))
                        }
                    }
                    if (names.size > FILES_SHOWN) Text(tr("local_downloads_copy_dialog.of_files_shown_type_part_of_a",
                        "{filesSHOWN} of {namesCount} files shown. Type part of a name to find another.",
                        FILES_SHOWN, names.size))
                    if (other.isNotEmpty()) {
                        Text(tr("local_downloads_copy_dialog.not_copied_they_are_empty_or_two",
                            "Not copied · {otherCount}. They are empty, or two would get the same name.",
                            other.size))
                        other.take(RESULTS_SHOWN).forEach { Text(it, Modifier.padding(start = 8.dp)) }
                        if (other.size > RESULTS_SHOWN) Text(tr("local_downloads_copy_dialog.more",
                            "{otherCount} more.",
                            other.size - RESULTS_SHOWN), Modifier.padding(start = 8.dp))
                    }
                }
            },
            confirmButton = {
                OutlinedButton(onClick = {
                    if (skipped == shownSkipped && plex == shownPlex) confirm(shownSkipped, shownPlex)
                }, enabled = chosen.size in 1..LocalMultiLibraryMediaStoreCopy.MAX_FILES, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(tr("local_downloads_copy_dialog.copy_selected", "Copy selected ({chosenCount})", chosen.size))
                }
            },
            dismissButton = { OutlinedButton(onClick = dismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
                "Cancel")) } }
        )
    }
}
