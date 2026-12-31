package io.github.gamesbyian.chunks.model

import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.QBittorrentReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
import java.io.IOException
import kotlinx.coroutines.withTimeout
import io.github.gamesbyian.chunks.l10n.tr

/**
 * One typed, read-only client access point for typed remote protocols.
 * Profile persistence, privacy admission and navigation belong to callers:
 * neither an HTTP 200 nor this object alone grants a Chunks UI session.
 */
internal class RemoteProtocolReadOnlyClient(
    private val reader: Reader = RealReader,
    private val now: () -> Long = System::currentTimeMillis
) {
    internal data class Configuration(
        val backend: RemoteBackendKind,
        val credentials: RemoteCredentials,
        val delugeDaemonHostId: String? = null
    ) {
        override fun toString(): String = "Remote protocol connection (<redacted>)"
    }

    internal sealed interface ProtocolResponse {
        data class Bigly(val value: BiglyBtRpc.Snapshot, val reports: BiglyBtRpc.Reports? = null) : ProtocolResponse
        data class Aria2(val value: Aria2Rpc.Snapshot, val registration: Aria2Rpc.RegistrationRead? = null,
            val ruleCaps: Aria2Rpc.RuleCaps? = null) : ProtocolResponse
        data class Transmission(val value: TransmissionReadOnlyRpc.Snapshot) : ProtocolResponse
        data class QBittorrent(val value: QBittorrentReadOnlyRpc.Snapshot) : ProtocolResponse
        data class Deluge(val value: DelugeReadOnlyRpc.Snapshot) : ProtocolResponse
    }

    internal fun interface Reader {
        suspend fun inspect(configuration: Configuration): ProtocolResponse
    }

    internal data class VerifiedRead(
        val backend: RemoteBackendKind,
        val environment: EnvironmentId,
        val snapshot: EnvironmentTransferSnapshot,
        val capabilities: EnvironmentCapabilitySnapshot,
        val reportedVersion: String,
        val registration: Aria2Rpc.RegistrationRead? = null,
        val biglyReports: BiglyBtRpc.Reports? = null,
        val ariaRuleCaps: Aria2Rpc.RuleCaps? = null
    ) {
        init {
            require(environment == snapshot.environment && environment == capabilities.environment)
            require(snapshot.canClaimCompleteLiveInventory)
            require(capabilities.of(EnvironmentOperation.LIST) == CapabilityEvidence.UNKNOWN)
            require(EnvironmentOperation.entries.filter { it != EnvironmentOperation.LIST }
                .all { !capabilities.decide(it, EnvironmentAvailability.LIVE).allowed })
        }
    }

    /**
     * An explicit read-only challenge/login/session check must succeed before
     * publishing rows or marking a source LIVE. Transmission's 200 alone does
     * not prove the supplied principal, so it remains unverified unless its
     * HTTP Basic/Digest read challenge was actually accepted.
     *
     * This method does NOT save credentials, authorize Add/Remove, or grant
     * a transfer path as a file-system destination.
     */
    suspend fun inspect(configuration: Configuration): VerifiedRead {
        require(configuration.backend != RemoteBackendKind.RTORRENT) {
            tr("model.remote_protocol_read_only_client.use_existing_rtorrent_adapter", "Use existing rTorrent adapter")
        }
        val identity = RemoteBackendIdentity.of(
            configuration.backend,
            configuration.credentials.endpoint,
            configuration.credentials.username,
            configuration.delugeDaemonHostId
        )
        // Real adapter constructors also enforce their own exact endpoint
        // grammar and refuse URL-embedded credentials, ambiguous paths and
        // public HTTP before any network access.
        val result = withTimeout(45_000) { reader.inspect(configuration) }
        val (rows, version) = when (configuration.backend) {
            RemoteBackendKind.ARIA2 -> {
                val snapshot = (result as? ProtocolResponse.Aria2)?.value
                    ?: throw IOException(tr("model.remote_protocol_read_only_client.aria2_response_belonged_to_another_protocol",
                        "aria2 response belonged to another protocol"))
                if (snapshot.version != Aria2Rpc.VERSION) throw IOException(tr("model.remote_protocol_read_only_client.unexpected_aria2_version",
                    "Unexpected aria2 version"))
                RemoteProtocolObservations.aria2(identity, snapshot) to snapshot.version
            }
            RemoteBackendKind.TRANSMISSION -> {
                val snapshot = (result as? ProtocolResponse.Transmission)?.value
                    ?: throw IOException(tr("model.remote_protocol_read_only_client.transmission_response_belonged_to_another_protocol",
                        "Transmission response belonged to another protocol"))
                if (!snapshot.challengedAuthentication) {
                    throw IOException(tr("model.remote_protocol_read_only_client.transmission_read_did_not_authenticate_this_exact",
                        "Transmission read did not authenticate this exact account"))
                }
                RemoteProtocolObservations.transmission(identity, snapshot) to snapshot.version
            }
            RemoteBackendKind.QBITTORRENT -> {
                val snapshot = (result as? ProtocolResponse.QBittorrent)?.value
                    ?: throw IOException(tr("model.remote_protocol_read_only_client.qbittorrent_response_belonged_to_another_protocol",
                        "qBittorrent response belonged to another protocol"))
                RemoteProtocolObservations.qbittorrent(identity, snapshot) to snapshot.applicationVersion
            }
            RemoteBackendKind.DELUGE -> {
                val snapshot = (result as? ProtocolResponse.Deluge)?.value
                    ?: throw IOException(tr("model.remote_protocol_read_only_client.deluge_response_belonged_to_another_protocol",
                        "Deluge response belonged to another protocol"))
                if (snapshot.selectedDaemonId != configuration.delugeDaemonHostId) {
                    throw IOException(tr("model.remote_protocol_read_only_client.deluge_read_belonged_to_a_different_daemon",
                        "Deluge read belonged to a different daemon"))
                }
                RemoteProtocolObservations.deluge(identity, snapshot) to snapshot.daemonVersion
            }
            RemoteBackendKind.BIGLYBT -> {
                val snapshot = (result as? ProtocolResponse.Bigly)?.value
                    ?: throw IOException(tr("model.remote_protocol_read_only_client.unexpected_biglybt_read", "Unexpected BiglyBT read"))
                if (snapshot.engineVersion != BiglyBtRpc.ENGINE_VERSION || snapshot.webUiVersion != BiglyBtRpc.WEBUI_VERSION)
                    throw IOException(tr("model.remote_protocol_read_only_client.unsupported_biglybt_session",
                        "Unsupported BiglyBT session"))
                RemoteProtocolObservations.bigly(identity, snapshot) to snapshot.engineVersion
            }
            RemoteBackendKind.RTORRENT -> error(tr("model.remote_protocol_read_only_client.already_rejected", "Already rejected"))
        }
        val observedAt = now().also {
            if (it <= 0) throw IOException(tr("model.remote_protocol_read_only_client.invalid_client_read_timestamp",
                "Invalid client read timestamp"))
        }
        return VerifiedRead(
            backend = configuration.backend,
            environment = identity,
            snapshot = EnvironmentTransferSnapshot(
                environment = identity,
                availability = EnvironmentAvailability.LIVE,
                inventoryComplete = true,
                observedAtEpochMillis = observedAt,
                transfers = rows
            ),
            capabilities = NewRemoteReadOnlyCapabilities.forBackend(
                configuration.backend, identity, observedAt
            ),
            reportedVersion = version, registration = (result as? ProtocolResponse.Aria2)?.registration,
            ariaRuleCaps = (result as? ProtocolResponse.Aria2)?.let { read ->
                read.ruleCaps?.also { require(it.snapshot === read.value) }
            },
            biglyReports = (result as? ProtocolResponse.Bigly)?.let { read ->
                read.reports?.also { require(it.snapshot === read.value) }
            }
        )
    }

    private object RealReader : Reader {
        override suspend fun inspect(configuration: Configuration): ProtocolResponse =
            when (configuration.backend) {
                RemoteBackendKind.ARIA2 -> Aria2Rpc(configuration.credentials.endpoint, configuration.credentials.password)
                    .inspectForCatalog().let { ProtocolResponse.Aria2(it.snapshot, it.registration, it.ruleCaps) }
                RemoteBackendKind.TRANSMISSION ->
                    ProtocolResponse.Transmission(
                        TransmissionReadOnlyRpc(configuration.credentials).inspect()
                    )
                RemoteBackendKind.QBITTORRENT ->
                    ProtocolResponse.QBittorrent(
                        QBittorrentReadOnlyRpc(configuration.credentials).inspect()
                    )
                RemoteBackendKind.DELUGE ->
                    ProtocolResponse.Deluge(
                        DelugeReadOnlyRpc(
                            configuration.credentials,
                            requireNotNull(configuration.delugeDaemonHostId)
                        ).inspect()
                    )
                RemoteBackendKind.BIGLYBT -> BiglyBtRpc(configuration.credentials).let { rpc ->
                    val snapshot = rpc.transfers()
                    ProtocolResponse.Bigly(snapshot, rpc.Reports(snapshot))
                }
                RemoteBackendKind.RTORRENT -> error(tr("model.remote_protocol_read_only_client.unsupported_here", "Unsupported here"))
            }
    }
}
