package io.github.gamesbyian.chunks.storage

import java.io.FilterInputStream
import java.io.IOException

/**
 * The WebDAV counterpart of [SftpSeedUpload]. The folder is new and every file is created only where nothing is.
 * WebDAV cannot continue a file, so an interrupted one is removed and sent again. A folder is never deleted: that
 * would take whatever anyone else put inside it.
 */
internal class WebDavSeedUpload(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val waitsMillis: List<Long> = listOf(1_000, 3_000, 10_000, 20_000, 30_000), private val current: () -> Boolean
) : SeedUpload {
    /** The source file is not what the torrent was made from, or the server holds something else. */
    private class Changed(message: String) : IOException(message)

    private val folders = LinkedHashSet<List<String>>()
    /** Files this upload asked to create inside its own folder, whether or not the answer arrived. */
    private val files = LinkedHashSet<List<String>>()
    private val finished = HashSet<List<String>>()
    private var unsure: List<String>? = null

    override fun send(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        var failures = 0
        var done = 0
        while (true) {
            try { return pass(parts, progress) } catch (failure: SftpFolderDelivery.Conflict) {
                throw Changed(failure.message ?: "The server refused the upload")
            } catch (failure: IOException) {
                if (finished.size > done) failures = 0
                done = finished.size
                if (failure is Changed || failure is WebDavDelivery.SignInRefused || !current() ||
                    failures >= waitsMillis.size) throw failure
                pause(waitsMillis[failures++])
            }
        }
    }

    private fun pass(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        makeFolder(listOf(name))
        var before = 0L
        for (part in parts) {
            val path = listOf(name) + part.path
            for (depth in 2 until path.size) makeFolder(path.take(depth))
            if (path !in finished) {
                write(path, part) { progress(before + it) }
                finished += path
            }
            before += part.size
            progress(before)
        }
        active()
    }

    private fun makeFolder(path: List<String>) {
        if (path in folders) return
        active()
        if (unsure == path && server.entry(place, path, current) == WebDavDelivery.Entry.FOLDER &&
            server.list(place, path, 1, current).seen == 0) {
            folders += path
            unsure = null
            return
        }
        unsure = path
        if (!server.makeFolder(place, path, current)) {
            unsure = null
            throw Changed("The server did not make the new folder")
        }
        folders += path
        unsure = null
    }

    private fun write(path: List<String>, part: SeedUpload.Part, progress: (Long) -> Unit) {
        active()
        // Only a file this upload itself asked for, inside its own new folder, is cleared before sending again.
        if (path in files && server.entry(place, path, current) != null) {
            if (server.entry(place, path, current) != WebDavDelivery.Entry.FILE ||
                !server.delete(place, path, current)) throw Changed("The server kept something else there")
        }
        files += path
        part.open().use { source ->
            val exact = object : FilterInputStream(source) {
                private var left = part.size
                override fun read(target: ByteArray, at: Int, count: Int): Int {
                    if (count == 0) return 0
                    if (left == 0L) return -1
                    val read = `in`.read(target, at, minOf(count.toLong(), left).toInt())
                    if (read <= 0) throw Changed("A source file is shorter than when the torrent was created")
                    left -= read
                    return read
                }
            }
            if (!server.put(place, path, exact, part.size, progress, current))
                throw IOException("The server did not confirm the upload")
            if (source.read() != -1) throw Changed("A source file is longer than when the torrent was created")
        }
    }

    override fun discard(): Boolean = try {
        files.toList().asReversed().forEach { path ->
            when (server.entry(place, path) { true }) {
                null -> files -= path
                WebDavDelivery.Entry.FILE -> if (server.delete(place, path) { true }) files -= path
                else -> Unit
            }
        }
        files.isEmpty() && server.entry(place, listOf(name)) { true } == null
    } catch (_: IOException) { false } catch (_: SftpFolderDelivery.Conflict) { false }

    private fun pause(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < until) {
            active()
            Thread.sleep(minOf(250L, millis))
        }
    }

    private fun active() { if (!current()) throw IOException("Upload stopped") }

    override fun close() = Unit
}
