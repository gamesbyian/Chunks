package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.security.MessageDigest

/**
 * Builds read-only [EnvironmentTransferSnapshot]s from the observations the
 * local and server screens already hold. Identity is the stable environment
 * ID: "local", or the saved server profile ID (SHA-256 of endpoint + NUL +
 * exact HTTP auth username, the same key remembered profiles and seeding rules use).
 */
object EnvironmentSnapshots {
    val LOCAL = EnvironmentId("local")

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
            .digest((endpoint.trim() + "\u0000" + username).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) })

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
        val (rows, clean) = accept(frame.entries.map { it.infoHash to it }) {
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
        val (rows, clean) = accept(transfers.map { it.hash to it }) {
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
    private fun <T> accept(items: List<Pair<String, T>>, convert: (T) -> UnifiedTransferObservation):
        Pair<List<UnifiedTransferObservation>, Boolean> {
        // Even distinct full keys may share a native locator. Never expose
        // either row to a command adapter that would address both by that locator.
        val counts = items.groupingBy { it.first.lowercase(java.util.Locale.ROOT) }.eachCount()
        val converted = items.mapNotNull { (locator, item) ->
            if (counts[locator.lowercase(java.util.Locale.ROOT)] != 1) null
            else runCatching { convert(item) }.getOrNull()
        }
        val keys = converted.groupingBy { it.key }.eachCount()
        val unique = converted.filter { keys[it.key] == 1 }
        return unique to (unique.size == items.size)
    }
}
