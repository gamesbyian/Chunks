package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.media.inspection.ByteArrayMediaByteSource
import io.github.gamesbyian.chunks.media.inspection.VideoPreviewFrame
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledLocalMediaChoiceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun platformVideoPreviewRetainsTheFirstFrameOfAFlatVideo() {
        val bytes = instrumentation.context.assets.open("attached-cover.m4v").use { it.readBytes() }
        val source = ByteArrayMediaByteSource(bytes)
        val result = requireNotNull(VideoPreviewFrame.generate(source, 200, { true }))
        try {
            assertEquals(20L, result.atMs)
            assertTrue(result.bytesRead in 1..VideoPreviewFrame.MAX_READ_BYTES)
            assertFalse(VideoPreviewFrame.informative(result.frame))
        } finally {
            result.frame.recycle()
        }
    }

    @Test fun canonicalFilesInspectsTheSelectedCompletedMp4AndDropsItsDetailsAfterScopeRevocation() {
        val root = File(instrumentation.targetContext.cacheDir, "real-media-choice-${System.nanoTime()}")
            .apply { assertTrue(mkdir()) }
        val media = File(root, "Media choice fixture").apply { assertTrue(mkdir()) }
        val firstPath = "${media.name}/Extras/episode.mp4"
        val secondPath = "${media.name}/Feature/episode.mp4"
        val first = instrumentation.context.assets.open("tracks.mp4").use { it.readBytes() }
        val second = instrumentation.context.assets.open("chapters.mp4").use { it.readBytes() }
        File(root, firstPath).apply { parentFile!!.mkdirs(); writeBytes(first) }
        File(root, secondPath).apply { parentFile!!.mkdirs(); writeBytes(second) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val torrent = TorrentBuilder().path(media).pieceSize(16 * 1024).generate().entry().bencode()
            val added = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            val hash = added.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val actual = requireNotNull(engine.files(hash))
            assertEquals(setOf(firstPath, secondPath), actual.map { it.path }.toSet())
            assertTrue(actual.all { it.wanted && it.doneBytes == it.sizeBytes })
            val nativeToken = requireNotNull(engine.fileCopyGeneration(hash))
            val gate = mutableStateOf(true)
            val port = EngineLocalDetailsPort(engine)
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = gate.value, stale = false,
                            copyOwner = DetailCopyOwner(hash to nativeToken) { gate.value },
                            engine = { port })
                    }
                }
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.DETAILS_LOCAL_FILES))
            fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
            fun waitText(text: String) = rule.waitUntil(15_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            waitText("Choose file for media details")
            rule.onNodeWithText("Inspect media").assertDoesNotExist()
            action("Choose file for media details")
            action(secondPath)
            rule.onNodeWithText("Show 2 chapters").assertDoesNotExist()
            action("Inspect media")
            waitText("Show 2 chapters")
            action("Show 2 chapters")
            rule.onNodeWithText("0:00 · Ouverture café").assertExists()
            rule.onNodeWithText("0:00.200 · Second movement").assertExists()
            action("Choose file for media details")
            action(firstPath)
            rule.onNodeWithText("Show 2 chapters").assertDoesNotExist()
            action("Inspect media")
            rule.onNodeWithText("Show 2 chapters").assertDoesNotExist()
            rule.runOnIdle { gate.value = false }
            rule.onNodeWithText("Choose file for media details").assertDoesNotExist()
            rule.onNodeWithText("0:00 · Ouverture café").assertDoesNotExist()
            assertArrayEquals(first, File(root, firstPath).readBytes())
            assertArrayEquals(second, File(root, secondPath).readBytes())
            assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
