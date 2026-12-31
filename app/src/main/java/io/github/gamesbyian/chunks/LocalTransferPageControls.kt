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
            "On-local transfers: " + page.totalMatches +
                " · page " + (page.pageIndex + 1) + " of " + page.totalPages,
            style = MaterialTheme.typography.bodyMedium
        )
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(
                onClick = onPrevious,
                enabled = page.hasPrevious,
                modifier = place.semantics { contentDescription = "Previous local transfers" }
            ) { Text("Previous local transfers") }
            OutlinedButton(
                onClick = onNext,
                enabled = page.hasNext,
                modifier = place.semantics { contentDescription = "Next local transfers" }
            ) { Text("Next local transfers") }
        }
    }
}
