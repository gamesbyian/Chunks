package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Entry
import java.io.IOException
import java.io.InputStream
import java.util.UUID

/**
 * The WebDAV counterpart of [SftpFolderDelivery], recording the same [State]: it creates one folder itself, gives a
 * file its own name only when complete, never replaces one, and counts it only after reading every byte back. A large
 * file is sent in pieces to Nextcloud and ownCloud, or in ranges when the server accepts them, so an interrupted one
 * continues and its bytes there are compared. Elsewhere it is removed and sent again. Only the private name recorded for it is ever deleted.
 */
internal class WebDavFolderDelivery(
    private val server: WebDavDelivery, private val place: WebDavPlace, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    private var state = State()
    private val ranges = WebDavRangedUpload(server, place, current)
    private val pieces = WebDavPieceUpload(server, place, current)

    private fun record(next: State) { save(next); state = next }

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) {
        val path = listOf(name, from.part ?: return)
        val dropped = dropPieces(from)
        when (entry(path)) {
            // The server may have been joining them just now. Without its pieces it cannot finish, but the end of an
            // almost finished one could still appear, so only the next look can say that nothing is left.
            null -> if (dropped && from.joining) throw IOException("The unfinished file may still appear.")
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
        val dropped = dropPieces(state)
        val found = entry(listOf(name, old))
        // As in [discard]: its name is forgotten only after a second look.
        if (found == null && dropped && state.joining) throw IOException("The unfinished file may still appear.")
        if (found == Entry.FILE && !server.delete(place, listOf(name, old), current))
            throw IOException("An unfinished upload could not be removed.")
        record(state.copy(part = null, partOf = null, appends = false, joining = false))
    }

    /** Removes the pieces of [from]. Without any recorded, an upload area that does not answer is no reason to stop. */
    private fun dropPieces(from: State): Boolean {
        val path = listOf(name, from.part ?: return false)
        return try {
            pieces.drop(path)
        } catch (error: IOException) {
            if (error is WebDavDelivery.SignInRefused || from.appends && !inRangesAlready(from)) throw error
            active()
            false
        }
    }

    private fun begin(member: Member) {
        val part = ".chunks-" + UUID.randomUUID().toString().replace("-", "") + PRIVATE_SUFFIX
        record(state.copy(part = part, partOf = member.key, appends = false, joining = false))
    }

    private fun upload(member: Member, target: List<String>, progress: (Long) -> Unit) {
        while (pieces.suits(member.size) || ranges.suits(member.size)) {
            var sent = false
            member.read { input, sha256 ->
                sent = if (pieces.suits(member.size) && !inRangesAlready(state)) inPieces(member, input, sha256, progress)
                    else inRanges(member, input, progress)
                if (sent) named(member, target, sha256)
            }
            if (sent) return
            // Either the kept file could not be continued, or this server does not take part of a file this way.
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
        record(state.copy(part = null, partOf = null, appends = false, joining = false))
    }

    /** An unfinished file at its private name was continued by ranges; pieces are kept elsewhere until all are there. */
    private fun inRangesAlready(from: State) = from.part != null && from.appends && !from.joining &&
        server.size(place, listOf(name, from.part), current) != null

    /** False when the file has to be sent again from its start. */
    private fun inRanges(member: Member, input: InputStream, progress: (Long) -> Unit): Boolean {
        val held = if (state.part == null) null else server.size(place, partPath(), current) ?: return false
        if (held == null) begin(member)
        else if (held !in 1..member.size || !ranges.matches(partPath(), input, held)) return false
        return ranges.send(partPath(), input, member.size, held, state.appends,
            { record(state.copy(appends = true)) }, progress)
    }

    /** False when the file has to be sent again from its start. */
    private fun inPieces(member: Member, input: InputStream, sha256: String, progress: (Long) -> Unit): Boolean {
        if (state.part == null) begin(member)
        var pending = state.joining
        return when (pieces.send(partPath(), input, member.size, state.appends,
            { pending = false; record(state.copy(appends = true, joining = false)) },
            { record(state.copy(joining = true)) }, progress)) {
            WebDavPieceUpload.Sent.WHOLE -> true
            WebDavPieceUpload.Sent.CONTINUED -> server.digest(place, partPath(), member.size, current) == sha256
            WebDavPieceUpload.Sent.NO -> {
                // Only an earlier request without an answer could still join them; this one was refused.
                if (state.joining && !pending) record(state.copy(joining = false))
                false
            }
        }
    }

    private fun partPath() = listOf(name, requireNotNull(state.part))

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

    companion object {
        /** Nextcloud always refuses names ending in `.part`, which it uses itself. */
        const val PRIVATE_SUFFIX = ".partial"
    }
}
