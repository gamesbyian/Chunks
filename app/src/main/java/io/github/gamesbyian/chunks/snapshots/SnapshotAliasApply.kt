package io.github.gamesbyian.chunks.snapshots

import io.github.gamesbyian.chunks.TransferAliasStore
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.AliasReviewWrite
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RemoteTransfer

/** Only entered through the separate settings action after a fresh exact Local observation. */
internal fun applyLocalSnapshotAlias(
    aliases: TransferAliasStore,
    entry: SnapshotRestorePreviewV1.Entry,
    observed: LocalTransferStatus?
): String {
    val alias = entry.displayAlias
    val hash = entry.infoHashV1
    if (alias == null || entry.decision != SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ||
        observed?.infoHash != hash || !observed.metadataKnown || observed.identityUnresolved ||
        observed.verifiedV2Identity != null || observed.name != entry.originalName) {
        return "The exact Local transfer could not be confirmed. No alias was applied."
    }
    return when (restoreMissingAlias(aliases, TransferCollectionStore.LOCAL_ENGINE_SCOPE, entry, alias)) {
        AliasRestore.ALREADY_SAVED -> "This transfer already has the saved alias."
        AliasRestore.EXISTING -> "An existing alias was kept. No alias was replaced."
        AliasRestore.VERIFIED -> "Saved alias verified on this device."
        AliasRestore.UNCONFIRMED -> "Alias application could not be verified. Check transfer Details."
    }
}

/** Exact-account, device-local alias operation after independent observed identity.
 * No rTorrent command, file rename or transfer-state mutation occurs. */
internal fun applyRemoteSnapshotAlias(
    aliases: TransferAliasStore, accountScope: String,
    entry: SnapshotRestorePreviewV1.Entry, observed: RemoteTransfer?
): String {
    val alias = entry.displayAlias
    val hash = entry.infoHashV1
    if (EnvironmentSnapshots.serverIdOfAliasScope(accountScope) == null ||
        alias == null || alias == entry.originalName ||
        entry.decision != SnapshotRestorePreviewV1.Decision.ALREADY_PRESENT ||
        observed == null || !observed.hash.equals(hash, ignoreCase = true) ||
        observed.name != entry.originalName)
        return "The exact account and original transfer could not be confirmed. No alias was applied."
    return when (restoreMissingAlias(aliases, accountScope, entry, alias)) {
        AliasRestore.ALREADY_SAVED -> "This account already uses the saved alias."
        AliasRestore.EXISTING -> "This account's existing alias was kept. No alias was replaced."
        AliasRestore.VERIFIED -> "Saved remote display alias verified on this device."
        AliasRestore.UNCONFIRMED -> "Alias save could not be verified. Inspect this transfer in Details."
    }
}

private enum class AliasRestore { ALREADY_SAVED, EXISTING, VERIFIED, UNCONFIRMED }

/** Both callers independently proved the original registration and may only fill an unset label. */
private fun restoreMissingAlias(
    aliases: TransferAliasStore, scope: String, entry: SnapshotRestorePreviewV1.Entry, alias: String
): AliasRestore {
    val hash = entry.infoHashV1
    fun observedAlias() = runCatching { aliases.get(scope, hash) }.getOrNull()
    val existing = observedAlias()
    if (existing == alias) return AliasRestore.ALREADY_SAVED
    if (existing != null) return AliasRestore.EXISTING
    val saved = runCatching {
        aliases.saveReviewedBatch(scope, listOf(AliasReviewWrite(hash, entry.originalName, alias)))
    }.getOrDefault(false)
    val after = observedAlias()
    return when {
        saved && after == alias -> AliasRestore.VERIFIED
        after != null && after != alias -> AliasRestore.EXISTING
        else -> AliasRestore.UNCONFIRMED
    }
}
