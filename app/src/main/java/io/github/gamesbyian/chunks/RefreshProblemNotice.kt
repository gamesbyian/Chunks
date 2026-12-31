package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A failed read of the server list, with its repair beside it. The action
 * repeats only the read-only list refresh, on any connected route; it never
 * resubmits a command, so a timed-out mutation still needs its own review.
 */
@Composable
internal fun RefreshProblemNotice(
    message: String, refreshing: Boolean,
    /** Present only for a refused login: opens Server, where sign-in lives. Navigation only. */
    onOpenServer: (() -> Unit)? = null,
    onRefresh: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ChunksBanner(tr("refresh_problem_notice.refresh_problem", "Refresh problem"), message, ChunksTone.ERROR)
        ResponsiveActionGroup(maxColumns = 2) { place ->
            OutlinedButton(onClick = onRefresh, enabled = !refreshing,
                modifier = place) {
                Text(if (refreshing) tr("common.refreshing", "Refreshing…") else tr("refresh_problem_notice.refresh_list_again", "Refresh list again"))
            }
            if (onOpenServer != null) OutlinedButton(onClick = onOpenServer,
                modifier = place) {
                Text(tr("refresh_problem_notice.open_connections", "Open Connections"))
            }
        }
    }
}
