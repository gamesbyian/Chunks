package io.github.gamesbyian.chunks.storage

import java.io.FilterInputStream
import java.io.IOException
import java.util.UUID

/**
 * The WebDAV counterpart of [SftpSeedUpload]. The folder is new. Each file is uploaded under a private name that
 * nothing else uses and moved to its own name without replacing, so only what this upload made is ever removed.
 * WebDAV cannot continue a file: an interrupted one is sent again. A folder is never deleted, because that would
 * take whatever anyone else put inside it.
 */
internal class WebDavSeedUpload(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val waitsMillis: List<Long> = listOf(1_000, 3_000, 10_000, 20_000, 30_000),
    /** Whether the person is still signed in. Removing this upload's own files needs that and nothing more. */
    private val signedIn: () -> Boolean = { true }, private val current: () -> Boolean
) : SeedUpload {
    /** The source file is not what the torrent was made from, or the server holds something else. */
    private class Changed(message: String) : IOException(message)

    private val folders = LinkedHashSet<List<String>>()
    /** Files this upload moved into place. */
    private val files = LinkedHashSet<List<String>>()
    /** Private names it asked the server to create, whether or not the answer arrived. */
    private val partial = LinkedHashSet<List<String>>()
    /** A move whose answer did not arrive: the file's name and the private name it had. */
    private val moving = HashMap<List<String>, List<String>>()
    private var unsure: List<String>? = null

    override fun send(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        var failures = 0
        var done = 0
        while (true) {
            try { return pass(parts, progress) } catch (failure: SftpFolderDelivery.Conflict) {
                throw Changed(failure.message ?: "The server refused the upload")
            } catch (failure: IOException) {
                if (files.size > done) failures = 0
                done = files.size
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
            if (path !in files) write(path, part) { progress(before + it) }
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
        moving.remove(path)?.let { sent ->
            // The private name is gone, which only this upload's own move does.
            if (server.entry(place, sent, current) == null &&
                server.entry(place, path, current) == WebDavDelivery.Entry.FILE) {
                partial -= sent
                files += path
                return
            }
        }
        removePartial(current)
        val private = path.dropLast(1) + ".chunks-${UUID.randomUUID()}.part"
        partial += private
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
            if (!server.put(place, private, exact, part.size, progress, current))
                throw IOException("The server did not confirm the upload")
            if (source.read() != -1) throw Changed("A source file is longer than when the torrent was created")
        }
        if (server.entry(place, path, current) != null) throw Changed("Something else is already on the server there")
        moving[path] = private
        if (!server.move(place, private, path, current)) {
            moving -= path
            throw Changed("The server did not move the file into place")
        }
        moving -= path
        partial -= private
        files += path
    }

    private fun removePartial(allowed: () -> Boolean) = partial.toList().forEach { path ->
        when (server.entry(place, path, allowed)) {
            null -> partial -= path
            WebDavDelivery.Entry.FILE -> if (server.delete(place, path, allowed)) partial -= path
            else -> Unit
        }
    }

    override fun discard(): Boolean {
        if (folders.isEmpty() && files.isEmpty() && partial.isEmpty() && unsure == null) return true
        return try {
            removePartial(signedIn)
            files.toList().asReversed().forEach { path ->
                when (server.entry(place, path, signedIn)) {
                    null -> files -= path
                    WebDavDelivery.Entry.FILE -> if (server.delete(place, path, signedIn)) files -= path
                    else -> Unit
                }
            }
            files.isEmpty() && partial.isEmpty() && server.entry(place, listOf(name), signedIn) == null
        } catch (_: IOException) { false } catch (_: SftpFolderDelivery.Conflict) { false }
    }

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
