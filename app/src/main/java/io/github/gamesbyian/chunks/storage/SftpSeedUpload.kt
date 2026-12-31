package io.github.gamesbyian.chunks.storage

import com.hierynomus.sshj.sftp.RemoteResourceSelector
import java.io.EOFException
import java.io.IOException
import java.util.EnumSet
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Writes one new torrent's files into a folder it creates itself. Every folder and file is created exclusively, so
 * nothing already on the server is opened, replaced or removed. A dropped connection is opened again and the upload
 * continues in the files it created. What it wrote is proven later, by the torrent client checking every piece.
 */
internal class SftpSeedUpload(
    private val connect: () -> SSHClient, root: String, name: String,
    private val waitsMillis: List<Long> = SeedUploadRetry.defaultWaitsMillis, private val current: () -> Boolean
) : SeedUpload {
    /** The destination file changed. Trying again cannot help. */
    private class Changed(message: String) : IOException(message)

    private var ssh: SSHClient = connect()
    private var sftp: SFTPClient = try { ssh.newSFTPClient() } catch (failure: IOException) { ssh.close(); throw failure }
    private val folder = "$root/$name"
    private val folders = LinkedHashSet<String>()
    private val files = LinkedHashSet<String>()
    private val finished = HashSet<String>()
    /** Asked for on a connection that then dropped, so the server may or may not have created it. */
    private var unsure: String? = null
    private var moved = false

    override fun send(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        val retry = SeedUploadRetry(waitsMillis, current)
        while (true) {
            moved = false
            try { return pass(parts, progress) } catch (failure: IOException) {
                if (!dropped(failure)) throw failure
                retry.waitAfter(failure, advanced = moved)
                while (true) {
                    try { reopen(); break } catch (again: IOException) { if (!current()) throw again }
                    retry.waitAfter(failure)
                }
            }
        }
    }

    private fun pass(parts: List<SeedUpload.Part>, progress: (Long) -> Unit) {
        makeFolder(folder)
        var before = 0L
        for (part in parts) {
            var parent = folder
            for (segment in part.path.dropLast(1)) {
                parent += "/$segment"
                makeFolder(parent)
            }
            val path = "$parent/${part.path.last()}"
            if (path !in finished) {
                write(path, part) { progress(before + it) }
                finished += path
            }
            before += part.size
            progress(before)
        }
        active()
    }

    private fun write(path: String, part: SeedUpload.Part, progress: (Long) -> Unit) {
        active()
        val held = if (path in files || unsure == path) sizeOf(path) else null
        if (held != null && held > part.size) throw Changed(tr("storage.sftp_seed_upload.the_server_kept_a_different_size",
            "The server kept a different size"))
        if (held == null && path in files) throw Changed(tr("storage.sftp_seed_upload.an_uploaded_file_is_no_longer_on",
            "An uploaded file is no longer on the server"))
        unsure = path
        val modes = if (held == null) EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL) else EnumSet.of(OpenMode.WRITE)
        sftp.open(path, modes).use { file ->
            files += path
            unsure = null
            // Writes that were never confirmed are sent again.
            val from = maxOf(0L, (held ?: 0L) - UNCONFIRMED.toLong() * BLOCK)
            val output = file.RemoteFileOutputStream(from, UNCONFIRMED)
            val buffer = ByteArray(BLOCK)
            part.readExact { input ->
                var at = 0L
                while (at < part.size) {
                    active()
                    val limit = if (at < from) from - at else part.size - at
                    val count = input.read(buffer, 0, minOf(limit, BLOCK.toLong()).toInt())
                    if (at >= from) {
                        output.write(buffer, 0, count)
                        if (at + count > (held ?: 0L)) moved = true
                    }
                    at += count
                    progress(at)
                }
                Unit
            }
            // Collects every outstanding server reply, including a full disk or quota.
            output.flush()
            val stored = file.fetchAttributes()
            if (stored.has(FileAttributes.Flag.SIZE) && stored.size != part.size) throw Changed(tr("storage.sftp_seed_upload.the_server_kept_a_different_size",
                "The server kept a different size"))
        }
    }

    /** Remove only what this upload created. A folder that gained anything else stays. */
    override fun discard(): Boolean {
        if (folders.isEmpty() && files.isEmpty() && unsure == null) return true
        if (tidy()) return true
        return try { reopen(); tidy() } catch (_: IOException) { false }
    }

    private fun tidy(): Boolean = try {
        files.toList().asReversed().forEach { sftp.rm(it); files -= it }
        folders.toList().asReversed().forEach { sftp.rmdir(it); folders -= it }
        lookup { sftp.lstat(folder) } == null
    } catch (_: IOException) { false }

    private fun makeFolder(path: String) {
        if (path in folders) return
        active()
        if (unsure == path && emptyFolder(path)) {
            folders += path
            unsure = null
            return
        }
        unsure = path
        try { sftp.mkdir(path) } catch (failure: SFTPException) {
            if (!dropped(failure)) unsure = null
            throw failure
        }
        folders += path
        unsure = null
    }

    private fun emptyFolder(path: String): Boolean {
        if (lookup { sftp.lstat(path) }?.type != FileMode.Type.DIRECTORY) return false
        active()
        var empty = true
        sftp.ls(path, RemoteResourceSelector {
            active()
            empty = false
            RemoteResourceSelector.Result.BREAK
        })
        return empty
    }

    private fun sizeOf(path: String): Long? {
        val stored = lookup { sftp.lstat(path) } ?: return null
        if (stored.type != FileMode.Type.REGULAR || !stored.has(FileAttributes.Flag.SIZE)) throw Changed(tr("storage.sftp_seed_upload.the_server_kept_something_else_there",
            "The server kept something else there"))
        return stored.size
    }

    private fun lookup(read: () -> FileAttributes): FileAttributes? = try { read() } catch (failure: SFTPException) {
        if (failure.statusCode != Response.StatusCode.NO_SUCH_FILE && failure.statusCode != Response.StatusCode.NO_SUCH_PATH) throw failure
        null
    }

    /** Whether the connection failed, rather than the server answering no. */
    private fun dropped(failure: IOException) = when (failure) {
        is Changed, is SeedUpload.SourceChanged -> false
        is SFTPException -> failure.statusCode in setOf(Response.StatusCode.UNKNOWN, Response.StatusCode.CONNECITON_LOST,
            Response.StatusCode.NO_CONNECTION)
        is net.schmizz.sshj.common.SSHException, is EOFException, is java.net.SocketException, is java.net.SocketTimeoutException -> true
        else -> false
    }

    private fun reopen() {
        close()
        active()
        ssh = connect()
        sftp = ssh.newSFTPClient()
    }

    private fun active() { if (!current()) throw IOException(tr("common.upload_stopped", "Upload stopped")) }

    override fun close() {
        runCatching { sftp.close() }
        runCatching { ssh.close() }
    }

    private companion object {
        const val BLOCK = 32 * 1024
        const val UNCONFIRMED = 32
    }
}
