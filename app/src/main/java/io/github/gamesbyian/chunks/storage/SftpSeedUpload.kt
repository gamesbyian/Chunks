package io.github.gamesbyian.chunks.storage

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.SFTPClient

/**
 * Writes one new torrent's files into a folder it creates itself. Every folder and file is created exclusively, so
 * nothing already on the server is opened, replaced or removed. What it wrote is proven later, by the torrent client
 * checking every piece.
 */
internal class SftpSeedUpload(private val ssh: SSHClient, root: String, name: String, private val current: () -> Boolean) :
    Closeable {
    class Part(val path: List<String>, val size: Long, val open: () -> InputStream)

    private val sftp: SFTPClient = ssh.newSFTPClient()
    private val folder = "$root/$name"
    private val folders = ArrayList<String>()
    private val files = ArrayList<String>()

    fun send(parts: List<Part>, progress: (Long) -> Unit) {
        makeFolder(folder)
        var sent = 0L
        val buffer = ByteArray(BLOCK)
        for (part in parts) {
            var parent = folder
            for (segment in part.path.dropLast(1)) {
                parent += "/$segment"
                if (parent !in folders) makeFolder(parent)
            }
            active()
            val path = "$parent/${part.path.last()}"
            sftp.open(path, EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)).use { file ->
                files += path
                val output = file.RemoteFileOutputStream(0, UNCONFIRMED)
                part.open().use { input ->
                    var left = part.size
                    while (left > 0) {
                        active()
                        val count = input.read(buffer, 0, minOf(left, BLOCK.toLong()).toInt())
                        if (count <= 0) throw IOException("A source file is shorter than when the torrent was created")
                        output.write(buffer, 0, count)
                        left -= count
                        sent += count
                        progress(sent)
                    }
                    if (input.read() != -1) throw IOException("A source file is longer than when the torrent was created")
                }
                // Collects every outstanding server reply, including a full disk or quota.
                output.flush()
                val stored = file.fetchAttributes()
                if (stored.has(FileAttributes.Flag.SIZE) && stored.size != part.size)
                    throw IOException("The server kept a different size")
            }
        }
        active()
    }

    /** Remove only what this upload created. A folder that gained anything else stays. */
    fun discard(): Boolean = try {
        files.asReversed().forEach(sftp::rm)
        folders.asReversed().forEach(sftp::rmdir)
        true
    } catch (_: IOException) { false }

    private fun makeFolder(path: String) {
        active()
        sftp.mkdir(path)
        folders += path
    }

    private fun active() { if (!current()) throw IOException("Upload stopped") }

    override fun close() {
        runCatching { sftp.close() }
        runCatching { ssh.close() }
    }

    private companion object {
        const val BLOCK = 32 * 1024
        const val UNCONFIRMED = 32
    }
}
