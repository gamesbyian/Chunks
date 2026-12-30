package io.github.gamesbyian.chunks.storage

import android.util.AtomicFile
import java.io.DataOutputStream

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
