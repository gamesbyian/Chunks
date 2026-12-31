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
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Non-exported, per-URI grant provider. A proxy descriptor makes even an
 * already-open reader subject to expiry, explicit revocation and fresh
 * native/file identity checks. No pathname or direct raw FD leaves Chunks.
 */
class LocalPayloadProvider : ContentProvider() {
    override fun onCreate() = true

    private fun resolve(uri: Uri): LocalPayloadAccess.Grant {
        val ctx = requireNotNull(context)
        val grant = LocalPayloadAccess.lookup(ctx, uri) ?: throw FileNotFoundException(tr("local_payload_provider.file_access_expired_or_unavailable",
            "File access expired or unavailable"))
        if (!LocalPayloadAccess.current(ctx, uri, grant))
            throw FileNotFoundException(tr("local_payload_provider.reviewed_file_is_no_longer_available",
                "Reviewed file is no longer available"))
        return grant
    }

    override fun getType(uri: Uri): String = resolve(uri).source.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val source = resolve(uri).source
        return openableDocumentCursor(projection, source.name, source.size)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException(tr("local_payload_provider.read_only_file_access", "Read-only file access"))
        val ctx = requireNotNull(context).applicationContext
        val grant = LocalPayloadAccess.acquire(ctx, uri)
            ?: throw FileNotFoundException(tr("local_payload_provider.file_access_expired_unavailable_or_reader_limit",
                "File access expired, unavailable or reader limit reached"))
        if (grant.source is LocalPayloadAccess.Remote) return openRemote(ctx, uri, grant, grant.source)
        return RevocableFileDescriptor.open(ctx, grant.source.size, tr("local_payload_provider.seekable_file_access_unavailable",
            "Seekable file access unavailable"),
            releaseGrant = { LocalPayloadAccess.release(grant) }, sourceUnavailable = tr("local_payload_provider.reviewed_file_is_unavailable",
                "Reviewed file is unavailable")) {
            val fd = LocalPayloadAccess.open(ctx, uri, grant) ?: throw FileNotFoundException()
            RevocableFileDescriptor.Reader(
                current = { LocalPayloadAccess.current(ctx, uri, grant, fd) },
                read = { offset, requested, data ->
                    var total = 0
                    while (total < requested) {
                        val count = Os.pread(fd, data, total, requested - total, offset + total)
                        if (count <= 0 || count > requested - total)
                            throw ErrnoException(tr("local_payload_provider.incomplete_file_read", "Incomplete file read"), OsConstants.EIO)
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
        RevocableFileDescriptor.open(ctx, source.size, tr("local_payload_provider.seekable_file_access_unavailable",
            "Seekable file access unavailable"),
            releaseGrant = { LocalPayloadAccess.release(grant) }, waitingReaderName = tr("local_payload_provider.chunks_remote_file_reader",
                "Chunks remote file reader")) { isOpen ->
            fun current() = LocalPayloadAccess.current(ctx, uri, grant)
            val reader = source.bytes { isOpen() && current() }
            check(reader.size == source.size)
            RevocableFileDescriptor.Reader(
                current = ::current,
                read = { offset, requested, data ->
                    // The exact piece verification belongs to this remote reader.
                    val bytes = try { reader.read(offset, requested) }
                        catch (_: Exception) { throw ErrnoException(tr("local_payload_provider.remote_file_read_failed",
                            "Remote file read failed"), OsConstants.EIO) }
                    if (bytes.size > requested) throw ErrnoException(tr("local_payload_provider.invalid_remote_file_read_length",
                        "Invalid remote file read length"), OsConstants.EIO)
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
