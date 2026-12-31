package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Observed rates are nullable, even when other fields on the same transfer
 * are known. A missing value is not a measured zero and a subtotal is not
 * a complete server traffic total.
 */
internal data class RemoteRateSubtotal(
    val reportedRows: Int,
    val unknownRows: Int,
    val knownBytesPerSecond: Long,
    val beyondRange: Boolean
) {
    fun tileLabel(): String = when {
        beyondRange -> tr("remote_rate_evidence.above_range", "Above range")
        reportedRows == 0 -> tr("common.not_reported_2", "Not reported")
        unknownRows > 0 -> tr("remote_rate_evidence.known_s", "Known {knownBytesPerSecond}/s", Units.bytes(knownBytesPerSecond))
        else -> tr("remote_rate_evidence.s", "{knownBytesPerSecond}/s", Units.bytes(knownBytesPerSecond))
    }

    fun caveat(kind: String): String? = when {
        beyondRange && unknownRows > 0 ->
            tr("remote_rate_evidence.rates_sum_exceeds_the_reporting_range_transfer",
                "{kind} rates: sum exceeds the reporting range; {unknownRows} transfer(s) also have no reported rate.",
                kind, unknownRows)
        beyondRange -> tr("remote_rate_evidence.rates_sum_exceeds_the_reporting_range",
            "{kind} rates: sum exceeds the reporting range.",
            kind)
        unknownRows > 0 -> tr("remote_rate_evidence.rates_transfer_s_not_reported_tile_is",
            "{kind} rates: {unknownRows} transfer(s) not reported; tile is a known-only subtotal.",
            kind, unknownRows)
        else -> null
    }
}

internal object RemoteRateEvidence {
    private fun subtotal(
        transfers: List<RemoteTransfer>,
        rate: (RemoteTransfer) -> Long?
    ): RemoteRateSubtotal {
        var sum = 0L
        var observed = 0
        var unknown = 0
        var overflow = false
        for (transfer in transfers) {
            val value = rate(transfer)?.takeIf { it >= 0L }
            if (value == null) {
                unknown++
                continue
            }
            observed++
            if (value > Long.MAX_VALUE - sum) {
                sum = Long.MAX_VALUE
                overflow = true
            } else sum += value
        }
        return RemoteRateSubtotal(observed, unknown, sum, overflow)
    }

    fun download(transfers: List<RemoteTransfer>): RemoteRateSubtotal =
        subtotal(transfers) { it.downBytesPerSecond }

    fun upload(transfers: List<RemoteTransfer>): RemoteRateSubtotal =
        subtotal(transfers) { it.upBytesPerSecond }

    /**
     * Each fact gets its own line for 320dp/200%-font screens and screen readers.
     * Known zero and unknown or invalid telemetry differ.
     */
    fun rateLines(transfer: RemoteTransfer): List<String> = listOf(
        tr("remote_rate_evidence.download", "Download: {takeIf}", (transfer.downBytesPerSecond?.takeIf { it >= 0L }?.let {
            Units.bytes(it) + "/s"
        } ?: tr("common.not_reported", "not reported"))),
        tr("remote_rate_evidence.upload", "Upload: {takeIf}", (transfer.upBytesPerSecond?.takeIf { it >= 0L }?.let {
            Units.bytes(it) + "/s"
        } ?: tr("common.not_reported", "not reported")))
    )

    fun reportedRatio(transfer: RemoteTransfer): Long? = transfer.ratioThousandths?.takeIf { it >= 0L }
}
