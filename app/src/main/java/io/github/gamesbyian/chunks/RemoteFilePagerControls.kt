package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Display-only navigation for an already bounded server file listing. The
 * caller still owns the exact file indices and priority/command permissions.
 *
 * For <=40 files the parent already shows the file count and all rows, so
 * blank Previous/Next buttons and "Page 1 of 1" are redundant. At narrow width
 * or increased system text, multi-page buttons stack instead of clipping.
 */
@Composable
internal fun RemoteFilePagerControls(
    page: FilePage,
    totalFiles: Int,
    onPrevious: () -> Unit,
    onNext: () -> Unit
) {
    if (page.count <= 1) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(tr("remote_file_pager_controls.showing_of_files",
            "Showing {firstIndex}–{endExclusive} of {totalFiles} files",
            page.firstIndex + 1, page.endExclusive, totalFiles),
            style = MaterialTheme.typography.bodySmall)
        RemoteFileActionGroup(equalWidths = true) { cell ->
            FilePageBack(page, onPrevious, cell)
            FilePageForward(page, onNext, cell)
        }
        Text(tr("remote_file_pager_controls.page_of", "Page {number} of {pageCount}", page.number + 1, page.count),
            style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
private fun FilePageBack(page: FilePage, onClick: () -> Unit, modifier: Modifier) {
    OutlinedButton(
        onClick = onClick,
        enabled = page.number > 0,
        modifier = modifier.heightIn(min = 48.dp)
    ) { Text(tr("remote_file_pager_controls.previous", "Previous {size}", FilePages.SIZE)) }
}

@Composable
private fun FilePageForward(page: FilePage, onClick: () -> Unit, modifier: Modifier) {
    OutlinedButton(
        onClick = onClick,
        enabled = page.number < page.count - 1,
        modifier = modifier.heightIn(min = 48.dp)
    ) { Text(tr("remote_file_pager_controls.next", "Next {size}", FilePages.SIZE)) }
}
