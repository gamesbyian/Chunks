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
        assertNotEquals(group, LocalRarMember("token", group, nested, 0).operationId)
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
        for (bad in listOf("leading/ space", "trailing /space", "outer ", " x", ".. /x", "line\tbreak", "foo:bar"))
            assertNull(LocalArchiveOutputManifest.parse(row(bad, bytes), 2))
        for (collision in listOf(path.lowercase(), "folder 1", "$path/child"))
            assertNull(LocalArchiveOutputManifest.parse(good + row(collision, bytes), 2))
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
        assertNull(LocalRarDownloadsExtraction.outputBudget(90 * mib, phone))
        // Below the low-storage reserve only the earlier small budget remains.
        assertEquals(16 * mib, LocalRarDownloadsExtraction.outputBudget(200 * mib, phone))
        assertEquals(390 * mib, LocalRarDownloadsExtraction.outputBudget(1280 * mib, phone))
        assertEquals(608 * mib, LocalRarDownloadsExtraction.outputBudget(1280 * mib, 256 * mib))
        assertEquals(LocalArchiveOutputManifest.MAX_LARGE_OUTPUT_BYTES,
            LocalRarDownloadsExtraction.outputBudget(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4))
        assertEquals(10L, LocalArchiveOutputManifest.decodeSeconds(0, 1))
        assertEquals(10L + 2048, LocalArchiveOutputManifest.decodeSeconds(2L shl 30, 2L shl 30))
        assertEquals(86_400L, LocalArchiveOutputManifest.decodeSeconds(Long.MAX_VALUE / 4, Long.MAX_VALUE / 4))
    }
}
