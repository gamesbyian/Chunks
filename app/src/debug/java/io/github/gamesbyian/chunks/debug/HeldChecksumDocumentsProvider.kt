package io.github.gamesbyian.chunks.debug

import android.content.Context
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** A debug-only separate-process fixture with an open read pipe that deliberately withholds EOF. */
class HeldChecksumDocumentsProvider : DocumentsProvider() {
    companion object {
        fun authority(context: Context) = context.packageName + ".debug.checksumdocs"
        fun directory(context: Context, token: String) = File(context.cacheDir, "checksum-fixture-$token")
        private val documentShape = Regex("([a-f0-9]{32})/(held|ready)")
    }

    override fun onCreate() = true
    override fun queryRoots(projection: Array<out String>?) = MatrixCursor(projection ?: emptyArray())
    override fun queryDocument(documentId: String, projection: Array<out String>?) = MatrixCursor(projection ?: emptyArray())
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?) =
        MatrixCursor(projection ?: emptyArray())

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val match = documentShape.matchEntire(documentId) ?: throw FileNotFoundException()
        val directory = directory(requireNotNull(context), match.groupValues[1])
        val document = File(directory, "manifest.sha256")
        if (mode != "r" || !document.isFile) throw FileNotFoundException()
        if (match.groupValues[2] == "ready") return ParcelFileDescriptor.open(document, ParcelFileDescriptor.MODE_READ_ONLY)
        val (read, write) = ParcelFileDescriptor.createPipe()
        Thread {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { pipe ->
                    pipe.write('#'.code)
                    File(directory, "pipe-held").createNewFile()
                    val deadline = SystemClock.elapsedRealtime() + 15_000L
                    while (!File(directory, "release").exists() && SystemClock.elapsedRealtime() < deadline)
                        SystemClock.sleep(25)
                }
            } catch (_: IOException) {
                // The reader may cancel and close the pipe at any point.
            } finally {
                File(directory, "pipe-closed").createNewFile()
            }
        }.apply { isDaemon = true }.start()
        return read
    }
}
