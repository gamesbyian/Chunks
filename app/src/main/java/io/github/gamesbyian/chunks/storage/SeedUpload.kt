package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** One new torrent's files written into a folder the upload creates itself. The client's piece check proves them. */
internal interface SeedUpload : Closeable {
    class Part(val path: List<String>, val size: Long, val open: () -> InputStream)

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
            if (!current()) throw IOException("Upload stopped", failure)
            val remaining = waitNanos - (System.nanoTime() - start)
            if (remaining <= 0L) return
            TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(250)))
        }
    }

    companion object {
        val defaultWaitsMillis = listOf(1_000L, 3_000L, 10_000L, 20_000L, 30_000L)
    }
}
