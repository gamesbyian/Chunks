package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import io.github.gamesbyian.chunks.discovery.FeedAutoIntake
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.media.LocalTransferMediaController
import io.github.gamesbyian.chunks.media.TransferMediaController
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentCapabilities
import io.github.gamesbyian.chunks.model.UniversalAddRun
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import io.github.gamesbyian.chunks.privacy.TransferPrivacyRuntime
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import kotlinx.coroutines.*

@Composable
internal fun LocalFeedIntakeLoop(context: Context, controller: UniversalAddAttemptController,
                                lifecycle: Lifecycle, allowed: () -> Boolean) {
    val media = LocalTransferMediaController.current ?: return
    val app = context.applicationContext
    LaunchedEffect(controller, lifecycle, media) {
        withContext(Dispatchers.IO) {
            val privacy = TransferPrivacyPolicyStore(app)
            val runner = FeedAutoIntake.runner(app)
            while (isActive) {
                val revision = TransferPrivacyPolicyStore.revision
                val foreground = TransferPrivacyRuntime.lifecycleRevision
                fun active() = isActive && allowed() && lifecycle.currentStateFlow.value.isAtLeast(Lifecycle.State.RESUMED) &&
                    foreground == TransferPrivacyRuntime.lifecycleRevision && revision == TransferPrivacyPolicyStore.revision
                try {
                    if (active() && privacy.mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER) {
                        runner.tickLocal(::active, LocalFeedTarget(app, controller, media))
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
    private val media: TransferMediaController
) : FeedAutoIntake.Target {
    private fun downloads() = LocalDownloadPlaces.choices(context).singleOrNull {
        it.place.kind == LocalPlaceKind.PUBLIC_DOWNLOADS && it.verified
    }?.place

    override suspend fun started(hash: String): Boolean? {
        val engine = LocalEngineHolder.current() ?: return null
        val place = downloads() ?: return null
        val row = engine.status(hash) ?: return null
        if (row.infoHash != hash || row.identityUnresolved || row.verifiedV2Identity != null ||
            !row.metadataKnown || !engine.registrationCurrent(row) || row.savePath != place.root.absolutePath ||
            LocalEngineHolder.current() !== engine) return null
        return LocalUniversalAddAdapter.observedPayloadStarted(row)
    }

    override suspend fun add(request: ClientAddRequest, eligible: () -> Boolean, beforeAdd: suspend () -> String?): ClientOperationOutcome {
        val uri = (request.source as? ClientAddSource.Magnet)?.uri.orEmpty()
        val checked = MagnetDraftCheck.inspect(uri) as? MagnetDraftCheck.Valid
            ?: return ClientOperationOutcome.Refused("", "Unsupported Local source")
        val hash = checked.infoHash
        fun refused(reason: String) = ClientOperationOutcome.Refused(hash, reason)
        fun defer() = refused("Client session unavailable")
        // Never turn a feed into unattended tracker, web seed, peer or URL authorization.
        val fields = checked.normalized.substringAfter('?').split('&')
        if (fields.count { it == "xt=urn:btih:$hash" } != 1 ||
            fields.any { it != "xt=urn:btih:$hash" && !it.startsWith("dn=") }) {
            return refused("Only a trackerless v1 magnet with an optional display name is supported")
        }
        if (!eligible()) return defer()
        val place = downloads() ?: return defer()
        val intent = LocalUniversalAddAdapter.magnetIntent(checked, place, "", request.startNow, false)
        val fence = LocalMutationFence.revision
        if (!eligible()) return defer()
        val engine = LocalEngineHolder.get(context, requireSpeedReadback = request.startNow)
        if (!eligible() || !fence.beginMutation()) return defer()
        try {
            val inventory = engine.completeIdentityInventory() ?: return defer()
            if (hash in inventory) return refused("Already in this client")
            val session = LocalAddAttemptSession()
            val submission = withContext(Dispatchers.Main.immediate) {
                UniversalAddSubmission.admitAndRun(controller, session.coordinator, intent,
                    EnvironmentCapabilities.local(), EnvironmentAvailability.LIVE, { true },
                    System.currentTimeMillis(), freeze = { ticket ->
                        session.bindPlace(ticket, place)
                        LocalNativeAddExecutor<LocalAddResult>(session, place, { it }) { boundary, returned ->
                            withContext(Dispatchers.IO) {
                                val root = LocalDownloadPlaces.materialize(place)
                                val key = localAddedKey(hash)
                                if (root == null || key == null || !eligible() ||
                                    !media.prepareForAdd(key, false) || LocalEngineHolder.current() !== engine ||
                                    beforeAdd() != null) LocalAddResult.Refused("Local intake stopped")
                                else {
                                    boundary.enter()
                                    engine.addMagnet(checked.normalized, root,
                                        autoStartAfterMetadata = request.startNow).also(returned::set)
                                }
                            }
                        }
                    }, followUp = LocalNativeAddObserver(session))
            }
            if (submission !is UniversalAddSubmission.RunResult.Ran) return defer()
            val run = submission.run
            if (!run.writeMayHaveHappened) return defer()
            if (run !is UniversalAddRun.Completed) return ClientOperationOutcome.Uncertain(hash, "Check Local transfers")
            if (run.result is LocalAddResult.Refused) return refused("Local Add refused")
            LocalEngineService.start(context)
            return ClientOperationOutcome.Pending(hash, null, "Waiting for Local metadata and Start readback")
        } finally {
            fence.settledMutation()
            val revision = fence.snapshot()
            LocalEngineHolder.current()?.completeIdentityInventory()?.let { fence.acceptObservation(revision, it) }
        }
    }
}
