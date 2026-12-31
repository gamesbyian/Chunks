package io.github.gamesbyian.chunks

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Stable framing used by the existing ZIP, RAR and 7z publication receipts. */
internal class ArchiveReceiptDigest(vararg fields: String) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val length = ByteBuffer.allocate(Int.SIZE_BYTES)

    init {
        fields.forEach(::field)
    }

    fun field(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        length.putInt(0, bytes.size)
        digest.update(length.array())
        digest.update(bytes)
    }

    fun finish(): String = digest.digest().toHexString(0, 16)
}

internal fun archiveReceiptId(vararg fields: String): String = ArchiveReceiptDigest(*fields).finish()
