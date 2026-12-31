package io.github.gamesbyian.chunks.engine

internal data class LocalRecoveryRates(val saved: LocalRateLimits, val live: LocalRateLimits) {
    fun describe(): String {
        fun rate(bytes: Int) = if (bytes == 0) "no cap" else "$bytes B/s"
        fun limits(value: LocalRateLimits) =
            "download ${rate(value.downloadBytesPerSecond)}, upload ${rate(value.uploadBytesPerSecond)}"
        return if (saved == live) "Saved and live transfer limits match · ${limits(saved)}"
        else "Saved transfer limits · ${limits(saved)}\nLive transfer limits · ${limits(live)}"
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
