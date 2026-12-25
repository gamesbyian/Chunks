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
 * under its own name only when complete, is replaced only as [DeliveredNames] allows, and counts as delivered only
 * after a second connection has read every byte back. [save] records each step before the server can act on it.
 */
internal class SftpFolderDelivery(
    private val connect: () -> SSHClient, private val root: String, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    /** [read] lends the verified bytes and their SHA-256, which is empty when it is learned while sending ([Learned]). */
    class Member(val path: List<String>, val size: Long, val read: ((InputStream, String) -> Unit) -> Unit) {
        val key = path.joinToString("/")
    }

    /** The member's bytes, and their SHA-256 once every one of them was read. */
    class Learned(private val input: InputStream, private val known: String, private val size: Long) : InputStream() {
        private val digest = MessageDigest.getInstance("SHA-256")
        private var count = 0L
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }
        override fun read(target: ByteArray, offset: Int, length: Int): Int = input.read(target, offset, length).also {
            if (it > 0 && known.isEmpty()) { digest.update(target, offset, it); count += it }
        }
        fun sha256(): String = known.ifEmpty {
            if (count != size) throw IOException("The file was not read completely")
            (digest.clone() as MessageDigest).digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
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
        val joining: Boolean = false,
        /** Different files found under members' names, for review. */
        val held: Map<String, Held> = emptyMap(),
        /** Members of [held] whose exact file was approved for replacement. */
        val replace: Set<String> = emptySet(),
        /** Private name of the approved old file of [asideOf], kept until the new one was read back. */
        val aside: String? = null,
        val asideOf: String? = null,
        /** [SafFolderDelivery] only: how much of [part] was written, and the digest of exactly those bytes. */
        val partHeld: Held? = null,
        /** [SafFolderDelivery] only: the folder's app could not continue a file, so none is kept to continue. */
        val restarts: Boolean = false
    ) {
        /** Grows with every finished file and with what an unfinished one can continue from. */
        val progress: Long get() = (verified.size.toLong() shl 44) + (partHeld?.takeIf { part != null }?.size ?: 0).coerceIn(0, (1L shl 44) - 1)

        init { require(part == null || part.startsWith(".chunks-") && '/' !in part &&
            (part.endsWith(".part") || part.endsWith(WebDavFolderDelivery.PRIVATE_SUFFIX)))
            require((aside == null) == (asideOf == null) && (aside == null || aside.startsWith(".chunks-") && '/' !in aside &&
                aside.endsWith(".old")) && held.keys.containsAll(replace)) }
    }

    /** One file as it was on the server. */
    data class Held(val size: Long, val sha256: String)

    /** Something on the server differs from what this delivery recorded. Trying again cannot settle it. */
    class Conflict(message: String) : Exception(message)

    private val folder = "$root/$name"

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) = connection { sftp ->
        from.part?.let { part ->
            val path = "$folder/$part"
            if (kind(sftp, path) == FileMode.Type.REGULAR) allowed("remove the unfinished file") { sftp.rm(path) }
            if (kind(sftp, path) != null) throw Conflict("$path is no longer the file Chunks was writing.")
        }
        if (!DeliveredNames(files(sftp, sftp), { from }, {}).restore())
            throw Conflict("A replaced copy of ${from.asideOf} is still there as ${from.aside}.")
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
            val folders = HashSet<String>()
            connection { reader ->
                val names = DeliveredNames(files(writer, reader), { state }, ::record)
                // An unfinished file is kept only while its member still has to be sent.
                val partOf = state.partOf
                if (partOf == null || members.none { it.key == partOf && it.key !in state.verified } ||
                    !names.mayBeTaken(partOf) && kind(writer, "$folder/$partOf") != null) discardPart()
                if (members.none { it.key == state.asideOf }) names.restore()
                for (member in members) {
                    val before = settled
                    if (member.key !in state.verified) {
                        names.settle(member, ::discardPart) {
                            // Another member's unfinished file must not be forgotten by this upload.
                            if (state.partOf != member.key) discardPart()
                            parents(writer, member, folders)
                            if (!upload(writer, member, names, { state }, ::record) { progress(before + it) }) {
                                discardPart()
                                upload(writer, member, names, { state }, ::record) { progress(before + it) }
                            }
                            progress(before + member.size)
                        }
                    }
                    settled += member.size
                    progress(settled)
                }
                names.finish()
            }
        }
        active()
        return state
    }

    /**
     * Sends one file under its private name, then gives it its own. What an earlier run already sent is compared
     * with this device's bytes first; false means it differs and the whole file has to be sent again.
     */
    private fun upload(sftp: SFTPClient, member: Member, names: DeliveredNames, state: () -> State, record: (State) -> Unit,
                       progress: (Long) -> Unit): Boolean {
        var usable = true
        member.read { source, sha256 ->
            val input = Learned(source, sha256, member.size)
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
            record(state().copy(sent = state().sent + (member.key to input.sha256())))
            names.makeRoom(member)
            // SFTP v3 rename does not replace, so a name taken meanwhile is a failure rather than a loss.
            sftp.rename(path, "$folder/${member.key}")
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

    private fun files(writer: SFTPClient, reader: SFTPClient) = object : DeliveredNames.Files {
        private fun at(path: List<String>) = "$folder/${path.joinToString("/")}"
        override fun held(path: List<String>, expected: Long): Held? {
            active()
            return when (kind(writer, at(path))) {
                null -> null
                FileMode.Type.REGULAR -> read(reader, at(path))
                else -> throw Conflict("${at(path)} is not a file.")
            }
        }
        override fun move(from: List<String>, to: List<String>) {
            active()
            allowed("rename files there") { writer.rename(at(from), at(to)) }
        }
        override fun remove(path: List<String>) {
            active()
            allowed("remove files there") { writer.rm(at(path)) }
        }
    }

    private fun read(sftp: SFTPClient, path: String): Held {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        sftp.open(path, EnumSet.of(OpenMode.READ)).use { file ->
            val input = file.ReadAheadRemoteFileInputStream(READS)
            val buffer = ByteArray(BLOCK)
            while (true) {
                active()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                digest.update(buffer, 0, count)
            }
        }
        return Held(total, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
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
