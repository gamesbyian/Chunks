package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.LocalDeleteSpace
import io.github.gamesbyian.chunks.storage.LocalInodeAccounting
import io.github.gamesbyian.chunks.storage.DownloadsSpaceChange
import io.github.gamesbyian.chunks.engine.LocalDeleteDataDispatch
import io.github.gamesbyian.chunks.engine.LocalDeleteDataPreview
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReadback
import io.github.gamesbyian.chunks.engine.LocalDeleteDataReceipt
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalDeleteSpaceTest {
    @get:Rule val temp = TemporaryFolder()

    /** The device's own block and link counts, without the Android call. */
    private fun real(file: File, totals: LocalInodeAccounting): Boolean {
        if (Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true
        fun unix(name: String) = (Files.getAttribute(file.toPath(), "unix:$name") as Number).toLong()
        val held = ProcessBuilder("stat", "-c", "%b", file.path).start().inputStream.bufferedReader().readText().trim().toLong()
        return totals.add(unix("dev"), unix("ino"), file.length(), held, unix("nlink"))
    }

    @Test fun onlyBlocksTheseFilesHoldAloneAreCounted() {
        val full = temp.newFile("full").apply { writeBytes(ByteArray(64 * 1024) { 1 }) }
        val sparse = temp.newFile("sparse").apply { java.io.RandomAccessFile(this, "rw").use { it.setLength(50L shl 20) } }
        val missing = File(temp.root, "not-downloaded")
        val held = requireNotNull(LocalDeleteSpace.allocated(listOf(full, sparse, missing), ::real))
        assertTrue("an unwritten file is not promised as space: $held", held in 65_536L..1_048_576L)
        Files.createLink(File(temp.root, "elsewhere").toPath(), full.toPath())
        assertNull("another name keeps the blocks", LocalDeleteSpace.allocated(listOf(full), ::real))
        assertNull(LocalDeleteSpace.allocated(listOf(sparse)) { _, _ -> throw java.io.IOException("gone") })
    }

    @Test fun theReviewAndTheResultSayWhatWasMeasured() {
        assertTrue(localDeleteBackingText(LocalDeleteDataPreview.Reviewed(2, 5_000_000)).contains("of storage; the space freed can differ"))
        assertTrue(localDeleteBackingText(LocalDeleteDataPreview.Reviewed(2)).contains("could not be measured"))
        val receipt = LocalDeleteDataReceipt(LocalDeleteDataDispatch.REQUESTED)
        assertFalse(localDeleteDataFeedback(receipt, LocalDeleteDataReadback.ABSENT).contains("Free space"))
        receipt.volumeBefore = DownloadsSpaceChange(9, 4096, 100, 40)
        assertTrue(localDeleteDataFeedback(receipt, LocalDeleteDataReadback.ABSENT).contains("Free space change unavailable"))
        receipt.volumeAfter = DownloadsSpaceChange(9, 4096, 100, 50)
        val said = localDeleteDataFeedback(receipt, LocalDeleteDataReadback.ABSENT)
        assertTrue(said, said.contains("Free space increased by 40960 bytes. This measures the whole storage volume."))
        assertEquals("nothing is claimed for an unfinished deletion", false,
            localDeleteDataFeedback(receipt, LocalDeleteDataReadback.STILL_PRESENT).contains("Free space"))
    }
}
