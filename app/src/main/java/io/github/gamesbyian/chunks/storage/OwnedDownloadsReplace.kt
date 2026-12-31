package io.github.gamesbyian.chunks.storage

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.storage.OwnedReplacement.Item
import io.github.gamesbyian.chunks.storage.OwnedReplacement.Result
import io.github.gamesbyian.chunks.storage.OwnedReplacement.Review
import java.io.File

/** Only previously published, still owned primary MediaStore Downloads rows. No SAF or raw path write. */
internal object OwnedDownloadsReplace {
    private fun root(context: Context) = context.noBackupFilesDir.toPath().resolve("downloads-replacements")

    @Suppress("DEPRECATION")
    private fun publicCopy(name: String) = File(File(Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS), OwnedMediaStoreDocumentPublication.EXPORT_FOLDER), name)

    private fun uri(row: Long): Uri = ContentUris.withAppendedId(
        MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), row)

    private fun rowMatches(context: Context, file: Item): Boolean {
        val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.SIZE)
        return context.contentResolver.query(uri(file.row), columns, null, null, null)?.use { c ->
            c.count == 1 && c.moveToFirst() && columns.indices.none { c.isNull(it) } &&
                c.getLong(0) == file.row && c.getString(1) == context.packageName &&
                c.getString(2).trimEnd('/') == Environment.DIRECTORY_DOWNLOADS + "/" +
                    OwnedMediaStoreDocumentPublication.EXPORT_FOLDER && c.getString(3) == file.name &&
                c.getString(4) == file.mime && c.getInt(5) == 0 && c.getLong(6) == file.size
        } == true
    }

    private fun matchingStat(fd: ParcelFileDescriptor, item: Item): StructStat? {
        val stat = Os.fstat(fd.fileDescriptor)
        val path = Os.readlink("/proc/self/fd/${fd.fd}")
        return stat.takeIf {
            OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size == item.size &&
                stat.st_ino == item.inode && stat.st_dev == item.device && path.startsWith("/") &&
                path.endsWith("/${Environment.DIRECTORY_DOWNLOADS}/${OwnedMediaStoreDocumentPublication.EXPORT_FOLDER}/${item.name}")
        }
    }

    private fun same(fd: ParcelFileDescriptor, item: Item) = matchingStat(fd, item) != null

    private fun bytes(fd: ParcelFileDescriptor, item: Item): ByteArray {
        require(item.valid() && same(fd, item))
        val result = ByteArray(item.size.toInt())
        var offset = 0
        while (offset < result.size) {
            val n = Os.pread(fd.fileDescriptor, result, offset, result.size - offset, offset.toLong())
            check(n > 0)
            offset += n
        }
        check(same(fd, item))
        return result
    }

    private inline fun <T> readOwned(
        context: Context, item: Item, read: (ParcelFileDescriptor) -> T
    ): T {
        check(rowMatches(context, item))
        val content = requireNotNull(context.contentResolver.openFileDescriptor(uri(item.row), "r")).use(read)
        check(rowMatches(context, item))
        return content
    }

    private fun read(context: Context, item: Item): ByteArray = readOwned(context, item) { bytes(it, item) }

    private inline fun <T> readCheckedDigest(
        fd: ParcelFileDescriptor, item: Item, noinline cancelled: () -> Boolean,
        result: (String, StructStat) -> T
    ): T {
        require(item.valid() && same(fd, item))
        val observed = PinnedRegularFile.digest(fd.fileDescriptor, item.size, cancelled)
        return result(observed, checkNotNull(matchingStat(fd, item)))
    }

    private fun digest(fd: ParcelFileDescriptor, item: Item): String =
        readCheckedDigest(fd, item, { false }) { observed, _ -> observed }

    private fun readDigest(context: Context, item: Item): String = readOwned(context, item) { digest(it, item) }

    private inline fun <T> inspectOriginal(
        context: Context, key: String, saves: List<String>, noinline cancelled: () -> Boolean = { false },
        result: (Item, StructStat) -> T
    ): T {
        val e = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, key))
        require(e.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED &&
            e.expectedSize in 1L..OwnedReplacement.LIMIT.toLong() && OwnedReplacement.unused(root(context), key) &&
            OwnedMediaStoreCopyRemoval.attempts(context, key)?.isEmpty() == true)
        val original = (OwnedMediaStoreCopyRemoval.review(context, key, saves, cancelled)
            as OwnedMediaStoreCopyRemoval.Review.Ready).target
        val row = ContentUris.parseId(original.uri)
        require(original.uri == uri(row))
        return requireNotNull(context.contentResolver.openFileDescriptor(original.uri, "r")).use { fd ->
            val stat = Os.fstat(fd.fileDescriptor)
            val item = Item(key, original.name, e.mime, original.sizeBytes, original.sha256, row,
                stat.st_dev, stat.st_ino, original.dateModified)
            readCheckedDigest(fd, item, cancelled) { observed, confirmed ->
                check(observed == item.sha && rowMatches(context, item))
                result(item, confirmed)
            }
        }
    }

    /** No replacement or removal ticket escapes this independent allocation sample. */
    fun allocation(
        context: Context, evidence: OwnedMediaStorePublicationJournal.Evidence, saves: List<String>,
        cancelled: () -> Boolean = { false }
    ): io.github.gamesbyian.chunks.model.CleanupPhysicalObject? {
        val key = evidence.operationId
        if (cancelled() || evidence != OwnedMediaStorePublicationJournal.readEvidence(context, key)) return null
        return inspectOriginal(context, key, saves, cancelled) { checked, stat ->
            if (cancelled() || evidence != OwnedMediaStorePublicationJournal.readEvidence(context, key) ||
                !OwnedReplacement.unused(root(context), key) ||
                OwnedMediaStoreCopyRemoval.attempts(context, key)?.isEmpty() != true) return@inspectOriginal null
            io.github.gamesbyian.chunks.model.CleanupPhysicalObject(
                checked.device.toString(), checked.inode.toString(),
                io.github.gamesbyian.chunks.model.CleanupObjectKind.INDEPENDENT_LIBRARY_COPY,
                stat.reportedAllocatedBytes(),
                ownershipVerified = true, inventoryFresh = true, activeWriter = false,
                otherPhysicalReferences = 0, torrentReferences = emptySet())
        }
    }

    fun unclaimed(engine: LocalTorrentEngine, names: List<String>) = synchronized(engine) {
        engine.unclaimedPublishedCopies(names.map(::publicCopy))
    }

    fun review(context: Context, engine: LocalTorrentEngine, from: String, into: String, grow: Boolean = false): Review? = try {
        engine.completeSavePathInventory()?.let { saves ->
            val source = inspectOriginal(context, from, saves) { file, _ -> file }
            val target = inspectOriginal(context, into, saves) { file, _ -> file }
            val pair = Review(source, target, grow)
            pair.takeIf { it.valid() && synchronized(engine) { free(engine, it) } }
        }
    } catch (_: Exception) { null }

    private fun free(engine: LocalTorrentEngine, pair: Review) =
        engine.unclaimedPublishedCopies(listOf(publicCopy(pair.source.name), publicCopy(pair.target.name)))

    private class Writer(val context: Context, val source: Item, val target: Item, val fd: ParcelFileDescriptor) : OwnedReplacement.Pinned {
        override fun unchanged() = readDigest(context, source) == source.sha &&
            rowMatches(context, target) &&
            digest(fd, target) == target.sha &&
            readDigest(context, target) == target.sha
        override fun write(offset: Int, bytes: ByteArray, count: Int): Int {
            // A short positional write grows the file only by its actual progress.
            check(same(fd, target.copy(size = maxOf(target.size, offset.toLong()))))
            return Os.pwrite(fd.fileDescriptor, bytes, offset, count, offset.toLong())
        }
        override fun sync() {
            Os.fsync(fd.fileDescriptor)
            check(same(fd, target.copy(size = source.size)))
        }
        override fun close() = fd.close()
    }

    /** Serialize against explicit removal and freeze Local registrations until after readback. */
    fun replace(context: Context, engine: LocalTorrentEngine, pair: Review, current: () -> Boolean): Result =
        synchronized(OwnedMediaStoreCopyRemoval) {
            synchronized(engine) {
                val (source, target) = pair
                if (!current() || review(context, engine, source.operation, target.operation, pair.grow) != pair) return Result.BLOCKED
                OwnedReplacement.execute(root(context), pair, stage = { read(context, source) }, open = {
                    // Android MediaStore rw is non-truncating. Never request w, wt or rwt.
                    context.contentResolver.openFileDescriptor(uri(target.row), "rw")?.let { Writer(context, source, target, it) }
                }, allowed = { free(engine, pair) && current() }, readBack = {
                    readDigest(context, source) == source.sha &&
                        inspect(context, target.operation) == Result.MATCH
                })
            }
        }

    fun inspect(context: Context, operation: String): Result? =
        OwnedReplacement.inspect(root(context), operation, source = { intent ->
            val e = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, intent.sourceOperation))
            require(e.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED &&
                e.rowUri == uri(intent.sourceRow).toString() && e.expectedSize == intent.finalSize &&
                e.expectedSha256 == intent.newDigest)
            read(context, Item(intent.sourceOperation, e.requestedName, e.mime, e.expectedSize, e.expectedSha256,
                intent.sourceRow, requireNotNull(intent.sourceDevice), requireNotNull(intent.sourceInode), 0L))
        }) { intent ->
            val e = requireNotNull(OwnedMediaStorePublicationJournal.readEvidence(context, operation))
            require(e.phase == OwnedMediaStorePublicationJournal.Phase.VERIFIED_PUBLISHED &&
                e.rowUri == uri(intent.row).toString() && e.expectedSize == intent.size && e.expectedSha256 == intent.oldDigest)
            val observed = requireNotNull(context.contentResolver.openFileDescriptor(uri(intent.row), "r")).use {
                Os.fstat(it.fileDescriptor).st_size
            }
            require(observed in intent.size..intent.finalSize)
            val item = Item(operation, e.requestedName, e.mime, observed, e.expectedSha256, intent.row,
                intent.device, intent.inode, 0L)
            observed to readDigest(context, item)
        }
}
