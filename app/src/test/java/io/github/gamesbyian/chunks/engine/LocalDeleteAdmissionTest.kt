package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.engine.LocalDeleteAdmission.DeclaredFile
import io.github.gamesbyian.chunks.engine.LocalDeleteAdmission.Refused
import io.github.gamesbyian.chunks.engine.LocalDeleteAdmission.Registration
import io.github.gamesbyian.chunks.engine.LocalDeleteAdmission.Review
import io.github.gamesbyian.chunks.engine.LocalDeleteAdmission.Scope
import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** No native library and no engine: the decision depends only on what it is given and on the files. */
class LocalDeleteAdmissionTest {
    @get:Rule val temp = TemporaryFolder()
    private val v1 = "a".repeat(40)
    private val v2 = "b".repeat(64)
    private val now = Registration(v1, v1, "Show", "/place", "token", stopped = true, verifiedV2 = null)
    private val review = Review("Show", "/place", "token")
    private fun files(vararg paths: String) = paths.map { DeclaredFile(it, padding = "/.pad/" in it || it.startsWith(".pad/")) }
    private fun write(root: File, path: String) = File(root, path).apply { parentFile!!.mkdirs(); writeText(path) }

    @Test fun anyDifferenceFromTheReviewedRowIsStale() {
        assertNull(LocalDeleteAdmission.staleReview(review, now))
        for (changed in listOf(now.copy(name = "Other"), now.copy(savePath = "/other"), now.copy(token = "later"), now.copy(infoHash = v2.take(40))))
            assertNotNull("$changed", LocalDeleteAdmission.staleReview(review, changed))
        for (bad in listOf(review.copy(name = " "), review.copy(savePath = "place"), review.copy(token = "")))
            assertFalse("$bad", bad.wellFormed)
    }

    @Test fun theFullIdentityMustMatchEverywhereAndOnlyAReviewOfARunningTransferCoversOne() {
        val hybrid = TorrentIdentity(v1, v2)
        assertNull(LocalDeleteAdmission.wrongIdentity(review, now, TorrentIdentity(v1, null)))
        assertNotNull(LocalDeleteAdmission.wrongIdentity(review, now, TorrentIdentity("c".repeat(40), null)))
        val pure = TorrentIdentity(null, v2)
        val row = now.copy(key = pure.legacyLocator(), infoHash = pure.legacyLocator(), verifiedV2 = pure)
        val full = review.copy(full = pure)
        assertNull(LocalDeleteAdmission.wrongIdentity(full, row, pure))
        assertNotNull(LocalDeleteAdmission.wrongIdentity(full, row, hybrid))
        assertNotNull(LocalDeleteAdmission.wrongIdentity(full, row.copy(verifiedV2 = null), pure))
        assertNotNull(LocalDeleteAdmission.wrongIdentity(full, row.copy(stopped = false), pure))
        assertNull(LocalDeleteAdmission.wrongIdentity(full.copy(running = true), row.copy(stopped = false), pure))
    }

    @Test fun theScopeIsExactlyTheApprovedFilesAndNamesWhatLibtorrentAlsoRemoves() {
        val root = temp.newFolder("place").canonicalFile
        write(root, "Show/one.mkv"); write(root, "Show/two.mkv"); write(root, "Show/unrelated.txt")
        val scope = LocalDeleteAdmission.scope(root, TorrentIdentity(v1, v2), files("Show/one.mkv", ".pad/12", "Show/two.mkv")) as Scope
        assertEquals(listOf(File(root, "Show/one.mkv"), File(root, "Show/two.mkv")), scope.targets)
        assertEquals("pad and both part files", 3, scope.auxiliaryKeys.size)
        assertEquals(5, scope.allKeys.size)
        assertTrue(scope.auxiliaryStillAbsent())
        write(root, ".$v1.parts")
        assertFalse("It appeared after the review", scope.auxiliaryStillAbsent())
        assertTrue(LocalDeleteAdmission.scope(root, TorrentIdentity(v1, null), files("Show/one.mkv")) is Refused)
    }

    @Test fun anUnreachablePadBelowASingleFileIsIgnoredOnlyWhileThatFileIsOrdinary() {
        val root = temp.newFolder("single").canonicalFile
        val film = write(root, "film.mkv")
        val owner = TorrentIdentity(null, v2)
        val scope = LocalDeleteAdmission.scope(root, owner, files("film.mkv", "film.mkv/.pad/5")) as Scope
        assertEquals(1, scope.auxiliaryKeys.size)
        assertTrue(scope.auxiliaryStillAbsent())
        assertTrue(film.delete() && film.mkdir())
        assertFalse(scope.auxiliaryStillAbsent())
    }

    @Test fun whatCannotBeToldApartIsRefused() {
        val root = temp.newFolder("linked").canonicalFile
        val outside = temp.newFile("outside.mkv")
        val owner = TorrentIdentity(v1, null)
        assertTrue("nothing to delete", LocalDeleteAdmission.scope(root, owner, files(".pad/1")) is Refused)
        Files.createSymbolicLink(File(root, "link.mkv").toPath(), outside.toPath())
        assertTrue("a link", LocalDeleteAdmission.scope(root, owner, files("link.mkv")) is Refused)
        assertTrue("outside the folder", LocalDeleteAdmission.scope(root, owner, files("../outside.mkv")) is Refused)
        assertTrue(outside.exists())
    }
}
