package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.isBidiFormattingOrLineSeparator
import android.content.ActivityNotFoundException
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import io.github.gamesbyian.chunks.storage.PinnedRegularFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.io.File
import java.io.InputStream
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.engine.LocalFolderOwner
import java.io.FileDescriptor
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/** Content evidence for one physical file of an exact stopped registration. */
internal object LocalRenamedFileCheck {
    private const val MAX_LAYOUT_FILES = 256
    private const val MAX_SIBLINGS = 2

    internal data class PieceWindow(
        val index: Int, val path: String, val length: Long,
        val prefixLength: Long, val suffixLength: Long, val firstPiece: Int, val endPiece: Int,
        val siblings: List<SiblingSlice> = emptyList()
    ) {
        val spanLength get() = prefixLength + length + suffixLength
    }

    internal data class SiblingSlice(
        val index: Int, val path: String, val fileLength: Long, val fileOffset: Long,
        val length: Long, val windowOffset: Long
    )

    class Review internal constructor(
        internal val hash: String,
        private val source: LocalCrossSeedComparison.Source,
        internal val window: PieceWindow,
        internal val multiFile: Boolean,
        internal val pieceLength: Int,
        internal val pieceHashes: ByteArray,
        internal val bep52: Pair<LocalLibraryPieceProof, File>? = null
    ) {
        internal fun current(port: LocalDetailsPort?): Boolean {
            val status = port?.status(hash) ?: return false
            if (!status.stopped || status.identityUnresolved || !source.current(status)) return false
            if (bep52 != null) {
                val proof = port.verifiedInfohashes(hash) ?: return false
                if (proof.nativeRegistration != status.nativeReviewToken || proof.identity != bep52.first.identity)
                    return false
            }
            val files = port.files(hash) ?: return false
            val file = files.singleOrNull { it.index == window.index } ?: return false
            if (!file.wanted || file.path != window.path || file.sizeBytes != window.length) return false
            return window.siblings.all { sibling ->
                val live = files.singleOrNull { it.index == sibling.index }
                live != null && live.path == sibling.path && live.sizeBytes == sibling.fileLength
            }
        }

        internal fun message(result: Result): String = when {
            result == Result.MATCH && window.siblings.isNotEmpty() -> {
                val selection = if (window.siblings.size == 1) tr("local_renamed_file_review.both_selected_documents",
                    "both selected documents") else tr("local_renamed_file_review.all_selected_documents",
                    "all selected documents")
                tr("local_renamed_file_review.every_torrent_piece_covering_matches_using_the",
                    "Every torrent piece covering {path} matches using {selection}. The transfer still uses its current folder.",
                    window.path, selection)
            }
            result == Result.MATCH && multiFile ->
                tr("local_renamed_file_review.every_torrent_piece_covering_matches_the_selected",
                    "Every torrent piece covering {path} matches the selected file. The transfer still uses its current folder.",
                    window.path)
            result == Result.MISMATCH && window.siblings.isNotEmpty() ->
                tr("local_renamed_file_review.the_selected_documents_do_not_match_the",
                    "The selected documents do not match the torrent pieces for {path}.",
                    window.path)
            result == Result.UNAVAILABLE && window.siblings.size == 1 ->
                tr("local_renamed_file_review.both_selected_documents_must_be_different_readable",
                    "Both selected documents must be different readable files at their expected sizes.")
            result == Result.UNAVAILABLE && window.siblings.isNotEmpty() ->
                tr("local_renamed_file_review.select_different_readable_documents_at_their_expected",
                    "Select different readable documents at their expected sizes.")
            else -> result.message
        }
    }

    enum class Result(private val messageMessage: Message) {
        MATCH(message("local_renamed_file_review.all_torrent_pieces_match_the_selected_file",
            "All torrent pieces match the selected file. The transfer still points at its current folder.")),
        MISMATCH(message("local_renamed_file_review.the_selected_files_bytes_do_not_match",
            "The selected file’s bytes do not match this torrent.")),
        CHANGED(message("local_renamed_file_review.the_stopped_transfer_changed_open_the_current",
            "The stopped transfer changed. Open the current transfer and check again.")),
        UNAVAILABLE(message("local_renamed_file_review.the_selected_file_could_not_be_read",
            "The selected file could not be read safely at the expected size.")),
        CANCELLED(message("local_renamed_file_review.file_check_cancelled", "File check cancelled."));
        val message: String get() = messageMessage.text
    }

    fun capture(port: LocalDetailsPort?, hash: String, withSibling: Boolean = false,
                owner: LocalFolderOwner? = null): List<Review>? {
        return try {
            val status = port?.status(hash)?.takeIf { it.stopped } ?: return null
            val source = LocalCrossSeedComparison.Source.capture(hash, status) ?: return null
            if (status.identityUnresolved || owner != null && (owner.token != status.nativeReviewToken ||
                    owner.place != status.savePath || !LocalFileRenamePlan.matches(port, hash, owner))) return null
            val roster = port.files(hash)?.takeIf { it.size in 1..MAX_LAYOUT_FILES } ?: return null
            val original = port.declaredRelinkRoster(source.owner(), roster) ?: return null
            val identity = status.verifiedV2Identity
            if (identity != null) {
                if (withSibling) return emptyList()
                val root = File(status.savePath)
                val proof = LocalLibraryPieceProof.bind(port.comparisonMetainfo(hash) ?: return null,
                    identity, root, original) ?: return null
                // BEP 52 aligns physical files. Hybrid v1 virtual padding is
                // supplied by the verified definition, never another document.
                val choices = roster.mapIndexedNotNull { position, file ->
                    if (!file.wanted || file.sizeBytes !in 1..LocalPinnedPayloadRead.MAX_BYTES) return@mapIndexedNotNull null
                    val declared = File(root, original[position].path)
                    val member = proof.member(declared) ?: return null
                    val first = member.offset / proof.pieceLength
                    val end = first + (member.length - 1) / proof.pieceLength + 1
                    if (end > Int.MAX_VALUE) return null
                    val window = PieceWindow(file.index, file.path, member.length, 0, 0, first.toInt(), end.toInt())
                    Review(hash, source, window, roster.size > 1, proof.pieceLength.toInt(), byteArrayOf(), proof to declared)
                }
                if (choices.firstOrNull()?.current(port) == false) return null
                return choices
            }
            if (owner?.identity?.v2 != null) return null
            val definition = port.metainfo(hash) ?: return null
            val plan = TorrentMetainfoReader.v1PieceLayout(definition)
            val preview = plan.preview
            if (preview.infoHashV1 != hash || preview.fileCount !in 1..MAX_LAYOUT_FILES) return null
            val declared = members(preview).withIndex().filterNot { it.value.padding }
            if (original.size != declared.size || original.zip(declared).any { (file, member) ->
                    file.index != member.index || file.path != member.value.path ||
                        file.sizeBytes != member.value.sizeBytes
                }) return null
            val paths = roster.associate { it.index to it.path }
            val wanted = roster.filter { it.wanted }.mapTo(HashSet()) { it.index }
            val fresh = port.status(hash)
            if (fresh?.stopped != true || !source.current(fresh)) return null
            windows(preview, withSibling).filter { it.index in wanted }.map { window ->
                val effective = window.copy(path = paths.getValue(window.index),
                    siblings = window.siblings.map { it.copy(path = paths.getValue(it.index)) })
                Review(hash, source, effective, preview.files.isNotEmpty(), preview.pieceLength.toInt(),
                    plan.digests.copyOfRange(window.firstPiece * 20, window.endPiece * 20))
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
    }

    private fun members(preview: TorrentMetainfoPreview) = preview.files.ifEmpty {
        listOf(TorrentMetainfoFile(preview.name, preview.sizeBytes, padding = false))
    }

    internal fun windows(preview: TorrentMetainfoPreview, withSibling: Boolean = false): List<PieceWindow> {
        data class PhysicalFile(val index: Int, val path: String, val start: Long, val end: Long)
        var offset = 0L
        val physical = members(preview).mapIndexedNotNull { index, member ->
            val start = offset
            offset += member.sizeBytes
            if (member.padding || offset == start) null else PhysicalFile(index, member.path, start, offset)
        }
        val pieceLength = preview.pieceLength
        return physical.mapNotNull { file ->
            val pieceStart = file.start - file.start % pieceLength
            val pieceEnd = file.end + minOf(preview.sizeBytes - file.end,
                (pieceLength - file.end % pieceLength) % pieceLength)
            if (pieceEnd - pieceStart > LocalPinnedPayloadRead.MAX_BYTES) return@mapNotNull null
            // Every real file crossing either edge must be selected. Declared padding supplies zeros.
            val others = physical.asSequence().filter {
                it.index != file.index && it.start < pieceEnd && it.end > pieceStart
            }.take(MAX_SIBLINGS + 1).toList()
            if (others.isNotEmpty() != withSibling || others.size > MAX_SIBLINGS) return@mapNotNull null
            val slices = others.map { other ->
                val start = maxOf(pieceStart, other.start)
                val end = minOf(pieceEnd, other.end)
                SiblingSlice(other.index, other.path, other.end - other.start, start - other.start,
                    end - start, start - pieceStart)
            }
            PieceWindow(file.index, file.path, file.end - file.start,
                file.start - pieceStart, pieceEnd - file.end, (pieceStart / pieceLength).toInt(),
                ((pieceEnd - 1) / pieceLength + 1).toInt(), slices)
        }
    }

    fun check(resolver: ContentResolver, document: Uri, review: Review, currentPort: () -> LocalDetailsPort?,
              siblingDocuments: List<Uri> = emptyList(), expected: LocalPinnedReadIdentity? = null,
              expectedSiblings: List<LocalPinnedReadIdentity>? = null,
              matched: ((FileDescriptor, List<LocalPinnedReadIdentity>) -> Unit)? = null,
              cancelled: () -> Boolean = { false }): Result {
        if (cancelled()) return Result.CANCELLED
        val selections = listOf(document) + siblingDocuments
        if (siblingDocuments.size != review.window.siblings.size || selections.distinct().size != selections.size ||
            selections.any { it.scheme != ContentResolver.SCHEME_CONTENT }) return Result.UNAVAILABLE
        val opened = ArrayList<ParcelFileDescriptor>()
        return try {
            for (uri in selections) {
                if (!review.current(currentPort())) return Result.CHANGED
                if (cancelled()) return Result.CANCELLED
                val parcel = resolver.openFileDescriptor(uri, "r") ?: return Result.UNAVAILABLE
                opened += parcel
            }
            val first = opened.removeAt(0)
            ParcelFileDescriptor.AutoCloseInputStream(first).use { input ->
                if (expected != null && !expected.matches(Os.fstat(first.fileDescriptor))) return Result.CHANGED
                checkOpened(input, first.fileDescriptor, review, currentPort, opened.map { it.fileDescriptor },
                    expectedSiblings, matched, cancelled)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            if (cancelled()) Result.CANCELLED else Result.UNAVAILABLE
        } finally {
            opened.asReversed().forEach { runCatching { it.close() } }
        }
    }

    private fun checkOpened(input: InputStream, fd: FileDescriptor, review: Review,
                            currentPort: () -> LocalDetailsPort?, siblingFds: List<FileDescriptor>,
                            expectedSiblings: List<LocalPinnedReadIdentity>?,
                            matched: ((FileDescriptor, List<LocalPinnedReadIdentity>) -> Unit)?,
                            cancelled: () -> Boolean): Result {
        val window = review.window
        val pinned = pin(fd, window.length) ?: return Result.UNAVAILABLE
        val identities = mutableSetOf(pinned.dev to pinned.inode)
        val siblingPins = window.siblings.zip(siblingFds).map { (slice, siblingFd) ->
            val observed = pin(siblingFd, slice.fileLength) ?: return Result.UNAVAILABLE
            if (!identities.add(observed.dev to observed.inode)) return Result.UNAVAILABLE
            observed
        }
        if (expectedSiblings != null && expectedSiblings != siblingPins) return Result.CHANGED
        if (cancelled()) return Result.CANCELLED
        if (!review.current(currentPort())) return Result.CHANGED
        val buffer = ByteArray(64 * 1024)
        val sha256 = readRange(fd, 0, window.length, buffer, cancelled)?.toHexString()
            ?: return if (cancelled()) Result.CANCELLED else Result.UNAVAILABLE
        val verification = if (review.bep52 != null) {
            val (proof, declared) = review.bep52
            try {
                proof.verify(declared, window.length, sha256, cancelled) { offset, block, count ->
                    PinnedRegularFile.readExactly(fd, offset, block, 0, count)
                }
                LocalCrossSeedComparison.Verification.MATCH
            } catch (_: LocalLibraryPieceProof.PieceMismatch) {
                LocalCrossSeedComparison.Verification.MISMATCH
            }
        } else verify(input, window, review.pieceLength, review.pieceHashes, sha256, buffer, cancelled) { slice, pieces ->
            val siblingFd = siblingFds[window.siblings.indexOf(slice)]
            val first = readRange(siblingFd, slice.fileOffset, slice.length, buffer, cancelled)
            val second = if (first == null) null
                else readRange(siblingFd, slice.fileOffset, slice.length, buffer, cancelled, pieces)
            first != null && second != null && MessageDigest.isEqual(first, second)
        }
        if (cancelled()) return Result.CANCELLED
        if (!review.current(currentPort())) return Result.CHANGED
        if (!pinned.matches(Os.fstat(fd)) ||
            siblingFds.zip(siblingPins).any { (siblingFd, identity) -> !identity.matches(Os.fstat(siblingFd)) })
            return Result.UNAVAILABLE
        return when (verification) {
            LocalCrossSeedComparison.Verification.MATCH -> {
                matched?.invoke(fd, listOf(pinned) + siblingPins)
                if (cancelled()) Result.CANCELLED else Result.MATCH
            }
            LocalCrossSeedComparison.Verification.MISMATCH -> Result.MISMATCH
            else -> Result.UNAVAILABLE
        }
    }

    private fun pin(fd: FileDescriptor, length: Long): LocalPinnedReadIdentity? {
        val stat = Os.fstat(fd)
        return LocalPinnedReadIdentity.from(stat).takeIf { it.size == length && it.matches(stat) }
    }

    private fun readRange(fd: FileDescriptor, start: Long, length: Long, buffer: ByteArray,
                          cancelled: () -> Boolean, pieces: LocalCrossSeedComparison.PieceAccumulator? = null): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (offset < length) {
            if (cancelled()) return null
            val limit = minOf(buffer.size.toLong(), length - offset).toInt()
            val count = Os.pread(fd, buffer, 0, limit, start + offset)
            if (count !in 1..limit || pieces?.accept(buffer, count) == false) return null
            digest.update(buffer, 0, count)
            offset += count
        }
        return digest.digest()
    }

    internal fun verify(input: InputStream, window: PieceWindow, pieceLength: Int, pieceHashes: ByteArray,
                        sha256: String, buffer: ByteArray, cancelled: () -> Boolean): LocalCrossSeedComparison.Verification =
        verify(input, window, pieceLength, pieceHashes, sha256, buffer, cancelled) { _, _ -> false }

    internal fun verify(input: InputStream, window: PieceWindow, pieceLength: Int, pieceHashes: ByteArray,
                        sha256: String, buffer: ByteArray, cancelled: () -> Boolean,
                        consumeSibling: (SiblingSlice, LocalCrossSeedComparison.PieceAccumulator) -> Boolean
    ): LocalCrossSeedComparison.Verification {
        val pieces = LocalCrossSeedComparison.PieceAccumulator(window.spanLength, pieceLength, pieceHashes)
        fun edge(start: Long, length: Long): Boolean {
            fun zeros(count: Long) = LocalCrossSeedComparison.consumePadding(count, pieces, buffer, cancelled)
            val end = start + length
            var position = start
            for (slice in window.siblings) {
                if (slice.windowOffset !in start until end) continue
                if (slice.windowOffset < position || slice.length > end - slice.windowOffset ||
                    !zeros(slice.windowOffset - position) || !consumeSibling(slice, pieces)) return false
                position = slice.windowOffset + slice.length
            }
            return zeros(end - position)
        }
        val verified = edge(0, window.prefixLength) &&
            LocalCrossSeedComparison.consumeMember(input, window.length, sha256, pieces, buffer, cancelled) &&
            edge(window.prefixLength + window.length, window.suffixLength)
        return if (cancelled()) LocalCrossSeedComparison.Verification.CANCELLED
            else if (!verified) LocalCrossSeedComparison.Verification.UNAVAILABLE else pieces.finish()
    }
}

@Composable
internal fun LocalRenamedFileReview(infoHash: String,
    copyOwner: DetailCopyOwner? = null, owner: LocalFolderOwner? = null,
    engine: () -> LocalDetailsPort? = { LocalEngineHolder.current()?.let(::EngineLocalDetailsPort) }
) = key(infoHash, owner) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentEngine by rememberUpdatedState(engine)
    val currentCopyOwner by rememberUpdatedState(copyOwner)
    var review by remember { mutableStateOf<LocalRenamedFileCheck.Review?>(null) }
    var documents by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var pickerOpen by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf<List<LocalRenamedFileCheck.Review>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf<Job?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var receipt by remember(copyOwner?.generation) { mutableStateOf<Pair<Long, String>?>(null) }
    // A matching check offers an explicit in-place reattachment of those exact documents.
    var matched by remember { mutableStateOf<List<LocalFileReattachment.Offer>?>(null) }
    var confirmReattach by remember { mutableStateOf(false) }
    var copy by remember { mutableStateOf<FoundCopyProgress?>(null) }
    val fence = LocalMutationFence.revision
    val contract = remember {
        object : ActivityResultContracts.OpenDocument() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
    }
    val picker = rememberLauncherForActivityResult(contract) { uri ->
        pickerOpen = false
        val selected = review
        when {
            selected == null || uri == null -> {
                review = null
                documents = emptyList()
                busy = false
            }
            documents.size < selected.window.siblings.size -> documents = documents + uri
            else -> {
                val chosen = documents + uri
                review = null
                documents = emptyList()
                val sampledAt = fence.snapshot()
                checking = scope.launch {
                    try {
                        var offer: LocalFileReattachment.Offer? = null
                        val checked = withContext(Dispatchers.IO) {
                            val operation = currentCoroutineContext()
                            LocalRenamedFileCheck.check(context.contentResolver, chosen.first(),
                                selected, { currentEngine() }, chosen.drop(1), matched = { fd, pins ->
                                    offer = LocalFileReattachment.offer(selected, chosen, currentEngine(), fd, pins, cancelled = {
                                        !operation.isActive || !fence.isCurrent(sampledAt)
                                    })
                                }) { !operation.isActive }
                        }
                        message = selected.message(checked)
                        matched = if (checked == LocalRenamedFileCheck.Result.MATCH && fence.isCurrent(sampledAt))
                            offer?.let { listOf(it) } else null
                        val owner = currentCopyOwner
                        if (owner != null && owner.generation == copyOwner?.generation && owner.current() &&
                            fence.isCurrent(sampledAt)) {
                            receipt = renamedFileReceipt(selected.window, checked)?.let { sampledAt to it }
                        }
                    } finally {
                        checking = null
                        busy = false
                    }
                }
            }
        }
    }
    fun openPicker() {
        if (pickerOpen) return
        pickerOpen = true
        try {
            picker.launch(arrayOf("*/*"))
        } catch (_: ActivityNotFoundException) {
            pickerOpen = false
            review = null
            documents = emptyList()
            message = tr("local_renamed_file_review.no_file_picker_is_available", "No file picker is available.")
            busy = false
        }
    }
    fun select(file: LocalRenamedFileCheck.Review) {
        choices = emptyList()
        review = file
        openPicker()
    }
    fun reattach() {
        val approved = matched ?: return
        if (currentCopyOwner?.current?.invoke() == false) {
            confirmReattach = false
            matched = null
            message = LocalRenamedFileCheck.Result.CHANGED.message
            return
        }
        confirmReattach = false
        matched = null
        busy = true
        message = tr("local_renamed_file_review.reattaching_and_checking_selected_files", "Reattaching and checking selected files…")
        val sampledAt = fence.snapshot()
        // Once the switch starts, a cancelled screen cannot prove that the layout was not saved.
        // Stop copying applies only before it, while files from elsewhere are copied in.
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val total = approved.filter { it.copyIn }.sumOf { it.review.window.length }
        if (total > 0) copy = FoundCopyProgress(total, stop)
        scope.launch {
            try {
                message = if (!fence.isCurrent(sampledAt) || !fence.beginMutation())
                    tr("common.another_change_to_this_devices_transfers_is_2",
                        "Another change to this device's transfers is in progress. Nothing was changed.")
                else try {
                    withContext(Dispatchers.IO) {
                        val operation = currentCoroutineContext()
                        LocalFileReattachment.reattachAll(context.contentResolver, approved,
                            { currentEngine() }, copying = { count -> copy = copy?.let { it.copy(done = it.done + count) } },
                            switching = { copy = null }) { stop.get() || !operation.isActive }
                    }.message
                } finally { fence.settledMutation() }
            } finally {
                copy = null
                busy = false
            }
        }
    }
    fun begin(withSibling: Boolean) {
        busy = true
        message = null
        receipt = null
        matched = null
        scope.launch {
            val files = withContext(Dispatchers.IO) {
                LocalRenamedFileCheck.capture(currentEngine(), infoHash, withSibling, owner)
            }
            when {
                files == null -> {
                    message = tr("local_renamed_file_review.file_checks_need_a_stopped_transfer_its",
                        "File checks need a stopped transfer, its verified definition and exact file list.")
                    busy = false
                }
                files.isEmpty() -> {
                    message = if (withSibling) tr("local_renamed_file_review.no_wanted_file_can_be_checked_with",
                        "No wanted file can be checked with up to two sibling documents.")
                        else tr("local_renamed_file_review.no_wanted_file_can_be_checked_on",
                            "No wanted file can be checked on its own. A renamed file that shares pieces needs the other files too.")
                    busy = false
                }
                files.size == 1 && !files.single().multiFile -> select(files.single())
                else -> choices = files
            }
        }
    }
    Text(tr("local_renamed_file_review.for_a_match_chunks_looks_for_the",
        "For a match, Chunks looks for the selected file in this transfer’s folder. It can copy in a matching file from anywhere " +
        "else."))
    ResponsiveActionGroup(maxColumns = 2) { place ->
        OutlinedButton(onClick = { begin(false) }, enabled = !busy, modifier = place) {
            Text(tr("local_renamed_file_review.check_a_renamed_file", "Check a renamed file…"))
        }
        if (owner?.identity?.v2 == null) TextButton(onClick = { begin(true) }, enabled = !busy, modifier = place) {
            Text(tr("local_renamed_file_review.check_with_sibling_documents", "Check with sibling documents…"))
        }
    }
    if (owner != null && copyOwner != null && !busy && !confirmReattach) {
        LocalFolderReattachmentPanel(owner, copyOwner, engine)
        LocalSelectedFileSearchPanel(owner, copyOwner, engine, !fence.blockingState.value) {
            receipt = null
            message = null
            matched = it
            confirmReattach = true
        }
    }
    if (choices.isNotEmpty()) {
        val dismiss = {
            choices = emptyList()
            busy = false
        }
        ReviewableAlertDialog(onDismissRequest = dismiss, title = { Text(tr("local_renamed_file_review.which_file_was_renamed",
            "Which file was renamed?")) },
            text = {
                Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                    Text(if (choices.first().window.siblings.isEmpty())
                        tr("local_renamed_file_review.these_files_can_be_checked_without_reading",
                            "These files can be checked without reading other files in the transfer.")
                        else tr("local_renamed_file_review.choose_the_renamed_file_then_each_sibling",
                            "Choose the renamed file, then each sibling document needed to check its shared pieces."))
                    choices.forEach { file ->
                        TextButton(onClick = { select(file) }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(file.window.path)
                        }
                    }
                }
            }, confirmButton = {}, dismissButton = { TextButton(onClick = dismiss) { Text(tr("common.cancel", "Cancel")) } })
    }
    val remaining = review?.window?.siblings.orEmpty()
    val sibling = remaining.getOrNull(documents.size - 1)
    if (sibling != null && !pickerOpen) {
        val dismiss = {
            review = null
            documents = emptyList()
            busy = false
        }
        ReviewableAlertDialog(
            onDismissRequest = dismiss,
            title = { Text(if (remaining.size == 1) tr("local_renamed_file_review.choose_the_sibling_document",
                "Choose the sibling document")
                else tr("local_renamed_file_review.choose_sibling_document_of",
                    "Choose sibling document {documentsCount} of {remainingCount}",
                    documents.size, remaining.size)) },
            text = { Text(sibling.path) },
            confirmButton = {
                TextButton(onClick = ::openPicker, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_renamed_file_review.choose_file",
                    "Choose file…")) }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(tr("common.cancel", "Cancel")) } }
        )
    }
    checking?.let { job ->
        Text(tr("local_renamed_file_review.checking_selected_file", "Checking selected file…"))
        OutlinedButton(onClick = {
            job.cancel()
            message = LocalRenamedFileCheck.Result.CANCELLED.message
        }, enabled = job.isActive, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("local_renamed_file_review.cancel_file_check",
            "Cancel file check")) }
    }
    copy?.let { FoundCopyStatus(it) }
    message?.let {
        Text(it, style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag(RENAMED_FILE_MESSAGE_TAG))
    }
    matched?.let { offers ->
        val many = offers.size > 1
        if (!busy) OutlinedButton(onClick = { confirmReattach = true }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(if (many) tr("local_renamed_file_review.use_these_files_for_the_transfer", "Use these files for the transfer…") else tr("local_renamed_file_review.use_this_file_for_the_transfer",
                "Use this file for the transfer…"))
        }
        if (confirmReattach) ReviewableAlertDialog(
            onDismissRequest = { confirmReattach = false },
            title = { Text(if (many) tr("local_renamed_file_review.use_these_files", "Use these {offersCount} files?", offers.size) else if (offers.single().copyIn) tr("local_renamed_file_review.copy_in_and_use_this_file",
                "Copy in and use this file?") else tr("local_renamed_file_review.use_the_renamed_file",
                "Use the renamed file?")) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    for (offer in offers) Text(tr("local_renamed_file_review.current_file_copy_to_folder",
                        "Current file · {path}\n{copyIn, select, yes {Copy to · } other {Use · }}{relative}\nFolder · {root}",
                        offer.review.window.path, offer.copyIn, offer.relative, offer.place.root))
                    val copied = offers.filter { it.copyIn }.sumOf { it.review.window.length }
                    if (copied > 0) Text(tr("local_renamed_file_review.the_files_you_chose_from_other_folders",
                        "The files you chose from other folders are copied into this transfer's folder first, using {copied}. The " +
                        "originals stay where they are.",
                        Units.bytes(copied)))
                    Text(tr("local_renamed_file_review.no_file_is_moved_renamed_or_deleted",
                        "No file is moved, renamed or deleted. Files at the original names are left alone. Chunks applies the " +
                        "reviewed paths together and rechecks the stopped transfer. Start stays refused unless every mapped file " +
                        "verifies."))
                }
            },
            confirmButton = {
                TextButton(onClick = ::reattach, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (many) tr("local_renamed_file_review.use_these_files_2",
                    "Use these files") else tr("local_renamed_file_review.use_this_file",
                    "Use this file")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReattach = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.cancel",
                    "Cancel")) }
            }
        )
    }
    val display = receipt
    if (display != null && copyOwner != null && !fence.blockingState.value && fence.isCurrent(display.first)) {
        val clipboard = rememberInformationClipboard(copyOwner.generation to display, sensitive = true) {
            receipt === display && !busy && fence.isCurrent(display.first) && copyOwner.current()
        }
        SelectableInformation(clipboard) { Text(display.second, style = MaterialTheme.typography.bodySmall) }
        OutlinedButton(onClick = { clipboard.copy(display.second) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text(tr("local_renamed_file_review.copy_renamed_file_check", "Copy renamed file check"))
        }
    }
}

private data class FoundCopyProgress(val total: Long, val stop: java.util.concurrent.atomic.AtomicBoolean, val done: Long = 0)

@Composable
private fun FoundCopyStatus(copy: FoundCopyProgress) {
    Text(tr("local_renamed_file_review.copied_of", "Copied {done} of {total}", Units.bytes(copy.done), Units.bytes(copy.total)), style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { copy.stop.set(true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(tr("common.stop_copying",
        "Stop copying")) }
}

private fun renamedFileReceipt(window: LocalRenamedFileCheck.PieceWindow, checked: LocalRenamedFileCheck.Result): String? {
    val outcome = when (checked) {
        LocalRenamedFileCheck.Result.MATCH -> tr("local_renamed_file_review.matching_torrent_pieces", "Matching torrent pieces")
        LocalRenamedFileCheck.Result.MISMATCH -> tr("local_renamed_file_review.torrent_pieces_differ", "Torrent pieces differ")
        else -> return null
    }
    fun reviewedPath(value: String) = value.takeIf { text -> text.length <= 4096 && text.none {
        it.isISOControl() || it.isBidiFormattingOrLineSeparator() ||
            it == '\u061c' || it == '\u200e' || it == '\u200f'
    } } ?: tr("local_renamed_file_review.path_text_unavailable", "Path text unavailable")
    return buildList {
        add(tr("local_renamed_file_review.renamed_file_check", "Renamed-file check · {outcome}", outcome))
        add(tr("local_renamed_file_review.torrent_file", "Torrent file · {reviewedPath}", reviewedPath(window.path)))
        add(tr("local_renamed_file_review.expected_size_bytes", "Expected size · {windowLength} bytes", window.length))
        val first = window.firstPiece + 1
        val last = window.endPiece
        add(tr("local_renamed_file_review.piece_positions",
            "Piece positions · {detail}",
            if (first == last) first.toString() else "$first–$last"))
        window.siblings.forEach { add(tr("local_renamed_file_review.shared_piece_bytes_supplied_for",
            "Shared piece bytes supplied for · {reviewedPath}",
            reviewedPath(it.path))) }
    }.joinToString("\n")
}

internal const val RENAMED_FILE_MESSAGE_TAG = "local.renamedFile.message"
