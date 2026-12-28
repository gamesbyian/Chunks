package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey

/** A verified Add key alone is insufficient: this exact source must also have observed it. */
internal fun combinedAddedTransferHidden(
    added: UnifiedTransferKey?,
    sources: List<EnvironmentTransferSnapshot>,
    shown: List<UnifiedTransferKey>
): Boolean = added != null && added !in shown && sources.any { source ->
    source.environment == added.environment && source.canClaimCompleteLiveInventory &&
        source.transfers.any { it.key == added }
}
