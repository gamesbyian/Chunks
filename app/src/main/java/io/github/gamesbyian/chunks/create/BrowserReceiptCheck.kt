package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.heightIn
import io.github.gamesbyian.chunks.OutlinedButton
import io.github.gamesbyian.chunks.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.media.Json
import java.time.Instant

/** This comparison grants no network access, completion milestone or sender identity. */
internal object BrowserReceiptCheck {
    data class Comparison(val sameTopic: Boolean, val sameLength: Boolean, val sameDigest: Boolean,
                          val previouslyChecked: Long, val time: Instant, val expected: Boolean)

    fun compare(plan: BrowserSeederExport, text: String): Comparison? = runCatching {
        val digest = requireNotNull(plan.fileSha256)
        val row = Json.parseUnique(text, maxChars = 2048, maxMembers = 8) as Json.Obj
        require(row.members.size == 8 && row["format"]?.string == "chunks-browser-connection-v1" &&
            row["transport"]?.string == "WebRTC")
        val timestamp = requireNotNull(row["verifiedAt"]?.string)
        require(timestamp.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-5][0-9][.][0-9]{3}Z")))
        val time = Instant.parse(timestamp)
        require(java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter().format(time) == timestamp)
        val hash = requireNotNull(row["infoHashV1"]?.string)
        val sha = requireNotNull(row["fileSha256"]?.string)
        require(hash.matches(Regex("[0-9a-f]{40}")) && sha.matches(Regex("[0-9a-f]{64}")))
        val size = requireNotNull(row["verifiedBytes"]?.long)
        val reused = requireNotNull(row["previouslyCheckedBytes"]?.long)
        require(size in 1L..67_108_864L && reused in 0L until size)
        val expected = when (row["expectedChecksumMatched"]) {
            Json.Bool(true) -> true
            Json.Null -> false
            else -> error("Unknown checksum claim")
        }
        Comparison(hash == plan.hash, size == plan.size, sha == digest, reused, time, expected)
    }.getOrNull()
}

@Composable
internal fun BrowserReceiptReview(plan: BrowserSeederExport, current: () -> Boolean) {
    var expanded by remember(plan) { mutableStateOf(false) }
    OutlinedButton({ if (current()) expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (expanded) "Clear and close comparison" else "Compare a browser receipt…")
    }
    if (!expanded) return
    var input by remember(plan) { mutableStateOf("") }
    Text("Ask the recipient for the browser’s connection receipt. This unsigned report can be edited. " +
        "Matching values cannot prove who received or saved a file. Comparison stays on this device.")
    OutlinedTextField(input, { if (current()) input = it.take(2049) },
        label = { Text("Paste connection receipt JSON") }, maxLines = 6)
    if (input.isBlank()) return
    val result = remember(input, plan) { BrowserReceiptCheck.compare(plan, input) }
    if (result == null) {
        Text("Cannot read this receipt. Paste the complete Chunks browser connection report.")
        return
    }
    fun match(same: Boolean) = if (same) "matches" else "differs"
    Text("V1 hash ${match(result.sameTopic)} · file size ${match(result.sameLength)} · file SHA-256 ${match(result.sameDigest)}")
    Text("Browser reports ${result.previouslyChecked} bytes already checked before connecting. Reported time · ${result.time}")
    Text(if (result.expected) "Browser reports a matching expected SHA-256." else "No expected SHA-256 was supplied to the browser.")
}
