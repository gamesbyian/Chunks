package io.github.gamesbyian.chunks

import android.content.ContentResolver
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import io.github.gamesbyian.chunks.engine.LocalExclusiveRename
import io.github.gamesbyian.chunks.engine.LocalPayloadCollisionSurvey
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * O100: files of one transfer that ended up in other folders or Places. Each reviewed document is copied to a new
 * name in a new folder of the transfer's own Place, read back and compared. Nothing existing is written over and no
 * original is changed. Until [keep], closing removes exactly the files and empty folders this instance created.
 */
internal class LocalFoundFileCopy : AutoCloseable {
    private class Created(val file: File, val device: Long, val inode: Long)
    private val files = ArrayList<Created>()
    private val folders = ArrayList<File>()
    private var kept = false

    fun keep() { kept = true }

    /** The pin of the finished copy, or null when it could not be made exactly. */
    fun copy(resolver: ContentResolver, document: Uri, source: LocalPinnedReadIdentity, place: LocalReattachmentBackingProof.Place,
             relative: String, progress: (Long) -> Unit, cancelled: () -> Boolean): LocalPinnedReadIdentity? {
        val target = File(place.root, relative)
        if (cancelled() || !place.current() || !createFolders(place.root, target.parentFile ?: return null)) return null
        val buffer = ByteArray(256 * 1024)
        val sent = resolver.openFileDescriptor(document, "r")?.use { parcel ->
            if (!source.matches(Os.fstat(parcel.fileDescriptor))) return null
            FileChannel.open(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS).use { out ->
                Os.lstat(target.path).let { files += Created(target, it.st_dev, it.st_ino) }
                val digest = digest(FileInputStream(parcel.fileDescriptor), source.size, buffer, progress, cancelled) { count ->
                    val block = ByteBuffer.wrap(buffer, 0, count)
                    while (block.hasRemaining()) out.write(block)
                } ?: return null
                out.force(true)
                digest.takeIf { source.matches(Os.fstat(parcel.fileDescriptor)) }
            }
        } ?: return null
        folders.asReversed().forEach(::sync)
        sync(place.root)
        val pin = LocalPinnedReadIdentity.from(Os.lstat(target.path))
        val back = Files.newInputStream(target.toPath(), LinkOption.NOFOLLOW_LINKS).use {
            digest(it, source.size, buffer, {}, cancelled) {}
        } ?: return null
        return pin.takeIf { it.size == source.size && MessageDigest.isEqual(sent, back) &&
            LocalReattachmentBackingProof.stillCurrent(place, relative, pin) }
    }

    /** Exactly [length] bytes and then the end, or null. */
    private fun digest(input: InputStream, length: Long, buffer: ByteArray, progress: (Long) -> Unit,
                       cancelled: () -> Boolean, block: (Int) -> Unit): ByteArray? {
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        while (true) {
            if (cancelled()) return null
            val count = input.read(buffer)
            if (count < 0) return digest.digest().takeIf { done == length }
            done += count
            if (done > length) return null
            block(count)
            digest.update(buffer, 0, count)
            progress(count.toLong())
        }
    }

    /** Every folder below the Place must be one this instance made. */
    private fun createFolders(root: File, folder: File): Boolean {
        if (folder == root || folder in folders) return true
        if (!createFolders(root, folder.parentFile ?: return false) ||
            !LocalExclusiveRename.absent(folder.toPath())) return false
        Files.createDirectory(folder.toPath())
        folders += folder
        return true
    }

    private fun sync(folder: File) = FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }

    override fun close() {
        if (kept) return
        for (created in files.asReversed()) runCatching {
            val now = Os.lstat(created.file.path)
            if (OsConstants.S_ISREG(now.st_mode) && now.st_dev == created.device && now.st_ino == created.inode)
                Files.delete(created.file.toPath())
        }
        // Deleting a folder that holds anything fails, which is what must happen.
        for (folder in folders.asReversed()) runCatching { Files.delete(folder.toPath()) }
    }

    companion object {
        fun newFolder() = "found-" + java.util.UUID.randomUUID().toString().take(8)

        /** The Place-relative name of a copy, which keeps the file's own path under one new folder. */
        fun target(place: LocalReattachmentBackingProof.Place, folder: String, path: String): String? =
            "$folder/$path".takeIf {
                LocalPayloadCollisionSurvey.relativePathProblem(it) == null &&
                    LocalExclusiveRename.absent(File(place.root, folder).toPath())
            }
    }
}
