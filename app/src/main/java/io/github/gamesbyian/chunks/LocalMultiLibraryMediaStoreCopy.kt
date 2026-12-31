package io.github.gamesbyian.chunks

import android.content.Context
import android.net.Uri
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.media.SubtitlePairing
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreZipBatchJournal.Settlement
import java.io.InputStream
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Explicit, bounded Keep both publication of selected wanted files of a finished
 * Local transfer. All selected bytes are checked before any Downloads row is
 * inserted. Each new row and the batch intent use existing durable journals.
 * All copies share one folder. No generic SAF, Replace, payload deletion or automatic retry.
 */
internal object LocalMultiLibraryMediaStoreCopy {
    /** Every selected file stays open from its check until its copy is made. */
    const val MAX_FILES = OwnedMediaStoreZipBatchJournal.MAX_FILES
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

    data class PlexTarget(val name: String, val subtitleTag: String)

    private val plexVideoExtensions = setOf("mp4", "mkv")
    private val plexExtensions = plexVideoExtensions + setOf("srt", "vtt")

    /** One unambiguous video per original stem. Match sidecars only in its own folder. */
    fun plexTargets(parent: String, paths: List<String>, roster: List<String> = paths): Map<String, PlexTarget>? {
        if (paths.any { '/' in it }) return null // Folder context can contradict a leaf episode number.
        val candidates = SubtitlePairing.VideoStems()
        for (path in roster) if ('/' !in path && path.substringAfterLast('.').lowercase() in plexVideoExtensions)
            candidates.add(path)
        val videos = paths.filter { it.substringAfterLast('.') in plexVideoExtensions }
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
            if (extension !in plexExtensions) return null
            val (base, tag) = candidates.match(path) ?: return null
            val stem = proposed[base] ?: return null
            val name = "$stem$tag.$extension"
            if (!outputs.add(name.lowercase()) || OwnedMediaStoreDocumentPublication.flatMemberMime(name) == null) return null
            PlexTarget(name, tag)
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
        if (cancelled()) return blocked(tr("common.cancelled_before_destination_creation", "Cancelled before destination creation."))
        val token = expectedNativeReviewToken ?: runCatching { engine.status(infoHash)?.nativeReviewToken }.getOrNull()
        val reviewed = token?.let { review(engine, infoHash, it) } ?: return blocked(tr("local_multi_library_media_store_copy.the_completed_batch_is_unavailable",
            "The completed batch is unavailable."))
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
        val source = reviewed.source.excluding(exclusions) ?: return blocked(tr("local_multi_library_media_store_copy.choose_at_least_one_reviewed_file",
            "Choose at least one reviewed file."))
        if (source.files.size > MAX_FILES) return blocked(tr("common.choose_up_to_files_at_a_time",
            "Choose up to {maxFILES} files at a time.",
            MAX_FILES))
        LocalDownloadsCopyNames.shortage(context, source.bytes)?.let { return blocked(it) }
        if (reviewed.plex && !source.allWanted) return blocked(tr("local_multi_library_media_store_copy.review_plex_names_with_all_torrent_files",
            "Review Plex names with all torrent files wanted."))
        val targets = if (reviewed.plex) {
            plexTargets(source.sourceRoot.name, source.files.map { it.outputPath }, reviewed.source.files.map { it.outputPath })
                ?: return blocked(tr("local_multi_library_media_store_copy.choose_matching_videos_and_sidecars_with_unique",
                    "Choose matching videos and sidecars with unique suggested names."))
        } else null
        val infoHash = reviewed.infoHash
        fun sameInventory(): Boolean {
            if (engine !== reviewed.engine) return false
            val now = review(engine, infoHash, reviewed.token, reviewed.flatten)?.source ?: return false
            return (!reviewed.plex || now.allWanted) && now.proof?.identity == reviewed.source.proof?.identity &&
                now.sourceRoot == reviewed.source.sourceRoot && now.files == reviewed.source.files
        }
        if (cancelled() || !sameInventory()) return blocked(tr("local_multi_library_media_store_copy.the_reviewed_files_changed_or_the_copy",
            "The reviewed files changed or the copy was cancelled."))
        if (cancelled() || !runCatching { engine.flushCompletedForLibraryRead(infoHash, 30_000L) }
                .getOrDefault(false) || !sameInventory())
            return blocked(tr("local_multi_library_media_store_copy.the_exact_completed_transfer_or_its_native",
                "The exact completed transfer or its native cache could not be confirmed. No destination was created."))

        var result: Result? = null
        var publicationStarted = false
        val response = try {
            withVerifiedMembers(source, cancelled, progress) { members ->
                val outcome = if (cancelled() || !sameInventory()) {
                    blocked(tr("local_multi_library_media_store_copy.the_source_selection_changed_or_was_cancelled",
                        "The source selection changed or was cancelled before creation."))
                } else {
                    publicationStarted = true
                    publishBatch(context, members.map { member ->
                        if (targets == null) member.copy(name = reviewed.names.getValue(member.original))
                        else targets.getValue(member.original).let { target ->
                            member.copy(name = target.name, subtitleTag = target.subtitleTag)
                        }
                    }, progress, cancelled, ::sameInventory, if (targets == null) null else java.util.UUID.randomUUID())
                }
                outcome.also { result = it }
            }
        } catch (_: Exception) {
            result ?: if (publicationStarted) {
                Result(State.NEEDS_ATTENTION, tr("common.check_downloads_and_the_saved_batch_record",
                    "Check Downloads and the saved batch record to confirm which copies were created."),
                    remaining = source.files.size)
            } else {
                blocked(tr("local_multi_library_media_store_copy.a_source_file_changed_was_cancelled_or",
                    "A source file changed, was cancelled or could not be safely read. No destination was created."))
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
        members: MutableList<Member> = ArrayList(source.files.size),
        consume: (List<Member>) -> Result
    ): Result {
        val file = source.files.getOrNull(members.size) ?: return consume(members)
        progress(tr("local_multi_library_media_store_copy.checking_of",
            "Checking {membersCount} of {filesCount}",
            members.size + 1, source.files.size))
        return LocalPinnedPayloadRead.withVerifiedStream(source.sourceRoot, file.source, file.sizeBytes, cancelled, source.proof) { input, sha256 ->
            members.add(Member(file.outputPath, file.sizeBytes, input, sha256))
            withVerifiedMembers(source, cancelled, progress, members, consume)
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
            return Result(State.COPIED, tr("local_multi_library_media_store_copy.created_one_verified_downloads_copy",
                "Created one verified Downloads copy."),
                listOf(Published(members.single().original, receipt.publishedName, receipt.uri)))
        }
        val batch = try {
            OwnedMediaStoreZipBatchJournal.begin(context, members.map { it.name },
                OwnedMediaStoreZipBatchJournal.Kind.LIBRARY)
        } catch (_: Exception) {
            return blocked(tr("local_multi_library_media_store_copy.the_complete_copy_intent_could_not_be",
                "The complete copy intent could not be saved durably. Nothing was published."))
        }
        val publication = batch.publishReviewed(
            stop = { cancelled() || !sameInventory() },
            beforeRow = { index -> progress(tr("local_multi_library_media_store_copy.saving_of",
                "Saving {index} of {membersCount}",
                index + 1, members.size)) }
        ) { index -> publish(members[index]) }
        val receipts = publication.receipts.mapIndexed { index, row ->
            Published(members[index].original, row.publishedName, row.uri)
        }
        val remaining = members.size - receipts.size
        return when (publication.settlement) {
            Settlement.STOPPED, Settlement.STOP_UNCONFIRMED -> Result(
                if (publication.settlement == Settlement.STOPPED) State.PARTIAL else State.NEEDS_ATTENTION,
                tr("local_multi_library_media_store_copy.stopped_after_verified_copies_earlier_files_and",
                    "Stopped after {receiptsCount} verified copies. Earlier files and originals were preserved.",
                    receipts.size), receipts, remaining)
            Settlement.ROW_UNCERTAIN -> Result(State.NEEDS_ATTENTION,
                tr("local_multi_library_media_store_copy.earlier_copies_and_originals_were_preserved_review",
                    "Earlier copies and originals were preserved. Review the uncertain row or batch record. No automatic cleanup or " +
                    "retry occurred."),
                receipts, remaining)
            Settlement.FINISHED -> Result(State.COPIED,
                tr("local_multi_library_media_store_copy.created_distinct_verified_downloads_copies_original_file",
                    "Created {receiptsCount} distinct verified Downloads copies. Original files remain available for seeding.",
                    receipts.size), receipts)
            Settlement.FINISH_UNCONFIRMED -> Result(State.NEEDS_ATTENTION,
                tr("local_multi_library_media_store_copy.all_files_have_verified_receipts_but_batch",
                    "All files have verified receipts, but batch completion could not be saved. Review the operation record."), receipts)
        }
    }
}
