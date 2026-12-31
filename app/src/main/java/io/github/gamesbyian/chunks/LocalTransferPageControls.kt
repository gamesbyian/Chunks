package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.ManualCollectionPager
import io.github.gamesbyian.chunks.l10n.tr

/**
 * View-only paging of the local device transfer list. Keep the visible range and
 * current page readable, while avoiding two full-width stacked action rows
 * on an ordinary handset. Page navigation never targets engine mutations.
 */
@Composable
internal fun LocalTransferPageControls(
    page: ManualCollectionPager.Page<*>,
    onPrevious: () -> Unit,
    onNext: () -> Unit
) {
    if (page.totalPages <= 1) return

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            tr("local_transfer_page_controls.on_local_transfers_page_of",
                "On-local transfers: {totalMatches} · page {pageIndex} of {totalPages}",
                page.totalMatches, (page.pageIndex + 1), page.totalPages),
            style = MaterialTheme.typography.bodyMedium
        )
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(
                onClick = onPrevious,
                enabled = page.hasPrevious,
                modifier = place.semantics { contentDescription = tr("local_transfer_page_controls.previous_local_transfers",
                    "Previous local transfers") }
            ) { Text(tr("local_transfer_page_controls.previous_local_transfers", "Previous local transfers")) }
            OutlinedButton(
                onClick = onNext,
                enabled = page.hasNext,
                modifier = place.semantics { contentDescription = tr("local_transfer_page_controls.next_local_transfers",
                    "Next local transfers") }
            ) { Text(tr("local_transfer_page_controls.next_local_transfers", "Next local transfers")) }
        }
    }
}
