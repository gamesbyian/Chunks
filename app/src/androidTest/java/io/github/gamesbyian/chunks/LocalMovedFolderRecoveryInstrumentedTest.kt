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
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalMovedFolderFinder
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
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

    @Test fun checkedJobStartsAgainAfterConfirmedFolderRecovery() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "checked-folder-recovery-").toFile()
        val places = work.resolve("places").apply { check(mkdir()) }
        val original = places.resolve("Original").apply { check(mkdir()) }
        val moved = places.resolve("Recovered")
        val state = work.resolve("state").apply { check(mkdir()) }
        val payload = original.resolve("payload.bin")
        val bytes = ByteArray(51_321) { (it * 29).toByte() }
        payload.writeBytes(bytes)
        val torrent = TorrentBuilder().path(payload).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val competitorSource = work.resolve(payload.name).apply { writeBytes(ByteArray(bytes.size) { 3 }) }
        val competitorTorrent = TorrentBuilder().path(competitorSource).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        val selected = moved.resolve(payload.name)
        try {
            val hash = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val job = (engine.addStoppedChecked(torrent, original) as LocalAddResult.AddedStopped).status
                val hash = job.infoHash
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
                assertTrue(original.renameTo(moved))
                val modified = selected.lastModified()

                rule.setContent {
                    ChunksTheme {
                        LocalMovedFolderRecovery(hash,
                            find = { roots, cancelled -> engine.findMovedFolder(hash, roots, cancelled) },
                            rebind = { engine.rebindMovedFolder(hash, it) },
                            recheck = { engine.recheckStopped(hash) },
                            roots = { listOf(places) })
                    }
                }
                rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_FIND).performClick()
                rule.waitUntil(20_000) {
                    rule.onAllNodes(hasTestTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE))
                        .fetchSemanticsNodes().size == 1
                }
                rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CANDIDATE).performClick()
                assertEquals(job.savePath, engine.status(hash)?.savePath)
                rule.onNodeWithTag(ChunksSemantics.DETAILS_MOVED_FOLDER_CONFIRM).performClick()
                val checkedText = "Now using ${moved.canonicalPath}. Check finished: 100.0% verified on this device. " +
                    "The transfer is still stopped."
                rule.waitUntil(60_000) { rule.onAllNodesWithText(checkedText).fetchSemanticsNodes().isNotEmpty() }
                val repaired = requireNotNull(engine.status(hash))
                assertEquals(job.nativeReviewToken, repaired.nativeReviewToken)
                assertEquals(moved.canonicalPath, repaired.savePath)
                assertEquals(1_000_000, repaired.progressPpm)
                assertTrue(repaired.stopped)
                assertFalse(original.exists())
                assertArrayEquals(bytes, selected.readBytes())
                assertEquals(modified, selected.lastModified())

                val refused = engine.addStoppedChecked(competitorTorrent, moved) as LocalAddResult.Refused
                assertTrue(refused.reason, refused.reason.contains("reserves"))
                assertTrue(original.mkdir())
                val competitor = engine.addStoppedChecked(competitorTorrent, original) as LocalAddResult.AddedStopped
                assertTrue(engine.removeKeepingData(competitor.status.infoHash))
                Files.delete(original.toPath())

                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                hash
            }
            LocalTorrentEngine(config).use { restarted ->
                restarted.start()
                assertEquals(listOf(hash), restarted.completeIdentityInventory())
                assertEquals(moved.canonicalPath, restarted.status(hash)?.savePath)
                assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(hash).outcome)
                rule.waitUntil(30_000) { restarted.status(hash)?.state == LocalTransferState.SEEDING }
            }
            assertFalse(original.exists())
            assertArrayEquals(bytes, selected.readBytes())
            println("CHUNKS_INSTALLED_MOVED_FOLDER_REBIND: checked_ppm=1000000 same_session=seeding restart=seeding")
        } finally {
            work.deleteRecursively()
        }
    }
}
