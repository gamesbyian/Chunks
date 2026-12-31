package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.time.Instant
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Offline support evidence from one accepted (or explicitly stale) UI frame.
 *
 * No engine/network calls. Never includes infohashes, paths, trackers,
 * endpoints, accounts, passkeys, error strings, or raw magnet URLs.
 * Original torrent titles are included only after an explicit per-export choice.
 */
internal object TransferHealthReport {
    const val MAX_ROWS = 512
    const val MAX_BYTES = 256 * 1024

    data class Prepared(
        val bytes: ByteArray,
        val observed: Int,
        val reported: Int,
        val omitted: Int,
        val includesNames: Boolean
    )

    private fun safeCount(n: Long) = n.coerceAtLeast(0L)
    private fun safePpm(n: Int) = n.coerceIn(0, 1_000_000)

    private fun StringBuilder.appendQuoted(value: String): StringBuilder = apply {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 32 || ch.code in 0x7F..0x9F ||
                    ch.isBidiFormattingOrLineSeparator())
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                else append(ch)
            }
        }
        append('"')
    }

    private fun knownRate(rate: Long?): String = when {
        rate == null || rate < 0L -> "unreported"
        rate == 0L -> "zero"
        else -> "positive"
    }

    fun remote(
        transfers: List<RemoteTransfer>,
        serverView: String,
        stale: Boolean,
        includeTitles: Boolean = false,
        capturedAt: Instant = Instant.now()
    ): Prepared = build("rtorrent", transfers, stale, includeTitles, capturedAt, metadata = {
        val view = serverView.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,48}")) } ?: "custom"
        append(",\"serverView\":").appendQuoted(view)
    }, caveat = tr("model.transfer_health_report.rtorrent_started_is_intent_not_proof_of",
        "rTorrent started is intent, not proof of active peers; zero or unknown rate is one sample, not evidence of future progress.")) { out, index, item ->
        out.append("{\"index\":").append(index)
                .append(",\"startedFlag\":").append(item.started)
                .append(",\"complete\":").append(
                    item.sizeBytes > 0L && item.completedBytes >= item.sizeBytes)
                .append(",\"totalBytes\":").append(safeCount(item.sizeBytes))
                .append(",\"completedBytes\":").append(safeCount(item.completedBytes))
                .append(",\"downloadRateState\":").appendQuoted(knownRate(item.downBytesPerSecond))
                .append(",\"uploadRateState\":").appendQuoted(knownRate(item.upBytesPerSecond))
        item.downBytesPerSecond?.takeIf { it >= 0L }?.let {
            out.append(",\"downloadBytesPerSecond\":").append(it)
        }
        item.upBytesPerSecond?.takeIf { it >= 0L }?.let {
            out.append(",\"uploadBytesPerSecond\":").append(it)
        }
        if (includeTitles) out.append(",\"title\":").appendQuoted(item.name.take(140))
        out.append('}')
    }

    fun local(
        transfers: List<LocalTransferStatus>,
        stale: Boolean,
        includeTitles: Boolean = false,
        capturedAt: Instant = Instant.now()
    ): Prepared = build("local", transfers, stale, includeTitles, capturedAt,
        caveat = tr("model.transfer_health_report.native_status_and_peer_count_are_one",
            "Native status and peer count are one observation. Download counters are not a claim of newly hash-verified payload " +
            "growth.")) { out, index, item ->
        out.append("{\"index\":").append(index)
                .append(",\"state\":").appendQuoted(item.state.name)
                .append(",\"stopped\":").append(item.stopped)
                .append(",\"metadataKnown\":").append(item.metadataKnown)
                .append(",\"uploadOnly\":").append(item.uploadOnly)
                .append(",\"errorPresent\":").append(!item.error.isNullOrBlank())
                .append(",\"peersObserved\":").append(item.peers.coerceAtLeast(0))
                .append(",\"progressPpm\":").append(safePpm(item.progressPpm))
                .append(",\"wantedBytes\":").append(safeCount(item.wantedBytes))
                .append(",\"verifiedCompletedBytes\":").append(safeCount(item.doneBytes))
                .append(",\"allTimePayloadDownloadedBytes\":")
                .append(safeCount(item.payloadDownloadedBytes))
        if (includeTitles) out.append(",\"title\":").appendQuoted(item.name.take(140))
        out.append('}')
    }

    private fun <T> build(
        source: String,
        transfers: List<T>,
        stale: Boolean,
        includeTitles: Boolean,
        capturedAt: Instant,
        metadata: StringBuilder.() -> Unit = {},
        caveat: String,
        writeRow: (StringBuilder, Int, T) -> Unit
    ): Prepared {
        val observed = transfers.size
        val prefix = buildString {
            append("{\"schema\":\"chunks-health-v1\",\"source\":").appendQuoted(source)
            append(",\"capturedAtUtc\":").appendQuoted(capturedAt.toString())
            append(",\"hashesPathsTrackersOmitted\":true")
            append(",\"torrentTitlesIncluded\":").append(includeTitles)
            append(",\"observed\":").append(observed)
            append(",\"reported\":")
        }.encodeToByteArray()
        val omittedField = ",\"omittedDueToLimit\":"
        val fields = buildString {
            metadata()
            append(",\"fresh\":").append(!stale)
            append(",\"observationCaveat\":").appendQuoted(caveat)
            append(",\"entries\":[")
        }.encodeToByteArray()
        val footer = "]}".encodeToByteArray()
        val fixedBytes = prefix.size + omittedField.length + fields.size + footer.size
        val rows = ArrayList<ByteArray>(minOf(observed, MAX_ROWS))
        val row = StringBuilder()
        var rowsBytes = 0
        for (transfer in transfers) {
            if (rows.size == MAX_ROWS) break
            row.setLength(0)
            if (rows.isNotEmpty()) row.append(',')
            writeRow(row, rows.size, transfer)
            val bytes = row.toString().encodeToByteArray()
            val reported = rows.size + 1
            val counts = reported.toString().length + (observed - reported).toString().length
            if (fixedBytes + counts + rowsBytes + bytes.size > MAX_BYTES) break
            rows += bytes
            rowsBytes += bytes.size
        }
        val omitted = observed - rows.size
        val counts = "${rows.size}$omittedField$omitted".encodeToByteArray()
        val bytes = ByteArray(prefix.size + counts.size + fields.size + rowsBytes + footer.size)
        var at = 0
        fun append(section: ByteArray) {
            section.copyInto(bytes, at)
            at += section.size
        }
        append(prefix)
        append(counts)
        append(fields)
        rows.forEach(::append)
        append(footer)
        return Prepared(bytes, observed, rows.size, omitted, includeTitles)
    }
}
