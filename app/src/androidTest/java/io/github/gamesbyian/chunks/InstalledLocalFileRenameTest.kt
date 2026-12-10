package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/**
 * O103 on Android: Local Details' "Rename a file on this device…" renames one complete file of a
 * stopped, seeded job in its own folder through the engine. The file keeps its inode, the native
 * stopped check verifies it, an occupied name is refused without replacing anything, and the
 * SQLite-backed engine restores the new name after a cold reopen and seeds again.
 */
@RunWith(AndroidJUnit4::class)
class InstalledLocalFileRenameTest {
    @get:Rule val rule = createComposeRule()

    private fun identity(file: File): Any? =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()

    @Test fun confirmedRenameKeepsTheFileVerifiesItAndSurvivesAColdEngineReopen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val place = Files.createTempDirectory(context.filesDir.toPath(), "rename-place-").toFile()
        val state = Files.createTempDirectory(context.cacheDir.toPath(), "rename-state-").toFile()
        val bytes = Random(78).nextBytes(150_001)
        val declared = File(place, "Show.S01E03.720p.x264-GRP.mkv").apply { writeBytes(bytes) }
        val renamed = File(place, "Show - S01E03 - Third.720p.x264-GRP.mkv")
        val occupant = File(place, "occupied.mkv").apply { writeBytes(ByteArray(5) { 4 }) }
        val definition = TorrentBuilder().path(declared).pieceSize(16 * 1024)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = state)).also { it.start() }
        fun seeding(device: LocalTorrentEngine, hash: String) {
            val end = System.currentTimeMillis() + 30_000
            while (device.status(hash)?.state != LocalTransferState.SEEDING) {
                assertTrue("seeding", System.currentTimeMillis() < end)
                Thread.sleep(100)
            }
        }
        var first: LocalTorrentEngine? = engine()
        var second: LocalTorrentEngine? = null
        try {
            val device = requireNotNull(first)
            val hash = (device.addStoppedChecked(definition, place) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, device.resume(hash).outcome)
            seeding(device, hash)
            assertEquals(LocalCommandOutcome.VERIFIED, device.pause(hash).outcome)
            val inode = identity(declared)
            rule.setContent { ChunksTheme { Column { LocalFileRename(hash, engine = { EngineLocalDetailsPort(device) }) } } }
            fun outcome(): String? = rule.onAllNodesWithTag("local.fileRename.message").fetchSemanticsNodes()
                .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("")
                ?.takeUnless { it.startsWith("Renaming") }
            fun attempt(name: String): String {
                // The screen's next confirmed list observation releases the readback latch.
                rule.runOnIdle {
                    LocalMutationFence.revision.acceptObservation(LocalMutationFence.revision.snapshot(), emptyList<Unit>())
                }
                rule.onNodeWithTag("local.fileRename.begin").performClick()
                rule.waitUntil(20_000) { rule.onAllNodesWithTag("local.fileRename.name").fetchSemanticsNodes().isNotEmpty() }
                rule.onNodeWithTag("local.fileRename.name").performTextReplacement(name)
                rule.onNodeWithTag("local.fileRename.review").performClick()
                rule.onNodeWithTag("local.fileRename.confirm").performClick()
                rule.waitUntil(150_000) { outcome() != null }
                return requireNotNull(outcome())
            }
            // An occupied name is refused and nothing is replaced.
            val refused = attempt(occupant.name)
            assertTrue("collision outcome: $refused", refused.startsWith("Not renamed:"))
            assertArrayEquals(ByteArray(5) { 4 }, occupant.readBytes())
            assertArrayEquals(bytes, declared.readBytes())

            val done = attempt(renamed.name)
            assertTrue("rename outcome: $done", done.startsWith("Renamed. Every piece"))
            assertFalse(declared.exists())
            assertEquals("the same file, renamed in place", inode, identity(renamed))
            assertArrayEquals(bytes, renamed.readBytes())
            assertEquals(listOf(renamed.name), device.files(hash)?.map { it.path })
            assertEquals(1_000_000, device.status(hash)?.progressPpm)
            assertTrue(device.status(hash)!!.stopped)

            device.close()
            first = null
            val reopened = engine().also { second = it }
            assertTrue(reopened.restoreProblems.toString(), reopened.restoreProblems.isEmpty())
            assertEquals(listOf(renamed.name), reopened.files(hash)?.map { it.path })
            assertEquals(LocalCommandOutcome.VERIFIED, reopened.resume(hash).outcome)
            seeding(reopened, hash)
            assertArrayEquals(bytes, renamed.readBytes())
            assertEquals(setOf(renamed.name, occupant.name), place.list()!!.toSet())
        } finally {
            first?.close()
            second?.close()
            place.deleteRecursively()
            state.deleteRecursively()
        }
    }
}
