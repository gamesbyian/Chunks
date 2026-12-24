package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteReadAuthEvidence
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** O027: feed rules of a saved rTorrent client. Each rule names that client itself and needs both Discover consents. */
internal object RTorrentFeedIntake {
    /** The saved, verified client that is this exact server and account. */
    fun saved(remote: RTorrentRemote, clients: () -> List<RememberedRemoteProtocolProfiles.Profile>) =
        RTorrentStallClient.idOf(remote)?.let { id -> clients().singleOrNull { it.id == id && it.backend == RemoteBackendKind.RTORRENT } }
            ?.takeIf(RemoteBackgroundMonitor::eligible)

    /** Beside the foreground loop, with the live session. [exclusive] keeps each write apart from the person's own actions. */
    suspend fun foreground(context: Context, remote: RTorrentRemote, ownerCurrent: () -> Boolean, exclusive: FeedAutoIntake.Exclusive,
                           runner: () -> FeedAutoIntake.Runner = { FeedAutoIntake.runner(context) },
                           clients: () -> List<RememberedRemoteProtocolProfiles.Profile> = { RemoteBackgroundMonitor.savedClients(context) }) {
        try {
            val id = RTorrentStallClient.idOf(remote) ?: return
            if (FeedAutoIntake.Store(context).rules().values.none { it.profileId == id && !it.paused }) return
            if (saved(remote, clients) == null) return
            val gate = AutomationGate.forProfile(id)
            if (!gate.tryLock()) return
            try {
                runner().tick(id, ownerCurrent, exclusive) { ClientOperations(RTorrentClientAdapter(remote)) }
            } finally { gate.unlock() }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Unreachable client or feed: the rule's next due time decides the retry.
        }
    }

    /** A signed-in client for one background check. An open server cannot show that this saved account answered. */
    suspend fun background(profile: RememberedRemoteProtocolProfiles.Profile): ClientOperations {
        val remote = RTorrentRemote(profile.credentials)
        remote.version()
        if (remote.readAuthenticationEvidence() != RemoteReadAuthEvidence.READ_CHALLENGE_ACCEPTED)
            throw IOException("The client did not ask for this login")
        return ClientOperations(RTorrentClientAdapter(remote))
    }

    /** One write at a time through the session's own gate, followed by a fresh read of the list. */
    fun exclusive(host: RemotePolicyHost, remote: RTorrentRemote, ui: CoroutineContext, ownerCurrent: () -> Boolean) =
        object : FeedAutoIntake.Exclusive {
            override suspend fun <T : Any> run(write: suspend () -> T): T? {
                var admitted = false
                try {
                    withContext(ui) {
                        if (ownerCurrent() && !host.isLoading && !host.isStale) admitted = host.mutationGate.tryStart()
                    }
                    return if (admitted) write() else null
                } finally {
                    if (admitted) withContext(NonCancellable + ui) {
                        // The gate is shared with any later session: only this exact session's admission may be settled.
                        if (host.currentServer === remote) {
                            host.mutationGate.settled()
                            host.requestReadback()
                            host.isStale = true
                            host.refresh()
                        }
                    }
                }
            }
        }
}
