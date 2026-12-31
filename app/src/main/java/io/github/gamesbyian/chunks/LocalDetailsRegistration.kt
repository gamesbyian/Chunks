package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation

/** The exact Local owner of the shown Details, including its registration, full identity and Place. */
internal fun LocalDetailsPort.sourceOwner(
    expected: UnifiedTransferObservation, requireMetadata: Boolean = true
): LocalTransferStatus? {
    val identity = expected.key.identity
    if (expected.key.environment != EnvironmentSnapshots.LOCAL || expected.localRegistration.isNullOrBlank() ||
        expected.localIdentityUnresolved) return null
    val key = identity.legacyLocator()
    return registrationStatus(key, identity)?.takeIf {
        (!requireMetadata || it.metadataKnown) && it.infoHash == key &&
            it.verifiedV2Identity == identity.takeIf { id -> id.v2 != null } &&
            !it.identityUnresolved && it.nativeReviewToken == expected.localRegistration &&
            it.savePath == expected.reportedSaveFolder
    }
}

/** Bracket source facts with the same exact registration and Place. */
internal fun <T> LocalDetailsPort.readVerifiedSources(expected: UnifiedTransferObservation, read: (String) -> T?): T? {
    val row = sourceOwner(expected) ?: return null
    return read(row.infoHash)?.takeIf { sourceOwner(expected) != null }
}

/** Read a native seeding flag between owner checks. Upload-only also explains a pending metadata hold. */
internal fun <T : Any> LocalDetailsPort.readSeedSetting(
    hash: String, expected: UnifiedTransferObservation?, sample: (String) -> T?
): Pair<LocalTransferStatus, T>? {
    if (expected != null && expected.key.infoHash != hash) return null
    fun read(): LocalTransferStatus? =
        if (expected != null) sourceOwner(expected, requireMetadata = false)
        else registrationStatus(hash)?.takeIf {
            it.infoHash == hash && !it.identityUnresolved && it.nativeReviewToken.isNotBlank()
        }
    val before = read() ?: return null
    val value = sample(before.infoHash) ?: return null
    val now = read() ?: return null
    if (now.nativeReviewToken != before.nativeReviewToken || now.savePath != before.savePath ||
        now.verifiedV2Identity != before.verifiedV2Identity) return null
    return now to value
}
