package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/** The displayed review and import controls drive the same guarded native writer. */
@RunWith(AndroidJUnit4::class)
class LocalActiveImportPanelInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun reviewedImportFillsRunningDestinationFromDetailsControls() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "active-panel").toFile().canonicalFile
        try {
            val bytes = ByteArray(65_536).also { java.util.Random(91).nextBytes(it) }
            val original = File(root, "data.bin").apply { writeBytes(bytes) }
            fun torrent(width: Int) = TorrentBuilder().path(original).pieceSize(width)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val left = torrent(16_384)
            val right = torrent(32_768)
            assertTrue(original.delete())
            fun place(name: String, content: ByteArray) =
                File(root, "$name/data.bin").apply { check(parentFile!!.mkdir()); writeBytes(content) }
            val donorBytes = bytes.copyOf().apply { fill(0, 32_768, size) }
            val donor = place("a", donorBytes)
            val destination = place("b", bytes.copyOf().apply { fill(0, 0, 32_768) })
            val before = destination.readBytes()
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                stateDirectory = File(root, "state"))).use { engine ->
                engine.start()
                fun register(file: File, metadata: ByteArray): LocalTransferStatus {
                    val row = (engine.addStoppedChecked(metadata, requireNotNull(file.parentFile))
                        as LocalAddResult.AddedStopped).status
                    val checked = engine.recheckRegistration(row)
                    assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
                    return requireNotNull(checked.status)
                }
                val source = requireNotNull(LocalStoppedSwarmReview.job(register(donor, left)))
                val target = register(destination, right)
                val started = engine.toggleReviewed(target)
                assertEquals(LocalCommandOutcome.VERIFIED, started.outcome)
                assertEquals(LocalUploadOnlyOutcome.APPLIED, engine.setUploadOnly(target.infoHash, true))
                val row = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL,
                    requireNotNull(engine.status(target.infoHash)))
                val match = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, row,
                    verify = listOf(source)) { true }).single()
                compose.setContent {
                    MaterialTheme { Column { ActivePieceImport(engine, row, match) { true } } }
                }
                compose.onNodeWithText("Check active recovery").performClick()
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithText("Import missing pieces while running").fetchSemanticsNodes().isNotEmpty()
                }
                assertArrayEquals(before, destination.readBytes())
                compose.onNodeWithText("Import missing pieces while running").performClick()
                val receipt = "local-merge:${row.key.storedIdentity()}:${row.localRegistration}"
                compose.waitUntil(60_000) { LocalDetailsRuns.outcomes[receipt] != null }
                assertEquals("Verified 32768 recovered bytes.", LocalDetailsRuns.outcomes[receipt])
                assertArrayEquals(bytes, destination.readBytes())
                assertArrayEquals(donorBytes, donor.readBytes())
                val after = requireNotNull(engine.status(target.infoHash))
                assertFalse(after.stopped)
                assertTrue(after.uploadOnlyChosen)
                assertEquals(0L, after.payloadDownloadedBytes)
            }
        } finally {
            root.deleteRecursively()
            // This isolated engine never feeds the app's observation pump.
            LocalMutationFence.revision.acceptObservation(LocalMutationFence.revision.snapshot(), emptyList<Any>())
        }
    }
}
