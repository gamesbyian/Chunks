package io.github.gamesbyian.chunks

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Random
import java.util.zip.CRC32

/**
 * Test-only generator of a stored (uncompressed) multi-volume RAR5 archive with one member,
 * written from the public RAR 5 technical note (mirrors tools/rar_store_volumes.py). It embeds
 * no third-party bytes. Member data is deterministic and non-periodic.
 */
internal object RarStoreVolumeFixture {
    class Generated(val volumes: List<File>, val size: Long, val sha256: String)

    private fun vint(value: Long, out: ByteArrayOutputStream) {
        var left = value
        while (true) {
            val byte = (left and 0x7f).toInt()
            left = left ushr 7
            if (left == 0L) { out.write(byte); return }
            out.write(byte or 0x80)
        }
    }

    private fun block(kind: Long, flags: Long, fields: ByteArray, dataSize: Long? = null): ByteArray {
        val body = ByteArrayOutputStream()
        vint(kind, body)
        vint(flags or if (dataSize != null) 0x0002 else 0, body)
        dataSize?.let { vint(it, body) }
        body.write(fields)
        val sized = ByteArrayOutputStream()
        vint(body.size().toLong(), sized)
        body.writeTo(sized)
        val bytes = sized.toByteArray()
        val crc = CRC32().apply { update(bytes) }.value
        return ByteArray(4) { (crc ushr (8 * it)).toByte() } + bytes
    }

    private fun le32(value: Long) = ByteArray(4) { (value ushr (8 * it)).toByte() }

    fun writeRar5(directory: File, stem: String, member: String, size: Long, partBytes: Int, seed: Long): Generated {
        require(size > 0 && partBytes > 0)
        val parts = ((size + partBytes - 1) / partBytes).toInt()
        val whole = CRC32()
        val sha = MessageDigest.getInstance("SHA-256")
        val volumes = (0 until parts).map { number ->
            val offset = number.toLong() * partBytes
            val chunk = ByteArray(minOf(partBytes.toLong(), size - offset).toInt())
            Random(seed * 1_000_003 + number).nextBytes(chunk)
            whole.update(chunk)
            sha.update(chunk)
            val last = number == parts - 1
            val crc = if (last) whole.value else CRC32().apply { update(chunk) }.value
            val main = ByteArrayOutputStream().apply {
                vint((if (parts > 1) 0x0001L else 0L) or (if (number > 0) 0x0002L else 0L), this)
                if (number > 0) vint(number.toLong(), this)
            }.toByteArray()
            val name = member.toByteArray(Charsets.US_ASCII)
            val fields = ByteArrayOutputStream().apply {
                vint(0x0004, this) // CRC32 present
                vint(size, this)
                vint(0x20, this) // Windows archive attribute: a regular file
                write(le32(crc))
                vint(0, this) // stored
                vint(0, this) // Windows host
                vint(name.size.toLong(), this)
                write(name)
            }.toByteArray()
            val flags = (if (number > 0) 0x0008L else 0L) or (if (!last) 0x0010L else 0L)
            val file = File(directory, "$stem.part${(number + 1).toString().padStart(2, '0')}.rar")
            file.outputStream().use { out ->
                out.write(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1a, 0x07, 0x01, 0x00))
                out.write(block(1, 0, main))
                out.write(block(2, flags, fields, chunk.size.toLong()))
                out.write(chunk)
                out.write(block(5, 0, ByteArrayOutputStream().apply { vint(if (last) 0L else 1L, this) }.toByteArray()))
            }
            file
        }
        return Generated(volumes, size, sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
    }
}
