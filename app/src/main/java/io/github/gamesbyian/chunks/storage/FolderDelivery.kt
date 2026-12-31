package io.github.gamesbyian.chunks.storage

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** The source, journal state and readback evidence shared by folder delivery providers. */
internal object FolderDelivery {
    const val DAV_PART_SUFFIX = ".partial"

    /** [read] lends the verified bytes and their SHA-256, which is empty when it is learned while sending ([Learned]). */
    class Member(val path: List<String>, val size: Long, val read: ((InputStream, String) -> Unit) -> Unit) {
        val key = path.joinToString("/")
    }

    /** The member's bytes, and their SHA-256 once every one of them was read. */
    class Learned(private val input: InputStream, private val known: String, private val size: Long) : InputStream() {
        private val digest = if (known.isEmpty()) MessageDigest.getInstance("SHA-256") else null
        private var count = 0L

        override fun read(): Int = input.read().also { byte ->
            if (digest != null && byte >= 0) {
                digest.update(byte.toByte())
                count++
            }
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int = input.read(target, offset, length).also {
            if (digest != null && it > 0) {
                digest.update(target, offset, it)
                count += it
            }
        }

        /** Complete source evidence when the destination already holds a joined private upload. */
        fun completeDigest(checkActive: () -> Unit): String {
            checkActive()
            if (digest != null && count < size) {
                val buffer = ByteArray(minOf(size - count, 64L * 1024).toInt())
                while (count < size) {
                    checkActive()
                    val limit = minOf(size - count, buffer.size.toLong()).toInt()
                    if (read(buffer, 0, limit) !in 1..limit) throw IOException(tr("common.the_file_was_not_read_completely",
                        "The file was not read completely"))
                }
                checkActive()
            }
            return sha256()
        }

        fun sha256(): String {
            val learned = digest ?: return known
            if (count != size) throw IOException(tr("common.the_file_was_not_read_completely", "The file was not read completely"))
            return (learned.clone() as MessageDigest).digest().toHexString()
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
            (part.endsWith(".part") || part.endsWith(DAV_PART_SUFFIX)))
            require((aside == null) == (asideOf == null) && (aside == null || aside.startsWith(".chunks-") && '/' !in aside &&
                aside.endsWith(".old")) && held.keys.containsAll(replace)) }
    }

    /** A destination file’s observed length and digest. */
    data class Held(val size: Long, val sha256: String)

    /** The destination differs from what this delivery recorded. Trying again cannot settle it. */
    class Conflict(message: String) : Exception(message)

    val emptyReadback = Held(0, MessageDigest.getInstance("SHA-256").digest().toHexString())

    enum class Prefix { MATCHED, MISMATCH, INCOMPLETE }

    /** Compare exactly the known prefix. The provider still owns its range and EOF checks. */
    fun comparePrefix(source: InputStream, destination: InputStream, length: Long, blockSize: Int,
                      checkActive: () -> Unit, progress: (Long) -> Unit): Prefix {
        val ours = ByteArray(blockSize)
        val theirs = ByteArray(blockSize)
        var at = 0L
        while (at < length) {
            checkActive()
            val requested = minOf(length - at, blockSize.toLong()).toInt()
            val count = destination.read(theirs, 0, requested)
            if (count !in 1..requested) return Prefix.INCOMPLETE
            var filled = 0
            while (filled < count) {
                val read = source.read(ours, filled, count - filled)
                if (read !in 1..(count - filled)) throw IOException(tr("common.the_file_on_this_device_changed",
                    "The file on this device changed"))
                filled += read
            }
            for (index in 0 until count) if (ours[index] != theirs[index]) return Prefix.MISMATCH
            at += count
            progress(at)
        }
        return Prefix.MATCHED
    }

    /** Send the suffix after the provider has checked the retained prefix and positioned both streams. */
    fun writeRemaining(input: InputStream, output: OutputStream, offset: Long, size: Long, blockSize: Int,
                       checkActive: () -> Unit, progress: (Long) -> Unit) {
        if (offset == size) return
        val buffer = ByteArray(minOf(size - offset, blockSize.toLong()).toInt())
        var written = offset
        while (written < size) {
            checkActive()
            val requested = minOf(size - written, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, requested)
            if (read !in 1..requested) throw IOException(tr("common.the_file_on_this_device_changed", "The file on this device changed"))
            output.write(buffer, 0, read)
            written += read
            progress(written)
        }
    }

    /** Check freshly opened destination bytes. The provider owns the handle and its authorization. */
    fun readback(input: InputStream, blockSize: Int, checkActive: () -> Unit): Held {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(blockSize)
        var size = 0L
        while (true) {
            checkActive()
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) throw IOException(tr("storage.folder_delivery.the_file_read_stalled", "The file read stalled"))
            digest.update(buffer, 0, read)
            size = Math.addExact(size, read.toLong())
        }
        return Held(size, digest.digest().toHexString())
    }
}
