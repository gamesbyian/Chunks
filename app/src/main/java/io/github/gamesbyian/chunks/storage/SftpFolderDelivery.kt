package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.FolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.FolderDelivery.Held
import io.github.gamesbyian.chunks.storage.FolderDelivery.Learned
import io.github.gamesbyian.chunks.storage.FolderDelivery.Member
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.io.IOException
import java.io.InputStream
import java.util.EnumSet
import java.util.UUID
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Copies finished files into one folder it creates itself, and can continue after any interruption. A file appears
 * under its own name only when complete, is replaced only as [DeliveredNames] allows, and counts as delivered only
 * after a second connection has read every byte back. [save] records each step before the server can act on it.
 */
internal class SftpFolderDelivery(
    private val connect: () -> SSHClient, private val root: String, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    private val folder = "$root/$name"

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) = connection { sftp ->
        from.part?.let { part ->
            val path = "$folder/$part"
            if (kind(sftp, path) == FileMode.Type.REGULAR) allowed(tr("storage.sftp_folder_delivery.remove_the_unfinished_file",
                "remove the unfinished file")) { sftp.rm(path) }
            if (kind(sftp, path) != null) throw Conflict(tr("common.is_no_longer_the_file_chunks_was",
                "{path} is no longer the file Chunks was writing.",
                path))
        }
        if (!DeliveredNames(files(sftp, sftp), { from }, {}).restore())
            throw Conflict(tr("common.a_replaced_copy_of_is_still_there",
                "A replaced copy of {asideOf} is still there as {aside}.",
                from.asideOf, from.aside))
    }

    /** An [IOException] may be tried again with the last saved state. */
    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        var state = from
        fun record(next: State) { save(next); state = next }
        connection { writer ->
            if (state.folder != Folder.CREATED) {
                if (kind(writer, root) != FileMode.Type.DIRECTORY) throw Conflict(tr("common.the_folder_is_not_on_the_server",
                    "The folder {root} is not on the server.",
                    root))
                if (kind(writer, folder) != null) throw Conflict(tr("common.already_exists_nothing_in_it_was_changed",
                    "{folder} already exists. Nothing in it was changed.",
                    folder))
                active()
                record(state.copy(folder = Folder.INTENDED))
                allowed(tr("common.create_a_folder_there", "create a folder there")) { writer.mkdir(folder) }
                record(state.copy(folder = Folder.CREATED))
            } else if (kind(writer, folder) != FileMode.Type.DIRECTORY) throw Conflict(tr("common.is_no_longer_on_the_server",
                "{folder} is no longer on the server.",
                folder))
            fun discardPart() {
                val old = state.part ?: return
                if (kind(writer, "$folder/$old") == FileMode.Type.REGULAR) writer.rm("$folder/$old")
                record(state.copy(part = null, partOf = null))
            }
            val folders = HashSet<String>()
            connection { reader ->
                val names = DeliveredNames(files(writer, reader), { state }, ::record)
                val waiting = names.remainingPart(members)
                if (waiting == null || !names.mayBeTaken(waiting.key) && kind(writer, "$folder/${waiting.key}") != null)
                    discardPart()
                names.deliverMembers(members, ::discardPart, progress) { member, report ->
                    parents(writer, member, folders)
                    if (!upload(writer, member, names, { state }, ::record, report)) {
                        discardPart()
                        upload(writer, member, names, { state }, ::record, report)
                    }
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
            allowed(tr("common.write_there", "write there")) { sftp.open(path, modes) }.use { file ->
                if (held != null && (held > member.size || !same(file, input, held, progress))) {
                    usable = false
                    return@use
                }
                val sent = held ?: 0L
                val output = file.RemoteFileOutputStream(sent, UNCONFIRMED)
                FolderDelivery.writeRemaining(input, output, sent, member.size, BLOCK, ::active, progress)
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
            throw Conflict(tr("common.is_no_longer_the_file_chunks_was", "{path} is no longer the file Chunks was writing.", path))
        stored.size
    } catch (failure: SFTPException) {
        if (failure.statusCode != Response.StatusCode.NO_SUCH_FILE && failure.statusCode != Response.StatusCode.NO_SUCH_PATH)
            throw failure
        null
    }

    /** Compare the prefix on the same file handle that owns any resumed writes. */
    private fun same(file: net.schmizz.sshj.sftp.RemoteFile, input: InputStream, length: Long,
                     progress: (Long) -> Unit): Boolean =
        FolderDelivery.comparePrefix(input, file.ReadAheadRemoteFileInputStream(READS), length, BLOCK,
            ::active, progress) == FolderDelivery.Prefix.MATCHED

    private fun parents(sftp: SFTPClient, member: Member, known: MutableSet<String>) {
        var path = folder
        for (segment in member.path.dropLast(1)) {
            path += "/$segment"
            if (!known.add(path)) continue
            active()
            when (kind(sftp, path)) {
                null -> sftp.mkdir(path)
                FileMode.Type.DIRECTORY -> Unit
                else -> throw Conflict(tr("common.is_not_a_folder", "{path} is not a folder.", path))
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
                else -> throw Conflict(tr("common.is_not_a_file", "{at} is not a file.", at(path)))
            }
        }
        override fun move(from: List<String>, to: List<String>) {
            active()
            allowed(tr("common.rename_files_there", "rename files there")) { writer.rename(at(from), at(to)) }
        }
        override fun remove(path: List<String>) {
            active()
            allowed(tr("common.remove_files_there", "remove files there")) { writer.rm(at(path)) }
        }
    }

    private fun read(sftp: SFTPClient, path: String): Held =
        sftp.open(path, EnumSet.of(OpenMode.READ)).use { file ->
            FolderDelivery.readback(file.ReadAheadRemoteFileInputStream(READS), BLOCK, ::active)
        }

    private fun kind(sftp: SFTPClient, path: String): FileMode.Type? = try { sftp.lstat(path).type }
        catch (failure: SFTPException) {
            when (failure.statusCode) {
                Response.StatusCode.NO_SUCH_FILE, Response.StatusCode.NO_SUCH_PATH -> null
                Response.StatusCode.PERMISSION_DENIED -> throw Conflict(tr("storage.sftp_folder_delivery.the_account_may_not_read",
                    "The account may not read {path}.",
                    path))
                else -> throw failure
            }
        }

    private fun <T> allowed(what: String, action: () -> T): T = try { action() } catch (failure: SFTPException) {
        if (failure.statusCode == Response.StatusCode.PERMISSION_DENIED) throw Conflict(tr("common.the_account_may_not",
            "The account may not {what}.",
            what))
        throw failure
    }

    private fun <T> connection(action: (SFTPClient) -> T): T {
        active()
        return connect().use { ssh -> ssh.newSFTPClient().use(action) }
    }

    private fun active() { if (!current()) throw IOException(tr("common.delivery_paused", "Delivery paused")) }

    private companion object {
        const val BLOCK = 32 * 1024
        const val UNCONFIRMED = 32
        const val READS = 16
    }
}
