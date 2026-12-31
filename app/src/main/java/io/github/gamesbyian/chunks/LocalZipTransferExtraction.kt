package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Environment
import android.os.StatFs
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalVerifiedFileInventory
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.SplitZip
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.ZipArchiveInventory
import io.github.gamesbyian.chunks.model.ZipCentralDirectoryTypes
import io.github.gamesbyian.chunks.model.ZipEntryPreflight
import io.github.gamesbyian.chunks.model.ZipPreflightLimits
import io.github.gamesbyian.chunks.model.ZipPreflightStatus
import io.github.gamesbyian.chunks.storage.AnonymousZipReviewStage
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal
import io.github.gamesbyian.chunks.storage.PublicationAlreadyRecorded
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import io.github.gamesbyian.chunks.l10n.tr

/**
 * A complete ZIP inside a Local transfer, saved member by member to Downloads/Chunks Exports.
 *
 * The ZIP's bytes are checked against the torrent's verified pieces through the same descriptor
 * that is decoded (a private copy up to 128 MiB, otherwise the completed file pinned in place).
 * Review decodes every member once, checking its declared size and CRC, and records its SHA-256.
 * Save captures and checks the ZIP again, requires the same whole-file SHA-256, and streams each
 * chosen member through the same size and CRC check to the owned publisher, which independently
 * reads the new row back against the reviewed SHA-256 before publishing it. Each member has its
 * own durable operation ID; an existing record is reported, never replayed. The ZIP is never
 * modified or deleted.
 */
internal object LocalZipTransferExtraction {
    const val MAX_ZIP_BYTES = 64L * 1024 * 1024 * 1024
    const val MAX_FILES = 1_000
    private val LIMITS = ZipPreflightLimits(maxEntries = MAX_FILES, maxDeclaredBytes = MAX_ZIP_BYTES)

    data class Review(val hash: String, val token: String, val place: String, val full: TorrentIdentity?,
                      val zips: List<LocalTransferFile>,
                      /** Set when the reviewed archive is the transfer's own RAR or 7z set; [zips] is then its first volume. */
                      val root: LocalArchiveRoot? = null,
                      /** The volumes of each ZIP that is split over several files, in order; none of them is in [zips]. */
                      val splits: List<List<LocalTransferFile>> = emptyList()) {
        fun ready(file: LocalTransferFile) = root?.ready() ?: complete(file)
    }

    /** At most this many archives, bytes and time are spent on archives inside one reviewed ZIP. */
    private const val MAX_INNER_DEPTH = 2
    private const val MAX_INNER_ZIPS = 64
    private const val MAX_INNER_ZIP_BYTES = 256L * 1024 * 1024
    private const val MAX_INNER_STAGED = 4L * 1024 * 1024 * 1024
    private const val INNER_NANOS = 10L * 60 * 1_000_000_000

    /**
     * What an archive inside the ZIP holds, or why it was not opened. [password] when a password is or may be missing.
     * [set] names the volumes of a RAR or 7z archive; null for a ZIP.
     */
    data class Inner(val files: Int, val problem: String?, val password: Boolean = false, val set: LocalZipInnerSets.Set? = null)

    /**
     * [archives] are the archives around this file, outermost first, below the reviewed ZIP itself. [locked] when one of
     * them was opened with a password although the reviewed ZIP may not need it. [inner] is set for an archive, on the
     * first of its volumes; [partOf] names that first volume on the others.
     */
    data class Member(val path: String, val size: Long, val sha256: String, val archives: List<String> = emptyList(),
                      val locked: Boolean = false, val inner: Inner? = null, val partOf: String? = null,
                      /** One of the transfer's own volumes: never a file to save, and never copied. */
                      val source: Boolean = false) {
        /** Names this file among all levels; a plain path at the top level. */
        val key get() = (archives + path).joinToString("\u0000")
        val shownPath get() = (archives + path).joinToString(" › ")
        val name get() = path.substringAfterLast('/')
        /** The owned publisher disallows commas; shown before Save. */
        val requestedName get() = name.replace(',', '_')
        val supported get() = !source && size <= OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES &&
            OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName) != null
    }

    sealed interface Inspection {
        data class Verified(val file: LocalTransferFile, val zipSha256: String, val members: List<Member>,
                            /** Saving needs the archive password again; it is never kept with the review. */
                            val encrypted: Boolean = false,
                            /** Each volume's own SHA-256 when the archive is a RAR or 7z set. */
                            val hashes: List<String> = listOf(zipSha256)) : Inspection
        /** Nothing was decoded: the ZIP has protected files and no password, or the wrong one, was given. */
        data class NeedsPassword(val refused: Boolean) : Inspection
        data class Refused(val reason: String, /** [Refusal.notOne] */ val notOne: Boolean = false) : Inspection
    }

    sealed interface Outcome {
        data class Saved(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                         val wholeArchive: Boolean = false) : Outcome
        data class NeedsAttention(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                                  val operationId: String) : Outcome
        data class Refused(val reason: String, /** [Refusal.notOne] */ val notOne: Boolean = false) : Outcome
        /** An unexpected failure with no counts: never described as nothing saved. */
        data object Uncertain : Outcome
    }

    fun complete(file: LocalTransferFile) = file.wanted && file.priority > 0 && file.doneBytes == file.sizeBytes &&
        file.sizeBytes in 22L..MAX_ZIP_BYTES

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? =
        LocalArchiveInventory.observe(engine, infoHash)?.let(::review)

    fun review(inventory: LocalVerifiedFileInventory): Review {
        val status = inventory.status
        val files = inventory.files.filter { it.sizeBytes > 0 }
        val byPath = files.associateBy { it.path }
        val splits = SplitZip.sets(files.map { it.path }).map { set -> set.map(byPath::getValue) }
        val volumes = splits.flatten().toSet()
        val zips = files.filter { it.path.endsWith(".zip", ignoreCase = true) && it !in volumes }
        return Review(status.infoHash, status.nativeReviewToken, status.savePath, status.verifiedV2Identity, zips, splits = splits)
    }

    fun matches(engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile): Boolean {
        reviewed.root?.let { return it.current(engine) }
        val current = review(engine, reviewed.hash) ?: return false
        return current.full == reviewed.full && current.token == reviewed.token && current.place == reviewed.place &&
            file in current.zips
    }

    private fun stage(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                      cancelled: () -> Boolean): LocalArchiveInputStage? {
        if (file !in reviewed.zips || !reviewed.ready(file) || cancelled() || !matches(engine, reviewed, file)) return null
        return LocalArchiveInventory.captureFilesInputStage(engine, reviewed.hash, reviewed.token, reviewed.place,
            reviewed.full, reviewed.root?.files ?: listOf(file), context.cacheDir, cancelled) { !cancelled() && matches(engine, reviewed, file) }
    }

    /** The ZIP through its lent descriptor; /proc reopens that exact open file, never the pathname. */
    private fun <T> withZip(staged: LocalArchiveInputStage, use: (File) -> T): T? =
        staged.withReadOnlyVolumes { volumes ->
            val volume = volumes.singleOrNull() ?: return@withReadOnlyVolumes null
            use(File("/proc/self/fd/${volume.descriptor.fd}"))
        }

    /**
     * The volumes of a RAR or 7z [root] as entries, each read through its own lent descriptor in the same way. Those of a
     * pack are private copies out of its ZIPs. A refusal is returned from inside, where the stage would swallow it.
     */
    private fun <T> withVolumes(staged: LocalArchiveInputStage, root: LocalArchiveRoot, password: CharArray?, stage: InnerStage,
                                cancelled: () -> Boolean, refused: (Refusal) -> T,
                                use: (LocalZipInnerSets.Set, Map<String, LocalZipMemberSource.Entry>) -> T): T? =
        staged.withReadOnlyVolumes { volumes ->
            if (volumes.size != root.files.size) return@withReadOnlyVolumes null
            val set = root.set ?: return@withReadOnlyVolumes try {
                LocalZipPack.withVolumes(volumes.map { File("/proc/self/fd/${it.descriptor.fd}") }, password, stage, LIMITS, cancelled, use)
            } catch (refusal: Refusal) { refused(refusal) }
            use(set, root.files.zip(volumes).associate { (file, volume) ->
                file.path to entry(file.path, volume.size, LocalZipInnerSets.Copy(File("/proc/self/fd/${volume.descriptor.fd}"), volume.size, volume.sha256))
            })
        }

    /** O053: whether [file] holds only a part of an archive, so that the ZIPs beside it may hold the rest. Null when it could not be read. */
    fun holdsOnlyAPart(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile, authorized: () -> Boolean): Boolean? {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        return stage(context, engine, reviewed, file, ::cancelled)?.use { input ->
            withZip(input) { path ->
                if (ZipArchiveInventory.inspect(path, LIMITS, MAX_ZIP_BYTES, LocalZipMemberSource::describe).status == ZipPreflightStatus.BLOCKED) false
                else LocalZipPack.holdsOnlyAPart(LocalZipMemberSource.open(path, encrypted(path), null).use { zip ->
                    zip.entries.filterNot { it.directory }.map { it.name to it.size } })
            }
        }
    }

    /** One name for the exact bytes under review. */
    private fun whole(hashes: List<String>) = hashes.singleOrNull() ?: archiveReceiptId("local-archive-volumes-v1", *hashes.toTypedArray())

    fun inspect(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                password: CharArray? = null, nested: Boolean = true, sets: Boolean = true,
                strict: Boolean = false, authorized: () -> Boolean): Inspection {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val staged = stage(context, engine, reviewed, file, ::cancelled)
            ?: return Inspection.Refused(tr("local_zip_transfer_extraction.the_archives_bytes_could_not_be_matched",
                "The archive's bytes could not be matched to the torrent's verified pieces."))
        return staged.use { input ->
            val root = reviewed.root
            if (input.sha256.size != (root?.files?.size ?: 1)) return@use Inspection.Refused(tr("local_zip_transfer_extraction.the_archive_could_not_be_read",
                "The archive could not be read."))
            // A refusal is returned from inside the lending lambda so its reason survives either stage.
            fun inner(bytes: Long) = if (nested || sets || root != null) Nested(bytes, innerStage(context, ::cancelled),
                LocalZipInnerSets.AndroidDecoder(context), zips = nested, strict = strict,
                inside = sets, rooted = root != null) else null
            val decoded: Any? = if (root != null) withVolumes<Any>(input, root, password, innerStage(context, ::cancelled), ::cancelled, { it }) { set, entries ->
                try { decodeRoot(set, entries, password, checkNotNull(inner(root.files.sumOf { it.sizeBytes })), ::cancelled) to false }
                catch (refusal: Refusal) { refusal }
            } else withZip(input) { path ->
                try { decodeAll(path, password, inner(file.sizeBytes), ::cancelled) to encrypted(path) } catch (refusal: Refusal) { refusal }
            }
            val members = when (decoded) {
                is Refusal -> return@use decoded.password?.let(Inspection::NeedsPassword) ?: Inspection.Refused(decoded.reason, decoded.notOne)
                is Pair<*, *> -> (decoded.first as List<*>).filterIsInstance<Member>()
                else -> return@use Inspection.Refused(tr("local_zip_transfer_extraction.the_archive_could_not_be_read",
                    "The archive could not be read."))
            }
            when {
                cancelled() -> Inspection.Refused(tr("common.review_was_cancelled", "Review was cancelled."))
                !input.intact() || !matches(engine, reviewed, file) ->
                    Inspection.Refused(tr("local_zip_transfer_extraction.the_archive_or_its_transfer_changed_during",
                        "The archive or its transfer changed during review."))
                else -> Inspection.Verified(file, whole(input.sha256), members, encrypted = (decoded as Pair<*, *>).second == true, hashes = input.sha256)
            }
        }
    }

    /** [password] is set when only a password, or a different one (true), is missing. [temporary] when trying later may work. */
    internal class Refusal(val reason: String, val password: Boolean? = null, val temporary: Boolean = false,
                           /** The files are not one archive together, however often they are opened. */ val notOne: Boolean = false) : Exception()

    private fun encrypted(path: File) = ZipCentralDirectoryTypes.scan(path, MAX_FILES).encrypted

    /** One private unnamed file, gone when closed, with the SHA-256 of what was copied into it. */
    internal class Held(val file: File, val sha256: String, private val release: Closeable) : Closeable by release

    /** Copies the bytes of one inner archive or volume to a private unnamed file. */
    internal fun interface InnerStage {
        fun hold(bytes: Long, source: () -> InputStream): Held
    }

    internal fun innerStage(context: Context, cancelled: () -> Boolean) = InnerStage { bytes, source ->
        val cache = context.cacheDir
        if (!fits(bytes, cache.usableSpace, cache.totalSpace))
            throw Refusal(tr("common.there_is_too_little_free_space_to", "There is too little free space to open the archives inside it."), temporary = true)
        AnonymousZipReviewStage.stage(cache, bytes, cancelled, captureDigest = true, source = source).let {
            Held(it.file, requireNotNull(it.sha256), it)
        }
    }

    /**
     * Private copies of every one of [entries] at once for [use], each checked against its entry and reviewed SHA-256.
     * An entry that already is such a copy is lent as it is.
     */
    private fun <T> withCopies(stage: InnerStage, entries: List<Pair<LocalZipMemberSource.Entry, String>>, cancelled: () -> Boolean,
                               use: (List<LocalZipInnerSets.Copy>) -> T): T {
        val held = mutableListOf<Held>()
        try {
            return use(entries.map { (entry, sha256) ->
                val copy = entry.copy ?: stage.hold(entry.size) {
                    LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled)
                }.let { held += it; LocalZipInnerSets.Copy(it.file, entry.size, it.sha256) }
                if (copy.sha256 != sha256) throw Refusal(tr("local_zip_transfer_extraction.it_changed_while_it_was_being_read",
                    "It changed while it was being read."))
                copy
            })
        } finally { held.asReversed().forEach { runCatching { it.close() } } }
    }

    /**
     * Copies the [wanted] files of a set out of its one decoded stream, each as an entry like a ZIP's own. [visit] gets
     * every other file, and returns false to stop. False unless the whole stream was read and every copy is as listed.
     */
    private fun holdWhile(stage: InnerStage, contents: List<LocalArchiveOutputManifest.Member>, bytes: InputStream, wanted: Set<String>,
                          into: MutableMap<String, Held>, cancelled: () -> Boolean,
                          visit: (LocalArchiveOutputManifest.Member, InputStream) -> Boolean = { _, _ -> true }): Boolean {
        val stream = LocalArchiveMemberStream(bytes)
        for (member in contents) {
            val slice = stream.member(member.size)
            if (member.path in wanted) {
                val held = stage.hold(member.size) { slice }
                into[member.path] = held
                if (held.sha256 != member.sha256) return false
            } else if (!visit(member, slice)) return false
            if (!slice.finish(cancelled)) return false
        }
        return true
    }

    private fun entry(path: String, size: Long, copy: LocalZipInnerSets.Copy?, missing: Refusal? = null) =
        LocalZipMemberSource.Entry(path, false, size, size, null, false, copy) { copy?.file?.inputStream() ?: throw checkNotNull(missing) }

    private fun entry(path: String, size: Long, held: Held?, missing: Refusal) =
        entry(path, size, held?.let { LocalZipInnerSets.Copy(it.file, size, it.sha256) }, missing)

    /**
     * One budget for every archive inside the reviewed ZIP, at any level: each opened one spends from the same totals.
     * [strict] refuses the whole review for a temporary reason, so automatic extraction tries again instead of
     * settling for less. [zips] and [inside] say which kinds of archive are opened inside others. When [rooted], the
     * outermost archive is itself a RAR or 7z set: reading it is the review, so only what is inside it is limited in
     * depth and time.
     */
    internal class Nested(outerBytes: Long, private val stage: InnerStage, private val sets: LocalZipInnerSets.Decoder? = null,
                          private val clock: () -> Long = System::nanoTime, val zips: Boolean = true,
                          private val strict: Boolean = false, private val inside: Boolean = true,
                          private val rooted: Boolean = false) {
        private var archives = MAX_INNER_ZIPS
        private var files = MAX_FILES
        private var staged = MAX_INNER_STAGED
        private var output = minOf(MAX_ZIP_BYTES, maxOf(1L, outerBytes).coerceAtMost(MAX_ZIP_BYTES / LIMITS.maxRatio) * LIMITS.maxRatio)
        private var started: Long? = null

        /** Whether archives of [kind] found inside others are opened. A split ZIP is a ZIP to the person who chose. */
        fun opens(kind: LocalZipInnerSets.Kind) = sets != null && if (kind == LocalZipInnerSets.Kind.ZIP) zips else inside

        /** The volumes among [paths] that are opened together, so none of them on its own. */
        fun splitVolumes(paths: List<String>): Set<String> =
            if (opens(LocalZipInnerSets.Kind.ZIP)) SplitZip.sets(paths).flatten().toSet() else emptySet()
        private val depth = MAX_INNER_DEPTH + if (rooted) 1 else 0

        private fun late() = started?.let { clock() - it > INNER_NANOS } == true

        fun limits(): ZipPreflightLimits {
            if (files <= 0 || output <= 0) throw Refusal(tr("common.the_archives_inside_it_hold_too_many",
                "The archives inside it hold too many files or bytes to review together."))
            return LIMITS.copy(maxEntries = files, maxDeclaredBytes = output)
        }

        fun charge(count: Int, bytes: Long) {
            files -= count
            output -= bytes
        }

        /** Why an inner ZIP stays closed never refuses the archive around it; only cancellation does. */
        fun open(entry: LocalZipMemberSource.Entry, sha256: String, archives: List<String>, cancelled: () -> Boolean,
                 decode: (File, () -> Boolean) -> List<Member>): Pair<Inner, List<Member>> {
            fun closed(reason: String, password: Boolean = false) = Inner(0, reason, password) to emptyList<Member>()
            if (started == null) started = clock()
            if (archives.size >= depth) return closed(tr("local_zip_transfer_extraction.not_opened_archives_are_nested_too_deeply",
                "Not opened: archives are nested too deeply."))
            // A copy made for this was already charged when it was made.
            val bytes = if (entry.copy == null) entry.size else 0L
            if (entry.size !in 22L..MAX_INNER_ZIP_BYTES || bytes > staged || this.archives <= 0 || late())
                return closed(tr("local_zip_transfer_extraction.not_opened_too_large_or_this_review",
                    "Not opened: too large, or this review reached its limit for archives inside archives."))
            this.archives--
            staged -= bytes
            val stop = { cancelled() || late() }
            return try {
                val inside = withCopies(stage, listOf(entry to sha256), stop) { decode(it.single().file, stop) }
                Inner(inside.count { it.archives.size == archives.size + 1 }, null) to inside
            } catch (refusal: Refusal) {
                if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                if (strict && refusal.temporary) throw refusal
                closed(if (late()) tr("local_zip_transfer_extraction.not_opened_the_review_reached_its_time",
                    "Not opened: the review reached its time limit.") else notOpened(refusal.reason), refusal.password != null)
            } catch (_: Exception) {
                if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                closed(tr("local_zip_transfer_extraction.not_opened_it_could_not_be_read", "Not opened: it could not be read safely."))
            }
        }

        /**
         * The same promise for a RAR or 7z set: a set that stays closed leaves its volumes as ordinary files.
         * [deeper] opens the archives among its files, given each as an entry, and lists everything in order.
         */
        fun openSet(set: LocalZipInnerSets.Set, volumes: List<Pair<LocalZipMemberSource.Entry, String>>, archives: List<String>,
                    locked: Boolean, password: CharArray?, cancelled: () -> Boolean,
                    deeper: (Map<String, LocalZipMemberSource.Entry>, List<Member>, () -> Boolean) -> List<Member>): Pair<Inner, List<Member>> {
            fun closed(reason: String, password: Boolean = false) = Inner(0, reason, password, set) to emptyList<Member>()
            val decoder = requireNotNull(sets)
            decoder.unavailable(set.kind)?.let { return closed(notOpened(it)) }
            val outermost = rooted && archives.isEmpty()
            if (!outermost && started == null) started = clock()
            if (archives.size >= depth) return closed(tr("local_zip_transfer_extraction.not_opened_archives_are_nested_too_deeply",
                "Not opened: archives are nested too deeply."))
            val bytes = volumes.sumOf { if (it.first.copy == null) it.first.size else 0L }
            if (volumes.any { it.first.size <= 0 } || bytes > staged || this.archives <= 0 || files <= 0 || output <= 0 || late())
                return closed(tr("local_zip_transfer_extraction.not_opened_too_large_or_this_review",
                    "Not opened: too large, or this review reached its limit for archives inside archives."))
            this.archives--
            staged -= bytes
            val stop = { cancelled() || late() }
            val typed = password?.takeIf { it.isNotEmpty() }
            val held = mutableMapOf<String, Held>()
            var missing = Refusal(tr("local_zip_transfer_extraction.not_enough_of_this_reviews_limits_was",
                "Not enough of this review's limits was left for it."))
            try {
                val found = try {
                    withCopies(stage, volumes, stop) { copies ->
                        fun wanted(found: List<LocalArchiveOutputManifest.Member>) =
                            if (found.size > files || archives.size + 1 >= depth) emptySet() else inner(found)
                        // Reading a 7z's contents writes nothing, so its files are decoded only for the archives in it.
                        // A RAR is always decoded: the same pass copies those out.
                        if (set.kind == LocalZipInnerSets.Kind.SEVEN_ZIP) {
                            val found = decoder.review(set, copies, typed, output, stop)
                            val wanted = found?.let(::wanted).orEmpty()
                            if (wanted.isNotEmpty()) try {
                                holdInner(decoder, set, copies, typed, { wanted.takeIf { _ -> it == found } }, found.orEmpty().sumOf { it.size }, held, stop)
                                    .second?.let { missing = it }
                            } catch (refusal: Refusal) { missing = refusal }
                            found
                        } else holdInner(decoder, set, copies, typed, ::wanted, output, held, stop).let { (found, refused) ->
                            refused?.let { missing = it }
                            found
                        }
                    }
                } catch (refusal: Refusal) {
                    if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                    if (strict && refusal.temporary) throw refusal
                    return closed(if (late()) tr("local_zip_transfer_extraction.not_opened_the_review_reached_its_time",
                        "Not opened: the review reached its time limit.") else notOpened(refusal.reason), refusal.password != null)
                } catch (_: Exception) {
                    if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                    return closed(tr("local_zip_transfer_extraction.not_opened_it_could_not_be_read",
                        "Not opened: it could not be read safely."))
                }
                if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                if (strict && missing.temporary) throw missing
                if (late()) return closed(tr("local_zip_transfer_extraction.not_opened_the_review_reached_its_time",
                    "Not opened: the review reached its time limit."))
                // The worker reports only success: a password, damage and an unsupported file look the same.
                if (found == null) return closed(if (typed == null) tr("local_zip_transfer_extraction.not_opened_it_may_need_a_password",
                    "Not opened: it may need a password, be damaged, or hold files that are not supported.")
                    else tr("local_zip_transfer_extraction.not_opened_the_password_may_be_wrong",
                        "Not opened: the password may be wrong, or it is damaged or holds files that are not supported."), password = true)
                if (found.size > files) return closed(tr("local_zip_transfer_extraction.not_opened_the_archives_around_it_hold",
                    "Not opened: the archives around it hold too many files to review together."))
                charge(found.size, found.sumOf { it.size })
                val direct = found.map { Member(it.path, it.size, it.sha256, archives + set.lead, locked || typed != null) }
                return Inner(found.size, null, set = set) to
                    deeper(found.associate { it.path to entry(it.path, it.size, held[it.path], missing) }, direct, cancelled)
            } finally { held.values.forEach { runCatching { it.close() } } }
        }

        /** The files among [found] that belong to archives worth copying out, as far as the budget goes. */
        private fun inner(found: List<LocalArchiveOutputManifest.Member>): Set<String> {
            var left = staged
            val split = splitVolumes(found.map { it.path })
            val inside = (if (zips) found.filter { it.path !in split && it.path.endsWith(".zip", ignoreCase = true) && it.size in 22L..MAX_INNER_ZIP_BYTES }
                .map { listOf(it.path) } else emptyList()) +
                LocalZipInnerSets.find(found.map { it.path to it.size })
                    .filter { opens(it.kind) && sets?.unavailable(it.kind) == null }.map { it.volumes }
            val sizes = found.associate { it.path to it.size }
            return inside.take(maxOf(0, archives)).filter { paths ->
                val bytes = paths.sumOf { sizes.getValue(it) }
                (bytes <= left).also { if (it) left -= bytes }
            }.flatten().toSet()
        }

        /**
         * Decodes the whole set, copying out what [wanted] names among its files; null there when they are not the
         * expected ones. The files, once the set decoded, and why a copy is missing.
         */
        private fun holdInner(decoder: LocalZipInnerSets.Decoder, set: LocalZipInnerSets.Set, copies: List<LocalZipInnerSets.Copy>,
                              password: CharArray?, wanted: (List<LocalArchiveOutputManifest.Member>) -> Set<String>?, budget: Long,
                              held: MutableMap<String, Held>, stop: () -> Boolean): Pair<List<LocalArchiveOutputManifest.Member>?, Refusal?> {
            // The output stage reports every failure as null, so a reason is carried around it.
            var refused: Refusal? = null
            var found: List<LocalArchiveOutputManifest.Member>? = null
            val whole = decoder.extract(set, copies, password, budget.coerceAtLeast(1L), stop) { manifest, bytes ->
                val names = wanted(manifest.members) ?: return@extract null
                found = manifest.members
                staged -= manifest.members.sumOf { if (it.path in names) it.size else 0L }
                try {
                    (names.isEmpty() || holdWhile(stage, manifest.members, bytes, names, held, stop)).takeIf { it }
                } catch (refusal: Refusal) { refused = refusal; null }
            }
            if (whole == true) return found to null
            held.values.forEach { runCatching { it.close() } }
            held.clear()
            return found to (refused ?: Refusal(tr("local_zip_transfer_extraction.the_archive_around_it_could_not_be",
                "The archive around it could not be decoded again.")))
        }
    }

    /** A transfer's own RAR or 7z set: its volumes, and after the first of them everything inside. */
    internal fun decodeRoot(set: LocalZipInnerSets.Set, volumes: Map<String, LocalZipMemberSource.Entry>, password: CharArray?,
                            nested: Nested, cancelled: () -> Boolean): List<Member> {
        val members = set.volumes.map { path ->
            volumes.getValue(path).let { Member(path, it.size, checkNotNull(it.copy).sha256, source = true) }
        }.toMutableList()
        openSets(volumes, members, emptyList(), false, password, nested, cancelled, listOf(set))
        members.first().inner?.problem?.let { throw Refusal(it.removePrefix(notOpened("")).replaceFirstChar(Char::uppercase)) }
        return members
    }

    /** Every member decoded once, each checked against its declared size and CRC. With [nested], archives inside it too. */
    internal fun decodeAll(path: File, password: CharArray? = null, nested: Nested? = null, cancelled: () -> Boolean): List<Member> =
        decodeLevel(path, emptyList(), false, password, nested, cancelled)

    /** The files of one already checked ZIP, open for as long as [use] runs. */
    internal fun <T> withFiles(path: File, password: CharArray?, use: (List<LocalZipMemberSource.Entry>) -> T): T =
        LocalZipMemberSource.open(path, encrypted(path), password).use { zip -> use(zip.entries.filterNot { it.directory }) }

    private fun decodeLevel(path: File, archives: List<String>, locked: Boolean, password: CharArray?, nested: Nested?,
                            cancelled: () -> Boolean): List<Member> {
        val limits = if (nested == null || archives.isEmpty()) LIMITS else nested.limits()
        val preflight = ZipArchiveInventory.inspect(path, limits, MAX_ZIP_BYTES, LocalZipMemberSource::describe)
        if (preflight.status == ZipPreflightStatus.BLOCKED)
            throw Refusal(preflight.reasons.firstOrNull() ?: tr("local_zip_transfer_extraction.the_archives_directory_is_unsafe",
                "The archive's directory is unsafe."))
        if (preflight.fileCount == 0) throw Refusal(tr("local_zip_transfer_extraction.the_archive_contains_no_files",
            "The archive contains no files."))
        val encrypted = encrypted(path)
        if (encrypted && (password == null || password.isEmpty())) throw Refusal(tr("local_zip_transfer_extraction.this_archive_needs_a_password",
            "This archive needs a password."), password = false)
        if (nested != null && archives.isNotEmpty())
            nested.charge(preflight.names.size, preflight.declaredOutputBytes ?: throw Refusal(tr("common.a_zip_member_has_an_unknown_size",
                "A ZIP member has an unknown size or CRC.")))
        val needsPassword = locked || encrypted && archives.isNotEmpty()
        val members = mutableListOf<Member>()
        var files = 0
        var split = emptySet<String>()
        try {
            LocalZipMemberSource.open(path, encrypted, password).use { zip ->
                if (nested != null) split = nested.splitVolumes(zip.entries.map { it.name })
                for (entry in zip.entries) {
                    if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
                    if (entry.directory) continue
                    if (ZipEntryPreflight.canonicalPath(entry.name, false, LIMITS.maxDepth) != entry.name)
                        throw Refusal(tr("common.a_zip_member_has_an_unsafe_name", "A ZIP member has an unsafe name."))
                    if (entry.size !in 0L..MAX_ZIP_BYTES || entry.crc?.let { it < 0 } == true || entry.compressedSize < 0)
                        throw Refusal(tr("common.a_zip_member_has_an_unknown_size", "A ZIP member has an unknown size or CRC."))
                    files++
                    val sha256 = LocalSingleZipMediaStoreExport.sha256Checked(
                        LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled))
                    addMember(members, Member(entry.name, entry.size, sha256, archives, needsPassword), entry, password,
                        nested?.takeIf { entry.name !in split }, cancelled)
                }
                if (nested != null) openSets(zip.entries.associateBy { it.name }, members, archives, needsPassword, password, nested, cancelled)
            }
        } catch (refusal: Refusal) {
            throw refusal
        } catch (_: Exception) {
            if (cancelled()) throw Refusal(tr("common.review_was_cancelled", "Review was cancelled."))
            // ZipCrypto recognises only most wrong passwords; the rest surface as a failed check. Either may be retyped.
            if (encrypted) throw Refusal(tr("common.the_password_is_wrong_or_a_file",
                "The password is wrong, or a file failed its integrity check."), password = true)
            throw Refusal(tr("local_zip_transfer_extraction.a_file_uses_an_unsupported_method_or",
                "A file uses an unsupported method or failed its size or CRC check."))
        }
        if (files != preflight.fileCount) throw Refusal(tr("local_zip_transfer_extraction.the_archives_directory_changed_during_review",
            "The archive's directory changed during review."))
        return members
    }

    /** Lists [member], and for a ZIP that may be opened, everything inside it. */
    private fun addMember(members: MutableList<Member>, member: Member, entry: LocalZipMemberSource.Entry, password: CharArray?,
                          nested: Nested?, cancelled: () -> Boolean) {
        val opened = if (nested == null || !nested.zips || !member.path.endsWith(".zip", ignoreCase = true)) null
        else nested.open(entry, member.sha256, member.archives, cancelled) { file, stop ->
            decodeLevel(file, member.archives + member.path, member.locked, password, nested, stop)
        }
        members += member.copy(inner = opened?.first)
        members += opened?.second.orEmpty()
    }

    /** Opens the RAR and 7z sets among this level's files, listing their contents after the first volume. */
    private fun openSets(entries: Map<String, LocalZipMemberSource.Entry>, members: MutableList<Member>, archives: List<String>, locked: Boolean,
                         password: CharArray?, nested: Nested, cancelled: () -> Boolean, sets: List<LocalZipInnerSets.Set>? = null) {
        val here = members.filter { it.archives == archives }.associateBy { it.path }
        val found = sets ?: LocalZipInnerSets.find(here.values.map { it.path to it.size }).filter { nested.opens(it.kind) }
        if (found.isEmpty()) return
        for (set in found) {
            val (inner, contents) = nested.openSet(set, set.volumes.map { entries.getValue(it) to here.getValue(it).sha256 },
                archives, locked, password, cancelled) { inside, direct, stop ->
                mutableListOf<Member>().also { all ->
                    val split = nested.splitVolumes(direct.map { it.path })
                    for (member in direct) addMember(all, member, inside.getValue(member.path), password, nested.takeIf { member.path !in split }, stop)
                    openSets(inside, all, archives + set.lead, direct.firstOrNull()?.locked == true, password, nested, stop)
                }
            }
            for (path in set.volumes) {
                val at = members.indexOfFirst { it.archives == archives && it.path == path }
                if (path == set.lead) {
                    members[at] = members[at].copy(inner = inner)
                    members.addAll(at + 1, contents)
                } else members[at] = members[at].copy(partOf = set.lead)
            }
        }
    }

    /**
     * The files that stand for everything [qualifies] accepts: an opened inner archive gives way to its contents only
     * when every one of them qualifies, so nothing is saved twice and nothing inside is silently left out. When its
     * volumes could not be saved as files instead, a RAR or 7z set still gives what qualifies inside it.
     */
    internal fun outputs(members: List<Member>, qualifies: (Member) -> Boolean): List<Member> {
        val inside = members.groupBy { it.archives }
        fun opened(member: Member) = inside[member.archives + member.path]?.takeIf { member.inner?.problem == null }
        fun lead(member: Member) = member.partOf?.let { name -> inside[member.archives]?.singleOrNull { it.path == name } }
        fun contents(member: Member): List<Member>? {
            if (lead(member)?.let(::opened) != null) return emptyList()
            // The last volume of a split ZIP that stayed closed is named like a ZIP, but holds only its end.
            if (lead(member)?.inner?.set?.kind == LocalZipInnerSets.Kind.ZIP) return null
            val children = opened(member) ?: return listOf(member).takeIf { qualifies(member) }
            return children.flatMap { contents(it) ?: return null }
        }
        /** The set's volumes all stay files, for lack of contents that all qualify. */
        fun asFiles(first: Member): Boolean = contents(first) == null && first.inner?.set?.volumes.orEmpty().let { paths ->
            paths.isNotEmpty() && paths.all { path -> inside[first.archives]?.singleOrNull { it.path == path }?.let(qualifies) == true }
        }
        fun top(member: Member): List<Member> {
            val first = lead(member)?.takeIf { opened(it) != null }
            if (first != null) return if (asFiles(first)) listOf(member) else emptyList()
            contents(member)?.let { return it }
            if (member.partOf != null && lead(member)?.inner?.set?.kind == LocalZipInnerSets.Kind.ZIP) return emptyList()
            return if (member.inner?.set == null || asFiles(member)) listOf(member).filter(qualifies)
                else opened(member).orEmpty().flatMap(::top)
        }
        return inside[emptyList()].orEmpty().flatMap(::top)
    }

    /** Free space left for saved files after a platform-like reserve of the shared volume. */
    fun reserve(total: Long) = (total / 10).coerceIn(64L shl 20, 500L shl 20)

    fun fits(bytes: Long, available: Long, total: Long): Boolean =
        bytes >= 0 && total > 0 && available in 0..total && available - reserve(total) >= bytes

    fun downloadsSpace(): Pair<Long, Long>? = try {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        StatFs(downloads.path).let { it.availableBytes to it.totalBytes }
            .takeIf { (free, total) -> total > 0 && free in 0..total }
    } catch (_: Exception) { null }

    /** The most private space open at once for the archives around [wanted]. A RAR or 7z set is decoded whole. */
    fun innerStaging(members: List<Member>, wanted: List<Member>): Long {
        val sizes = members.filter { it.inner != null }.associate { member ->
            val at = member.archives + member.path
            at to (if (member.inner?.set == null) member.size else members.sumOf {
                when {
                    it.source -> 0L
                    // Archives inside the set are copied out of it before they are opened.
                    it.archives == at -> if (it.inner != null || it.partOf != null) 2 * it.size else it.size
                    it == member || it.archives == member.archives && it.partOf == member.path -> it.size
                    else -> 0L
                }
            })
        }
        return wanted.maxOfOrNull { member -> member.archives.indices.sumOf { sizes[member.archives.take(it + 1)] ?: 0L } } ?: 0L
    }

    fun forecast(zipBytes: Long, output: Long, room: Pair<Long, Long>?, inner: Long = 0L): String {
        val staging = inner + if (zipBytes <= io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes)
            zipBytes else 0L
        val peak = Math.addExact(output, staging)
        val estimate = tr("local_zip_transfer_extraction.extract_all_supported_files_up_to_output",
            "Extract all supported files · up to {output} output bytes and {staging} temporary bytes. Estimated peak growth if both " +
            "use one volume · {peak} bytes before filesystem overhead.",
            output, staging, peak)
        val (free, total) = room ?: return tr("local_zip_transfer_extraction.downloads_free_space_unknown_saving_requires_a",
            "{estimate} Downloads free space unknown. Saving requires a fresh check.",
            estimate)
        val headroom = (free - reserve(total)).coerceAtLeast(0L)
        val warning = when {
            !fits(output, free, total) -> tr("local_zip_transfer_extraction.all_new_outputs_may_not_fit_choose",
                "All new outputs may not fit. Choose fewer files or free space.")
            peak > headroom -> tr("local_zip_transfer_extraction.temporary_storage_could_exceed_headroom_choose_fewer",
                "Temporary storage could exceed headroom. Choose fewer files or free space.")
            else -> tr("local_zip_transfer_extraction.estimated_remaining_headroom_on_one_volume_bytes",
                "Estimated remaining headroom on one volume · {headroom} bytes.",
                headroom - peak)
        }
        return tr("local_zip_transfer_extraction.at_review_downloads_had_bytes_available_with",
            "{estimate} At review, Downloads had {free} bytes available, with {reserve} bytes reserved. {warning}",
            estimate, free, reserve(total), warning)
    }

    fun save(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
             chosen: Set<String>, password: CharArray? = null, authorized: () -> Boolean): Outcome =
        saveChosen(context, engine, reviewed, verified, chosen, password, authorized).also {
            val saved = when (it) {
                is Outcome.Saved -> it.saved
                is Outcome.NeedsAttention -> it.saved
                else -> 0
            }
            recordSavedFiles(engine, reviewed.hash, io.github.gamesbyian.chunks.model.TransferActionKind.EXTRACT, saved,
                all = it is Outcome.Saved && it.unverified == 0 && it.saved + it.previously == it.requested)
        }

    private fun saveChosen(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                           chosen: Set<String>, password: CharArray?, authorized: () -> Boolean): Outcome {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val wanted = verified.members.filter { it.key in chosen && it.supported }
        if (wanted.isEmpty() || wanted.size != chosen.size) return Outcome.Refused(tr("local_zip_transfer_extraction.choose_supported_files_to_save",
            "Choose supported files to save."))
        if ((verified.encrypted || wanted.any { it.locked }) && (password == null || password.isEmpty()))
            return Outcome.Refused(tr("local_zip_transfer_extraction.enter_the_archives_password_to_save_its",
                "Enter the archive's password to save its files."))
        val room = downloadsSpace() ?: return Outcome.Refused(tr("local_zip_transfer_extraction.free_space_in_downloads_could_not_be",
            "Free space in Downloads could not be read."))
        val ids = PublicationIds(context, reviewed, verified)
        val needed = wanted.filter { !Files.exists(journal(context, ids.member(it)), LinkOption.NOFOLLOW_LINKS) }
            .sumOf { it.size } + innerStaging(verified.members, wanted) + (reviewed.root?.copiedBytes ?: 0L)
        if (!fits(needed, room.first, room.second)) return Outcome.Refused(tr("local_zip_transfer_extraction.downloads_does_not_have_enough_free_space",
            "Downloads does not have enough free space."))
        val staged = stage(context, engine, reviewed, verified.file, ::cancelled)
            ?: return Outcome.Refused(tr("local_zip_transfer_extraction.the_archives_bytes_could_not_be_matched",
                "The archive's bytes could not be matched to the torrent's verified pieces."))
        return staged.use { input ->
            if (input.sha256 != verified.hashes)
                return@use Outcome.Refused(tr("local_zip_transfer_extraction.the_archive_changed_since_it_was_reviewed",
                    "The archive changed since it was reviewed. Review it again."))
            // Staging may consume the same volume as Downloads. Check with the stage still held.
            val afterStage = downloadsSpace() ?: return@use Outcome.Refused(tr("local_zip_transfer_extraction.downloads_space_could_not_be_confirmed_after",
                "Downloads space could not be confirmed after staging."))
            if (!fits(needed, afterStage.first, afterStage.second))
                return@use Outcome.Refused(tr("local_zip_transfer_extraction.too_little_space_after_preparing_the_archive",
                    "Too little space after preparing the archive. Choose fewer files or free space."))
            fun save(source: Source) = saveMembers(context, engine, reviewed, verified, wanted, input, source, password, ids, ::cancelled)
            val root = reviewed.root
            val outcome = (if (root == null) withZip(input) { save(Source.Zip(it)) } else withVolumes(input, root, password, innerStage(context, ::cancelled), ::cancelled,
                { Outcome.Refused(it.reason, it.notOne) }) { set, volumes -> save(Source.Set(set, volumes)) })
                ?: return@use Outcome.Refused(tr("local_zip_transfer_extraction.the_archive_could_not_be_read",
                    "The archive could not be read."))
            if (outcome !is Outcome.Saved) return@use outcome
            // Every file of this exact ZIP is verified in Downloads: record it for source cleanup.
            // An archive inside it counts when it was saved itself or everything inside it was.
            val kept = verified.members.filter { !it.source && verifiedPublished(context, ids.member(it)) }.toSet()
            val inside = ids.byArchive
            fun first(member: Member) = member.partOf?.let { name -> inside[member.archives]?.singleOrNull { it.path == name } } ?: member
            fun covered(member: Member): Boolean = member in kept || first(member).let {
                it.inner?.problem == null && inside[it.archives + it.path]?.all(::covered) == true
            }
            val keys = kept.map(ids::member)
            val group = ids.group
            // A RAR's only file can hold the receipt cleanup looks for itself.
            val whole = root?.provesWhole != false && keys.size in 1..ArchiveGroupPublicationReceipts.MAX_RECORDED && inside[emptyList()].orEmpty().all(::covered) &&
                (keys.singleOrNull() == group || recordWhole(context, group, keys - group))
            outcome.copy(wholeArchive = whole)
        }
    }

    /**
     * Automatic extraction (O053) for an approved transfer: every supported file already at the ZIP's top
     * level under its exact name, each with its own receipt. With [nested], a ZIP inside it gives way to its own files
     * when every one of them qualifies the same way. Nothing is renamed or flattened automatically;
     * other files stay available to manual review. Null when nothing qualified.
     * With [strict], a passing shortage refuses the whole pass before anything is saved, so a later one can do better.
     * With [sets], a RAR or 7z set does the same; one whose volumes cannot be saved as files gives what qualifies in it.
     */
    fun extractAutomatically(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                             nested: Boolean = false, sets: Boolean = false, strict: Boolean = true, authorized: () -> Boolean): Outcome? {
        val verified = when (val inspected = inspect(context, engine, reviewed, file, null, nested, sets, strict, authorized = authorized)) {
            is Inspection.Verified -> inspected
            is Inspection.Refused -> return Outcome.Refused(inspected.reason, inspected.notOne)
            is Inspection.NeedsPassword -> return Outcome.Refused(tr("local_zip_transfer_extraction.this_archive_needs_a_password_review_it",
                "This archive needs a password. Review it in Details to save its files."))
        }
        val chosen = outputs(verified.members) { it.supported && it.requestedName == it.path }.map { it.key }.toSet()
        if (chosen.isEmpty() || !authorized()) return null
        return save(context, engine, reviewed, verified, chosen, null, authorized).also { outcome ->
            // Every chosen file has a receipt and none is replayed, so a later pass need not decode this set again.
            if (reviewed.root != null && outcome is Outcome.Saved && outcome.saved + outcome.previously + outcome.unverified == chosen.size) {
                val ids = PublicationIds(context, reviewed, verified)
                ArchiveGroupPublicationReceipts.record(context, ArchiveGroupPublicationReceipts.automaticSubsetId(ids.group),
                    verified.members.filter { it.key in chosen }.map(ids::member))
            }
        }
    }

    private class Tally(val requested: Int) {
        var saved = 0
        var previously = 0
        var unverified = 0
        val any get() = saved + previously + unverified > 0
        fun done() = Outcome.Saved(saved, previously, unverified, requested)
        /** Stops the batch; never claims nothing was saved once something was. */
        fun stop(reason: String) = if (any) done() else Outcome.Refused(reason)
        fun uncertain(key: String) = Outcome.NeedsAttention(saved, previously, unverified, requested, key)
    }

    private sealed interface Source {
        class Zip(val file: File) : Source
        class Set(val set: LocalZipInnerSets.Set, val volumes: Map<String, LocalZipMemberSource.Entry>) : Source
    }

    private fun saveMembers(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                            wanted: List<Member>, input: LocalArchiveInputStage, source: Source,
                            password: CharArray?, ids: PublicationIds, cancelled: () -> Boolean): Outcome {
        val tally = Tally(wanted.size)
        var attempting: String? = null

        fun recorded(member: Member) = Files.exists(journal(context, ids.member(member)), LinkOption.NOFOLLOW_LINKS)

        /** Null when this member is settled and the next one may be tried. */
        fun one(member: Member, open: (() -> InputStream)?): Outcome? {
            val key = ids.member(member)
            if (cancelled() || !input.intact() || !matches(engine, reviewed, verified.file))
                return tally.stop(tr("local_zip_transfer_extraction.saving_was_cancelled_or_the_archive_or",
                    "Saving was cancelled or the archive or its transfer changed."))
            if (open == null) return tally.stop(tr("local_zip_transfer_extraction.the_archives_directory_changed_since_it_was",
                "The archive's directory changed since it was reviewed."))
            val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(member.requestedName)
                ?: return tally.stop(tr("local_zip_transfer_extraction.unsupported_file_type", "Unsupported file type."))
            attempting = key
            try {
                open().use { stream ->
                    OwnedMediaStoreDocumentPublication.publishVerified(context, member.requestedName, mime, stream,
                        member.size, member.sha256, exactOperationId = key, cancelled = cancelled,
                        maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES)
                }
                tally.saved++
            } catch (_: PublicationAlreadyRecorded) {
                if (verifiedPublished(context, key)) tally.previously++ else return tally.uncertain(key)
            } catch (_: Exception) {
                when {
                    verifiedPublished(context, key) -> tally.saved++
                    // A row may exist: never retry or guess; report the exact record.
                    Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) -> return tally.uncertain(key)
                    // Refused before any record: nothing of this member was written.
                    else -> return tally.stop(if ((verified.encrypted || member.locked) && !cancelled())
                        tr("local_zip_transfer_extraction.the_password_is_wrong_or_the_archive",
                            "The password is wrong or the archive changed.") else tr("local_zip_transfer_extraction.saving_was_cancelled_or_the_archive_changed",
                            "Saving was cancelled or the archive changed."))
                }
            }
            attempting = null
            return null
        }

        fun reviewed(archives: List<String>, path: String) = verified.members.singleOrNull { it.archives == archives && it.path == path }

        /** The entry for [member] when it still has its reviewed size. */
        fun entry(byName: Map<String, LocalZipMemberSource.Entry>, member: Member?) =
            member?.let { byName[it.path] }?.takeIf { !it.directory && it.size == member.size }

        val stage = innerStage(context, cancelled)
        val tree = object {
            /**
             * Saves [left] out of one RAR or 7z set, decoded once; its whole contents must still be what was reviewed.
             * Archives inside it that hold wanted files are copied out on the way and opened after it is closed.
             */
            fun set(set: LocalZipInnerSets.Set, archives: List<String>, byName: Map<String, LocalZipMemberSource.Entry>, left: List<Member>): Outcome? {
                val volumes = set.volumes.map { path ->
                    val member = reviewed(archives, path)
                    (entry(byName, member) ?: return tally.stop(tr("local_zip_transfer_extraction.the_archives_directory_changed_since_it_was",
                        "The archive's directory changed since it was reviewed."))) to member!!.sha256
                }
                val at = archives + set.lead
                val contents = verified.members.filter { it.archives == at }
                val expected = contents.map { LocalArchiveOutputManifest.Member(it.path, it.size, it.sha256) }
                val (direct, deeper) = left.partition { it.archives == at }
                val wanted = deeper.map { it.archives[at.size] }.toSet()
                    .flatMap { name -> reviewed(at, name)?.inner?.set?.volumes ?: listOf(name) }.toSet()
                val held = mutableMapOf<String, Held>()
                var stopped: Outcome? = null
                var refused: Refusal? = null
                try {
                    val settled = withCopies(stage, volumes, cancelled) { copies ->
                        LocalZipInnerSets.AndroidDecoder(context).extract(set, copies, password?.takeIf { it.isNotEmpty() },
                            contents.sumOf { it.size }.coerceAtLeast(1L), cancelled) { manifest, bytes ->
                            try {
                                (manifest.members == expected && holdWhile(stage, expected, bytes, wanted, held, cancelled) { member, slice ->
                                    direct.singleOrNull { it.path == member.path }?.let { stopped = one(it) { slice } }
                                    stopped == null
                                }).takeIf { it }
                            } catch (refusal: Refusal) { refused = refusal; null }
                        }
                    }
                    stopped?.let { return it }
                    refused?.let { return tally.stop(it.reason) }
                    if (settled != true) return tally.stop(when {
                        cancelled() || !input.intact() -> tr("local_zip_transfer_extraction.saving_was_cancelled_or_the_archive_or",
                            "Saving was cancelled or the archive or its transfer changed.")
                        left.any { it.locked } -> tr("local_zip_transfer_extraction.the_password_is_wrong_or_an_archive",
                            "The password is wrong, or an archive inside the archive could not be decoded again.")
                        else -> tr("local_zip_transfer_extraction.an_archive_inside_the_archive_could_not",
                            "An archive inside the archive could not be decoded again.")
                    })
                    val copied = contents.filter { it.path in held }.associate {
                        it.path to entry(it.path, it.size, held[it.path], Refusal(tr("local_zip_transfer_extraction.an_archive_inside_the_archive_could_not",
                            "An archive inside the archive could not be decoded again.")))
                    }
                    for (member in direct.filter { it.path in wanted }) one(member) { copied.getValue(member.path).open() }?.let { return it }
                    return inside(copied, at, deeper)
                } finally { held.values.forEach { runCatching { it.close() } } }
            }

            /** Saves [left], all in archives directly inside [archives], opening each of those once. */
            fun inside(byName: Map<String, LocalZipMemberSource.Entry>, archives: List<String>, left: List<Member>): Outcome? {
                for ((name, inside) in left.groupBy { it.archives[archives.size] }) {
                    val inner = reviewed(archives, name)
                    val entry = entry(byName, inner)
                    if (inner == null || entry == null) return tally.stop(tr("local_zip_transfer_extraction.the_archives_directory_changed_since_it_was",
                        "The archive's directory changed since it was reviewed."))
                    val volumes = inner.inner?.set
                    (if (volumes != null) set(volumes, archives, byName, inside)
                        else withCopies(stage, listOf(entry to inner.sha256), cancelled) { level(it.single().file, archives + name, inside) })
                        ?.let { return it }
                }
                return null
            }

            /** Saves [left], all inside the ZIP at [archives], opening each inner archive once. */
            fun level(file: File, archives: List<String>, left: List<Member>): Outcome? =
                LocalZipMemberSource.open(file, encrypted(file), password).use { zip ->
                    val byName = zip.entries.associateBy { it.name }
                    val (direct, deeper) = left.partition { it.archives == archives }
                    for (member in direct) one(member, entry(byName, member)?.let { found ->
                        { LocalSingleZipMediaStoreExport.checkedStream(found.open(), member.size, found.crc, cancelled) }
                    })?.let { return@use it }
                    inside(byName, archives, deeper)
                }
        }

        return try {
            // An existing record is reported, never replayed, and needs no archive opened for it.
            val (earlier, left) = wanted.partition(::recorded)
            for (member in earlier)
                if (verifiedPublished(context, ids.member(member))) tally.previously++ else tally.unverified++
            (if (left.isEmpty()) null else when (source) {
                is Source.Zip -> tree.level(source.file, emptyList(), left)
                is Source.Set -> tree.set(source.set, emptyList(), source.volumes, left)
            }) ?: tally.done()
        } catch (refusal: Refusal) {
            tally.stop(refusal.reason)
        } catch (_: Exception) {
            // Outside a member's own handling (open, lookup, readback): report what is known so far.
            val key = attempting
            if (key != null && Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) && !verifiedPublished(context, key))
                tally.uncertain(key)
            else tally.stop(tr("local_zip_transfer_extraction.the_archive_could_not_be_read", "The archive could not be read."))
        }
    }

    /**
     * Whether cleanup can prove this whole ZIP saved. The record is written once, so saving the ZIP completely again in
     * another form, such as with an inner ZIP kept as a file, relies on the first record while its files still verify.
     */
    private fun recordWhole(context: Context, group: String, keys: List<String>) = ArchiveGroupPublicationReceipts.record(context, group, keys) ||
        ArchiveGroupPublicationReceipts.read(context, group)?.all { verifiedPublished(context, it) } == true

    private fun journal(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")

    private fun verifiedPublished(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.assess(context, key).verdict ==
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED

    fun operationId(context: Context, reviewed: Review, verified: Inspection.Verified, member: Member): String =
        PublicationIds(context, reviewed, verified).member(member)

    /** Stable receipt keys reused inside this publication attempt. Every provider proof stays fresh. */
    private class PublicationIds(
        private val context: Context, private val reviewed: Review, private val verified: Inspection.Verified
    ) {
        val group by lazy(LazyThreadSafetyMode.NONE) {
            reviewed.root?.groupId(context, verified.hashes)
                ?: groupId(context, reviewed, verified.file, verified.zipSha256)
        }
        val byArchive by lazy(LazyThreadSafetyMode.NONE) { verified.members.groupBy { it.archives } }
        private val keys = mutableMapOf<Member, String>()

        fun member(member: Member): String = keys.getOrPut(member) {
            val root = reviewed.root
            if (root != null && member.archives.size == 1) {
                val plain = LocalArchiveOutputManifest.Member(member.path, member.size, member.sha256)
                root.memberId(context, verified.hashes, { group }, plain,
                    onlyMember = root is LocalArchiveRoot.Rar && byArchive[member.archives]?.size == 1)
            } else {
                archiveReceiptId("local-zip-downloads-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
                    verified.file.index.toString(), verified.file.path, verified.zipSha256,
                    member.path, member.size.toString(), member.sha256, *member.archives.toTypedArray())
            }
        }
    }

    /** The whole ZIP's group record key, re-derived by cleanup from freshly hashed bytes. */
    fun groupId(context: Context, reviewed: Review, file: LocalTransferFile, zipSha256: String): String =
        archiveReceiptId("local-zip-group-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            file.index.toString(), file.path, zipSha256)
}

private fun notOpened(reason: String) = tr("local_zip_transfer_extraction.not_opened", "Not opened: {reason}", reason)
