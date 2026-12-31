package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import io.github.gamesbyian.chunks.l10n.tr

/** One new torrent's files written into a folder the upload creates itself. The client's piece check proves them. */
internal interface SeedUpload : Closeable {
    class SourceChanged(message: String) : IOException(message)

    class Part(val path: List<String>, val size: Long, private val open: () -> InputStream) {
        /** Only a fully consumed exact source can settle a successful send. Null abandons this attempt. */
        fun <T : Any> readExact(send: (InputStream) -> T?): T? = open().use { source ->
            var remaining = size
            val bounded = object : InputStream() {
                override fun read(): Int {
                    if (remaining == 0L) return -1
                    val byte = source.read()
                    if (byte < 0) tooShort()
                    remaining--
                    return byte
                }

                override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                    if (count == 0) return 0
                    if (remaining == 0L) return -1
                    val read = source.read(buffer, offset, minOf(count.toLong(), remaining).toInt())
                    if (read <= 0) tooShort()
                    remaining -= read
                    return read
                }
            }
            send(bounded)?.also {
                if (remaining != 0L) tooShort()
                if (source.read() != -1) throw SourceChanged(tr("storage.seed_upload.a_source_file_is_longer_than_when",
                    "A source file is longer than when the torrent was created"))
            }
        }

        private fun tooShort(): Nothing =
            throw SourceChanged(tr("storage.seed_upload.a_source_file_is_shorter_than_when",
                "A source file is shorter than when the torrent was created"))
    }

    fun send(parts: List<Part>, progress: (Long) -> Unit)

    /** Remove what this upload wrote. False when something may remain. */
    fun discard(): Boolean
}

/** Backoff for one call to send. The transports decide which failures and progress permit retry. */
internal class SeedUploadRetry(private val waitsMillis: List<Long>, private val current: () -> Boolean) {
    private var failures = 0

    fun waitAfter(failure: IOException, advanced: Boolean = false) {
        if (advanced) failures = 0
        if (!current() || failures >= waitsMillis.size) throw failure

        val start = System.nanoTime()
        val waitNanos = TimeUnit.MILLISECONDS.toNanos(waitsMillis[failures++])
        while (true) {
            if (!current()) throw IOException(tr("common.upload_stopped", "Upload stopped"), failure)
            val remaining = waitNanos - (System.nanoTime() - start)
            if (remaining <= 0L) return
            TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(250)))
        }
    }

    companion object {
        val defaultWaitsMillis = listOf(1_000L, 3_000L, 10_000L, 20_000L, 30_000L)
    }
}
