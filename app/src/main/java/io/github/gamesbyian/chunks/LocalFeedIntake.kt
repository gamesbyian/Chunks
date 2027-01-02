package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.MagnetDraftCheck
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalPayloadCollisionSurvey
import io.github.gamesbyian.chunks.media.LocalTransferMediaController
import io.github.gamesbyian.chunks.media.TransferMediaController
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.UniversalAddRun
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.*
import io.github.gamesbyian.chunks.l10n.tr

@Composable
internal fun LocalFeedIntakeLoop(context: Context, controller: UniversalAddAttemptController,
                                lifecycle: Lifecycle, allowed: () -> Boolean) {
    val media = LocalTransferMediaController.current ?: return
    val app = context.applicationContext
    LaunchedEffect(controller, lifecycle, media) {
        withContext(Dispatchers.IO) {
            val privacy = TransferPrivacyPolicyStore(app)
            while (isActive) {
                val revision = TransferPrivacyPolicyStore.revision
                val foreground = TransferPrivacyRuntime.lifecycleRevision
                val minimized = lifecycle.currentStateFlow.value == Lifecycle.State.CREATED
                val lease = if (minimized) LocalEngineService.activeLease else null
                fun active() = isActive && allowed() &&
                    (if (minimized) lifecycle.currentStateFlow.value == Lifecycle.State.CREATED && lease?.current() == true
                    else lifecycle.currentStateFlow.value == Lifecycle.State.RESUMED) &&
                    foreground == TransferPrivacyRuntime.lifecycleRevision && revision == TransferPrivacyPolicyStore.revision
                try {
                    if (active() && privacy.mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER) {
                        FeedAutoIntake.runner(app).tickLocal(::active, LocalFeedTarget(app, controller, media, minimized), minimized)
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Keep durable dispatch records. A later pass can observe, never repeat, a submitted Add.
                }
                delay(60_000)
            }
        }
    }
}

internal class LocalFeedTarget(
    private val context: Context,
    private val controller: UniversalAddAttemptController,
    private val media: TransferMediaController,
    private val minimized: Boolean = false
) : FeedAutoIntake.Target {
    private fun downloads() = LocalDownloadPlaces.choice(context, LocalPlaceKind.PUBLIC_DOWNLOADS)
        ?.takeIf { it.verified }?.place

    override suspend fun observe(hash: String): FeedAutoIntake.ObservedJob? {
        val engine = LocalEngineHolder.current() ?: return null
        val place = downloads() ?: return null
        val row = engine.status(hash) ?: return null
        if (row.infoHash != hash || row.identityUnresolved || row.verifiedV2Identity != null ||
            !row.metadataKnown || !engine.registrationCurrent(row) || row.savePath != place.root.absolutePath ||
            LocalEngineHolder.current() !== engine) return null
        return LocalUniversalAddAdapter.observedPayloadStarted(row)?.let { FeedAutoIntake.ObservedJob(it) }
    }

    override suspend fun add(request: ClientAddRequest, eligible: () -> Boolean, beforeAdd: suspend () -> String?): ClientOperationOutcome =
        submit(request, eligible, beforeAdd, folder = false)

    override suspend fun addFolder(request: ClientAddRequest, eligible: () -> Boolean,
                                    beforeAdd: suspend () -> String?): ClientOperationOutcome =
        submit(request, eligible, beforeAdd, folder = true)

    private suspend fun submit(request: ClientAddRequest, eligible: () -> Boolean, beforeAdd: suspend () -> String?,
                               folder: Boolean): ClientOperationOutcome {
        val hash = request.source.infoHash
        fun refused(reason: String, why: ClientOperationOutcome.Why = ClientOperationOutcome.Why.OTHER) =
            ClientOperationOutcome.Refused(hash, reason, why)
        fun defer() = refused(tr("common.client_session_unavailable", "Client session unavailable"), ClientOperationOutcome.Why.UNAVAILABLE)
        if (!eligible()) return defer()
        val place = downloads() ?: return defer()
        val uri = (request.source as? ClientAddSource.Magnet)?.uri
        val magnet = uri?.let { MagnetDraftCheck.inspect(it) as? MagnetDraftCheck.Valid }
        val document = (request.source as? ClientAddSource.TorrentFile)?.bytes
        if (folder && (document == null || request.startNow)) return refused(tr("common.unsupported_local_folder",
            "Unsupported Local folder"))
        val reviewed = document?.let { localFeedDocument(it, hash, folder) }
        val intent = when {
            document != null -> {
                // Reuse the strict canonical info-only file and flat folder definitions. Never forward
                // tracker, web seed, private, resume or client extension instructions.
                if (reviewed == null) return refused(tr("local_feed_intake.unsupported_local_document", "Unsupported Local document"))
                LocalUniversalAddAdapter.torrentIntent(reviewed, place, "", request.startNow, false)
            }
            magnet != null && magnet.infoHash == hash -> {
                if (!localFeedMagnetAllowed(magnet, hash)) {
                    return refused(tr("local_feed_intake.only_a_trackerless_v1_magnet_with_an",
                        "Only a trackerless v1 magnet with an optional display name is supported"))
                }
                LocalUniversalAddAdapter.magnetIntent(magnet, place, "", request.startNow, false)
            }
            else -> return refused(tr("local_feed_intake.unsupported_local_source", "Unsupported Local source"))
        }
        val fence = LocalMutationFence.revision
        if (!eligible()) return defer()
        val engine = if (minimized) {
            val live = LocalEngineHolder.current() ?: return defer()
            if (request.startNow && !LocalEngineHolder.refreshSpeedCalendar(context)) return defer()
            live
        } else LocalEngineHolder.get(context, requireSpeedReadback = request.startNow)
        if (!eligible() || !fence.beginMutation()) return defer()
        try {
            val inventory = engine.completeIdentityInventory() ?: return defer()
            if (hash in inventory) return refused(tr("common.already_in_this_client", "Already in this client"),
                ClientOperationOutcome.Why.ALREADY_PRESENT)
            val session = LocalAddAttemptSession()
            val submission = withContext(Dispatchers.Main.immediate +
                io.github.gamesbyian.chunks.model.TransferActionRule(io.github.gamesbyian.chunks.model.TransferActionOrigin.FEED)) {
                UniversalAddSubmission.admitAndRun(controller, session.coordinator, intent,
                    EnvironmentCapabilities.local(), EnvironmentAvailability.LIVE, { true },
                    System.currentTimeMillis(), freeze = { ticket ->
                        session.bindPlace(ticket, place)
                        LocalNativeAddExecutor<LocalAddResult>(session, place, { it }) { boundary, returned ->
                            withContext(Dispatchers.IO) {
                                val root = LocalDownloadPlaces.materialize(place)
                                val key = localAddedKey(hash)
                                if (root == null || key == null || !eligible() ||
                                    (reviewed != null && LocalPayloadCollisionSurvey.inspect(root,
                                        listOf(reviewed.preview.name)) !is LocalPayloadCollisionSurvey.Result.ClearAtObservation) ||
                                    !media.prepareForAdd(key, false) || LocalEngineHolder.current() !== engine ||
                                    beforeAdd() != null) LocalAddResult.Refused(tr("local_feed_intake.local_intake_stopped",
                                        "Local intake stopped"))
                                else synchronized(engine) {
                                    // The native Add methods and Stop All inventory take this same monitor.
                                    // A queued write must recheck authority after waiting for it.
                                    if ((minimized && !engine.hasRunningOrQueuedTransfers()) || !eligible() ||
                                            LocalEngineHolder.current() !== engine) {
                                        LocalAddResult.Refused(tr("local_feed_intake.local_intake_stopped", "Local intake stopped"))
                                    } else if (document != null) {
                                        val frozen = requireNotNull(ticket.intent.source.metainfoForSubmission())
                                        if (folder && (!WatchedAddSchedule.destinationClear(place.root, root,
                                                requireNotNull(reviewed).preview.name) || !eligible()))
                                            return@synchronized LocalAddResult.Refused(tr("local_feed_intake.folder_exists_or_permission_ended",
                                                "Folder exists or permission ended"))
                                        boundary.enter()
                                        val added = engine.addStoppedChecked(frozen, root).also(returned::set)
                                        if (request.startNow && added is LocalAddResult.AddedStopped &&
                                            added.status.infoHash == hash && eligible()) {
                                            engine.setRegisteredStarted(added.status, true) {
                                                LocalAddExecution.addCapacityHold(engine, added.status)
                                                    ?: if (LocalEngineHolder.current() === engine &&
                                                        (!minimized || engine.hasRunningOrQueuedTransfers()) &&
                                                        downloads() == place && eligible()) null else tr("local_feed_intake.local_intake_stopped",
                                                            "Local intake stopped")
                                            }
                                        }
                                        added
                                    } else {
                                        val normalized = requireNotNull(magnet).normalized
                                        boundary.enter()
                                        engine.addMagnet(normalized, root,
                                            autoStartAfterMetadata = request.startNow).also(returned::set)
                                    }
                                }
                            }
                        }
                    }, followUp = LocalNativeAddObserver(session))
            }
            if (submission !is UniversalAddSubmission.RunResult.Ran) return defer()
            val run = submission.run
            if (!run.writeMayHaveHappened) return if (folder) refused(tr("local_feed_intake.folder_add_refused", "Folder Add refused")) else defer()
            if (run !is UniversalAddRun.Completed) return ClientOperationOutcome.Uncertain(hash, tr("local_feed_intake.check_local_transfers",
                "Check Local transfers"))
            if (run.result is LocalAddResult.Refused) return refused(tr("local_feed_intake.local_add_refused", "Local Add refused"))
            if (!minimized) LocalEngineService.start(context)
            return ClientOperationOutcome.Pending(hash, null, tr("local_feed_intake.waiting_for_local_metadata_and_start_readback",
                "Waiting for Local metadata and Start readback"))
        } finally {
            fence.settledMutation()
            val revision = fence.snapshot()
            LocalEngineHolder.current()?.completeIdentityInventory()?.let { fence.acceptObservation(revision, it) }
        }
    }
}

private fun localFeedDocument(bytes: ByteArray, hash: String, folder: Boolean): PendingLocalAdd? = runCatching {
    val plan = if (folder) TorrentMetainfoReader.routingFolder(bytes) else TorrentMetainfoReader.browserDefinition(bytes)
    require(plan.infoHashV1 == hash && plan.name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9 ._-]{0,179}")))
    PendingLocalAdd(TorrentMetainfoReader.reviewLocalFile(bytes), bytes)
}.getOrNull()

/** Main-thread lifecycle handoff. No Activity, intent, credential or restart token survives here. */
internal object LocalIntakeContinuation {
    private val screens = mutableSetOf<Any>()
    private var continuation: Job? = null

    fun opened(token: Any) {
        screens.add(token)
        continuation?.cancel()
        continuation = null
    }

    fun closed(app: Context, token: Any, finished: Boolean) {
        if (!screens.remove(token) || screens.isNotEmpty() || !finished) return
        val lease = LocalEngineService.activeLease?.takeIf { it.current() } ?: return
        continuation = CoroutineScope(Dispatchers.Main.immediate).launch {
            val controller = UniversalAddAttemptController { this }
            withContext(Dispatchers.IO) {
                val privacy = TransferPrivacyPolicyStore(app)
                while (isActive && lease.current()) {
                    delay(60_000)
                    val revision = TransferPrivacyPolicyStore.revision
                    val lifecycle = TransferPrivacyRuntime.lifecycleRevision
                    fun current() = isActive && lease.current() &&
                        revision == TransferPrivacyPolicyStore.revision &&
                        lifecycle == TransferPrivacyRuntime.lifecycleRevision
                    try {
                        if (!current() || privacy.mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) != TransferLockMode.NEVER) break
                        val media = io.github.gamesbyian.chunks.media.ChunksMedia.get(app).controller
                        FeedAutoIntake.runner(app).tickLocal(::current,
                            LocalFeedTarget(app, controller, media, minimized = true), closed = true)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        // On failure, leave any dispatch record for reconciliation when the app reopens.
                        break
                    }
                }
            }
        }
    }
}

internal fun localFeedMagnetAllowed(magnet: MagnetDraftCheck.Valid, hash: String): Boolean {
    val fields = magnet.normalized.substringAfter('?').split('&')
    return magnet.infoHash == hash && fields.count { it == "xt=urn:btih:$hash" } == 1 &&
        fields.all { it == "xt=urn:btih:$hash" || it.startsWith("dn=") }
}
