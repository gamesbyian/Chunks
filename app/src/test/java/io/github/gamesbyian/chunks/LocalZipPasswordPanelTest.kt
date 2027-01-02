package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Inspection
import io.github.gamesbyian.chunks.LocalZipTransferExtraction.Outcome
import io.github.gamesbyian.chunks.engine.LocalEpisodeFocusPlanner
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalZipPasswordPanelTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "c".repeat(40)
    private val file = LocalTransferFile(0, "Release/Pack.zip", 5000, 5000, true)
    private val review = LocalZipTransferExtraction.Review(hash, "token", "/storage/emulated/0/Download", null, listOf(file))
    private val calls = CopyOnWriteArrayList<String>()
    private val secrets = CopyOnWriteArrayList<CharArray>()

    private fun unused(): Nothing = error("Not part of ZIP review")
    private val port = object : LocalDetailsPort {
        override fun status(infoHash: String): LocalTransferStatus? = null
        override fun files(infoHash: String): List<LocalTransferFile>? = null
        override fun setFileWanted(infoHash: String, reviewed: LocalTransferFile, wanted: Boolean) = unused()
        override fun setFilePriority(infoHash: String, reviewed: LocalTransferFile, priority: Int) = unused()
        override fun setFilesWantedBatch(infoHash: String, reviewed: List<LocalTransferFile>, wanted: Boolean) = unused()
        override fun focusEpisodesOnce(infoHash: String, plan: LocalEpisodeFocusPlanner.Plan) = unused()
        override fun removeKeepingDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
        override fun removeWithDataIfMatching(infoHash: String, name: String, savePath: String, token: String) = unused()
        override fun zipReview(infoHash: String) = review
        override fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
            file: LocalTransferFile, password: CharArray?, authorized: () -> Boolean): Inspection {
            val typed = String(password!!).also { secrets += password }
            calls += "inspect:$typed"
            return when (typed) {
                "" -> Inspection.NeedsPassword(false)
                "right" -> Inspection.Verified(file, "0".repeat(64),
                    listOf(LocalZipTransferExtraction.Member("Notes.txt", 310, "1".repeat(64))), encrypted = true)
                else -> Inspection.NeedsPassword(true)
            }
        }
        override fun saveZipMembers(context: android.content.Context, review: LocalZipTransferExtraction.Review,
            verified: Inspection.Verified, chosen: Set<String>, password: CharArray?, authorized: () -> Boolean): Outcome {
            calls += "save:${String(password!!)}:$chosen"
            secrets += password
            return Outcome.Saved(1, 0, 0, 1)
        }
    }

    private fun settle(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aProtectedZipAsksForItsPasswordAndNeverKeepsIt() {
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalZipTransferPanel(hash, { port }, null) } }
        rule.onNodeWithText("Review ZIP archives…").performClick()
        settle("Review files inside this ZIP")
        assertTrue(rule.onAllNodesWithTag("chunks.local.zip.password").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("protected by a password")
        rule.onNodeWithTag("chunks.local.zip.password").performScrollTo().performTextInput("wrong")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("That password is wrong")
        rule.onNodeWithTag("chunks.local.zip.password").performScrollTo().performTextReplacement("right")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("checked against their sizes and integrity codes")
        rule.onNodeWithTag("chunks.local.zip.save-all").performScrollTo().performClick()
        settle("1 new file(s) saved and verified")
        assertEquals(listOf("inspect:", "inspect:wrong", "inspect:right", "save:right:[Notes.txt]"), calls)
        assertTrue(secrets.all { secret -> secret.all { it == '\u0000' } })

        // Closing the review forgets what was typed.
        rule.onNodeWithText("Hide ZIP archive review").performScrollTo().performClick()
        rule.onNodeWithText("Review ZIP archives…").performClick()
        settle("Review files inside this ZIP")
        rule.onNodeWithText("Review files inside this ZIP").performScrollTo().performClick()
        settle("protected by a password")
        assertEquals("inspect:", calls.last())
    }

    /** The ZIPs of one folder are offered as one archive, all of them together, and only once each is complete. */
    @Test fun aFoldersZipsCanBeOpenedAsOneArchive() {
        fun zip(index: Int, path: String, done: Long = 5000) = LocalTransferFile(index, path, 5000, done, true)
        val here = listOf(zip(2, "Release/p1.zip"), zip(1, "Release/p2.zip"))
        var zips = listOf(zip(0, "alone.zip"), here[1], here[0])
        val pack = object : LocalDetailsPort by port {
            override fun zipReview(infoHash: String) = review.copy(zips = zips)
            override fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
                file: LocalTransferFile, password: CharArray?, authorized: () -> Boolean): Inspection {
                assertEquals(here, (review.root as LocalArchiveRoot.ZipPack).files)
                calls += "inspect:${file.path}"
                return Inspection.Verified(file, "0".repeat(64), listOf(
                    LocalZipTransferExtraction.Member("p.rar", 4000, "0".repeat(64), source = true,
                        inner = LocalZipTransferExtraction.Inner(1, null)),
                    LocalZipTransferExtraction.Member("en.txt", 310, "2".repeat(64), listOf("p.rar"))))
            }
        }
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalZipTransferPanel(hash, { pack }, null) } }
        fun openSecond() {
            rule.onNodeWithText("Review ZIP archives…").performScrollTo().performClick()
            settle("ZIP 1 of 3")
            assertTrue("one ZIP alone in its folder", rule.onAllNodesWithTag("chunks.local.zip.pack").fetchSemanticsNodes().isEmpty())
            rule.onNodeWithText("Next ZIP").performScrollTo().performClick()
            // The offer comes with the second ZIP's own review, which is read off the main thread.
            rule.waitUntil(10_000) { rule.onAllNodesWithTag("chunks.local.zip.pack").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag("chunks.local.zip.pack").performScrollTo().performClick()
        }
        openSecond()
        rule.onNodeWithText("Review files at every level").performScrollTo().performClick()
        settle("en.txt · ")
        assertEquals(listOf("inspect:Release/p1.zip"), calls)
        rule.onNodeWithText("Hide ZIP archive review").performScrollTo().performClick()
        zips = listOf(zips[0], here[1], zip(2, "Release/p1.zip", done = 10))
        openSecond()
        settle("must be complete and verified first")
    }

    /** A RAR that holds another one is reviewed as its own root: the panel names it once and offers what is inside. */
    @Test fun aRarThatHoldsArchivesOffersToOpenThem() {
        val volume = LocalTransferFile(3, "Release/subs.rar", 5000, 5000, true)
        val candidate = requireNotNull(io.github.gamesbyian.chunks.model.RarVolumeCandidates.identify(listOf(volume))).single()
        val root = LocalArchiveRoot.Rar(LocalArchiveInventory.Review(hash, "token", "/storage/emulated/0/Download",
            1_000_000, true, candidates = listOf(candidate)), candidate)
        val lead = LocalZipTransferExtraction.Member(volume.path, 5000, "0".repeat(64), source = true,
            inner = LocalZipTransferExtraction.Inner(1, null, set = root.set))
        val inner = LocalZipTransferExtraction.Member("en.rar", 400, "1".repeat(64), listOf(volume.path),
            inner = LocalZipTransferExtraction.Inner(1, null, set = LocalZipInnerSets.Set(LocalZipInnerSets.Kind.RAR, listOf("en.rar"), true)))
        val text = LocalZipTransferExtraction.Member("en.txt", 310, "2".repeat(64), listOf(volume.path, "en.rar"))
        val nested = object : LocalDetailsPort by port {
            override fun inspectZip(context: android.content.Context, review: LocalZipTransferExtraction.Review,
                file: LocalTransferFile, password: CharArray?, authorized: () -> Boolean): Inspection {
                assertEquals(root, review.root)
                calls += "inspect:${file.path}:${authorized()}"
                return Inspection.Verified(file, "0".repeat(64), listOf(lead, inner, text))
            }
        }
        val contents = androidx.compose.runtime.mutableStateOf(listOf(LocalArchiveOutputManifest.Member("en.txt", 310, "2".repeat(64))))
        rule.setContent { Column(Modifier.verticalScroll(rememberScrollState())) { LocalArchivesInside(root, contents.value, true, { nested }) } }
        assertTrue("nothing to open", rule.onAllNodesWithText("Open the archives inside…").fetchSemanticsNodes().isEmpty())
        contents.value = listOf(LocalArchiveOutputManifest.Member("en.rar", 400, "1".repeat(64)))
        settle("Open the archives inside…")
        rule.onNodeWithText("Open the archives inside…").performClick()
        rule.onNodeWithText("Review files at every level").performScrollTo().performClick()
        settle("en.rar › en.txt")
        assertEquals(listOf("inspect:Release/subs.rar:true"), calls)
        assertTrue("its own volumes are not listed", rule.onAllNodesWithText("Release/subs.rar", substring = true).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Extract all 1 files").performScrollTo().performClick()
        settle("new file(s) saved")
        assertEquals("save::${setOf(text.key)}", calls.last())
    }
}
