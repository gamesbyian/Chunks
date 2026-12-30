package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalVerifiedFileInventory
import org.junit.Assert.*
import org.junit.Test

class LocalFileInspectionTest {
    private fun compare(digest: String, supplied: String) =
        LocalChecksumComparison.compare(LocalChecksumComparison.Algorithm.SHA256, digest, supplied, "Release/file.bin")

    @Test fun compareDocumentRequiresTheSameIndexAndBothLocalObservations() {
        val row = LocalTransferFile(1, "file.bin", 5, 5, true)
        val original = LocalFileInspection.Outcome.Observed(row, "a".repeat(64), null, false)
        val changed = "b".repeat(64)
        assertTrue(requireNotNull(original.compareDocument(original, original.sha256)).contains("match"))
        assertTrue(requireNotNull(original.compareDocument(original, changed)).contains("differ"))
        assertNull(original.compareDocument(original.copy(sha256 = changed), changed))
        assertNull(original.compareDocument(original.copy(file = row.copy(index = 2)), original.sha256))
        assertNull(original.compareDocument(LocalFileInspection.Outcome.Refused("revoked"), original.sha256))
    }

    @Test fun exactVerifiedFileLookupKeepsSparseNativeIndicesAndReviewedRows() {
        val status = LocalTransferStatus("a".repeat(40), "Release", LocalTransferState.SEEDING, true,
            1_000_000, 21, 21, 0, 0, 0, "/fixture", null, nativeReviewToken = "exact")
        val first = file(0, "Release/first.bin")
        val middle = file(3, "Release/middle.bin")
        val last = file(20, "Release/last.bin")
        val observed = LocalVerifiedFileInventory(status, listOf(first, middle, last))

        assertEquals(middle, observed.file(3))
        assertNull(observed.file(1))
        assertNull(observed.file(21))
        assertTrue(observed.containsReviewedFiles(listOf(last, first)))
        assertFalse(observed.containsReviewedFiles(listOf(middle.copy(path = "Release/replaced.bin"))))
        assertFalse(observed.containsReviewedFiles(listOf(middle.copy(index = 1))))
    }

    @Test fun onlyExactNamedSingleChecksumRowsAreCompared() {
        val digest = "ab".repeat(32)
        assertEquals(LocalChecksumComparison.State.MATCHES, compare(digest, digest + "  Release/file.bin"))
        assertEquals(LocalChecksumComparison.State.MATCHES, compare(digest, digest.uppercase() + " *Release/file.bin"))
        assertEquals(LocalChecksumComparison.State.WRONG_FILE, compare(digest, digest + "  file.bin"))
        assertEquals(LocalChecksumComparison.State.WRONG_FILE, compare(digest, digest + "  release/file.bin"))
        assertEquals(LocalChecksumComparison.State.WRONG_FILE, compare(digest, digest + "  Release/../file.bin"))
        assertEquals(LocalChecksumComparison.State.INVALID, compare(digest, digest + "  Release/file.bin\n" + digest))
        assertEquals(LocalChecksumComparison.State.INVALID, compare(digest, "x".repeat(4097)))
        assertEquals(LocalChecksumComparison.State.INVALID, compare(digest, digest + "  Release/fi\u202ele.bin"))
        assertEquals(LocalChecksumComparison.State.DIFFERS, compare(digest, "cd".repeat(32) + "  Release/file.bin"))
    }

    @Test fun sfvAndLegacyDigestLengthsAreDistinct() {
        val crc = LocalChecksumComparison.Algorithm.CRC32
        val sha1 = LocalChecksumComparison.Algorithm.SHA1
        val md5 = LocalChecksumComparison.Algorithm.MD5
        fun check(algorithm: LocalChecksumComparison.Algorithm, digest: String, input: String) =
            LocalChecksumComparison.compare(algorithm, digest, input, "Release/file name.bin")
        assertEquals(LocalChecksumComparison.State.MATCHES, check(crc, "cbf43926", "Release/file name.bin CBF43926"))
        assertEquals(LocalChecksumComparison.State.WRONG_FILE, check(crc, "cbf43926", "file name.bin CBF43926"))
        assertEquals(LocalChecksumComparison.State.INVALID, check(crc, "cbf43926", "cbf43926  Release/file name.bin"))
        assertEquals(LocalChecksumComparison.State.MATCHES, check(sha1, "ab".repeat(20), "AB".repeat(20)))
        assertEquals(LocalChecksumComparison.State.INVALID, check(sha1, "ab".repeat(20), "ab".repeat(16)))
        assertEquals(LocalChecksumComparison.State.MATCHES, check(md5, "ab".repeat(16), "ab".repeat(16) + " *Release/file name.bin"))
    }

    @Test fun suppliedChecksumHasSeparateTruthfulMatchAndMismatchStates() {
        val digest = "ab".repeat(32)
        assertEquals(LocalChecksumComparison.State.NONE, compare(digest, " "))
        assertEquals(LocalChecksumComparison.State.INVALID, compare(digest, digest + "x"))
        assertEquals(LocalChecksumComparison.State.INVALID, compare(digest, "x".repeat(64)))
        assertEquals(LocalChecksumComparison.State.MATCHES, compare(digest, digest.uppercase()))
        assertEquals(LocalChecksumComparison.State.DIFFERS, compare(digest, "c".repeat(64)))
    }

    @Test fun previewsAreTextOnlyAndStripTerminalAndDirectionControls() {
        val supplied = "<script>inert</script>\n\t" + '\u001b' + '\u202e' + "line"
        assertEquals("<script>inert</script>\n\t\uFFFD\uFFFDline",
            LocalFileInspection.inertText(supplied.toByteArray()))
        assertTrue(LocalFileInspection.wantsPreview("release/README.NFO"))
        assertTrue(LocalFileInspection.wantsPreview("release/checks.sfv"))
        assertFalse(LocalFileInspection.wantsPreview("release/video.mkv"))
        assertFalse(LocalFileInspection.wantsPreview("release/script.html"))
    }

    @Test fun fullManifestKeepsExactPathsOrderAndIneligibleRowsAcrossSupportedFormats() {
        val files = listOf(file(0, "Release/one.bin"), file(1, "Release/two words.bin"),
            file(2, "Release/ambiguous.bin"), file(3, "Release/ambiguous.bin"))
        for (algorithm in LocalChecksumComparison.Algorithm.entries) {
            val digest = "aB".repeat(algorithm.digits / 2)
            val paths = listOf("Release/two words.bin", "one.bin", "Release/ONE.bin",
                "Release/ambiguous.bin", "Release/one.bin")
            val header = if (algorithm == LocalChecksumComparison.Algorithm.CRC32) "; SFV comment\r\n" else ""
            val text = "\uFEFF" + header + paths.joinToString("\r\n") { path ->
                manifestRow(algorithm, digest, path)
            } + "\r\n\r\n"
            val plan = (manifest(text, algorithm, files) as LocalChecksumManifest.ReviewResult.Ready).plan
            assertEquals(paths, plan.entries.map { it.row.path })
            assertEquals(List(paths.size) { digest }, plan.entries.map { it.row.digest })
            assertEquals(listOf(files[1], null, null, null, files[0]), plan.entries.map { it.file })
            assertEquals(2, plan.eligibleCount)
            assertEquals(14L, plan.totalBytes)
            assertTrue(plan.canRead)
        }
    }

    @Test fun malformedRowsAndAmbiguousDocumentsAreRefusedBeforeAnyComparison() {
        val algorithm = LocalChecksumComparison.Algorithm.SHA256
        val digest = "ab".repeat(32)
        val path = "Release/one.bin"
        val valid = manifestRow(algorithm, digest, path)
        val bad = listOf("", digest, "bad", "$valid\n$valid", "$valid\n; comment",
            "$valid\nsha256 ($path) = $digest", "$valid\n$digest  ../one.bin",
            "$digest  /absolute.bin", "$digest  C:/absolute.bin", "$digest  Release//one.bin",
            "$digest  Release/./one.bin", "$digest  Release\\one.bin", "$digest  Release/fi\u202ele.bin",
            "\\$valid", "$digest  " + "x".repeat(LocalChecksumComparison.MAX_INPUT),
            (0..LocalChecksumManifest.MAX_ROWS).joinToString("\n") { "$digest  Release/$it.bin" })
        for (document in bad)
            assertTrue(document.take(100), manifest(document, algorithm, listOf(file(0, path))) is
                LocalChecksumManifest.ReviewResult.Refused)
        for (document in listOf(byteArrayOf(0xc3.toByte(), 0x28), ByteArray(LocalChecksumManifest.MAX_BYTES + 1)))
            assertTrue(LocalChecksumManifest.review(document.inputStream(), algorithm, emptyList()) is
                LocalChecksumManifest.ReviewResult.Refused)
        assertTrue(LocalChecksumManifest.review(valid.byteInputStream(), algorithm, emptyList()) { true } is
            LocalChecksumManifest.ReviewResult.Refused)
    }

    @Test fun manifestCapsTotalPayloadAndNeverNormalizesUnicodePaths() {
        val algorithm = LocalChecksumComparison.Algorithm.SHA256
        val digest = "ab".repeat(32)
        val text = "$digest  Release/A.bin\n$digest  Release/B.bin\n$digest  Release/é.bin"
        val files = listOf(file(0, "Release/A.bin", LocalPinnedPayloadRead.MAX_BYTES),
            file(1, "Release/B.bin", 1), file(2, "Release/e\u0301.bin"))
        val plan = (manifest(text, algorithm, files) as LocalChecksumManifest.ReviewResult.Ready).plan
        assertEquals(listOf(files[0], files[1], null), plan.entries.map { it.file })
        assertEquals(LocalPinnedPayloadRead.MAX_BYTES + 1, plan.totalBytes)
        assertFalse(plan.canRead)
        val absent = (manifest(text, algorithm, emptyList()) as LocalChecksumManifest.ReviewResult.Ready).plan
        assertFalse(absent.canRead)
    }

    private fun file(index: Int, path: String, bytes: Long = 7) =
        LocalTransferFile(index, path, bytes, bytes, true)

    private fun manifest(text: String, algorithm: LocalChecksumComparison.Algorithm, files: List<LocalTransferFile>) =
        LocalChecksumManifest.review(text.byteInputStream(), algorithm, files)

    private fun manifestRow(algorithm: LocalChecksumComparison.Algorithm, digest: String, path: String) =
        if (algorithm == LocalChecksumComparison.Algorithm.CRC32) "$path $digest" else "$digest *$path"
}
