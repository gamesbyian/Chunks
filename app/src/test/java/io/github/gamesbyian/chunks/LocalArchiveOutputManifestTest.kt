package io.github.gamesbyian.chunks

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class LocalArchiveOutputManifestTest {
    @Test fun separatePublicationSpaceCannotBeInferredFromPrivateStaging() {
        val mib = 1L shl 20
        assertFalse(LocalArchiveSpace.fits(1, null))
        assertFalse(LocalArchiveSpace.fits(1, 64 * mib))
        assertTrue(LocalArchiveSpace.fits(mib, 65 * mib))
        assertFalse(LocalArchiveSpace.fits(Long.MAX_VALUE, Long.MAX_VALUE))
        val small = LocalArchiveSpace.report(8, 20, 12, 100, 65 * mib)
        assertTrue(small.contains("40 bytes before"))
        val large = LocalArchiveSpace.report(129 * mib, 20, 12, 100, null)
        assertTrue(large.contains("32 bytes before"))
        assertTrue(large.contains("Downloads space unknown"))
    }

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun row(path: String, bytes: ByteArray) = "${bytes.size}:$path:${hash(bytes)}\n"

    @Test fun selectedDocumentStopsAtItsOwnBoundaryAndNeverApprovesGroupCleanup() {
        val a = ByteArray(33000) { 42 }
        val b = byteArrayOf(33, 21)
        val group = "a".repeat(32)
        val manifest = requireNotNull(LocalArchiveOutputManifest.parse(
            row("a/report.txt", a) + row("empty.txt", byteArrayOf()) + row("b/report.txt", b), 40000))
        val choices = manifest.members.indices.map { LocalRarMember("token", group, manifest, it) }
        val ids = choices.map { it.operationId }
        assertEquals(3, ids.toSet().size)
        assertFalse(group in ids)
        assertEquals("report.txt", choices.last().name)
        for ((index, item) in choices.withIndex()) {
            val selected = requireNotNull(item.open((a + b).inputStream()) { false })
            assertArrayEquals(listOf(a, byteArrayOf(), b)[index], selected.readBytes())
            assertEquals(-1, selected.read())
            assertTrue(item.matches("token", group, manifest))
            assertFalse(item.matches("new", group, manifest))
            assertFalse(item.matches("token", "different", manifest))
            assertFalse(item.matches("token", group, manifest.copy(members = manifest.members.reversed())))
            assertNull(item.open((a + b).inputStream()) { true })
        }
        assertNull(choices.last().open(b.inputStream()) { false })
        val single = requireNotNull(LocalArchiveOutputManifest.parse(row("only.bin", b), 2))
        assertEquals(group, LocalRarMember("token", group, single, 0).operationId)
        val nested = requireNotNull(LocalArchiveOutputManifest.parse(row("dir/only.bin", b), 2))
        assertEquals("fd352396e69cba9ef7db6e393b5a5ca8", LocalRarMember("token", group, nested, 0).operationId)
    }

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
        var revoked = false
        val revokedAtEof = object : ByteArrayInputStream(a + b) {
            override fun read(): Int = super.read().also { if (it == -1) revoked = true }
        }
        assertFalse(LocalArchiveOutputManifest.verify(manifest, revokedAtEof) { revoked })
    }

    @Test fun preservesInteriorPunctuationWithoutAcceptingComponentAliases() {
        val bytes = byteArrayOf(1)
        val path = "Folder 1/Read me, please (2).txt"
        val good = row(path, bytes)
        val manifest = requireNotNull(LocalArchiveOutputManifest.parse(good, 2))
        assertEquals(path, manifest.members.single().path)
        assertEquals("Read me, please (2).txt", LocalRarMember("token", "a".repeat(32), manifest, 0).name)
        val group = "a".repeat(32)
        val choice = LocalRarMember("token", group, manifest, 0)
        assertEquals("Read me_ please (2).txt", choice.requestedName)
        val flat = requireNotNull(LocalArchiveOutputManifest.parse(row(choice.name, bytes), 2))
        val renamed = LocalRarMember("token", group, flat, 0)
        assertNotEquals(group, renamed.operationId)
        assertNotEquals(choice.operationId, renamed.operationId)
        assertFalse(choice.matches("token", group, flat))
        for (bad in listOf("leading/ space", "trailing /space", "outer ", " x", ".. /x", "line\tbreak", "c:/drive", "a%2fb", "a%"))
            assertNull(LocalArchiveOutputManifest.parse(row(bad, bytes), 2))
        for (collision in listOf(path.lowercase(), "folder 1", "$path/child"))
            assertNull(LocalArchiveOutputManifest.parse(good + row(collision, bytes), 2))
    }

    @Test fun ordinaryNamesCrossTheWireExactly() {
        val b = byteArrayOf(1)
        fun wire(path: String) = row(LocalArchiveOutputManifest.encodePath(path), b)
        val names = listOf("Don't Stop [Live] & More!.flac", "100%25: a.txt", "caf\u00e9/\u65e5\u672c \uD842\uDFB7.mkv", "a;b=c+d@e#f$~.txt")
        assertEquals("Don%27t Stop %5BLive%5D %26 More%21.flac", LocalArchiveOutputManifest.encodePath(names[0]))
        assertEquals("100%2525%3A a.txt", LocalArchiveOutputManifest.encodePath(names[1]))
        assertEquals("caf%C3%A9/%E6%97%A5%E6%9C%AC %F0%A0%AE%B7.mkv", LocalArchiveOutputManifest.encodePath(names[2]))
        val all = names.joinToString("") { wire(it) }
        assertTrue(all.all { it.code in 10..126 })
        assertEquals(names, LocalArchiveOutputManifest.parse(all, 9)?.members?.map { it.path })
        // The same name in another case, or composed differently, is the same file.
        for (alias in listOf("CAF\u00c9/\u65e5\u672c \uD842\uDFB7.MKV", "cafe\u0301/\u65e5\u672c \uD842\uDFB7.mkv", "caf\u00c9", names[0].uppercase()))
            assertNull(alias, LocalArchiveOutputManifest.parse(all + wire(alias), 9))
        // Only the one canonical spelling is a name; nothing can hide a separator or an unreadable byte.
        for (bad in listOf("%61.txt", "a%c3%a9", "a%C3", "a%2Fb", "a%0Ab", "a%5Cb", "%E2%80%AEa", "a%EE%82%80", "%2E%2E/x", "a%ED%A0%80"))
            assertNull(bad, LocalArchiveOutputManifest.parse(row(bad, b), 9))
        assertFalse(LocalArchiveOutputManifest.validPath("half\uD842.txt"))
        assertFalse(LocalArchiveOutputManifest.validPath("\uDFB7half.txt"))
        assertFalse(LocalArchiveOutputManifest.validPath(List(17) { "d" }.joinToString("/")))
        assertTrue(LocalArchiveOutputManifest.validPath("x".repeat(512)))
        assertFalse(LocalArchiveOutputManifest.validPath("x".repeat(513)))
        val many = (1..LocalArchiveOutputManifest.MAX_MEMBERS).map { "Season 1/Show [$it].mkv" }
        assertEquals(many, LocalArchiveOutputManifest.parse(many.joinToString("") { wire(it) }, 1_000)?.members?.map { it.path })
    }

    @Test fun malformedCollidingOrOverBudgetManifestIsRefused() {
        val b = byteArrayOf(1)
        val good = row("a.bin", b)
        for (wire in listOf("", good.trimEnd(), row("../x", b), row("/x", b), row("a//b", b),
            row("a.", b), row("a\\b", b), good + row("A.BIN", b),
            good + row("a.bin/child", b), row("a.bin/child", b) + good,
            good.replaceFirst("1:", "01:"), good.replaceFirst("1:", "-1:"),
            good.replaceFirst("1:", "999999999:"), good.replace(hash(b), "x".repeat(64)),
            (0..LocalArchiveOutputManifest.MAX_MEMBERS).joinToString("") { row("f$it", byteArrayOf()) },
            "x".repeat(LocalArchiveOutputManifest.MAX_WIRE_BYTES + 1))) {
            assertNull(wire, LocalArchiveOutputManifest.parse(wire, 16))
        }
        assertNull(LocalArchiveOutputManifest.parse(good + row("b.bin", b), 1))
        assertNull(LocalArchiveOutputManifest.parse(good, 0))
    }

    @Test fun largeOutputsParseWithinTheirBudgetAndSpaceDerivedLimits() {
        val sha = "0".repeat(64)
        val big = 5L * 1024 * 1024 * 1024 + 3
        val wire = "$big:Show/Episode.mkv:$sha\n"
        assertEquals(big, LocalArchiveOutputManifest.parse(wire, big)?.size)
        assertNull(LocalArchiveOutputManifest.parse(wire, big - 1))
        assertNull(LocalArchiveOutputManifest.parse(wire, LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES + 1))
        assertNull(LocalArchiveOutputManifest.parse("123456789012:a.bin:$sha\n", LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES))
        // A private checked output plus its Downloads copy must both fit beyond the reserve.
        val mib = 1024L * 1024
        val phone = 64L * 1024 * mib
        assertNull(LocalArchiveSpace.outputBudget(90 * mib, phone))
        // Below the low-storage reserve only the earlier small budget remains.
        assertEquals(16 * mib, LocalArchiveSpace.outputBudget(200 * mib, phone))
        assertEquals(390 * mib, LocalArchiveSpace.outputBudget(1280 * mib, phone))
        assertEquals(608 * mib, LocalArchiveSpace.outputBudget(1280 * mib, 256 * mib))
        assertEquals(LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES,
            LocalArchiveSpace.outputBudget(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4))
        assertEquals(10L, LocalArchiveDecodeTime.decodeSeconds(0, 1))
        assertEquals(55_000L, LocalArchiveDecodeTime.parentMs(0, 1))
        assertEquals(10L + 2048, LocalArchiveDecodeTime.decodeSeconds(2L shl 30, 2L shl 30))
        assertEquals(86_400L, LocalArchiveDecodeTime.decodeSeconds(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4))
    }
}
