package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.security.MessageDigest
import java.util.Locale

/** A provisional native locator can navigate to a row, but cannot own private records. */
internal fun localTransferKey(transfer: LocalTransferStatus): UnifiedTransferKey? =
    if (!transfer.metadataKnown || transfer.identityUnresolved) null
    else runCatching { UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, transfer) }.getOrNull()

internal fun LocalTransferStatus.localRecordIdentity(): String =
    UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, this).storedIdentity()

/** Policy journals keep the existing v1 spelling. An unresolved registration
 * cannot own a digest or inherit a bound transfer's counters or Resume override. */
internal fun LocalTransferStatus.pauseJournalKey(): String = when {
    !metadataKnown || identityUnresolved -> "pending:$infoHash:$nativeReviewToken"
    verifiedV2Identity != null -> localRecordIdentity()
    else -> infoHash
}

private val singleDigest = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

/**
 * Preserve the stored single-digest keys byte for byte. A hybrid is a separate,
 * versioned owner. Never fall back to a note or receipt under either alias alone.
 */
internal fun privateTransferRecordKey(scope: String, storedIdentity: String): String {
    require(scope.isNotBlank() && scope.length <= 8192) { "Invalid exact client scope" }
    val owner = if (singleDigest.matches(storedIdentity)) storedIdentity.uppercase(Locale.ROOT)
    else {
        val pair = requireNotNull(TorrentIdentity.decode(storedIdentity)) { "Invalid exact transfer identity" }
        require(pair.v1 != null && pair.v2 != null) { "Expected both hybrid digests" }
        pair.encode()
    }
    return MessageDigest.getInstance("SHA-256").digest((scope + "\u0000" + owner).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
