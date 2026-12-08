package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.remoteTrackerLines
import io.github.gamesbyian.chunks.model.LatestTrackerAnnounce
import io.github.gamesbyian.chunks.model.TrackerFacts
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F08.12 for a typed remote client in Details: tracker outcomes read only when asked, off the main thread, counts only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class RemoteTrackerStatusCheckTest {
    @get:Rule val rule = createComposeRule()
    private val hash = "cd".repeat(20)

    private open class Client(val reply: suspend () -> TrackerFacts?) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        val reads = AtomicInteger()
        @Volatile var readThread: Thread? = null
        @Volatile var readHash: String? = null
        override val reportsTrackerStatus get() = true
        override suspend fun trackerStatus(hash: String): TrackerFacts? {
            reads.incrementAndGet(); readThread = Thread.currentThread(); readHash = hash; return reply()
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    @Test fun readsOnlyWhenAskedOffTheMainThreadForTheExactTransfer() {
        val client = Client { TrackerFacts(3, 1, 0, 1) }
        var main: Thread? = null
        rule.setContent { main = Thread.currentThread(); ChunksTheme { RemoteTrackerStatusCheck(hash, "Studio", true, client) } }
        rule.waitForIdle()
        assertEquals("nothing is read until the person asks", 0, client.reads.get())
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).assertHeightIsAtLeast(48.dp).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Trackers on Studio: 3. 1 answered their latest announce, 0 announcing now, 1 failed, 1 not contacted yet.")
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, client.reads.get())
        assertEquals(hash, client.readHash)
        assertNotEquals("the read runs off the main thread", main, client.readThread)
        rule.onNodeWithText("Tested: at least one tracker is answering Studio for this transfer.").assertExists()
        rule.onNodeWithText("Tracker addresses are not shown or kept. No announce was sent.", substring = true).assertExists()
        rule.onNodeWithText("Check trackers again").assertExists()
    }

    @Test fun copyUsesTheCurrentCountReportAndDoesNotReadOrCopyAfterRevocation() {
        val facts = TrackerFacts(3, 1, 0, 1)
        val client = Client { facts }
        val current = mutableStateOf(true)
        var authorized = true
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        rule.setContent { ChunksTheme {
            RemoteTrackerStatusCheck(hash, "Studio", current.value, client, DetailCopyOwner(hash) { authorized })
        } }
        val copy = rule.onNodeWithText("Copy tracker check")
        copy.assertDoesNotExist()
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Copy tracker check").fetchSemanticsNodes().isNotEmpty() }
        copy.performClick()
        rule.runOnIdle {
            assertEquals(remoteTrackerLines(facts, "Studio").joinToString("\n"),
                clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(1, client.reads.get())
            authorized = false
            clipboard.setPrimaryClip(ClipData.newPlainText("fixture", "prior clipboard"))
        }
        copy.performClick()
        rule.runOnIdle {
            assertEquals("prior clipboard", clipboard.primaryClip?.getItemAt(0)?.text)
            current.value = false
        }
        copy.assertDoesNotExist()
        assertEquals(1, client.reads.get())
    }

    @Test fun aFailedReadSaysSoAndClaimsNothing() {
        val failing = Client { throw java.io.IOException("qBittorrent connection or response failed") }
        rule.setContent { ChunksTheme { RemoteTrackerStatusCheck(hash, "Studio", true, failing) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Tracker results could not be read", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, rule.onAllNodesWithText("Tested", substring = true).fetchSemanticsNodes().size)
    }

    @Test fun becomingStaleCancelsTheOldReadAndRecoveryNeedsANewCheck() {
        val current = mutableStateOf(true)
        val firstReply = CompletableDeferred<TrackerFacts>()
        val oldReadEnded = AtomicBoolean()
        val attempts = AtomicInteger()
        val client = Client {
            if (attempts.incrementAndGet() == 1) {
                try { firstReply.await() }
                finally { oldReadEnded.set(true) }
            } else TrackerFacts(2, 1, 0, 0)
        }
        rule.setContent { ChunksTheme { RemoteTrackerStatusCheck(hash, "Studio", current.value, client) } }
        val button = rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS)
        button.performClick()
        rule.waitUntil(5_000) { client.reads.get() == 1 }

        rule.runOnIdle { current.value = false }
        button.assertIsNotEnabled()
        rule.waitUntil(5_000) { oldReadEnded.get() }
        firstReply.complete(TrackerFacts(9, 0, 0, 9))
        rule.runOnIdle { current.value = true }

        rule.onNodeWithText("Check trackers again").assertDoesNotExist()
        button.assertIsEnabled()
        assertEquals("refreshing the view does not replay the check", 1, client.reads.get())
        button.performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Trackers on Studio: 2.", substring = true).fetchSemanticsNodes().size == 1
        }
        assertEquals(2, client.reads.get())
    }

    @Test fun reportsOneLatestOutcomeWithoutInventingPerTrackerCounts() {
        val client = object : Client({ null }) {
            override suspend fun latestTrackerAnnounce(hash: String): LatestTrackerAnnounce {
                assertEquals(this@RemoteTrackerStatusCheckTest.hash, hash)
                return LatestTrackerAnnounce.ERROR
            }
        }
        rule.setContent { ChunksTheme { RemoteTrackerStatusCheck(hash, "Deluge", true, client) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("Deluge reports a tracker error.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Trackers on Deluge:", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Check trackers again").assertExists()
    }

    @Test fun aStaleListCannotStartARead() {
        val client = Client { TrackerFacts(0, 0, 0, 0) }
        rule.setContent { ChunksTheme { RemoteTrackerStatusCheck(hash, "Studio", false, client) } }
        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_TRACKER_STATUS).assertIsNotEnabled()
        assertEquals(0, client.reads.get())
    }
}
