package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Entry
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * The WebDAV counterpart of [SftpFolderDelivery], recording the same [State]: it creates one folder itself, gives a
 * file its own name only when complete, never replaces one, and counts it only after reading every byte back. A large
 * file is sent in ranges when the server accepts them, so an interrupted one continues after its bytes there are
 * compared. Elsewhere it is removed and sent again. Only the private name recorded for it is ever deleted.
 */
internal class WebDavFolderDelivery(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    private var state = State()
    /** False once this server refused or ignored a range. */
    private var ranges = true

    private fun record(next: State) { save(next); state = next }

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) {
        val path = listOf(name, from.part ?: return)
        when (entry(path)) {
            null -> Unit
            Entry.FILE -> if (!server.delete(place, path, current)) throw IOException("The unfinished file was not removed.")
            Entry.FOLDER -> throw Conflict("${from.part} is no longer the file Chunks was writing.")
        }
    }

    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        state = from
        if (entry(emptyList()) != Entry.FOLDER) throw Conflict("The folder ${place.collection} is not on the server.")
        if (state.folder != Folder.CREATED) {
            if (entry(listOf(name)) != null) throw Conflict("$name already exists there. Nothing in it was changed.")
            record(state.copy(folder = Folder.INTENDED))
            if (!server.makeFolder(place, listOf(name), current)) throw IOException("The folder was not created.")
            record(state.copy(folder = Folder.CREATED))
        } else if (entry(listOf(name)) != Entry.FOLDER) throw Conflict("$name is no longer on the server.")
        // An unfinished file is kept only where it can be continued and its member still has to be sent.
        val waiting = members.firstOrNull { it.key == state.partOf && it.key !in state.verified }
        if (!state.appends || waiting == null || entry(listOf(name) + waiting.path) != null) discardPart()
        val folders = HashSet<List<String>>()
        var settled = 0L
        for (member in members) {
            val before = settled
            if (member.key !in state.verified) {
                val target = listOf(name) + member.path
                when (entry(target)) {
                    null -> {
                        if (state.partOf != member.key) discardPart()
                        parents(target, folders)
                        upload(member, target) { progress(before + it) }
                    }
                    Entry.FILE -> if (member.key !in state.sent)
                        throw Conflict("${member.key} was put there by something else.")
                    Entry.FOLDER -> throw Conflict("${member.key} is not a file.")
                }
                progress(before + member.size)
                if (server.digest(place, target, member.size, current) != state.sent[member.key])
                    throw Conflict("The server's copy of ${member.key} is different.")
                record(state.copy(verified = state.verified + member.key))
            }
            settled += member.size
            progress(settled)
        }
        active()
        return state
    }

    private fun discardPart() {
        val old = state.part ?: return
        if (entry(listOf(name, old)) == Entry.FILE && !server.delete(place, listOf(name, old), current))
            throw IOException("An unfinished upload could not be removed.")
        record(state.copy(part = null, partOf = null, appends = false))
    }

    private fun begin(member: Member) {
        val part = ".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part"
        record(state.copy(part = part, partOf = member.key, appends = false))
    }

    private fun upload(member: Member, target: List<String>, progress: (Long) -> Unit) {
        while (ranges && member.size >= RANGED_FROM) {
            var sent = false
            member.read { input, sha256 ->
                sent = inRanges(member, input, progress)
                if (sent) named(member, target, sha256)
            }
            if (sent) return
            // Either the kept file could not be continued, or this server takes no ranges.
            discardPart()
        }
        discardPart()
        begin(member)
        member.read { input, sha256 ->
            active()
            if (!server.put(place, listOf(name, requireNotNull(state.part)), input, member.size, progress, current))
                throw IOException("The server did not accept the upload.")
            named(member, target, sha256)
        }
    }

    private fun named(member: Member, target: List<String>, sha256: String) {
        active()
        record(state.copy(sent = state.sent + (member.key to sha256)))
        if (!server.move(place, listOf(name, requireNotNull(state.part)), target, current))
            throw IOException("The server did not give the file its name.")
        record(state.copy(part = null, partOf = null, appends = false))
    }

    /** False when the file has to be sent again from its start, with [ranges] cleared if ranges are the reason. */
    private fun inRanges(member: Member, input: InputStream, progress: (Long) -> Unit): Boolean {
        val held = if (state.part == null) null else server.size(place, partPath(), current) ?: return false
        var at = held ?: 0L
        if (held != null) {
            if (held !in 1..member.size || server.digest(place, partPath(), held, current) != digest(input, held))
                return false
        } else {
            begin(member)
            if (!server.put(place, partPath(), input, FIRST, progress, current))
                throw IOException("The server did not accept the upload.")
            at = FIRST
        }
        while (at < member.size) {
            active()
            // A small range first: a server that ignores ranges would replace the file with whatever it is sent.
            val length = minOf(member.size - at, if (state.appends) RANGE else PROBE)
            val start = at
            val accepted = try {
                server.append(place, partPath(), input, at, length, member.size, { progress(start + it) }, current)
            } catch (error: IOException) {
                // Some servers fail or hang up on a range. Before one has worked, send the whole file instead.
                if (state.appends || error is WebDavDelivery.SignInRefused) throw error
                active()
                false
            }
            // After one has worked, an error is not a reason to give up the bytes already there.
            if (!accepted && state.appends) throw IOException("The server did not accept the upload.")
            if (!accepted || server.size(place, partPath(), current) != at + length) {
                ranges = false
                return false
            }
            at += length
            if (!state.appends) record(state.copy(appends = true))
        }
        return true
    }

    private fun partPath() = listOf(name, requireNotNull(state.part))

    private fun digest(input: InputStream, length: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(64 * 1024)
        var left = length
        while (left > 0) {
            active()
            val count = input.read(block, 0, minOf(left, block.size.toLong()).toInt())
            if (count <= 0) throw IOException("The file on this device changed")
            digest.update(block, 0, count)
            left -= count
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private fun parents(target: List<String>, known: MutableSet<List<String>>) {
        for (depth in 2 until target.size) {
            val path = target.take(depth)
            if (path in known) continue
            when (entry(path)) {
                null -> if (!server.makeFolder(place, path, current)) throw IOException("A folder was not created.")
                Entry.FOLDER -> Unit
                Entry.FILE -> throw Conflict("${path.drop(1).joinToString("/")} is not a folder.")
            }
            known.add(path)
        }
    }

    private fun entry(path: List<String>): Entry? {
        active()
        return server.entry(place, path, current)
    }

    private fun active() { if (!current()) throw IOException("Delivery paused") }

    private companion object {
        /** Sent whole, because a server can drop everything of an interrupted new file. */
        const val FIRST = 1L shl 20
        const val PROBE = 64L * 1024
        const val RANGE = 64L shl 20
        const val RANGED_FROM = 4L shl 20
    }
}
