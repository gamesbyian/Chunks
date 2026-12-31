package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Saved default for what happens to a user's original .torrent *document*
 * after a verified new Add (SMART-ROUTING-AND-SOURCE-LIFECYCLE "Source file
 * handling"). Archive is the proposed default. Torrent payload is never involved.
 */
internal class OriginalTorrentHandlingStore(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("chunks_original_torrent_handling", Context.MODE_PRIVATE)

    val default: OriginalTorrentHandling
        get() = preferences.getString(KEY, null)
            ?.let { saved -> OriginalTorrentHandling.entries.firstOrNull { it.name == saved } }
            ?: OriginalTorrentHandling.ARCHIVE

    fun setDefault(handling: OriginalTorrentHandling): Boolean =
        preferences.edit().putString(KEY, handling.name).commit()

    private companion object { const val KEY = "default" }
}

internal val OriginalTorrentHandling.label: String get() = when (this) {
    OriginalTorrentHandling.KEEP -> tr("original_torrent_handling_ui.keep_original", "Keep original")
    OriginalTorrentHandling.ARCHIVE -> tr("original_torrent_handling_ui.archive_in_chunks", "Archive in Chunks")
    OriginalTorrentHandling.DELETE -> tr("original_torrent_handling_ui.delete_original", "Delete original")
}

internal val OriginalTorrentHandling.explanation: String get() = when (this) {
    OriginalTorrentHandling.KEEP -> tr("original_torrent_handling_ui.chunks_only_reads_the_file", "Chunks only reads the file.")
    OriginalTorrentHandling.ARCHIVE -> tr("original_torrent_handling_ui.after_a_confirmed_add_chunks_saves_a",
        "After a confirmed Add, Chunks saves a private copy and asks before removing the original. If the source app won't allow it, " +
        "the original stays put.")
    OriginalTorrentHandling.DELETE -> tr("original_torrent_handling_ui.after_a_confirmed_add_chunks_asks_before",
        "After a confirmed Add, Chunks asks before deleting the original .torrent. Downloaded files are never deleted.")
}

internal fun originalHandlingTag(handling: OriginalTorrentHandling) =
    ChunksSemantics.ADD_ORIGINAL_HANDLING + "." + handling.name.lowercase()

/** One accessible single-choice group; every row is a full-width 48dp target. */
@Composable
internal fun OriginalTorrentHandlingChoice(
    title: String,
    selected: OriginalTorrentHandling,
    enabled: Boolean,
    /** False when the providing app does not let Chunks delete this document. */
    deleteAvailable: Boolean = true,
    onSelect: (OriginalTorrentHandling) -> Unit
) {
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
        for (choice in OriginalTorrentHandling.entries) {
            val available = enabled && (choice != OriginalTorrentHandling.DELETE || deleteAvailable)
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(selected = choice == selected, enabled = available,
                        role = Role.RadioButton, onClick = { onSelect(choice) })
                    .testTag(originalHandlingTag(choice)),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // The row owns the click and semantics; the radio is visual only.
                RadioButton("OriginalTorrentHandlingUi.1", selected = choice == selected, onClick = null, enabled = available, modifier = Modifier.padding(end = 10.dp))
                val (icon, tint) = when (choice) {
                    OriginalTorrentHandling.KEEP -> R.drawable.chunks_glyph_document to ChunksColors.Cyan
                    OriginalTorrentHandling.ARCHIVE -> R.drawable.chunks_glyph_archive to ChunksColors.Green
                    OriginalTorrentHandling.DELETE -> R.drawable.chunks_glyph_remove to ChunksColors.Orange
                }
                ChunksGlyph(icon, 24.dp, tint.copy(alpha = if (available) 1f else .38f), Modifier.padding(start = 10.dp))
                Column(Modifier.padding(start = 10.dp).weight(1f)) {
                    Text(choice.label, fontWeight = FontWeight.Medium)
                    Text(if (choice == OriginalTorrentHandling.DELETE && !deleteAvailable)
                        tr("original_torrent_handling_ui.the_app_that_provided_this_file_doesnt",
                            "The app that provided this file doesn't allow deletion.")
                        else choice.explanation, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/**
 * One compact, non-interactive line on Add naming the effective saved policy (#1786).
 * No radios or explanations here: Options → Downloads & storage → Add & files owns it.
 */
@Composable
internal fun OriginalTorrentHandlingSummary(effective: OriginalTorrentHandling) {
    Text(tr("original_torrent_handling_ui.original_torrent_file_change_in_options",
        "Original .torrent file: {effectiveLabel} · change in Options",
        effective.label),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().testTag(ChunksSemantics.ADD_ORIGINAL_HANDLING_SUMMARY))
}

/** The separate, explicit approval that a Delete-original choice always needs. */
@Composable
internal fun OriginalDeletionPrompt(
    request: OriginalDeletionRequest,
    busy: Boolean,
    onDelete: () -> Unit,
    onKeep: () -> Unit
) {
    Card(Modifier.fillMaxWidth().testTag(ChunksSemantics.ADD_ORIGINAL_DELETE_PROMPT)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (request.archived) tr("original_torrent_handling_ui.remove_the_original_torrent_file",
                "Remove the original .torrent file?") else tr("original_torrent_handling_ui.delete_the_original_torrent_file",
                "Delete the original .torrent file?"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            Text(tr("original_torrent_handling_ui.was_added_as_chunks_has_kept_a",
                "“{displayName}” was added as {transferName}. {archived, select, yes {Chunks has kept a verified private copy, so " +
                "removing the original finishes moving it into Chunks. } other {}}This removes only that .torrent file from the app " +
                "or folder you opened it from. The transfer and its downloaded files stay.",
                request.displayName, request.transferName, request.archived), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onDelete, enabled = !busy,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .testTag(ChunksSemantics.ADD_ORIGINAL_DELETE_CONFIRM)) {
                Text(if (request.archived) tr("original_torrent_handling_ui.remove_original_torrent", "Remove original .torrent") else tr("original_torrent_handling_ui.delete_original_torrent",
                    "Delete original .torrent"))
            }
            OutlinedButton(onClick = onKeep, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(tr("common.keep_it", "Keep it")) }
        }
    }
}

internal fun archiveOutcomeMessage(
    outcome: SourceArchiveOutcome,
    handling: OriginalTorrentHandling = OriginalTorrentHandling.ARCHIVE
): String? = if (handling == OriginalTorrentHandling.DELETE &&
    outcome != SourceArchiveOutcome.OriginalDeletionRequiresApproval) {
    tr("original_torrent_handling_ui.the_original_torrent_file_was_kept_chunks",
        "The original .torrent file was kept: Chunks could not confirm it is the file that was added.")
} else when (outcome) {
    is SourceArchiveOutcome.ArchivedCopy -> tr("original_torrent_handling_ui.a_private_copy_of_the_torrent_is",
        "A private copy of the .torrent is archived in Chunks; the original was kept.")
    SourceArchiveOutcome.OriginalKept, SourceArchiveOutcome.OriginalDeletionRequiresApproval -> null
    SourceArchiveOutcome.NeedsReconciliation ->
        tr("original_torrent_handling_ui.chunks_couldnt_confirm_the_archive_copy_was",
            "Chunks couldn't confirm the archive copy was saved. The original was kept.")
    SourceArchiveOutcome.ArchiveFull ->
        tr("original_torrent_handling_ui.the_chunks_archive_is_full_no_copy",
            "The Chunks archive is full. No copy was made, and the original was kept.")
    else -> tr("original_torrent_handling_ui.no_archive_copy_of_the_torrent_was",
        "No archive copy of the .torrent was made. The original was kept.")
}

/** Row and device-screen state while a stopped Add's file check runs. */
internal val CHECKING_STAYS_STOPPED: String get() = tr("original_torrent_handling_ui.checking_existing_data_stays_stopped",
    "Checking existing data, stays stopped")
