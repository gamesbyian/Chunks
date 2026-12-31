package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalSpeedHistoryTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun savedSpeedSamplesStayExactAndKeepAVisibleGapAcrossRecreation() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksLocalObservations") == "authorized")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LocalEngineHolder.get(context)
        val settings = CombinedViewPreferences(context)
        val originalView = settings.load()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-speed-history").toFile()
        val name = "synthetic-speed-history.bin"
        val bytes = ByteArray(32_768) { (it % 233).toByte() }
        val original = File(root, name).apply { writeBytes(bytes) }
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16_384))
        val exact = metainfo.infoHashV1
        val key = transferObservationHistoryKey(TransferCollectionStore.LOCAL_ENGINE_SCOPE, exact)
        val prefs = context.getSharedPreferences("chunks-transfer-speed-history-v1", Context.MODE_PRIVATE)
        fun rows() = prefs.getString(key, null)?.let { JSONArray(it).getJSONArray(3) }
        fun click(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun visible(label: String) =
            rule.onAllNodes(hasText(label, substring = true)).fetchSemanticsNodes().isNotEmpty()

        try {
            settings.save(UnifiedTransferQuery())
            assertEquals(UnifiedTransferQuery(), settings.load())
            assertTrue(engine.addStopped(metainfo.torrent, root) is LocalAddResult.AddedStopped)
            rule.waitUntil(25_000) {
                engine.status(exact)?.let { it.stopped && it.metadataKnown && it.savePath == root.absolutePath } == true
            }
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
                DetailsActions.section(rule, DetailsSection.SPEED)
                rule.waitUntil(25_000) { visible("Save future speed samples") }
                assertNull(rows())
                click("Save future speed samples")
                rule.waitUntil(25_000) { (rows()?.length() ?: 0) >= 1 }
                val first = requireNotNull(rows()).getJSONArray(0)
                val stopped = requireNotNull(engine.status(exact))
                assertTrue(stopped.stopped)
                assertEquals(stopped.downloadPayloadRateBytesPerSecond.toLong(), first.getLong(1))
                assertEquals(stopped.uploadPayloadRateBytesPerSecond.toLong(), first.getLong(2))
                assertFalse(first.getBoolean(3))

                scenario.moveToState(Lifecycle.State.CREATED)
                SystemClock.sleep(16_000)
                assertEquals(1, rows()?.length())
                scenario.moveToState(Lifecycle.State.RESUMED)
                rule.waitUntil(30_000) {
                    val history = rows() ?: return@waitUntil false
                    history.length() >= 2 && history.getJSONArray(1).getBoolean(3)
                }
                rule.waitUntil(25_000) { visible("1 gap without a current read") }
                scenario.recreate()
                if (!DetailsActions.open(rule, DetailsSection.SPEED)) DetailsActions.section(rule, DetailsSection.SPEED)
                rule.waitUntil(25_000) { visible("1 gap without a current read") && visible("Stop saving speed samples") }
                assertEquals(first.toString(), rows()?.getJSONArray(0)?.toString())

                click("Review exact speed samples")
                val report = hasText("Gap before this sample", substring = true)
                rule.waitUntil(15_000) { rule.onAllNodes(report).fetchSemanticsNodes().size == 1 }
                val reviewText = rule.onNode(report).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                val saved = requireNotNull(rows())
                val expectedLines = List(minOf(saved.length(), 8)) { index ->
                    val row = saved.getJSONArray(index)
                    val suffix = if (row.getBoolean(3)) " · Gap before this sample" else ""
                    "${Instant.ofEpochMilli(row.getLong(0))} · Download: ${row.getLong(1)} B/s · Upload: ${row.getLong(2)} B/s$suffix"
                }
                assertTrue(reviewText.lines().size >= 2)
                assertEquals(expectedLines.take(reviewText.lines().size), reviewText.lines())
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                val device = UiDevice.getInstance(instrumentation)
                var recovered = false
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                click("Copy displayed speed samples")
                rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == reviewText }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)

                click("Stop saving speed samples…")
                assertTrue((rows()?.length() ?: 0) >= 2)
                click("Stop and clear speed samples")
                rule.waitUntil(20_000) { rows() == null && visible("Save future speed samples") }
                rule.onNode(hasText("Copy displayed speed samples")).assertDoesNotExist()
                assertTrue(engine.status(exact)?.stopped == true)
                assertArrayEquals(bytes, original.readBytes())
            }
        } finally {
            settings.save(originalView)
            engine.removeKeepingData(exact)
            prefs.edit().remove(key).commit()
            root.deleteRecursively()
        }
    }
}
