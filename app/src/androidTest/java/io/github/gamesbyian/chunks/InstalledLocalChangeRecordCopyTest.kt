package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalChangeRecordCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun savedChangesCopyExactDisplayedLinesAndClearingRevokesTheCopy() {
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LocalEngineHolder.get(context)
        assertEquals(emptyList<String>(), engine.completeIdentityInventory())
        assertTrue(!LocalEngineHolder.dhtPreferred(context))
        val settings = CombinedViewPreferences(context)
        val originalView = settings.load()
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "change-copy-witness").toFile()
        val bytes = ByteArray(65_536) { (it % 219).toByte() }
        val file = folder.resolve("changed-fixture.bin").apply { writeBytes(bytes) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            file.name, listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), bytes.size.toLong()) {
                bytes.inputStream()
            }), trackerTiers = emptyList(), private = true, pieceLength = 16 * 1024))
        val exact = torrent.infoHashV1
        val store = TransferObservationHistoryStore(context)
        val owner = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        fun history() = store.observe(owner, exact, null, emptyList())
        fun click(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun visible(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
        var ownsTransfer = false
        try {
            assertTrue(settings.save(UnifiedTransferQuery()))
            val added = engine.addStopped(torrent.torrent, folder) as LocalAddResult.AddedStopped
            ownsTransfer = true
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$exact")
                rule.waitUntil(25_000) {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                rule.waitUntil(25_000) { visible("Save future observations") }
                assertNull(history())
                click("Save future observations")
                rule.waitUntil(15_000) { history() != null }
                assertTrue(requireNotNull(history()).changes.isEmpty())

                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(exact).outcome)
                rule.waitUntil(35_000) {
                    engine.status(exact)?.state == LocalTransferState.SEEDING &&
                        history()?.changes?.any { it.text == "Started" } == true
                }
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(exact).outcome)
                rule.waitUntil(35_000) { history()?.changes?.any { it.text == "Stopped" } == true }
                val reviewed = requireNotNull(history())
                val display = reviewed.changes.asReversed().map { "${outcomeTime(it.atEpochMillis)}: ${it.text}." }
                rule.waitUntil(15_000) { display.all(::visible) }
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    focused
                }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                click("Copy displayed changes")
                rule.waitUntil(10_000) {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() == display.joinToString("\n")
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(reviewed, history())
                assertEquals(added.status.nativeReviewToken, engine.status(exact)?.nativeReviewToken)
                assertTrue(engine.status(exact)?.stopped == true)
                assertArrayEquals(bytes, file.readBytes())

                click("Clear saved observations…")
                click("Clear saved observations")
                rule.waitUntil(15_000) { history()?.changes?.isEmpty() == true && !visible("Copy displayed changes") }
                assertTrue(!store.confirmsReview(owner, exact, reviewed))
            }
        } finally {
            history()?.let { store.edit(owner, exact, it.generation, TransferObservationHistoryStore.Edit.DISABLE) }
            if (ownsTransfer) assertTrue(engine.removeKeepingData(exact))
            assertTrue(settings.save(originalView))
            assertTrue(folder.deleteRecursively())
        }
    }
}
