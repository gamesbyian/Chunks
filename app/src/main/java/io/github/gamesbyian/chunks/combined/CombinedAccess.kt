package io.github.gamesbyian.chunks.combined

import io.github.gamesbyian.chunks.CombinedReadOnlyProtocolProfile
import io.github.gamesbyian.chunks.CombinedSavedProfile
import io.github.gamesbyian.chunks.CombinedServerSource
import io.github.gamesbyian.chunks.SavedServerListing
import io.github.gamesbyian.chunks.TransferCollectionStore
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import io.github.gamesbyian.chunks.savedListingIsStale

/**
 * Which exact accounts the all-clients list may read and show now. Every answer follows from the signed-in account,
 * the saved accounts whose stored identity still matches, and each one's own lock. Nothing here reads or draws.
 */
internal class CombinedAccess(
    val serverScope: String?,
    val savedProfiles: List<CombinedSavedProfile>,
    val protocolProfiles: List<CombinedReadOnlyProtocolProfile>,
    val localVisible: Boolean,
    val serverVisible: Boolean?,
    val savedVisible: Map<EnvironmentId, Boolean>,
    val protocolVisible: Set<EnvironmentId>,
    /** Saved profiles whose stored identity matches their account, with that account. */
    val verifiedSaved: Map<EnvironmentId, String>
) {
    val serverId: EnvironmentId? = serverScope?.let(EnvironmentSnapshots::serverIdOfAliasScope)

    /** Only a verified saved account with a visible policy may publish a read. */
    val activeSaved: Map<EnvironmentId, String> = savedProfiles.mapNotNull { profile ->
        val id = EnvironmentId(profile.id)
        verifiedSaved[id]?.takeIf {
            id != serverId && it == profile.aliasScope && profile.listOnly != null && savedVisible[id] == true
        }?.let { id to it }
    }.toMap()

    val invalidSaved: Set<EnvironmentId> = savedProfiles.mapNotNull { profile ->
        EnvironmentId(profile.id).takeIf {
            it != serverId && profile.aliasScope != null && verifiedSaved[it] != profile.aliasScope
        }
    }.toSet()

    val loadable: List<CombinedSavedProfile> = savedProfiles.filter { profile ->
        profile.listOnly != null && profile.aliasScope != null && activeSaved[EnvironmentId(profile.id)] == profile.aliasScope
    }

    /**
     * The owner whose names, folders and receipts belong to each client, only while it may be shown. A changed account
     * or lock makes an earlier owner unusable at once, before any new read has finished.
     */
    val aliasScopes: Map<EnvironmentId, String> = buildMap {
        if (localVisible) put(EnvironmentSnapshots.LOCAL, TransferCollectionStore.LOCAL_ENGINE_SCOPE)
        if (serverId != null && serverScope != null && serverVisible == true) put(serverId, serverScope)
        for (profile in protocolProfiles) if (profile.environment in protocolVisible) put(profile.environment, profile.aliasScope)
        for (profile in savedProfiles) {
            val scope = profile.aliasScope ?: continue
            val id = EnvironmentId(profile.id)
            if (id != serverId && savedVisible[id] == true && activeSaved[id] == scope &&
                EnvironmentSnapshots.serverIdOfAliasScope(scope) == id) put(id, scope)
        }
    }

    /**
     * A selection and its confirmation belong to this. They end with any change of account, lock or grant; selections
     * outlast a visit to another app, and an armed confirmation ends with every departure on its own.
     */
    fun batchIdentity(authenticatedSession: Any?, visibilityRevision: Int) = CombinedBatchIdentity(
        signedInServer = serverId,
        authenticatedScope = serverScope,
        authenticatedSession = authenticatedSession,
        savedScopes = (savedProfiles.map { it.id to it.aliasScope } +
            protocolProfiles.map { it.id to it.identityWitness }).sortedBy { it.first },
        visibilityRevision = visibilityRevision,
        localVisible = localVisible,
        serverVisible = serverVisible,
        savedVisibility = (savedVisible.map { (id, visible) -> id.value to visible } +
            protocolProfiles.map { it.id to (it.environment in protocolVisible) }).sortedBy { it.first }
    )

    /** The device, the signed-in server and the saved servers as they may be shown, each with how far it can be trusted. */
    fun sources(
        local: CombinedLocalRead,
        server: CombinedServerSource?,
        listings: Map<EnvironmentId, SavedServerListing>,
        /** A command is under way, so every list a command can reach shows the state from before it. */
        commandInFlight: Boolean,
        localFenced: Boolean,
        /** The real clock, not the screen's ticker, so that a read between ticks is not taken for one from the future. */
        now: Long
    ): List<EnvironmentTransferSnapshot> = buildList {
        add(if (local.running || local.confirmed) EnvironmentSnapshots.local(
            local.frame.copy(stale = local.frame.stale || localFenced || commandInFlight), local.confirmed,
            locked = !localVisible, observedAtEpochMillis = local.observedAt)
        else EnvironmentTransferSnapshot(EnvironmentSnapshots.LOCAL,
            if (localVisible) EnvironmentAvailability.OFFLINE else EnvironmentAvailability.LOCKED, false, null, emptyList()))
        if (server != null && serverId != null) add(EnvironmentSnapshots.server(serverId, server.transfers, connected = true,
            stale = server.stale || commandInFlight, locked = serverVisible != true, fullView = server.fullView,
            observedAtEpochMillis = server.observedAtEpochMillis, nowEpochMillis = now))
        for (profile in savedProfiles) {
            val id = EnvironmentId(profile.id)
            if (id == serverId) continue
            val listing = activeSaved[id]?.let { witness -> listings[id]?.takeIf { it.sourceAliasScope == witness } }
            val observed = listing?.observedAtEpochMillis
            add(EnvironmentSnapshots.server(id, listing?.transfers.orEmpty(), connected = observed != null,
                stale = listing?.let { savedListingIsStale(it, now) } == true,
                locked = savedVisible[id] == false, fullView = true, observedAtEpochMillis = observed, nowEpochMillis = now))
        }
    }
}

/** What the list last read from the engine on this device. */
internal class CombinedLocalRead(val frame: LocalInventoryFrame<LocalTransferStatus>, val confirmed: Boolean, val running: Boolean, val observedAt: Long?)

internal data class CombinedBatchIdentity(
    val signedInServer: EnvironmentId?,
    val authenticatedScope: String?,
    val authenticatedSession: Any?,
    val savedScopes: List<Pair<String, String?>>,
    val visibilityRevision: Int,
    val localVisible: Boolean,
    val serverVisible: Boolean?,
    val savedVisibility: List<Pair<String, Boolean>>
)
