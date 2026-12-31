package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalBackingIdentity
import io.github.gamesbyian.chunks.engine.LocalFileRelink
import io.github.gamesbyian.chunks.engine.LocalPayloadCopy
import java.io.File
import java.io.FileDescriptor
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Turns a matching renamed-file check into a reviewed in-place reattachment
 * (TRANSFER-FILE-RECOVERY, Local per-file mapping admission).
 *
 * The selected Android document is bound to exactly one regular file inside the transfer's
 * own Place by device, inode and length. A matching document anywhere else proves content only, so
 * the offer is to copy it into a new folder of that Place first ([LocalFoundFileCopy]) and use the copy;
 * the original stays where it is. Immediately before dispatch the grant is reopened and the backing identity and
 * complete-piece comparison are repeated. The engine then commits the map without moving,
 * renaming or deleting any file, and its own stopped recheck decides verification.
 */
internal object LocalFileReattachment {
    sealed interface Outcome {
        val message: String
        data class Reattached(val path: String, val verified: Boolean, val progressPpm: Int?) : Outcome {
            override val message get() = if (verified)
                tr("local_file_reattachment.reattached_the_transfer_now_uses_and_every",
                    "Reattached. The transfer now uses {path} and every piece of it verified. It stays stopped until you Start it.",
                    path)
            else tr("local_file_reattachment.reattached_but_its_pieces_did_not_all",
                "Reattached {path}, but its pieces did not all verify. The transfer stays stopped; Start is refused until Recheck " +
                "files verifies it.",
                path)
        }
        class Group(val count: Int, val verified: Boolean) : Outcome {
            override val message get() = if (verified)
                tr("local_file_reattachment.reattached_all_mapped_files_verified_the_transfer",
                    "Reattached. All {count} mapped files verified. The transfer stays stopped until you Start it.",
                    count)
            else tr("local_file_reattachment.saved_paths_keep_the_transfer_stopped_and",
                "Saved {count} paths. Keep the transfer stopped and use Recheck files to verify the layout before Start.",
                count)
        }
        data class Refused(override val message: String) : Outcome
        data class Uncertain(override val message: String) : Outcome
    }

    private const val MAX_DEPTH = 8
    private const val MAX_ENTRIES = 20_000

    class Offer(val review: LocalRenamedFileCheck.Review, val documents: List<Uri>,
                val place: LocalReattachmentBackingProof.Place, val relative: String,
                val pins: List<LocalPinnedReadIdentity>,
                /** The document is outside the Place: [relative] does not exist yet and becomes a verified copy. */
                val copyIn: Boolean = false)

    /** While the checked descriptor is still open, resolve the exact name shown for approval. */
    fun offer(review: LocalRenamedFileCheck.Review, documents: List<Uri>, port: LocalDetailsPort?,
              fd: FileDescriptor, pins: List<LocalPinnedReadIdentity>,
              copyFolder: String = LocalFoundFileCopy.newFolder(), cancelled: () -> Boolean): Offer? {
        val row = port?.status(review.hash)?.takeIf { review.current(port) } ?: return null
        val place = LocalReattachmentBackingProof.Place.observe(File(row.savePath)) ?: return null
        val path = candidate(place, fd, review.window.length, cancelled)
        if (path == null) return LocalFoundFileCopy.target(place, copyFolder, review.window.path)?.takeIf {
            !cancelled() && pins.size == documents.size && pins.isNotEmpty() && review.current(port)
        }?.let { Offer(review, documents.toList(), place, it, pins.toList(), copyIn = true) }
        if (cancelled() || pins.size != documents.size || pins.isEmpty() ||
            LocalReattachmentBackingProof.observe(place, path, review.window.length, fd) != pins.first()) return null
        return Offer(review, documents.toList(), place, path, pins.toList())
    }

    fun reattach(
        resolver: ContentResolver, offer: Offer, port: () -> LocalDetailsPort?, cancelled: () -> Boolean = { false }
    ): Outcome = reattachAll(resolver, listOf(offer), port, cancelled = cancelled)

    /** An edge supplied by another selected document must be bound to that
     * exact file index, grant and pin in the same commit. */
    fun coversSiblings(offers: List<Offer>): Boolean {
        val byIndex = offers.associateBy { it.review.window.index }
        return byIndex.size == offers.size && offers.all { offer ->
            val siblings = offer.review.window.siblings
            offer.documents.size == siblings.size + 1 && offer.pins.size == offer.documents.size &&
                siblings.indices.all { i ->
                    val member = byIndex[siblings[i].index] ?: return false
                    member.documents.firstOrNull() == offer.documents[i + 1] &&
                        member.pins.firstOrNull() == offer.pins[i + 1]
                }
        }
    }

    /** One reviewed map, one native commit. Never apply a prefix if a later document changes. */
    fun reattachAll(resolver: ContentResolver, selection: List<Offer>, port: () -> LocalDetailsPort?,
                    copying: (Long) -> Unit = {}, switching: () -> Unit = {},
                    cancelled: () -> Boolean = { false }): Outcome {
        val offers = selection.toList()
        // An outcome that is not established keeps its copies: the saved layout may already use them.
        return LocalFoundFileCopy().use { copies -> reattachAll(resolver, offers, port, copies, copying, switching, cancelled)
            .also { if (it !is Outcome.Refused) copies.keep() } }
    }

    private fun reattachAll(resolver: ContentResolver, offers: List<Offer>, port: () -> LocalDetailsPort?,
                            copies: LocalFoundFileCopy, copying: (Long) -> Unit, switching: () -> Unit,
                            cancelled: () -> Boolean): Outcome {
        val changed = Outcome.Refused(LocalRenamedFileCheck.Result.CHANGED.message)
        if (offers.size !in 1..LocalSelectedFileSearch.MAX_FILES || cancelled()) return changed
        val hash = offers.first().review.hash
        val status = port()?.status(hash)?.takeIf { it.stopped } ?: return changed
        val paths = offers.associate { it.review.window.index to it.relative }
        if (paths.size != offers.size || paths.values.distinct().size != offers.size ||
            offers.any { it.review.hash != hash || it.documents.isEmpty() || it.pins.size != it.documents.size ||
                offers.size > 1 && it.review.window.path == it.relative } ||
            offers.size > 1 && !coversSiblings(offers) ||
            offers.distinctBy { it.pins.first().let { pin -> pin.dev to pin.inode } }.size != offers.size) return changed
        val expected = mutableMapOf<Int, LocalBackingIdentity>()
        val backing = mutableMapOf<Offer, LocalPinnedReadIdentity>()
        val needed = offers.filter { it.copyIn }.sumOf { it.review.window.length }
        if (needed > 0 && offers.first().place.root.usableSpace < needed + LocalPayloadCopy.SPACE_MARGIN_BYTES)
            return Outcome.Refused(tr("local_file_reattachment.there_is_not_enough_free_space_to",
                "There is not enough free space to copy these files into the transfer's folder. Nothing was changed."))
        try {
            for (offer in offers) {
                val review = offer.review
                val selected = offer.pins.first()
                if (cancelled() || !review.current(port()) ||
                    !offer.copyIn && !LocalReattachmentBackingProof.stillCurrent(offer.place, offer.relative, selected)) return changed
                val document = offer.documents.first()
                val checked = LocalRenamedFileCheck.check(resolver, document, review, port, offer.documents.drop(1),
                    expected = selected, expectedSiblings = offer.pins.drop(1), cancelled = cancelled)
                if (checked != LocalRenamedFileCheck.Result.MATCH) return Outcome.Refused(review.message(checked))
                val pin = if (offer.copyIn) copies.copy(resolver, document, selected, offer.place, offer.relative, copying, cancelled)
                    ?: return Outcome.Refused(if (cancelled()) tr("local_file_reattachment.copying_was_stopped_the_transfer_is_unchanged",
                        "Copying was stopped. The transfer is unchanged.")
                        else tr("local_file_reattachment.the_file_could_not_be_copied_into",
                            "The file could not be copied into the transfer's folder. The transfer is unchanged."))
                else resolver.openFileDescriptor(document, "r")?.use { parcel ->
                    LocalReattachmentBackingProof.observe(offer.place, offer.relative, review.window.length, parcel.fileDescriptor)
                }.takeIf { it == selected } ?: return changed
                backing[offer] = pin
                expected[review.window.index] = LocalBackingIdentity(pin.dev, pin.inode, pin.size)
            }
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (_: Exception) { return Outcome.Refused(tr("local_file_reattachment.could_not_reopen_every_selected_file_nothing",
            "Could not reopen every selected file. Nothing was reattached.")) }
        val engine = port() ?: return changed
        if (cancelled() || offers.any { !it.review.current(engine) } ||
            engine.status(hash)?.nativeReviewToken != status.nativeReviewToken) return changed
        switching()
        return when (val result = engine.relinkFiles(hash, status.nativeReviewToken, status.savePath, paths, expected) {
            !cancelled() && offers.all { LocalReattachmentBackingProof.stillCurrent(it.place, it.relative, backing.getValue(it)) }
        }) {
            is LocalFileRelink.Relinked -> if (offers.size == 1)
                Outcome.Reattached(offers.single().relative, result.verified, result.status?.progressPpm)
            else Outcome.Group(offers.size, result.verified)
            is LocalFileRelink.Refused -> Outcome.Refused(result.reason)
            is LocalFileRelink.Uncertain -> Outcome.Uncertain(result.reason)
        }
    }

    /**
     * The Place-relative path of the one regular file whose device and inode equal the opened
     * descriptor's, found by a bounded walk that never follows links. Null when absent, shared
     * (more than one link) or the walk exceeds its budget.
     */
    internal fun candidate(place: LocalReattachmentBackingProof.Place, fd: FileDescriptor, length: Long,
                           cancelled: () -> Boolean = { false }): String? {
        val selected = Os.fstat(fd)
        if (!OsConstants.S_ISREG(selected.st_mode) || selected.st_size != length || selected.st_nlink != 1L) return null
        var seen = 0
        var queue = listOf(place.root to "")
        for (depth in 0..MAX_DEPTH) {
            val next = ArrayList<Pair<File, String>>()
            for ((folder, prefix) in queue) {
                val names = folder.list() ?: continue
                for (name in names.sorted()) {
                    if (cancelled() || ++seen > MAX_ENTRIES) return null
                    val child = File(folder, name)
                    val stat = try { Os.lstat(child.path) } catch (_: Exception) { continue }
                    val path = if (prefix.isEmpty()) name else "$prefix/$name"
                    when {
                        OsConstants.S_ISREG(stat.st_mode) && stat.st_dev == selected.st_dev &&
                            stat.st_ino == selected.st_ino -> return path.takeIf { place.current() }
                        OsConstants.S_ISDIR(stat.st_mode) && depth < MAX_DEPTH -> next += child to path
                    }
                }
            }
            queue = next
        }
        return null
    }
}
