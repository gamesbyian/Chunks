package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * O102 Local on Android: Details' "Move files to another place" copies a stopped, seeded job's
 * files into another place, switches the job to the copy and verifies every piece while the
 * originals stay. "Remove original files" is a separate confirmation that checks the copy again
 * and deletes only the job's exact original files, keeping unrelated files. The SQLite-backed
 * engine reopens on the copy and seeds.
 */
@RunWith(AndroidJUnit4::class)
class InstalledLocalPayloadRelocationTest {
    @get:Rule val rule = createComposeRule()

    /**
     * The hosted runtime receipt keeps only exception classes and code locations, never
     * messages, so each expected failure fails on its own line.
     */
    private fun expectOutcome(expected: String, actual: String) {
        if (actual.startsWith(expected)) return
        when {
            "already in that folder" in actual || "already exists" in actual -> fail(actual)
            "Another transfer uses" in actual || "A transfer still uses" in actual -> fail(actual)
            "not enough free space" in actual || "free space" in actual -> fail(actual)
            "cannot be confirmed" in actual -> fail(actual)
            "could not be confirmed" in actual -> fail(actual)
            "could not be created" in actual || "could not be copied" in actual -> fail(actual)
            "changed during the copy" in actual -> fail(actual)
            "must be stopped" in actual || "Stop the transfer" in actual -> fail(actual)
            "Every piece of the new copy" in actual -> fail(actual)
            "changed since it was copied" in actual -> fail(actual)
            "no longer uses the copied folder" in actual -> fail(actual)
            "changed during its check" in actual -> fail(actual)
            "Another change" in actual -> fail(actual)
            "no longer on this device" in actual -> fail(actual)
            "may not be remembered" in actual -> fail(actual)
            "Check finished" in actual -> fail(actual)
            "The check is still running" in actual -> fail(actual)
            "original files were not changed" in actual -> fail(actual)
            "were removed, then" in actual -> fail(actual)
            else -> fail(actual)
        }
    }

    @Test fun copiedTransferVerifiesFromItsNewPlaceThenOnlyItsOriginalsAreRemoved() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val first = Files.createTempDirectory(context.filesDir.toPath(), "relocate-from-").toFile()
        val second = Files.createTempDirectory(context.filesDir.toPath(), "relocate-to-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "relocate-state-").toFile()
        val source = File(context.cacheDir, "relocate-source-${System.nanoTime()}/Show")
        val episode = Random(102).nextBytes(150_001)
        val notes = Random(103).nextBytes(20_000)
        File(source, "Season 1").mkdirs()
        File(source, "Season 1/Show.S01E01.mkv").writeBytes(episode)
        File(source, "notes.txt").writeBytes(notes)
        val definition = TorrentBuilder().path(source).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        source.copyRecursively(File(first, "Show"))
        File(first, "unrelated.txt").writeText("keep")
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state)).also { it.start() }
        fun seeding(device: LocalTorrentEngine, hash: String) {
            val end = System.currentTimeMillis() + 30_000
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
        }
        var opened: LocalTorrentEngine? = engine()
        var reopened: LocalTorrentEngine? = null
        var pendingReadback: String? = null
        var primaryFailure: Throwable? = null

        fun acceptFixtureReadback(device: LocalTorrentEngine, hash: String) {
            val fence = LocalMutationFence.revision
            rule.waitUntil(5_000) {
                val revision = fence.snapshot()
                if (!fence.isCurrent(revision)) return@waitUntil false
                val inventory = device.completeIdentityInventory() ?: return@waitUntil false
                if (hash !in inventory) return@waitUntil false
                rule.runOnUiThread { fence.acceptObservation(revision, inventory) && !fence.blocksMutations() }
            }
            pendingReadback = null
        }

        try {
            val device = requireNotNull(opened)
            val hash = (device.addStoppedChecked(definition, first) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            seeding(device, hash)
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            rule.setContent {
                ChunksTheme { Column {
                    LocalPayloadRelocation(hash,
                        places = { listOf(second) },
                        copy = { to, cancelled, progress -> device.copyStoppedPayload(hash, to, cancelled, progress) },
                        switch = { device.switchToCopy(it) },
                        recheck = { device.recheckStopped(hash) },
                        removeOriginals = { device.removeOriginalFiles(it) })
                } }
            }
            fun outcome(): String? = rule.onAllNodesWithTag(ChunksSemantics.DETAILS_RELOCATE_OUTCOME).fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("")
            acceptFixtureReadback(device, hash)
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CHOOSE).performClick()
            rule.waitUntil(20_000) { rule.onAllNodesWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_PLACE).performClick()
            pendingReadback = hash
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_CONFIRM).performClick()
            rule.waitUntil(150_000) { outcome() != null }
            expectOutcome("Copied", requireNotNull(outcome()))
            assertTrue(requireNotNull(outcome()).contains("Check finished: 100.0% verified"))
            assertEquals(second.canonicalPath, File(device.status(hash)!!.savePath).canonicalPath)
            assertArrayEquals("the originals stay after the switch", episode, File(first, "Show/Season 1/Show.S01E01.mkv").readBytes())
            assertArrayEquals(episode, File(second, "Show/Season 1/Show.S01E01.mkv").readBytes())
            assertArrayEquals(notes, File(second, "Show/notes.txt").readBytes())

            acceptFixtureReadback(device, hash)
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE).performClick()
            assertTrue("opening the confirmation removes nothing", File(first, "Show/notes.txt").exists())
            pendingReadback = hash
            rule.onNodeWithTag(ChunksSemantics.DETAILS_RELOCATE_REMOVE_CONFIRM).performClick()
            rule.waitUntil(150_000) { outcome()?.startsWith("Copied") == false }
            expectOutcome("Removed 2 original files", requireNotNull(outcome()))
            assertFalse("the emptied torrent folder is gone", File(first, "Show").exists())
            assertEquals("unrelated files stay", "keep", File(first, "unrelated.txt").readText())
            assertEquals(1_000_000, device.status(hash)?.progressPpm)
            assertTrue(device.status(hash)!!.stopped)
            acceptFixtureReadback(device, hash)

            device.close()
            opened = null
            val again = engine().also { reopened = it }
            assertTrue(again.restoreProblems.toString(), again.restoreProblems.isEmpty())
            assertEquals(second.canonicalPath, File(again.status(hash)!!.savePath).canonicalPath)
            assertEquals(LocalCommandOutcome.VERIFIED, again.resume(hash).outcome)
            seeding(again, hash)
            assertArrayEquals(episode, File(second, "Show/Season 1/Show.S01E01.mkv").readBytes())
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            val cleanupFailures = mutableListOf<Throwable>()
            fun clean(action: () -> Unit) {
                runCatching(action).exceptionOrNull()?.let(cleanupFailures::add)
            }
            // The relocation coroutine owns settlement. Observe its exact
            // fixture before closing the engine, even when the journey failed.
            clean { pendingReadback?.let { acceptFixtureReadback(requireNotNull(opened), it) } }
            clean { opened?.close() }
            clean { reopened?.close() }
            clean { assertTrue("Remove the relocation source place", first.deleteRecursively()) }
            clean { assertTrue("Remove the relocation destination place", second.deleteRecursively()) }
            clean { assertTrue("Remove the relocation engine state", state.deleteRecursively()) }
            clean { assertTrue("Remove the relocation metainfo fixture", requireNotNull(source.parentFile).deleteRecursively()) }
            val earlier = primaryFailure
            if (earlier != null) cleanupFailures.forEach(earlier::addSuppressed)
            else org.junit.runners.model.MultipleFailureException.assertEmpty(cleanupFailures)
        }
    }
}
