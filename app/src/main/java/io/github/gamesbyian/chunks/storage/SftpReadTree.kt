package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.MappedTree
import io.github.gamesbyian.chunks.RemotePaths
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient

/** Where a client's files are reached over SFTP. No password. The pin is the server's own host key. */
internal data class SftpReadPlace(val host: String, val port: Int, val user: String, val pin: String, val root: String) {
    val label get() = "$user@$host" + if (port == 22) "" else ":$port"

    companion object {
        /** [server] is a host, host:port or sftp:// address. Null when any part is not exact. */
        fun of(server: String, user: String, pin: String, root: String): SftpReadPlace? {
            val parts = server.trim().removePrefix("sftp://").removeSuffix("/").split(':')
            val port = if (parts.size == 2) parts[1].toIntOrNull() ?: return null else 22
            if (parts.size > 2 || port !in 1..65535 || !parts[0].matches(Regex("[A-Za-z0-9][A-Za-z0-9.-]{0,252}")) ||
                !user.matches(Regex("[A-Za-z0-9._-]{1,128}")) || !pin.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) return null
            return SftpReadPlace(parts[0].lowercase(), port, user, pin, RemotePaths.normalRoot(root) ?: return null)
        }
    }
}

/**
 * Read-only SFTP view for [MappedTree]. It never writes, and callers match every byte to the torrent, so links on
 * the server may be followed. One connection is shared by its readers and closed when idle.
 */
internal class SftpReadTree(
    private val place: SftpReadPlace, private val route: SftpDelivery.Route, private val current: () -> Boolean,
    private val login: SftpDelivery.Login
) : MappedTree, Closeable {
    private class Session(val ssh: SSHClient, val sftp: SFTPClient)
    private var session: Session? = null
    private var active = 0
    private var use = 0L
    private var closed = false

    @Synchronized private fun begin(): Session {
        if (closed || !current()) throw IOException("SFTP sign-in ended")
        val live = session?.takeIf { it.ssh.isConnected && it.ssh.isAuthenticated } ?: run {
            drop()
            val ssh = SftpDelivery.connect(place.host, place.port, place.user, place.pin, route, login, { current() }, false)
            try { Session(ssh, ssh.newSFTPClient()).also { session = it } }
            catch (failure: Exception) { ssh.close(); throw failure }
        }
        active++
        use++
        return live
    }

    @Synchronized private fun end() {
        active--
        val seen = ++use
        if (active == 0) idle.schedule({ synchronized(this) { if (active == 0 && use == seen) drop() } }, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    private fun drop() {
        val old = session ?: return
        session = null
        runCatching { old.sftp.close() }
        runCatching { old.ssh.close() }
    }

    @Synchronized override fun close() {
        closed = true
        drop()
    }

    /** Reads have no effect on the server, so one lost connection is retried once. */
    private fun <T> call(action: (SFTPClient) -> T): T {
        repeat(2) { attempt ->
            val live = begin()
            try { return action(live.sftp) }
            catch (failure: IOException) {
                if (attempt == 1 || live.ssh.isConnected) throw failure
            } finally { end() }
        }
        throw IOException("SFTP connection lost")
    }

    override fun root(): MappedTree.Node? = call { sftp ->
        sftp.stat(place.root).takeIf { it.type == FileMode.Type.DIRECTORY }?.let { node(place.root, place.root, it) }
    }

    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = call { sftp ->
        require(rowLimit > 0)
        checkActive()
        val rows = sftp.ls(folder.id)
        val nodes = ArrayList<MappedTree.Node>()
        for (row in rows.take(rowLimit)) {
            checkActive()
            if (!RemotePaths.safeSegment(row.name)) continue
            val path = folder.id + "/" + row.name
            // A broken link is not a file here.
            val attributes = if (row.attributes.type == FileMode.Type.SYMLINK) runCatching { sftp.stat(path) }.getOrNull()
                else row.attributes
            if (attributes != null && attributes.type in KINDS) nodes += node(path, row.name, attributes)
        }
        MappedTree.Listing(nodes, minOf(rows.size, rowLimit), rows.size > rowLimit)
    }

    private fun node(path: String, name: String, attributes: FileAttributes) = MappedTree.Node(path, name,
        attributes.type == FileMode.Type.DIRECTORY,
        attributes.size.takeIf { attributes.has(FileAttributes.Flag.SIZE) }, "sftp:$path", null)

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
        val live = begin()
        val handle = try { live.sftp.open(file.id, EnumSet.of(OpenMode.READ)) }
            catch (failure: Exception) {
                end()
                if (live.ssh.isConnected) throw failure
                return reopen(file, offset, length)
            }
        return stream(handle, offset, length)
    }

    private fun reopen(file: MappedTree.Node, offset: Long, length: Long): InputStream {
        val live = begin()
        return try { stream(live.sftp.open(file.id, EnumSet.of(OpenMode.READ)), offset, length) }
            catch (failure: Exception) { end(); throw failure }
    }

    private fun stream(handle: RemoteFile, offset: Long, length: Long): InputStream {
        // Several requests in flight, never past the requested range.
        val input = handle.ReadAheadRemoteFileInputStream(16, offset, length)
        return object : InputStream() {
            private var open = true
            override fun read() = input.read()
            override fun read(target: ByteArray, at: Int, count: Int) = input.read(target, at, count)
            override fun close() {
                if (!open) return
                open = false
                try { runCatching { handle.close() } } finally { end() }
            }
        }
    }

    private companion object {
        const val IDLE_SECONDS = 45L
        val KINDS = setOf(FileMode.Type.DIRECTORY, FileMode.Type.REGULAR)
        val idle = ScheduledThreadPoolExecutor(1) { Thread(it, "Chunks SFTP idle").apply { isDaemon = true } }
            .apply { setKeepAliveTime(5, TimeUnit.SECONDS); allowCoreThreadTimeOut(true); removeOnCancelPolicy = true }
    }
}
