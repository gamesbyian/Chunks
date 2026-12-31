package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import java.security.MessageDigest
import java.util.Locale
import io.github.gamesbyian.chunks.l10n.tr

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

/**
 * Match a planned pause to a unique full owner and native locator. No inventory index is needed
 * when neither data nor storage policy has a pause to request.
 */
internal fun reviewedPauseTargets(
    inventory: List<LocalTransferStatus>, requested: List<String>
): List<LocalTransferStatus> {
    if (requested.isEmpty()) return emptyList()
    val owners = requested.toSet()
    val matched = HashMap<String, LocalTransferStatus?>()
    for (row in inventory) {
        val owner = row.pauseJournalKey()
        if (owner in owners) matched[owner] = if (owner in matched) null else row
    }
    val targets = owners.mapNotNull { matched[it]?.takeIf { row -> row.nativeReviewToken.isNotBlank() } }
    if (targets.isEmpty()) return targets
    val locators = targets.mapTo(HashSet()) { it.infoHash }
    val counts = inventory.asSequence().map { it.infoHash }.filter { it in locators }.groupingBy { it }.eachCount()
    return targets.filter { counts[it.infoHash] == 1 }
}

private val singleDigest = Regex("(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})")

/**
 * Preserve the stored single-digest keys byte for byte. A hybrid is a separate,
 * versioned owner. Never fall back to a note or receipt under either alias alone.
 */
internal fun privateTransferRecordKey(
    scope: String, storedIdentity: String, digest: MessageDigest = MessageDigest.getInstance("SHA-256")
): String {
    require(scope.isNotBlank() && scope.length <= 8192) { tr("common.invalid_exact_client_scope", "Invalid exact client scope") }
    val owner = if (singleDigest.matches(storedIdentity)) storedIdentity.uppercase(Locale.ROOT)
    else {
        val pair = requireNotNull(TorrentIdentity.decode(storedIdentity)) { tr("private_transfer_record_key.invalid_exact_transfer_identity",
            "Invalid exact transfer identity") }
        require(pair.v1 != null && pair.v2 != null) { tr("private_transfer_record_key.expected_both_hybrid_digests",
            "Expected both hybrid digests") }
        pair.encode()
    }
    return digest.digest((scope + "\u0000" + owner).toByteArray(Charsets.UTF_8)).toHexString()
}
