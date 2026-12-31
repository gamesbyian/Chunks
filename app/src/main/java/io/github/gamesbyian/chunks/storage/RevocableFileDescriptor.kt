package io.github.gamesbyian.chunks.storage

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.util.concurrent.atomic.AtomicBoolean
import io.github.gamesbyian.chunks.l10n.tr

/** Owns one read-only Android descriptor and its grant, even if opening the source or worker fails. */
internal object RevocableFileDescriptor {
    class Reader(
        val current: () -> Boolean,
        val read: (Long, Int, ByteArray) -> Int,
        val close: () -> Unit = {},
        val readCompleted: (Int) -> Unit = {}
    )

    private val localHandler by lazy {
        Handler(HandlerThread(tr("storage.revocable_file_descriptor.chunks_local_file_reader", "Chunks local file reader")).apply { start() }.looper)
    }

    fun open(
        context: Context,
        length: Long,
        unavailable: String,
        releaseGrant: () -> Unit,
        sourceUnavailable: String = unavailable,
        waitingReaderName: String? = null,
        createReader: (isOpen: () -> Boolean) -> Reader
    ): ParcelFileDescriptor {
        val released = AtomicBoolean(false)
        var opened: Reader? = null
        var worker: HandlerThread? = null
        fun release() {
            if (!released.compareAndSet(false, true)) return
            try { opened?.close?.invoke() } finally {
                try { releaseGrant() } finally { worker?.quitSafely() }
            }
        }
        return try {
            require(length >= 0)
            val reader = createReader { !released.get() }.also { opened = it }
            val callback = object : ProxyFileDescriptorCallback() {
                private fun checkCurrent() {
                    if (released.get() || !reader.current())
                        throw ErrnoException(tr("storage.revocable_file_descriptor.file_access_revoked", "File access revoked"), OsConstants.EACCES)
                }

                override fun onGetSize(): Long {
                    checkCurrent()
                    return length
                }

                override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
                    checkCurrent()
                    if (offset < 0 || size < 0 || size > data.size)
                        throw ErrnoException(tr("storage.revocable_file_descriptor.invalid_read_range", "Invalid read range"), OsConstants.EINVAL)
                    val requested = minOf(size.toLong(), (length - offset).coerceAtLeast(0)).toInt()
                    if (requested == 0) {
                        reader.readCompleted(0)
                        return 0
                    }
                    val read = reader.read(offset, requested, data)
                    if (read !in 0..requested) throw ErrnoException(tr("storage.revocable_file_descriptor.invalid_file_read_length",
                        "Invalid file read length"), OsConstants.EIO)
                    checkCurrent()
                    reader.readCompleted(read)
                    return read
                }

                override fun onRelease() { release() }
            }
            val manager = requireNotNull(context.getSystemService(StorageManager::class.java))
            // A reader that can wait on the network or native pieces gets its own worker.
            val handler = if (waitingReaderName == null) localHandler else {
                val thread = HandlerThread(waitingReaderName).also { worker = it }
                thread.start()
                Handler(thread.looper)
            }
            manager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, handler)
        } catch (_: Exception) {
            runCatching { release() }
            throw FileNotFoundException(if (opened == null) sourceUnavailable else unavailable)
        }
    }
}
