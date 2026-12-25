package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

/** Finds one file among many by any part of its path, before it is chosen for a single delivery. */
internal object DeliveryFileFinder {
    /** Actions on a whole reviewed folder stay this small. Larger downloads use Deliver when finished. */
    const val MAX_TOGETHER = 32
    private const val SHOW_FROM = 9
    private const val MAX_QUERY = 200

    fun offered(count: Int) = count >= SHOW_FROM

    fun matching(sources: List<LocalWebDavDelivery.Source>, query: String): List<LocalWebDavDelivery.Source> {
        val words = query.trim().split(' ').filter { it.isNotEmpty() }
        return if (words.isEmpty()) sources else sources.filter { source -> words.all { source.memberPath.contains(it, ignoreCase = true) } }
    }

    @Composable
    fun Field(count: Int, query: String, enabled: Boolean, change: (String) -> Unit) {
        if (!offered(count)) return
        OutlinedTextField(query, { change(it.take(MAX_QUERY)) }, enabled = enabled, singleLine = true,
            label = { Text("Find in $count files") }, modifier = Modifier.fillMaxWidth().testTag("delivery.find"))
    }
}
