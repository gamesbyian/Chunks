package io.github.gamesbyian.chunks

import android.content.Context
import android.os.Environment
import android.os.StatFs
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.model.RarVolumeCandidates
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
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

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
                      val zips: List<LocalTransferFile>)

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
                      val locked: Boolean = false, val inner: Inner? = null, val partOf: String? = null) {
        /** Names this file among all levels; a plain path at the top level. */
        val key get() = (archives + path).joinToString("\u0000")
        val shownPath get() = (archives + path).joinToString(" › ")
        val name get() = path.substringAfterLast('/')
        /** The owned publisher disallows commas; shown before Save. */
        val requestedName get() = name.replace(',', '_')
        val supported get() = size <= OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES &&
            OwnedMediaStoreDocumentPublication.zipMemberMime(requestedName) != null
    }

    sealed interface Inspection {
        data class Verified(val file: LocalTransferFile, val zipSha256: String, val members: List<Member>,
                            /** Saving needs the archive password again; it is never kept with the review. */
                            val encrypted: Boolean = false) : Inspection
        /** Nothing was decoded: the ZIP has protected files and no password, or the wrong one, was given. */
        data class NeedsPassword(val refused: Boolean) : Inspection
        data class Refused(val reason: String) : Inspection
    }

    sealed interface Outcome {
        data class Saved(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                         val wholeArchive: Boolean = false) : Outcome
        data class NeedsAttention(val saved: Int, val previously: Int, val unverified: Int, val requested: Int,
                                  val operationId: String) : Outcome
        data class Refused(val reason: String) : Outcome
        /** An unexpected failure with no counts: never described as nothing saved. */
        data object Uncertain : Outcome
    }

    fun complete(file: LocalTransferFile) = file.wanted && file.priority > 0 && file.doneBytes == file.sizeBytes &&
        file.sizeBytes in 22L..MAX_ZIP_BYTES

    fun review(engine: LocalTorrentEngine, infoHash: String): Review? {
        val inventory = engine.readVerifiedFileInventory(infoHash, RarVolumeCandidates.MAX_FILES) ?: return null
        val status = inventory.status
        val zips = inventory.files.filter { it.path.endsWith(".zip", ignoreCase = true) && it.sizeBytes > 0 }
        return Review(status.infoHash, status.nativeReviewToken, status.savePath, status.verifiedV2Identity, zips)
    }

    fun matches(engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile): Boolean {
        val current = review(engine, reviewed.hash) ?: return false
        return current.full == reviewed.full && current.token == reviewed.token && current.place == reviewed.place &&
            file in current.zips
    }

    private fun stage(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                      cancelled: () -> Boolean): LocalArchiveInputStage? {
        if (file !in reviewed.zips || !complete(file) || cancelled() || !matches(engine, reviewed, file)) return null
        return LocalArchiveInventory.captureFileInputStage(engine, reviewed.hash, reviewed.token, reviewed.place,
            reviewed.full, file, context.cacheDir, cancelled) { !cancelled() && matches(engine, reviewed, file) }
    }

    /** The ZIP through its lent descriptor; /proc reopens that exact open file, never the pathname. */
    private fun <T> withZip(staged: LocalArchiveInputStage, use: (File) -> T): T? =
        staged.withReadOnlyVolumes { volumes ->
            val volume = volumes.singleOrNull() ?: return@withReadOnlyVolumes null
            use(File("/proc/self/fd/${volume.descriptor.fd}"))
        }

    fun inspect(context: Context, engine: LocalTorrentEngine, reviewed: Review, file: LocalTransferFile,
                password: CharArray? = null, nested: Boolean = true, sets: Boolean = true,
                strict: Boolean = false, authorized: () -> Boolean): Inspection {
        fun cancelled() = Thread.currentThread().isInterrupted || !authorized()
        val staged = stage(context, engine, reviewed, file, ::cancelled)
            ?: return Inspection.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            val zipSha = input.sha256.singleOrNull() ?: return@use Inspection.Refused("The ZIP could not be read.")
            // A refusal is returned from inside the lending lambda so its reason survives either stage.
            val decoded = withZip(input) { path ->
                val inner = if (nested || sets) Nested(file.sizeBytes, innerStage(context, ::cancelled),
                    if (sets) LocalZipInnerSets.AndroidDecoder(context) else null, zips = nested, strict = strict) else null
                try { decodeAll(path, password, inner, ::cancelled) to encrypted(path) } catch (refusal: Refusal) { refusal }
            }
            val members = when (decoded) {
                is Refusal -> return@use decoded.password?.let(Inspection::NeedsPassword) ?: Inspection.Refused(decoded.reason)
                is Pair<*, *> -> (decoded.first as List<*>).filterIsInstance<Member>()
                else -> return@use Inspection.Refused("The ZIP could not be read.")
            }
            when {
                cancelled() -> Inspection.Refused("Review was cancelled.")
                !input.intact() || !matches(engine, reviewed, file) ->
                    Inspection.Refused("The ZIP or its transfer changed during review.")
                else -> Inspection.Verified(file, zipSha, members, encrypted = (decoded as Pair<*, *>).second == true)
            }
        }
    }

    /** [password] is set when only a password, or a different one (true), is missing. [temporary] when trying later may work. */
    internal class Refusal(val reason: String, val password: Boolean? = null, val temporary: Boolean = false) : Exception()

    private fun encrypted(path: File) = ZipCentralDirectoryTypes.scan(path, MAX_FILES).encrypted

    /** Copies one inner ZIP to a private unnamed file for [use] only, with the SHA-256 of what was copied. */
    internal fun interface InnerStage {
        fun open(bytes: Long, source: () -> InputStream, use: (File, String) -> Unit)
    }

    private fun innerStage(context: Context, cancelled: () -> Boolean) = InnerStage { bytes, source, use ->
        val cache = context.cacheDir
        if (!fits(bytes, cache.usableSpace, cache.totalSpace))
            throw Refusal("There is too little free space to open an archive inside this ZIP.", temporary = true)
        AnonymousZipReviewStage.stage(cache, bytes, cancelled, source).use { use(it.file, it.sha256) }
    }

    /** Holds private copies of every volume at once for [use], each checked against its ZIP entry and reviewed SHA-256. */
    private fun <T : Any> withCopies(stage: InnerStage, volumes: List<Pair<LocalZipMemberSource.Entry, String>>, cancelled: () -> Boolean,
                                     copies: List<LocalZipInnerSets.Copy> = emptyList(), use: (List<LocalZipInnerSets.Copy>) -> T?): T? {
        val (entry, sha256) = volumes.getOrNull(copies.size) ?: return use(copies)
        var result: T? = null
        stage.open(entry.size, { LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled) }) { file, copied ->
            if (copied != sha256) throw Refusal("It changed while it was being read.")
            result = withCopies(stage, volumes, cancelled, copies + LocalZipInnerSets.Copy(file, entry.size, copied), use)
        }
        return result
    }

    /**
     * One budget for every archive inside the reviewed ZIP, at any level: each opened one spends from the same totals.
     * [strict] refuses the whole review for a temporary reason, so automatic extraction tries again instead of
     * settling for less.
     */
    internal class Nested(outerBytes: Long, private val stage: InnerStage, private val sets: LocalZipInnerSets.Decoder? = null,
                          private val clock: () -> Long = System::nanoTime, val zips: Boolean = true,
                          private val strict: Boolean = false) {
        private var archives = MAX_INNER_ZIPS
        private var files = MAX_FILES
        private var staged = MAX_INNER_STAGED
        private var output = minOf(MAX_ZIP_BYTES, maxOf(1L, outerBytes).coerceAtMost(MAX_ZIP_BYTES / LIMITS.maxRatio) * LIMITS.maxRatio)
        private var started: Long? = null

        val opensSets get() = sets != null

        private fun late() = started?.let { clock() - it > INNER_NANOS } == true

        fun limits(): ZipPreflightLimits {
            if (files <= 0 || output <= 0) throw Refusal("The archives inside this ZIP hold too many files or bytes to review together.")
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
            if (archives.size >= MAX_INNER_DEPTH) return closed("Not opened: archives are nested too deeply.")
            if (entry.size !in 22L..minOf(MAX_INNER_ZIP_BYTES, staged) || this.archives <= 0 || late())
                return closed("Not opened: too large, or this review reached its limit for archives inside ZIPs.")
            this.archives--
            staged -= entry.size
            val stop = { cancelled() || late() }
            return try {
                var inside = emptyList<Member>()
                stage.open(entry.size, { LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, stop) }) { file, copied ->
                    if (copied != sha256) throw Refusal("It changed while it was being read.")
                    inside = decode(file, stop)
                }
                Inner(inside.count { it.archives.size == archives.size + 1 }, null) to inside
            } catch (refusal: Refusal) {
                if (cancelled()) throw Refusal("Review was cancelled.")
                if (strict && refusal.temporary) throw refusal
                closed(if (late()) "Not opened: the review reached its time limit." else "Not opened: ${refusal.reason}", refusal.password != null)
            } catch (_: Exception) {
                if (cancelled()) throw Refusal("Review was cancelled.")
                closed("Not opened: it could not be read safely.")
            }
        }

        /** The same promise for a RAR or 7z set: a set that stays closed leaves its volumes as ordinary files. */
        fun openSet(set: LocalZipInnerSets.Set, volumes: List<Pair<LocalZipMemberSource.Entry, String>>, archives: List<String>,
                    locked: Boolean, password: CharArray?, cancelled: () -> Boolean): Pair<Inner, List<Member>> {
            fun closed(reason: String, password: Boolean = false) = Inner(0, reason, password, set) to emptyList<Member>()
            val decoder = requireNotNull(sets)
            decoder.unavailable(set.kind)?.let { return closed("Not opened: $it") }
            if (started == null) started = clock()
            if (archives.size >= MAX_INNER_DEPTH) return closed("Not opened: archives are nested too deeply.")
            val bytes = volumes.sumOf { it.first.size }
            if (bytes !in 1..staged || this.archives <= 0 || files <= 0 || output <= 0 || late())
                return closed("Not opened: too large, or this review reached its limit for archives inside ZIPs.")
            this.archives--
            staged -= bytes
            val stop = { cancelled() || late() }
            val typed = password?.takeIf { it.isNotEmpty() }
            val found = try {
                withCopies(stage, volumes, stop) { copies -> decoder.review(set, copies, typed, output, stop) }
            } catch (refusal: Refusal) {
                if (cancelled()) throw Refusal("Review was cancelled.")
                if (strict && refusal.temporary) throw refusal
                return closed(if (late()) "Not opened: the review reached its time limit." else "Not opened: ${refusal.reason}")
            } catch (_: Exception) {
                if (cancelled()) throw Refusal("Review was cancelled.")
                return closed("Not opened: it could not be read safely.")
            }
            if (cancelled()) throw Refusal("Review was cancelled.")
            if (late()) return closed("Not opened: the review reached its time limit.")
            // The worker reports only success: a password, damage and an unsupported file look the same.
            if (found == null) return closed(if (typed == null) "Not opened: it may need a password, be damaged, or hold files that are not supported."
                else "Not opened: the password may be wrong, or it is damaged or holds files that are not supported.", password = true)
            if (found.size > files) return closed("Not opened: the archives inside this ZIP hold too many files to review together.")
            charge(found.size, found.sumOf { it.size })
            return Inner(found.size, null, set = set) to found.map {
                Member(it.path, it.size, it.sha256, archives + set.lead, locked || typed != null)
            }
        }
    }

    /** Every member decoded once, each checked against its declared size and CRC. With [nested], archives inside it too. */
    internal fun decodeAll(path: File, password: CharArray? = null, nested: Nested? = null, cancelled: () -> Boolean): List<Member> =
        decodeLevel(path, emptyList(), false, password, nested, cancelled)

    private fun decodeLevel(path: File, archives: List<String>, locked: Boolean, password: CharArray?, nested: Nested?,
                            cancelled: () -> Boolean): List<Member> {
        val limits = if (nested == null || archives.isEmpty()) LIMITS else nested.limits()
        val preflight = ZipArchiveInventory.inspect(path, limits, MAX_ZIP_BYTES, LocalZipMemberSource::describe)
        if (preflight.status == ZipPreflightStatus.BLOCKED)
            throw Refusal(preflight.reasons.firstOrNull() ?: "The ZIP's directory is unsafe.")
        if (preflight.fileCount == 0) throw Refusal("The ZIP contains no files.")
        val encrypted = encrypted(path)
        if (encrypted && (password == null || password.isEmpty())) throw Refusal("This ZIP needs a password.", password = false)
        if (nested != null && archives.isNotEmpty())
            nested.charge(preflight.names.size, preflight.declaredOutputBytes ?: throw Refusal("A ZIP member has an unknown size or CRC."))
        val needsPassword = locked || encrypted && archives.isNotEmpty()
        val members = mutableListOf<Member>()
        var files = 0
        try {
            LocalZipMemberSource.open(path, encrypted, password).use { zip ->
                for (entry in zip.entries) {
                    if (cancelled()) throw Refusal("Review was cancelled.")
                    if (entry.directory) continue
                    if (ZipEntryPreflight.canonicalPath(entry.name, false, LIMITS.maxDepth) != entry.name)
                        throw Refusal("A ZIP member has an unsafe name.")
                    if (entry.size !in 0L..MAX_ZIP_BYTES || entry.crc?.let { it < 0 } == true || entry.compressedSize < 0)
                        throw Refusal("A ZIP member has an unknown size or CRC.")
                    files++
                    val sha256 = LocalSingleZipMediaStoreExport.sha256Checked(
                        LocalSingleZipMediaStoreExport.checkedStream(entry.open(), entry.size, entry.crc, cancelled))
                    val opened = if (nested == null || !nested.zips || !entry.name.endsWith(".zip", ignoreCase = true)) null
                    else nested.open(entry, sha256, archives, cancelled) { file, stop ->
                        decodeLevel(file, archives + entry.name, needsPassword, password, nested, stop)
                    }
                    members += Member(entry.name, entry.size, sha256, archives, needsPassword, opened?.first)
                    members += opened?.second.orEmpty()
                }
                if (nested != null && nested.opensSets) openSets(zip, members, archives, needsPassword, password, nested, cancelled)
            }
        } catch (refusal: Refusal) {
            throw refusal
        } catch (_: Exception) {
            if (cancelled()) throw Refusal("Review was cancelled.")
            // ZipCrypto recognises only most wrong passwords; the rest surface as a failed check. Either may be retyped.
            if (encrypted) throw Refusal("The password is wrong, or a file failed its integrity check.", password = true)
            throw Refusal("A file uses an unsupported method or failed its size or CRC check.")
        }
        if (files != preflight.fileCount) throw Refusal("The ZIP's directory changed during review.")
        return members
    }

    /** Opens the RAR and 7z sets among this level's files, listing their contents after the first volume. */
    private fun openSets(zip: LocalZipMemberSource, members: MutableList<Member>, archives: List<String>, locked: Boolean,
                         password: CharArray?, nested: Nested, cancelled: () -> Boolean) {
        val here = members.filter { it.archives == archives }.associateBy { it.path }
        val found = LocalZipInnerSets.find(here.values.map { it.path to it.size })
        if (found.isEmpty()) return
        val entries = zip.entries.associateBy { it.name }
        for (set in found) {
            val (inner, contents) = nested.openSet(set, set.volumes.map { entries.getValue(it) to here.getValue(it).sha256 },
                archives, locked, password, cancelled)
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
            return if (member.inner?.set == null || asFiles(member)) listOf(member).filter(qualifies)
                else opened(member).orEmpty().filter(qualifies)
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
                if (it == member || it.archives == at || it.archives == member.archives && it.partOf == member.path) it.size else 0L
            })
        }
        return wanted.maxOfOrNull { member -> member.archives.indices.sumOf { sizes[member.archives.take(it + 1)] ?: 0L } } ?: 0L
    }

    fun forecast(zipBytes: Long, output: Long, room: Pair<Long, Long>?, inner: Long = 0L): String {
        val staging = inner + if (zipBytes <= io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan.CaptureBudget.DISK.selectedBytes)
            zipBytes else 0L
        val peak = Math.addExact(output, staging)
        val estimate = "Extract all supported files · up to $output output bytes and $staging temporary ZIP bytes. " +
            "Estimated peak growth if both use one volume · $peak bytes before filesystem overhead."
        val (free, total) = room ?: return "$estimate Downloads free space unknown. Saving requires a fresh check."
        val headroom = (free - reserve(total)).coerceAtLeast(0L)
        val warning = when {
            !fits(output, free, total) -> "All new outputs may not fit. Choose fewer files or free space."
            peak > headroom -> "Temporary storage could exceed headroom. Choose fewer files or free space."
            else -> "Estimated remaining headroom on one volume · ${headroom - peak} bytes."
        }
        return "$estimate At review, Downloads had $free bytes available, with ${reserve(total)} bytes reserved. $warning"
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
        if (wanted.isEmpty() || wanted.size != chosen.size) return Outcome.Refused("Choose supported files to save.")
        if ((verified.encrypted || wanted.any { it.locked }) && (password == null || password.isEmpty()))
            return Outcome.Refused("Enter the ZIP's password to save its files.")
        val room = downloadsSpace() ?: return Outcome.Refused("Free space in Downloads could not be read.")
        val needed = wanted.filter { !Files.exists(journal(context, operationId(context, reviewed, verified, it)), LinkOption.NOFOLLOW_LINKS) }
            .sumOf { it.size } + innerStaging(verified.members, wanted)
        if (!fits(needed, room.first, room.second)) return Outcome.Refused("Downloads does not have enough free space.")
        val staged = stage(context, engine, reviewed, verified.file, ::cancelled)
            ?: return Outcome.Refused("The ZIP's bytes could not be matched to the torrent's verified pieces.")
        return staged.use { input ->
            if (input.sha256.singleOrNull() != verified.zipSha256)
                return@use Outcome.Refused("The ZIP changed since it was reviewed. Review it again.")
            // Staging may consume the same volume as Downloads. Check with the stage still held.
            val afterStage = downloadsSpace() ?: return@use Outcome.Refused("Downloads space could not be confirmed after staging.")
            if (!fits(needed, afterStage.first, afterStage.second))
                return@use Outcome.Refused("Too little space after preparing the ZIP. Choose fewer files or free space.")
            val outcome = withZip(input) { path -> saveMembers(context, engine, reviewed, verified, wanted, input, path, password, ::cancelled) }
                ?: return@use Outcome.Refused("The ZIP could not be read.")
            if (outcome !is Outcome.Saved) return@use outcome
            // Every file of this exact ZIP is verified in Downloads: record it for source cleanup.
            // An archive inside it counts when it was saved itself or everything inside it was.
            val kept = verified.members.filter { verifiedPublished(context, operationId(context, reviewed, verified, it)) }.toSet()
            val inside = verified.members.groupBy { it.archives }
            fun first(member: Member) = member.partOf?.let { name -> inside[member.archives]?.singleOrNull { it.path == name } } ?: member
            fun covered(member: Member): Boolean = member in kept || first(member).let {
                it.inner?.problem == null && inside[it.archives + it.path]?.all(::covered) == true
            }
            val keys = kept.map { operationId(context, reviewed, verified, it) }
            val whole = keys.size in 1..LocalRarGroupOutputs.MAX_RECORDED && inside[emptyList()].orEmpty().all(::covered) &&
                recordWhole(context, groupId(context, reviewed, verified.file, verified.zipSha256), keys)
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
            is Inspection.Refused -> return Outcome.Refused(inspected.reason)
            is Inspection.NeedsPassword -> return Outcome.Refused("This ZIP needs a password. Review it in Details to save its files.")
        }
        val chosen = outputs(verified.members) { it.supported && it.requestedName == it.path }.map { it.key }.toSet()
        if (chosen.isEmpty() || !authorized()) return null
        return save(context, engine, reviewed, verified, chosen, null, authorized)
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

    private fun saveMembers(context: Context, engine: LocalTorrentEngine, reviewed: Review, verified: Inspection.Verified,
                            wanted: List<Member>, input: LocalArchiveInputStage, path: File,
                            password: CharArray?, cancelled: () -> Boolean): Outcome {
        val tally = Tally(wanted.size)
        var attempting: String? = null

        fun recorded(member: Member) = Files.exists(journal(context, operationId(context, reviewed, verified, member)), LinkOption.NOFOLLOW_LINKS)

        /** Null when this member is settled and the next one may be tried. */
        fun one(member: Member, open: (() -> InputStream)?): Outcome? {
            val key = operationId(context, reviewed, verified, member)
            if (cancelled() || !input.intact() || !matches(engine, reviewed, verified.file))
                return tally.stop("Saving was cancelled or the ZIP or its transfer changed.")
            if (open == null) return tally.stop("The ZIP's directory changed since it was reviewed.")
            val mime = OwnedMediaStoreDocumentPublication.zipMemberMime(member.requestedName)
                ?: return tally.stop("Unsupported file type.")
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
                        "The password is wrong or the ZIP changed." else "Saving was cancelled or the ZIP changed.")
                }
            }
            attempting = null
            return null
        }

        fun reviewed(archives: List<String>, path: String) = verified.members.singleOrNull { it.archives == archives && it.path == path }

        /** The entry for [member] when it still has its reviewed size. */
        fun entry(byName: Map<String, LocalZipMemberSource.Entry>, member: Member?) =
            member?.let { byName[it.path] }?.takeIf { !it.directory && it.size == member.size }

        /** Saves [left] out of one RAR or 7z set, decoded once; its whole contents must still be what was reviewed. */
        fun set(set: LocalZipInnerSets.Set, archives: List<String>, byName: Map<String, LocalZipMemberSource.Entry>, left: List<Member>): Outcome? {
            val volumes = set.volumes.map { path ->
                val member = reviewed(archives, path)
                (entry(byName, member) ?: return tally.stop("The ZIP's directory changed since it was reviewed.")) to member!!.sha256
            }
            val contents = verified.members.filter { it.archives == archives + set.lead }
            var settled = false
            var stopped: Outcome? = null
            withCopies(innerStage(context, cancelled), volumes, cancelled) { copies ->
                LocalZipInnerSets.AndroidDecoder(context).extract(set, copies, password?.takeIf { it.isNotEmpty() },
                    contents.sumOf { it.size }.coerceAtLeast(1L), cancelled) { manifest, bytes ->
                    if (manifest.members != contents.map { LocalArchiveOutputManifest.Member(it.path, it.size, it.sha256) })
                        return@extract null
                    for (member in contents) {
                        val slice = LocalRarDownloadsExtraction.Slice(bytes, member.size)
                        if (member in left) stopped = one(member) { slice }
                        if (stopped == null && !slice.finish(cancelled))
                            stopped = tally.stop("Saving was cancelled or the ZIP or its transfer changed.")
                        if (stopped != null) break
                    }
                    settled = true
                    true
                }
            }
            return stopped ?: if (settled) null else tally.stop(if (left.any { it.locked } && !cancelled())
                "The password is wrong, or an archive inside the ZIP could not be decoded again."
                else "An archive inside the ZIP could not be decoded again.")
        }

        /** Saves [left], all inside the ZIP at [archives], opening each inner archive once. */
        fun level(file: File, archives: List<String>, left: List<Member>): Outcome? =
            LocalZipMemberSource.open(file, encrypted(file), password).use { zip ->
                val byName = zip.entries.associateBy { it.name }
                for (member in left.filter { it.archives == archives }) one(member, entry(byName, member)?.let { found ->
                    { LocalSingleZipMediaStoreExport.checkedStream(found.open(), member.size, found.crc, cancelled) }
                })?.let { return@use it }
                for ((name, inside) in left.filter { it.archives.size > archives.size }.groupBy { it.archives[archives.size] }) {
                    val inner = reviewed(archives, name)
                    val entry = entry(byName, inner)
                    if (inner == null || entry == null) return@use tally.stop("The ZIP's directory changed since it was reviewed.")
                    val volumes = inner.inner?.set
                    if (volumes != null) {
                        set(volumes, archives, byName, inside)?.let { return@use it }
                        continue
                    }
                    var stopped: Outcome? = null
                    innerStage(context, cancelled).open(inner.size, {
                        LocalSingleZipMediaStoreExport.checkedStream(entry.open(), inner.size, entry.crc, cancelled)
                    }) { staged, sha256 ->
                        stopped = if (sha256 != inner.sha256) tally.stop("A ZIP inside the ZIP changed since it was reviewed.")
                            else level(staged, archives + name, inside)
                    }
                    stopped?.let { return@use it }
                }
                null
            }

        return try {
            // An existing record is reported, never replayed, and needs no archive opened for it.
            val (earlier, left) = wanted.partition(::recorded)
            for (member in earlier)
                if (verifiedPublished(context, operationId(context, reviewed, verified, member))) tally.previously++ else tally.unverified++
            (if (left.isEmpty()) null else level(path, emptyList(), left)) ?: tally.done()
        } catch (refusal: Refusal) {
            tally.stop(refusal.reason)
        } catch (_: Exception) {
            // Outside a member's own handling (open, lookup, readback): report what is known so far.
            val key = attempting
            if (key != null && Files.exists(journal(context, key), LinkOption.NOFOLLOW_LINKS) && !verifiedPublished(context, key))
                tally.uncertain(key)
            else tally.stop("The ZIP could not be read.")
        }
    }

    /**
     * Whether cleanup can prove this whole ZIP saved. The record is written once, so saving the ZIP completely again in
     * another form, such as with an inner ZIP kept as a file, relies on the first record while its files still verify.
     */
    private fun recordWhole(context: Context, group: String, keys: List<String>) = LocalRarGroupOutputs.record(context, group, keys) ||
        LocalRarGroupOutputs.read(context, group)?.all { verifiedPublished(context, it) } == true

    private fun journal(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.journalRoot(context).resolve("$key.log")

    private fun verifiedPublished(context: Context, key: String) =
        OwnedMediaStorePublicationJournal.assess(context, key).verdict ==
            OwnedMediaStorePublicationJournal.Verdict.VERIFIED_PUBLISHED

    fun operationId(context: Context, reviewed: Review, verified: Inspection.Verified, member: Member): String =
        digest("local-zip-downloads-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            verified.file.index.toString(), verified.file.path, verified.zipSha256,
            member.path, member.size.toString(), member.sha256, *member.archives.toTypedArray())

    /** The whole ZIP's group record key, re-derived by cleanup from freshly hashed bytes. */
    fun groupId(context: Context, reviewed: Review, file: LocalTransferFile, zipSha256: String): String =
        digest("local-zip-group-v1", context.packageName, reviewed.full?.encode() ?: reviewed.hash, reviewed.place,
            file.index.toString(), file.path, zipSha256)

    private fun digest(vararg values: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (value in values) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest().take(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }
}
