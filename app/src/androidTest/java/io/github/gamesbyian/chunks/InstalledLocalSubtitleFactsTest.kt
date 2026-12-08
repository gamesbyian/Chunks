package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledLocalSubtitleFactsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun plexReviewUsesTheCheckedFactsWithoutChangingTheSourceName() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val root = File(instrumentation.targetContext.cacheDir, "subtitle-facts-" + System.nanoTime())
            .apply { assertTrue(mkdir()) }
        val name = "Series.Cafe\u0301.1x01.1080p.x265.mkv"
        val suggested = "Series.Cafe\u0301.s01e01.1080p.x265.mkv"
        val file = File(root, name)
        val witness = instrumentation.context.assets.open("subtitle-dispositions.mkv").use { it.readBytes() }
        file.writeBytes(witness)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val torrent = TorrentBuilder().path(file).pieceSize(16 * 1024).generate().entry().bencode()
            val hash = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val current = requireNotNull(engine.files(hash)).single()
            assertTrue(current.wanted && current.sizeBytes == witness.size.toLong() && current.doneBytes == current.sizeBytes)
            val token = requireNotNull(engine.fileCopyGeneration(hash))
            val gate = mutableStateOf(true)
            val port = EngineLocalDetailsPort(engine)
            rule.setContent {
                ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                    LocalDetailsOperations(hash, current = gate.value, stale = false,
                        copyOwner = DetailCopyOwner(hash to token) { gate.value }, engine = { port })
                } }
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.DETAILS_LOCAL_FILES))
            val forced = hasText("forced subtitle flag", substring = true)
            val hearingImpaired = hasText("hearing-impaired subtitle flag", substring = true)
            rule.onNode(forced).assertDoesNotExist()
            rule.onNode(hearingImpaired).assertDoesNotExist()
            fun open(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            open("Inspect media")
            rule.waitUntil(15_000) {
                rule.onAllNodesWithText("Subtitles: eng, spa", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
            val summary = rule.onNode(hasText("Subtitles: eng, spa", substring = true)).fetchSemanticsNode()
                .config[SemanticsProperties.Text].single().text
            val visibleSummary = buildList {
                add(summary)
                rule.onAllNodes(hasText("Partial: only the readable headers were inspected.")).fetchSemanticsNodes()
                    .forEach { add(it.config[SemanticsProperties.Text].single().text) }
            }
            fun copy(expected: String) {
                open("Copy displayed media details")
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }
            copy(visibleSummary.joinToString("\n"))
            val frameTiming = hasText("10 fps nominal (100000000 ns per frame from header)", substring = true)
            rule.onNode(frameTiming).assertDoesNotExist()
            open("Show 5 tracks")
            rule.onNode(frameTiming and hasText("1. Video", substring = true)).performScrollTo().assertIsDisplayed()
            assertEquals(1, rule.onAllNodes(hasText("fps nominal", substring = true)).fetchSemanticsNodes().size)
            rule.onNode(forced and hasText("eng", substring = true)).performScrollTo().assertIsDisplayed()
            rule.onNode(hearingImpaired and hasText("spa", substring = true)).performScrollTo().assertIsDisplayed()
            rule.onNode(forced and hasText("spa", substring = true)).assertDoesNotExist()
            rule.onNode(hearingImpaired and hasText("eng", substring = true)).assertDoesNotExist()
            val actualDisplayedTracks = (1..5).map { number ->
                rule.onNode(hasText("$number. ", substring = true) and hasText(" — ", substring = true)).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].single().text
            }
            val source = rule.onNode(hasText("How determined: Matroska headers", substring = true)).fetchSemanticsNode()
                .config[SemanticsProperties.Text].single().text
            val complete = (visibleSummary + actualDisplayedTracks + source).joinToString("\n")
            copy(complete)
            open("Hide tracks")
            copy(visibleSummary.joinToString("\n"))
            open("Show 5 tracks")
            open("Review this file name for Plex")
            val naming = hasText("File name · $name", substring = true)
            rule.waitUntil(15_000) { rule.onAllNodes(naming).fetchSemanticsNodes().size == 1 }
            val checked = rule.onNode(naming).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue("Filename tags · 1080p, x265" in checked.lines())
            assertTrue("Video 1 header · H.264 · 320×180" in checked.lines())
            assertTrue("Suggested file name · $suggested" in checked.lines())
            open("Copy media filename review")
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == checked }
            assertTrue(!File(root, suggested).exists())
            rule.runOnIdle { gate.value = false }
            rule.onNode(naming).assertDoesNotExist()
            rule.onNode(hasText("Copy displayed media details")).assertDoesNotExist()
            rule.onNode(frameTiming).assertDoesNotExist()
            rule.onNode(forced).assertDoesNotExist()
            rule.onNode(hearingImpaired).assertDoesNotExist()
            assertArrayEquals(witness, file.readBytes())
            assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
