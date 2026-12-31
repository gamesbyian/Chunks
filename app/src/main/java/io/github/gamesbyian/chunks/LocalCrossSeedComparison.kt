package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.Bep52FileHasher
import io.github.gamesbyian.chunks.model.sortedByNaturalPath
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.LocalMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TorrentV2Definition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Offline definition comparison and explicit point-in-time byte evidence for one exact Local registration. */
internal object LocalCrossSeedComparison {
    class Source private constructor(private val hash: String, private val generation: String, private val place: String,
                                     private val verified: io.github.gamesbyian.chunks.model.TorrentIdentity?) {
        fun current(status: LocalTransferStatus?): Boolean = status != null && status.infoHash == hash &&
            status.nativeReviewToken == generation && status.savePath == place && status.metadataKnown &&
            !status.identityUnresolved && status.verifiedV2Identity == verified

        fun owner() = LocalFolderOwner(verified ?: TorrentIdentity(hash, null), generation, place)
        val pureV2 get() = verified != null && verified.v1 == null
        fun matches(preview: LocalMetainfoPreview) = preview.identity.legacyLocator() == hash &&
            (if (verified == null) preview.v2InfoHash == null else preview.identity == verified)

        fun displayed(row: io.github.gamesbyian.chunks.model.UnifiedTransferObservation) =
            row.localRegistration == generation && row.reportedSaveFolder == place &&
                row.key.identity == (verified ?: io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null))

        companion object {
            fun capture(hash: String, status: LocalTransferStatus?): Source? = status
                ?.takeIf { !it.identityUnresolved && it.infoHash == hash && it.metadataKnown && it.nativeReviewToken.isNotEmpty() }
                ?.let { Source(hash, it.nativeReviewToken, it.savePath, it.verifiedV2Identity) }
        }
    }

    enum class Result(private val messageMessage: Message) {
        SAME_TORRENT(message("local_cross_seed_comparison.already_the_same_torrent_this_definition_identifies",
            "Already the same torrent. This definition identifies the selected transfer.")),
        MATCHING_LAYOUT(message("local_cross_seed_comparison.needs_verification_the_definitions_agree_on_v1",
            "Needs verification. The definitions agree on v1 piece hashes and file paths.")),
        MAPPING_NEEDED(message("local_cross_seed_comparison.needs_verification_the_v1_piece_hashes_agree",
            "Needs verification. The v1 piece hashes agree, and the file mapping differs.")),
        DIFFERENT_PIECE_LENGTH(message("local_cross_seed_comparison.needs_verification_the_definitions_use_different_v1",
            "Needs verification. The definitions use different v1 piece lengths.")),
        REARRANGED_LAYOUT(message("local_cross_seed_comparison.needs_verification_review_the_rearranged_files_matching",
            "Needs verification. Review the rearranged files. Matching paths, sizes or complete v1 piece sequences suggest a mapping.")),
        RECUT_LAYOUT(message("local_cross_seed_comparison.needs_verification_the_total_size_agrees_but",
            "Needs verification. The total size agrees, but the files are split or joined differently. Review which bytes each file " +
            "would use.")),
        DIFFERENT_PAYLOAD(message("local_cross_seed_comparison.the_definitions_disagree_on_payload_size_or",
            "The definitions disagree on payload size or v1 piece hashes.")),
        NO_MAPPING(message("local_cross_seed_comparison.no_safe_one_to_one_mapping_within",
            "No safe one-to-one mapping within the verification limits. No files checked.")),
        REVIEW_MAPPING(message("local_cross_seed_comparison.review_the_file_mapping_only_a_full",
            "Review the file mapping. Only a full check against the candidate can confirm the bytes.")),
        SOURCE_UNAVAILABLE(message("local_cross_seed_comparison.the_selected_transfers_definition_could_not_be",
            "The selected transfer's definition could not be read. Review its metadata and try again.")),
        DOCUMENT_UNAVAILABLE(message("local_cross_seed_comparison.the_selected_document_could_not_be_read",
            "The selected document could not be read as a supported v1, v2 or hybrid torrent.")),
        SOURCE_CHANGED(message("local_cross_seed_comparison.the_selected_transfer_changed_choose_the_definition",
            "The selected transfer changed. Choose the definition again to compare the current transfer."));
        val message: String get() = messageMessage.text
    }

    fun capture(port: LocalDetailsPort?, hash: String): Source? = try {
        Source.capture(hash, port?.status(hash))
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        null
    }

    // Definition paths can be private. These evidence objects are deliberately not loggable.
    data class LayoutRow(val path: String, val offset: Long, val length: Long, val padding: Boolean) {
        override fun toString() = "LayoutRow(private)"
    }

    data class LayoutSummary(val totalBytes: Long, val pieceLength: Long, val privateTorrent: Boolean,
                             val fileCount: Int, val rows: List<LayoutRow>) {
        override fun toString() = "LayoutSummary(private)"
    }

    data class Report(val result: Result, val selected: LayoutSummary? = null, val imported: LayoutSummary? = null,
                      val verification: VerificationTicket? = null) {
        override fun toString() = "CrossSeedReport(${result.name})"
    }

    // Exact ordered v1 layouts qualify, including declared BEP 47 zero padding.
    // A renamed layout with equal piece signatures can use an ordinal
    // proposal. Rearranged multi-file layouts require a complete exact
    // relative-path bijection, unique aligned v1 piece vectors or verified BEP 52 roots. Review every mapping.
    // The imported definition owns the piece geometry.
    // The byte budget is shared with the bounded pinned reader.
    // Keep the minimum evidence needed for a separate read. A private torrent's
    // definition is never kept. This ticket confers no mutation authority.
    class VerificationTicket internal constructor(
        internal val source: Source,
        internal val members: List<TorrentMetainfoFile>,
        internal val candidateMembers: List<TorrentMetainfoFile>,
        // One source physical-file ordinal per candidate member; null only for
        // the candidate's explicitly declared virtual padding.
        internal val candidateSourceOrdinals: List<Int?>,
        internal val length: Long,
        internal val pieceLength: Int,
        internal val hashes: ByteArray,
        internal val candidateIdentity: TorrentIdentity,
        internal val publicPair: Boolean,
        internal val candidateV2: TorrentV2Definition?,
        /** The exact reviewed torrent of a public pair, for a separately confirmed second Add. Memory only. */
        internal val definition: ByteArray? = null,
        /**
         * The candidate holds the same bytes cut into different files: split, joined or both.
         * [candidateSourceOrdinals] is then empty. A proposal like the others, until every candidate piece matches.
         */
        internal val recut: Arrangement? = null,
        /** Another plausible arrangement of the same recut, to review if the bytes refuse this one. */
        internal val next: VerificationTicket? = null
    ) {
        /** Part of one source file. */
        data class Part(val path: String, val offset: Long, val length: Long, val whole: Boolean) {
            override fun toString() = "CrossSeedPart(private)"
        }

        /** For a recut candidate: the source parts of each candidate file, in candidate order. Padding has none. */
        fun parts(): List<List<Part>> {
            val physical = members.filterNot { it.padding }
            var next = 0
            val cuts = requireNotNull(recut).cuts(physical.map { it.sizeBytes },
                candidateMembers.filterNot { it.padding }.map { it.sizeBytes })
            return candidateMembers.map { member ->
                if (member.padding) emptyList() else cuts[next++].map {
                    Part(physical[it.source].path, it.offset, it.length, it.length == physical[it.source].sizeBytes)
                }
            }
        }

        fun accumulator() = if (candidateV2 != null && candidateV2.identity.v1 == null)
            PieceAccumulator.pureV2(length, candidateV2) else PieceAccumulator(length, pieceLength, hashes)
        val mappingRequired: Boolean get() = recut != null || members != candidateMembers ||
            candidateSourceOrdinals.filterNotNull().withIndex().any { (position, source) -> position != source }

        /** Each source file's path under the candidate's own layout, or null without a strict bijection. */
        fun candidatePaths(): Map<String, String>? {
            val physical = members.filterNot { it.padding }
            if (recut != null || candidateSourceOrdinals.size != candidateMembers.size) return null
            val named = HashMap<String, String>()
            for ((position, ordinal) in candidateSourceOrdinals.withIndex()) {
                val member = candidateMembers[position]
                if ((ordinal == null) != member.padding) return null
                if (ordinal == null) continue
                val source = physical.getOrNull(ordinal) ?: return null
                if (source.sizeBytes != member.sizeBytes || named.put(source.path, member.path) != null) return null
            }
            return named.takeIf { it.size == physical.size && it.values.toSet().size == it.size }
        }
        override fun toString() = "CrossSeedVerificationTicket(private)"
    }

    /** [length] bytes of one source file, by its ordinal among the files on disk. */
    internal data class Cut(val source: Int, val offset: Long, val length: Long)

    /**
     * Laid end to end, the source files in order [source] are the same bytes as the candidate's files in order
     * [candidate]. Both are ordinals that leave out declared padding.
     */
    internal data class Arrangement(val source: List<Int>, val candidate: List<Int>) {
        val candidateInOrder get() = candidate.withIndex().all { (at, ordinal) -> at == ordinal }

        /** Each candidate file's bytes, listed by candidate ordinal. The totals must agree. */
        fun cuts(from: List<Long>, to: List<Long>): List<List<Cut>> {
            require(source.sorted() == from.indices.toList() && candidate.sorted() == to.indices.toList() && from.sum() == to.sum())
            val result = MutableList(to.size) { emptyList<Cut>() }
            var at = 0
            var offset = 0L
            for (file in candidate) {
                var wanted = to[file]
                result[file] = buildList {
                    while (wanted > 0L) {
                        val size = from[source[at]]
                        val take = minOf(wanted, size - offset)
                        if (take > 0L) add(Cut(source[at], offset, take))
                        wanted -= take
                        offset += take
                        if (offset == size) { at++; offset = 0L }
                    }
                }
            }
            return result
        }
    }

    enum class Verification(private val messageMessage: Message) {
        MATCH(message("local_cross_seed_comparison.all_candidate_piece_hashes_matched_the_independently",
            "All candidate piece hashes matched the independently read file at the time of checking. No new transfer was added.")),
        MISMATCH(message("local_cross_seed_comparison.the_files_bytes_do_not_match_the",
            "The file's bytes do not match the candidate piece hashes. Nothing was changed.")),
        CHANGED(message("local_cross_seed_comparison.the_stopped_transfer_or_its_file_mapping",
            "The stopped transfer or its file mapping changed. Compare the definitions again.")),
        UNAVAILABLE(message("local_cross_seed_comparison.the_file_could_not_be_read_safely",
            "The file could not be read safely and consistently. No verification result was accepted.")),
        CANCELLED(message("local_cross_seed_comparison.file_verification_was_cancelled_nothing_was_changed",
            "File verification was cancelled. Nothing was changed."));
        val message: String get() = messageMessage.text
    }

    const val MAX_BATCH_CANDIDATES = 8

    data class Candidate(val ordinal: Int, val name: String?, val report: Report) {
        override fun toString() = "CrossSeedCandidate(private)"
    }

    sealed interface Batch {
        data class Compared(val candidates: List<Candidate>) : Batch {
            override fun toString() = "CrossSeedBatch(private)"
        }
        data object TooMany : Batch
        data object SourceChanged : Batch
        data object Cancelled : Batch
    }

    suspend fun compareSelectedBatch(currentPort: () -> LocalDetailsPort?, hash: String, source: Source,
                                     count: Int, read: suspend (Int) -> SharedTorrentDocument.ComparisonInput): Batch =
        withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()
            compareBatch(currentPort, hash, source, count, cancelled = { !operation.isActive }, read = read)
        }

    /** Explicit local selection only. Retain reports, never original documents
     * or URIs; a source change invalidates the entire batch, not just its tail.
     */
    suspend fun compareBatch(currentPort: () -> LocalDetailsPort?, hash: String, source: Source, count: Int,
                     cancelled: () -> Boolean = { false },
                     read: suspend (Int) -> SharedTorrentDocument.ComparisonInput): Batch {
        if (count !in 1..MAX_BATCH_CANDIDATES) return Batch.TooMany
        try {
            val rows = ArrayList<Candidate>(count)
            for (index in 0 until count) {
                if (cancelled()) return Batch.Cancelled
                if (!source.current(currentPort()?.status(hash))) return Batch.SourceChanged
                if (cancelled()) return Batch.Cancelled
                val candidate = try {
                    read(index)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null
                }
                if (cancelled()) return Batch.Cancelled
                val report = if (candidate == null) {
                    Report(Result.DOCUMENT_UNAVAILABLE)
                } else {
                    val port = currentPort() ?: return Batch.SourceChanged
                    compareReport(port, hash, source, candidate)
                }
                if (report.result == Result.SOURCE_CHANGED || !source.current(currentPort()?.status(hash)))
                    return Batch.SourceChanged
                rows += Candidate(index + 1, candidate?.preview?.name, report)
            }
            return if (cancelled()) Batch.Cancelled else Batch.Compared(rows)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            return Batch.SourceChanged
        }
    }

    private const val MAX_PREVIEW_ROWS = 8
    private const val MAX_VERIFY_MEMBERS = 256
    private val NUMBER = Regex("[0-9]+")

    internal fun layoutSummary(preview: LocalMetainfoPreview): LayoutSummary {
        val files = layout(preview)
        var offset = 0L
        val rows = files.take(MAX_PREVIEW_ROWS).map { file ->
            LayoutRow(file.path, offset, file.sizeBytes, file.padding).also { offset += file.sizeBytes }
        }
        return LayoutSummary(preview.sizeBytes, preview.pieceLength, preview.isPrivate, files.size, rows)
    }

    fun compare(port: LocalDetailsPort, hash: String, source: Source, candidate: SharedTorrentDocument.ComparisonInput): Result =
        compareReport(port, hash, source, candidate).result

    fun compareReport(port: LocalDetailsPort, hash: String, source: Source,
                      candidate: SharedTorrentDocument.ComparisonInput): Report {
        return try {
            if (!source.current(port.status(hash))) return Report(Result.SOURCE_CHANGED)
            val original = port.comparisonMetainfo(hash) ?: return Report(Result.SOURCE_UNAVAILABLE)
            val preview = TorrentMetainfoReader.reviewLocalFile(original)
            if (!source.matches(preview)) return Report(Result.SOURCE_UNAVAILABLE)
            if (candidate.bytes.size !in 1..TorrentMetainfoReader.MAX_BYTES) return Report(Result.DOCUMENT_UNAVAILABLE)
            val bytes = candidate.bytes.copyOf()
            val imported = try {
                TorrentMetainfoReader.reviewLocalFile(bytes)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return Report(Result.DOCUMENT_UNAVAILABLE)
            }
            if (imported != candidate.preview) return Report(Result.DOCUMENT_UNAVAILABLE)
            val candidateV2 = imported.identity.takeIf { it.v2 != null }?.let { identity ->
                TorrentMetainfoReader.inspectV2(bytes).also { require(it.identity == identity) }
            }
            val candidateHashes = if (imported is TorrentMetainfoPreview)
                TorrentMetainfoReader.reviewedPieceHashes(bytes, imported) else byteArrayOf()
            val observed = when {
                preview.identity == imported.identity -> Result.SAME_TORRENT
                // Hybrid torrents also have v1 signatures. A reordered set of identical files
                // changes that stream, so match roots first and check both hashes on disk.
                preview.v2InfoHash != null && candidateV2 != null -> Result.REVIEW_MAPPING
                preview is TorrentMetainfoPreview && imported is TorrentMetainfoPreview ->
                    compareDefinitions(preview, original, imported, candidateHashes)
                else -> Result.REVIEW_MAPPING
            }
            val members = layout(preview)
            val candidateMembers = layout(imported)
            val bounded = (observed == Result.REVIEW_MAPPING || preview.files.isEmpty() == imported.files.isEmpty()) &&
                members.size in 1..MAX_VERIFY_MEMBERS && candidateMembers.size in 1..MAX_VERIFY_MEMBERS &&
                members.any { !it.padding && it.sizeBytes > 0L } &&
                preview.sizeBytes in 1L..LocalPinnedPayloadRead.MAX_BYTES &&
                imported.sizeBytes in 1L..LocalPinnedPayloadRead.MAX_BYTES &&
                imported.pieceLength in 1L..Int.MAX_VALUE.toLong()
            val ordinals = if (!bounded || observed == Result.SAME_TORRENT) null
            else if (observed == Result.REVIEW_MAPPING) {
                val left = preview.v2InfoHash?.let { TorrentMetainfoReader.inspectV2(original) }
                reviewedMapping(members, candidateMembers, left, candidateV2)
            } else {
                val ordinal = when (observed) {
                    Result.MATCHING_LAYOUT, Result.DIFFERENT_PIECE_LENGTH -> members == candidateMembers
                    Result.MAPPING_NEEDED -> ordinalMappingCompatible(members, candidateMembers)
                    else -> false
                }
                // A different relative layout (order, padding) is merely a
                // plausible match until every candidate piece is verified.
                // Do not reinterpret contradictory same-layout signatures.
                val differentRelativeLayout = members.map { it.copy(path = it.path.substringAfter('/')) } !=
                    candidateMembers.map { it.copy(path = it.path.substringAfter('/')) }
                val relative = if (preview.files.isNotEmpty() && imported.files.isNotEmpty() &&
                    (differentRelativeLayout || observed == Result.DIFFERENT_PIECE_LENGTH)) {
                    relativePathMapping(members, candidateMembers)
                } else null
                when {
                    relative != null -> relative
                    ordinal -> {
                        var next = 0
                        candidateMembers.map { if (it.padding) null else next++ }
                    }
                    differentRelativeLayout && observed == Result.DIFFERENT_PAYLOAD &&
                        preview is TorrentMetainfoPreview && imported is TorrentMetainfoPreview &&
                        preview.pieceLength == imported.pieceLength && preview.files.isNotEmpty() ->
                        alignedV1Mapping(members, TorrentMetainfoReader.reviewedPieceHashes(original, preview),
                            candidateMembers, candidateHashes, imported.pieceLength)
                    else -> null
                }
            } ?: if (bounded && observed != Result.SAME_TORRENT && observed != Result.MAPPING_NEEDED &&
                (preview.v2InfoHash == null || candidateV2 == null)) sizeMapping(members, candidateMembers)?.takeUnless { order ->
                preview is TorrentMetainfoPreview && imported is TorrentMetainfoPreview &&
                    preview.pieceLength == imported.pieceLength && refusedByPieces(members,
                        TorrentMetainfoReader.reviewedPieceHashes(original, preview), candidateMembers, candidateHashes,
                        order, imported.pieceLength)
            } else null
            // Equal piece lengths without padding make the piece hashes comparable, and they already differ.
            val contradicted = observed == Result.DIFFERENT_PAYLOAD && preview.pieceLength == imported.pieceLength &&
                (members + candidateMembers).none { it.padding }
            val split = ordinals == null && (candidateV2 != null || candidateHashes.isNotEmpty()) &&
                observed != Result.SAME_TORRENT && preview.sizeBytes in 1L..LocalPinnedPayloadRead.MAX_BYTES &&
                imported.sizeBytes in 1L..LocalPinnedPayloadRead.MAX_BYTES &&
                imported.pieceLength in 1L..Int.MAX_VALUE.toLong() && recutCompatible(members, candidateMembers,
                    sameStream = observed == Result.MAPPING_NEEDED)
            fun ticket(order: List<Int?>, recut: Arrangement?, next: VerificationTicket?) =
                VerificationTicket(source, members, candidateMembers, order, imported.sizeBytes, imported.pieceLength.toInt(),
                    candidateHashes, imported.identity, !imported.isPrivate && !preview.isPrivate, candidateV2,
                    bytes.takeIf { !imported.isPrivate && !preview.isPrivate }, recut, next)
            val ticket = if (ordinals != null) ticket(ordinals, null, null) else if (!split) null else {
                val roots = if (candidateV2 == null || preview.v2InfoHash == null) null else
                    TorrentMetainfoReader.inspectV2(original).files.map { it.piecesRoot } to candidateV2.files.map { it.piecesRoot }
                arrangements(members, candidateMembers, roots, declared = !contradicted, onlyDeclared = observed == Result.MAPPING_NEEDED)
                    .foldRight(null as VerificationTicket?) { arrangement, next -> ticket(emptyList(), arrangement, next) }
            }
            val result = when {
                ticket?.recut != null -> Result.RECUT_LAYOUT
                ticket != null && observed == Result.DIFFERENT_PAYLOAD -> Result.REARRANGED_LAYOUT
                ticket == null && observed == Result.REVIEW_MAPPING -> Result.NO_MAPPING
                else -> observed
            }
            val report = Report(result, layoutSummary(preview), layoutSummary(candidate.preview), ticket)
            if (source.current(port.status(hash))) report else Report(Result.SOURCE_CHANGED)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            Report(Result.SOURCE_UNAVAILABLE)
        }
    }

    /** Independent point-in-time comparison of actual disk bytes, not native have-bits.
     *  Two pinned SHA-256 passes must agree; the third streamed pass must match
     *  that same digest, every declared v1 piece and every declared v2 file root. No Start, recheck,
     *  flush, write, tracker request, or registration is performed here.
     */
    fun verify(port: LocalDetailsPort, hash: String, ticket: VerificationTicket,
               cancelled: () -> Boolean = { false }): Verification =
        verifyAt(port, hash, ticket, null, cancelled)

    internal fun verifyAt(port: LocalDetailsPort, hash: String, ticket: VerificationTicket, copy: File?,
                          cancelled: () -> Boolean, renamed: Map<String, String>? = null): Verification {
        require(renamed == null || copy != null)
        if (cancelled()) return Verification.CANCELLED
        return try {
            fun current() = port.status(hash)?.takeIf { ticket.source.current(it) && it.stopped && it.error == null }
            val status = current() ?: return Verification.CHANGED
            val files = port.files(hash) ?: return Verification.CHANGED
            // Native files() omits pad files, but preserves their original
            // indexes. An absent ordinary file must never become padding.
            val physical = ticket.members.withIndex().filterNot { it.value.padding }
            val native = port.declaredRelinkRoster(ticket.source.owner(), files) ?: return Verification.CHANGED
            if (native.size != files.size || files.size != physical.size || files.any { it.index < 0 } ||
                files.zipWithNext().any { (a, b) -> a.index >= b.index } ||
                native.zip(physical).any { (file, declared) ->
                    (!ticket.source.pureV2 && file.index != declared.index) || file.path != declared.value.path ||
                        file.sizeBytes != declared.value.sizeBytes || !file.wanted
                }) return Verification.CHANGED
            val root = copy ?: File(status.savePath)
            val disk = if (copy == null) files
            else if (ticket.recut != null) ticket.candidateMembers.filterNot { it.padding }.mapIndexed { index, member ->
                LocalTransferFile(index, member.path, member.sizeBytes, member.sizeBytes, wanted = true)
            }
            else if (renamed == null) native
            else native.map { it.copy(path = renamed[it.path] ?: return Verification.CHANGED) }
            fun onDisk() = LocalFileDiskCheck.check(root, disk).results.all {
                it.status == LocalFileDiskCheck.Status.PRESENT
            }
            if (!onDisk()) return Verification.UNAVAILABLE
            val canonical = root.canonicalFile
            val backing = disk.map { File(canonical, it.path) }
            val identities = backing.map { file ->
                val stat = android.system.Os.lstat(file.absolutePath)
                LocalPinnedReadIdentity.from(stat).takeIf { it.matches(stat) }
                    ?: return Verification.UNAVAILABLE
            }
            if (identities.map { it.dev to it.inode }.distinct().size != identities.size ||
                identities.zip(disk).any { (identity, file) -> identity.size != file.sizeBytes })
                return Verification.UNAVAILABLE
            val pieces = ticket.accumulator()
            val buffer = ByteArray(64 * 1024)
            // Read existing backing files in the candidate's piece order.
            // Source native indexes and source identity checks remain unchanged.
            val order = ticket.candidateSourceOrdinals
            var payloadOrdinal = 0
            val recut = ticket.recut
            if (recut != null && copy == null && !recut.candidateInOrder) {
                // The candidate's files start at different places in the source, so its pieces need every source at once.
                val stream = RecutStream(ticket.candidateMembers, pieces, ticket.candidateV2)
                val cuts = recut.cuts(disk.map { it.sizeBytes }, ticket.candidateMembers.filterNot { it.padding }.map { it.sizeBytes })
                val read = LocalPinnedPayloadRead.withPinnedFiles(canonical, backing.zip(identities), cancelled) { sources ->
                    cuts.flatten().all { cut ->
                        var done = 0L
                        while (done < cut.length) {
                            if (cancelled()) return@all false
                            val count = minOf(cut.length - done, buffer.size.toLong()).toInt()
                            sources.read(cut.source, cut.offset + done, buffer, count)
                            if (!stream.accept(buffer, count)) return@all false
                            done += count
                        }
                        true
                    } && stream.finish()
                }
                if (!read) return if (cancelled()) Verification.CANCELLED else Verification.UNAVAILABLE
                payloadOrdinal = stream.files
            } else if (recut != null) {
                // The files on disk, source or copy, are read end to end. Only the candidate's cuts and
                // its declared zero padding decide where each piece falls.
                val stream = RecutStream(ticket.candidateMembers, pieces, ticket.candidateV2)
                for (index in if (copy == null) recut.source else disk.indices.toList()) {
                    if (cancelled()) return Verification.CANCELLED
                    if (current() == null) return Verification.CHANGED
                    if (!identities[index].matches(android.system.Os.lstat(backing[index].absolutePath)) ||
                        !LocalPinnedPayloadRead.withVerifiedStream(canonical, backing[index], disk[index].sizeBytes, cancelled) { input, pinned ->
                            consumeMember(input, disk[index].sizeBytes, pinned, stream::accept, buffer, cancelled)
                        }) return if (cancelled()) Verification.CANCELLED else Verification.UNAVAILABLE
                }
                if (!stream.finish()) return Verification.UNAVAILABLE
                payloadOrdinal = stream.files
            } else if (order.size != ticket.candidateMembers.size ||
                order.filterNotNull().sorted() != files.indices.toList()) return Verification.CHANGED
            if (recut == null) for ((position, member) in ticket.candidateMembers.withIndex()) {
                if (cancelled()) return Verification.CANCELLED
                if (current() == null) return Verification.CHANGED
                if (member.padding) {
                    if (order[position] != null) return Verification.CHANGED
                    if (!consumePadding(member.sizeBytes, pieces, buffer, cancelled))
                        return if (cancelled()) Verification.CANCELLED else Verification.UNAVAILABLE
                } else {
                    val index = order[position] ?: return Verification.CHANGED
                    if (files[index].sizeBytes != member.sizeBytes) return Verification.CHANGED
                    if (!identities[index].matches(android.system.Os.lstat(backing[index].absolutePath)))
                        return Verification.UNAVAILABLE
                    val verified = LocalPinnedPayloadRead.withVerifiedStream(canonical, backing[index],
                        member.sizeBytes, cancelled) { input, pinnedSha256 ->
                        if (ticket.candidateV2 == null)
                            consumeMember(input, member.sizeBytes, pinnedSha256, pieces, buffer, cancelled)
                        else consumeV2Member(input, member, pinnedSha256, pieces, ticket.candidateV2, payloadOrdinal, cancelled)
                    }
                    payloadOrdinal++
                    if (!verified) return if (cancelled()) Verification.CANCELLED else Verification.UNAVAILABLE
                }
            }
            if (cancelled()) return Verification.CANCELLED
            if (current() == null || port.files(hash) != files ||
                port.declaredRelinkRoster(ticket.source.owner(), files) != native) return Verification.CHANGED
            if (root.canonicalFile != canonical || !onDisk() ||
                backing.indices.any { !identities[it].matches(android.system.Os.lstat(backing[it].absolutePath)) })
                return Verification.UNAVAILABLE
            if (ticket.candidateV2 != null && ticket.candidateV2.files.size != payloadOrdinal) return Verification.CHANGED
            pieces.finish()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (cancelled()) Verification.CANCELLED else Verification.UNAVAILABLE
        }
    }

    // Piece state crosses member boundaries. Per-member SHA-256 does not.
    // A digest mismatch still consumes the entire bounded roster before a
    // stable mismatch can be distinguished from unavailable evidence.
    internal class PieceAccumulator private constructor(private val length: Long, private val pieceLength: Int,
                                    private val expected: ByteArray, val pure: Boolean) {
        constructor(length: Long, pieceLength: Int, expected: ByteArray) : this(length, pieceLength, expected, false)

        companion object {
            fun pureV2(length: Long, definition: TorrentV2Definition): PieceAccumulator {
                require(definition.identity.v1 == null && definition.files.sumOf { it.length } == length)
                return PieceAccumulator(length, definition.pieceLength.toInt(), byteArrayOf(), true)
            }
        }
        private val sha1 = MessageDigest.getInstance("SHA-1")
        private var remaining = length
        private var inPiece = 0
        private var index = 0
        private var mismatch = false

        init {
            require(length in 1L..LocalPinnedPayloadRead.MAX_BYTES && pieceLength > 0 &&
                (pure || expected.isNotEmpty() && expected.size % 20 == 0 &&
                (length - 1) / pieceLength + 1 == (expected.size / 20).toLong()))
        }

        fun acceptV2Piece(length: Int, matches: Boolean) {
            require(pure && length > 0 && length <= remaining)
            remaining -= length
            if (!matches) mismatch = true
        }

        fun accept(buffer: ByteArray, count: Int, from: Int = 0): Boolean {
            if (pure || from < 0 || count !in 1..(buffer.size - from) || count.toLong() > remaining) return false
            var offset = from
            val end = from + count
            while (offset < end) {
                val take = minOf(end - offset, pieceLength - inPiece)
                sha1.update(buffer, offset, take)
                offset += take
                remaining -= take
                inPiece += take
                if (inPiece == pieceLength || remaining == 0L) {
                    if (!MessageDigest.isEqual(sha1.digest(), expected.copyOfRange(index, index + 20)))
                        mismatch = true
                    index += 20
                    inPiece = 0
                }
            }
            return true
        }

        fun rejectPiece() { mismatch = true }

        fun finish(): Verification =
            if (remaining != 0L || index != expected.size) Verification.UNAVAILABLE
            else if (mismatch) Verification.MISMATCH else Verification.MATCH
    }

    /** Feeds payload bytes into the candidate's pieces, adding its declared zero padding where its layout has it.
     * Each file of a v2 or hybrid candidate must also match its own root. */
    private class RecutStream(private val members: List<TorrentMetainfoFile>, private val pieces: PieceAccumulator,
                              private val v2: TorrentV2Definition?) {
        private var index = 0
        private var left = members.first().sizeBytes
        private val zeros = ByteArray(16 * 1024)
        private var root = hasher()
        /** Finished candidate files, without padding. */
        var files = 0
            private set

        private fun hasher() = v2?.let { Bep52FileHasher(it.pieceLength.toInt()) }

        /** A wrong root is a mismatch. False when the definition does not describe this file. */
        private fun close(member: TorrentMetainfoFile): Boolean {
            val file = (v2 ?: return true.also { files++ }).files.getOrNull(files++) ?: return false
            if (file.length != member.sizeBytes || v2.declaredBackingPath(file) != member.path) return false
            val observed = requireNotNull(root).finish(file.length)?.first?.toHexString()
            root = hasher()
            if (observed != file.piecesRoot) pieces.rejectPiece()
            return true
        }

        private fun payload(buffer: ByteArray, count: Int, from: Int): Boolean {
            root?.update(buffer, count, start = from)
            if (!pieces.pure) return pieces.accept(buffer, count, from)
            pieces.acceptV2Piece(count, true)
            return true
        }

        /** Moves past finished files and padding. False when a declared padding run was refused. */
        private fun settle(): Boolean {
            while (index < members.size) {
                if (members[index].padding) while (left > 0L) {
                    val count = minOf(left, zeros.size.toLong()).toInt()
                    if (!pieces.accept(zeros, count)) return false
                    left -= count
                }
                if (left > 0L) return true
                if (!members[index].padding && !close(members[index])) return false
                index++
                left = members.getOrNull(index)?.sizeBytes ?: 0L
            }
            return true
        }

        fun accept(buffer: ByteArray, count: Int): Boolean {
            var from = 0
            while (from < count) {
                if (!settle() || index == members.size) return false
                val take = minOf(left, (count - from).toLong()).toInt()
                if (!payload(buffer, take, from)) return false
                from += take
                left -= take
            }
            return true
        }

        fun finish() = settle() && index == members.size
    }

    /** Only explicit metainfo padding, never a missing or skipped physical file. */
    internal fun consumePadding(length: Long, pieces: PieceAccumulator, buffer: ByteArray,
                                cancelled: () -> Boolean): Boolean {
        if (length !in 0L..LocalPinnedPayloadRead.MAX_BYTES || buffer.isEmpty()) return false
        // The shared buffer may still contain ordinary file bytes.
        buffer.fill(0)
        var remaining = length
        while (remaining > 0L) {
            if (cancelled()) return false
            val count = minOf(remaining, buffer.size.toLong()).toInt()
            if (!pieces.accept(buffer, count)) return false
            remaining -= count
        }
        return !cancelled()
    }

    /** The candidate ordinal excludes virtual padding. Source order can differ after mapping review. */
    internal fun consumeV2Member(input: InputStream, member: TorrentMetainfoFile, pinnedSha256: String,
                                     pieces: PieceAccumulator, definition: TorrentV2Definition, ordinal: Int,
                                     cancelled: () -> Boolean): Boolean {
        val file = definition.files.getOrNull(ordinal) ?: return false
        if (member.padding || (definition.identity.v1 == null) != pieces.pure || definition.declaredBackingPath(file) != member.path ||
            file.length != member.sizeBytes || file.length !in 0L..LocalPinnedPayloadRead.MAX_BYTES) return false
        val sha256 = MessageDigest.getInstance("SHA-256")
        var read = 0L
        var next = 0L
        while (read < file.length) {
            val piece = definition.piece(ordinal, next++) ?: return false
            if (piece.offsetInFile != read) return false
            val matches = piece.matchesBlocks { _, block, count ->
                var filled = 0
                while (filled < count) {
                    if (cancelled()) throw java.io.InterruptedIOException()
                    val n = input.read(block, filled, count - filled)
                    if (n !in 1..(count - filled)) throw java.io.EOFException()
                    filled += n
                }
                if (!pieces.pure && !pieces.accept(block, count)) throw java.io.IOException(tr("local_cross_seed_comparison.invalid_candidate_extent",
                    "Invalid candidate extent"))
                sha256.update(block, 0, count)
            }
            if (pieces.pure) pieces.acceptV2Piece(piece.length, matches) else if (!matches) pieces.rejectPiece()
            read += piece.length
        }
        return !cancelled() && input.read() == -1 && sha256.digest().toHexString() == pinnedSha256
    }

    internal fun consumeMember(input: InputStream, length: Long, pinnedSha256: String,
                               pieces: PieceAccumulator, buffer: ByteArray, cancelled: () -> Boolean): Boolean =
        consumeMember(input, length, pinnedSha256, { bytes, count -> pieces.accept(bytes, count) }, buffer, cancelled)

    private fun consumeMember(input: InputStream, length: Long, pinnedSha256: String,
                              accept: (ByteArray, Int) -> Boolean, buffer: ByteArray,
                              cancelled: () -> Boolean): Boolean {
        if (length !in 0L..LocalPinnedPayloadRead.MAX_BYTES || buffer.isEmpty() ||
            !pinnedSha256.matches(Regex("[0-9a-f]{64}"))) return false
        val sha256 = MessageDigest.getInstance("SHA-256")
        var remaining = length
        while (remaining > 0) {
            if (cancelled()) return false
            val want = minOf(buffer.size.toLong(), remaining).toInt()
            val count = input.read(buffer, 0, want)
            if (count !in 1..want || !accept(buffer, count)) return false
            sha256.update(buffer, 0, count)
            remaining -= count
        }
        if (cancelled() || input.read() != -1) return false
        val observed = sha256.digest().toHexString()
        return !cancelled() && observed == pinnedSha256
    }

    internal fun verifyPieceStream(input: InputStream, length: Long, pieceLength: Int,
                                   expected: ByteArray, pinnedSha256: String,
                                   cancelled: () -> Boolean = { false }): Verification {
        if (cancelled()) return Verification.CANCELLED
        if (length !in 1L..LocalPinnedPayloadRead.MAX_BYTES || pieceLength <= 0 ||
            expected.isEmpty() || expected.size % 20 != 0 ||
            (length - 1) / pieceLength + 1 != (expected.size / 20).toLong()) return Verification.UNAVAILABLE
        val pieces = PieceAccumulator(length, pieceLength, expected)
        val verified = consumeMember(input, length, pinnedSha256, pieces, ByteArray(64 * 1024), cancelled)
        return if (cancelled()) Verification.CANCELLED
            else if (!verified) Verification.UNAVAILABLE else pieces.finish()
    }

    internal fun pieceHashesMatch(bytes: ByteArray, pieceLength: Int, expected: ByteArray): Boolean {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        return verifyPieceStream(bytes.inputStream(), bytes.size.toLong(), pieceLength, expected, digest) ==
            Verification.MATCH
    }

    private fun compareDefinitions(base: TorrentMetainfoPreview, definition: ByteArray,
                                   imported: TorrentMetainfoPreview, candidateHashes: ByteArray): Result {
        return when {
            base.infoHashV1 == imported.infoHashV1 && base.v2InfoHash == imported.v2InfoHash -> Result.SAME_TORRENT
            base.sizeBytes != imported.sizeBytes -> Result.DIFFERENT_PAYLOAD
            base.pieceLength != imported.pieceLength -> Result.DIFFERENT_PIECE_LENGTH
            !TorrentMetainfoReader.reviewedPieceHashes(definition, base).contentEquals(candidateHashes) ->
                Result.DIFFERENT_PAYLOAD
            layout(base) == layout(imported) -> Result.MATCHING_LAYOUT
            else -> Result.MAPPING_NEEDED
        }
    }

    // A unique root can identify a renamed or reordered member. Otherwise only use a
    // reviewed relative-path bijection or a single explicit pair. Never infer a split.
    private fun reviewedMapping(members: List<TorrentMetainfoFile>, candidates: List<TorrentMetainfoFile>,
                                left: TorrentV2Definition?, right: TorrentV2Definition?): List<Int?>? {
        val physical = members.filterNot { it.padding }
        val targets = candidates.filterNot { it.padding }
        if (physical.size != targets.size) return null
        if (left != null && right != null) {
            val roots = left.files.map { it.piecesRoot to it.length }
            val wanted = right.files.map { it.piecesRoot to it.length }
            if (roots.groupingBy { it }.eachCount() != wanted.groupingBy { it }.eachCount()) return null
            if (roots.distinct().size == roots.size && roots.none { it.first == null }) {
                var next = 0
                return candidates.map { if (it.padding) null else roots.indexOf(wanted[next++]) }
            }
            // Repeated roots need a path match as well. Do not pair a different
            // root at the same relative name simply because the lengths agree.
            val byPath = relativePathMapping(members, candidates) ?: return null
            return byPath.takeIf { it.filterNotNull().map(roots::get) == wanted }
        }
        if (physical.size == 1 && physical.single().sizeBytes == targets.single().sizeBytes)
            return candidates.map { if (it.padding) null else 0 }
        return relativePathMapping(members, candidates)
    }

    /** An entire file's ordered signatures are a hint only. Never use a shared boundary,
     * inferred padding, an empty file or a repeated vector to choose between paths. */
    internal fun alignedV1Mapping(source: List<TorrentMetainfoFile>, hashes: ByteArray,
                                 candidate: List<TorrentMetainfoFile>, wanted: ByteArray, width: Long): List<Int?>? {
        if (width <= 0 || source.size !in 2..MAX_VERIFY_MEMBERS || source.size != candidate.size) return null
        // The physical length and exact virtual suffix are part of each hash vector.
        // No padding row receives a source file or counts towards the native ordinal.
        data class Vector(val length: Long, val pad: Long, val hashes: java.nio.ByteBuffer)
        fun vectors(files: List<TorrentMetainfoFile>, pieces: ByteArray): List<Vector>? {
            var offset = 0
            val result = mutableListOf<Vector>()
            for ((index, file) in files.withIndex()) {
                val length = file.sizeBytes
                if (length <= 0) return null
                if (file.padding) {
                    if (index == 0 || files[index - 1].padding) return null
                    continue
                }
                val next = files.getOrNull(index + 1)
                val pad = next?.takeIf { it.padding }?.sizeBytes ?: 0L
                val remainder = length % width
                if (next != null && pad != (if (remainder == 0L) 0L else width - remainder)) return null
                val count = (length - 1) / width + 1
                if (count > (pieces.size - offset) / 20) return null
                val bytes = count.toInt() * 20
                val sequence = java.nio.ByteBuffer.wrap(pieces, offset, bytes).asReadOnlyBuffer()
                offset += bytes
                result += Vector(length, pad, sequence)
            }
            return result.takeIf { offset == pieces.size && it.size >= 2 && it.distinct().size == it.size }
        }
        val from = vectors(source, hashes)?.withIndex()?.associate { it.value to it.index } ?: return null
        val targets = vectors(candidate, wanted)?.takeIf { it.size == from.size } ?: return null
        var index = 0
        return candidate.map { if (it.padding) null else from[targets[index++]] ?: return null }
    }

    /** The same number of payload bytes in different files, not merely a reordered set of equal sizes.
     * Says nothing yet about the bytes. When equal piece hashes already prove the [sameStream], the same sizes in
     * another order are different cuts of it. */
    internal fun recutCompatible(source: List<TorrentMetainfoFile>, candidate: List<TorrentMetainfoFile>,
                                 sameStream: Boolean = false): Boolean {
        val from = source.filterNot { it.padding }.map { it.sizeBytes }.filter { it > 0L }
        val to = candidate.filterNot { it.padding }.map { it.sizeBytes }.filter { it > 0L }
        return source.size in 1..MAX_VERIFY_MEMBERS && candidate.size in 1..MAX_VERIFY_MEMBERS &&
            from.sum() == to.sum() && from.sum() > 0L && (if (sameStream) from != to else from.sorted() != to.sorted())
    }

    /**
     * Plausible ways to lay the source's files end to end as the candidate's, most likely first. Files that name
     * themselves, by v2 root or by path and size, stay whole. The others follow their declared order or their
     * numbered names, as split volumes do. Nothing here is evidence about the bytes.
     * [declared] is false when the piece hashes already refuse the plain declared order.
     */
    internal fun arrangements(source: List<TorrentMetainfoFile>, candidate: List<TorrentMetainfoFile>,
                              roots: Pair<List<String?>, List<String?>>?, declared: Boolean = true,
                              onlyDeclared: Boolean = false): List<Arrangement> {
        val from = source.filterNot { it.padding }
        val to = candidate.filterNot { it.padding }
        val plain = Arrangement(from.indices.toList(), to.indices.toList())
        if (onlyDeclared) return listOf(plain)
        fun natural(files: List<TorrentMetainfoFile>, ordinals: List<Int>) =
            ordinals.sortedByNaturalPath { files[it].path }
        // Only a pair unique on both sides names itself.
        val whole = LinkedHashMap<Int, Int>()
        fun pair(key: (List<TorrentMetainfoFile>, Int, Boolean) -> Any?) {
            fun unique(files: List<TorrentMetainfoFile>, isSource: Boolean, used: Set<Int>) = files.indices
                .filter { it !in used && files[it].sizeBytes > 0L }.groupBy { key(files, it, isSource) }
                .filter { it.key != null && it.value.size == 1 }.mapValues { it.value.single() }
            val left = unique(from, true, whole.values.toSet())
            for ((name, target) in unique(to, false, whole.keys.toSet())) left[name]?.let { whole[target] = it }
        }
        roots?.takeIf { it.first.size == from.size && it.second.size == to.size }?.let { (left, right) ->
            pair { files, at, isSource -> (if (isSource) left else right)[at]?.let { it to files[at].sizeBytes } }
        }
        pair { files, at, _ -> files[at].path.substringAfter('/', "").takeIf { it.isNotEmpty() }?.let { it to files[at].sizeBytes } }
        pair { files, at, _ -> files[at].path.substringAfterLast('/') to files[at].sizeBytes }
        val kept = whole.entries.sortedBy { it.key }
        val restFrom = from.indices.filter { it !in whole.values }
        val restTo = to.indices.filter { it !in whole.keys }
        val named = listOf(
            Arrangement(kept.map { it.value } + restFrom, kept.map { it.key } + restTo),
            Arrangement(kept.map { it.value } + natural(from, restFrom), kept.map { it.key } + natural(to, restTo)))
        val every = listOf(plain, Arrangement(natural(from, plain.source), natural(to, plain.candidate)))
        // One file against several whose names differ only in their numbers: those say more than the listed order.
        val sides = listOf(restFrom.map(from::get), restTo.map(to::get)).map { side -> side.filter { it.sizeBytes > 0L } }
        val numbered = sides.any { it.size == 1 } && sides.any { side ->
            side.size > 1 && side.map { it.path.replace(NUMBER, "#") }.distinct().size == 1 }
        fun ranked(orders: List<Arrangement>) = if (numbered) orders.reversed() else orders
        val sizes = from.map { it.sizeBytes } to to.map { it.sizeBytes }
        val refused = plain.cuts(sizes.first, sizes.second).takeIf { !declared }
        return (ranked(named).takeIf { whole.isNotEmpty() }.orEmpty() + ranked(every))
            .distinctBy { it.cuts(sizes.first, sizes.second) }.filter { it.cuts(sizes.first, sizes.second) != refused }
    }

    /**
     * With one piece length, paired files that both start a piece must share the hashes of every piece they fill. Their
     * last, partly filled piece counts too when on both sides only declared padding, or only the end, follows in it.
     */
    internal fun refusedByPieces(source: List<TorrentMetainfoFile>, hashes: ByteArray, candidate: List<TorrentMetainfoFile>,
                                 wanted: ByteArray, order: List<Int?>, width: Long): Boolean {
        fun starts(files: List<TorrentMetainfoFile>) = files.runningFold(0L) { at, file -> at + file.sizeBytes }
        /** How many bytes of zero padding complete the last piece of the file at [index], or null when other data does. */
        fun fill(files: List<TorrentMetainfoFile>, index: Int): Long? {
            val rest = (width - files[index].sizeBytes % width) % width
            val after = files.drop(index + 1).filter { it.sizeBytes > 0L }
            val zeros = after.takeWhile { it.padding }.sumOf { it.sizeBytes }
            return if (zeros >= rest || zeros == after.sumOf { it.sizeBytes }) minOf(zeros, rest) else null
        }
        val from = source.indices.zip(starts(source)).filterNot { source[it.first].padding }
        return candidate.zip(starts(candidate)).withIndex().any { (position, target) ->
            val (file, at) = target
            val (index, origin) = from[order[position] ?: return@any false]
            if (at % width != 0L || origin % width != 0L) return@any false
            val last = fill(candidate, position)
            val comparable = if (last != null && last == fill(source, index)) (file.sizeBytes + width - 1) / width else file.sizeBytes / width
            (0 until comparable).any { piece ->
                val a = ((origin / width + piece) * 20).toInt()
                val b = ((at / width + piece) * 20).toInt()
                !hashes.copyOfRange(a, a + 20).contentEquals(wanted.copyOfRange(b, b + 20))
            }
        }
    }

    /** Whole files paired by size alone, and by numbered name among equal sizes. The weakest proposal: only the bytes decide. */
    internal fun sizeMapping(source: List<TorrentMetainfoFile>, candidate: List<TorrentMetainfoFile>): List<Int?>? {
        fun ranked(files: List<TorrentMetainfoFile>) =
            files.indices.sortedByNaturalPath(primary = compareBy { files[it].sizeBytes }) { files[it].path }
        val from = source.filterNot { it.padding }
        val to = candidate.filterNot { it.padding }
        if (from.size != to.size || from.map { it.sizeBytes }.sorted() != to.map { it.sizeBytes }.sorted()) return null
        val paired = ranked(to).zip(ranked(from)).toMap()
        // The same files in the same order were already compared.
        if (paired.all { (target, at) -> target == at }) return null
        var next = 0
        return candidate.map { if (it.padding) null else paired.getValue(next++) }
    }

    // Same signatures are not sufficient when the ordered member boundaries
    // differ. No inferred split, join, reorder or change in padding semantics.
    internal fun ordinalMappingCompatible(source: List<TorrentMetainfoFile>,
                                          candidate: List<TorrentMetainfoFile>): Boolean =
        source.size == candidate.size && source.size in 1..MAX_VERIFY_MEMBERS &&
            source.zip(candidate).all { (a, b) -> a.sizeBytes == b.sizeBytes && a.padding == b.padding }

    /** Exact case-sensitive relative names under each metainfo root.
     *  No basename-only guess, size-only pairing, duplicate or missing member.
     *  Padding belongs to the candidate's virtual byte stream, not disk.
     */
    internal fun relativePathMapping(source: List<TorrentMetainfoFile>,
                                     candidate: List<TorrentMetainfoFile>): List<Int?>? {
        if (source.size !in 1..MAX_VERIFY_MEMBERS || candidate.size !in 1..MAX_VERIFY_MEMBERS) return null
        fun key(member: TorrentMetainfoFile): String? =
            member.path.substringAfter('/', "").takeIf { it.isNotEmpty() }
        val physical = source.filterNot { it.padding }
        if (physical.isEmpty() || physical.size != candidate.count { !it.padding }) return null
        val byPath = HashMap<String, Int>()
        for ((index, member) in physical.withIndex()) {
            val relative = key(member) ?: return null
            if (byPath.put(relative, index) != null) return null
        }
        val used = HashSet<Int>()
        val order = ArrayList<Int?>()
        for (member in candidate) {
            if (member.padding) {
                order += null
            } else {
                val relative = key(member) ?: return null
                val index = byPath[relative] ?: return null
                if (!used.add(index) || physical[index].sizeBytes != member.sizeBytes) return null
                order += index
            }
        }
        return order.takeIf { used.size == physical.size }
    }

    private fun layout(preview: LocalMetainfoPreview): List<TorrentMetainfoFile> = preview.files.ifEmpty {
        listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, padding = false))
    }
}

@Composable
internal fun LocalCrossSeedDefinitionPicker(
    infoHash: String,
    copyOwner: DetailCopyOwner? = null,
    reviewed: io.github.gamesbyian.chunks.model.UnifiedTransferObservation? = null,
    engine: () -> LocalDetailsPort?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    var captured by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Source?>(null) }
    var working by remember(infoHash) { mutableStateOf(false) }
    var result by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Report?>(null) }
    var batch by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Batch?>(null) }
    var selectedCandidate by remember(infoHash) { mutableStateOf<Int?>(null) }
    var batchJob by remember(infoHash) { mutableStateOf<Job?>(null) }
    var showLayouts by remember(infoHash) { mutableStateOf(false) }
    var showMapping by remember(infoHash) { mutableStateOf(false) }
    var verification by remember(infoHash) { mutableStateOf<LocalCrossSeedComparison.Verification?>(null) }
    var verificationJob by remember(infoHash) { mutableStateOf<Job?>(null) }
    val contract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(contract) { document: Uri? ->
        val source = captured
        captured = null
        if (source == null || document == null) {
            working = false
        } else scope.launch {
            result = withContext(Dispatchers.IO) {
                val candidate = try {
                    SharedTorrentDocument.readComparison(context.contentResolver, document)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    return@withContext LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE)
                }
                val port = engine() ?: return@withContext LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.SOURCE_CHANGED)
                LocalCrossSeedComparison.compareReport(port, infoHash, source, candidate)
            }
            working = false
        }
    }

    val multiContract = remember {
        object : ActivityResultContracts.OpenMultipleDocuments() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val multiPicker = rememberLauncherForActivityResult(multiContract) { documents: List<Uri> ->
        val source = captured
        captured = null
        if (source == null || documents.isEmpty()) {
            working = false
        } else if (documents.size > LocalCrossSeedComparison.MAX_BATCH_CANDIDATES) {
            batch = LocalCrossSeedComparison.Batch.TooMany
            working = false
        } else {
            batchJob = scope.launch {
                try {
                    batch = LocalCrossSeedComparison.compareSelectedBatch({ currentEngine() }, infoHash, source,
                        documents.size) { index ->
                        SharedTorrentDocument.readComparison(context.contentResolver, documents[index])
                    }
                } finally {
                    working = false
                    batchJob = null
                }
            }
        }
    }

    fun clearComparison() {
        result = null
        batch = null
        selectedCandidate = null
        showLayouts = false
        showMapping = false
        verification = null
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ResponsiveActionGroup(maxColumns = 2) { cell ->
            OutlinedButton(onClick = {
                working = true
                clearComparison()
                scope.launch {
                    captured = withContext(Dispatchers.IO) { LocalCrossSeedComparison.capture(engine(), infoHash)?.takeIf { reviewed == null || it.displayed(reviewed) } }
                    if (captured == null) {
                        result = LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.SOURCE_UNAVAILABLE)
                        working = false
                    } else {
                        try {
                            picker.launch(arrayOf("*/*"))
                        } catch (_: android.content.ActivityNotFoundException) {
                            captured = null
                            result = LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE)
                            working = false
                        }
                    }
                }
            }, enabled = !working, modifier = cell) { Text(tr("local_cross_seed_comparison.compare_a_torrent_for_cross_seeding",
                "Compare a .torrent for cross-seeding")) }
            OutlinedButton(onClick = {
                working = true
                clearComparison()
                scope.launch {
                    captured = withContext(Dispatchers.IO) { LocalCrossSeedComparison.capture(engine(), infoHash)?.takeIf { reviewed == null || it.displayed(reviewed) } }
                    if (captured == null) {
                        batch = LocalCrossSeedComparison.Batch.SourceChanged
                        working = false
                    } else {
                        try {
                            multiPicker.launch(arrayOf("*/*"))
                        } catch (_: android.content.ActivityNotFoundException) {
                            captured = null
                            result = LocalCrossSeedComparison.Report(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE)
                            working = false
                        }
                    }
                }
            }, enabled = !working, modifier = cell) {
                Text(tr("local_cross_seed_comparison.compare_several_torrent_files", "Compare several .torrent files"))
            }
        }
        batchJob?.let { job ->
            Text(tr("local_cross_seed_comparison.comparing_selected_definitions", "Comparing selected definitions…"), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            OutlinedButton(onClick = {
                batch = LocalCrossSeedComparison.Batch.Cancelled
                job.cancel()
            }, enabled = job.isActive, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr("common.cancel_comparison", "Cancel comparison"))
            }
        }
        when (val compared = batch) {
            LocalCrossSeedComparison.Batch.TooMany ->
                Text(tr("local_cross_seed_comparison.select_between_1_and_torrent_documents_no",
                    "Select between 1 and {maxBATCHCANDIDATES} torrent documents. No documents were read.",
                    LocalCrossSeedComparison.MAX_BATCH_CANDIDATES))
            LocalCrossSeedComparison.Batch.SourceChanged ->
                Text(tr("local_cross_seed_comparison.the_selected_transfer_changed_or_is_unavailable",
                    "The selected transfer changed or is unavailable. Compare the current transfer again."))
            LocalCrossSeedComparison.Batch.Cancelled -> Text(tr("local_cross_seed_comparison.comparison_cancelled", "Comparison cancelled."))
            is LocalCrossSeedComparison.Batch.Compared -> {
                Text(tr("local_cross_seed_comparison.selected_definitions_compared_no_payload_was_verified",
                    "{candidatesCount} selected definitions compared. No payload was verified or added by this scan.",
                    compared.candidates.size),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                for (candidate in compared.candidates) {
                    Text(tr("local_cross_seed_comparison.candidate",
                        "Candidate {ordinal}: {candidateName}",
                        candidate.ordinal, candidate.name ?: tr("local_cross_seed_comparison.unreadable_document",
                        "Unreadable document")))
                    Text(candidate.report.result.message, style = MaterialTheme.typography.bodySmall)
                    if (candidate.report.selected != null && candidate.report.imported != null) {
                        OutlinedButton(onClick = {
                            result = candidate.report
                            selectedCandidate = candidate.ordinal
                            showLayouts = false
                            showMapping = false
                            verification = null
                        }, enabled = !working && selectedCandidate != candidate.ordinal,
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(if (selectedCandidate == candidate.ordinal) tr("local_cross_seed_comparison.reviewing_candidate",
                                "Reviewing candidate {ordinal}",
                                candidate.ordinal)
                                else tr("local_cross_seed_comparison.review_candidate", "Review candidate {ordinal}", candidate.ordinal))
                        }
                    }
                }
            }
            null -> Unit
        }
        result?.let { observed ->
            Column(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(observed.result.message)
                Text(tr("local_cross_seed_comparison.this_comparison_uses_torrent_definitions_files_on",
                    "This comparison uses torrent definitions. Files on disk still need verification."),
                    style = MaterialTheme.typography.bodySmall)
            }
            val ticket = observed.verification
            if (ticket != null) {
                if (ticket.candidateV2 != null && ticket.candidateV2.identity.v1 == null) Text(
                    tr("local_cross_seed_comparison.every_candidate_piece_must_match_its_v2",
                        "Every candidate piece must match its v2 file root."), style = MaterialTheme.typography.bodySmall)
                else if (ticket.candidateV2 != null) Text(
                    tr("local_cross_seed_comparison.this_hybrid_candidate_must_match_both_the",
                        "This hybrid candidate must match both the v1 piece hashes and the v2 file roots."),
                    style = MaterialTheme.typography.bodySmall)
                val physicalCount = ticket.members.count { !it.padding }
                val single = physicalCount == 1
                val physicalBytes = ticket.members.filterNot { it.padding }.sumOf { it.sizeBytes }
                val paddingBytes = ticket.length - physicalBytes
                Text(tr("local_cross_seed_comparison.compare_the_actual_with_every_candidate_piece",
                    "Compare the actual {detail} with every candidate piece hash while the transfer is stopped. Three file reads " +
                    "({physicalBytes} bytes per pass); nothing is uploaded.",
                    (if (single) tr("local_cross_seed_comparison.file", "file") else tr("local_cross_seed_comparison.files",
                    "{physicalCount} files",
                    physicalCount)), physicalBytes),
                    style = MaterialTheme.typography.bodySmall)
                if (paddingBytes > 0L) Text(
                    tr("local_cross_seed_comparison.declared_padding_bytes_are_checked_as_zeros",
                        "{paddingBytes} declared padding bytes are checked as zeros, without reading or creating padding files.",
                        paddingBytes),
                    style = MaterialTheme.typography.bodySmall)
                if (ticket.mappingRequired) {
                    Text(tr("local_cross_seed_comparison.the_candidate_expects_a_different_layout_review",
                        "The candidate expects a different layout. Review every proposed pair in candidate order before checking " +
                        "bytes. Only existing source paths will be read; no candidate path will be created or linked."),
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = { showMapping = !showMapping }, enabled = !working,
                        modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(if (showMapping) tr("local_cross_seed_comparison.hide_proposed_file_mapping", "Hide proposed file mapping") else tr("local_cross_seed_comparison.review_proposed_file_mapping",
                            "Review proposed file mapping"))
                    }
                    if (showMapping) {
                        val pairs = remember(ticket) {
                            val physical = ticket.members.filterNot { it.padding }
                            val parts = if (ticket.recut != null) ticket.parts() else null
                            ticket.candidateMembers.mapIndexed { index, candidate ->
                                val source = if (parts != null && !candidate.padding) parts[index].joinToString(" + ") {
                                    if (it.whole) it.path else tr("local_cross_seed_comparison.bytes",
                                        "{path} (bytes {offset}–{offset2})",
                                        it.path, it.offset, it.offset + it.length - 1)
                                }.ifEmpty { tr("local_cross_seed_comparison.empty_file", "empty file") }
                                else ticket.candidateSourceOrdinals.getOrNull(index)?.let { physical[it].path }
                                    ?: tr("local_cross_seed_comparison.virtual_zeros", "virtual zeros")
                                tr("local_cross_seed_comparison.source", "Source: {source}", source) to (tr("local_cross_seed_comparison.candidate_bytes_zero_padding",
                                    "Candidate: {path} · {sizeBytes} bytes{padding, select, yes { · zero padding} other {}}",
                                    candidate.path, candidate.sizeBytes, candidate.padding))
                            }
                        }
                        pairs.forEach { (source, candidate) ->
                            Text(source, style = MaterialTheme.typography.bodyMedium)
                            Text(candidate, style = MaterialTheme.typography.bodySmall)
                        }
                        if (copyOwner != null) {
                            ReviewedCrossSeedMappingCopy(ticket, pairs, working) {
                                !working && showMapping && result === observed && copyOwner.current() &&
                                    runCatching { ticket.source.current(currentEngine()?.status(infoHash)) }.getOrDefault(false)
                            }
                        }
                    }
                }
                OutlinedButton(onClick = {
                    working = true
                    verification = null
                    verificationJob = scope.launch {
                        try {
                            verification = withContext(Dispatchers.IO) {
                                val port = engine() ?: return@withContext LocalCrossSeedComparison.Verification.CHANGED
                                val checkContext = currentCoroutineContext()
                                LocalCrossSeedComparison.verify(port, infoHash, ticket) { !checkContext.isActive }
                            }
                        } finally {
                            working = false
                            verificationJob = null
                        }
                    }
                }, enabled = !working && (!ticket.mappingRequired || showMapping),
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (ticket.mappingRequired) tr("local_cross_seed_comparison.check_proposed_mapping_against_candidate_piece_hashes",
                        "Check proposed mapping against candidate piece hashes")
                        else if (single) tr("local_cross_seed_comparison.check_file_against_candidate_piece_hashes",
                            "Check file against candidate piece hashes") else tr("local_cross_seed_comparison.check_files_against_candidate_piece_hashes",
                            "Check files against candidate piece hashes"))
                }
                verificationJob?.let { job ->
                    Text(tr("local_cross_seed_comparison.checking_file_bytes", "Checking file bytes…"), style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    OutlinedButton(onClick = {
                        verification = LocalCrossSeedComparison.Verification.CANCELLED
                        job.cancel()
                    }, enabled = job.isActive, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(tr("local_cross_seed_comparison.cancel_verification", "Cancel verification"))
                    }
                }
                verification?.let {
                    val message = if (single) it.message else when (it) {
                        LocalCrossSeedComparison.Verification.MATCH ->
                            tr("local_cross_seed_comparison.all_candidate_piece_hashes_matched_the_independently_2",
                                "All candidate piece hashes matched the independently read files at the time of checking. No new " +
                                "transfer was added.")
                        LocalCrossSeedComparison.Verification.MISMATCH ->
                            tr("local_cross_seed_comparison.the_files_bytes_do_not_match_the_2",
                                "The files' bytes do not match the candidate piece hashes. Nothing was changed.")
                        else -> it.message
                    }
                    Text(message, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (it == LocalCrossSeedComparison.Verification.MISMATCH) NextArrangement(ticket) { other ->
                        result = observed.copy(verification = other)
                        verification = null
                        showMapping = true
                    }
                    if (it == LocalCrossSeedComparison.Verification.MATCH && copyOwner != null && reviewed != null &&
                        ticket.source.displayed(reviewed) && LocalCandidateCopy.supported(ticket)) {
                        LocalCandidateCopyReview(ticket, copyOwner)
                    }
                    if (ticket.mappingRequired && it == LocalCrossSeedComparison.Verification.MATCH) {
                        Text(tr("local_cross_seed_comparison.the_proposed_mapping_matches_the_candidate_bytes",
                            "The proposed mapping matches the candidate bytes. No mapping was applied; a separate reuse operation is " +
                            "still required."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else if (observed.result == LocalCrossSeedComparison.Result.MATCHING_LAYOUT ||
                observed.result == LocalCrossSeedComparison.Result.DIFFERENT_PIECE_LENGTH ||
                observed.result == LocalCrossSeedComparison.Result.MAPPING_NEEDED) {
                Text(tr("local_cross_seed_comparison.independent_byte_verification_supports_identical_ordered",
                    "Independent byte verification supports identical ordered layouts, one explicit file pair, unique v2 roots, " +
                    "renamed paths with matching piece signatures, or a complete exact relative-path mapping of multi-file layouts, " +
                    "files paired by size, or the same bytes split or joined into other files in either order, up to 256 declared " +
                    "entries and 64 GiB total."),
                    style = MaterialTheme.typography.bodySmall)
            }
            val selected = observed.selected
            val imported = observed.imported
            if (selected != null && imported != null) {
                if (selected.privateTorrent != imported.privateTorrent) {
                    Text(tr("local_cross_seed_comparison.the_definitions_differ_in_tracker_privacy_no",
                        "The definitions differ in tracker privacy. No tracker was contacted."),
                        style = MaterialTheme.typography.bodySmall)
                }
                OutlinedButton(onClick = { showLayouts = !showLayouts },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(if (showLayouts) tr("local_cross_seed_comparison.hide_definition_layouts", "Hide definition layouts") else tr("local_cross_seed_comparison.review_definition_layouts",
                        "Review definition layouts"))
                }
                if (showLayouts) {
                    Text(tr("local_cross_seed_comparison.declared_file_order_and_byte_offsets_only",
                        "Declared file order and byte offsets only. These are not verified backing paths or an approved file mapping."),
                        style = MaterialTheme.typography.bodySmall)
                    CrossSeedLayoutSummary(tr("local_cross_seed_comparison.selected_definition", "Selected definition"), selected)
                    CrossSeedLayoutSummary(tr("local_cross_seed_comparison.imported_definition", "Imported definition"), imported)
                }
            }
        }
    }
}

/** The bytes refused one arrangement of a recut candidate. Another plausible one gets its own review and check. */
@Composable
private fun NextArrangement(ticket: LocalCrossSeedComparison.VerificationTicket,
                            review: (LocalCrossSeedComparison.VerificationTicket) -> Unit) {
    val next = ticket.next ?: return
    Text(tr("local_cross_seed_comparison.the_files_may_be_split_or_joined", "The files may be split or joined in another order."), style = MaterialTheme.typography.bodySmall)
    OutlinedButton({ review(next) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_cross_seed_comparison.review_another_file_order",
        "Review another file order")) }
}

@Composable
private fun ReviewedCrossSeedMappingCopy(
    ticket: LocalCrossSeedComparison.VerificationTicket,
    pairs: List<Pair<String, String>>,
    working: Boolean,
    authorized: () -> Boolean
) {
    var open by remember(ticket) { mutableStateOf(false) }
    var page by remember(ticket) { mutableIntStateOf(0) }
    OutlinedButton(onClick = {
        if (authorized()) {
            page = 0
            open = true
        }
    }, enabled = !working, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_cross_seed_comparison.review_mapping_text_for_copying",
        "Review mapping text for copying")) }

    if (open) {
        val pageSize = 4
        val start = page * pageSize
        val displayed = pairs.drop(start).take(pageSize)
        val report = displayed.joinToString("\n\n") { (source, candidate) -> "$source\n$candidate" }
        val clipboard = rememberInformationClipboard(ticket to start, sensitive = true) {
            open && page * pageSize == start && authorized()
        }
        ReviewableAlertDialog(
            onDismissRequest = { open = false },
            title = { Text(tr("local_cross_seed_comparison.proposed_file_mapping", "Proposed file mapping")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(tr("local_cross_seed_comparison.pairs_of",
                        "Pairs {start}–{start2} of {pairsCount}",
                        start + 1, start + displayed.size, pairs.size))
                    SelectableInformation(clipboard) { Text(report) }
                    if (pairs.size > pageSize) {
                        ResponsiveActionGroup(maxColumns = 2) { place ->
                            TextButton(onClick = { page-- }, enabled = page > 0, modifier = place) { Text(tr("local_cross_seed_comparison.previous_pairs",
                                "Previous pairs")) }
                            TextButton(onClick = { page++ }, enabled = start + pageSize < pairs.size, modifier = place) { Text(tr("local_cross_seed_comparison.next_pairs",
                                "Next pairs")) }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { clipboard.copy(report) }) { Text(tr("local_cross_seed_comparison.copy_displayed_mapping",
                "Copy displayed mapping")) } },
            dismissButton = { TextButton(onClick = { open = false }) { Text(tr("common.done", "Done")) } }
        )
    }
}

@Composable
private fun CrossSeedLayoutSummary(label: String, summary: LocalCrossSeedComparison.LayoutSummary) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleSmall)
        Text(tr("local_cross_seed_comparison.declared_entries_bytes_piece_length_bytes",
            "{fileCount} declared entries · {totalBytes} bytes · piece length {pieceLength} bytes",
            summary.fileCount, summary.totalBytes, summary.pieceLength),
            style = MaterialTheme.typography.bodySmall)
        Text(if (summary.privateTorrent) tr("common.private_torrent", "Private torrent") else tr("local_cross_seed_comparison.public_torrent", "Public torrent"),
            style = MaterialTheme.typography.bodySmall)
        for (row in summary.rows) {
            Text(row.path, style = MaterialTheme.typography.bodyMedium)
            Text(tr("local_cross_seed_comparison.offset_bytes_length_bytes_padding",
                "Offset {offset} bytes · length {rowLength} bytes{padding, select, yes { · padding} other {}}",
                row.offset, row.length, row.padding),
                style = MaterialTheme.typography.bodySmall)
        }
        if (summary.rows.size < summary.fileCount) {
            Text(tr("local_cross_seed_comparison.first_of_declared_entries_remaining_entries_are",
                "First {rowsCount} of {fileCount} declared entries; remaining entries are not shown.",
                summary.rows.size, summary.fileCount),
                style = MaterialTheme.typography.bodySmall)
        }
    }
}
