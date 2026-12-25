package io.github.gamesbyian.chunks

import android.content.Context
import android.os.SystemClock
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.seedingIdentity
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
        val token: String, val group: Any,
        val timing: LocalArchiveAutomaticSettings.Values
    )
    /** A ZIP waits this often for space or a free worker, then saves what it can. */
    private const val WAITS = 3
    private val refused = object : LinkedHashMap<Attempt, Int>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Attempt, Int>) = size > 128
    }
    private val attempted = object : LinkedHashMap<Attempt, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Attempt, Long>?) = size > 128
    }

    /** Folders whose ZIPs were opened as one archive. */
    private val packs = java.util.Collections.newSetFromMap(object : LinkedHashMap<Attempt, Boolean>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Attempt, Boolean>?) = size > 128
    })

    fun observe(
        context: Context, engine: LocalTorrentEngine, inventory: List<LocalTransferStatus>,
        observationCurrent: () -> Boolean
    ) {
        val app = context.applicationContext
        val settings = LocalArchiveAutomaticSettings(app)
        if (!settings.read().enabled || !observationCurrent() ||
            !active.compareAndSet(false, true)) return
        executor.execute { io.github.gamesbyian.chunks.model.TransferActionLog.by(
            io.github.gamesbyian.chunks.model.TransferActionOrigin.ARCHIVES) pass@{
            try {
                fun canRun() = observationCurrent() && LocalEngineHolder.current() === engine &&
                    TransferPrivacyPolicyStore(app)
                        .mode(TransferCollectionStore.LOCAL_ENGINE_SCOPE) == TransferLockMode.NEVER
                if (!canRun()) return@pass
                // ZIP and 7z do not need the optional RAR worker.
                val rar = LocalRarAndroidWorker.packaged(app)
                for (observed in inventory) {
                    if (!canRun()) break
                    if (!observed.metadataKnown || observed.error != null) continue
                    val approval = settings.automaticApproval(observed.infoHash, observed.savePath, observed.nativeReviewToken, observed.verifiedV2Identity,
                        observed.seedingIdentity())
                        ?: continue
                    if (!approval.values.early && observed.progressPpm != 1_000_000) continue
                    val review = LocalArchiveInventory.review(engine, observed.infoHash) ?: continue
                    if (review.full != observed.verifiedV2Identity || review.nativeToken != observed.nativeReviewToken || review.savePath != observed.savePath ||
                        !approval.values.allows(review)) continue
                    fun authorized() = settings.stillApproved(approval) && canRun() &&
                        engine.fileCopyGeneration(observed.infoHash) == review.nativeToken
                    /** Receipts fence every publication; only a refusal before any write may retry. */
                    fun settle(attempt: Attempt, outcome: LocalZipTransferExtraction.Outcome?) {
                        if (!authorized()) return
                        val again = outcome is LocalZipTransferExtraction.Outcome.Refused
                        if (again) refused[attempt] = (refused[attempt] ?: 0) + 1
                        attempted[attempt] = if (again) SystemClock.elapsedRealtime() + 10 * 60_000L else Long.MAX_VALUE
                    }
                    fun open(attempt: Attempt, archive: LocalZipTransferExtraction.Review, file: LocalTransferFile) =
                        LocalZipTransferExtraction.extractAutomatically(app, engine, archive, file, approval.values.nested,
                            approval.values.nestedSets, strict = (refused[attempt] ?: 0) < WAITS, authorized = ::authorized)
                            .also { settle(attempt, it) }
                    /** A RAR or 7z that holds archives these settings open is left to the pass that opens them. */
                    fun holds(members: List<LocalArchiveOutputManifest.Member>) = LocalZipInnerSets.holds(
                        members.map { it.path to it.size }, approval.values.nested, approval.values.nestedSets)
                    fun openInside(attempt: Attempt, root: LocalArchiveRoot) { open(attempt, root.review, root.files.first()) }
                    for (candidate in review.candidates) {
                        if (!rar || !authorized()) break
                        if (candidate.form == RarVolumeCandidates.Form.MIXED || candidate.volumes.isEmpty() ||
                            !(LocalArchiveInventory.canStageExactBytes(candidate) ||
                                LocalArchiveInventory.canPinExactBytes(candidate))) continue
                        val attempt = Attempt(review.nativeToken, candidate, approval.values)
                        if ((attempted[attempt] ?: 0L) > SystemClock.elapsedRealtime()) continue
                        val worker = LocalRarAndroidWorker(app) { !authorized() }
                        var retiredReply = false
                        var backstopMs = 0L
                        val outcome = LocalRarDownloadsExtraction.extractAutomatically(
                            app, engine, review, candidate, app.cacheDir,
                            LocalRarDownloadsExtraction.Worker { legacy, inputs, output, budget ->
                                // No decode can be running after a refused bind. Only a
                                // dispatched transaction needs the size-dependent deadline.
                                val reply = worker.decodeAttempt(legacy, inputs, output, budget) { backstopMs = it }
                                retiredReply = reply != null
                                reply?.manifest
                            }, ::holds, ::authorized)
                        if (outcome == LocalRarDownloadsExtraction.Outcome.HoldsArchives)
                            openInside(attempt, LocalArchiveRoot.Rar(review, candidate))
                        else if (authorized()) {
                            // An unconfirmed worker exchange has no publication authority and can
                            // be retried after its wall-clock backstop has had time to retire it.
                            attempted[attempt] = if (retiredReply ||
                                outcome != LocalRarDownloadsExtraction.Outcome.Refused) Long.MAX_VALUE
                            // The single isolated service instance refuses a second decode while an
                            // unconfirmed one lives; wait for part of its remaining backstop, capped.
                            else SystemClock.elapsedRealtime() + (backstopMs - SystemClock.elapsedRealtime())
                                .coerceIn(30_000L, 10 * 60_000L)
                        }
                        return@pass
                    }
                    // ZIPs of the same approved transfer, under the same timing decision.
                    val zips = LocalZipTransferExtraction.review(engine, observed.infoHash) ?: continue
                    if (zips.token != review.nativeToken || zips.place != review.savePath || zips.full != review.full) continue
                    val packed = mutableSetOf<LocalTransferFile>()
                    if (approval.values.nestedSets) for (first in zips.zips.distinctBy { it.path.substringBeforeLast('/', "") }) {
                        if (!authorized()) break
                        // One archive spread over a folder's ZIPs is saved as its contents, never as loose volumes.
                        val pack = LocalZipPack.review(zips, first)?.takeIf { checkNotNull(it.root).ready() } ?: continue
                        val files = checkNotNull(pack.root).files
                        val attempt = Attempt(review.nativeToken, files, approval.values)
                        val due = attempted[attempt] ?: 0L
                        if (due == Long.MAX_VALUE) {
                            if (attempt in packs) packed += files
                            continue
                        }
                        if (due > SystemClock.elapsedRealtime()) { packed += files; continue }
                        if (!LocalZipPack.worthOpening(files) { LocalZipTransferExtraction.holdsOnlyAPart(app, engine, zips, it, ::authorized) == true }) {
                            if (authorized()) attempted[attempt] = Long.MAX_VALUE
                            continue
                        }
                        val outcome = open(attempt, pack, files.first())
                        // These ZIPs are not one archive, or it stayed closed too often: each is an ordinary ZIP again.
                        if (outcome is LocalZipTransferExtraction.Outcome.Refused && authorized() &&
                            (outcome.reason == LocalZipPack.NOT_ONE || (refused[attempt] ?: 0) > WAITS)) {
                            attempted[attempt] = Long.MAX_VALUE
                            continue
                        }
                        packs += attempt
                        return@pass
                    }
                    for (file in zips.zips) {
                        if (!authorized()) break
                        if (file in packed) continue
                        if (!LocalZipTransferExtraction.complete(file)) continue
                        val attempt = Attempt(review.nativeToken, file, approval.values)
                        if ((attempted[attempt] ?: 0L) > SystemClock.elapsedRealtime()) continue
                        val outcome = open(attempt, zips, file)
                        if (outcome != null) return@pass
                    }
                    // ZIPs split into volumes, joined first.
                    for (split in LocalArchiveRoot.splitZips(zips)) {
                        if (!authorized()) break
                        if (!split.ready()) continue
                        val attempt = Attempt(review.nativeToken, split.files, approval.values)
                        if ((attempted[attempt] ?: 0L) > SystemClock.elapsedRealtime()) continue
                        openInside(attempt, split)
                        return@pass
                    }
                    // Complete unencrypted 7z sets, likewise.
                    val sevens = LocalSevenZipInventory.review(engine, observed.infoHash) ?: continue
                    if (sevens.token != review.nativeToken || sevens.place != review.savePath || sevens.full != review.full) continue
                    for (group in sevens.groups) {
                        if (!authorized()) break
                        if (!group.canExtract) continue
                        val attempt = Attempt(review.nativeToken, group, approval.values)
                        if ((attempted[attempt] ?: 0L) > SystemClock.elapsedRealtime()) continue
                        val outcome = LocalSevenZipDownloadsPublication.extractAutomatically(app, engine, sevens, group, ::holds, ::authorized)
                        if (outcome?.holdsArchives == true) openInside(attempt, LocalArchiveRoot.SevenZip(sevens, group))
                        else if (authorized()) {
                            // Receipts fence every publication; only a refusal (no receipt written) may retry.
                            attempted[attempt] = if (outcome?.failed == LocalSevenZipDownloadsPublication.Outcome.Refused)
                                SystemClock.elapsedRealtime() + 10 * 60_000L else Long.MAX_VALUE
                        }
                        if (outcome != null) return@pass
                    }
                }
            } catch (_: RuntimeException) {
                // The next accepted Local observation may try again.
            } finally { active.set(false) }
        } }
    }
}
