package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.LocalUnfinishedCopies.Entry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalUnfinishedCopiesTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val old = now - LocalUnfinishedCopies.IDLE_MILLIS

    /** Stands in for the platform's file status, which plain JVM tests do not have. */
    private fun read(file: File) = file.takeIf { it.isFile }?.let { Entry(it.name, it.length(), it.length(), 1, 1, it.lastModified() / 1000) }
    private fun file(name: String, size: Int, at: Long = old) =
        File(folder.root, name).apply { writeBytes(ByteArray(size)); assertTrue(setLastModified(at)) }

    @Test fun onlyIdleCopiesWithExactCacheNamesAreListedAndRemovedIfUnchanged() {
        val small = file("dav-${"a".repeat(32)}.part", 10)
        val large = file("sftp-${"b".repeat(64)}.part", 30)
        val busy = file("sftp-${"c".repeat(32)}.part", 20, now - 60_000)
        val future = file("dav-${"d".repeat(64)}.part", 20, now + 3_600_000)
        val others = listOf(file("dav-${"a".repeat(33)}.part", 5), file("dav-${"A".repeat(32)}.part", 5),
            file("x-dav-${"a".repeat(32)}.part", 5), file("media.part", 5))
        assertTrue(File(folder.root, "dav-${"e".repeat(32)}.part").mkdir())

        val found = requireNotNull(LocalUnfinishedCopies.find(folder.root, now, ::read))
        assertEquals(listOf(large.name, small.name), found.idle.map { it.name })
        assertEquals(40L, found.allocated)
        assertEquals(2, found.recent)

        assertTrue(LocalUnfinishedCopies.remove(folder.root, found.idle, ::read) { false }.isEmpty())
        small.appendBytes(ByteArray(1))
        val outside = Entry("../${others[0].name}", 5, 5, 1, 1, old / 1000)
        assertEquals(listOf(large.name), LocalUnfinishedCopies.remove(folder.root, found.idle + outside, ::read) { true }.map { it.name })
        assertTrue((others + listOf(small, busy, future)).all { it.exists() } && !large.exists())
        assertNull(LocalUnfinishedCopies.find(File(folder.root, "missing"), now, ::read))
    }
}
