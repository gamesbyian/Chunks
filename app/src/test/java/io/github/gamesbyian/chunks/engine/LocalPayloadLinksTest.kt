package io.github.gamesbyian.chunks.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** F03.20 over real files and the JVM's own lstat: hard links, symbolic links, absent and unreadable files. */
class LocalPayloadLinksTest {
    @get:Rule val temp = TemporaryFolder()
    private fun file(root: File, name: String, size: Int) = File(root, name).apply { parentFile!!.mkdirs(); writeBytes(ByteArray(size)) }
    private val bytes: (Long) -> String = { "$it B" }

    @Test fun filesWithNoOtherLinkAreAllFreed() {
        val root = temp.newFolder("r")
        file(root, "J/a", 100); file(root, "J/b", 50)
        val review = LocalPayloadLinks.review(root.path, listOf("J/a", "J/b", "J/missing"), emptyList(), NioLinkStat) as LocalPayloadLinks.Review.Known
        assertEquals(LocalPayloadLinks.Review.Known(3, 2, 0, emptyList(), emptyList(), 150, 0), review)
        assertEquals("None of the 2 files here has another link. Deleting frees about 150 B.", LocalPayloadLinks.describe(review, bytes))
    }

    @Test fun aLinkOutsideTheJobKeepsItsBytesAndTheTransferHoldingItIsNamed() {
        val root = temp.newFolder("r")
        file(root, "J/a", 100); file(root, "J/b", 50)
        val library = temp.newFolder("library")
        Files.createLink(File(library, "a-copy").toPath(), File(root, "J/a").toPath())
        val crossSeed = temp.newFolder("cross")
        Files.createLink(File(crossSeed, "b").toPath(), File(root, "J/b").toPath())
        val others = listOf(LocalPayloadLinks.Other("Unrelated", listOf(file(temp.root, "u/x", 10).path)),
            LocalPayloadLinks.Other("Cross seed", listOf(File(crossSeed, "b").path)))
        val review = LocalPayloadLinks.review(root.path, listOf("J/a", "J/b"), others, NioLinkStat) as LocalPayloadLinks.Review.Known
        assertEquals(2, review.linkedElsewhere)
        assertEquals(listOf("Cross seed"), review.sharedWith)
        assertEquals(0L, review.freedBytes); assertEquals(150L, review.keptBytes)
        val text = LocalPayloadLinks.describe(review, bytes)
        assertTrue(text, text.startsWith("2 of 2 files also have another name on this storage, including in \"Cross seed\": J/a, J/b."))
        assertTrue(text, text.endsWith("so this frees about 0 B."))
    }

    /** Invariant control `payload-links-own-names-count-as-elsewhere`: two names inside the job are not "elsewhere". */
    @Test fun twoNamesOfOneFileInsideTheJobAreBothDeletedSoTheyAreFreedOnce() {
        val root = temp.newFolder("r")
        file(root, "J/a", 100)
        Files.createLink(File(root, "J/a2").toPath(), File(root, "J/a").toPath())
        val review = LocalPayloadLinks.review(root.path, listOf("J/a", "J/a2"), emptyList(), NioLinkStat) as LocalPayloadLinks.Review.Known
        assertEquals(0, review.linkedElsewhere)
        assertEquals("one inode is counted once", 100L, review.freedBytes)
    }

    /** Invariant control `payload-links-unreadable-as-unshared`: a file whose links cannot be read makes the whole review unknown. */
    @Test fun anUnreadableFileMakesTheReviewUnknownWithNoFreedFigure() {
        val root = temp.newFolder("r")
        file(root, "J/a", 100); file(root, "J/b", 50)
        val stat = LocalLinkStat { if (it.endsWith("/b")) throw java.io.IOException("denied") else NioLinkStat.lstat(it) }
        val review = LocalPayloadLinks.review(root.path, listOf("J/a", "J/b"), emptyList(), stat)
        assertEquals(LocalPayloadLinks.Review.Unknown("A file's links could not be read"), review)
        val text = LocalPayloadLinks.describe(review, bytes)
        assertTrue(text, "unknown" in text && "frees about" !in text)
        val other = LocalPayloadLinks.review(root.path, listOf("J/a"), listOf(LocalPayloadLinks.Other("X", listOf("/x"))),
            LocalLinkStat { p -> if (p == "/x") throw java.io.IOException("denied") else LocalLinkFacts(1, 1, 2, 100, 0x8000) })
        assertEquals("another transfer that cannot be read is unknown, not unshared",
            LocalPayloadLinks.Review.Unknown("Another transfer's files could not be read"), other)
    }

    @Test fun symbolicLinksAndImpossibleFactsAreUnknown() {
        val root = temp.newFolder("r")
        val target = file(temp.root, "elsewhere/t", 10)
        File(root, "J").mkdirs()
        Files.createSymbolicLink(File(root, "J/a").toPath(), target.toPath())
        assertEquals(LocalPayloadLinks.Review.Unknown("A file is a symbolic link"),
            LocalPayloadLinks.review(root.path, listOf("J/a"), emptyList(), NioLinkStat))
        assertEquals(LocalPayloadLinks.Review.Unknown("A file reported impossible link facts"),
            LocalPayloadLinks.review(root.path, listOf("J/a"), emptyList(), LocalLinkStat { LocalLinkFacts(1, 1, 0, 1, 0x8000) }))
        // More names for one inode than it has links: a race or an alias, never counted.
        assertEquals(LocalPayloadLinks.Review.Unknown("Link facts changed while being read"),
            LocalPayloadLinks.review(root.path, listOf("J/a", "J/b"), emptyList(), LocalLinkStat { LocalLinkFacts(1, 1, 1, 1, 0x8000) }))
        assertEquals(LocalPayloadLinks.Review.Unknown("Too many files to check"),
            LocalPayloadLinks.review(root.path, emptyList(), emptyList(), NioLinkStat))
    }

    @Test fun nothingPresentIsSaidPlainly() {
        val root = temp.newFolder("r")
        val review = LocalPayloadLinks.review(root.path, listOf("J/a"), emptyList(), NioLinkStat)
        assertEquals("None of this transfer's files are in its folder now.", LocalPayloadLinks.describe(review, bytes))
    }
}
