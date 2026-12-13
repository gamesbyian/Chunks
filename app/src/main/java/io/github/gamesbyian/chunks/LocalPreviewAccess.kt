package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import io.github.gamesbyian.chunks.engine.EngineLocalPreviewPort
import io.github.gamesbyian.chunks.engine.LocalPreviewReader
import io.github.gamesbyian.chunks.engine.LocalPreviewSource
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.inspection.FileMediaByteSource
import io.github.gamesbyian.chunks.privacy.TransferPrivacyPolicyStore
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale
import java.util.UUID

/**
 * F09.02: temporary read-only preview grants for one wanted file of a running Local transfer while it downloads.
 * Each read goes through [LocalPreviewReader], so the receiving app gets only bytes from pieces matching
 * the torrent, or a read error where data has not arrived. Grants expire, end with privacy protection, and are
 * revoked together; no path or raw descriptor leaves Chunks.
 */
internal object LocalPreviewAccess {
    const val TTL_MS = 10 * 60 * 1000L
    /** How long one read waits for the pieces under it before the receiving app sees a read error. */
    const val READ_WAIT_MS = 30_000L
    private const val MAX_GRANTS = 2
    private const val MAX_READERS = 2

    internal class Prepared(
        val engine: LocalTorrentEngine,
        val infoHash: String,
        val file: LocalTransferFile,
        val savePath: File,
        val revision: Int,
        val binding: LocalPreviewSource,
        val epoch: Any
    ) {
        var issued = false
        val name = file.path.substringAfterLast('/')
        val mime: String get() = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT))
            ?: "application/octet-stream"
    }

    internal class Grant(val source: Prepared, val expires: Long) { var readers = 0 }

    private val grants = LinkedHashMap<String, Grant>()
    private var activeReaders = 0
    @Volatile private var epoch = Any()

    private fun privacyAllows(context: Context, revision: Int) =
        revision == TransferPrivacyPolicyStore.revision && LocalPayloadAccess.available(context)

    /** Off main: only a wanted, unfinished file of a running transfer, with privacy protection off. */
    fun prepare(context: Context, engine: LocalTorrentEngine, infoHash: String, file: LocalTransferFile): Prepared? {
        val startEpoch = epoch
        val revision = TransferPrivacyPolicyStore.revision
        if (!privacyAllows(context, revision)) return null
        val source = engine.previewSource(infoHash, file.index) ?: return null
        if (source.file.doneBytes >= source.file.sizeBytes) return null
        if (source.file.path != file.path || source.file.sizeBytes != file.sizeBytes) return null
        val savePath = File(source.place).takeIf { it.isAbsolute }?.canonicalFile ?: return null
        val target = File(savePath, file.path).canonicalFile
        if (!target.path.startsWith(savePath.path + File.separator)) return null
        return Prepared(engine, infoHash, source.file, savePath, revision, source, startEpoch)
    }

    fun authority(context: Context) = context.packageName + ".local-preview"

    @Synchronized
    fun issue(context: Context, prepared: Prepared): Uri? {
        if (prepared.issued || prepared.epoch !== epoch) return null
        prepared.issued = true
        if (prepared.engine.fileCopyGeneration(prepared.infoHash) != prepared.binding.token ||
            !privacyAllows(context, prepared.revision)) return null
        val now = SystemClock.elapsedRealtime()
        grants.entries.removeAll { now >= it.value.expires }
        if (grants.size >= MAX_GRANTS) return null
        val token = UUID.randomUUID().toString()
        grants[token] = Grant(prepared, now + TTL_MS)
        return Uri.Builder().scheme("content").authority(authority(context)).appendPath(token).build()
    }

    private fun token(context: Context, uri: Uri): String? = uri.pathSegments.singleOrNull()?.takeIf {
        uri.scheme == "content" && uri.authority == authority(context) && uri.query == null &&
            uri.fragment == null && it.matches(Regex("[0-9a-f-]{36}"))
    }

    @Synchronized
    fun lookup(context: Context, uri: Uri): Grant? {
        val id = token(context, uri) ?: return null
        val grant = grants[id] ?: return null
        if (grant.source.engine.fileCopyGeneration(grant.source.infoHash) != grant.source.binding.token ||
            SystemClock.elapsedRealtime() >= grant.expires || !privacyAllows(context, grant.source.revision)) {
            grants.remove(id); return null
        }
        return grant
    }

    @Synchronized
    fun acquire(context: Context, uri: Uri): Grant? {
        val grant = lookup(context, uri) ?: return null
        if (activeReaders >= MAX_READERS) return null
        activeReaders++; grant.readers++
        return grant
    }

    @Synchronized
    fun release(grant: Grant) {
        if (grant.readers > 0) { grant.readers--; activeReaders-- }
    }

    fun revoke(context: Context, uri: Uri) {
        val id = token(context, uri) ?: return
        synchronized(this) { grants.remove(id) }
        try { context.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: RuntimeException) { }
    }

    fun revokeAll(context: Context) {
        val ids = synchronized(this) {
            epoch = Any()
            grants.keys.toList().also { grants.clear() }
        }
        ids.forEach { revoke(context, Uri.Builder().scheme("content").authority(authority(context)).appendPath(it).build()) }
    }

    fun reader(grant: Grant): LocalPreviewReader {
        val source = grant.source
        return LocalPreviewReader(EngineLocalPreviewPort(source.engine, source.infoHash, source.file.index, source.binding), { f ->
            val file = File(source.savePath, f.path).canonicalFile
            if (!file.path.startsWith(source.savePath.path + File.separator) || !file.isFile) null
            else FileMediaByteSource(file)
        })
    }

    fun chooser(uri: Uri, mime: String): Intent {
        val target = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
        target.clipData = ClipData.newRawUri("Preview", uri)
        target.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(target, "Preview with").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

/** Non-exported, per-URI grant provider for [LocalPreviewAccess]; read-only and seekable. */
class LocalPreviewProvider : ContentProvider() {
    override fun onCreate() = true

    private fun grant(uri: Uri): LocalPreviewAccess.Grant =
        LocalPreviewAccess.lookup(requireNotNull(context), uri) ?: throw FileNotFoundException("Preview access expired")

    override fun getType(uri: Uri): String = grant(uri).source.mime

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val source = grant(uri).source
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { when (it) {
                OpenableColumns.DISPLAY_NAME -> source.name
                OpenableColumns.SIZE -> source.file.sizeBytes
                else -> null
            } }.toTypedArray())
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Read-only preview access")
        val ctx = requireNotNull(context).applicationContext
        val grant = LocalPreviewAccess.acquire(ctx, uri)
            ?: throw FileNotFoundException("Preview access expired, unavailable or reader limit reached")
        val reader = LocalPreviewAccess.reader(grant)
        // A read may wait for pieces: each open file gets its own thread so it never blocks another reader.
        val thread = HandlerThread("Chunks preview reader").apply { start() }
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        fun release() {
            if (released.compareAndSet(false, true)) {
                try { reader.close() } finally { LocalPreviewAccess.release(grant); thread.quitSafely() }
            }
        }
        val callback = object : ProxyFileDescriptorCallback() {
            private fun checkCurrent() {
                if (released.get() || LocalPreviewAccess.lookup(ctx, uri) !== grant)
                    throw ErrnoException("Preview access revoked", OsConstants.EACCES)
            }
            override fun onGetSize(): Long { checkCurrent(); return grant.source.file.sizeBytes }
            override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                checkCurrent()
                if (offset < 0 || size < 0 || size > data.size) throw ErrnoException("Invalid read range", OsConstants.EINVAL)
                if (offset >= grant.source.file.sizeBytes || size == 0) return 0
                val count = minOf(size, LocalPreviewReader.MAX_READ_BYTES)
                return when (val read = reader.read(offset, count, LocalPreviewAccess.READ_WAIT_MS) {
                    released.get() || LocalPreviewAccess.lookup(ctx, uri) !== grant
                }) {
                    is LocalPreviewReader.Read.Bytes -> {
                        checkCurrent()
                        read.bytes.copyInto(data); read.bytes.size
                    }
                    // Not downloaded and verified yet, or no longer available: a read error, never unverified bytes.
                    is LocalPreviewReader.Read.Buffering -> throw ErrnoException("Not downloaded yet", OsConstants.EAGAIN)
                    is LocalPreviewReader.Read.Unavailable -> throw ErrnoException("Preview unavailable", OsConstants.EIO)
                }
            }
            override fun onRelease() { release() }
        }
        return try {
            val manager = ctx.getSystemService(StorageManager::class.java)
                ?: throw FileNotFoundException("Seekable access unavailable")
            manager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, Handler(thread.looper))
        } catch (_: Exception) {
            release()
            throw FileNotFoundException("Seekable preview access unavailable")
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException()
}
