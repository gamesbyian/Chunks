package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The WebDAV counterpart of [SftpSeedUpload]. The folder is new. Each file is uploaded under a private name that
 * nothing else uses and moved to its own name without replacing, so only what this upload made is ever removed.
 * A large file interrupted here continues on servers that take ranges, after its bytes there are compared; elsewhere
 * it is sent again. A folder is never deleted, because that would take whatever anyone else put inside it.
 */
internal class WebDavSeedUpload(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val waitsMillis: List<Long> = SeedUploadRetry.defaultWaitsMillis,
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
    private val ranges = WebDavRangedUpload(server, place, current)
    /** A file's name and the private name of its unfinished upload, once a range of it has worked. */
    private var unfinished: Pair<List<String>, List<String>>? = null
    /** Bytes of it found on the server, so a long upload that keeps getting further is not given up. */
    private var kept = 0L
    private var advanced = false

    override fun send(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        val retry = SeedUploadRetry(waitsMillis, current)
        var done = 0
        while (true) {
            try { return pass(parts, progress) } catch (failure: FolderDelivery.Conflict) {
                throw Changed(failure.message ?: tr("storage.web_dav_seed_upload.the_server_refused_the_upload",
                    "The server refused the upload"))
            } catch (failure: IOException) {
                val madeProgress = files.size > done || advanced
                done = files.size
                advanced = false
                if (failure is Changed || failure is SeedUpload.SourceChanged || failure is WebDavDelivery.SignInRefused) throw failure
                retry.waitAfter(failure, advanced = madeProgress)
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
            throw Changed(tr("storage.web_dav_seed_upload.the_server_did_not_make_the_new", "The server did not make the new folder"))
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
        val private = largeFile(path, part, progress) ?: wholeFile(path, part, progress)
        if (server.entry(place, path, current) != null) throw Changed(tr("storage.web_dav_seed_upload.something_else_is_already_on_the_server",
            "Something else is already on the server there"))
        moving[path] = private
        if (!server.move(place, private, path, current)) {
            moving -= path
            throw Changed(tr("storage.web_dav_seed_upload.the_server_did_not_move_the_file", "The server did not move the file into place"))
        }
        moving -= path
        partial -= private
        files += path
    }

    private fun privateName(path: List<String>) =
        (path.dropLast(1) + ".chunks-${UUID.randomUUID()}${FolderDelivery.DAV_PART_SUFFIX}").also { partial += it }

    /** The private name of the finished upload, or null when the file has to be sent whole. */
    private fun largeFile(path: List<String>, part: SeedUpload.Part, progress: (Long) -> Unit): List<String>? {
        while (ranges.suits(part.size)) {
            val old = unfinished?.takeIf { it.first == path }?.second
            if (old == null) { removePartial(current); kept = 0 }
            val sent = part.readExact { source ->
                val held = old?.let { server.size(place, it, current) ?: -1L }
                if (old != null && held != null) {
                    if (held !in 1..part.size || !ranges.matches(old, source, held)) return@readExact null
                    if (held > kept) { kept = held; advanced = true }
                }
                val private = old ?: privateName(path)
                private.takeIf { ranges.send(private, source, part.size, held, old != null,
                    { unfinished = path to private }, progress) }
            }
            unfinished = null
            if (sent != null) return sent
        }
        return null
    }

    private fun wholeFile(path: List<String>, part: SeedUpload.Part, progress: (Long) -> Unit): List<String> {
        removePartial(current)
        val private = privateName(path)
        part.readExact { source ->
            if (!server.put(place, private, source, part.size, progress, current))
                throw IOException(tr("storage.web_dav_seed_upload.the_server_did_not_confirm_the_upload",
                    "The server did not confirm the upload"))
        }
        return private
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
        } catch (_: IOException) { false } catch (_: FolderDelivery.Conflict) { false }
    }

    private fun active() { if (!current()) throw IOException(tr("common.upload_stopped", "Upload stopped")) }

    override fun close() = Unit
}
