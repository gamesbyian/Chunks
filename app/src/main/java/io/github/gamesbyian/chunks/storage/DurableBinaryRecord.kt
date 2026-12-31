package io.github.gamesbyian.chunks.storage

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import io.github.gamesbyian.chunks.l10n.tr

/** Flush checked record bytes before committing an app-private AtomicFile replacement. */
internal inline fun AtomicFile.writeDurableRecord(
    beforeCommit: () -> Unit = {}, write: (DataOutputStream) -> Unit
) {
    val stream = startWrite()
    var committed = false
    try {
        val record = DataOutputStream(stream.buffered())
        write(record)
        record.flush()
        // AtomicFile.finishWrite logs sync failures. Preserve a throwing
        // durability check before any replacement can become authoritative.
        stream.fd.sync()
        beforeCommit()
        finishWrite(stream)
        committed = true
    } finally {
        if (!committed) failWrite(stream)
    }
}

/** Write the body and its SHA-256 trailer without buffering a second copy of the record. */
internal inline fun AtomicFile.writeChecksummedRecord(
    beforeCommit: () -> Unit = {}, write: (DataOutputStream) -> Unit
): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    lateinit var checksum: ByteArray
    writeDurableRecord(beforeCommit) { record ->
        write(DataOutputStream(DigestOutputStream(record, digest)))
        checksum = digest.digest()
        record.write(checksum)
    }
    return checksum
}

/** Decode one bounded format body, then verify its trailer before returning any values. */
internal inline fun <T> AtomicFile.readChecksummedRecord(read: (DataInputStream) -> T): Pair<T, ByteArray> =
    openRead().buffered().use { stream ->
        val digest = MessageDigest.getInstance("SHA-256")
        val hashed = DigestInputStream(stream, digest)
        val input = DataInputStream(hashed)
        val body = read(input)
        hashed.on(false)
        val checksum = ByteArray(32).also(input::readFully)
        require(input.read() == -1 && MessageDigest.isEqual(checksum, digest.digest()))
        body to checksum
    }

/** Require independent readback when a caller will act on the durable replacement. */
internal fun AtomicFile.writeVerifiedRecord(expected: ByteArray) {
    writeDurableRecord { it.write(expected) }
    openRead().use { stream ->
        if (!IndependentReadbackWitness.matchesBytes(stream, expected))
            throw IOException(tr("storage.durable_binary_record.record_replacement_did_not_persist", "Record replacement did not persist"))
    }
}

/** Read the complete nonempty record, bounded by its format, while retaining AtomicFile recovery. */
internal fun AtomicFile.readBoundedRecord(maxBytes: Int): ByteArray = openRead().use { input ->
    val length = input.channel.size()
    if (length !in 1L..maxBytes.toLong()) throw IOException(tr("storage.durable_binary_record.record_size_is_outside_its_limit",
        "Record size is outside its limit"))
    val bytes = ByteArray(length.toInt())
    DataInputStream(input).readFully(bytes)
    if (input.read() != -1) throw IOException(tr("storage.durable_binary_record.record_grew_during_read", "Record grew during read"))
    bytes
}

/** Write and sync through an exclusively created descriptor owned by the caller. */
internal fun FileChannel.writeAndSync(bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) if (write(buffer) <= 0) throw IOException(tr("storage.durable_binary_record.file_write_made_no_progress",
        "File write made no progress"))
    force(true)
}

internal fun syncDirectory(path: Path) {
    FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
}
