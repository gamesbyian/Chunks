package io.github.gamesbyian.chunks.debug

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsProvider
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Disposable provider for observing actual cancellation across an Android Binder call. */
class MappingCancellationProbeProvider : DocumentsProvider() {
    private class HeldOpen(val signal: CancellationSignal?) {
        val release = CountDownLatch(1)
        @Volatile var cancelled = false
    }

    private val held = AtomicReference<HeldOpen>()
    private val directory = AtomicReference<CountDownLatch>()
    private val writer = AtomicReference<ParcelFileDescriptor>()

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: emptyArray())

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: emptyArray())

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?,
                                     sortOrder: String?): Cursor {
        if (parentDocumentId == "held-directory") {
            val pending = CountDownLatch(1)
            check(directory.compareAndSet(null, pending))
            try {
                check(pending.await(8, TimeUnit.SECONDS)) { "Test did not release held directory" }
            } finally {
                directory.compareAndSet(pending, null)
            }
        }
        return MatrixCursor(projection ?: emptyArray())
    }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Unknown read-only fixture")
        if (documentId == "held-stream") {
            val (readEnd, writeEnd) = ParcelFileDescriptor.createPipe()
            if (writer.compareAndSet(null, writeEnd)) return readEnd
            readEnd.close()
            writeEnd.close()
            throw FileNotFoundException("Fixture stream is in use")
        }
        if (documentId != "held-open") throw FileNotFoundException("Unknown read-only fixture")
        val pending = HeldOpen(signal)
        check(held.compareAndSet(null, pending))
        try {
            signal?.setOnCancelListener {
                pending.cancelled = true
                pending.release.countDown()
            }
            check(pending.release.await(8, TimeUnit.SECONDS)) { "Test did not release held open" }
            signal?.throwIfCanceled()
            throw FileNotFoundException("Fixture released the held open without issuing an FD")
        } finally {
            signal?.setOnCancelListener(null)
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? = when (method) {
        "observe" -> Bundle().apply {
            putInt("pid", Process.myPid())
            held.get()?.let {
                putBoolean("entered", true)
                putBoolean("supports_cancel", it.signal != null)
                putBoolean("cancelled", it.cancelled)
            }
        }
        "release" -> Bundle().apply { held.getAndSet(null)?.release?.countDown() }
        "observe-directory" -> Bundle().apply { putBoolean("entered", directory.get() != null) }
        "release-directory" -> Bundle().apply { directory.get()?.countDown() }
        "discard-stream" -> Bundle().apply { writer.getAndSet(null)?.close() }
        "release-stream" -> Bundle().apply {
            writer.getAndSet(null)?.let { descriptor ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { it.write(33) }
            }
        }
        else -> super.call(method, arg, extras)
    }
}
