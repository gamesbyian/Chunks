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
        /** Every listed member, in one decode. Each keeps its own publication operation ID. */
        class SaveAll(val choices: List<LocalRarMember>) : Manual
        class Unlock(val action: Manual, val password: ByteArray) : Manual {
            override fun toString() = "Manual RAR attempt (redacted)"
        }
    }

    sealed interface Outcome {
        class Contents(val files: List<LocalRarMember>) : Outcome
        data class Published(val receipt: OwnedMediaStoreDocumentPublication.Receipt) : Outcome
        data class PreviouslyPublished(val operationId: String) : Outcome
        /** [wholeArchive]: every manifest member is verified, so the volumes can be checked for cleanup.
         * [unverified]: earlier saves whose receipt no longer reads back; they are not saved again. */
        data class PublishedAll(val saved: Int, val previously: Int, val wholeArchive: Boolean,
                                val unverified: Int = 0) : Outcome
        data class NeedsAttention(val operationId: String) : Outcome
        data object Refused : Outcome
        /** Nothing was saved: this archive holds others that automatic extraction should open too. */
        data object HoldsArchives : Outcome
    }

    fun extractAutomatically(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: File,
        worker: Worker, defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean = { false }, approvalIsCurrent: () -> Boolean
    ): Outcome {
        val settings = LocalArchiveAutomaticSettings(context)
        return execute(context, engine, reviewed, candidate, privateCache, worker,
            { current -> settings.read().allows(current) }, approvalIsCurrent, defer = defer)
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
        request: Manual? = null, defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean = { false }
    ): Outcome = run(context, engine, reviewed, candidate, privateCache, worker, reviewIsAllowed, approvalIsCurrent, request, defer).also {
        val saved = when (it) {
            is Outcome.Published -> 1
            is Outcome.PublishedAll -> it.saved
            else -> 0
        }
        recordSavedFiles(engine, reviewed.infoHash, io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT, saved,
            all = it !is Outcome.PublishedAll || it.unverified == 0)
    }

    private fun run(
        context: Context, engine: LocalTorrentEngine, reviewed: LocalArchiveInventory.Review,
        candidate: RarVolumeCandidates.Candidate, privateCache: File, worker: Worker,
        reviewIsAllowed: (LocalArchiveInventory.Review) -> Boolean, approvalIsCurrent: () -> Boolean,
        request: Manual?, defer: (List<LocalArchiveOutputManifest.Member>) -> Boolean
    ): Outcome {
        fun stopped() = Thread.currentThread().isInterrupted || !reviewIsAllowed(reviewed) || !approvalIsCurrent()
        if (candidate.form == RarVolumeCandidates.Form.MIXED ||
            candidate.volumes.size !in 1..LocalArchiveOutputManifest.MAX_RAR_VOLUMES ||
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
            val all = (request as? Manual.SaveAll)?.choices
            if (all != null && (all.isEmpty() || all.any { !it.sameSource(reviewed.nativeToken, group) } ||
                    all.map { it.member }.toSet().size != all.size ||
                    all.any { OwnedMediaStoreDocumentPublication.zipMemberMime(it.requestedName) == null }))
                return@use Outcome.Refused
            val key = selected?.operationId ?: group
            val path = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")
            if (all == null && Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return@use previous(context, key)
            // An automatic multi-file save that already completed is not decoded again.
            if (request == null) LocalRarGroupOutputs.read(context, automaticId(group))?.let { done ->
                return@use Outcome.PublishedAll(0, done.size, LocalRarGroupOutputs.read(context, group) != null)
            }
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
                    if (all != null) {
                        if (all.any { !it.matches(reviewed.nativeToken, group, manifest) }) return@withVerifiedOutput null
                        outcome = saveAll(context, group, manifest, all, bytes, ::stopped)
                        return@withVerifiedOutput true
                    }
                    if (request == null && defer(manifest.members)) {
                        outcome = Outcome.HoldsArchives
                        return@withVerifiedOutput true
                    }
                    if (request == null && manifest.members.size > 1) {
                        outcome = saveAutomatically(context, reviewed.nativeToken, group, manifest, bytes, ::stopped)
                            ?: return@withVerifiedOutput null
                        return@withVerifiedOutput true
                    }
                    // A one-file automatic extraction keeps its exact name and the group's own key.
                    if (selected != null && !selected.matches(reviewed.nativeToken, group, manifest)) return@withVerifiedOutput null
                    val member = selected?.member ?: manifest.members.singleOrNull() ?: return@withVerifiedOutput null
                    val name = selected?.requestedName ?: member.path
                    // Both allow the same document, video and subtitle names as reviewed ZIP. A folder or
                    // a name that would need substitution (such as a comma) has no type and is refused.
                    val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(name)
                    if (mime == null) return@withVerifiedOutput null
                    if (!LocalArchiveSpace.fits(member.size)) return@withVerifiedOutput null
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

    /**
     * Automatic save of a multi-file archive: the top-level files whose exact names have a supported
     * type, each under the same operation ID as a manual save. Others are left for review. Once every
     * chosen file has a receipt the subset is recorded, so later passes skip the decode.
     */
    private fun saveAutomatically(
        context: Context, token: String, group: String, manifest: LocalArchiveOutputManifest.Manifest,
        bytes: java.io.InputStream, stopped: () -> Boolean
    ): Outcome? {
        val choices = manifest.members.indices.map { LocalRarMember(token, group, manifest, it) }.filter {
            '/' !in it.member.path && it.requestedName == it.member.path &&
                OwnedMediaStoreDocumentPublication.zipMemberMime(it.member.path) != null
        }
        if (choices.isEmpty()) return null
        val outcome = saveAll(context, group, manifest, choices, bytes, stopped)
        // Every choice now has a receipt, verified or not, and receipts are never replayed:
        // a later decode could publish nothing more.
        if (outcome is Outcome.PublishedAll && outcome.saved + outcome.previously + outcome.unverified == choices.size)
            LocalRarGroupOutputs.record(context, automaticId(group), choices.map { it.operationId })
        return outcome
    }

    /** Distinct from every group and member ID, so it never stands for a whole-group record. */
    internal fun automaticId(group: String) = MessageDigest.getInstance("SHA-256")
        .digest("rar-automatic-subset-v1:$group".toByteArray())
        .take(16).joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Consumes the verified stage in manifest order; members not chosen are skipped unread. */
    private fun saveAll(
        context: Context, group: String, manifest: LocalArchiveOutputManifest.Manifest,
        choices: List<LocalRarMember>, bytes: java.io.InputStream, stopped: () -> Boolean
    ): Outcome {
        var saved = 0
        var previously = 0
        var unverified = 0
        val verified = mutableListOf<String>()
        for (member in manifest.members) {
            if (stopped()) return if (saved + previously == 0) Outcome.Refused else Outcome.NeedsAttention(group)
            val choice = choices.firstOrNull { it.member == member }
            if (choice == null) {
                if (!skip(bytes, member.size, stopped)) return Outcome.NeedsAttention(group)
                continue
            }
            val key = choice.operationId
            val journal = OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")
            if (Files.exists(journal, LinkOption.NOFOLLOW_LINKS)) {
                // A receipt is never replayed. One that no longer verifies only blocks cleanup.
                if (!skip(bytes, member.size, stopped)) return Outcome.NeedsAttention(group)
                if (previous(context, key) is Outcome.PreviouslyPublished) { previously++; verified += key }
                else unverified++
                continue
            }
            if (!LocalArchiveSpace.fits(member.size))
                return if (saved + previously + unverified == 0) Outcome.Refused else Outcome.NeedsAttention(group)
            val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(choice.requestedName)
                ?: return Outcome.NeedsAttention(group)
            try {
                OwnedMediaStoreDocumentPublication.publishVerified(context, choice.requestedName, mime,
                    bounded(bytes, member.size), member.size, member.sha256, exactOperationId = key,
                    cancelled = stopped, maxBytes = LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
            } catch (_: Exception) {
                // Stream position and the row are both uncertain: stop here, keep earlier files.
                return Outcome.NeedsAttention(key)
            }
            saved++
            verified += key
        }
        val whole = verified.size == manifest.members.size &&
            (verified.singleOrNull() == group || LocalRarGroupOutputs.record(context, group, verified))
        return Outcome.PublishedAll(saved, previously, whole, unverified)
    }

    internal fun skip(bytes: java.io.InputStream, size: Long, stopped: () -> Boolean): Boolean {
        val buffer = ByteArray(64 * 1024)
        var left = size
        while (left > 0) {
            if (stopped()) return false
            val count = bytes.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (count <= 0) return false
            left -= count
        }
        return true
    }

    internal fun bounded(bytes: java.io.InputStream, size: Long): java.io.InputStream = Slice(bytes, size)

    /** The next [left] bytes of an ordered stream. Closing it leaves the stream open for the next file. */
    internal class Slice(private val bytes: java.io.InputStream, private var left: Long) : java.io.InputStream() {
        override fun read(): Int {
            if (left == 0L) return -1
            return bytes.read().also { if (it >= 0) left-- }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (left == 0L) return -1
            return bytes.read(b, off, minOf(left, len.toLong()).toInt()).also { if (it > 0) left -= it }
        }
        /** Passes over whatever was not read. */
        fun finish(stopped: () -> Boolean): Boolean = skip(bytes, left, stopped).also { if (it) left = 0L }
    }

    private const val MIN_RESERVE = 64L * 1024 * 1024
    private const val MAX_RESERVE = 500L * 1024 * 1024
    private const val SMALL_BUDGET = 16L * 1024 * 1024

    /**
     * Half of the space beyond a reserve like Android's low-storage threshold (10% of the volume,
     * at most 500 MiB): one private verified output plus one published copy. When that leaves
     * nothing, small outputs keep the earlier 16 MiB budget if it still fits above 64 MiB.
     */
    internal fun outputBudget(available: Long, total: Long): Long? {
        val reserve = (total / 10).coerceIn(MIN_RESERVE, MAX_RESERVE)
        val large = ((available - reserve) / 2).coerceAtMost(LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES)
        return when {
            large >= SMALL_BUDGET -> large
            available - 2 * SMALL_BUDGET >= MIN_RESERVE -> SMALL_BUDGET
            else -> null
        }
    }

    internal fun outputBudget(privateCache: File): Long? = runCatching {
        val space = android.os.StatFs(privateCache.absolutePath)
        outputBudget(space.availableBytes, space.totalBytes)
    }.getOrNull()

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
