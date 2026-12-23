package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.EnumSet
import java.util.UUID
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException

/**
 * Copies finished files into one folder it creates itself, and can continue after any interruption. A file appears
 * under its own name only when complete, is never replaced, and counts as delivered only after a second connection
 * has read every byte back. [save] records each step before the server can act on it.
 */
internal class SftpFolderDelivery(
    private val connect: () -> SSHClient, private val root: String, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    /** [read] lends the verified local bytes and their SHA-256. */
    class Member(val path: List<String>, val size: Long, val read: ((InputStream, String) -> Unit) -> Unit) {
        val key = path.joinToString("/")
    }

    enum class Folder { NONE, INTENDED, CREATED }

    data class State(
        val folder: Folder = Folder.NONE,
        /** An unfinished upload under a private name. Only this exact file may be continued or removed again. */
        val part: String? = null,
        /** The member [part] holds the start of, so a later run can continue it. */
        val partOf: String? = null,
        /** Digest of each file about to take, or holding, its final name. */
        val sent: Map<String, String> = emptyMap(),
        val verified: Set<String> = emptySet(),
        /** WebDAV only: this server was seen to continue [part], so an interrupted one is worth keeping. */
        val appends: Boolean = false,
        /** WebDAV only: the server was asked for a folder that collects the pieces of [part]. */
        val pieces: Boolean = false,
        /** WebDAV only: the server was asked to join the pieces of [part], and may have done so. */
        val joining: Boolean = false
    ) {
        init { require(part == null || part.startsWith(".chunks-") && '/' !in part &&
            (part.endsWith(".part") || part.endsWith(WebDavFolderDelivery.PRIVATE_SUFFIX))) }
    }

    /** Something on the server differs from what this delivery recorded. Trying again cannot settle it. */
    class Conflict(message: String) : Exception(message)

    private val folder = "$root/$name"

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) = connection { sftp ->
        val path = "$folder/${from.part ?: return@connection}"
        if (kind(sftp, path) == FileMode.Type.REGULAR) allowed("remove the unfinished file") { sftp.rm(path) }
        if (kind(sftp, path) != null) throw Conflict("$path is no longer the file Chunks was writing.")
    }

    /** An [IOException] may be tried again with the last saved state. */
    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        var state = from
        fun record(next: State) { save(next); state = next }
        var settled = 0L
        connection { writer ->
            if (state.folder != Folder.CREATED) {
                if (kind(writer, root) != FileMode.Type.DIRECTORY) throw Conflict("The folder $root is not on the server.")
                if (kind(writer, folder) != null) throw Conflict("$folder already exists. Nothing in it was changed.")
                active()
                record(state.copy(folder = Folder.INTENDED))
                allowed("create a folder there") { writer.mkdir(folder) }
                record(state.copy(folder = Folder.CREATED))
            } else if (kind(writer, folder) != FileMode.Type.DIRECTORY) throw Conflict("$folder is no longer on the server.")
            fun discardPart() {
                val old = state.part ?: return
                if (kind(writer, "$folder/$old") == FileMode.Type.REGULAR) writer.rm("$folder/$old")
                record(state.copy(part = null, partOf = null))
            }
            // An unfinished file is kept only while its member still has to be sent.
            if (state.partOf == null || members.none { it.key == state.partOf && it.key !in state.verified } ||
                kind(writer, "$folder/${state.partOf}") != null) discardPart()
            val folders = HashSet<String>()
            connection { reader ->
                for (member in members) {
                    val before = settled
                    if (member.key !in state.verified) {
                        val target = "$folder/${member.key}"
                        val known = state.sent[member.key]
                        when (kind(writer, target)) {
                            null -> {
                                // Another member's unfinished file must not be forgotten by this upload.
                                if (state.partOf != member.key) discardPart()
                                parents(writer, member, folders)
                                if (!upload(writer, member, target, { state }, ::record) { progress(before + it) }) {
                                    discardPart()
                                    upload(writer, member, target, { state }, ::record) { progress(before + it) }
                                }
                            }
                            FileMode.Type.REGULAR -> if (known == null)
                                throw Conflict("$target was put there by something else.")
                            else -> throw Conflict("$target is not a file.")
                        }
                        progress(before + member.size)
                        if (digest(reader, target, member.size) != state.sent[member.key])
                            throw Conflict("The server's copy of ${member.key} is different.")
                        record(state.copy(verified = state.verified + member.key))
                    }
                    settled += member.size
                    progress(settled)
                }
            }
        }
        active()
        return state
    }

    /**
     * Sends one file under its private name, then gives it its own. What an earlier run already sent is compared
     * with this device's bytes first; false means it differs and the whole file has to be sent again.
     */
    private fun upload(sftp: SFTPClient, member: Member, target: String, state: () -> State, record: (State) -> Unit,
                       progress: (Long) -> Unit): Boolean {
        var usable = true
        member.read { input, sha256 ->
            val kept = state().part?.takeIf { state().partOf == member.key }
            val held = kept?.let { heldSize(sftp, "$folder/$it") }
            val part = kept?.takeIf { held != null }
                ?: (".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part")
            if (held == null) record(state().copy(part = part, partOf = member.key))
            val path = "$folder/$part"
            val modes = if (held == null) EnumSet.of(OpenMode.WRITE, OpenMode.CREAT, OpenMode.EXCL)
                else EnumSet.of(OpenMode.READ, OpenMode.WRITE)
            allowed("write there") { sftp.open(path, modes) }.use { file ->
                val buffer = ByteArray(BLOCK)
                var sent = 0L
                if (held != null) {
                    if (held > member.size || !same(file, input, held, progress)) { usable = false; return@use }
                    sent = held
                }
                val output = file.RemoteFileOutputStream(sent, UNCONFIRMED)
                while (sent < member.size) {
                    active()
                    val count = input.read(buffer, 0, minOf(member.size - sent, BLOCK.toLong()).toInt())
                    if (count <= 0) throw IOException("The file on this device changed")
                    output.write(buffer, 0, count)
                    sent += count
                    progress(sent)
                }
                // Collects every outstanding reply, including a full disk or quota.
                output.flush()
            }
            if (!usable) return@read
            active()
            record(state().copy(sent = state().sent + (member.key to sha256)))
            // SFTP v3 rename does not replace, so a name taken meanwhile is a failure rather than a loss.
            sftp.rename(path, target)
            record(state().copy(part = null, partOf = null))
        }
        return usable
    }

    private fun heldSize(sftp: SFTPClient, path: String): Long? = try {
        val stored = sftp.lstat(path)
        if (stored.type != FileMode.Type.REGULAR || !stored.has(FileAttributes.Flag.SIZE))
            throw Conflict("$path is no longer the file Chunks was writing.")
        stored.size
    } catch (failure: SFTPException) {
        if (failure.statusCode != Response.StatusCode.NO_SUCH_FILE && failure.statusCode != Response.StatusCode.NO_SUCH_PATH)
            throw failure
        null
    }

    /** Reads the first [length] bytes from both sides, leaving [input] at that position. */
    private fun same(file: net.schmizz.sshj.sftp.RemoteFile, input: InputStream, length: Long,
                     progress: (Long) -> Unit): Boolean {
        val remote = file.ReadAheadRemoteFileInputStream(READS)
        val theirs = ByteArray(BLOCK)
        val ours = ByteArray(BLOCK)
        var at = 0L
        while (at < length) {
            active()
            val count = remote.read(theirs, 0, minOf(length - at, BLOCK.toLong()).toInt())
            if (count <= 0) return false
            var filled = 0
            while (filled < count) {
                val read = input.read(ours, filled, count - filled)
                if (read <= 0) throw IOException("The file on this device changed")
                filled += read
            }
            for (index in 0 until count) if (theirs[index] != ours[index]) return false
            at += count
            progress(at)
        }
        return true
    }

    private fun parents(sftp: SFTPClient, member: Member, known: MutableSet<String>) {
        var path = folder
        for (segment in member.path.dropLast(1)) {
            path += "/$segment"
            if (!known.add(path)) continue
            active()
            when (kind(sftp, path)) {
                null -> sftp.mkdir(path)
                FileMode.Type.DIRECTORY -> Unit
                else -> throw Conflict("$path is not a folder.")
            }
        }
    }

    private fun digest(sftp: SFTPClient, path: String, size: Long): String {
        val attributes = sftp.lstat(path)
        if (attributes.type != FileMode.Type.REGULAR || attributes.has(FileAttributes.Flag.SIZE) && attributes.size != size)
            throw Conflict("The server's copy at $path is different.")
        val digest = MessageDigest.getInstance("SHA-256")
        sftp.open(path, EnumSet.of(OpenMode.READ)).use { file ->
            val input = file.ReadAheadRemoteFileInputStream(READS)
            val buffer = ByteArray(BLOCK)
            var total = 0L
            while (true) {
                active()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > size) throw Conflict("The server's copy at $path is longer.")
                digest.update(buffer, 0, count)
            }
            if (total != size) throw Conflict("The server's copy at $path is shorter.")
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun kind(sftp: SFTPClient, path: String): FileMode.Type? = try { sftp.lstat(path).type }
        catch (failure: SFTPException) {
            when (failure.statusCode) {
                Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> null
                Response.StatusCode.PERMISSION_DENIED -> throw Conflict("The account may not read $path.")
                else -> throw failure
            }
        }

    private fun <T> allowed(what: String, action: () -> T): T = try { action() } catch (failure: SFTPException) {
        if (failure.statusCode == Response.StatusCode.PERMISSION_DENIED) throw Conflict("The account may not $what.")
        throw failure
    }

    private fun <T> connection(action: (SFTPClient) -> T): T {
        active()
        return connect().use { ssh -> ssh.newSFTPClient().use(action) }
    }

    private fun active() { if (!current()) throw IOException("Delivery paused") }

    private companion object {
        const val BLOCK = 32 * 1024
        const val UNCONFIRMED = 32
        const val READS = 16
    }
}
