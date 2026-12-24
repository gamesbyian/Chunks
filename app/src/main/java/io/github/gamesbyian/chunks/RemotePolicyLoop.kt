package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.FinishInOrderRunner
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The live composition as the rTorrent policy loop sees it (A2611-02). Every member
 * reads CURRENT state at the moment it is asked, never a value captured when the loop
 * started: the loop's owner-currency test depends on that.
 */
internal interface RemotePolicyHost {
    val currentServer: RTorrentRemote?
    val currentAliasScope: String
    val isLoading: Boolean
    var isStale: Boolean
    val currentTransfers: List<RemoteTransfer>
    /** A Connect is running: no policy may act against a half-established session. */
    val connectInFlight: Boolean
    val mutationGate: RemoteMutationReadbackGate
    /** The app is started and no credential change is pending. */
    fun mayRun(): Boolean
    /** A write settled: a fresh read is required before another write. */
    fun requestReadback()
    fun refresh()
}

/**
 * One authenticated rTorrent session's 30-second policy loop (Smart Seeding, Finish in
 * Order). Behavior is exactly the loop that lived in `ChunksApp`: it shares the manual
 * mutation gate, acts only while its [ownerCurrent] test holds (same live session and
 * account, same credential generation, same privacy lifecycle, no Connect running), settles the
 * gate only for this exact session, and never retries a write. It ends only by cancellation
 * (a new session, disconnect or composition disposal).
 */
internal suspend fun runRemotePolicyLoop(
    context: Context,
    host: RemotePolicyHost,
    connectedRemote: RTorrentRemote,
    expectedScope: String,
    privacyScope: String,
    /** The tick period; tests shorten it. */
    tickMillis: Long = 30_000L,
    /** Saved consent acts only for a client that is still saved, because only then can it be seen and withdrawn. */
    clientSaved: (String) -> Boolean = { RTorrentStallClient.saved(context, it) != null }
): Nothing {
    val privacyStore = TransferPrivacyPolicyStore(context)
    val store = FinishInOrderStore(context, expectedScope)
    val parentJob = currentCoroutineContext()[Job]
    val ui: kotlin.coroutines.CoroutineContext =
        currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor] ?: Dispatchers.Main
    // O093/O113: completion handoff runs beside the loop, so a slow receiver cannot delay seeding rules or ordering.
    val handoffs = CoroutineScope(currentCoroutineContext() + SupervisorJob(parentJob) + Dispatchers.IO)
    var handoff: Job? = null
    while (true) {
        delay(tickMillis)
        if (!host.mayRun()) continue
        val generation = RemoteCredentialLock.capture()
        val lifecycle = TransferPrivacyRuntime.lifecycleRevision
        val privacy = TransferPrivacyPolicyStore.revision
        val privacySession = TransferPrivacyRuntime.session
        if (!withContext(Dispatchers.IO) { privacyStore.loadInto(privacySession, privacyScope) }) continue
        val ownerCurrent: () -> Boolean = {
            parentJob?.isActive == true && host.mayRun() && !host.connectInFlight &&
                RemoteCredentialLock.current(generation) &&
                lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                privacy == TransferPrivacyPolicyStore.revision &&
                privacySession.mayAct(privacyScope) &&
                host.currentServer === connectedRemote && host.currentAliasScope == expectedScope
        }
        if (!ownerCurrent() || host.isLoading || host.isStale) continue
        if (handoff?.isActive != true) handoff = handoffs.launch(RemoteWriteOwnerFence(ownerCurrent)) {
            handOffCompletions(context, connectedRemote, ownerCurrent)
            // O027: automatic feed intake for this exact saved client, only when separately enabled.
            RTorrentFeedIntake.foreground(context, connectedRemote, ownerCurrent,
                RTorrentFeedIntake.exclusive(host, connectedRemote, ui, ownerCurrent))
        }
        val seedingEnabled = withContext(Dispatchers.IO) { RemoteSeeding.enabledFor(context, connectedRemote) }
        if (seedingEnabled && ownerCurrent() && !host.isLoading && !host.isStale && host.mutationGate.tryStart()) {
            var tick: RemoteSeeding.Tick? = null
            try {
                tick = withContext(Dispatchers.IO) {
                    RemoteSeeding.tick(context, connectedRemote, ownerCurrent = ownerCurrent)
                }
            } catch (cancel: CancellationException) {
                if (parentJob?.isActive != true || ownerCurrent()) throw cancel
            } finally {
                // The gate is shared with any later session: only this exact
                // session's admission may be settled (a reconnect reset it).
                if (host.currentServer === connectedRemote) {
                    if (tick == RemoteSeeding.Tick.NO_WRITE || tick == RemoteSeeding.Tick.NOT_RUN)
                        host.mutationGate.abandonKnownNoWrite()
                    else {
                        host.mutationGate.settled()
                        host.requestReadback()
                        host.isStale = true
                        host.refresh()
                    }
                }
            }
        }
        // Consent saved for this exact client, each under the shared one-write gate. [write] says whether anything may
        // have been sent.
        suspend fun savedConsent(waiting: suspend () -> Boolean, write: suspend () -> Boolean) {
            if (!ownerCurrent() || host.isLoading || host.isStale || !withContext(Dispatchers.IO) { waiting() } ||
                !ownerCurrent() || host.isLoading || host.isStale || !host.mutationGate.tryStart()) return
            var sent = true
            try {
                sent = write()
            } catch (cancel: CancellationException) {
                if (parentJob?.isActive != true || ownerCurrent()) throw cancel
            } catch (_: Exception) {
                // A possible write retains the readback fence.
            } finally {
                if (host.currentServer === connectedRemote) {
                    if (!sent) host.mutationGate.abandonKnownNoWrite()
                    else {
                        host.mutationGate.settled()
                        host.requestReadback()
                        host.isStale = true
                        host.refresh()
                    }
                }
            }
        }
        val savedId = RTorrentStallClient.idOf(connectedRemote)
        if (savedId != null) {
            // O035/O044: consented recovery of a stalled download.
            savedConsent({ RemoteStallStore(context).read().orEmpty().any { it.profileId == savedId && !it.finished } &&
                clientSaved(savedId) }) {
                RemoteStallRecovery.tick(context, savedId, savedId, ownerCurrent, reserve = { AutoCloseable { } }) {
                    ClientOperations(RTorrentStallClient(connectedRemote))
                }
            }
            // O040/O043: phone rules, then the end of a timed limit.
            savedConsent({ (PhoneSpeedRules.due(context, savedId) || TimedLimits.rTorrentDue(context, savedId)) && clientSaved(savedId) }) {
                val client = RTorrentClientAdapter(connectedRemote)
                val held = PhoneSpeedRules.tick(context, savedId, savedId, ownerCurrent, { client })
                TimedLimits.tickRTorrent(context, savedId, ownerCurrent, client) || held.sent
            }
            // O153: one saved permission per magnet, for one stopped job copy.
            savedConsent({ StandingRoutes.pending(context, savedId) && clientSaved(savedId) }) {
                withContext(RemoteWriteOwnerFence(ownerCurrent)) {
                    LateRouteGrants.tick(context, ProtocolMoveTarget(savedId, "rTorrent", expectedScope,
                        connectionWitness = connectedRemote, ownerCurrent = ownerCurrent) {
                        ClientOperations(RTorrentClientAdapter(connectedRemote))
                    }, savedId, localAllowed = {
                        privacyStore.loadInto(privacySession, TransferCollectionStore.LOCAL_ENGINE_SCOPE) &&
                            privacySession.mayAct(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                    }, ownerCurrent = ownerCurrent) > 0
                }
            }
        }
        if (!ownerCurrent() || host.isLoading || host.isStale) continue
        val observedTransfers = host.currentTransfers
        val activeTransfers = withContext(Dispatchers.IO) {
            planClientOrderRequests(store, ownerCurrent) { request ->
                rTorrentOrderJob(connectedRemote, observedTransfers.mapTo(mutableSetOf()) { it.hash.lowercase() }, request)
            }
            val policies = observedTransfers.mapNotNull { transfer ->
                store.get(transfer.hash)?.let { transfer to it }
            }
            store.rememberOwners(policies.map { it.first.hash }) { ownerCurrent() && !host.isLoading && !host.isStale }
            policies.filter { (transfer, record) -> transfer.started && record.isScheduled() }
                .map { it.first }
        }
        for (transfer in activeTransfers) {
            if (!ownerCurrent() || host.isLoading || host.isStale || !host.mutationGate.tryStart()) break
            var noWrite = false
            try {
                val step = withContext(Dispatchers.IO + RemoteWriteOwnerFence(ownerCurrent)) {
                    stepRemoteFinishInOrder(connectedRemote, store, transfer.hash, ownerCurrent)
                }
                noWrite = step is FinishInOrderRunner.Step.Idle
            } catch (cancel: CancellationException) {
                if (parentJob?.isActive != true || ownerCurrent()) throw cancel
            } catch (_: Exception) {
                // A partial write retains the readback fence.
            } finally {
                // The gate is shared with any later session: only this exact
                // session's admission may be settled (a reconnect reset it).
                if (host.currentServer === connectedRemote) {
                    if (noWrite) host.mutationGate.abandonKnownNoWrite()
                    else {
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

/** The standing handoffs of the saved client that is this exact server and account. Its session here only reads. */
internal suspend fun handOffCompletions(
    context: Context, remote: RTorrentRemote, ownerCurrent: () -> Boolean,
    clients: () -> List<RememberedRemoteProtocolProfiles.Profile> = { RemoteBackgroundMonitor.savedClients(context) }
) {
    try {
        val id = RemoteSeeding.environmentOf(remote)?.removePrefix("remote:") ?: return
        RemoteStandingCopies.load(context)
        val copies = RemoteStandingCopies.rules.orEmpty().any { it.profileId == id && !it.stopped }
        if (!copies && CompletionHandoff.Store(context).rules().none { it.profileId == id }) return
        val profile = clients().singleOrNull { it.id == id && it.backend == RemoteBackendKind.RTORRENT } ?: return
        if (!RemoteBackgroundMonitor.eligible(profile)) return
        val gate = AutomationGate.forProfile(id)
        if (!gate.tryLock()) return
        try {
            try {
                CompletionHandoff.runner(context).tick(id, CompletionHandoff.clientBinding(profile), ownerCurrent) {
                    RemoteBackgroundMonitor.reader(profile)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // As below. A receiver that fails does not hold back the copies.
            }
            // O116: the original torrent comes only through the read-only ruTorrent source export.
            if (copies) RemoteStandingCopies.tick(context, id, CompletionHandoff.clientBinding(profile), ownerCurrent,
                metainfo = { remote.readOriginalMetainfo(it) }) { RemoteBackgroundMonitor.reader(profile) }
        } finally { gate.unlock() }
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        // Unreachable client or receiver: the rule's own record decides the next try.
    }
}
