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

private fun LocalTorrentEngine.stoppedOwner(owner: LocalFolderOwner): LocalTransferStatus? {
    val key = owner.identity.legacyLocator()
    if (owner.token.isBlank() || owner.place.isBlank()) return null
    return status(key)?.takeIf {
        it.stopped && !it.automaticallyManaged && !it.waitingForSlot && !it.stopsAfterCheck &&
            it.metadataKnown && !it.identityUnresolved && it.error == null &&
            it.state in setOf(LocalTransferState.DOWNLOADING, LocalTransferState.FINISHED, LocalTransferState.SEEDING) &&
            it.nativeReviewToken == owner.token && it.savePath == owner.place &&
            readVerifiedInfohashes(key) == LocalVerifiedInfohashes(owner.identity, owner.token)
    }
}

internal fun LocalTorrentEngine.reviewStoppedRates(owner: LocalFolderOwner): LocalRecoveryRates? = synchronized(this) {
    stoppedOwner(owner) ?: return null
    val record = recoveryRecord(LocalVerifiedInfohashes(owner.identity, owner.token)) ?: return null
    record.rates.takeUnless { record.pending || record.prior }
}

/** Use the stopped handle fence. Never hold the engine monitor while waiting for its native alert. */
internal fun LocalTorrentEngine.checkpointRates(
    owner: LocalFolderOwner, reviewed: LocalRecoveryRates, current: () -> Boolean
): LocalCapResult {
    val row = synchronized(this) {
        if (reviewed.saved == reviewed.live || !current() || reviewStoppedRates(owner) != reviewed ||
            !current()) return LocalCapResult.REFUSED
        stoppedOwner(owner) ?: return LocalCapResult.REFUSED
    }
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
