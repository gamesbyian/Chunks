package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/** Results retain native positions. A search never creates a smaller roster for a write. */
internal fun queuePositions(labels: List<String>, query: String): List<Int> {
    val needle = query.trim()
    return labels.indices.filter { labels[it].contains(needle, ignoreCase = true) }.map { it + 1 }
}

@Composable
internal fun QueueFinder(labels: List<String>, label: String, rank: (Int) -> String = { it.toString() }, showPage: (Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    var index by remember { mutableIntStateOf(0) }
    var shown by remember { mutableStateOf<Int?>(null) }
    OutlinedTextField(query, {
        query = it.take(160)
        index = 0
        shown = null
    }, singleLine = true, label = { Text(label) })
    if (query.isBlank()) return
    val matches = remember(labels, query) { queuePositions(labels, query) }
    if (matches.isEmpty()) Text("No matching jobs in this queue.")
    else {
        shown?.let { Text("Last match opened at position ${rank(it)}") }
        val next = index % matches.size
        val position = matches[next]
        OutlinedButton(onClick = {
            shown = position
            showPage((position - 1) / 8)
            index = (next + 1) % matches.size
        }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Show position ${rank(position)} · Match ${next + 1} of ${matches.size}")
        }
    }
}

@Composable
internal fun QueueDestination(position: Int, count: Int, plan: (Int) -> Unit) {
    var input by remember(position, count) { mutableStateOf("") }
    val target = input.toIntOrNull()?.takeIf { it in 1..count && it != position }
    OutlinedTextField(input, { if (it.length <= count.toString().length && it.all { c -> c in '0'..'9' }) input = it },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        label = { Text("Destination position (1–$count)") })
    OutlinedButton(onClick = { target?.let(plan) }, enabled = target != null, modifier = Modifier.heightIn(min = 48.dp)) {
        Text("Review numbered move")
    }
}

/** Walk the original positions without changing the native order or selecting a job. */
@Composable
internal fun QueueBlockers(reasons: List<List<String>>, rank: (Int) -> String = { it.toString() }, showPage: ((Int) -> Unit)? = null) {
    val blocked = reasons.indices.filter { reasons[it].isNotEmpty() }
    if (blocked.isEmpty()) return
    var index by remember(reasons) { mutableIntStateOf(0) }
    val row = blocked[index]
    Text("Jobs blocking changes · ${blocked.size}")
    Text("Position ${rank(row + 1)} · " + reasons[row].joinToString(" · "))
    val touch = Modifier.heightIn(min = 48.dp)
    if (showPage != null) OutlinedButton(onClick = { showPage(row / 8) }, modifier = touch) {
        Text("Show position ${rank(row + 1)} in queue")
    }
    if (blocked.size > 1) OutlinedButton(onClick = { index = (index + 1) % blocked.size }, modifier = touch) {
        Text("Next blocking job")
    }
}

/** Both ranks refer to the full original waiting queue, including non-torrents. */
internal fun relativeQueueRank(from: Int, anchor: Int, count: Int, after: Boolean): Int? {
    if (from !in 1..count || anchor !in 1..count || from == anchor) return null
    val remainingRank = if (from < anchor) anchor - 1 else anchor
    return (if (after) remainingRank + 1 else remainingRank).takeUnless { it == from }
}

@Composable
internal fun RelativeQueueDestination(position: Int, labels: List<String>, plan: (Int) -> Unit) {
    var query by remember(labels, position) { mutableStateOf("") }
    OutlinedTextField(query, { query = it.take(160) }, singleLine = true,
        label = { Text("Place beside a job by name, hash or GID") })
    if (query.isBlank()) return
    val matches = remember(labels, position, query) { queuePositions(labels, query).filterNot { it == position } }
    if (matches.isEmpty()) {
        Text("No other waiting job matches.")
        return
    }
    var index by remember(matches) { mutableIntStateOf(0) }
    val anchor = matches[index]
    Text("Match ${index + 1} of ${matches.size} · Position $anchor · ${labels[anchor - 1]}")
    val touch = Modifier.heightIn(min = 48.dp)
    if (matches.size > 1) OutlinedButton(modifier = touch, onClick = { index = (index + 1) % matches.size }) {
        Text("Next matching job")
    }
    for (after in listOf(false, true)) {
        val target = relativeQueueRank(position, anchor, labels.size, after) ?: continue
        OutlinedButton(modifier = touch, onClick = { plan(target) }) {
            Text(if (after) "Review move after position $anchor" else "Review move before position $anchor")
        }
    }
}
