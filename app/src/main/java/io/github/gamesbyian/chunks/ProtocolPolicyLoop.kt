package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.media.InventoryReadClient
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import io.github.gamesbyian.chunks.rpc.BiglyBtRpc
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.seeding.RemoteSeeding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The live composition as the typed-client policy loop sees it. Members read CURRENT state. */
internal interface ProtocolPolicyHost {
    /** The saved typed-client account right now. */
    fun savedProfile(id: String): RememberedRemoteProtocolProfiles.Profile?
    /** The remember-off typed connection right now. */
    fun transientProfile(): CombinedReadOnlyProtocolProfile?
    /** A typed-client Connect is running. */
    val connectInFlight: Boolean
    /** The app is started and no credential change is pending. */
    fun mayRun(): Boolean
}

/**
 * The 30-second policy loop for the verified typed clients (Transmission, qBittorrent, Deluge),
 * moved unchanged out of `ChunksApp` (A2611-02). A typed policy session is reusable only for the
 * exact roster ([expectedSaved]) and authentication generation that admitted it; [profiles] is the
 * combined roster the loop was started for. It ends only by cancellation.
 */
internal suspend fun runProtocolPolicyLoop(
    context: Context,
    host: ProtocolPolicyHost,
    profiles: List<CombinedReadOnlyProtocolProfile>,
    expectedSaved: Map<String, RememberedRemoteProtocolProfiles.Profile>,
    expectedTransient: CombinedReadOnlyProtocolProfile?,
    /** The tick period; tests shorten it. */
    tickMillis: Long = 30_000L
): Nothing {
    val clients = mutableMapOf<String, ClientOperations>()
    val privacyStore = TransferPrivacyPolicyStore(context)
    var clientGeneration = RemoteCredentialLock.capture()
    val job = currentCoroutineContext()[Job]
    // O027/O093: feed intake and completion handoff run beside the loop so a slow feed cannot delay policy enforcement. One check per
    // profile at a time; its client sessions are its own and are dropped with a credential change.
    val intake = CoroutineScope(currentCoroutineContext() + SupervisorJob(job) + Dispatchers.IO)
    val intakeJobs = mutableMapOf<String, Job>()
    val intakeClients = java.util.concurrent.ConcurrentHashMap<String, ClientOperations>()
    while (true) {
        delay(tickMillis)
        if (!host.mayRun() || profiles.isEmpty()) continue
        val generation = RemoteCredentialLock.capture()
        if (generation != clientGeneration) {
            clients.clear()
            intakeClients.clear()
            clientGeneration = generation
        }
        val policies = withContext(Dispatchers.IO) { FinishInOrderStore.scheduledPolicies(context) }
        for (profile in profiles) {
            val factory = profile.operations
            val aria = profile.ariaCapAuthority
            // BiglyBT has no policies here yet, only its feed intake, timed limits, stall watches and completion handoffs.
            val bigly = expectedSaved[profile.id]?.takeIf {
                it.backend == RemoteBackendKind.BIGLYBT && RemoteBackgroundMonitor.eligible(it) }
            if (factory == null && aria == null && bigly == null) continue
            val privacyScope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: continue
            val authority = PolicyAuthority(privacyScope) { RemoteCredentialLock.current(generation) }
            if (!withContext(Dispatchers.IO) { authority.load(privacyStore) }) continue
            val expected = expectedSaved[profile.id]
            val ownerCurrent: () -> Boolean = {
                job?.isActive == true && host.mayRun() && !host.connectInFlight &&
                    authority.current() &&
                    RemoteProtocolCombinedProfiles.ownerCurrent(
                        profile, expected, host.savedProfile(profile.id), expectedTransient, host::transientProfile
                    )
            }
            // Beside the loop, for a saved client whose automation the person turned on. The same client checked in the
            // background at this moment finishes first.
            fun automate(steps: ClientAutomation) {
                if (intakeJobs[profile.id]?.isActive == true) return
                intakeJobs[profile.id] = intake.launch(RemoteWriteOwnerFence(ownerCurrent)) {
                    AutomationGate.tryAcquire(profile.id)?.use { steps.run(context) }
                }
            }
            val binding = expected?.let(CompletionHandoff::clientBinding)
            if ((aria != null || factory == null && bigly != null) && expected != null && binding != null) automate(ClientAutomation(
                feeds = { AdditionalClientFeedIntake.tick(context, expected, ownerCurrent) },
                limits = { TemporarySpeedMode.tick(context, profile.id, binding, ownerCurrent) { requireNotNull(OverallRateClient.of(expected)) } },
                routes = {
                    AdditionalClientFeedIntake.copyTarget(expected, ownerCurrent)?.let {
                        LateRouteGrants.tick(context, it, binding, { authority.localAllowed(privacyStore) }, ownerCurrent)
                    }
                },
                handoff = {
                    CompletionHandoff.runner(context).tick(profile.id, binding, ownerCurrent) {
                        if (bigly != null) RemoteBackgroundMonitor.reader(bigly)
                        else InventoryReadClient(TorrentClientKind.ARIA2) {
                            CombinedReadOnlyProtocolAdmission.accept(profile, profile.inspect(), System.currentTimeMillis()).transfers
                        }
                    }
                }))
            // O035/O044: a consented Stop for a stalled download on this exact saved aria2 or BiglyBT client.
            if ((aria != null || factory == null && bigly != null) && expected != null) try {
                RemoteStallRecovery.tick(context, profile.id,
                    CompletionHandoff.clientBinding(expected), ownerCurrent) {
                    if (bigly != null) ClientOperations(
                        BiglyStallClient(BiglyBtRpc(bigly.credentials)))
                    else ClientOperations(AriaStallClient {
                        profile.inspect().also { CombinedReadOnlyProtocolAdmission.accept(profile, it, System.currentTimeMillis()) }
                            .ariaRegistration
                    })
                }
            } catch (cancel: CancellationException) {
                if (job?.isActive != true || ownerCurrent()) throw cancel
            } catch (failure: Exception) {
                BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_STALL, failure)
                // Unreachable client: nothing was judged, so the watch keeps waiting.
            }
            try {
                if (aria != null) withContext(Dispatchers.IO) {
                    val switch = RemoteSeeding.EnforcementSwitch(context)
                    val activation = switch.ariaActivation(aria) ?: return@withContext
                    if (!ownerCurrent()) return@withContext
                    val read = profile.inspect()
                    if (!ownerCurrent() || switch.ariaActivation(aria) != activation) return@withContext
                    val inventory = CombinedReadOnlyProtocolAdmission.accept(profile, read, System.currentTimeMillis())
                    val registration = read.ariaRuleCaps ?: return@withContext
                    if (read.biglyReports != null || inventory.transfers.map { it.key.infoHash }.sorted() !=
                        registration.snapshot.torrents.map { it.infoHash }.sorted()) return@withContext
                    ProtocolOperationReceipts.install(context)
                    RemoteSeeding.tickAria2(context, profile.id, aria, activation, registration, ownerCurrent)
                } else if (factory != null) {
                    tickProtocolRemotePolicies(context, profile.id, policies, ownerCurrent) {
                        clients.getOrPut(profile.id) { factory() }
                    }
                    // O035/O044: consented recovery of a stalled download on this exact saved client.
                    if (expected != null) RemoteStallRecovery.tick(context, profile.id,
                        CompletionHandoff.clientBinding(expected), ownerCurrent) {
                        clients.getOrPut(profile.id) { factory() }
                    }
                    if (binding != null) {
                        val operations = { intakeClients.getOrPut(profile.id) { factory() } }
                        automate(ClientAutomation(
                            feeds = { FeedAutoIntake.runner(context).tick(profile.id, ownerCurrent) { operations() } },
                            limits = { TemporarySpeedMode.tick(context, profile.id, binding, ownerCurrent) { operations().client } },
                            routes = {
                                LateRouteGrants.tick(context, ProtocolMoveTarget(profile.id, profile.label, profile.aliasScope,
                                    connectionWitness = profile.identityWitness, ownerCurrent = ownerCurrent,
                                    createOperations = { operations() }), binding, { authority.localAllowed(privacyStore) }, ownerCurrent)
                            },
                            handoff = { CompletionHandoff.runner(context).tick(profile.id, binding, ownerCurrent) { operations().client } },
                            copies = { RemoteStandingCopies.tick(context, profile.id, binding, ownerCurrent) { operations().client } }))
                    }
                }
            } catch (cancel: CancellationException) {
                // An invalidated owner ends this profile's work. A cancelled
                // parent still owns the loop's termination.
                // An aria2 deadline or revoked cap switch also cancels only this profile.
                if (job?.isActive != true || aria == null && ownerCurrent()) throw cancel
            } catch (failure: Exception) {
                BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_RULES, failure)
                // Unreachable or refused: no immediate retry.
            }
        }
    }
}


internal val CombinedReadOnlyProtocolProfile.ariaCapAuthority: String?
    get() = if (backend == RemoteBackendKind.ARIA2)
        "aria2-rule-caps-v2:$identityWitness" else null
