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
import io.github.gamesbyian.chunks.l10n.tr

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
            else -> error(tr("create.browser_receipt_check.unknown_checksum_claim", "Unknown checksum claim"))
        }
        Comparison(hash == plan.hash, size == plan.size, sha == digest, reused, time, expected)
    }.getOrNull()
}

@Composable
internal fun BrowserReceiptReview(plan: BrowserSeederExport, current: () -> Boolean) {
    var expanded by remember(plan) { mutableStateOf(false) }
    OutlinedButton({ if (current()) expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
        Text(if (expanded) tr("create.browser_receipt_check.clear_and_close_comparison", "Clear and close comparison") else tr("create.browser_receipt_check.compare_a_browser_receipt",
            "Compare a browser receipt…"))
    }
    if (!expanded) return
    var input by remember(plan) { mutableStateOf("") }
    Text(tr("create.browser_receipt_check.ask_the_recipient_for_the_browsers_connection",
        "Ask the recipient for the browser’s connection receipt. This unsigned report can be edited. Matching values cannot prove who " +
        "received or saved a file. Comparison stays on this device."))
    OutlinedTextField(input, { if (current()) input = it.take(2049) },
        label = { Text(tr("create.browser_receipt_check.paste_connection_receipt_json", "Paste connection receipt JSON")) }, maxLines = 6)
    if (input.isBlank()) return
    val result = remember(input, plan) { BrowserReceiptCheck.compare(plan, input) }
    if (result == null) {
        Text(tr("create.browser_receipt_check.cannot_read_this_receipt_paste_the_complete",
            "Cannot read this receipt. Paste the complete Chunks browser connection report."))
        return
    }
    fun match(same: Boolean) = if (same) "matches" else "differs"
    Text(tr("create.browser_receipt_check.v1_hash_file_size_file_sha_256",
        "V1 hash {match} · file size {match2} · file SHA-256 {match3}",
        match(result.sameTopic), match(result.sameLength), match(result.sameDigest)))
    Text(tr("create.browser_receipt_check.browser_reports_bytes_already_checked_before_connecting",
        "Browser reports {previouslyChecked} bytes already checked before connecting. Reported time · {time}",
        result.previouslyChecked, result.time))
    Text(if (result.expected) tr("create.browser_receipt_check.browser_reports_a_matching_expected_sha_256",
        "Browser reports a matching expected SHA-256.") else tr("create.browser_receipt_check.no_expected_sha_256_was_supplied_to",
        "No expected SHA-256 was supplied to the browser."))
}
