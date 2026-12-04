package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import io.github.gamesbyian.chunks.model.LocalSearchQuery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Stable read-only search into an already observed per-transfer file inventory.
 * Returned indices always refer to ORIGINAL provider positions, so file
 * mutation adapters never receive a filtered-list position as authority.
 */
internal fun matchingFileIndices(
    paths: List<String>, rawQuery: String, checkActive: () -> Unit = {}
): List<Int> {
    val query = LocalSearchQuery(rawQuery, LocalSearchQuery.Domain.FILES)
    if (query.isBlank) return paths.indices.toList()
    return paths.indices.filter { index ->
        checkActive()
        query.cost(paths[index]) != null
    }
}

/** Null is a pending search. A changed inventory or query gets a new result slot. */
@Composable
internal fun rememberMatchingFileIndices(paths: List<String>, rawQuery: String): List<Int>? {
    if (rawQuery.isBlank()) return remember(paths.size) { paths.indices.toList() }
    val result = remember(paths, rawQuery) { mutableStateOf<List<Int>?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) {
            val worker = currentCoroutineContext()
            matchingFileIndices(paths, rawQuery) { worker.ensureActive() }
        }
    }
    return result.value
}
