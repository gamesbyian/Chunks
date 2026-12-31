package io.github.gamesbyian.chunks

import android.content.Context
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import io.github.gamesbyian.chunks.rpc.ExactRpcJson
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.exactWireInteger
import io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal
import io.github.gamesbyian.chunks.storage.SftpDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Readback
import io.github.gamesbyian.chunks.storage.sha256
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject
import io.github.gamesbyian.chunks.l10n.tr

/** One reviewed independent WebDAV copy from a current Local transfer. */
internal object LocalWebDavDelivery {
    private val fileName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,140}")

    /**
     * Local paths need not be safe URL components: a name with more than plain characters is never sent.
     * Only ordinary single names are eligible, and none that could read as part of an address.
     */
    private val ordinaryName = Regex("[\\p{L}\\p{N}\\[(_'][\\p{L}\\p{M}\\p{N}\\[\\](){} ._'&!+,;=@~$^-]*")
    internal fun localName(name: String): Boolean = fileName.matches(name) ||
        ordinaryName.matches(name) && name.toByteArray(Charsets.UTF_8).size <= 255 && !name.endsWith('.') && !name.endsWith(' ')

    class Source internal constructor(
        internal val engine: LocalTorrentEngine, internal val transfer: LocalTransferStatus,
        internal val root: File, internal val file: LibraryCopyFile, internal val proof: ByteArray?,
        internal val pieces: LocalLibraryPieceProof? = null,
        internal val inventory: List<LibraryCopyFile> = listOf(file)
    ) {
        val name = file.outputPath.substringAfterLast('/')
        val size get() = file.sizeBytes
        val canIncludeName get() = fileName.matches(name)

        fun destinationName(id: String, includeName: Boolean): String {
            require(id.matches(Regex("[a-f0-9]{32}")))
            return formatName(id, includeName)
        }

        fun destinationPattern(includeName: Boolean) = formatName(tr("local_web_dav_delivery.random_id", "[random ID]"), includeName)

        private fun formatName(id: String, includeName: Boolean): String {
            if (!includeName || !canIncludeName) return "copy-$id.bin"
            val suffix = name.substringAfterLast('.', "").take(24)
            return name.substringBeforeLast('.').take(112) + "-" + id +
                if (suffix.isEmpty()) "" else ".$suffix"
        }
        private val identity = transfer.verifiedV2Identity?.encode() ?: transfer.infoHash
        val memberPath = if (root == File(transfer.savePath)) file.outputPath else root.name + "/" + file.outputPath
        internal val scope = sha256((identity + "\u0000" + memberPath).toByteArray())
    }

    fun reviewSource(engine: LocalTorrentEngine, previous: LocalTransferStatus): Source? =
        reviewSources(engine, previous).singleOrNull()?.takeIf { it.memberPath == it.name }

    /** The most wanted files offered one at a time. A larger download can still be delivered whole. */
    internal const val MAX_ROSTER = 1_000

    /** Folders inside the torrent's own folder are allowed; every segment must be an ordinary name. */
    internal fun localPath(path: String): Boolean = path.split('/').let { it.size <= 16 && it.all(::localName) }

    /** Bind the entire wanted inventory before choosing one member. */
    fun reviewSources(engine: LocalTorrentEngine, previous: LocalTransferStatus,
                      limit: Long = MAX_DAV_UPLOAD_BYTES.toLong()): List<Source> = runCatching {
        if (!engine.registrationCurrent(previous)) return emptyList()
        val current = engine.status(previous.infoHash)?.takeIf { ready(it, previous) } ?: return emptyList()
        val source = LocalLibraryCopySource.of(engine, current) ?: return emptyList()
        val root = source.sourceRoot
        val save = File(current.savePath)
        fun eligible(file: LibraryCopyFile) = localPath(file.outputPath) &&
            file.source == File(root, file.outputPath) && file.sizeBytes in 1..limit
        if (current.verifiedV2Identity != null) {
            val pieces = source.proof ?: return emptyList()
            if (pieces.identity != current.verifiedV2Identity || source.files.size !in 1..MAX_ROSTER ||
                !engine.registrationCurrent(current)) return emptyList()
            if (root == save) {
                if (engine.files(current.infoHash, 2)?.size != 1) return emptyList()
            } else if (!safeFolder(save, root)) return emptyList()
            return source.files.filter { eligible(it) && pieces.member(it.source) != null }.map {
                Source(engine, current, root, it, null, pieces, source.files)
            }
        }
        val definition = engine.exportTorrentFile(current.infoHash) ?: return emptyList()
        val proof = TorrentMetainfoReader.infoOnlyCopy(definition).bytes
        val definitionPreview = TorrentMetainfoReader.preview(proof)
        if (definitionPreview.infoHashV1 != current.infoHash || !engine.registrationCurrent(current)) return emptyList()
        if (root != save) {
            if (!safeFolder(save, root)) return emptyList()
            val layout = V1Layout.of(definitionPreview, root, source.files) ?: return emptyList()
            return source.files.filter { eligible(it) && layout.window(it) != null }.map {
                Source(engine, current, root, it, proof, inventory = source.files)
            }
        }
        val file = source.files.singleOrNull()?.takeIf(::eligible) ?: return emptyList()
        if (definitionPreview.files.isNotEmpty() || definitionPreview.name != file.outputPath ||
            definitionPreview.sizeBytes != file.sizeBytes) return emptyList()
        listOf(Source(engine, current, root, file, proof))
    }.getOrDefault(emptyList())

    /**
     * Where each completed wanted file lies in a v1 torrent. Offsets include every preceding byte, padding and skipped
     * files too. A piece at either end of a file can also hold bytes of its neighbours: those are read only to check
     * that piece's hash and are never sent. A file whose neighbour there was skipped cannot be proven, so it has no window.
     */
    internal class V1Layout private constructor(private val preview: TorrentMetainfoPreview,
                                                private val offsets: LongArray, private val present: Array<LibraryCopyFile?>) {
        /** Bytes of a neighbour, or of padding when [file] is null. */
        data class Part(val file: LibraryCopyFile?, val offset: Long, val length: Long)
        data class Window(val firstPiece: Int, val before: List<Part>, val after: List<Part>)
        private val index = present.indices.filter { present[it] != null }.associateBy { present[it]!! }

        fun window(file: LibraryCopyFile): Window? {
            val at = index[file] ?: return null
            val start = offsets[at]
            val end = start + file.sizeBytes
            if (file.sizeBytes <= 0) return null
            val first = start / preview.pieceLength
            val last = (end - 1) / preview.pieceLength
            val before = parts(first * preview.pieceLength, start) ?: return null
            val after = parts(end, minOf((last + 1) * preview.pieceLength, preview.sizeBytes)) ?: return null
            return if (first > Int.MAX_VALUE) null else Window(first.toInt(), before, after)
        }

        private fun parts(from: Long, to: Long): List<Part>? {
            if (from == to) return emptyList()
            // The last file that starts at or before [from], past any empty files at the same offset.
            var at = offsets.binarySearch(from).let { if (it >= 0) it else -it - 2 }
            while (at + 1 < offsets.size && offsets[at + 1] <= from) at++
            val found = ArrayList<Part>()
            var position = from
            while (position < to) {
                val declared = preview.files.getOrNull(at) ?: return null
                val length = minOf(offsets[at] + declared.sizeBytes, to) - position
                if (length > 0) {
                    val file = if (declared.padding) null else present[at] ?: return null
                    found += Part(file, position - offsets[at], length)
                    position += length
                }
                at++
            }
            return found
        }

        companion object {
            fun of(preview: TorrentMetainfoPreview, root: File, files: List<LibraryCopyFile>): V1Layout? {
                if (preview.name != root.name || files.size !in 1..MAX_ROSTER || preview.pieceLength <= 0 ||
                    files.map { it.outputPath.lowercase() }.distinct().size != files.size) return null
                val wanted = files.associateBy { root.name + "/" + it.outputPath }
                val present = arrayOfNulls<LibraryCopyFile>(preview.files.size)
                val offsets = LongArray(preview.files.size)
                var offset = 0L
                var matched = 0
                for ((at, declared) in preview.files.withIndex()) {
                    offsets[at] = offset
                    offset = Math.addExact(offset, declared.sizeBytes)
                    if (declared.padding) continue
                    val file = wanted[declared.path] ?: continue
                    if (file.sizeBytes != declared.sizeBytes || file.source != File(root, file.outputPath)) return null
                    present[at] = file
                    matched++
                }
                return V1Layout(preview, offsets, present).takeIf { matched == files.size && offset == preview.sizeBytes }
            }
        }
    }

    private fun safeFolder(save: File, root: File) = root.parentFile == save && localName(root.name) &&
        Files.isDirectory(save.toPath(), LinkOption.NOFOLLOW_LINKS) &&
        Files.isDirectory(root.toPath(), LinkOption.NOFOLLOW_LINKS)

    sealed interface Outcome {
        class Verified(val name: String) : Outcome
        class Comparison(val report: String) : Outcome
        class Held(val name: String) : Outcome
        class Refused(val message: String) : Outcome
    }

    sealed interface Progress {
        data class Submitted(val bytes: Long) : Progress
        data class ReadBack(val bytes: Long) : Progress
    }

    fun send(context: Context, source: Source, delivery: WebDavDelivery, place: WebDavDelivery.ReviewedPlace,
             includeName: Boolean, current: () -> Boolean, missingOnly: Boolean = false,
             progress: (Progress) -> Unit = {}): Outcome {
        val journal = LocalWebDavReceiptJournal(context)
        val prior = try { journal.findPending(source.scope, place.place.scope) } catch (_: Exception) {
            return Outcome.Refused(tr("local_web_dav_delivery.saved_delivery_receipts_could_not_be_read",
                "Saved delivery receipts could not be read."))
        }
        if (prior != null) return Outcome.Held(prior.name)
        if (source.size > MAX_DAV_UPLOAD_BYTES)
            return sendStreamed(journal, source, delivery, place, includeName, current, missingOnly, progress = progress)
        val captured = try { read(source, current) } catch (_: Exception) { null }
            ?: return Outcome.Refused(tr("local_web_dav_delivery.the_completed_source_could_not_be_verified",
                "The completed source could not be verified. Choose the transfer again."))
        return publish(journal, source, delivery, place, held(delivery, place, captured.captured), captured.sha256,
            includeName, current, missingOnly, progress = progress)
    }

    private fun held(delivery: WebDavDelivery, place: WebDavDelivery.ReviewedPlace, bytes: ByteArray):
        (String, (Long) -> Unit, () -> Boolean) -> String? =
        { name, progress, current -> delivery.create(place, name, bytes, progress, current) }

    /** A file too large to hold: verified once for its digest, then sent from a second pinned read of the same bytes. */
    private fun sendStreamed(journal: LocalWebDavReceiptJournal, source: Source, delivery: WebDavDelivery,
                             place: WebDavDelivery.ReviewedPlace, includeName: Boolean, current: () -> Boolean,
                             missingOnly: Boolean, progress: (Progress) -> Unit): Outcome {
        val refused = Outcome.Refused(tr("local_web_dav_delivery.the_completed_source_could_not_be_verified",
            "The completed source could not be verified. Choose the transfer again."))
        val digest = try { verifiedDigest(source, current) } catch (_: Exception) { null } ?: return refused
        var outcome: Outcome? = null
        try {
            LocalPinnedPayloadRead.withVerifiedStream(source.root, source.file.source, source.size, { !current() },
                source.pieces) { input, again ->
                if (again == digest) outcome = publish(journal, source, delivery, place,
                    { name, sent, allowed -> delivery.create(place, name, input, source.size, sent,
                        periodically(current, allowed)) },
                    digest, includeName, current, missingOnly, progress = progress)
            }
        } catch (_: Exception) {
            // A failure after publication keeps that publication's own result.
        }
        return outcome ?: refused
    }

    /** Permission is checked for every block; the full source check rebuilds proof, so at most every two seconds. */
    internal fun periodically(permitted: () -> Boolean, full: () -> Boolean): () -> Boolean {
        var checked: Long? = null
        return {
            val now = System.nanoTime()
            val last = checked
            if (!permitted()) false
            else if (last != null && now - last < 2_000_000_000L) true
            else full().also { if (it) checked = now }
        }
    }

    /** SHA-256 of the current file, only once its pieces match the torrent. Any size. */
    internal fun localDigest(source: Source, current: () -> Boolean): String? =
        if (source.size <= MAX_DAV_UPLOAD_BYTES) read(source, current)?.sha256 else verifiedDigest(source, current)

    /**
     * The completed file's bytes once they match the torrent, for as long as [use] runs: held when small, otherwise
     * read from one pinned descriptor. Null when they cannot be verified.
     */
    internal fun <T : Any> withContent(source: Source, current: () -> Boolean,
                                       use: (SftpDelivery.Content, digest: String) -> T?): T? {
        if (source.size <= MAX_DAV_UPLOAD_BYTES)
            return read(source, current)?.let { use(SftpDelivery.Content.of(it.captured), it.sha256) }
        if (!current() || !matches(source) || !source.engine.flushCompletedForLibraryRead(source.transfer.infoHash, 30_000L) ||
            !matches(source)) return null
        val v2 = source.transfer.verifiedV2Identity
        if (v2 != null && source.pieces?.identity != v2) return null
        return LocalPinnedPayloadRead.withPinnedContent(source.root, source.file.source, source.size, { !current() },
            source.pieces) { content, digest ->
            if ((v2 != null || v1PiecesMatch(source, SftpContentStream(content), current)) && current() && matches(source))
                use(content, digest)
            else null
        }
    }

    /** [current] for a long transfer of [source]: a small one repeats the full source check for every block. */
    internal fun whileUnchanged(source: Source, current: () -> Boolean): () -> Boolean {
        val full = { current() && matches(source) && current() }
        return if (source.size <= MAX_DAV_UPLOAD_BYTES) full else periodically(current, full)
    }

    private fun verifiedDigest(source: Source, current: () -> Boolean): String? {
        if (!current() || !matches(source) || !source.engine.flushCompletedForLibraryRead(source.transfer.infoHash, 30_000L) ||
            !matches(source)) return null
        val v2 = source.transfer.verifiedV2Identity
        if (v2 != null && source.pieces?.identity != v2) return null
        val digest = LocalPinnedPayloadRead.withVerifiedStream(source.root, source.file.source, source.size,
            { !current() }, source.pieces) { input, sha ->
            sha.takeIf { v2 != null || v1PiecesMatch(source, input, current) }
        }
        return digest?.takeIf { current() && matches(source) }
    }

    /** Only the verified GET supplies the PUT body. No fallback to a Local payload or server-side COPY. */
    fun relay(context: Context, source: Source, from: WebDavDelivery.ReviewedPlace,
              record: LocalWebDavReceiptJournal.Pending, to: WebDavDelivery.ReviewedPlace,
              checkpoint: (Long) -> Unit = {}, current: () -> Boolean): Outcome {
        val journal = LocalWebDavReceiptJournal(context)
        val refused = Outcome.Refused(tr("local_web_dav_delivery.check_the_source_receipt_and_choose_a",
            "Check the source receipt and choose a different empty destination for this job."))
        if (!to.place.relayDestination() || from.place.sameFolder(to.place) ||
            source.size != record.size || !current()) return refused
        fun active() = current() && matches(source) &&
            journal.hasVerifiedReceipt(source.scope, from.place.scope, record) && current()
        if (!active()) return refused
        if (journal.hasDelivery(source.scope, to.place.scope)) {
            // No further attempt can use what a cut-off copy to this folder left behind.
            WebDavRetrieval.relayStage(context, record, to.place.scope).delete()
            return refused
        }
        if (source.size > MAX_DAV_UPLOAD_BYTES)
            return relayStaged(context, journal, source, from, record, to, checkpoint, current, ::active)
        val bytes = WebDavRetrieval.relayBytes(context, source, from, record, to.place.scope, checkpoint) {
            current() && matches(source)
        } ?: return Outcome.Refused(tr("local_web_dav_delivery.the_saved_source_copy_could_not_be",
            "The saved source copy could not be verified. No upload was requested."))
        if (!active()) return refused
        return publish(journal, source, to.owner, to, held(to.owner, to, bytes), record.digest, false, ::active, true) {}
    }

    /** Too large to hold: the verified object waits in private cache and is sent from there, then removed. */
    @Synchronized private fun relayStaged(context: Context, journal: LocalWebDavReceiptJournal, source: Source,
                            from: WebDavDelivery.ReviewedPlace, record: LocalWebDavReceiptJournal.Pending,
                            to: WebDavDelivery.ReviewedPlace, checkpoint: (Long) -> Unit, current: () -> Boolean,
                            active: () -> Boolean): Outcome {
        val stage = WebDavRetrieval.relayStage(context, record, to.place.scope)
        // A partial read stays for the next attempt. Once complete it is sent or discarded now.
        if (!WebDavRetrieval.download(context, source, from, record, stage, checkpoint, current))
            return Outcome.Refused(tr("local_web_dav_delivery.the_saved_source_copy_could_not_be_2",
                "The saved source copy could not be verified, or there is not room for twice its size. No upload was requested."))
        return publishStaged(journal, source, to, stage, record.digest, current, active)
    }

    /** Sends a complete, already verified private file and always removes it. */
    internal fun publishStaged(journal: LocalWebDavReceiptJournal, source: Source, to: WebDavDelivery.ReviewedPlace,
                               stage: File, digest: String, permitted: () -> Boolean, active: () -> Boolean): Outcome = try {
        if (!active() || !to.place.relayDestination() || stage.length() != source.size)
            Outcome.Refused(tr("local_web_dav_delivery.check_the_source_receipt_and_choose_a",
                "Check the source receipt and choose a different empty destination for this job."))
        else stage.inputStream().use { input ->
            publish(journal, source, to.owner, to, { name, sent, allowed ->
                to.owner.create(to, name, input, source.size, sent, periodically(permitted, allowed))
            }, digest, false, active, true, readback = periodically(permitted, active)) {}
        }
    } finally { stage.delete() }

    internal fun publishVerifiedRelay(journal: LocalWebDavReceiptJournal, source: Source,
                                      to: WebDavDelivery.ReviewedPlace, bytes: ByteArray, digest: String,
                                      current: () -> Boolean): Outcome {
        if (!to.place.relayDestination() || bytes.size.toLong() != source.size || io.github.gamesbyian.chunks.storage.sha256(bytes) != digest)
            return Outcome.Refused(tr("local_web_dav_delivery.could_not_verify_the_received_copy", "Could not verify the received copy."))
        return publish(journal, source, to.owner, to, held(to.owner, to, bytes), digest, false, current, true) {}
    }

    /**
     * O118: one result for the transfer, once every wanted file has a receipt confirmed by reading it back from this
     * same place. A single member of a larger transfer is not a finished delivery and reports nothing.
     */
    internal fun recordDelivered(journal: LocalWebDavReceiptJournal, source: Source, place: String) {
        val whole = try {
            source.inventory.all { file ->
                file.sizeBytes == 0L || journal.verified(Source(source.engine, source.transfer, source.root, file, null).scope, place)
                    .any { it.size == file.sizeBytes }
            }
        } catch (_: Exception) { false }
        if (whole) recordSavedFiles(source.engine, source.transfer.infoHash,
            io.github.gamesbyian.chunks.model.TransferActionKind.DELIVER, 1, all = true)
    }

    private fun publish(journal: LocalWebDavReceiptJournal, source: Source, delivery: WebDavDelivery,
                        place: WebDavDelivery.ReviewedPlace, create: (String, (Long) -> Unit, () -> Boolean) -> String?,
                        digest: String, includeName: Boolean,
                        current: () -> Boolean, missingOnly: Boolean, readback: () -> Boolean = current,
                        progress: (Progress) -> Unit): Outcome =
        publishOnce(journal, source, delivery, place, create, digest, includeName, current, missingOnly, readback, progress).also {
            if (it is Outcome.Verified) recordDelivered(journal, source, place.place.scope)
        }

    private fun publishOnce(journal: LocalWebDavReceiptJournal, source: Source, delivery: WebDavDelivery,
                        place: WebDavDelivery.ReviewedPlace, create: (String, (Long) -> Unit, () -> Boolean) -> String?,
                        digest: String, includeName: Boolean,
                        current: () -> Boolean, missingOnly: Boolean, readback: () -> Boolean,
                        progress: (Progress) -> Unit): Outcome {
        fun ownSource() = current() && matches(source)
        if (!ownSource()) return Outcome.Refused(tr("local_web_dav_delivery.the_source_changed_before_delivery",
            "The source changed before delivery."))
        val id = UUID.randomUUID().toString().replace("-", "")
        val name = source.destinationName(id, includeName)
        val record = LocalWebDavReceiptJournal.Intent(source.scope, place.place.scope, name, source.size, digest)
        val handle = try { journal.tryBegin(id, record, missingOnly) } catch (_: LocalWebDavReceiptJournal.Full) {
            return Outcome.Refused(tr("local_web_dav_delivery.delivery_history_is_full_for_this_transfer",
                "Delivery history is full for this transfer and destination. No copy was sent. Choose another folder."))
        } catch (_: Exception) { null }
            ?: return Outcome.Refused(tr("local_web_dav_delivery.a_new_delivery_receipt_could_not_be",
                "A new delivery receipt could not be established. Review any earlier delivery first."))
        handle.use {
            return try {
                if (!ownSource()) {
                    it.append(LocalWebDavReceiptJournal.NOT_SENT)
                    return Outcome.Refused(tr("local_web_dav_delivery.delivery_permission_changed_before_submission",
                        "Delivery permission changed before submission."))
                }
                progress(Progress.Submitted(0))
                val tag = create(name, { n -> progress(Progress.Submitted(n)) }, ::ownSource)
                if (tag == null) Outcome.Held(name)
                else {
                    it.append(JSONObject().put("etag", tag).toString())
                    progress(Progress.ReadBack(0))
                    if (delivery.verify(place, name, source.size, digest, tag,
                            { n -> progress(Progress.ReadBack(n)) }, readback)) {
                        it.append(LocalWebDavReceiptJournal.CONFIRMED)
                        Outcome.Verified(name)
                    } else Outcome.Held(name)
                }
            } catch (_: Exception) { Outcome.Held(name) }
        }
    }

    fun checkPrior(context: Context, source: Source, delivery: WebDavDelivery, place: WebDavDelivery.ReviewedPlace,
                   expected: LocalWebDavReceiptJournal.Pending, current: () -> Boolean): Outcome {
        return try {
            val journal = LocalWebDavReceiptJournal(context)
            val prior = journal.findPending(source.scope, place.place.scope)
                ?: return Outcome.Refused(tr("local_web_dav_delivery.there_is_no_pending_receipt_for_this",
                    "There is no pending receipt for this transfer and destination."))
            if (prior != expected || !current()) return Outcome.Refused(tr("local_web_dav_delivery.pending_delivery_changed_review_the_saved_receipt",
                "Pending delivery changed. Review the saved receipt again."))
            if (!delivery.verify(place, prior.name, prior.size, prior.digest, prior.etag, current = current)) return Outcome.Held(prior.name)
            if (!current() || !journal.confirm(prior)) return Outcome.Held(prior.name)
            recordDelivered(journal, source, place.place.scope)
            Outcome.Verified(prior.name)
        } catch (_: Exception) { Outcome.Refused(tr("local_web_dav_delivery.the_saved_delivery_could_not_be_confirmed",
            "The saved delivery could not be confirmed.")) }
    }

    /** One read per displayed receipt. Never follow a mismatch with a different request. */
    fun recheck(context: Context, source: Source, delivery: WebDavDelivery, place: WebDavDelivery.ReviewedPlace,
                records: List<LocalWebDavReceiptJournal.Pending>, compareLocal: Boolean, current: () -> Boolean,
                documentDigest: String? = null): Outcome {
        val failure = Outcome.Refused(tr("local_web_dav_delivery.could_not_confirm_the_reviewed_history_no",
            "Could not confirm the reviewed history. No file was changed."))
        return try {
            val journal = LocalWebDavReceiptJournal(context)
            fun active() = current() && matches(source)
            if (!active() || records.isEmpty() || records.size > 5 || records.any { it.size != source.size }) return failure
            val local = if (compareLocal) {
                try { localDigest(source, current) } catch (_: Exception) { null }
                    ?: return Outcome.Refused(tr("local_web_dav_delivery.could_not_verify_the_local_file_no",
                        "Could not verify the Local file. No WebDAV copy was requested."))
            } else null
            val results = journal.compare(source.scope, place.place.scope, records, ::active) { record ->
                delivery.readback(place, record.name, record.size, record.digest, record.etag, current = current)
            } ?: return failure
            if (local != null) Outcome.Comparison(records.zip(results).joinToString("\n") { (record, result) ->
                comparisonLine(record, result, local, documentDigest)
            })
            else if (records.size == 1 && results.single() == Readback.MATCH) Outcome.Verified(records.single().name)
            else Outcome.Comparison(records.zip(results).joinToString("\n") { (record, result) ->
                record.name + " · " + result.description
            })
        } catch (_: Exception) { failure }
    }

    internal fun comparisonLine(record: LocalWebDavReceiptJournal.Pending, result: Readback, local: String,
                                documentDigest: String? = null): String {
        val localResult = if (record.digest == local) tr("local_web_dav_delivery.local_bytes_match_receipt", "Local bytes match receipt") else tr("local_web_dav_delivery.local_bytes_differ_from_receipt",
            "Local bytes differ from receipt")
        val document = when (documentDigest) {
            null -> ""
            record.digest -> tr("local_web_dav_delivery.selected_document_matches_receipt", "Selected document matches receipt · ")
            else -> tr("local_web_dav_delivery.selected_document_differs_from_receipt", "Selected document differs from receipt · ")
        }
        return "${record.name} · $localResult · ${document}WebDAV · ${result.description}"
    }

    private fun ready(status: LocalTransferStatus, expected: LocalTransferStatus): Boolean =
        !expected.identityUnresolved && !status.identityUnresolved && expected.nativeReviewToken.isNotBlank() && status.infoHash == expected.infoHash &&
            status.nativeReviewToken == expected.nativeReviewToken && status.savePath == expected.savePath &&
            status.verifiedV2Identity == expected.verifiedV2Identity &&
            status.metadataKnown && status.error == null && status.progressPpm == 1_000_000 &&
            status.state in setOf(LocalTransferState.FINISHED, LocalTransferState.SEEDING)

    internal fun matches(source: Source): Boolean {
        val latest = source.engine.status(source.transfer.infoHash) ?: return false
        if (!ready(latest, source.transfer) || !source.engine.registrationCurrent(latest)) return false
        val observed = LocalLibraryCopySource.of(source.engine, latest) ?: return false
        val save = File(latest.savePath)
        return observed.sourceRoot == source.root && observed.files == source.inventory &&
            source.file in observed.files && (source.root == save ||
                safeFolder(save, source.root) && (if (latest.verifiedV2Identity == null) source.proof != null
                    else observed.proof?.member(source.file.source) != null))
    }

    internal fun read(source: Source, current: () -> Boolean): LocalPinnedPayloadRead.Result? {
        // Larger files are never held in memory: they are streamed from their pinned descriptor.
        if (source.size > MAX_DAV_UPLOAD_BYTES || !current() || !matches(source) ||
            !source.engine.flushCompletedForLibraryRead(source.transfer.infoHash, 30_000L) || !matches(source)) return null
        val captured = LocalPinnedPayloadRead.read(source.root, source.file.source, source.size, source.size.toInt(),
            cancelled = { !current() })
        return captured.takeIf { verifyCapture(source, it, current) && current() && matches(source) }
    }

    internal fun verifyCapture(source: Source, captured: LocalPinnedPayloadRead.Result, current: () -> Boolean): Boolean {
        if (!current() || captured.captured.size.toLong() != source.size) return false
        if (source.transfer.verifiedV2Identity != null) {
            val pieces = source.pieces ?: return false
            if (pieces.identity != source.transfer.verifiedV2Identity) return false
            pieces.verify(source.file.source, source.size, captured.sha256, { !current() }) { offset, block, count ->
                captured.captured.copyInto(block, 0, offset.toInt(), offset.toInt() + count)
            }
            return current()
        }
        if (sha256(captured.captured) != captured.sha256) return false
        return v1PiecesMatch(source, captured.captured.inputStream(), current)
    }

    private fun v1PiecesMatch(source: Source, input: InputStream, current: () -> Boolean): Boolean {
        val proof = source.proof ?: return false
        val plan = TorrentMetainfoReader.v1PieceLayout(proof)
        val pieceHashes = plan.digests
        val preview = plan.preview
        if (preview.infoHashV1 != source.transfer.infoHash) return false
        val window = if (preview.files.isEmpty()) {
            if (source.memberPath != preview.name || source.size != preview.sizeBytes) return false
            V1Layout.Window(0, emptyList(), emptyList())
        } else V1Layout.of(preview, source.root, source.inventory)?.window(source.file) ?: return false
        val sha = MessageDigest.getInstance("SHA-1")
        var piece = window.firstPiece
        var filled = 0L
        fun check(): Boolean {
            if (piece < 0 || piece >= pieceHashes.size / 20) return false
            val same = MessageDigest.isEqual(sha.digest(), pieceHashes.copyOfRange(piece * 20, (piece + 1) * 20))
            piece++
            filled = 0
            return same
        }
        fun add(block: ByteArray, count: Int): Boolean {
            var at = 0
            while (at < count) {
                val next = minOf((count - at).toLong(), preview.pieceLength - filled).toInt()
                sha.update(block, at, next)
                at += next
                filled += next
                if (filled == preview.pieceLength && !check()) return false
            }
            return true
        }
        val block = ByteArray(64 * 1024)
        fun neighbours(parts: List<V1Layout.Part>): Boolean {
            for (part in parts) {
                var matches = true
                if (part.file == null) {
                    block.fill(0)
                    var left = part.length
                    while (left > 0 && matches) {
                        val count = minOf(left, block.size.toLong()).toInt()
                        matches = add(block, count)
                        left -= count
                    }
                } else LocalPinnedPayloadRead.readRange(source.root, part.file.source, part.file.sizeBytes, part.offset,
                    part.length, { !current() }) { bytes, count -> matches = matches && add(bytes, count) }
                if (!matches) return false
            }
            return true
        }
        if (!neighbours(window.before)) return false
        var left = source.size
        while (left > 0) {
            if (!current()) return false
            val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
            if (count <= 0 || !add(block, count)) return false
            left -= count
        }
        if (!neighbours(window.after)) return false
        // Only the torrent's last piece may be short.
        if (filled > 0 && (piece != pieceHashes.size / 20 - 1 || !check())) return false
        return current()
    }
}

/** Existing exclusive/fsynced app-private log. Recovery reads prior bytes and writes a separate observation. */
internal class LocalWebDavReceiptJournal(private val directory: Path) {
    constructor(context: Context) : this(
        context.applicationContext.filesDir.toPath().resolve("webdav-delivery-receipts")
    )

    data class Intent(val source: String, val place: String, val name: String, val size: Long, val digest: String)
    data class Pending(val id: String, val source: String, val place: String, val name: String, val size: Long,
        val digest: String, val etag: String?)

    class Full : IOException(tr("local_web_dav_delivery.no_room_to_reconcile_another_delivery", "No room to reconcile another delivery"))

    private data class History(val count: Int = 0, val pending: List<Pending> = emptyList(),
                               val verified: List<Pending> = emptyList())

    fun tryBegin(id: String, intent: Intent, missingOnly: Boolean = false): ExclusiveFsyncJournal? = synchronized(monitor) {
        val history = records(intent.source, intent.place)
        if (history.pending.singleOrNullChecked() != null || (missingOnly && history.verified.isNotEmpty())) return null
        // Lost replies need a separate observation after the intent. Reserve it before any PUT.
        if (history.count > MAX_RECEIPTS - 2) throw Full()
        val scope = scopeDirectory(intent.source, intent.place)
        ensureDirectory(directory)
        ensureDirectory(scope)
        val handle = ExclusiveFsyncJournal.create(scope, id)
        try {
            handle.append(JSONObject().put("v", 1).put("source", intent.source).put("place", intent.place)
                .put("name", intent.name).put("size", intent.size).put("sha256", intent.digest).toString())
            handle
        } catch (failure: Exception) {
            handle.close()
            throw failure
        }
    }

    fun findPending(source: String, place: String): Pending? = synchronized(monitor) {
        records(source, place).pending.singleOrNullChecked()
    }

    fun verified(source: String, place: String): List<Pending> = synchronized(monitor) {
        records(source, place).verified.sortedBy { it.name }
    }

    fun hasVerifiedReceipt(source: String, place: String, expected: Pending): Boolean = synchronized(monitor) {
        expected in records(source, place).verified
    }

    /** Check the original pending row and any missing-only constraint in one durable observation. */
    fun matchesDeliveryReview(source: String, place: String, expected: Pending?, missingOnly: Boolean): Boolean =
        synchronized(monitor) {
            val history = records(source, place)
            history.pending.singleOrNullChecked() == expected && (!missingOnly || history.verified.isEmpty())
        }

    data class Review(val pending: Pending?, val verified: List<Pending>)

    fun review(source: String, place: String): Review = synchronized(monitor) {
        val history = records(source, place)
        Review(history.pending.singleOrNullChecked(), history.verified.sortedBy { it.name })
    }

    fun hasDelivery(source: String, place: String): Boolean = synchronized(monitor) {
        val history = records(source, place)
        history.pending.singleOrNullChecked() != null || history.verified.isNotEmpty()
    }

    fun isVerifiedWithoutPending(receipt: Pending, source: String, place: String): Boolean = synchronized(monitor) {
        val history = records(source, place)
        receipt in history.verified && history.pending.singleOrNullChecked() == null
    }

    fun compare(source: String, place: String, selected: List<Pending>, current: () -> Boolean,
                read: (Pending) -> Readback): List<Readback>? {
        if (!current() || selected.size !in 1..5 || selected.distinctBy { it.id }.size != selected.size) return null
        if (!synchronized(monitor) { records(source, place).verified.containsAll(selected) }) return null
        val results = mutableListOf<Readback>()
        for (row in selected) {
            if (!current()) return null
            val result = try { read(row) } catch (_: IOException) { Readback.UNKNOWN }
            results += result
            // A denied or inconclusive request cannot authorize more contact.
            if (result == Readback.DENIED || result == Readback.UNKNOWN) break
        }
        if (!current()) return null
        return results + List(selected.size - results.size) { Readback.NOT_CHECKED }
    }

    // Both inline confirmations and separate recovery observations refer to the original intent.
    private fun records(source: String, place: String): History {
        if (Files.notExists(directory, LinkOption.NOFOLLOW_LINKS)) return History()
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw IOException(tr("local_web_dav_delivery.delivery_receipt_directory_unavailable",
            "Delivery receipt directory unavailable"))
        val scope = scopeDirectory(source, place)
        if (Files.notExists(scope, LinkOption.NOFOLLOW_LINKS)) return History()
        if (!Files.isDirectory(scope, LinkOption.NOFOLLOW_LINKS)) throw IOException(tr("local_web_dav_delivery.scoped_receipt_directory_unavailable",
            "Scoped receipt directory unavailable"))
        val entries = Files.newDirectoryStream(scope, "*.log").use { files ->
            files.asSequence().take(MAX_READABLE + 1).map(::read).toList()
        }
        if (entries.size > MAX_READABLE) throw IOException(tr("local_web_dav_delivery.too_many_delivery_records_to_reconcile",
            "Too many delivery records to reconcile"))
        val completed = entries.mapNotNull { it.verifiedId }.toSet()
        val records = entries.mapNotNull { it.pending }
        if (records.any { it.source != source || it.place != place }) throw IOException(tr("local_web_dav_delivery.delivery_receipt_scope_mismatch",
            "Delivery receipt scope mismatch"))
        val (pending, verified) = records.partition { it.id !in completed }
        return History(entries.size, pending, verified)
    }

    fun confirm(prior: Pending): Boolean = synchronized(monitor) {
        val history = records(prior.source, prior.place)
        if (history.pending.singleOrNullChecked() != prior || history.count >= MAX_READABLE) return false
        val id = UUID.randomUUID().toString().replace("-", "")
        ExclusiveFsyncJournal.create(scopeDirectory(prior.source, prior.place), id).use {
            it.append(JSONObject().put("v", 1).put("verified", prior.id).toString())
        }
        true
    }

    private fun scopeDirectory(source: String, place: String): Path {
        require(DIGEST.matches(source) && DIGEST.matches(place))
        return directory.resolve(sha256("$source\u0000$place".toByteArray()))
    }

    private fun ensureDirectory(path: Path) {
        try { Files.createDirectory(path) } catch (_: FileAlreadyExistsException) { }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) throw IOException(tr("local_web_dav_delivery.delivery_receipt_directory_unavailable",
            "Delivery receipt directory unavailable"))
        FileChannel.open(path.parent, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.force(true) }
    }

    private data class Entry(val pending: Pending? = null, val verifiedId: String? = null)

    private fun read(file: Path): Entry {
        val id = file.fileName.toString().removeSuffix(".log").takeIf(ID::matches)
            ?: throw IOException(tr("local_web_dav_delivery.unknown_delivery_receipt_name", "Unknown delivery receipt name"))
        val lines = ExclusiveFsyncJournal.readCompleteLines(file) ?: throw IOException(tr("local_web_dav_delivery.delivery_receipt_unreadable",
            "Delivery receipt unreadable"))
        val wire = lines.firstOrNull()?.let(ExactRpcJson::objectBody) ?: throw IOException(tr("local_web_dav_delivery.delivery_receipt_incomplete",
            "Delivery receipt incomplete"))
        require(exactWireInteger(wire.opt("v")) == 1L)
        if (wire.has("verified")) {
            require(lines.size == 1 && wire.length() == 2)
            val prior = wire.opt("verified") as? String ?: throw IOException(tr("local_web_dav_delivery.unknown_delivery_observation",
                "Unknown delivery observation"))
            require(ID.matches(prior))
            return Entry(verifiedId = prior)
        }
        require(wire.length() == 6 && lines.size in 1..3)
        val source = wire.getString("source").takeIf(DIGEST::matches) ?: throw IOException(tr("local_web_dav_delivery.missing_delivery_source",
            "Missing delivery source"))
        val place = wire.getString("place").takeIf(DIGEST::matches) ?: throw IOException(tr("local_web_dav_delivery.missing_delivery_destination",
            "Missing delivery destination"))
        val name = wire.getString("name").takeIf(OBJECT::matches) ?: throw IOException(tr("local_web_dav_delivery.invalid_delivery_object_name",
            "Invalid delivery object name"))
        val size = exactWireInteger(wire.opt("size"))?.takeIf { it in 1..MAX_DAV_STREAM_BYTES }
            ?: throw IOException(tr("local_web_dav_delivery.invalid_delivery_object_size", "Invalid delivery object size"))
        val digest = wire.getString("sha256").takeIf(DIGEST::matches) ?: throw IOException(tr("local_web_dav_delivery.missing_delivery_digest",
            "Missing delivery digest"))
        if (lines.size == 2 && lines.last() == NOT_SENT) return Entry(verifiedId = id)
        val tag = lines.getOrNull(1)?.let {
            val ack = ExactRpcJson.objectBody(it)
            require(ack.length() == 1)
            WebDavDelivery.strongEtag(ack.opt("etag") as? String) ?: throw IOException(tr("local_web_dav_delivery.invalid_delivery_validator",
                "Invalid delivery validator"))
        }
        val record = Pending(id, source, place, name, size, digest, tag)
        if (lines.size == 3) {
            require(lines.last() == CONFIRMED)
            return Entry(record, verifiedId = id)
        }
        return Entry(record)
    }

    private fun <T> List<T>.singleOrNullChecked(): T? {
        if (size > 1) throw IOException(tr("local_web_dav_delivery.conflicting_delivery_receipts_need_review",
            "Conflicting delivery receipts need review"))
        return singleOrNull()
    }

    companion object {
        const val CONFIRMED = "{\"verified\":true}"
        const val NOT_SENT = "{\"submitted\":false}"
        private const val MAX_RECEIPTS = 512
        // Older builds could dispatch after reading 512 closed records. Allow that intent and its recovery.
        private const val MAX_READABLE = MAX_RECEIPTS + 2
        private val monitor = Any()
        private val ID = Regex("[0-9a-f]{32}")
        private val DIGEST = Regex("[0-9a-f]{64}")
        private val OBJECT = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,180}")
    }
}
