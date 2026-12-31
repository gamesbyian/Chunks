package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.l10n.tr

internal data class LocalRecoveryRates(val saved: LocalRateLimits, val live: LocalRateLimits) {
    fun describe(): String {
        fun rate(bytes: Int) = if (bytes == 0) tr("common.no_cap", "no cap") else "$bytes B/s"
        fun limits(value: LocalRateLimits) =
            tr("engine.local_recovery_rates.download_upload",
                "download {downloadBytesPerSecond}, upload {uploadBytesPerSecond}",
                rate(value.downloadBytesPerSecond), rate(value.uploadBytesPerSecond))
        return if (saved == live) tr("engine.local_recovery_rates.saved_and_live_transfer_limits_match",
            "Saved and live transfer limits match · {limits}",
            limits(saved))
        else tr("engine.local_recovery_rates.saved_transfer_limits_live_transfer_limits",
            "Saved transfer limits · {limits}\nLive transfer limits · {limits2}",
            limits(saved), limits(live))
    }
}

internal fun LocalTorrentEngine.reviewStoppedRates(owner: LocalFolderOwner): LocalRecoveryRates? =
    stoppedRecoveryRates(owner)?.second

/** Use the stopped handle fence. Never hold the engine monitor while waiting for its native alert. */
internal fun LocalTorrentEngine.checkpointRates(
    owner: LocalFolderOwner, reviewed: LocalRecoveryRates, current: () -> Boolean
): LocalCapResult {
    if (reviewed.saved == reviewed.live || !current()) return LocalCapResult.REFUSED
    val (row, rates) = stoppedRecoveryRates(owner) ?: return LocalCapResult.REFUSED
    if (rates != reviewed || !current()) return LocalCapResult.REFUSED
    var stale = false
    val confirmed = saveReviewedStop(row) {
        stale = reviewStoppedRates(owner) != reviewed || !current()
        !stale
    }
    if (stale) return LocalCapResult.REFUSED
    if (!confirmed) return LocalCapResult.UNKNOWN
    val after = reviewStoppedRates(owner) ?: return LocalCapResult.UNKNOWN
    return if (after.saved == reviewed.live && after.live == reviewed.live) LocalCapResult.SAVED
        else LocalCapResult.UNKNOWN
}
