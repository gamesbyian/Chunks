package io.github.gamesbyian.chunks.engine

import org.libtorrent4j.AddTorrentParams

/** Captures each JNI vector once and refuses a mismatched serialized roster. */
internal fun AddTorrentParams.savedTrackerRoster(): List<Pair<String, Int>>? {
    val urls = trackers
    val tiers = trackerTiers
    return if (urls.size == tiers.size) urls.zip(tiers) else null
}

/** Resume serialization may omit empty tiers. Compare the complete ordered groups including private URL paths. */
internal fun sameTrackerGroups(expected: List<Pair<String, Int>>, saved: List<Pair<String, Int>>): Boolean {
    fun groups(entries: List<Pair<String, Int>>) =
        entries.groupBy({ it.second }, { it.first }).toSortedMap().values.toList()
    return expected.size == saved.size && groups(expected) == groups(saved)
}

internal fun LocalTransferStatus.canRepairMissingTrackers() =
    stopped && metadataKnown && trackers?.total == 0 && !identityUnresolved &&
        (verifiedV2Identity == null || verifiedV2Identity.legacyLocator() == infoHash) && nativeReviewToken.isNotBlank() &&
        !automaticallyManaged && !waitingForSlot && !stopsAfterCheck

internal fun LocalTransferStatus.matchesTrackerRepair(review: LocalTransferStatus) =
    canRepairMissingTrackers() && review.canRepairMissingTrackers() &&
        infoHash == review.infoHash && verifiedV2Identity == review.verifiedV2Identity && savePath == review.savePath &&
        nativeReviewToken == review.nativeReviewToken
