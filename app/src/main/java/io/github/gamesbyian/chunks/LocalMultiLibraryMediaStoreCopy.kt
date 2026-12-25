package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import java.io.InputStream

/**
 * Explicit, bounded Keep both publication of selected wanted files of a finished
 * Local transfer. All selected bytes are checked before any Downloads row is
 * inserted. Each new row and the batch intent use existing durable journals.
 * All copies share one folder. No generic SAF, Replace, payload deletion or automatic retry.
 */
internal object LocalMultiLibraryMediaStoreCopy {
    /** Every selected file stays open from its check until its copy is made. */
    const val MAX_FILES = OwnedMediaStoreZipBatchJournal.MAX_LIBRARY_FILES
    /** The most files one review lists. */
    const val MAX_ROSTER = 1_000
    enum class State { COPIED, PARTIAL, BLOCKED, NEEDS_ATTENTION }
    data class Published(val originalName: String, val publishedName: String, val uri: Uri)
    data class Result(
        val state: State,
        val message: String,
        val published: List<Published> = emptyList(),
        val remaining: Int = 0,
        val skipped: List<String> = emptyList()
    )
    private data class Member(val original: String, val size: Long, val input: InputStream, val sha256: String,
                              val name: String = original.substringAfterLast('/'), val subtitleTag: String = "")
    private fun blocked(message: String) = Result(State.BLOCKED, message)

    /** The exact file, below real folders only: no link, and no name that reads as another place. */
    internal fun inPlace(source: LocalLibraryCopySource, file: io.github.gamesbyian.chunks.model.LibraryCopyFile): Boolean {
        val parent = file.outputPath.substringBeforeLast('/', "")
        val exact = LocalExclusiveRename.exactFolder(source.sourceRoot.toPath(), parent) ?: return false
        return exact.resolve(file.outputPath.substringAfterLast('/')).toFile() == file.source &&
            (source.proof == null || source.proof.member(file.source) != null)
    }

    // Only the explicitly reviewed operation may flatten subfolders. A destination name is never a relative path.
    private fun eligible(source: LocalLibraryCopySource, flatten: Boolean): Boolean {
        if (source.files.size !in 2..MAX_ROSTER) return false
        if (!flatten && source.files.any { '/' in it.outputPath }) return false
        val names = LocalDownloadsCopyNames.plan(source.files)
        return names.isNotEmpty() && source.files.all { it.outputPath !in names || inPlace(source, it) }
    }

    private val language = Regex("[.][a-z]{2,3}([.](forced|sdh))?")
    /** The one video whose name [path] carries, as its stem and the language tag after it. */
    internal fun pairing(path: String, videos: List<String>): Pair<String, String>? {
        val stem = path.substringBeforeLast('.')
        if (path in videos) return stem to ""
        return videos.mapNotNull { video ->
            val base = video.substringBeforeLast('.')
            if (!stem.startsWith(base, ignoreCase = true)) return@mapNotNull null
            val tag = stem.drop(base.length)
            if (tag.isEmpty() || language.matches(tag.lowercase())) base to tag else null
        }.singleOrNull()?.takeIf { (base, tag) ->
            stem == base + tag && (tag.isEmpty() || language.matches(tag))
        }
    }

    /** One unambiguous video per original stem. Match sidecars only in its own folder. */
    fun plexNames(parent: String, paths: List<String>, roster: List<String> = paths): Map<String, String>? {
        if (paths.any { '/' in it }) return null // Folder context can contradict a leaf episode number.
        val candidates = roster.filter { '/' !in it && it.substringAfterLast('.').lowercase() in setOf("mp4", "mkv") }
        val videos = paths.filter { it.substringAfterLast('.') in setOf("mp4", "mkv") }
        if (videos.isEmpty() || videos.distinctBy { it.substringBeforeLast('.') }.size != videos.size) return null
        val proposed = videos.associate { path ->
            val target = LocalSingleLibraryMediaStoreCopy.plexTarget(path.substringAfterLast('/')) ?: return null
            val full = io.github.gamesbyian.chunks.media.PlexNameAnalyzer.analyze("$parent/$path")
            if (full.reasons.any { it.code.startsWith("season-folder-") } ||
                full.proposed != "$parent/${target.first}") return null
            path.substringBeforeLast('.') to target.first.substringBeforeLast('.')
        }
        if (proposed.values.distinctBy { it.lowercase() }.size != videos.size) return null
        val outputs = mutableSetOf<String>()
        return paths.associateWith { path ->
            val extension = path.substringAfterLast('.')
            if (extension !in setOf("mp4", "mkv", "srt", "vtt")) return null
            val (base, tag) = pairing(path, candidates) ?: return null
            val stem = proposed[base] ?: return null
            "$stem$tag.$extension".also {
                if (!outputs.add(it.lowercase()) || OwnedMediaStoreDocumentPublication.flatMemberMime(it) == null) return null
            }
        }
    }

    data class Review(
        val engine: LocalTorrentEngine,
        val infoHash: String,
        val token: String,
        val source: LocalLibraryCopySource,
        val flatten: Boolean = false,
        val plex: Boolean = false
    ) {
        /** The name in Downloads of each file that can be copied. */
        val names: Map<String, String> by lazy { LocalDownloadsCopyNames.plan(source.files) }
    }

    fun review(engine: LocalTorrentEngine, infoHash: String, expectedToken: String, flatten: Boolean = false): Review? = runCatching {
        val transfer = engine.status(infoHash) ?: return null
        if (!transfer.infoHash.equals(infoHash, ignoreCase = true) ||
            expectedToken.isBlank() || transfer.nativeReviewToken != expectedToken || transfer.error != null ||
            !transfer.metadataKnown || transfer.progressPpm != 1_000_000 ||
            transfer.state !in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING))
            return null
        val source = LocalLibraryCopySource.forDownloads(engine, transfer)?.takeIf { eligible(it, flatten) } ?: return null
        Review(engine, infoHash, expectedToken, source, flatten)
    }.getOrNull()

    fun copyNew(
        context: Context,
        engine: LocalTorrentEngine,
        infoHash: String,
        expectedNativeReviewToken: String? = null,
        cancelled: () -> Boolean = { false }
    ): Result {
        if (cancelled()) return blocked("Cancelled before destination creation.")
        val token = expectedNativeReviewToken ?: runCatching { engine.status(infoHash)?.nativeReviewToken }.getOrNull()
        val reviewed = token?.let { review(engine, infoHash, it) } ?: return blocked("The completed batch is unavailable.")
        return copyReviewed(context, engine, reviewed, emptySet(), cancelled = cancelled)
    }

    fun copyReviewed(
        context: Context, engine: LocalTorrentEngine, reviewed: Review, skipped: Set<String>,
        progress: (String) -> Unit = {},
        cancelled: () -> Boolean
    ): Result = copyFiles(context, engine, reviewed, skipped, progress, cancelled).also {
        recordSavedFiles(engine, reviewed.infoHash, io.github.gamesbyian.chunks.model.TransferActionKind.PUBLISH, it.published.size,
            all = it.state == State.COPIED)
    }

    private fun copyFiles(
        context: Context, engine: LocalTorrentEngine, reviewed: Review, skipped: Set<String>,
        progress: (String) -> Unit, cancelled: () -> Boolean
    ): Result {
        val exclusions = skipped + reviewed.source.files.map { it.outputPath }.filterNot { it in reviewed.names }
        val source = reviewed.source.excluding(exclusions) ?: return blocked("Choose at least one reviewed file.")
        if (source.files.size > MAX_FILES) return blocked("Choose up to $MAX_FILES files at a time.")
        LocalDownloadsCopyNames.shortage(context, source.bytes)?.let { return blocked(it) }
        if (reviewed.plex && !source.allWanted) return blocked("Review Plex names with all torrent files wanted.")
        val roster = reviewed.source.files.map { it.outputPath }
        val videos = roster.filter { '/' !in it && it.substringAfterLast('.').lowercase() in setOf("mp4", "mkv") }
        val targets = if (reviewed.plex) plexNames(source.sourceRoot.name, source.files.map { it.outputPath }, roster)
            ?: return blocked("Choose matching videos and sidecars with unique suggested names.") else null
        val infoHash = reviewed.infoHash
        fun sameInventory(): Boolean {
            if (engine !== reviewed.engine) return false
            val now = review(engine, infoHash, reviewed.token, reviewed.flatten)?.source ?: return false
            return (!reviewed.plex || now.allWanted) && now.proof?.identity == reviewed.source.proof?.identity &&
                now.sourceRoot == reviewed.source.sourceRoot && now.files == reviewed.source.files
        }
        if (cancelled() || !sameInventory()) return blocked("The reviewed files changed or the copy was cancelled.")
        if (cancelled() || !runCatching { engine.flushCompletedForLibraryRead(infoHash, 30_000L) }
                .getOrDefault(false) || !sameInventory())
            return blocked("The exact completed transfer or its native cache could not be confirmed. No destination was created.")

        var result: Result? = null
        var publicationStarted = false
        val response = try {
            withVerifiedMembers(source, cancelled, progress) { members ->
                val outcome = if (cancelled() || !sameInventory()) {
                    blocked("The source selection changed or was cancelled before creation.")
                } else {
                    publicationStarted = true
                    publishBatch(context, members.map { member ->
                        if (targets == null) member.copy(name = reviewed.names.getValue(member.original))
                        else member.copy(name = targets.getValue(member.original),
                            subtitleTag = requireNotNull(pairing(member.original, videos)).second)
                    }, progress, cancelled, ::sameInventory, if (targets == null) null else java.util.UUID.randomUUID())
                }
                outcome.also { result = it }
            }
        } catch (_: Exception) {
            result ?: if (publicationStarted) {
                Result(State.NEEDS_ATTENTION, "Check Downloads and the saved batch record to confirm which copies were created.",
                    remaining = source.files.size)
            } else {
                blocked("A source file changed, was cancelled or could not be safely read. No destination was created.")
            }
        }
        return response.copy(skipped = exclusions.toList())
    }

    // The selection is already bounded. Check all members before creating a row,
    // keep the checked descriptors open, and stream the checked bytes to each owned publisher.
    private fun withVerifiedMembers(
        source: LocalLibraryCopySource,
        cancelled: () -> Boolean,
        progress: (String) -> Unit,
        members: List<Member> = emptyList(),
        consume: (List<Member>) -> Result
    ): Result {
        val file = source.files.getOrNull(members.size) ?: return consume(members)
        progress("Checking ${members.size + 1} of ${source.files.size}")
        return LocalPinnedPayloadRead.withVerifiedStream(source.sourceRoot, file.source, file.sizeBytes, cancelled, source.proof) { input, sha256 ->
            withVerifiedMembers(source, cancelled, progress, members + Member(file.outputPath, file.sizeBytes, input, sha256), consume)
        }
    }

    private fun publishBatch(
        context: Context,
        members: List<Member>,
        progress: (String) -> Unit,
        cancelled: () -> Boolean,
        sameInventory: () -> Boolean,
        group: java.util.UUID?
    ): Result {
        fun publish(member: Member): OwnedMediaStoreDocumentPublication.Receipt {
            val mime = requireNotNull(OwnedMediaStoreDocumentPublication.zipMemberMime(member.name))
            return OwnedMediaStoreDocumentPublication.publishVerified(
                context, member.name, mime, member.input, member.size, member.sha256, cancelled = cancelled, maxBytes = OwnedMediaStoreDocumentPublication.MAX_VERIFIED_BYTES, libraryGroup = group, subtitleTag = member.subtitleTag)
        }
        // A single remaining selection already has a durable per-document journal.
        if (members.size == 1) {
            progress("Saving 1 of 1")
            val receipt = publish(members.single())
            return Result(State.COPIED, "Created one verified Downloads copy.",
                listOf(Published(members.single().original, receipt.publishedName, receipt.uri)))
        }
        val batch = try {
            OwnedMediaStoreZipBatchJournal.begin(context, members.map { it.name },
                OwnedMediaStoreZipBatchJournal.Kind.LIBRARY)
        } catch (_: Exception) {
            return blocked("The complete copy intent could not be saved durably. Nothing was published.")
        }
        return batch.use { journal ->
            val receipts = ArrayList<Published>(members.size)
            for ((index, member) in members.withIndex()) {
                if (cancelled() || !sameInventory()) {
                    val recorded = runCatching { journal.stopped(index) }.isSuccess
                    return@use Result(if (recorded) State.PARTIAL else State.NEEDS_ATTENTION,
                        "Stopped after " + receipts.size + " verified copies. Earlier files and originals were preserved.",
                        receipts.toList(), members.size - index)
                }
                progress("Saving ${index + 1} of ${members.size}")
                try {
                    val row = publish(member)
                    receipts += Published(member.original, row.publishedName, row.uri)
                    journal.rowPublished(index, row)
                } catch (_: Exception) {
                    runCatching { journal.uncertain(index) }
                    return@use Result(State.NEEDS_ATTENTION,
                        "Earlier copies and originals were preserved. Review the uncertain row or batch record. No automatic cleanup or retry occurred.",
                        receipts.toList(), members.size - receipts.size)
                }
            }
            try {
                journal.finished()
                Result(State.COPIED, "Created " + receipts.size +
                    " distinct verified Downloads copies. Original files remain available for seeding.",
                    receipts.toList(), 0)
            } catch (_: Exception) {
                Result(State.NEEDS_ATTENTION,
                    "All files have verified receipts, but batch completion could not be saved. Review the operation record.",
                    receipts.toList(), 0)
            }
        }
    }
}
