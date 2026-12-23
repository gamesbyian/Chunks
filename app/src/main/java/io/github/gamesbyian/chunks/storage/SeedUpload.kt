package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.io.InputStream

/** One new torrent's files written into a folder the upload creates itself. The client's piece check proves them. */
internal interface SeedUpload : Closeable {
    class Part(val path: List<String>, val size: Long, val open: () -> InputStream)

    fun send(parts: List<Part>, progress: (Long) -> Unit)

    /** Remove what this upload wrote. False when something may remain. */
    fun discard(): Boolean
}
