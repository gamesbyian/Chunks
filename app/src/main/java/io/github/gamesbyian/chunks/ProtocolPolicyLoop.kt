package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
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
    val clients = mutableMapOf<String, io.github.gamesbyian.chunks.rpc.ClientOperations>()
    val privacyStore = TransferPrivacyPolicyStore(context)
    var clientGeneration = RemoteCredentialLock.capture()
    val job = currentCoroutineContext()[Job]
    // O027/O093: feed intake and completion handoff run beside the loop so a slow feed cannot delay policy enforcement. One check per
    // profile at a time; its client sessions are its own and are dropped with a credential change.
    val intake = CoroutineScope(currentCoroutineContext() + SupervisorJob(job) + Dispatchers.IO)
    val intakeJobs = mutableMapOf<String, Job>()
    val intakeClients = java.util.concurrent.ConcurrentHashMap<String, io.github.gamesbyian.chunks.rpc.ClientOperations>()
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
                it.backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.BIGLYBT && RemoteBackgroundMonitor.eligible(it) }
            if (factory == null && aria == null && bigly == null) continue
            val privacyScope = CombinedReadOnlyProtocolAdmission.privacyScope(profile) ?: continue
            val lifecycle = TransferPrivacyRuntime.lifecycleRevision
            val privacy = TransferPrivacyPolicyStore.revision
            val privacySession = TransferPrivacyRuntime.session
            if (!withContext(Dispatchers.IO) { privacyStore.loadInto(privacySession, privacyScope) }) continue
            val expected = expectedSaved[profile.id]
            val ownerCurrent: () -> Boolean = {
                job?.isActive == true && host.mayRun() && !host.connectInFlight &&
                    RemoteCredentialLock.current(generation) &&
                    lifecycle == TransferPrivacyRuntime.lifecycleRevision &&
                    privacy == TransferPrivacyPolicyStore.revision &&
                    privacySession.mayAct(privacyScope) &&
                    RemoteProtocolCombinedProfiles.ownerCurrent(
                        profile, expected, host.savedProfile(profile.id), expectedTransient, host::transientProfile
                    )
            }
            // O027/O093/O114: feed intake and completion handoff for a saved aria2 or BiglyBT client.
            if ((aria != null || factory == null && bigly != null) && expected != null && intakeJobs[profile.id]?.isActive != true) {
                intakeJobs[profile.id] = intake.launch(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(ownerCurrent)) {
                    val lease = AutomationGate.tryAcquire(profile.id) ?: return@launch
                    try {
                        try {
                            AdditionalClientFeedIntake.tick(context, expected, ownerCurrent)
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_FEEDS, failure)
                            // Unreachable or refused: the rule's next due time decides the retry.
                        }
                        try {
                            AdditionalClientFeedIntake.copyTarget(expected, ownerCurrent)?.let { target ->
                                LateRouteGrants.tick(context, target, io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected),
                                    localAllowed = {
                                        privacyStore.loadInto(privacySession, TransferCollectionStore.LOCAL_ENGINE_SCOPE) &&
                                            privacySession.mayAct(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                                    }, ownerCurrent = ownerCurrent)
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_ROUTES, failure)
                            // A permission that was not claimed waits; a claimed one is never used again.
                        }
                        // O043: the end of a timed overall limit.
                        try {
                            TemporarySpeedMode.tick(context, profile.id, io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected),
                                ownerCurrent) { requireNotNull(OverallRateClient.of(expected)) }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (failure: Exception) {
                            BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_LIMITS, failure)
                            // The limit stays for a later try.
                        }
                        io.github.gamesbyian.chunks.media.CompletionHandoff.runner(context).tick(profile.id,
                            io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                            if (bigly != null) RemoteBackgroundMonitor.reader(bigly)
                            else io.github.gamesbyian.chunks.media.InventoryReadClient(io.github.gamesbyian.chunks.rpc.TorrentClientKind.ARIA2) {
                                CombinedReadOnlyProtocolAdmission.accept(profile, profile.inspect(), System.currentTimeMillis()).transfers
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_HANDOFF, failure)
                        // Unreachable client or receiver: the rule's next due time decides the retry.
                    } finally {
                        lease.close()
                    }
                }
            }
            // O035/O044: a consented Stop for a stalled download on this exact saved aria2 or BiglyBT client.
            if ((aria != null || factory == null && bigly != null) && expected != null) try {
                RemoteStallRecovery.tick(context, profile.id,
                    io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                    if (bigly != null) io.github.gamesbyian.chunks.rpc.ClientOperations(
                        BiglyStallClient(io.github.gamesbyian.chunks.rpc.BiglyBtRpc(bigly.credentials)))
                    else io.github.gamesbyian.chunks.rpc.ClientOperations(AriaStallClient {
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
                        io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                        clients.getOrPut(profile.id) { factory() }
                    }
                    // O027: automatic feed intake for this exact saved client, only when separately enabled.
                    if (expected != null && intakeJobs[profile.id]?.isActive != true) {
                        intakeJobs[profile.id] = intake.launch(io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence(ownerCurrent)) {
                            // A background check already running this client's automation finishes first.
                            val lease = AutomationGate.tryAcquire(profile.id) ?: return@launch
                            try {
                                try {
                                    io.github.gamesbyian.chunks.discovery.FeedAutoIntake.runner(context).tick(profile.id, ownerCurrent) {
                                        intakeClients.getOrPut(profile.id) { factory() }
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_FEEDS, failure)
                                    // Unreachable or refused: the rule's next due time decides the retry.
                                }
                                // O093: opt-in completion handoff to a media manager for this exact saved client.
                                try {
                                    io.github.gamesbyian.chunks.media.CompletionHandoff.runner(context).tick(profile.id,
                                        io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                                        intakeClients.getOrPut(profile.id) { factory() }.client
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_HANDOFF, failure)
                                    // Unreachable client or manager: the next check tries again.
                                }
                                // O116: opt-in copies of finished transfers from this exact saved client to a folder here.
                                try {
                                    RemoteStandingCopies.tick(context, profile.id,
                                        io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                                        intakeClients.getOrPut(profile.id) { factory() }.client
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_COPIES, failure)
                                    // Unreachable client or folder: a later check tries again.
                                }
                                // O043/O075: the end of timed limits and timed peer bans on this exact saved client.
                                try {
                                    TemporarySpeedMode.tick(context, profile.id,
                                        io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected), ownerCurrent) {
                                        intakeClients.getOrPut(profile.id) { factory() }.client
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_LIMITS, failure)
                                    // The override stays for a later try.
                                }
                                // O153: one saved permission per magnet, for one stopped job copy to this exact saved client.
                                try {
                                    LateRouteGrants.tick(context, ProtocolMoveTarget(profile.id, profile.label, profile.aliasScope,
                                        connectionWitness = profile.identityWitness, ownerCurrent = ownerCurrent,
                                        createOperations = { intakeClients.getOrPut(profile.id) { factory() } }),
                                        io.github.gamesbyian.chunks.media.CompletionHandoff.clientBinding(expected),
                                        localAllowed = {
                                            privacyStore.loadInto(privacySession, TransferCollectionStore.LOCAL_ENGINE_SCOPE) &&
                                                privacySession.mayAct(TransferCollectionStore.LOCAL_ENGINE_SCOPE)
                                        }, ownerCurrent = ownerCurrent)
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (failure: Exception) {
                                    BackgroundFaults.note(context, BackgroundFaults.Step.CLIENT_ROUTES, failure)
                                    // A permission that was not claimed waits; a claimed one is never used again.
                                }
                            } finally {
                                lease.close()
                            }
                        }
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
    get() = if (backend == io.github.gamesbyian.chunks.model.RemoteBackendKind.ARIA2)
        "aria2-rule-caps-v2:$identityWitness" else null
