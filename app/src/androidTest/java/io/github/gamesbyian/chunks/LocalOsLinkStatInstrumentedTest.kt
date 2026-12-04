package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalPayloadLinks
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/** F03.20 on Android's own lstat: the adapter the app's engine uses for the delete-data link review. */
@RunWith(AndroidJUnit4::class)
class LocalOsLinkStatInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun androidLstatReportsRegularFilesSymlinksAbsenceAndHardLinks() {
        val root = File(context.filesDir, "os-link-stat").apply { deleteRecursively(); mkdirs() }
        try {
            val file = File(root, "J/a.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(3000) { 1 }) }
            val facts = LocalOsLinkStat.lstat(file.path)!!
            assertTrue(facts.regular); assertEquals(1L, facts.links); assertEquals(3000L, facts.size)
            assertNull(LocalOsLinkStat.lstat(File(root, "J/missing").path))
            Files.createSymbolicLink(File(root, "J/s").toPath(), file.toPath())
            assertTrue(LocalOsLinkStat.lstat(File(root, "J/s").path)!!.symlink)
            assertEquals(LocalPayloadLinks.Review.Known(1, 1, 0, emptyList(), emptyList(), 3000, 0),
                LocalPayloadLinks.review(root.path, listOf("J/a.bin"), emptyList(), LocalOsLinkStat))
            try {
                Files.createLink(File(root, "outside.bin").toPath(), file.toPath())
            } catch (denied: java.nio.file.AccessDeniedException) {
                // App SELinux policy can deny link(); the JVM and real-libtorrent tests cover shared inodes then.
                Assume.assumeNoException(denied)
            }
            val linked = LocalOsLinkStat.lstat(file.path)!!
            assertEquals(2L, linked.links)
            assertEquals(facts.inode, LocalOsLinkStat.lstat(File(root, "outside.bin").path)!!.inode)
            val review = LocalPayloadLinks.review(root.path, listOf("J/a.bin"), emptyList(), LocalOsLinkStat) as LocalPayloadLinks.Review.Known
            assertEquals(1, review.linkedElsewhere); assertEquals(0L, review.freedBytes)
        } finally { root.deleteRecursively() }
    }
}
