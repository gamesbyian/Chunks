package io.github.gamesbyian.chunks

import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/** Files an archive review lists at a time. Each further tap lists as many again. */
internal const val ARCHIVE_FILES_SHOWN = 32

@Composable
internal fun MoreArchiveFiles(shown: Int, total: Int, more: () -> Unit) {
    if (total <= shown) return
    val next = minOf(ARCHIVE_FILES_SHOWN, total - shown)
    Text(tr("local_archive_file_list.showing_of_files_saving_all_of_them",
        "Showing {shown} of {total} files. Saving all of them includes the files that are not listed yet.",
        shown, total))
    OutlinedButton(onClick = more, modifier = Modifier.heightIn(min = 48.dp)) {
        GlyphLabel(R.drawable.chunks_glyph_archive, if (next == 1) tr("local_archive_file_list.show_1_more_file", "Show 1 more file") else tr("local_archive_file_list.show_more_files",
            "Show {next} more files",
            next))
    }
}

/** One verified archive file: its name first, the exact size and hash quiet beneath, then its own actions. */
@Composable
internal fun ArchiveMemberCard(path: String, size: Long, sha256: String, clipboard: InformationClipboard,
                               actions: @Composable () -> Unit) = SettingsCard(raised = true) {
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ChunksGlyph(R.drawable.chunks_glyph_file, 24.dp, ChunksColors.Green)
        Column(Modifier.weight(1f)) {
            SelectableInformation(clipboard) {
                Text(buildAnnotatedString {
                    append(tr("local_archive_file_list.verified", "Verified "))
                    append(boldLeaf(path))
                    append(tr("local_archive_file_list.bytes", " · {size} bytes\n", size))
                    withStyle(SpanStyle(color = ChunksColors.TextSecondary, fontSize = 12.sp)) { append("SHA-256 $sha256") }
                }, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
    }
    actions()
}
