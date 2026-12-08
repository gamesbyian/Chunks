package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real MainActivity, actual installed libtorrent and an emulator-only private fixture. */
@RunWith(AndroidJUnit4::class)
class InstalledLocalReviewedQueueTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun canonicalDetailsReviewsOneMoveAtATimeAndKeepsEveryNativeDownloadStopped() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Only the disposable paired runtime campaign authorizes this fixture",
            InstrumentationRegistry.getArguments().getString("chunksLocalNativeQueue") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        assertNull(LocalEngineHolder.current())
        val engine = LocalEngineHolder.get(context)
        assertTrue("The fixture requires a new application profile", engine.list().isEmpty())
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-local-queue").toFile()
        val bystander = File(root, "unrelated.keep").apply { writeText("disposable bystander bytes") }
        val expectedBystander = bystander.readBytes()
        val added = mutableListOf<String>()
        val transferView = CombinedViewPreferences(context)
        val originalView = transferView.load()
        try {
            assertTrue(transferView.save(UnifiedTransferQuery()))
            for (index in 1..3) {
                val name = "private queue fixture $index.bin"
                val bytes = ByteArray(17_123 + index) { index.toByte() }
                val result = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                    trackerTiers = emptyList(), private = true, pieceLength = 16_384))
                val row = engine.addStoppedChecked(result.torrent, root) as LocalAddResult.AddedStopped
                added += row.status.infoHash
            }
            rule.waitUntil(30_000) {
                try { engine.reviewedNativeQueue().size == added.size } catch (_: IOException) { false }
            }
            val original = engine.reviewedNativeQueue()
            assertEquals(listOf(1, 2, 3), added.map(original::position))
            val selected = added.last()
            val action = { label: String ->
                val target = hasText(label) and hasClickAction()
                rule.waitUntil(30_000) {
                    // Completion of the native move and its visible receipt can precede the next accepted Local poll.
                    rule.mainClock.advanceTimeBy(1_200)
                    rule.onAllNodes(target and isEnabled()).fetchSemanticsNodes().size == 1
                }
                LazyComposeActions.activateOnce(rule, target)
            }
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use {
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val fullInventory = hasText("3 transfers", substring = true)
                rule.waitUntil(30_000) {
                    // The adopted Compose dispatcher drives the 1-second Local observation tick.
                    // Advancing it still requires a real JNI roster and the canonical UI count.
                    rule.mainClock.advanceTimeBy(1_200)
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(fullInventory)
                        rule.onAllNodes(fullInventory).fetchSemanticsNodes().isNotEmpty()
                    }.getOrDefault(false)
                }
                LazyComposeActions.replaceText(rule, hasTestTag(ChunksSemantics.TRANSFERS_SEARCH), selected,
                    useUnmergedTree = true)
                val rowDetails = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$selected")
                try {
                    LazyComposeActions.activateOnce(rule, rowDetails, timeoutMillis = 60_000, useUnmergedTree = true)
                } catch (failure: AssertionError) {
                    val exactTitleObserved = rule.onAllNodesWithText("private queue fixture 3.bin", substring = true)
                        .fetchSemanticsNodes().isNotEmpty()
                    val emptyNotice = rule.onAllNodesWithText("No transfers to show in this view.", substring = true)
                        .fetchSemanticsNodes().isNotEmpty()
                    val nativePresent = LocalEngineHolder.current() === engine && engine.status(selected) != null
                    Log.i("ChunksLocalQueueFixture", "CHUNKS_LOCAL_QUEUE_UI stage=details " +
                        "exact_title=$exactTitleObserved empty_notice=$emptyNotice native_present=$nativePresent")
                    throw failure
                }
                for ((label, move) in listOf(
                    "Move to front…" to QueueOrderMove.FRONT,
                    "Move to back…" to QueueOrderMove.BACK,
                    "Move one position earlier…" to QueueOrderMove.EARLIER,
                    "Move one position later…" to QueueOrderMove.LATER
                )) {
                    val before = engine.reviewedNativeQueue()
                    val expected = requireNotNull(before.move(selected, move))
                    try {
                        action("Review queue order")
                    } catch (failure: Throwable) {
                        val blocked = LocalMutationFence.revision.blocksMutations()
                        val stale = rule.onAllNodesWithText("The transfer list is out of date", substring = true)
                            .fetchSemanticsNodes().isNotEmpty()
                        Log.i("ChunksLocalQueueFixture", "CHUNKS_LOCAL_QUEUE_UI stage=review move=${move.name} " +
                            "inventory_blocked=$blocked visible_stale=$stale")
                        throw failure
                    }
                    action(label)
                    assertEquals("Review alone must issue no queue move", before, engine.reviewedNativeQueue())
                    action("Confirm queue move")
                    val confirmation = "Change queue order: confirmed on this device."
                    try {
                        rule.waitUntil(20_000) {
                            rule.mainClock.advanceTimeBy(1_200)
                            val visible = rule.onAllNodesWithText(confirmation).fetchSemanticsNodes().isNotEmpty()
                            visible && engine.reviewedNativeQueue() == expected
                        }
                        Log.i("ChunksLocalQueueFixture", "CHUNKS_LOCAL_QUEUE_UI stage=settled move=${move.name}")
                    } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                        val confirmed = rule.onAllNodesWithText(confirmation).fetchSemanticsNodes().isNotEmpty()
                        val refused = rule.onAllNodesWithText("Change queue order: not changed.", substring = true)
                            .fetchSemanticsNodes().isNotEmpty()
                        val uncertain = rule.onAllNodesWithText("Change queue order: the reply was lost", substring = true)
                            .fetchSemanticsNodes().isNotEmpty()
                        val reordered = runCatching { engine.reviewedNativeQueue() == expected }.getOrDefault(false)
                        Log.i("ChunksLocalQueueFixture", "CHUNKS_LOCAL_QUEUE_UI stage=confirmation " +
                            "confirmed=$confirmed refused=$refused uncertain=$uncertain native_reordered=$reordered")
                        throw failure
                    }
                }
            }
            assertEquals(original, engine.reviewedNativeQueue())
            assertTrue(engine.list().all { it.stopped && it.doneBytes == 0L })
            assertEquals(listOf(bystander.name), root.list()?.toList())
            assertArrayEquals(expectedBystander, bystander.readBytes())
        } finally {
            transferView.save(originalView)
            added.forEach(engine::removeKeepingData)
            root.deleteRecursively()
        }
    }
}
