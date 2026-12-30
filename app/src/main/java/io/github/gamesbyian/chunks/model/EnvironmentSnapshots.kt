package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.security.MessageDigest
import java.util.Locale

/**
 * Builds read-only [EnvironmentTransferSnapshot]s from the observations the
 * local and server screens already hold. Identity is the stable environment
 * ID: "local", or the saved server profile ID (SHA-256 of endpoint + NUL +
 * exact HTTP auth username, the same key remembered profiles and seeding rules use).
 */
object EnvironmentSnapshots {
    val LOCAL = EnvironmentId(EnvironmentId.LOCAL_VALUE)

    /** Read-on-demand server inventories are not live indefinitely after a successful fetch. */
    const val SERVER_INVENTORY_FRESH_MS = 120_000L

    /** A missing timestamp remains unconfirmed; a future one fails closed after a clock change. */
    fun serverInventoryIsOutOfDate(observedAtEpochMillis: Long?, nowEpochMillis: Long): Boolean =
        observedAtEpochMillis != null && (observedAtEpochMillis < 0 || nowEpochMillis < observedAtEpochMillis ||
            nowEpochMillis - observedAtEpochMillis > SERVER_INVENTORY_FRESH_MS)

    /** The ID for an authenticated alias scope (endpoint + NUL + username); null if malformed. */
    fun serverIdOfAliasScope(aliasScope: String): EnvironmentId? {
        val separator = aliasScope.indexOf('\u0000')
        if (separator <= 0 || separator != aliasScope.lastIndexOf('\u0000')) return null
        return serverId(aliasScope.substring(0, separator), aliasScope.substring(separator + 1))
    }

    // The authenticated HTTP username is opaque: spaces, case and leading/trailing
    // whitespace can distinguish principals even on the same RPC endpoint.
    // Trim only surrounding URL-input whitespace, never the authenticated user.
    fun serverId(endpoint: String, username: String): EnvironmentId = EnvironmentId(
        MessageDigest.getInstance("SHA-256")
            .digest((endpoint.trim() + "\u0000" + username).toByteArray(Charsets.UTF_8)).toHexString())

    /**
     * A privacy-locked local list reports no rows at all. [confirmed] is false
     * until at least one native list read has been accepted; an initial empty
     * list is not an observed empty engine.
     */
    fun local(
        frame: LocalInventoryFrame<LocalTransferStatus>,
        confirmed: Boolean,
        locked: Boolean,
        observedAtEpochMillis: Long?
    ): EnvironmentTransferSnapshot {
        if (locked) return EnvironmentTransferSnapshot(LOCAL, EnvironmentAvailability.LOCKED,
            inventoryComplete = false, observedAtEpochMillis = null, transfers = emptyList())
        val (rows, clean) = accept(frame.entries, LocalTransferStatus::infoHash) {
            UnifiedTransferObservations.fromLocal(LOCAL, it)
        }
        return EnvironmentTransferSnapshot(LOCAL,
            if (frame.stale) EnvironmentAvailability.STALE else EnvironmentAvailability.LIVE,
            inventoryComplete = confirmed && clean && observedAtEpochMillis != null,
            observedAtEpochMillis = observedAtEpochMillis,
            transfers = rows)
    }

    /**
     * [connected] is false when the profile is saved but not signed in this
     * session; its rows are not shown as live. A server list is complete only
     * when loaded from rTorrent's full "main" view, not a filtered view.
     */
    fun server(
        environment: EnvironmentId,
        transfers: List<RemoteTransfer>,
        connected: Boolean,
        stale: Boolean,
        locked: Boolean,
        fullView: Boolean,
        observedAtEpochMillis: Long?,
        nowEpochMillis: Long = System.currentTimeMillis()
    ): EnvironmentTransferSnapshot {
        if (locked || !connected) return EnvironmentTransferSnapshot(environment,
            if (locked) EnvironmentAvailability.LOCKED else EnvironmentAvailability.OFFLINE,
            inventoryComplete = false, observedAtEpochMillis = null, transfers = emptyList())
        val (rows, clean) = accept(transfers, RemoteTransfer::hash) {
            UnifiedTransferObservations.fromRTorrent(environment, it)
        }
        return EnvironmentTransferSnapshot(environment,
            if (stale || serverInventoryIsOutOfDate(observedAtEpochMillis, nowEpochMillis))
                EnvironmentAvailability.STALE else EnvironmentAvailability.LIVE,
            inventoryComplete = fullView && clean && observedAtEpochMillis != null,
            observedAtEpochMillis = observedAtEpochMillis, transfers = rows)
    }

    /**
     * Rows with an invalid hash, or a hash reported twice by one source, are
     * dropped rather than guessed at, and the inventory is marked incomplete.
     */
    private fun <T> accept(
        items: List<T>, locator: (T) -> String, convert: (T) -> UnifiedTransferObservation
    ): Pair<List<UnifiedTransferObservation>, Boolean> {
        // Distinct full keys can share a native locator. Neither can be sent
        // to a command adapter that would address both by the same locator.
        val locators = HashSet<String>()
        val duplicateLocators = HashSet<String>()
        val normalized = items.map { item ->
            locator(item).lowercase(Locale.ROOT).also { if (!locators.add(it)) duplicateLocators.add(it) }
        }
        val keys = HashSet<UnifiedTransferKey>()
        val duplicateKeys = HashSet<UnifiedTransferKey>()
        val accepted = ArrayList<UnifiedTransferObservation>(items.size)
        items.forEachIndexed { index, item ->
            if (normalized[index] in duplicateLocators) return@forEachIndexed
            val row = runCatching { convert(item) }.getOrNull() ?: return@forEachIndexed
            if (keys.add(row.key)) accepted.add(row) else duplicateKeys.add(row.key)
        }
        if (duplicateKeys.isNotEmpty()) accepted.removeAll { it.key in duplicateKeys }
        return accepted to (accepted.size == items.size)
    }
}
