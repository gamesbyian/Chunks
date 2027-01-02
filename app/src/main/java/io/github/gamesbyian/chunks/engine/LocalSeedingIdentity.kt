package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.seeding.SeedingController

/** Local policy ownership follows the same single digest / encoded pair convention as Details. */
internal fun LocalTransferStatus.seedingIdentity(): String? {
    if (identityUnresolved || !metadataKnown || nativeReviewToken.isBlank()) return null
    val full = verifiedV2Identity ?: return infoHash
    if (full.legacyLocator() != infoHash) return null
    return if (full.v1 == null) full.v2 else full.encode()
}

internal fun LocalTransferStatus.seedingFacts(owner: String) =
    SeedingController.Facts(owner, addedAtEpochMillis ?: 0L, trackerUrls = null, isPrivate = null)

/** An occupied legacy slot can veto automation, never supply an assignment for another owner. */
internal fun legacySeedingLocator(owner: String): String? =
    if (owner.length == 64 && owner.all { it in "0123456789abcdef" }) owner.take(40)
    else TorrentIdentity.decode(owner)?.takeIf { it.v2 != null }?.legacyLocator()

/** The spelling of this exact transfer that private records on the device are kept under. */
internal fun LocalTransferStatus.localRecordIdentity(): String =
    UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, this).storedIdentity()
