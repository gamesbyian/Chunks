package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalSpaceFinderTest {
    @get:Rule val compose = createComposeRule()
    @get:Rule val folder = TemporaryFolder()

    private fun status(id: Int, name: String, stopped: Boolean = true, progress: Int = 1_000_000, uploaded: Long = 0,
        swarm: SwarmHealthFacts? = null) = LocalTransferStatus(infoHash = id.toString().repeat(40), name = name,
        state = if (progress < 1_000_000) LocalTransferState.DOWNLOADING else LocalTransferState.SEEDING, stopped = stopped,
        progressPpm = progress, wantedBytes = 1_000, doneBytes = progress / 1_000L, payloadDownloadedBytes = 0,
        payloadUploadedBytes = uploaded, peers = 0, savePath = "/phone/$name", error = null, swarm = swarm, nativeReviewToken = "t$id")

    private fun real(file: File): LocalSpaceFinder.FileObservation {
        if (Files.notExists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return LocalSpaceFinder.FileObservation.Missing
        fun unix(name: String) = (Files.getAttribute(file.toPath(), "unix:$name", java.nio.file.LinkOption.NOFOLLOW_LINKS) as Number).toLong()
        return LocalSpaceFinder.Seen(unix("dev"), unix("ino"), file.length(), unix("nlink"))
    }

    @Test fun onlySpaceNoOtherNameOrTransferHoldsIsPromised() {
        fun file(name: String, size: Int) = folder.newFile(name).apply { writeBytes(ByteArray(size)) }
        val both = file("both", 500)
        val named = file("named", 70).also { Files.createLink(File(folder.root, "elsewhere").toPath(), it.toPath()) }
        val twice = file("twice", 40)
        val again = File(folder.root, "again").also { Files.createLink(it.toPath(), twice.toPath()) }
        val jobs = listOf(
            LocalSpaceFinder.Job(status(1, "small"), listOf(file("a", 30), both, File(folder.root, "not-there"))),
            LocalSpaceFinder.Job(status(2, "large"), listOf(file("b", 100), both, named, twice, again)),
            LocalSpaceFinder.Job(status(3, "odd"), listOf(file("c", 900))))
        val found = requireNotNull(LocalSpaceFinder.find(jobs, look = { if (it.name == "c") LocalSpaceFinder.FileObservation.Unmeasured else real(it) }))
        assertEquals(listOf("large", "small", "odd"), found.map { it.status.name })
        assertEquals("both names of one file belong to this transfer", 140L, found[0].frees)
        assertEquals(570L, found[0].stays)
        assertEquals("small", found[0].alsoUsedBy)
        assertEquals(30L, found[1].frees)
        assertTrue(LocalSpaceFinder.space(found[1]).contains("“large” uses the same files"))
        assertNull("a file that could not be measured leaves no figure", found[2].frees)
        assertNull(LocalSpaceFinder.find(jobs, active = { false }, look = ::real))
    }

    @Test fun aBoundedNativePrefixCannotReportACompleteFreeSpaceEstimate() {
        val file = folder.newFile("seen").apply { writeBytes(ByteArray(13)) }
        val job = LocalSpaceFinder.Job(status(1, "limited"), listOf(file), complete = false)
        val found = requireNotNull(LocalSpaceFinder.find(listOf(job), look = ::real)).single()
        assertNull(found.frees)
        assertEquals(0L, found.stays)
    }

    @Test fun sharingImpactSaysWhatEnds() {
        val alone = SwarmHealthFacts("libtorrent", 3, 0, 0, 3, null, null)
        val shared = LocalSpaceFinder.sharing(status(1, "a", stopped = false, uploaded = 2_500, swarm = alone))
        assertTrue(shared, "2.50 times" in shared && "No other complete copy was seen" in shared)
        assertTrue("4 other complete copies" in LocalSpaceFinder.sharing(status(1, "a", stopped = false, swarm = alone.copy(trackerReportedSeeds = 4))))
        assertTrue("cannot be shared again" in LocalSpaceFinder.sharing(status(1, "a")))
        assertTrue("Stopped at 40%" in LocalSpaceFinder.sharing(status(1, "a", progress = 400_000)))
    }

    @Test fun activeTransfersAppearOnlyWhenAskedAndRemovalOpensForTheMeasuredOne() {
        val rows = listOf(LocalSpaceFinder.Found(status(1, "Active", stopped = false), 900, 0, null),
            LocalSpaceFinder.Found(status(2, "Stopped"), 5, 0, null))
        compose.setContent { Column(Modifier.verticalScroll(rememberScrollState())) {
            LocalSpaceFinderPanel(read = { rows }) { Text("Reviewing ${it.nativeReviewToken}") }
        } }
        compose.onNodeWithTag("space-finder.find").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("space-finder.review").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Active").assertCountEquals(0)
        compose.onNodeWithTag("space-finder.review").performScrollTo().performClick()
        compose.onNodeWithText("Reviewing t2").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("space-finder.include-sharing").performScrollTo().performClick()
        compose.onNodeWithText("Active").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithTag("space-finder.review").assertCountEquals(2)
    }
}
