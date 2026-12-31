package io.github.gamesbyian.chunks.storage

import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.security.DigestOutputStream
import java.security.MessageDigest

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

/** Require independent readback when a caller will act on the durable replacement. */
internal fun AtomicFile.writeVerifiedRecord(expected: ByteArray) {
    writeDurableRecord { it.write(expected) }
    openRead().use { stream ->
        val input = DataInputStream(stream)
        val buffer = ByteArray(minOf(8192, expected.size))
        var offset = 0
        while (offset < expected.size) {
            val count = minOf(buffer.size, expected.size - offset)
            input.readFully(buffer, 0, count)
            for (index in 0 until count) {
                if (buffer[index] != expected[offset + index]) throw IOException("Record replacement did not persist")
            }
            offset += count
        }
        if (input.read() != -1) throw IOException("Record replacement did not persist")
    }
}
