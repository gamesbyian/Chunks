package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.FolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.FolderDelivery.Held
import io.github.gamesbyian.chunks.storage.FolderDelivery.Member
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import io.github.gamesbyian.chunks.storage.WebDavDelivery.Entry
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

/**
 * The WebDAV counterpart of [SftpFolderDelivery], recording the same [State]: it creates one folder itself, gives a
 * file its own name only when complete, replaces one only as [DeliveredNames] allows, and counts it only after reading every byte back. A large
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
    private val names = DeliveredNames(object : DeliveredNames.Files {
        override fun held(path: List<String>, expected: Long): Held? {
            active()
            val at = listOf(name) + path
            if ((entry(at) ?: return null) != Entry.FILE) throw Conflict(tr("common.is_not_a_file_2",
                "{path} is not a file.",
                path.joinToString("/")))
            // Some servers do not report a size.
            val size = server.size(place, at, current) ?: expected
            return Held(size, server.digest(place, at, size, current)
                ?: throw Conflict(tr("storage.web_dav_folder_delivery.the_servers_copy_of_is_different_or",
                    "The server's copy of {path} is different or still changing.",
                    path.joinToString("/"))))
        }
        override fun move(from: List<String>, to: List<String>) {
            active()
            if (!server.move(place, listOf(name) + from, listOf(name) + to, current))
                throw IOException(tr("storage.web_dav_folder_delivery.the_server_did_not_move_the_earlier",
                    "The server did not move the earlier file."))
        }
        override fun remove(path: List<String>) {
            active()
            if (!server.delete(place, listOf(name) + path, current)) throw IOException(tr("storage.web_dav_folder_delivery.the_replaced_file_was_not_removed",
                "The replaced file was not removed."))
        }
    }, { state }, ::record)

    private fun record(next: State) { save(next); state = next }

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) {
        from.part?.let { discard(from, listOf(name, it)) }
        state = from
        if (!names.restore()) throw Conflict(tr("common.a_replaced_copy_of_is_still_there",
            "A replaced copy of {asideOf} is still there as {aside}.",
            from.asideOf, from.aside))
    }

    private fun discard(from: State, path: List<String>) {
        val dropped = from.pieces && pieces.drop(path)
        when (entry(path)) {
            // The server may have been joining them just now. Without its pieces it cannot finish, but the end of an
            // almost finished one could still appear, so only the next look can say that nothing is left.
            null -> if (dropped && from.joining) throw IOException(tr("storage.web_dav_folder_delivery.the_unfinished_file_may_still_appear",
                "The unfinished file may still appear."))
            Entry.FILE -> if (!server.delete(place, path, current)) throw IOException(tr("storage.web_dav_folder_delivery.the_unfinished_file_was_not_removed",
                "The unfinished file was not removed."))
            Entry.FOLDER -> throw Conflict(tr("common.is_no_longer_the_file_chunks_was_2",
                "{part} is no longer the file Chunks was writing.",
                from.part))
        }
    }

    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        state = from
        if (entry(emptyList()) != Entry.FOLDER) throw Conflict(tr("storage.web_dav_folder_delivery.the_folder_is_not_on_the_server",
            "The folder {collection} is not on the server.",
            place.collection))
        if (state.folder != Folder.CREATED) {
            if (entry(listOf(name)) != null) throw Conflict(tr("storage.web_dav_folder_delivery.already_exists_there_nothing_in_it_was",
                "{name} already exists there. Nothing in it was changed.",
                name))
            record(state.copy(folder = Folder.INTENDED))
            if (!server.makeFolder(place, listOf(name), current)) throw IOException(tr("storage.web_dav_folder_delivery.the_folder_was_not_created",
                "The folder was not created."))
            record(state.copy(folder = Folder.CREATED))
        } else if (entry(listOf(name)) != Entry.FOLDER) throw Conflict(tr("storage.web_dav_folder_delivery.is_no_longer_on_the_server",
            "{name} is no longer on the server.",
            name))
        // An unfinished file is kept only where it can be continued and its member still has to be sent.
        val waiting = names.remainingPart(members)
        if (!state.appends || waiting == null ||
            !names.mayBeTaken(waiting.key) && entry(listOf(name) + waiting.path) != null) discardPart()
        val folders = HashSet<List<String>>()
        names.deliverMembers(members, ::discardPart, progress) { member, report ->
            val target = listOf(name) + member.path
            parents(target, folders)
            upload(member, target, report)
        }
        active()
        return state
    }

    private fun discardPart() {
        val old = state.part ?: return
        val dropped = state.pieces && pieces.drop(listOf(name, old))
        val found = entry(listOf(name, old))
        // As in [discard]: its name is forgotten only after a second look.
        if (found == null && dropped && state.joining) throw IOException(tr("storage.web_dav_folder_delivery.the_unfinished_file_may_still_appear",
            "The unfinished file may still appear."))
        if (found == Entry.FILE && !server.delete(place, listOf(name, old), current))
            throw IOException(tr("common.an_unfinished_upload_could_not_be_removed", "An unfinished upload could not be removed."))
        record(state.copy(part = null, partOf = null, appends = false, pieces = false, joining = false))
    }

    private fun begin(member: Member) {
        val part = ".chunks-" + UUID.randomUUID().toString().replace("-", "") + FolderDelivery.DAV_PART_SUFFIX
        record(state.copy(part = part, partOf = member.key, appends = false, pieces = false, joining = false))
    }

    private fun upload(member: Member, target: List<String>, progress: (Long) -> Unit) {
        while (pieces.suits(member.size) || ranges.suits(member.size)) {
            var sent = false
            member.read { source, sha256 ->
                val input = FolderDelivery.Learned(source, sha256, member.size)
                val inRangesAlready = state.part != null && state.appends && !state.pieces
                sent = if (pieces.suits(member.size) && !inRangesAlready) inPieces(member, input, progress)
                    else inRanges(member, input, progress)
                if (sent) named(member, target, input.sha256())
            }
            if (sent) return
            // Either the kept file could not be continued, or this server does not take part of a file this way.
            discardPart()
        }
        discardPart()
        begin(member)
        member.read { source, sha256 ->
            val input = FolderDelivery.Learned(source, sha256, member.size)
            active()
            if (!server.put(place, listOf(name, requireNotNull(state.part)), input, member.size, progress, current))
                throw IOException(tr("common.the_server_did_not_accept_the_upload_2", "The server did not accept the upload."))
            named(member, target, input.sha256())
        }
    }

    private fun named(member: Member, target: List<String>, sha256: String) {
        active()
        record(state.copy(sent = state.sent + (member.key to sha256)))
        names.makeRoom(member)
        if (!server.move(place, listOf(name, requireNotNull(state.part)), target, current))
            throw IOException(tr("storage.web_dav_folder_delivery.the_server_did_not_give_the_file",
                "The server did not give the file its name."))
        record(state.copy(part = null, partOf = null, appends = false, pieces = false, joining = false))
    }

    /** False when the file has to be sent again from its start. */
    private fun inRanges(member: Member, input: InputStream, progress: (Long) -> Unit): Boolean {
        val held = if (state.part == null) null else server.size(place, partPath(), current) ?: return false
        if (held == null) begin(member)
        else if (held !in 1..member.size || !ranges.matches(partPath(), input, held)) return false
        return ranges.send(partPath(), input, member.size, held, state.appends,
            { record(state.copy(appends = true)) }, progress)
    }

    /** False when the file has to be sent again from its start. */
    private fun inPieces(member: Member, input: FolderDelivery.Learned, progress: (Long) -> Unit): Boolean {
        if (state.part == null) begin(member)
        var pending = state.joining
        return when (pieces.send(partPath(), input, member.size, state.pieces,
            { pending = false; record(state.copy(appends = it, pieces = it, joining = false)) },
            // Only an earlier request without an answer could still join them after this one was refused.
            { if (it || !pending) record(state.copy(joining = it)) }, progress)) {
            WebDavPieceUpload.Sent.WHOLE -> true
            WebDavPieceUpload.Sent.CONTINUED -> {
                val expected = input.completeDigest(::active)
                server.digest(place, partPath(), member.size, current) == expected
            }
            WebDavPieceUpload.Sent.NO -> false
        }
    }

    private fun partPath() = listOf(name, requireNotNull(state.part))

    private fun parents(target: List<String>, known: MutableSet<List<String>>) {
        for (depth in 2 until target.size) {
            val path = target.take(depth)
            if (path in known) continue
            when (entry(path)) {
                null -> if (!server.makeFolder(place, path, current)) throw IOException(tr("storage.web_dav_folder_delivery.a_folder_was_not_created",
                    "A folder was not created."))
                Entry.FOLDER -> Unit
                Entry.FILE -> throw Conflict(tr("storage.web_dav_folder_delivery.is_not_a_folder",
                    "{drop} is not a folder.",
                    path.drop(1).joinToString("/")))
            }
            known.add(path)
        }
    }

    private fun entry(path: List<String>): Entry? {
        active()
        return server.entry(place, path, current)
    }

    private fun active() { if (!current()) throw IOException(tr("common.delivery_paused", "Delivery paused")) }

    companion object {
        /** Nextcloud always refuses names ending in `.part`, which it uses itself. */
    }
}
