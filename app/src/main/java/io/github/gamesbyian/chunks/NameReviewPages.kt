package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.AliasReviewPlanner
import io.github.gamesbyian.chunks.l10n.tr

internal class NameReviewPages {
    var query by mutableStateOf("")
        private set
    var page by mutableStateOf(0)
        private set

    @Composable
    fun Controls(total: Int, enabled: Boolean, discard: () -> Unit) {
        if (total <= 10 && query.isEmpty()) return
        val last = AliasReviewPlanner.lastPage(total)
        val shown = page.coerceAtMost(last)
        Column {
            OutlinedTextField(query, {
                discard()
                query = it.take(160)
                page = 0
            }, label = { Text(tr("name_review_pages.find_by_original_name", "Find by original name")) }, singleLine = true, enabled = enabled)
            Text(tr("name_review_pages.matching_transfers_page_of",
                "{total} matching transfers · Page {shown} of {last}",
                total, shown + 1, last + 1))
            Text(tr("name_review_pages.changing_the_search_or_page_clears_unsaved",
                "Changing the search or page clears unsaved edits and selections."))
            if (last > 0) ResponsiveActionGroup(maxColumns = 2) { place ->
                OutlinedButton({ discard(); page = shown - 1 }, place,
                    enabled = enabled && shown > 0) { Text(tr("common.previous_page", "Previous page")) }
                OutlinedButton({ discard(); page = shown + 1 }, place,
                    enabled = enabled && shown < last) { Text(tr("common.next_page", "Next page")) }
            }
        }
    }
}
