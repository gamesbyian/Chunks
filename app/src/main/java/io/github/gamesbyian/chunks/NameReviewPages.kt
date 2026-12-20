package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.AliasReviewPlanner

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
            }, label = { Text("Find by original name") }, singleLine = true, enabled = enabled)
            Text("$total matching transfers · Page ${shown + 1} of ${last + 1}")
            Text("Changing the search or page clears unsaved edits and selections.")
            if (last > 0) Row {
                OutlinedButton({ discard(); page = shown - 1 }, Modifier.heightIn(min = 48.dp),
                    enabled = enabled && shown > 0) { Text("Previous page") }
                OutlinedButton({ discard(); page = shown + 1 }, Modifier.heightIn(min = 48.dp),
                    enabled = enabled && shown < last) { Text("Next page") }
            }
        }
    }
}
