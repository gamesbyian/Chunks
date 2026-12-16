package io.github.gamesbyian.chunks

import android.content.Context
import android.os.ParcelFileDescriptor
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.PublicationAlreadyRecorded
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** Local-only transaction for one reviewed document in Downloads/Chunks Exports.
 * The caller supplies fresh approval for that exact output target. The worker
 * owns descriptor retirement and must return null when it cannot prove retirement.
 */
internal object LocalRarDownloadsExtraction {
    fun interface Worker {
        fun decodeAndRetire(
            legacyNumbering: Boolean, input: List<LocalArchiveDiskStage.ReadOnlyVolume>,
            output: ParcelFileDescriptor, outputBudget: Long
        ): String?
    }

    sealed interface Manual {
        data object Inspect : Manual
        class Save(val choice: LocalRarMember) : Manual
        class Unlock(val action: Manual, val password: ByteArray) : Manual {
            override fun toString() = "Manual RAR attempt (redacted)"
        }
    }

    sealed interface Outcome {
        class Contents(val files: List<LocalRarMember>) : Outcome
        data class Published(val receipt: OwnedMediaStoreDocumentPublication.Receipt) : Outcome
        data class PreviouslyPublished(val operationId: String) : Outcome
        data class NeedsAttention(val operationId: String) : Outcome
        data object Refused : Outcome
    }

    fun extractAutomatically(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: File,
        worker: Worker, approvalIsCurrent: () -> Boolean
    ): Outcome {
        val settings = LocalArchiveAutomaticSettings(context)
        return execute(context, engine, reviewed, candidate, privateCache, worker,
            { current -> settings.read().allows(current) }, approvalIsCurrent)
    }

    fun extract(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: File,
        worker: Worker, approvalIsCurrent: () -> Boolean
    ): Outcome = execute(context, engine, reviewed, candidate, privateCache, worker, { true }, approvalIsCurrent)

    fun manual(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, request: Manual, current: () -> Boolean
    ): Outcome {
        val unlock = request as? Manual.Unlock
        val password = unlock?.password
        try {
            if (unlock?.action is Manual.Unlock || !LocalRarAndroidWorker.packaged(context)) return Outcome.Refused
            if (password != null && (password.size !in 1..64 || password.any { it.toInt() !in 32..126 }))
                return Outcome.Refused
            return execute(context, engine, reviewed, candidate, context.cacheDir,
                LocalRarAndroidWorker(context, password) { !current() }, { true }, current, unlock?.action ?: request)
        } finally { password?.fill(0) }
    }

    private fun execute(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: File, worker: Worker,
        reviewIsAllowed: (LocalArchiveInventory.Review) -> Boolean, approvalIsCurrent: () -> Boolean,
        request: Manual? = null
    ): Outcome {
        fun stopped() = Thread.currentThread().isInterrupted || !reviewIsAllowed(reviewed) || !approvalIsCurrent()
        if (candidate.form == RarVolumeCandidates.Form.MIXED ||
            candidate.volumes.size !in (if (request == null) 2 else 1)..LocalArchiveOutputManifest.MAX_RAR_VOLUMES ||
            stopped()) return Outcome.Refused
        val privateRoot = runCatching { context.cacheDir.canonicalFile.toPath() }.getOrNull()
            ?: return Outcome.Refused
        val safeCache = runCatching { privateCache.canonicalFile.toPath().startsWith(privateRoot) }
            .getOrDefault(false)
        if (!safeCache) return Outcome.Refused
        // Refuse before hashing any input when there is no room for an output at all.
        outputBudget(privateCache) ?: return Outcome.Refused
        val captured = LocalArchiveInventory.captureExactInputStage(engine, reviewed, candidate, privateCache, ::stopped)
            ?: return Outcome.Refused
        return captured.use { staged ->
            if (stopped() || staged.sha256.size != candidate.volumes.size) return@use Outcome.Refused
            val group = operationId(context, reviewed, candidate, staged.sha256)
            val selected = (request as? Manual.Save)?.choice
            if (selected != null && !selected.sameSource(reviewed.nativeToken, group)) return@use Outcome.Refused
            val key = selected?.operationId ?: group
            val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@use previous(context, key)
            var outcome: Outcome = Outcome.Refused
            // Measured again after any private input copy. The private output and its
            // Downloads copy both need room on the shared volume.
            val budget = outputBudget(privateCache) ?: return@use Outcome.Refused
            staged.withReadOnlyVolumes { volumes ->
                LocalArchiveOutputStage.withVerifiedOutput(privateCache, budget,
                    ::stopped, decodeAndRetire = { output, budget ->
                        worker.decodeAndRetire(candidate.form == RarVolumeCandidates.Form.LEGACY_OR_SINGLE,
                            volumes, output, budget)
                    }) { manifest, bytes ->
                    val now = LocalArchiveInventory.review(engine, reviewed.infoHash)
                        ?: return@withVerifiedOutput null
                    if (now.full != reviewed.full || now.nativeToken != reviewed.nativeToken || now.savePath != reviewed.savePath ||
                        candidate !in now.candidates || !reviewIsAllowed(now) || !staged.intact() || stopped())
                        return@withVerifiedOutput null

                    if (request == Manual.Inspect) {
                        outcome = Outcome.Contents(manifest.members.indices.map { LocalRarMember(reviewed.nativeToken, group, manifest, it) })
                        return@withVerifiedOutput true
                    }
                    // Automatic extraction remains limited to one flat document.
                    if (selected != null && !selected.matches(reviewed.nativeToken, group, manifest)) return@withVerifiedOutput null
                    val member = selected?.member ?: manifest.members.singleOrNull() ?: return@withVerifiedOutput null
                    val name = selected?.requestedName ?: member.path
                    // Manual choice allows the same document, video and subtitle names as reviewed ZIP.
                    val mime = if (selected == null) OwnedMediaStoreDocumentPublication.flatMemberMime(name)
                        else OwnedMediaStoreDocumentPublication.zipMemberMime(name)
                    if (mime == null) return@withVerifiedOutput null
                    val source = if (selected == null) bytes else selected.open(bytes, ::stopped)
                        ?: return@withVerifiedOutput null
                    // Keep the genuine publication outcome even if closing an already
                    // verified private descriptor fails after the external transaction.
                    outcome = try {
                        Outcome.Published(OwnedMediaStoreDocumentPublication.publishVerified(context, name,
                            mime, source, member.size, member.sha256, exactOperationId = key, cancelled = ::stopped,
                            maxBytes = LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES))
                    } catch (_: PublicationAlreadyRecorded) {
                        previous(context, key)
                    } catch (_: Exception) {
                        Outcome.NeedsAttention(key)
                    }
                    true
                }
            }
            outcome
        }
    }

    private const val SPACE_RESERVE = 64L * 1024 * 1024

    /** Half of the space beyond a small reserve: one private verified output plus one published copy. */
    internal fun outputBudget(available: Long): Long? =
        ((available - SPACE_RESERVE) / 2).coerceAtMost(LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
            .takeIf { it > 0 }

    private fun outputBudget(privateCache: File): Long? =
        runCatching { outputBudget(android.os.StatFs(privateCache.absolutePath).availableBytes) }.getOrNull()

    private fun previous(context: Context, key: String): Outcome =
        if (OwnedMediaStorePublicationJournal.assess(context, key).verdict ==
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED) Outcome.PreviouslyPublished(key)
        else Outcome.NeedsAttention(key)

    /**
     * Native review tokens guard the current handle. The durable key survives handle recreation.
     * Archive cleanup derives the same key from freshly hashed volumes to find this publication.
     */
    internal fun operationId(
        context: Context, review: LocalArchiveInventory.Review, candidate: RarVolumeCandidates.Candidate,
        hashes: List<String>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun record(value: String) {
            val data = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(data.size).array())
            digest.update(data)
        }
        record("local-rar-downloads-v1")
        record(context.packageName)
        record(review.full?.encode() ?: review.infoHash)
        record(review.savePath)
        candidate.volumes.zip(hashes).forEach { (volume, hash) ->
            record(volume.file.index.toString())
            record(volume.file.path)
            record(hash)
        }
        return digest.digest().take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
