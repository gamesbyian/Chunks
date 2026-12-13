package io.github.gamesbyian.chunks

import java.io.InputStream
import java.security.MessageDigest

/** Names and hashes are sensitive and live only for this review. No output path comes from a directory. */
internal class LocalRarMember(
    private val token: String,
    private val groupId: String,
    private val manifest: LocalArchiveOutputManifest.Manifest,
    private val index: Int
) {
    val member = manifest.members[index]
    val name = member.path.substringAfterLast('/')

    // The owned Downloads publisher disallows commas. Show this exact proposal before Save.
    val requestedName = name.replace(',', '_')

    // Only a whole, flat, one-file extraction can back an existing group cleanup receipt.
    val operationId = if (manifest.members.size == 1 && requestedName == member.path) groupId else
        MessageDigest.getInstance("SHA-256").digest(
            "rar-member-v1:$groupId:${member.path}:${member.size}:${member.sha256}".toByteArray()
        ).take(16).joinToString("") { "%02x".format(it.toInt() and 255) }

    fun sameSource(nativeToken: String, group: String) = nativeToken == token && group == groupId

    fun matches(nativeToken: String, group: String, current: LocalArchiveOutputManifest.Manifest) =
        sameSource(nativeToken, group) && current == manifest

    /** Called only on the independently verified, rewound stage. Hide all sibling bytes from the publisher. */
    fun open(bytes: InputStream, stopped: () -> Boolean): InputStream? {
        var skip = manifest.members.take(index).sumOf { it.size }
        val buffer = ByteArray(32 * 1024)
        while (skip > 0) {
            if (stopped()) return null
            val count = bytes.read(buffer, 0, minOf(buffer.size.toLong(), skip).toInt())
            if (count <= 0 || count > skip) return null
            skip -= count
        }
        if (stopped()) return null
        return object : InputStream() {
            private var left = member.size
            override fun read(): Int {
                if (left == 0L) return -1
                return bytes.read().also { if (it >= 0) left-- }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
                if (len == 0) return 0
                if (left == 0L) return -1
                return bytes.read(b, off, minOf(left, len.toLong()).toInt()).also {
                    if (it > 0) left -= it
                }
            }
        }
    }
}
