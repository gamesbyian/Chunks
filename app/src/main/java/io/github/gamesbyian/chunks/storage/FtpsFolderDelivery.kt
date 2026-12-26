package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FtpsClient.Kind
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Held
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Learned
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * The FTPS counterpart of [SftpFolderDelivery], recording the same [State]: it creates one folder itself, continues an
 * unfinished file after comparing its bytes, gives a file its own name only when complete, replaces one only as
 * [DeliveredNames] allows, and counts it only after reading every byte back. FTP has no rename that refuses to replace,
 * so the name is looked up right before.
 */
internal class FtpsFolderDelivery(
    private val connect: () -> FtpsClient, private val root: String, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    private val folder = "$root/$name"
    private var state = State()
    private fun record(next: State) { save(next); state = next }

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) = connection { server ->
        state = from
        from.part?.let { part ->
            val path = "$folder/$part"
            if (server.kind(path) == Kind.FILE) server.remove(path)
            if (server.kind(path) != null) throw Conflict("$path is no longer the file Chunks was writing.")
        }
        if (!DeliveredNames(files(server), { state }, { state = it }).restore())
            throw Conflict("A replaced copy of ${from.asideOf} is still there as ${from.aside}.")
    }

    /** An [IOException] may be tried again with the last saved state. */
    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        state = from
        var settled = 0L
        connection { server ->
            if (state.folder != Folder.CREATED) {
                if (server.kind(root) != Kind.FOLDER) throw Conflict("The folder $root is not on the server.")
                if (server.kind(folder) != null) throw Conflict("$folder already exists. Nothing in it was changed.")
                active()
                record(state.copy(folder = Folder.INTENDED))
                allowed("create a folder there") { server.makeFolder(folder) }
                record(state.copy(folder = Folder.CREATED))
            } else if (server.kind(folder) != Kind.FOLDER) throw Conflict("$folder is no longer on the server.")
            fun discardPart() {
                val old = state.part ?: return
                if (server.kind("$folder/$old") == Kind.FILE) server.remove("$folder/$old")
                record(state.copy(part = null, partOf = null))
            }
            val folders = HashSet<String>()
            val names = DeliveredNames(files(server), { state }, ::record)
            // An unfinished file is kept only while its member still has to be sent.
            val partOf = state.partOf
            if (partOf == null || members.none { it.key == partOf && it.key !in state.verified } ||
                !names.mayBeTaken(partOf) && server.kind("$folder/$partOf") != null) discardPart()
            if (members.none { it.key == state.asideOf }) names.restore()
            for (member in members) {
                val before = settled
                if (member.key !in state.verified) names.settle(member, ::discardPart) {
                    // Another member's unfinished file must not be forgotten by this upload.
                    if (state.partOf != member.key) discardPart()
                    parents(server, member, folders)
                    if (!upload(server, member, names) { progress(before + it) }) {
                        discardPart()
                        upload(server, member, names) { progress(before + it) }
                    }
                    progress(before + member.size)
                }
                settled += member.size
                progress(settled)
            }
            names.finish()
        }
        active()
        return state
    }

    /**
     * Sends one file under its private name, then gives it its own. What an earlier run already sent is compared
     * with this device's bytes first; false means it differs and the whole file has to be sent again.
     */
    private fun upload(server: FtpsClient, member: Member, names: DeliveredNames, progress: (Long) -> Unit): Boolean {
        var usable = true
        member.read { source, sha256 ->
            val input = Learned(source, sha256, member.size)
            val kept = state.part?.takeIf { state.partOf == member.key }?.takeIf { part ->
                when (server.kind("$folder/$part")) {
                    Kind.FILE -> true
                    null -> false
                    Kind.FOLDER -> throw Conflict("$folder/$part is no longer the file Chunks was writing.")
                }
            }
            val part = kept ?: (".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part")
            if (kept == null) record(state.copy(part = part, partOf = member.key))
            val path = "$folder/$part"
            val held = if (kept == null) 0L else server.size(path)
            if (held > member.size || held > 0 && !same(server, path, input, held, progress)) { usable = false; return@read }
            if (kept == null || held < member.size) allowed("write there") {
                server.write(path, append = held > 0) { output ->
                    val buffer = ByteArray(BLOCK)
                    var sent = held
                    while (sent < member.size) {
                        active()
                        val count = input.read(buffer, 0, minOf(member.size - sent, BLOCK.toLong()).toInt())
                        if (count <= 0) throw IOException("The file on this device changed")
                        output.write(buffer, 0, count)
                        sent += count
                        progress(sent)
                    }
                }
            }
            active()
            if (server.size(path) != member.size) throw IOException("The server has another size")
            record(state.copy(sent = state.sent + (member.key to input.sha256())))
            names.makeRoom(member)
            move(server, path, "$folder/${member.key}")
            record(state.copy(part = null, partOf = null))
        }
        return usable
    }

    /** Reads the first [length] bytes from both sides, leaving [input] at that position. */
    private fun same(server: FtpsClient, path: String, input: InputStream, length: Long, progress: (Long) -> Unit): Boolean {
        var equal = true
        server.read(path) { remote ->
            val theirs = ByteArray(BLOCK)
            val ours = ByteArray(BLOCK)
            var at = 0L
            while (equal && at < length) {
                active()
                val count = remote.read(theirs, 0, minOf(length - at, BLOCK.toLong()).toInt())
                if (count <= 0) throw IOException("The unfinished file was not read completely")
                var filled = 0
                while (filled < count) {
                    val read = input.read(ours, filled, count - filled)
                    if (read <= 0) throw IOException("The file on this device changed")
                    filled += read
                }
                for (index in 0 until count) if (theirs[index] != ours[index]) equal = false
                at += count
                progress(at)
            }
            equal && remote.read() < 0
        }
        return equal
    }

    private fun parents(server: FtpsClient, member: Member, known: MutableSet<String>) {
        var path = folder
        for (segment in member.path.dropLast(1)) {
            path += "/$segment"
            if (!known.add(path)) continue
            active()
            when (server.kind(path)) {
                null -> allowed("create a folder there") { server.makeFolder(path) }
                Kind.FOLDER -> Unit
                Kind.FILE -> throw Conflict("$path is not a folder.")
            }
        }
    }

    private fun move(server: FtpsClient, from: String, to: String) {
        active()
        if (server.kind(to) != null) throw Conflict("$to was put there by something else.")
        allowed("rename files there") { server.rename(from, to) }
    }

    private fun files(server: FtpsClient) = object : DeliveredNames.Files {
        private fun at(path: List<String>) = "$folder/${path.joinToString("/")}"
        override fun held(path: List<String>, expected: Long): Held? {
            active()
            return when (server.kind(at(path))) {
                null -> null
                Kind.FILE -> digest(server, at(path))
                Kind.FOLDER -> throw Conflict("${at(path)} is not a file.")
            }
        }
        override fun move(from: List<String>, to: List<String>) = move(server, at(from), at(to))
        override fun remove(path: List<String>) {
            active()
            allowed("remove files there") { server.remove(at(path)) }
        }
    }

    private fun digest(server: FtpsClient, path: String): Held {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = server.size(path)
        var total = 0L
        // Some servers end the connection of an empty file before it is encrypted, and there is nothing to read.
        if (size > 0) server.read(path) { input ->
            val buffer = ByteArray(BLOCK)
            while (true) {
                active()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                digest.update(buffer, 0, count)
            }
            true
        }
        if (total != size) throw IOException("The file was not read completely")
        return Held(total, digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }

    /** 550 and 553 are the server's own no. A full disk or a busy server may answer differently later. */
    private fun <T> allowed(what: String, action: () -> T): T = try { action() } catch (refused: FtpsClient.Refused) {
        if (refused.code == 550 || refused.code == 553) throw Conflict("The account may not $what.")
        throw refused
    }

    private fun <T> connection(action: (FtpsClient) -> T): T {
        active()
        return connect().use { action(it.open()) }
    }

    private fun active() { if (!current()) throw IOException("Delivery paused") }

    private companion object { const val BLOCK = 32 * 1024 }
}
