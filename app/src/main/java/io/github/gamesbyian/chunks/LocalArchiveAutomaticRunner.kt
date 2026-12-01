package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.privacy.TransferLockMode
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One extraction lane shared by observed Local inventory and the foreground service. */
internal object LocalArchiveAutomaticRunner {
    private val active = AtomicBoolean()
    private val executor = Executors.newSingleThreadExecutor { action ->
        Thread(action, "Chunks automatic extraction").apply { isDaemon = true }
    }

    // A refusal is retried after a new native handle, final selected-file
    // roster, or timing decision. Durable receipts fence possible publication.
    private data class Attempt(
        val token: String, val group: RarVolumeCandidates.Candidate,
        val timing: LocalArchiveAutomaticSettings.Values
    )
    private val attempted = object : LinkedHashMap<Attempt, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Attempt, Long>?) = size > 128
    }

    fun observe(
        context: Context, engine: LocalTorrentEngine, inventory: List<LocalTransferStatus>,
        observationCurrent: () -> Boolean
    ) {
        val app = context.applicationContext
        val settings = LocalArchiveAutomaticSettings(app)
        val preferences = settings.read()
        if (!preferences.enabled || !observationCurrent() || !LocalRarAndroidWorker.packaged(app) ||
            !active.compareAndSet(false, true)) return
        executor.execute {
            try {
                fun canRun() = observationCurrent() && LocalEngineHolder.current() === engine &&
                    settings.read().enabled && TransferPrivacyPolicyStore(app)
                        .mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER
                if (!canRun()) return@execute
                for (observed in inventory) {
                    if (!canRun()) break
                    if (!observed.metadataKnown || observed.error != null ||
                        (!preferences.early && observed.progressPpm != 1_000_000) ||
                        !settings.approved(observed.infoHash, observed.savePath)) continue
                    val review = LocalArchiveInventory.review(engine, observed.infoHash) ?: continue
                    if (review.nativeToken != observed.nativeReviewToken || review.savePath != observed.savePath ||
                        !settings.read().allows(review)) continue
                    fun authorized() = canRun() && settings.read().allows(review) &&
                        settings.approved(review.infoHash, review.savePath)
                    for (candidate in review.candidates) {
                        if (!authorized()) break
                        if (candidate.form == RarVolumeCandidates.Form.MIXED || candidate.volumes.size < 2 ||
                            !LocalArchiveInventory.canStageExactBytes(candidate)) continue
                        val attempt = Attempt(review.nativeToken, candidate, settings.read())
                        if ((attempted[attempt] ?: 0L) > SystemClock.elapsedRealtime()) continue
                        val worker = LocalRarAndroidWorker(app) { !authorized() }
                        var decoded = false
                        val outcome = LocalRarDownloadsExtraction.extractAutomatically(
                            app, engine, review, candidate, app.cacheDir,
                            LocalRarDownloadsExtraction.Worker { legacy, inputs, output, budget ->
                                decoded = true
                                worker.decodeAndRetire(legacy, inputs, output, budget)
                            }, ::authorized)
                        if (authorized()) {
                            attempted[attempt] = if (decoded ||
                                outcome != LocalRarDownloadsExtraction.Outcome.Refused) Long.MAX_VALUE
                            else SystemClock.elapsedRealtime() + 30_000L
                        }
                        return@execute
                    }
                }
            } catch (_: RuntimeException) {
                // The next accepted Local observation may try again.
            } finally { active.set(false) }
        }
    }
}
