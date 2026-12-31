package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import io.github.gamesbyian.chunks.rpc.TorrentClient
import java.io.IOException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * O027: feed rules of a saved aria2 or BiglyBT client, through the same Add that the person uses in Add. Both register
 * stopped first; a rule can then start the job. BiglyBT takes .torrent files only.
 */
internal object AdditionalClientFeedIntake {
    fun serves(p: RememberedRemoteProtocolProfiles.Profile) =
        p.backend == RemoteBackendKind.ARIA2 || p.backend == RemoteBackendKind.BIGLYBT

    fun documentsOnly(p: RememberedRemoteProtocolProfiles.Profile) = p.backend == RemoteBackendKind.BIGLYBT

    /** One check. The caller holds this client's [AutomationGate] and has checked its own consent. */
    suspend fun tick(context: Context, profile: RememberedRemoteProtocolProfiles.Profile, ownerCurrent: () -> Boolean,
                     runner: () -> FeedAutoIntake.Runner = { FeedAutoIntake.runner(context) },
                     bigly: () -> BiglyBtRpc = { BiglyBtRpc(profile.credentials) }): Int {
        if (!serves(profile) || !RemoteBackgroundMonitor.eligible(profile) ||
            FeedAutoIntake.Store(context).rules().values.none { it.profileId == profile.id && !it.paused }) return 0
        return runner().tick(profile.id, ownerCurrent, limits = FeedAutoIntake.Limits(noLabel = true, documentsOnly = documentsOnly(profile)),
            observe = { hash -> observe(profile, hash, ownerCurrent, bigly) }) {
            ClientOperations(adder(profile, ownerCurrent, bigly))
        }
    }

    /**
     * O153: where a saved permission may copy a job on a saved aria2 or BiglyBT client. Each set of operations is new and
     * first reads the running client process, so a removal here can confirm the copy again.
     */
    fun copyTarget(profile: RememberedRemoteProtocolProfiles.Profile, ownerCurrent: () -> Boolean): ProtocolMoveTarget? {
        if (!serves(profile) || !RemoteBackgroundMonitor.eligible(profile)) return null
        return ProtocolMoveTarget(profile.id, profile.label, ProtocolAliasScope.of(profile.id), ownerCurrent = ownerCurrent) {
            if (profile.backend == RemoteBackendKind.BIGLYBT)
                return@ProtocolMoveTarget ClientOperations(BiglyBtRpc(profile.credentials).AddClient(null, ownerCurrent))
            val client = Aria2Rpc(profile.credentials.endpoint, profile.credentials.password).AddClient(profile.id, ownerCurrent)
            var read = false
            ClientOperations(object : TorrentClient by client {
                override suspend fun session() = client.session().also { read = true }
                override suspend fun torrent(hash: String): ClientTorrent? {
                    if (!read) session()
                    return client.torrent(hash)
                }
            })
        }
    }

    /** Each Add gets authority of its own, bound to the client process that is running now. */
    private suspend fun adder(profile: RememberedRemoteProtocolProfiles.Profile, ownerCurrent: () -> Boolean,
                              bigly: () -> BiglyBtRpc): TorrentClient {
        val login = profile.credentials
        if (profile.backend == RemoteBackendKind.ARIA2) return Aria2Rpc(login.endpoint, login.password).AddClient(profile.id, ownerCurrent)
        val rpc = bigly()
        val instance = rpc.transfers().instance ?: throw IOException(tr("common.biglybt_did_not_identify_this_session",
            "BiglyBT did not identify this session"))
        val client = rpc.AddClient(instance, ownerCurrent)
        // This Add must name its folder, so a rule without one uses the folder BiglyBT reports as its own.
        return object : TorrentClient by client {
            override suspend fun add(request: ClientAddRequest) = client.add(if (request.directory != null) request
                else request.copy(directory = client.session().defaultDownloadDirectory))
        }
    }

    /** The whole list, read only. An Add authority would refuse once a job runs. */
    private suspend fun observe(profile: RememberedRemoteProtocolProfiles.Profile, hash: String, ownerCurrent: () -> Boolean,
                                bigly: () -> BiglyBtRpc): FeedAutoIntake.ObservedJob? {
        val listed = if (profile.backend == RemoteBackendKind.ARIA2)
            Aria2Rpc(profile.credentials.endpoint, profile.credentials.password).AddClient(profile.id, ownerCurrent)
                .let { it.session(); it.listed() }
        else BiglyMonitorClient(bigly()).torrents()
        return listed.singleOrNull { it.hash.equals(hash, ignoreCase = true) && it.reportedBep52 == null }
            ?.let { FeedAutoIntake.ObservedJob(it.runState.started) }
    }
}
