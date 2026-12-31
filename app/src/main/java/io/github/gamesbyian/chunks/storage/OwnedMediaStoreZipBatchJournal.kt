package io.github.gamesbyian.chunks.storage

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import java.io.Closeable
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.Message
import io.github.gamesbyian.chunks.l10n.message
import io.github.gamesbyian.chunks.l10n.tr

/**
 * App-private, fsynced read-only recovery manifest for several independently published flat files.
 * This log is NEVER provider write/delete/retry authority. A crash after an
 * exact-row publication but before the corresponding batch ROW record leaves
 * the batch UNCERTAIN, not falsely complete. Per-file own-row logs remain.
 */
internal class OwnedMediaStoreZipBatchJournal private constructor(
    val id: String,
    private val count: Int,
    private val kind: Kind,
    private val log: ExclusiveFsyncJournal
) : Closeable {
    /** Preserve the original ZIP journal bytes and storage location. */
    enum class Kind(val version: String, val directory: String, private val labelMessage: Message) {
        ZIP("CHUNKS_ZIP_BATCH1", "owned-mediastore-zip-batches", Message { "ZIP" }),
        LIBRARY("CHUNKS_LIBRARY_BATCH1", "owned-mediastore-library-batches", message("storage.owned_media_store_zip_batch_journal.library_copy",
            "library copy"));
        val label: String get() = labelMessage.text
    }
    companion object {
        private const val MAX_HISTORY = 512
        const val MAX_FILES = 200
        private val ID = Regex("[0-9a-f]{32}")
        // "|" and tabs cannot be in a name that Downloads keeps.
        private fun validName(name: String): Boolean = OwnedMediaStoreDocumentPublication.zipMemberMime(name) != null

        fun begin(context: Context, names: List<String>, kind: Kind = Kind.ZIP): OwnedMediaStoreZipBatchJournal {
            require(names.size in 2..MAX_FILES && names.all { validName(it) } &&
                names.distinct().size == names.size)
            val dir = root(context, kind)
            try { Files.createDirectory(dir) }
            catch (_: FileAlreadyExistsException) { }
            check(Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
            FileChannel.open(context.filesDir.toPath(), StandardOpenOption.READ)
                .use { it.force(true) }
            repeat(16) {
                val id = UUID.randomUUID().toString().replace("-", "")
                val log = try { ExclusiveFsyncJournal.create(dir, id) }
                    catch (_: FileAlreadyExistsException) { return@repeat }
                try {
                    log.append(kind.version + "\tINTENT\t" + id + "\t" + names.size +
                        "\t" + names.joinToString("|"))
                    return OwnedMediaStoreZipBatchJournal(id, names.size, kind, log)
                } catch (error: Exception) {
                    log.close()
                    throw IOException(tr("storage.owned_media_store_zip_batch_journal.unable_to_save_batch_intent",
                        "Unable to save batch intent"), error)
                }
            }
            throw IOException(tr("storage.owned_media_store_zip_batch_journal.unable_to_create_private_batch_journal",
                "Unable to create private batch journal"))
        }

        private fun root(context: Context, kind: Kind) = context.filesDir.toPath().resolve(kind.directory)
        data class Snapshot(val verified: Int, val expected: Int, val terminal: String?)

        private fun parse(id: String, lines: List<String>?, kind: Kind): Snapshot? {
            if (!ID.matches(id) || lines.isNullOrEmpty()) return null
            val first = lines.first().split('\t')
            if (first.size != 5 || first[0] != kind.version ||
                first[1] != "INTENT" || first[2] != id) return null
            val count = first[3].toIntOrNull()?.takeIf { it in 2..MAX_FILES } ?: return null
            val names = first[4].split('|')
            if (names.size != count || names.any { !validName(it) } ||
                names.distinct().size != count) return null
            var verified = 0
            var terminal: String? = null
            for (line in lines.drop(1)) {
                if (terminal != null) return null
                val parts = line.split('\t')
                if (parts.firstOrNull() != kind.version) return null
                when {
                    parts.size == 5 && parts[1] == "ROW" -> {
                        if (parts[2].toIntOrNull() != verified ||
                            !ID.matches(parts[3])) return null
                        val uri = try { android.net.Uri.parse(parts[4]) }
                            catch (_: Exception) { return null }
                        val root = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        val rowId = try { ContentUris.parseId(uri) }
                            catch (_: Exception) { return null }
                        if (rowId <= 0L || uri != ContentUris.withAppendedId(root, rowId))
                            return null
                        verified++
                        if (verified > count) return null
                    }
                    parts.size == 3 && parts[1] in setOf("STOP", "ISSUE") -> {
                        if (parts[2].toIntOrNull() != verified || verified >= count)
                            return null
                        terminal = parts[1]
                    }
                    parts.size == 2 && parts[1] == "END" && verified == count ->
                        terminal = "END"
                    else -> return null
                }
            }
            return Snapshot(verified, count, terminal)
        }

        /**
         * Nonblocking, bounded, no-follow read through ExclusiveFsyncJournal.
         * The completed operation may later be deliberately changed by a
         * user; never reinterpret that as an interrupted Save.
         */
        fun unfinishedDescriptions(context: Context, kind: Kind = Kind.ZIP): List<String> {
            val dir = root(context, kind)
            if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return emptyList()
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS))
                return listOf(tr("storage.owned_media_store_zip_batch_journal.earlier_batch_records_cannot_be_checked_safely",
                    "Earlier {kindLabel} batch records cannot be checked safely.",
                    kind.label))
            val files = dir.toFile().listFiles()
                ?: return listOf(tr("storage.owned_media_store_zip_batch_journal.earlier_batch_records_cannot_be_checked_safely",
                    "Earlier {kindLabel} batch records cannot be checked safely.",
                    kind.label))
            val excess = files.size > MAX_HISTORY ||
                files.any { !it.name.endsWith(".log") ||
                    !ID.matches(it.name.removeSuffix(".log")) }
            val descriptions = files.asSequence()
                .filter { it.name.endsWith(".log") && ID.matches(it.name.removeSuffix(".log")) }
                .sortedBy { it.name }.take(MAX_HISTORY).mapNotNull { f ->
                    val state = parse(f.name.removeSuffix(".log"),
                        ExclusiveFsyncJournal.readCompleteLines(f.toPath()), kind)
                        ?: return@mapNotNull tr("storage.owned_media_store_zip_batch_journal.an_earlier_batch_record_needs_manual_review",
                            "An earlier {kindLabel} batch record needs manual review.",
                            kind.label)
                    when (state.terminal) {
                        "END" -> null
                        "STOP" -> tr("storage.owned_media_store_zip_batch_journal.an_earlier_batch_was_stopped_after_of",
                            "An earlier {kindLabel} batch was stopped after {verified} of {expected} verified new files. Earlier " +
                            "copies were preserved.",
                            kind.label, state.verified, state.expected)
                        "ISSUE" -> tr("storage.owned_media_store_zip_batch_journal.a_batch_needs_review_after_of_confirmed",
                            "A {kindLabel} batch needs review after {verified} of {expected} confirmed files; another row may be " +
                            "pending.",
                            kind.label, state.verified, state.expected)
                        else -> tr("storage.owned_media_store_zip_batch_journal.an_interrupted_batch_needs_review_after_of",
                            "An interrupted {kindLabel} batch needs review after {verified} of {expected} confirmed files. No " +
                            "automatic action was taken.",
                            kind.label, state.verified, state.expected)
                    }
                }.toMutableList()
            if (excess) descriptions += tr("storage.owned_media_store_zip_batch_journal.some_batch_records_could_not_be_inspected",
                "Some {kindLabel} batch records could not be inspected safely.",
                kind.label)
            return descriptions
        }
    }

    enum class Settlement { FINISHED, STOPPED, STOP_UNCONFIRMED, ROW_UNCERTAIN, FINISH_UNCONFIRMED }

    data class Publication(
        val settlement: Settlement,
        val receipts: List<OwnedMediaStoreDocumentPublication.Receipt>
    )

    /** The adapters own source consent and per-row publication. This owner settles the shared durable batch. */
    fun publishReviewed(
        stop: () -> Boolean,
        beforeRow: (Int) -> Unit = {},
        onUncertain: (Exception) -> Unit = {},
        publish: (Int) -> OwnedMediaStoreDocumentPublication.Receipt
    ): Publication = use { journal ->
        val receipts = ArrayList<OwnedMediaStoreDocumentPublication.Receipt>(count)
        for (index in 0 until count) {
            if (stop()) {
                val recorded = runCatching { journal.stopped(index) }.isSuccess
                return@use Publication(if (recorded) Settlement.STOPPED else Settlement.STOP_UNCONFIRMED, receipts)
            }
            beforeRow(index)
            try {
                // Keep the independently verified row even if recording it in the batch fails.
                val receipt = publish(index)
                receipts += receipt
                journal.rowPublished(index, receipt)
            } catch (failure: Exception) {
                runCatching { journal.uncertain(index) }
                onUncertain(failure)
                return@use Publication(Settlement.ROW_UNCERTAIN, receipts)
            }
        }
        val recorded = runCatching { journal.finished() }.isSuccess
        Publication(if (recorded) Settlement.FINISHED else Settlement.FINISH_UNCONFIRMED, receipts)
    }

    private fun rowPublished(
        index: Int,
        receipt: OwnedMediaStoreDocumentPublication.Receipt
    ) {
        require(index in 0 until count && ID.matches(receipt.operationId))
        log.append(kind.version + "\tROW\t" + index + "\t" +
            receipt.operationId + "\t" + receipt.uri)
    }
    private fun stopped(index: Int) {
        require(index in 0 until count)
        log.append(kind.version + "\tSTOP\t" + index)
    }
    private fun uncertain(index: Int) {
        require(index in 0 until count)
        log.append(kind.version + "\tISSUE\t" + index)
    }
    private fun finished() = log.append(kind.version + "\tEND")
    override fun close() = log.close()
}
