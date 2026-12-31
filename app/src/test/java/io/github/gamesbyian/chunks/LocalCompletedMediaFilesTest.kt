package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.media.HostMediaReadPort
import io.github.gamesbyian.chunks.media.MediaFileHint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Local media evidence is limited to verified, completed regular files inside the real save folder. */
class LocalCompletedMediaFilesTest {
    private val root: File = Files.createTempDirectory("local-media").toFile()
    private fun write(path: String, bytes: ByteArray) = File(root, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
    private fun file(i: Int, path: String, size: Long, done: Long) = LocalTransferFile(i, path, size, done, true)

    @Test fun onlyCompleteAiffRowsEnterTheInspectionPicker() {
        val rows = listOf(file(0, "first.AIFF", 100, 100), file(1, "second.aif", 200, 200),
            file(2, "partial.aif", 100, 99), file(3, "compressed.aifc", 100, 100))
        assertEquals(listOf("first.AIFF", "second.aif"),
            LocalCompletedMediaFiles(root.absolutePath, rows).inspectableFiles.map { it.path })
    }

    @Test fun onlyCompletedExactSizeFilesAreEligibleForPhysicalReview() {
        val cover = ByteArray(1234) { 7 }
        write("Album/cover.jpg", cover)
        write("Album/01.flac", ByteArray(500))
        write("Album/02.flac", ByteArray(90)) // completed per engine, wrong size on disk
        val files = listOf(file(0, "Album/cover.jpg", 1234, 1234), file(1, "Album/01.flac", 1000, 500),
            file(2, "Album/02.flac", 100, 100))
        val local = LocalCompletedMediaFiles(root.absolutePath, files, HostMediaReadPort)
        assertEquals(3, local.hints.size)
        assertArrayEquals(cover, local.read(MediaFileHint("Album/cover.jpg", 1234)))
        assertNull("Partly downloaded files are never read", local.open(MediaFileHint("Album/01.flac")))
        assertNull("A size mismatch is not the verified file", local.open(MediaFileHint("Album/02.flac")))
        assertNull("Unlisted paths are refused", local.open(MediaFileHint("Album/other.jpg")))
        assertNull("A contradictory size hint is refused", local.open(MediaFileHint("Album/cover.jpg", 100)))
        assertArrayEquals(cover, local.read(MediaFileHint("Album/cover.jpg")))
    }

    @Test fun pinnedReadsFillOnlyTheRequestedRangeAndRefuseReplacement() {
        val payload = write("movie.mkv", byteArrayOf(1, 2, 3, 4))
        val local = LocalCompletedMediaFiles(root.absolutePath, listOf(file(0, "movie.mkv", 4, 4)), HostMediaReadPort)
        val source = requireNotNull(local.open(MediaFileHint("movie.mkv")))
        val buffer = ByteArray(7) { 9 }
        assertEquals(3, source.readInto(1, buffer, 2, 4))
        assertArrayEquals(byteArrayOf(9, 9, 2, 3, 4, 9, 9), buffer)

        val retired = File(root, "old.mkv")
        assertTrue(payload.renameTo(retired))
        write("movie.mkv", ByteArray(4) { 8 })
        assertTrue(runCatching { source.readInto(0, buffer, 0, 4) }.exceptionOrNull() is java.io.IOException)
        assertArrayEquals(byteArrayOf(9, 9, 2, 3, 4, 9, 9), buffer)
    }

    @Test fun ambiguousRowsAndExcessCompletionNeverBecomeReadAuthority() {
        val a = file(0, "movie.mkv", 8, 8)
        assertEquals(mapOf(a.path to a), LocalCompletedMediaFiles.eligible(listOf(a)))
        assertEquals(emptyMap<String, LocalTransferFile>(), LocalCompletedMediaFiles.eligible(
            listOf(a, file(1, a.path, 8, 0))))
        assertEquals(emptyMap<String, LocalTransferFile>(), LocalCompletedMediaFiles.eligible(
            listOf(a, file(0, "other.mkv", 8, 8))))
        assertEquals(emptyMap<String, LocalTransferFile>(), LocalCompletedMediaFiles.eligible(
            listOf(file(0, a.path, 8, 9))))
    }

    @Test fun archiveBoundariesRequireTheExactUniqueRowAndMayBeIncomplete() {
        val selected = file(0, "archive.part1.rar", 16, 8)
        write(selected.path, ByteArray(16))
        val unrelated = file(1, "other", 16, 16)
        fun open(rows: List<LocalTransferFile>, requested: LocalTransferFile = selected) =
            LocalCompletedMediaFiles(root.absolutePath, rows, HostMediaReadPort).openPieceBoundary(requested)

        assertNotNull(open(listOf(selected, unrelated, unrelated)))
        assertNull(open(listOf(selected), selected.copy(doneBytes = 16)))
        assertNull(open(listOf(selected, unrelated.copy(index = selected.index))))
        assertNull(open(listOf(selected, unrelated.copy(index = selected.index), selected)))
        assertNull(open(listOf(selected, unrelated.copy(path = selected.path))))
    }

    @Test fun symlinksEscapesAndMissingFoldersAreRefused() {
        val outside = Files.createTempDirectory("outside").toFile()
        File(outside, "secret.jpg").writeBytes(ByteArray(10))
        Files.createSymbolicLink(File(root, "link.jpg").toPath(), File(outside, "secret.jpg").toPath())
        val files = listOf(file(0, "link.jpg", 10, 10), file(1, "../secret.jpg", 10, 10))
        val local = LocalCompletedMediaFiles(root.absolutePath, files, HostMediaReadPort)
        assertNull(local.open(MediaFileHint("link.jpg")))
        assertNull(local.open(MediaFileHint("../secret.jpg")))
        assertNull(LocalCompletedMediaFiles(File(root, "missing").absolutePath, files, HostMediaReadPort).open(MediaFileHint("link.jpg")))
        assertNull(LocalCompletedMediaFiles("relative/path", files, HostMediaReadPort).open(MediaFileHint("link.jpg")))
    }
}
