package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalTransferState

/**
 * Observed (not inferred) growth of a torrent's libtorrent counters.
 *
 * Only call after a genuinely fresh admitted native inventory observation.
 * This never polls JNI or starts transfers. A new process, rolled-back clock,
 * changed torrent identity or counter reset cannot reuse an old baseline.
 */
internal class LocalProgressHistory(
    private val maxTracked: Int = 512,
    private val horizonMs: Long = 60_000L,
    private val minWindowMs: Long = 3_000L
) {
    init {
        require(maxTracked in 1..4096)
        require(minWindowMs > 0 && horizonMs >= minWindowMs)
    }

    internal data class ObservedDelta(
        val seconds: Long,
        val verifiedBytes: Long,
        val peerPayloadBytes: Long,
        val uploadedBytes: Long,
        val peersNow: Int,
        val metadataKnown: Boolean
    )

    private class Point(item: LocalTransferStatus, at: Long) {
        var millis = at
            private set
        var verifiedBytes = item.doneBytes
            private set
        var peerPayloadBytes = item.payloadDownloadedBytes
            private set
        var uploadedBytes = item.payloadUploadedBytes
            private set

        fun precedes(item: LocalTransferStatus, at: Long): Boolean =
            millis < at && verifiedBytes <= item.doneBytes &&
                peerPayloadBytes <= item.payloadDownloadedBytes && uploadedBytes <= item.payloadUploadedBytes

        fun observe(item: LocalTransferStatus, at: Long) {
            millis = at
            verifiedBytes = item.doneBytes
            peerPayloadBytes = item.payloadDownloadedBytes
            uploadedBytes = item.payloadUploadedBytes
        }
    }

    private class Window(item: LocalTransferStatus, at: Long) {
        val first = Point(item, at)
        val last = Point(item, at)
        private val identity = item.verifiedV2Identity
        private val registration = item.nativeReviewToken
        private val place = item.savePath
        private val wanted = item.wantedBytes
        private val phase = item.state
        private val waiting = item.payloadWaitReason()

        fun matches(item: LocalTransferStatus): Boolean =
            identity == item.verifiedV2Identity && registration == item.nativeReviewToken &&
                place == item.savePath && wanted == item.wantedBytes && phase == item.state &&
                waiting == item.payloadWaitReason()
    }

    private val history = HashMap<String, Window>()

    fun clear() = history.clear()

    /**
     * Each accepted whole-list sample is one frame. The response only includes
     * hashes present in this specific fresh frame, never stale prior records.
     */
    fun observe(items: List<LocalTransferStatus>, elapsedMs: Long): Map<String, ObservedDelta> {
        val seen = HashSet<String>()
        if (elapsedMs < 0 || items.size > maxTracked || items.any { !seen.add(it.infoHash) }) {
            clear()
            return emptyMap()
        }
        history.keys.retainAll(seen)
        val result = LinkedHashMap<String, ObservedDelta>()
        for (item in items) {
            val hash = item.infoHash
            if (!validLocator(hash) ||
                item.identityUnresolved || item.verifiedV2Identity?.let { it.v2 == null || it.legacyLocator() != hash } == true ||
                item.wantedBytes < 0 || item.doneBytes < 0 || item.payloadDownloadedBytes < 0 ||
                item.payloadUploadedBytes < 0) {
                history.remove(hash)
                continue
            }
            val existing = history[hash]
            if (existing == null || !existing.matches(item) || !existing.last.precedes(item, elapsedMs)) {
                history[hash] = Window(item, elapsedMs)
                continue
            }
            val first = existing.first
            val elapsed = elapsedMs - first.millis
            existing.last.observe(item, elapsedMs)
            if (elapsed > horizonMs) {
                // An old counter sample cannot provide a bounded-rate claim.
                first.observe(item, elapsedMs)
                continue
            }
            if (elapsed < minWindowMs) continue
            val verifiedGrowth = item.doneBytes - first.verifiedBytes
            val peerGrowth = item.payloadDownloadedBytes - first.peerPayloadBytes
            val uploadGrowth = item.payloadUploadedBytes - first.uploadedBytes
            result[hash] = ObservedDelta(
                seconds = elapsed / 1_000L,
                verifiedBytes = verifiedGrowth,
                peerPayloadBytes = peerGrowth,
                uploadedBytes = uploadGrowth,
                peersNow = item.peers,
                metadataKnown = item.metadataKnown
            )
        }
        return result
    }

    private fun validLocator(hash: String) = (hash.length == 40 || hash.length == 64) &&
        hash.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
}

private enum class PayloadWaitReason(val message: String) {
    ERROR("Check the transfer error in Details."),
    FILE_SELECTION("Waiting for file selection."),
    QUEUE_SLOT("Waiting for an automatic queue slot."),
    STOPPED("The transfer is stopped."),
    CHECKING("Checking local files."),
    METADATA("Waiting for torrent metadata."),
    UPLOAD_ONLY("Upload-only mode prevents new download requests."),
    NO_PAYLOAD("No payload bytes selected."),
    COMPLETE("Selected files are complete."),
    UNKNOWN("Download activity is unknown.")
}

/** Describe current native evidence only. A flat counter alone does not identify a fault. */
internal fun LocalTransferStatus.payloadWait(): String? = payloadWaitReason()?.message

private fun LocalTransferStatus.payloadWaitReason(): PayloadWaitReason? = when {
    error != null -> PayloadWaitReason.ERROR
    selectionHeld -> PayloadWaitReason.FILE_SELECTION
    waitingForSlot -> PayloadWaitReason.QUEUE_SLOT
    stopped -> PayloadWaitReason.STOPPED
    stopsAfterCheck || state == LocalTransferState.CHECKING -> PayloadWaitReason.CHECKING
    !metadataKnown || state == LocalTransferState.DOWNLOADING_METADATA -> PayloadWaitReason.METADATA
    uploadOnly -> PayloadWaitReason.UPLOAD_ONLY
    wantedBytes == 0L -> PayloadWaitReason.NO_PAYLOAD
    state == LocalTransferState.FINISHED || state == LocalTransferState.SEEDING ||
        doneBytes == wantedBytes -> PayloadWaitReason.COMPLETE
    state != LocalTransferState.DOWNLOADING -> PayloadWaitReason.UNKNOWN
    else -> null
}
