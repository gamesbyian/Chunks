package io.github.gamesbyian.chunks

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.storage.RevocableFileDescriptor
import io.github.gamesbyian.chunks.storage.openableDocumentCursor
import java.io.FileNotFoundException

/**
 * Non-exported, per-URI grant provider. A proxy descriptor makes even an
 * already-open reader subject to expiry, explicit revocation and fresh
 * native/file identity checks. No pathname or direct raw FD leaves Chunks.
 */
class LocalPayloadProvider : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(uri: Uri): LocalPayloadAccess.Grant {
        val ctx = requireNotNull(context)
        val grant = LocalPayloadAccess.lookup(ctx, uri) ?: throw FileNotFoundException("File access expired or unavailable")
        if (!LocalPayloadAccess.current(ctx, uri, grant))
            throw FileNotFoundException("Reviewed file is no longer available")
        return grant
    }

    override fun getType(uri: Uri): String = resolve(uri).source.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val source = resolve(uri).source
        return openableDocumentCursor(projection, source.name, source.size)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only file access")
        val ctx = requireNotNull(context).applicationContext
        val grant = LocalPayloadAccess.acquire(ctx, uri)
            ?: throw FileNotFoundException("File access expired, unavailable or reader limit reached")
        if (grant.source is LocalPayloadAccess.Remote) return openRemote(ctx, uri, grant, grant.source)
        return RevocableFileDescriptor.open(ctx, grant.source.size, "Seekable file access unavailable",
            releaseGrant = { LocalPayloadAccess.release(grant) }, sourceUnavailable = "Reviewed file is unavailable") {
            val fd = LocalPayloadAccess.open(ctx, uri, grant) ?: throw FileNotFoundException()
            RevocableFileDescriptor.Reader(
                current = { LocalPayloadAccess.current(ctx, uri, grant, fd) },
                read = { offset, requested, data ->
                    var total = 0
                    while (total < requested) {
                        val count = Os.pread(fd, data, total, requested - total, offset + total)
                        if (count <= 0 || count > requested - total)
                            throw ErrnoException("Incomplete file read", OsConstants.EIO)
                        total += count
                    }
                    total
                },
                close = { Os.close(fd) },
                readCompleted = { if (it > 0) LocalPayloadAccess.renew(grant) })
        }
    }

    private fun openRemote(ctx: Context, uri: Uri, grant: LocalPayloadAccess.Grant,
                           source: LocalPayloadAccess.Remote): ParcelFileDescriptor =
        RevocableFileDescriptor.open(ctx, source.size, "Seekable file access unavailable",
            releaseGrant = { LocalPayloadAccess.release(grant) }, waitingReaderName = "Chunks remote file reader") { isOpen ->
            fun current() = LocalPayloadAccess.current(ctx, uri, grant)
            val reader = source.bytes { isOpen() && current() }
            check(reader.size == source.size)
            RevocableFileDescriptor.Reader(
                current = ::current,
                read = { offset, requested, data ->
                    // The exact piece verification belongs to this remote reader.
                    val bytes = try { reader.read(offset, requested) }
                        catch (_: Exception) { throw ErrnoException("Remote file read failed", OsConstants.EIO) }
                    if (bytes.size > requested) throw ErrnoException("Invalid remote file read length", OsConstants.EIO)
                    bytes.copyInto(data)
                    bytes.size
                },
                readCompleted = { LocalPayloadAccess.renew(grant) })
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
