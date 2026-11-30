package io.github.gamesbyian.chunks

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class LocalArchiveOutputManifestTest {
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun row(path: String, bytes: ByteArray) = "${bytes.size}:$path:${hash(bytes)}\n"

    @Test fun orderedMembersIncludingEmptyRequireExactDigestAndEof() {
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(4, 5)
        val manifest = requireNotNull(LocalArchiveOutputManifest.parse(
            row("dir/a.bin", a) + row("empty.bin", byteArrayOf()) + row("b.bin", b), 5))
        assertEquals(5L, manifest.size)
        assertEquals(3, manifest.members.size)
        fun verifies(bytes: ByteArray, cancel: Boolean = false) =
            LocalArchiveOutputManifest.verify(manifest, ByteArrayInputStream(bytes)) { cancel }
        assertTrue(verifies(a + b))
        assertFalse(verifies(b + a))
        assertFalse(verifies(a + byteArrayOf(4, 6)))
        assertFalse(verifies(a))
        assertFalse(verifies(a + b + byteArrayOf(0)))
        assertFalse(verifies(a + b, true))
    }

    @Test fun malformedCollidingOrOverBudgetManifestIsRefused() {
        val b = byteArrayOf(1)
        val good = row("a.bin", b)
        for (wire in listOf("", good.trimEnd(), row("../x", b), row("/x", b), row("a//b", b),
            row("a.", b), row("a\\b", b), good + row("A.BIN", b),
            good + row("a.bin/child", b), row("a.bin/child", b) + good,
            good.replaceFirst("1:", "01:"), good.replaceFirst("1:", "-1:"),
            good.replaceFirst("1:", "999999999:"), good.replace(hash(b), "x".repeat(64)),
            (0..32).joinToString("") { row("f$it", byteArrayOf()) },
            "x".repeat(4097))) {
            assertNull(wire, LocalArchiveOutputManifest.parse(wire, 16))
        }
        assertNull(LocalArchiveOutputManifest.parse(good + row("b.bin", b), 1))
        assertNull(LocalArchiveOutputManifest.parse(good, 0))
    }
}
