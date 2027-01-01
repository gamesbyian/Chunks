package io.github.gamesbyian.chunks.storage

import com.hierynomus.sshj.sftp.RemoteResourceSelector
import io.github.gamesbyian.chunks.MappedTree
import io.github.gamesbyian.chunks.RemotePaths
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import io.github.gamesbyian.chunks.l10n.tr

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
internal const val RECOVERY_SFTP_LINK = "application/x-chunks-sftp-link"

internal class SftpReadTree(
    private val place: SftpReadPlace, private val route: SftpDelivery.Route, private val current: () -> Boolean,
    private val login: SftpDelivery.Login,
    private val strict: Boolean = false
) : MappedTree, Closeable {
    private class Session(val ssh: SSHClient, val sftp: SFTPClient)
    // SSHJ's public extension query only accepts names containing a vendor suffix.
    private class RecoveryEngine(ssh: SSHClient) : SFTPEngine(ssh) {
        private val openSsh = ssh.transport.serverVersion.startsWith("OpenSSH_")
        val canCopy get() = openSsh && serverExtensions["copy-data"] == "1"
    }
    private var session: Session? = null
    private var active = 0
    private var use = 0L
    private var idleClose: ScheduledFuture<*>? = null
    @Volatile private var closed = false
    private val connecting = Any()

    private fun authorized() = !closed && current()

    private fun begin(): Session {
        // Readers share one connection attempt. Revocation and idle retirement only take the state monitor.
        synchronized(connecting) {
            val retired = synchronized(this) {
                if (!authorized()) throw IOException(tr("storage.sftp_read_tree.sftp_sign_in_ended", "SFTP sign-in ended"))
                idleClose?.cancel(false)
                idleClose = null
                use++
                session?.takeIf { it.ssh.isConnected && it.ssh.isAuthenticated }?.let {
                    active++
                    return it
                }
                detach()
            }
            retired?.closeConnection()
            val opened = connect()
            var adopted = false
            try {
                synchronized(this) {
                    if (authorized()) {
                        session = opened
                        active++
                        adopted = true
                        return opened
                    }
                }
                throw IOException(tr("storage.sftp_read_tree.sftp_sign_in_ended", "SFTP sign-in ended"))
            } finally {
                if (!adopted) opened.closeConnection()
            }
        }
    }

    private fun connect(): Session {
        val ssh = SftpDelivery.connect(place.host, place.port, place.user, place.pin, route, login, ::authorized, false)
        return try {
            val client = if (strict) SFTPClient(RecoveryEngine(ssh).init()) else ssh.newSFTPClient()
            Session(ssh, client)
        } catch (failure: Exception) {
            ssh.close()
            throw failure
        }
    }

    @Synchronized private fun end() {
        active--
        val seen = ++use
        if (active == 0 && !closed) idleClose = idle.schedule({
            val expired = synchronized(this) {
                if (active == 0 && use == seen) {
                    idleClose = null
                    detach()
                } else null
            }
            expired?.closeConnection()
        }, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    /** Called with the state monitor held. Closing the detached sockets does not hold it. */
    private fun detach(): Session? = session.also { session = null }

    private fun Session.closeConnection() {
        runCatching { sftp.close() }
        runCatching { ssh.close() }
    }

    override fun close() {
        val retired = synchronized(this) {
            closed = true
            use++
            idleClose?.cancel(false)
            idleClose = null
            detach()
        }
        retired?.closeConnection()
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
        throw IOException(tr("storage.sftp_read_tree.sftp_connection_lost", "SFTP connection lost"))
    }

    override fun root(): MappedTree.Node? = call { sftp ->
        val real = if (strict) sftp.canonicalize(place.root) else place.root
        if (real != place.root) throw MappedTree.Refused(tr("storage.sftp_read_tree.sftp_root_is_a_link_to",
            "{folder} is a link to {target} on this server. Files there can be opened, but a moved-file search needs the real folder.",
            place.root, real))
        (if (strict) sftp.lstat(place.root) else sftp.stat(place.root)).takeIf { it.type == FileMode.Type.DIRECTORY }?.let { node(place.root, place.root, it) }
    }

    override fun children(folder: MappedTree.Node, rowLimit: Int, checkActive: () -> Unit): MappedTree.Listing = call { sftp ->
        require(rowLimit > 0)
        checkActive()
        if (strict && (!RemotePaths.contains(place.root, folder.id) || sftp.canonicalize(folder.id) != folder.id))
            throw IOException(tr("storage.sftp_read_tree.sftp_directory_is_outside_the_reviewed_root",
                "SFTP directory is outside the reviewed root"))
        var seen = 0
        var truncated = false
        val rows = sftp.ls(folder.id, RemoteResourceSelector {
            checkActive()
            if (seen == rowLimit) {
                truncated = true
                RemoteResourceSelector.Result.BREAK
            } else {
                seen++
                RemoteResourceSelector.Result.ACCEPT
            }
        })
        if (strict && truncated) throw MappedTree.Limit(tr("storage.sftp_read_tree.sftp_directory_exceeded_the_recovery_limit",
            "SFTP directory exceeded the recovery limit"))
        val nodes = ArrayList<MappedTree.Node>(rows.size)
        for (row in rows) {
            checkActive()
            if (!RemotePaths.safeSegment(row.name) || '/' in row.name) continue
            val path = folder.id + "/" + row.name
            if (strict && row.attributes.type == FileMode.Type.SYMLINK) {
                nodes += MappedTree.Node(path, row.name, false, null, "sftp:$path", RECOVERY_SFTP_LINK)
                continue
            }
            // A broken link is not a file here.
            val attributes = if (row.attributes.type == FileMode.Type.SYMLINK) runCatching { sftp.stat(path) }.getOrNull()
                else row.attributes
            if (attributes != null && attributes.type in KINDS) nodes += node(path, row.name, attributes)
        }
        MappedTree.Listing(nodes, rows.size, truncated)
    }

    private fun node(path: String, name: String, attributes: FileAttributes) = MappedTree.Node(path, name,
        attributes.type == FileMode.Type.DIRECTORY,
        attributes.size.takeIf { attributes.has(FileAttributes.Flag.SIZE) }, "sftp:$path", null,
        attributes.mtime.takeIf { attributes.has(FileAttributes.Flag.ACMODTIME) }?.let { it * 1000 })

    fun supportsRecoveryCopy(): Boolean = strict && call {
        (it.sftpEngine as? RecoveryEngine)?.canCopy == true
    }

    /** Reserve a private recovery folder once. A failed or lost reply is never retried. */
    fun createRecoveryDirectory(path: String, allowed: () -> Boolean) = writeOnce { sftp ->
        val parent = path.substringBeforeLast('/')
        if (!allowed() || !current() || !RemotePaths.containsDescendant(place.root, path) ||
            sftp.canonicalize(parent) != parent || sftp.lstat(parent).type != FileMode.Type.DIRECTORY)
            throw IOException(tr("storage.sftp_read_tree.the_recovery_folder_changed", "The recovery folder changed"))
        if (!allowed() || !current()) throw IOException(tr("storage.sftp_read_tree.recovery_authorization_ended",
            "Recovery authorization ended"))
        sftp.sftpEngine.makeDir(path, FileAttributes.Builder().withPermissions(448).build()) // 0700
        if (sftp.canonicalize(path) != path || sftp.lstat(path).type != FileMode.Type.DIRECTORY)
            throw IOException(tr("storage.sftp_read_tree.the_new_recovery_folder_could_not_be",
                "The new recovery folder could not be confirmed"))
    }

    fun copyRecoveryMember(source: MappedTree.Node, target: String, recoveryRoot: String, size: Long,
                           allowed: () -> Boolean) = writeOnce { sftp ->
        val parent = target.substringBeforeLast('/')
        if ((sftp.sftpEngine as? RecoveryEngine)?.canCopy != true ||
            !RemotePaths.containsDescendant(place.root, source.id) ||
            !RemotePaths.containsDescendant(place.root, recoveryRoot) ||
            !RemotePaths.containsDescendant(recoveryRoot, target) ||
            sftp.canonicalize(source.id) != source.id || sftp.canonicalize(parent) != parent ||
            sftp.lstat(source.id).type != FileMode.Type.REGULAR || !allowed() || !current())
            throw IOException(tr("storage.sftp_read_tree.the_source_or_recovery_folder_changed", "The source or recovery folder changed"))
        SftpDelivery.recoveryCopy(sftp, source.id, target, size) { current() && allowed() }
    }

    private fun writeOnce(action: (SFTPClient) -> Unit) {
        check(strict)
        val live = begin()
        try { action(live.sftp) } finally { end() }
    }

    override fun open(file: MappedTree.Node, offset: Long, length: Long): InputStream {
        val live = begin()
        val handle = try {
            if (strict && (!RemotePaths.containsDescendant(place.root, file.id) ||
                    live.sftp.canonicalize(file.id) != file.id || live.sftp.lstat(file.id).type != FileMode.Type.REGULAR))
                throw IOException(tr("storage.sftp_read_tree.sftp_file_is_outside_the_reviewed_root",
                    "SFTP file is outside the reviewed root"))
            live.sftp.open(file.id, EnumSet.of(OpenMode.READ))
        }
            catch (failure: Exception) {
                end()
                if (strict || live.ssh.isConnected) throw failure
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
