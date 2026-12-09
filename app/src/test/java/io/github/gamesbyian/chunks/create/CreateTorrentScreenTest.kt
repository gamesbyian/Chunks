package io.github.gamesbyian.chunks.create

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import androidx.compose.material3.Surface
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Review → build → result on the real Create screen (JVM; renders are review aids only). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class CreateTorrentScreenTest {
    @get:Rule val rule = createComposeRule()

    private fun source(name: String) = CreateTorrentSource(name, (1..7).map { n ->
        val bytes = ByteArray(20_000 + n) { (it * n).toByte() }
        TorrentMetainfoBuilder.Entry(listOf("Episode $n.mkv"), bytes.size.toLong()) { ByteArrayInputStream(bytes) }
    })

    private fun screen(source: CreateTorrentSource, isCurrent: () -> Boolean = { true }) = rule.setContent {
        ChunksTheme {
            Surface(color = ChunksColors.Background) {
                // Robolectric's ShadowLinux fstat(fd) does not model descriptor
                // identity. This UI fixture supplies a read-only Place preview;
                // production fd capability is exercised by Android instrumentation.
                CreateTorrentScreen(onBack = {}, initialSource = source, isSourceCurrent = isCurrent,
                    seedCopyReview = { _, result, request ->
                        makeSeedCopyReview(result, request, "Synthetic local folder", 1L shl 30, dhtOff = true)
                    })
            }
        }
    }

    private fun createAndWait() {
        rule.onNodeWithText("Create torrent").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Torrent created").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun publicTorrentOffersSaveShareAndCopyWithAnHonestSeedingNote() {
        val picked = source("Café  Season")
        val current = AtomicBoolean(true)
        screen(picked, current::get)
        rule.onNodeWithText("7 files", substring = true).assertIsDisplayed()
        rule.onNodeWithText("and 2 more").assertExists()
        rule.onNodeWithText("What recipients will see").assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/create-review.png")
        rule.onNodeWithText("Trackers (optional, one per line)").performScrollTo()
            .performTextInput("udp://tracker.example:6969/announce")
        createAndWait()
        rule.onNodeWithText("Not seeding yet").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share or save .torrent file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share magnet link").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        val built = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(picked.name, picked.entries,
            listOf(listOf("udp://tracker.example:6969/announce"))))
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.runOnIdle {
            assertEquals(built.magnet, clipboard.primaryClip?.getItemAt(0)?.text)
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        rule.onNodeWithText("Copy created info hash").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(built.infoHashV1, clipboard.primaryClip?.getItemAt(0)?.text)
            current.set(false)
        }
        rule.onNodeWithText("Copy magnet link").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(built.infoHashV1, clipboard.primaryClip?.getItemAt(0)?.text) }
        rule.onRoot().captureRoboImage("build/chunks-visual/create-result.png")
    }

    @Test fun multiFileAlignmentIsAnExplicitCreationChoice() {
        val picked = source("Aligned review")
        screen(picked)
        rule.onNodeWithText("Align each file to a piece boundary").performScrollTo().performClick()
        createAndWait()
        val expected = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            picked.name, picked.entries, alignFiles = true
        ))
        rule.onNodeWithText("${expected.paddingBytes} virtual padding bytes").assertExists()
        rule.onNodeWithText("Info hash ${expected.infoHashV1}").assertExists()
    }

    @Test fun createReviewKeepsItsSourceWhenCompositionIsRecreated() {
        val owner = androidx.compose.runtime.mutableStateOf<CreateTorrentSource?>(source("Retained season"))
        val generation = androidx.compose.runtime.mutableIntStateOf(0)
        rule.setContent {
            // Destroy/recreate the real Create subtree as Activity rotation
            // would, while retaining only its owner-held source in RAM.
            androidx.compose.runtime.key(generation.intValue) {
                ChunksTheme {
                    Surface(color = ChunksColors.Background) {
                        CreateTorrentScreen(onBack = {}, retainedSourceState = owner)
                    }
                }
            }
        }
        rule.onNodeWithText("7 files", substring = true).assertExists()
        rule.onNodeWithText("Torrent created", substring = true).assertDoesNotExist()
        rule.runOnIdle { generation.intValue += 1 }
        rule.onNodeWithText("7 files", substring = true).assertExists()
        rule.onNodeWithText("Torrent created", substring = true).assertDoesNotExist()
    }

    @Test fun privateTorrentHasNoMagnetActions() {
        screen(source("Private"))
        rule.onNodeWithText("Private torrent", substring = true).performScrollTo().performClick()
        createAndWait()
        rule.onNodeWithText("Share or save .torrent file").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Share magnet link").assertDoesNotExist()
        rule.onNodeWithText("Copy magnet link").assertDoesNotExist()
        rule.onNodeWithText("More sharing options").performScrollTo().performClick()
        rule.onNodeWithText("Private torrents are kept out of public feeds.").assertExists()
        rule.onNodeWithText("Review this torrent for the feed").assertDoesNotExist()
    }

    @Test fun aPublicEntryNeedsReviewBeforeItPersistsAndCanBeRemovedFromFutureExports() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = PublicShareFeedStore(context)
        screen(source("Reviewed public season"))
        createAndWait()
        assertEquals(PublicShareFeedStore.Read.Ready(null), store.read())
        rule.onNodeWithText("More sharing options").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Review this torrent for the feed").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Review this torrent for the feed").performScrollTo().performClick()
        assertEquals(PublicShareFeedStore.Read.Ready(null), store.read())
        rule.onNodeWithText("Add this public entry").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("1 public entry").fetchSemanticsNodes().isNotEmpty() }
        val draft = requireNotNull((store.read() as PublicShareFeedStore.Read.Ready).draft)
        assertEquals("Reviewed public season", draft.items.single().entry.title)
        rule.onNodeWithText("Remove Reviewed public season…").performScrollTo().performClick()
        rule.onNodeWithText("Remove feed entry").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("0 public entries").fetchSemanticsNodes().isNotEmpty() }
        val empty = requireNotNull((store.read() as PublicShareFeedStore.Read.Ready).draft)
        assertEquals(draft.id, empty.id)
        assertTrue(empty.changedAt > draft.changedAt)
        assertTrue(empty.items.isEmpty())
        rule.onNodeWithText("Review subscription feed export").assertExists()
    }

    @Test fun anInvalidTrackerIsReportedAndNothingIsCreated() {
        screen(source("Bad"))
        rule.onNodeWithText("Trackers (optional, one per line)").performScrollTo()
            .performTextInput("https://user:secret@tracker.example/announce")
        rule.onNodeWithText("Create torrent").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Invalid tracker URL").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Torrent created").assertDoesNotExist()
    }

    @Test fun seedingACopyIsReviewedFirstAndWarnsWhenPeersCannotFindTheLocal() {
        screen(source("Trackerless"))
        createAndWait()
        rule.onNodeWithText("Seed a copy on this device").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Not now").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Your original files are not moved or changed", substring = true).assertExists()
        rule.onNodeWithText("Peers may not find this device").performScrollTo().assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/chunks-visual/create-seed-review.png")
        rule.onNodeWithText("Not now").performScrollTo().performClick()
        rule.onNodeWithText("Seed a copy on this device").assertExists()
    }
}
