package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Entry
import java.io.IOException
import java.util.UUID

/**
 * The WebDAV counterpart of [SftpFolderDelivery], recording the same [State]: it creates one folder itself, gives a
 * file its own name only when complete, never replaces one, and counts it only after reading every byte back. An
 * interrupted upload is removed and sent again; only the private name recorded for it is ever deleted.
 */
internal class WebDavFolderDelivery(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        var state = from
        fun record(next: State) { save(next); state = next }
        if (entry(emptyList()) != Entry.FOLDER) throw Conflict("The folder ${place.collection} is not on the server.")
        if (state.folder != Folder.CREATED) {
            if (entry(listOf(name)) != null) throw Conflict("$name already exists there. Nothing in it was changed.")
            record(state.copy(folder = Folder.INTENDED))
            if (!server.makeFolder(place, listOf(name), current)) throw IOException("The folder was not created.")
            record(state.copy(folder = Folder.CREATED))
        } else if (entry(listOf(name)) != Entry.FOLDER) throw Conflict("$name is no longer on the server.")
        fun discardPart() {
            val old = state.part ?: return
            if (entry(listOf(name, old)) == Entry.FILE && !server.delete(place, listOf(name, old), current))
                throw IOException("An unfinished upload could not be removed.")
            record(state.copy(part = null, partOf = null))
        }
        discardPart()
        val folders = HashSet<List<String>>()
        var settled = 0L
        for (member in members) {
            val before = settled
            if (member.key !in state.verified) {
                val target = listOf(name) + member.path
                when (entry(target)) {
                    null -> {
                        discardPart()
                        parents(target, folders)
                        upload(member, target, { state }, ::record) { progress(before + it) }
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

    private fun upload(member: Member, target: List<String>, state: () -> State, record: (State) -> Unit,
                       progress: (Long) -> Unit) {
        val part = ".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part"
        record(state().copy(part = part, partOf = member.key))
        member.read { input, sha256 ->
            active()
            if (!server.put(place, listOf(name, part), input, member.size, progress, current))
                throw IOException("The server did not accept the upload.")
            record(state().copy(sent = state().sent + (member.key to sha256)))
            if (!server.move(place, listOf(name, part), target, current))
                throw IOException("The server did not give the file its name.")
            record(state().copy(part = null, partOf = null))
        }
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
}
