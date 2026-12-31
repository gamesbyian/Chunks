package io.github.gamesbyian.chunks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.github.gamesbyian.chunks.model.TransferMove
import io.github.gamesbyian.chunks.model.TransferMove.Direction
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/** Observe one account's journal away from composition; inventory refresh only reprojects these records. */
@Composable
internal fun rememberMoveJournal(
    store: TransferMoveStore, direction: Direction, scopeDigest: String
): List<TransferMove.Record> {
    var records by remember(store, direction, scopeDigest) {
        mutableStateOf(emptyList<TransferMove.Record>())
    }
    LaunchedEffect(store, direction, scopeDigest) {
        store.changes().collectLatest {
            records = withContext(Dispatchers.IO) { store.all(direction, scopeDigest) }
        }
    }
    return records
}

/** Match the observed journal to the source inventory once, keeping journal order. */
internal fun <T> reviewedMoveRecords(
    records: List<TransferMove.Record>, rows: List<T>, hash: (T) -> String,
    matches: (TransferMove.Record, T) -> Boolean
): List<TransferMove.Record> {
    if (records.isEmpty()) return emptyList()
    val wanted = records.mapTo(HashSet()) { it.infoHash }
    val byHash = HashMap<String, MutableList<T>>()
    for (row in rows) {
        val key = hash(row).lowercase(Locale.ROOT)
        if (key in wanted) byHash.getOrPut(key) { ArrayList() }.add(row)
    }
    return records.filter { record -> byHash[record.infoHash].orEmpty().any { matches(record, it) } }
}
