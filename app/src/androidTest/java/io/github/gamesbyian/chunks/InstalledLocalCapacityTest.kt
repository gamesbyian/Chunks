package io.github.gamesbyian.chunks

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.CommandEvidence
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.LocalInventoryFrame
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/** The actual Local lease, prompt, engine and private disposable files. Never opens the app's session. */
@RunWith(AndroidJUnit4::class)
class InstalledLocalCapacityTest {
    @get:Rule val rule = createComposeRule()

    private fun press(match: SemanticsMatcher) {
        rule.onNode(hasScrollToIndexAction()).performScrollToNode(match)
        rule.onNode(match).assertIsEnabled().assertHeightIsAtLeast(48.dp).performClick()
    }

    @Test fun allFiveMixedAtDoubleTextAndSeparateDeletionConsent() = mixedAtDoubleText(pureV2 = false)

    @Test fun mixedPureV2DeletionUsesWholeTopicAndSeparateConsent() = mixedAtDoubleText(pureV2 = true)

    private fun mixedAtDoubleText(pureV2: Boolean) = runBlocking {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val work = java.nio.file.Files.createTempDirectory(cache.toPath(), "capacity-").toFile()
        val fence = LocalMutationFence.revision
        assertFalse(fence.blocksMutations())
        val dialog = LocalCapacityDialog()
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                ChunksTheme { dialog.Host() }
            }
        }
        val state = File(work, "state").apply { check(mkdir()) }
        val source = File(work, "source").apply { check(mkdir()) }
        val destination = File(work, "payload").apply { check(mkdir()) }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        try {
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                try {
                    val hashes = (1..6).map { index ->
                        val file = File(source, "slot-$index.bin").apply { writeBytes(ByteArray(33_000) { index.toByte() }) }
                        val wholeTopic = pureV2 && index == 3
                        val bytes = TorrentBuilder().path(file).pieceSize(16384)
                            .flags(if (wholeTopic) TorrentBuilder.V2_ONLY else TorrentBuilder.V1_ONLY)
                            .generate().entry().bencode()
                        val added = if (wholeTopic) {
                            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(bytes).identity
                            engine.addStoppedChecked(bytes, destination, identity)
                        } else engine.addStoppedChecked(bytes, destination)
                        val job = (added as LocalAddResult.AddedStopped).status
                        if (wholeTopic) {
                            val identity = requireNotNull(job.verifiedV2Identity)
                            assertNull(identity.v1)
                            assertEquals(64, requireNotNull(identity.v2).length)
                        }
                        if (index < 6) assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(job.infoHash).outcome)
                        job.infoHash
                    }
                    withTimeout(30_000L) {
                        while (engine.list().any { it.state != LocalTransferState.DOWNLOADING }) delay(50)
                    }
                    val original = ByteArray(17001) { 42 }
                    val kept = File(destination, "slot-2.bin").apply { writeBytes(original) }
                    val deleted = File(destination, "slot-3.bin").apply { writeBytes(original) }
                    val unrelated = File(destination, "unrelated").apply { writeText("unrelated") }
                    val owner = ProtocolOperationReceiptOwner()
                    val evidence = mutableListOf<String>()
                    fun observe() {
                        val revision = fence.snapshot()
                        assertTrue(fence.acceptObservation(revision, requireNotNull(engine.completeIdentityInventory())))
                    }
                    for (cancel in listOf(true, false)) {
                        val live = EnvironmentSnapshots.local(LocalInventoryFrame(engine.list(), stale = false),
                            confirmed = true, locked = false, observedAtEpochMillis = System.currentTimeMillis())
                        val target = live.transfers.single { it.key.infoHash == hashes.last() }.key
                        val report = async(Dispatchers.Default) {
                            runCombinedLifecycle(setOf(target), true, listOf(live), null, null,
                                localEngine = { engine }, localStart = { running, key, generation ->
                                    assertEquals(target, key)
                                    assertTrue(generation.isNotBlank())
                                    val id = key.identity.legacyLocator()
                                    LocalCapacityStartReview(running, id, setOf(id), { true }, { true },
                                        evidence, owner, selected = key, generation = generation).start(dialog::review)
                                })
                        }
                        try {
                            val count = hasText("0 selected of 5 active")
                            rule.waitUntil(20_000) { rule.onAllNodes(count).fetchSemanticsNodes().isNotEmpty() }
                            press(hasText("Select all eligible for Pause"))
                            rule.onNodeWithText("5 selected of 5 active").assertExists()
                            press(hasContentDescription("Remove and keep data · slot-2.bin · This device"))
                            press(hasContentDescription("Remove and delete data · slot-3.bin · This device"))
                            press(hasContentDescription("Return to queue · slot-5.bin · This device"))
                            press(hasText("Review Make room and start"))
                            press(hasText("Review permanent deletion"))
                            for (text in listOf("Folder · ${destination.absolutePath}", "Files · 1 · 17001 bytes at review",
                                deleted.absolutePath, "17001 bytes")) {
                                rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
                            }
                            assertArrayEquals(original, deleted.readBytes())
                            assertTrue(hashes.take(5).all { engine.status(it)?.stopped == false })
                            assertTrue(requireNotNull(engine.status(hashes.last())).stopped)
                            press(hasText(if (cancel) "Cancel without changes" else "Delete listed files, apply changes and start"))
                            val outcome = withTimeout(60_000L) { report.await() }.items.single()
                            assertEquals(if (cancel) CommandEvidence.REFUSED else CommandEvidence.VERIFIED, outcome.evidence)
                            assertTrue(fence.blocksMutations())
                            observe()
                            assertArrayEquals(original, kept.readBytes())
                            assertEquals("unrelated", unrelated.readText())
                            if (cancel) {
                                assertArrayEquals(original, deleted.readBytes())
                                assertTrue(hashes.take(5).all { engine.status(it)?.stopped == false })
                                assertTrue(requireNotNull(engine.status(hashes.last())).stopped)
                            }
                        } finally { report.cancelAndJoin() }
                    }
                    assertEquals(5, evidence.count { it.endsWith("confirmed") })
                    for (i in listOf(0, 3)) assertTrue(requireNotNull(engine.status(hashes[i])).stopped)
                    assertNull(engine.status(hashes[1]))
                    assertNull(engine.status(hashes[2]))
                    assertTrue(requireNotNull(engine.status(hashes[4])).automaticallyManaged)
                    assertFalse(requireNotNull(engine.status(hashes.last())).stopped)
                    assertTrue(java.nio.file.Files.notExists(deleted.toPath()))
                } finally {
                    assertTrue(fence.acceptObservation(fence.snapshot(), requireNotNull(engine.completeIdentityInventory())))
                }
            }
        } finally { assertTrue(work.deleteRecursively()) }
    }
}
