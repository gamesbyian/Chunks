package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Files an archive review lists at a time. Each further tap lists as many again. */
internal const val ARCHIVE_FILES_SHOWN = 32

@Composable
internal fun MoreArchiveFiles(shown: Int, total: Int, more: () -> Unit) {
    if (total <= shown) return
    val next = minOf(ARCHIVE_FILES_SHOWN, total - shown)
    Text("Showing $shown of $total files. Saving all of them includes the files that are not listed yet.")
    OutlinedButton(onClick = more, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (next == 1) "Show 1 more file" else "Show $next more files")
    }
}
