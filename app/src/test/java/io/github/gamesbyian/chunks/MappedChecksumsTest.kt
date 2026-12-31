package io.github.gamesbyian.chunks

import org.junit.Assert.*
import org.junit.Test

class MappedChecksumsTest {
    private val node = MappedTree.Node("id", "a b", false, 1L, "content://test/id", null)
    private val a = "a".repeat(64)
    private val b = "b".repeat(64)
    private val one = MappingCheck.Found("one/a b", node, a)
    private val two = MappingCheck.Found("two/a b", node.copy(id = "2"), b)
    private val files = listOf(one, two)

    @Test fun exactNamesAcrossFoldersAndAllRowsRequired() {
        assertEquals("$a  one/a b\n$b  two/a b\n", MappedChecksums.export(files))
        val reordered = "${b.uppercase()} *two/a b\r\n$a  one/a b\r\n"
        assertTrue(MappedChecksums.compare(files, reordered).single().contains("2 of 2"))
        val report = MappedChecksums.compare(files, "$b  one/a b\n$a  a b")
        assertTrue(report.first().contains("Other paths · 1"))
        assertEquals(listOf("Different SHA-256 · one/a b", "No supplied checksum · two/a b"), report.drop(1))
        assertTrue(MappedChecksums.compare(files, "$a  one/a b\n$b  one/a b").single().contains("repeats"))
    }

    @Test fun reviewedPathsRemainExactAndOnlyUniqueNativeRowsCanBeRead() {
        val proof = requireNotNull(PayloadChecksums.review(files.map { LocalChecksumComparison.Row(it.path, a) }))
        assertTrue(proof.compare(proof.text).single().contains("2 of 2"))

        val requested = LocalChecksumComparison.Row("picked/file", a)
        val absent = LocalChecksumComparison.Row("picked/absent", a)
        val exact = io.github.gamesbyian.chunks.engine.LocalTransferFile(12, requested.path, 1, 1, true)
        val unrelated = exact.copy(index = 10, path = "other/file")
        val algorithm = LocalChecksumComparison.Algorithm.SHA256
        val expected = listOf(requested, absent)
        assertEquals(listOf(exact, null),
            LocalChecksumManifest.plan(algorithm, expected, listOf(unrelated, exact)).entries.map { it.file })
        assertEquals(listOf(null, null), LocalChecksumManifest.plan(algorithm, expected,
            listOf(exact, exact.copy(index = 20), unrelated, exact.copy(index = 21))).entries.map { it.file })
    }

    @Test fun noPartialUnsafeOrOversizedExports() {
        for (bad in listOf(one, two.copy(payloadSha256 = null), two.copy(path = "../x"),
            two.copy(path = "line\nbreak"), two.copy(path = "c:/escape"), two.copy(path = "x".repeat(4096)))) {
            assertNull(MappedChecksums.export(listOf(one, bad)))
        }
        assertNull(MappedChecksums.export((1..257).map { one.copy(path = "f$it") }))
        assertTrue(MappedChecksums.compare(files, " ".repeat(32769)).single().contains("Nothing was compared"))
    }
}
