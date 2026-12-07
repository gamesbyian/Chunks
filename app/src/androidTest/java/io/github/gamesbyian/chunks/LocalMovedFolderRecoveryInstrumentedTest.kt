package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalMovedFolderRecoveryInstrumentedTest {
    @get:Rule val rule = createComposeRule()

    @Test fun cancellingTheInstalledMovedFolderSearchDiscardsItsResultAndLeavesTheJobStopped() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val places = Files.createTempDirectory(context.cacheDir.toPath(), "moved-folder-test-").toFile()
        val original = places.resolve("Original").apply { mkdir() }
        val moved = places.resolve("Moved").apply { mkdir() }
        val payload = original.resolve("payload.bin")
        val bytes = ByteArray(48_777) { (it * 31).toByte() }
        payload.writeBytes(bytes)
        val definition = TorrentBuilder().path(payload).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val scans = AtomicInteger()
        val cancellationObserved = AtomicBoolean()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val job = (engine.addStopped(definition, original) as LocalAddResult.AddedStopped).status
            val selected = moved.resolve(payload.name)
            assertTrue(payload.renameTo(selected))
            val modified = selected.lastModified()

            rule.setContent {
                ChunksTheme {
                    LocalMovedFolderRecovery(job.infoHash,
                        find = { roots, cancelled ->
                            val report = engine.findMovedFolder(job.infoHash, roots, cancelled)
                            if (scans.incrementAndGet() == 1) {
                                check(report is LocalMovedFolderFinder.Result.Found)
                                waiting.countDown()
                                check(release.await(20, TimeUnit.SECONDS))
                                cancellationObserved.set(cancelled())
                            }
                            report
                        },
                        rebind = { error("A scan must never rebind the job") },
                        recheck = { error("A scan must never recheck the job") },
                        roots = { listOf(places) })
                }
            }
            val find = rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND)
            val candidate = rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE)
            find.performClick()
            rule.waitUntil(20_000) { waiting.count == 0L }
            rule.onNodeWithText("Cancel search").performClick()
            rule.onNodeWithText("Search stopped. Nothing was changed.").assertExists()
            find.assertIsNotEnabled()
            release.countDown()
            rule.waitUntil(20_000) {
                rule.onAllNodesWithText("Find moved files (read-only)").fetchSemanticsNodes().isNotEmpty()
            }
            candidate.assertDoesNotExist()
            assertTrue(cancellationObserved.get())

            find.performClick()
            rule.waitUntil(20_000) {
                rule.onAllNodes(hasTestTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE))
                    .fetchSemanticsNodes().size == 1
            }
            rule.onNodeWithText("${moved.path}: 1 of 1 files found, 1 at full size.").assertExists()
            assertEquals(2, scans.get())
            assertEquals(listOf(job.infoHash), engine.completeIdentityInventory())
            val after = requireNotNull(engine.status(job.infoHash))
            assertTrue(after.stopped)
            assertEquals(job.savePath, after.savePath)
            assertEquals(job.nativeReviewToken, after.nativeReviewToken)
            assertFalse(payload.exists())
            assertArrayEquals(bytes, selected.readBytes())
            assertEquals(modified, selected.lastModified())
        } finally {
            release.countDown()
            engine.close()
            places.deleteRecursively()
        }
    }
}
