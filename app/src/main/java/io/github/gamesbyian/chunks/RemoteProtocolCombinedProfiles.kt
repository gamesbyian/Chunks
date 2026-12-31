package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The one read-only bridge from separately encrypted typed profiles to the
 * existing canonical Transfers catalog. A stored password is never copied to
 * a display row. The stored identity is checked against the authenticated
 * result on EVERY read, including background refresh after process restart.
 */
internal object RemoteProtocolCombinedProfiles {
    fun roster(
        profiles: List<RememberedRemoteProtocolProfiles.Profile>,
        transient: CombinedReadOnlyProtocolProfile?
    ): List<CombinedReadOnlyProtocolProfile> {
        val saved = saved(profiles)
        if (transient == null) return saved
        // A saved BiglyBT account grants inspection only. A separate challenged
        // read of that same verification can open Transfers with stopped Add.
        val shadowed = profiles.any {
            it.id == transient.id &&
                (transient.backend != RemoteBackendKind.BIGLYBT ||
                    it.lastVerifiedAtMillis != transient.verifiedAtMillis)
        }
        return if (shadowed) saved else saved + transient
    }

    /** Keep the exact saved account or the exact live remember-off connection. */
    inline fun ownerCurrent(
        profile: CombinedReadOnlyProtocolProfile,
        expectedSaved: RememberedRemoteProtocolProfiles.Profile?,
        currentSaved: RememberedRemoteProtocolProfiles.Profile?,
        expectedTransient: CombinedReadOnlyProtocolProfile?,
        currentTransient: () -> CombinedReadOnlyProtocolProfile?
    ): Boolean =
        if (expectedSaved != null) currentSaved == expectedSaved &&
            profile.verifiedAtMillis == expectedSaved.lastVerifiedAtMillis
        else currentSaved == null && profile === expectedTransient && currentTransient() === expectedTransient

    fun copyTargets(
        profiles: List<CombinedReadOnlyProtocolProfile>,
        savedProfile: (String) -> RememberedRemoteProtocolProfiles.Profile?
    ): List<ProtocolMoveTarget> = profiles.mapNotNull { profile ->
        val saved = savedProfile(profile.id)
        val current = {
            saved != null && saved.lastVerifiedAtMillis == profile.verifiedAtMillis &&
                savedProfile(profile.id) == saved
        }
        // BiglyBT uses the saved feed-intake permission and reads the client as it runs now.
        if (profile.backend == RemoteBackendKind.BIGLYBT)
            saved?.let { AdditionalClientFeedIntake.copyTarget(it, current) }
        else profile.addOperations?.let { create ->
            ProtocolMoveTarget(profile.id, profile.label, connectionWitness = profile.identityWitness,
                ownerCurrent = current, createOperations = create)
        }
    }.distinctBy { it.id }

    private fun ariaAdd(id: String, endpoint: String, secret: String): () -> ClientOperations = {
        val owner = RemoteCredentialLock.capture()
        ClientOperations(Aria2Rpc(endpoint, secret).AddClient(id) { RemoteCredentialLock.current(owner) })
    }

    private fun hostOf(endpoint: String): String? =
        runCatching { java.net.URI(endpoint).host?.removeSurrounding("[", "]") }.getOrNull()

    fun saved(
        profiles: List<RememberedRemoteProtocolProfiles.Profile>,
        reader: RemoteProtocolReadOnlyClient = RemoteProtocolReadOnlyClient()
    ): List<CombinedReadOnlyProtocolProfile> = profiles.mapNotNull { profile ->
        // XMWebUI returns a possibly truncated locator. Never invent an empty LIVE roster.
        if (profile.backend == RemoteBackendKind.BIGLYBT) return@mapNotNull null
        val exactId = RemoteBackendIdentity.of(
            profile.backend, profile.credentials.endpoint,
            profile.credentials.username, profile.delugeDaemonHostId
        ).value
        require(profile.id == exactId && profile.backend != RemoteBackendKind.RTORRENT) {
            tr("remote_protocol_combined_profiles.a_saved_remote_protocol_profile_must_retain",
                "A saved remote protocol profile must retain its exact client identity")
        }
        CombinedReadOnlyProtocolProfile(
            id = profile.id, backend = profile.backend, label = profile.label,
            verifiedAtMillis = profile.lastVerifiedAtMillis, host = hostOf(profile.credentials.endpoint),
            inspect = {
                val result = reader.inspect(RemoteProtocolReadOnlyClient.Configuration(
                    profile.backend, profile.credentials, profile.delugeDaemonHostId
                ))
                if (result.environment.value != exactId || result.backend != profile.backend) {
                    throw IOException(tr("remote_protocol_combined_profiles.a_saved_remote_client_response_belonged_to",
                        "A saved remote client response belonged to another profile"))
                }
                CombinedReadOnlyProtocolReceipt(
                    result.backend, result.snapshot, result.capabilities, result.registration, ariaRuleCaps = result.ariaRuleCaps
                )
            },
            addOnly = if (profile.backend == RemoteBackendKind.ARIA2) ariaAdd(exactId, profile.credentials.endpoint, profile.credentials.password) else null,
            operations = if (profile.backend == RemoteBackendKind.ARIA2) null else ({
                ClientOperations(RemoteTorrentClients.create(
                    profile.backend, profile.credentials, profile.delugeDaemonHostId))
            })
        )
    }

    /** Ephemeral Connect with remember OFF or unavailable; no persistence. */
    fun transient(
        config: RemoteProtocolReadOnlyClient.Configuration,
        verified: RemoteProtocolReadOnlyClient.VerifiedRead,
        label: String,
        reader: RemoteProtocolReadOnlyClient = RemoteProtocolReadOnlyClient(),
        allowBiglyAdd: Boolean = false
    ): CombinedReadOnlyProtocolProfile {
        require(verified.backend == config.backend)
        val id = RemoteBackendIdentity.of(
            config.backend, config.credentials.endpoint,
            config.credentials.username, config.delugeDaemonHostId
        )
        require(id == verified.environment && label.length in 1..100 &&
            label.none { it.isISOControl() })
        return CombinedReadOnlyProtocolProfile(
            id = id.value, backend = config.backend, label = label,
            verifiedAtMillis = requireNotNull(verified.snapshot.observedAtEpochMillis), host = hostOf(config.credentials.endpoint),
            inspect = {
                val fresh = reader.inspect(config)
                if (fresh.environment != id || fresh.backend != config.backend) {
                    throw IOException(tr("remote_protocol_combined_profiles.a_transient_client_response_changed_its_identity",
                        "A transient client response changed its identity"))
                }
                CombinedReadOnlyProtocolReceipt(
                    fresh.backend, fresh.snapshot, fresh.capabilities, fresh.registration, fresh.biglyReports, fresh.ariaRuleCaps
                )
            },
            addOnly = when {
                config.backend == RemoteBackendKind.ARIA2 -> ariaAdd(id.value, config.credentials.endpoint, config.credentials.password)
                allowBiglyAdd && config.backend == RemoteBackendKind.BIGLYBT -> {
                    val instance = requireNotNull(verified.biglyReports?.snapshot?.instance)
                    val owner = RemoteCredentialLock.capture()
                    ({ ClientOperations(BiglyBtRpc(config.credentials).AddClient(instance) {
                        RemoteCredentialLock.current(owner)
                    }) })
                }
                else -> null
            },
            operations = if (config.backend in setOf(RemoteBackendKind.ARIA2, RemoteBackendKind.BIGLYBT)) null else ({
                ClientOperations(RemoteTorrentClients.create(
                    config.backend, config.credentials, config.delugeDaemonHostId))
            })
        )
    }
}
