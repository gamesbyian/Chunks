package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FtpsClient.Kind
import io.github.gamesbyian.chunks.storage.FolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.FolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.FolderDelivery.Held
import io.github.gamesbyian.chunks.storage.FolderDelivery.Learned
import io.github.gamesbyian.chunks.storage.FolderDelivery.Member
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import io.github.gamesbyian.chunks.l10n.tr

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
            if (server.kind(path) != null) throw Conflict(tr("common.is_no_longer_the_file_chunks_was",
                "{path} is no longer the file Chunks was writing.",
                path))
        }
        if (!DeliveredNames(files(server), { state }, { state = it }).restore())
            throw Conflict(tr("common.a_replaced_copy_of_is_still_there",
                "A replaced copy of {asideOf} is still there as {aside}.",
                from.asideOf, from.aside))
    }

    /** An [IOException] may be tried again with the last saved state. */
    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        state = from
        connection { server ->
            if (state.folder != Folder.CREATED) {
                if (server.kind(root) != Kind.FOLDER) throw Conflict(tr("common.the_folder_is_not_on_the_server",
                    "The folder {root} is not on the server.",
                    root))
                if (server.kind(folder) != null) throw Conflict(tr("common.already_exists_nothing_in_it_was_changed",
                    "{folder} already exists. Nothing in it was changed.",
                    folder))
                active()
                record(state.copy(folder = Folder.INTENDED))
                allowed(tr("common.create_a_folder_there", "create a folder there")) { server.makeFolder(folder) }
                record(state.copy(folder = Folder.CREATED))
            } else if (server.kind(folder) != Kind.FOLDER) throw Conflict(tr("common.is_no_longer_on_the_server",
                "{folder} is no longer on the server.",
                folder))
            fun discardPart() {
                val old = state.part ?: return
                if (server.kind("$folder/$old") == Kind.FILE) server.remove("$folder/$old")
                record(state.copy(part = null, partOf = null))
            }
            val folders = HashSet<String>()
            val names = DeliveredNames(files(server), { state }, ::record)
            val waiting = names.remainingPart(members)
            if (waiting == null || !names.mayBeTaken(waiting.key) && server.kind("$folder/${waiting.key}") != null)
                discardPart()
            names.deliverMembers(members, ::discardPart, progress) { member, report ->
                parents(server, member, folders)
                if (!upload(server, member, names, report)) {
                    discardPart()
                    upload(server, member, names, report)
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
    private fun upload(server: FtpsClient, member: Member, names: DeliveredNames, progress: (Long) -> Unit): Boolean {
        var usable = true
        member.read { source, sha256 ->
            val input = Learned(source, sha256, member.size)
            val kept = state.part?.takeIf { state.partOf == member.key }?.takeIf { part ->
                when (server.kind("$folder/$part")) {
                    Kind.FILE -> true
                    null -> false
                    Kind.FOLDER -> throw Conflict(tr("storage.ftps_folder_delivery.is_no_longer_the_file_chunks_was",
                        "{folder}/{part} is no longer the file Chunks was writing.",
                        folder, part))
                }
            }
            val part = kept ?: (".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part")
            if (kept == null) record(state.copy(part = part, partOf = member.key))
            val path = "$folder/$part"
            val held = if (kept == null) 0L else server.size(path)
            if (held > member.size || held > 0 && !same(server, path, input, held, progress)) { usable = false; return@read }
            if (kept == null || held < member.size) allowed(tr("common.write_there", "write there")) {
                server.write(path, append = held > 0) { output ->
                    FolderDelivery.writeRemaining(input, output, held, member.size, BLOCK, ::active, progress)
                }
            }
            active()
            if (server.size(path) != member.size) throw IOException(tr("storage.ftps_folder_delivery.the_server_has_another_size",
                "The server has another size"))
            record(state.copy(sent = state.sent + (member.key to input.sha256())))
            names.makeRoom(member)
            move(server, path, "$folder/${member.key}")
            record(state.copy(part = null, partOf = null))
        }
        return usable
    }

    /** FTPS appends at EOF, so both the prefix and its exact length must match. */
    private fun same(server: FtpsClient, path: String, input: InputStream, length: Long, progress: (Long) -> Unit): Boolean {
        var equal = false
        server.read(path) { remote ->
            equal = when (FolderDelivery.comparePrefix(input, remote, length, BLOCK, ::active, progress)) {
                FolderDelivery.Prefix.MATCHED -> {
                    active()
                    remote.read() < 0
                }
                FolderDelivery.Prefix.MISMATCH -> false
                FolderDelivery.Prefix.INCOMPLETE -> throw IOException(tr("storage.ftps_folder_delivery.the_unfinished_file_was_not_read_completely",
                    "The unfinished file was not read completely"))
            }
            equal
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
                null -> allowed(tr("common.create_a_folder_there", "create a folder there")) { server.makeFolder(path) }
                Kind.FOLDER -> Unit
                Kind.FILE -> throw Conflict(tr("common.is_not_a_folder", "{path} is not a folder.", path))
            }
        }
    }

    private fun move(server: FtpsClient, from: String, to: String) {
        active()
        if (server.kind(to) != null) throw Conflict(tr("storage.ftps_folder_delivery.was_put_there_by_something_else",
            "{to} was put there by something else.",
            to))
        allowed(tr("common.rename_files_there", "rename files there")) { server.rename(from, to) }
    }

    private fun files(server: FtpsClient) = object : DeliveredNames.Files {
        private fun at(path: List<String>) = "$folder/${path.joinToString("/")}"
        override fun held(path: List<String>, expected: Long): Held? {
            active()
            return when (server.kind(at(path))) {
                null -> null
                Kind.FILE -> digest(server, at(path))
                Kind.FOLDER -> throw Conflict(tr("common.is_not_a_file", "{at} is not a file.", at(path)))
            }
        }
        override fun move(from: List<String>, to: List<String>) = move(server, at(from), at(to))
        override fun remove(path: List<String>) {
            active()
            allowed(tr("common.remove_files_there", "remove files there")) { server.remove(at(path)) }
        }
    }

    private fun digest(server: FtpsClient, path: String): Held {
        val size = server.size(path)
        // Some servers close an empty data connection before TLS is established.
        if (size == 0L) return FolderDelivery.emptyReadback
        var observed: Held? = null
        server.read(path) { input ->
            observed = FolderDelivery.readback(input, BLOCK, ::active)
            true
        }
        return observed?.takeIf { it.size == size } ?: throw IOException(tr("common.the_file_was_not_read_completely",
            "The file was not read completely"))
    }

    /** 550 and 553 are the server's own no. A full disk or a busy server may answer differently later. */
    private fun <T> allowed(what: String, action: () -> T): T = try { action() } catch (refused: FtpsClient.Refused) {
        if (refused.code == 550 || refused.code == 553) throw Conflict(tr("common.the_account_may_not", "The account may not {what}.", what))
        throw refused
    }

    private fun <T> connection(action: (FtpsClient) -> T): T {
        active()
        return connect().use { action(it.open()) }
    }

    private fun active() { if (!current()) throw IOException(tr("common.delivery_paused", "Delivery paused")) }

    private companion object { const val BLOCK = 32 * 1024 }
}
