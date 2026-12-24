package io.github.gamesbyian.chunks.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Conflict
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Folder
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Held
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.Member
import io.github.gamesbyian.chunks.storage.SftpFolderDelivery.State
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import org.json.JSONObject

/** An Android folder a delivery goes to, saved in its rule beside the `sftp:` and `webdav:` addresses. */
internal data class SafRoute(val tree: String, val label: String) {
    fun encode() = "folder:" + JSONObject().put("tree", tree).put("label", label)

    companion object {
        const val FLAGS = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        fun of(route: String): SafRoute? = runCatching {
            require(route.startsWith("folder:"))
            val json = JSONObject(route.removePrefix("folder:"))
            SafRoute(json.getString("tree"), json.getString("label")).also { require(DocumentsContract.isTreeUri(Uri.parse(it.tree))) }
        }.getOrNull()

        /** The name the folder's app shows for the chosen folder. */
        fun label(resolver: ContentResolver, tree: Uri): String = runCatching {
            resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                arrayOf(Document.COLUMN_DISPLAY_NAME), null as android.os.Bundle?, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()?.filterNot(Char::isISOControl)?.take(200)?.ifBlank { null } ?: "Chosen folder"
    }
}

/**
 * The counterpart of [SftpFolderDelivery] for a folder chosen on this device: an SD card, a USB drive, or a storage
 * app such as a cloud drive. It creates one folder itself and records the same [State].
 *
 * Android does not promise that a storage app creates a new file when asked to. So every file is made under a random
 * private name, and is written only when the app returns a file that was not listed before, has exactly that name and
 * is empty. It gets its own name when complete, and counts as delivered once every byte was read back. An interrupted
 * one continues only after its first bytes were read back as exactly the ones Chunks wrote.
 */
internal class SafFolderDelivery(
    private val resolver: ContentResolver, private val tree: Uri, private val name: String,
    private val current: () -> Boolean, private val save: (State) -> Unit
) {
    private class Doc(val id: String, val name: String, val folder: Boolean, val size: Long?, val flags: Int)

    private var state = State()
    /** The document IDs of folders this run has found or made, by their path below the delivered folder. */
    private val folders = HashMap<List<String>, String>()
    private val names = DeliveredNames(object : DeliveredNames.Files {
        override fun held(path: List<String>, expected: Long): Held? = find(path)?.let { found ->
            if (found.folder) throw Conflict("${path.joinToString("/")} is not a file.")
            read(found)
        }
        override fun move(from: List<String>, to: List<String>) =
            rename(requireNotNull(folder(from.dropLast(1))), find(from) ?: throw IOException("A file to rename is gone."), shown(to.last()))
        override fun remove(path: List<String>) { find(path)?.let { delete(it, path) } }
    }, { state }, ::record)

    private fun record(next: State) { save(next); state = next }

    /** Removes only the unfinished private file [from] recorded, for a delivery that will not continue. */
    fun discard(from: State) {
        state = from
        granted()
        folders[emptyList()] = child(root(), shown(name))?.id ?: return
        removePart()
        if (!names.restore()) throw Conflict("A replaced copy of ${from.asideOf} is still there as ${from.aside}.")
    }

    fun run(members: List<Member>, from: State, progress: (Long) -> Unit): State {
        require(members.isNotEmpty() && members.map { it.key }.toSet().size == members.size)
        if (members.map { it.path.map(::shown).joinToString("/").lowercase(Locale.ROOT) }.toSet().size != members.size)
            throw Conflict("Two of these files would get the same name in this folder.")
        state = from
        granted()
        val root = root()
        val existing = child(root, shown(name))
        if (state.folder != Folder.CREATED) {
            if (existing != null) throw Conflict("${shown(name)} already exists there. Nothing in it was changed.")
            record(state.copy(folder = Folder.INTENDED))
            folders[emptyList()] = create(root, Document.MIME_TYPE_DIR, shown(name)).id
            record(state.copy(folder = Folder.CREATED))
        } else folders[emptyList()] = existing?.takeIf { it.folder }?.id ?: throw Conflict("${shown(name)} is no longer there.")
        // An unfinished file is kept only while its member still has to be sent.
        val partOf = state.partOf
        if (partOf == null || state.partHeld == null || members.none { it.key == partOf && it.key !in state.verified } ||
            !names.mayBeTaken(partOf) && find(partOf.split('/')) != null) discardPart()
        if (members.none { it.key == state.asideOf }) names.restore()
        var settled = 0L
        for (member in members) {
            val before = settled
            if (member.key !in state.verified) names.settle(member, ::discardPart) {
                if (state.partOf != member.key) discardPart()
                upload(member) { progress(before + it) }
                progress(before + member.size)
            }
            settled += member.size
            progress(settled)
        }
        names.finish()
        active()
        return state
    }

    private fun upload(member: Member, progress: (Long) -> Unit) = member.read { input, sha256 ->
        val parent = parents(member.path.dropLast(1))
        val digest = MessageDigest.getInstance("SHA-256")
        val kept = continued(parent, member, digest, progress)
        if (kept == null) digest.reset()
        val part = if (kept != null) requireNotNull(state.part) else begin(parent, member)
        var sent = if (kept != null) requireNotNull(state.partHeld).size else 0L
        var written = sha256
        var whole = ""
        (kept ?: provider { resolver.openOutputStream(uri((child(parent, part) ?: throw IOException("The new file is not listed.")).id), "w")
            ?: throw IOException("The file could not be written.") }).use { output ->
            val buffer = ByteArray(BLOCK)
            var saved = sent
            fun keep() {
                if (state.restarts || sent == 0L || sent == saved) return
                record(state.copy(partHeld = Held(sent, (digest.clone() as MessageDigest).digest().hex())))
                saved = sent
            }
            try {
                skip(input, sent)
                while (sent < member.size) {
                    active()
                    val count = input.read(buffer, 0, minOf(member.size - sent, BLOCK.toLong()).toInt())
                    if (count <= 0) throw IOException("The file on this device changed")
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    sent += count
                    if (sent - saved >= CHECKPOINT) keep()
                    progress(sent)
                }
            } catch (failure: Exception) {
                // What is there so far is worth keeping; the reason it stopped matters more than a failure to note that.
                try { keep() } catch (_: IOException) {}
                throw failure
            }
            val all = digest.digest().hex()
            // A server's file is read once: its checked bytes are named by what was written.
            written = sha256.ifEmpty { all }
            whole = all
        }
        if (kept != null && written != whole) {
            discardPart()
            throw IOException("The file on this device changed")
        }
        active()
        record(state.copy(sent = state.sent + (member.key to written),
            partHeld = Held(sent, whole).takeIf { !state.restarts && sent > 0 }))
        names.makeRoom(member)
        rename(parent, child(parent, part) ?: throw IOException("The new file is not listed."), shown(member.path.last()))
        record(state.copy(part = null, partOf = null, partHeld = null))
    }

    /** A new empty private file for [member]. */
    private fun begin(parent: String, member: Member): String {
        discardPart()
        val part = ".chunks-" + UUID.randomUUID().toString().replace("-", "") + ".part"
        record(state.copy(part = part, partOf = member.key, partHeld = null))
        val made = create(parent, "application/octet-stream", part)
        if (made.flags and NEEDED != NEEDED) {
            if (made.flags and Document.FLAG_SUPPORTS_DELETE != 0) discardPart()
            throw Conflict("The app behind this folder does not let Chunks write, rename and remove files there.")
        }
        return part
    }

    /**
     * The unfinished file of [member], open right after the bytes this delivery recorded, with [digest] over them. Null
     * when there is none, its first bytes are not exactly those, or the folder's app cannot continue a file.
     */
    private fun continued(parent: String, member: Member, digest: MessageDigest, progress: (Long) -> Unit): OutputStream? {
        val held = state.partHeld?.takeIf { state.partOf == member.key && it.size in 1..member.size } ?: return null
        val doc = child(parent, state.part ?: return null)?.takeIf { !it.folder && it.flags and NEEDED == NEEDED } ?: return null
        var at = 0L
        provider { resolver.openInputStream(uri(doc.id)) ?: throw FileNotFoundException() }.use { input ->
            val buffer = ByteArray(BLOCK)
            while (at < held.size) {
                active()
                val count = input.read(buffer, 0, minOf(held.size - at, BLOCK.toLong()).toInt())
                if (count <= 0) return null
                digest.update(buffer, 0, count)
                at += count
                progress(at)
            }
        }
        if ((digest.clone() as MessageDigest).digest().hex() != held.sha256) return null
        active()
        var opened: FileOutputStream? = null
        try {
            val output = ParcelFileDescriptor.AutoCloseOutputStream(
                resolver.openFileDescriptor(uri(doc.id), "rw") ?: throw FileNotFoundException()).also { opened = it }
            val channel = output.channel
            if (channel.size() > held.size) channel.truncate(held.size)
            channel.position(held.size)
            if (channel.size() == held.size && channel.position() == held.size) return output
        } catch (_: IOException) {} catch (_: RuntimeException) {}
        try { opened?.close() } catch (_: IOException) {}
        record(state.copy(partHeld = null, restarts = true))
        return null
    }

    private fun skip(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            active()
            val skipped = input.skip(left)
            if (skipped > 0) left -= skipped
            else if (input.read() < 0) throw IOException("The file on this device changed") else left--
        }
    }

    private fun discardPart() {
        if (state.part == null) return
        removePart()
        record(state.copy(part = null, partOf = null, partHeld = null))
    }

    private fun removePart() {
        val path = state.partOf.orEmpty().split('/').dropLast(1) + (state.part ?: return)
        val left = find(path) ?: return
        if (left.folder) throw Conflict("${state.part} is no longer the file Chunks was writing.")
        delete(left, path)
    }

    private fun delete(doc: Doc, path: List<String>) {
        active()
        if (!provider { DocumentsContract.deleteDocument(resolver, uri(doc.id)) } || find(path) != null)
            throw IOException("A file there was not removed.")
    }

    /** Never onto a taken name. The app could still pick another one, so the result is looked up. */
    private fun rename(parent: String, doc: Doc, to: String) {
        if (child(parent, to) != null) throw IOException("The name $to was just taken.")
        active()
        val moved = provider { DocumentsContract.renameDocument(resolver, uri(doc.id), to) }
        val id = moved?.let(DocumentsContract::getDocumentId) ?: doc.id
        if (child(parent, to)?.id != id) throw Conflict("The app behind this folder did not give a file the name $to.")
    }

    private fun create(parent: String, mime: String, wanted: String): Doc {
        val before = children(parent).mapTo(HashSet()) { it.id }
        active()
        val made = provider { DocumentsContract.createDocument(resolver, uri(parent), mime, wanted) }
            ?: throw IOException("The folder's app did not create a file.")
        val id = DocumentsContract.getDocumentId(made)
        if (id in before) throw Conflict("The app behind this folder offered an existing file as a new one. Nothing was written.")
        val doc = children(parent).singleOrNull { it.id == id } ?: throw IOException("The new file is not listed.")
        if (doc.name != wanted) throw Conflict("The app behind this folder used the name ${doc.name} instead of $wanted.")
        if (doc.folder != (mime == Document.MIME_TYPE_DIR) || !doc.folder && (doc.size ?: 0) != 0L || doc.folder && children(id).isNotEmpty())
            throw Conflict("The app behind this folder did not create an empty $wanted. Nothing was written.")
        return doc
    }

    private fun parents(path: List<String>): String {
        for (depth in 1..path.size) {
            val part = path.take(depth)
            if (folder(part) == null) folders[part] =
                create(requireNotNull(folder(part.dropLast(1))), Document.MIME_TYPE_DIR, shown(part.last())).id
        }
        return requireNotNull(folder(path))
    }

    private fun folder(path: List<String>): String? = folders[path] ?: run {
        val parent = folder(path.dropLast(1)) ?: return null
        val found = child(parent, shown(path.last())) ?: return null
        if (!found.folder) throw Conflict("${path.joinToString("/")} is not a folder.")
        found.id.also { folders[path] = it }
    }

    private fun find(path: List<String>): Doc? = folder(path.dropLast(1))?.let { child(it, shown(path.last())) }

    private fun child(parent: String, name: String): Doc? {
        val found = children(parent).filter { it.name == name }
        if (found.size > 1) throw Conflict("There are several files named $name.")
        return found.singleOrNull()
    }

    private fun children(parent: String): List<Doc> {
        active()
        return provider {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent), COLUMNS, null as android.os.Bundle?, null)?.use { rows ->
                if (rows.extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true) throw IOException("The folder is still loading.")
                val found = ArrayList<Doc>()
                while (rows.moveToNext()) {
                    if (found.size == MAX_ROWS) throw Conflict("This folder has too many files to check.")
                    found += Doc(rows.getString(0) ?: throw IOException("The folder could not be read."), rows.getString(1).orEmpty(),
                        rows.getString(2) == Document.MIME_TYPE_DIR, if (rows.isNull(3)) null else rows.getLong(3), rows.getInt(4))
                }
                found
            } ?: throw IOException("The folder could not be read.")
        }
    }

    private fun read(doc: Doc): Held {
        active()
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        provider { resolver.openInputStream(uri(doc.id)) ?: throw FileNotFoundException() }.use { input ->
            val buffer = ByteArray(BLOCK)
            while (true) {
                active()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                digest.update(buffer, 0, count)
            }
        }
        return Held(total, digest.digest().hex())
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun uri(id: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
    private fun root() = DocumentsContract.getTreeDocumentId(tree)

    private fun granted() {
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission && it.isWritePermission })
            throw Conflict("Chunks can no longer write to this folder. End this delivery and choose the folder again.")
    }

    /** Another app answers here, and may refuse with any runtime error. */
    private inline fun <T> provider(action: () -> T): T = try { action() }
        catch (_: SecurityException) { throw Conflict("Chunks can no longer write to this folder. End this delivery and choose the folder again.") }
        catch (_: UnsupportedOperationException) { throw Conflict("The app behind this folder does not support this.") }
        catch (failure: RuntimeException) { throw IOException("The folder's app failed", failure) }

    private fun active() { if (!current()) throw IOException("Delivery paused") }

    companion object {
        private const val BLOCK = 64 * 1024
        /** An ended process loses at most this much. A stopped one loses nothing. */
        private const val CHECKPOINT = 64L * 1024 * 1024
        private const val MAX_ROWS = 50_000
        private const val NEEDED = Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_DELETE
        private val COLUMNS = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_FLAGS)

        /** Android's own storage replaces these characters with `_`, so the same is asked for from the start. */
        fun shown(name: String) = name.map { if (it.code < 32 || it.code == 127 || it in "\"*/:<>?\\|") '_' else it }.joinToString("")
    }
}
