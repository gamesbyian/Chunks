package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import io.github.gamesbyian.chunks.l10n.tr

/** Finds files among many by any part of their paths. */
internal object DeliveryFileFinder {
    /** Actions on a whole reviewed folder stay this small. Larger downloads use Deliver when finished. */
    const val MAX_TOGETHER = 32
    private const val SHOW_FROM = 9
    private const val MAX_QUERY = 200

    fun offered(count: Int) = count >= SHOW_FROM

    fun matching(sources: List<LocalWebDavDelivery.Source>, query: String) = find(sources, query) { it.memberPath }
    fun matchingPaths(paths: List<String>, query: String) = find(paths, query) { it }

    private fun <T> find(rows: List<T>, query: String, path: (T) -> String): List<T> {
        val words = query.trim().split(' ').filter { it.isNotEmpty() }
        return if (words.isEmpty()) rows else rows.filter { row -> words.all { path(row).contains(it, ignoreCase = true) } }
    }

    @Composable
    fun Field(count: Int, query: String, enabled: Boolean, change: (String) -> Unit) {
        if (!offered(count)) return
        OutlinedTextField(query, { change(it.take(MAX_QUERY)) }, enabled = enabled, singleLine = true,
            label = { Text(tr("delivery_file_finder.find_in_files", "Find in {count} files", count)) }, modifier = Modifier.fillMaxWidth().testTag("delivery.find"))
    }
}
