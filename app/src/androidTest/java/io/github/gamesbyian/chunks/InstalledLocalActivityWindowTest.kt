package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalActivityWindowTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun canonicalDetailsReportsTheNextBoundaryAfterTheExactJobPauses() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksLocalObservations") == "authorized")
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = LocalTransferConditionStore(context)
        val originalSettings = store.read()
        assertTrue(!originalSettings.enabled)
        assertTrue(!LocalEngineHolder.dhtPreferred(context))
        val zone = ZoneId.of("UTC")
        val format = DateTimeFormatter.ofPattern("EEE, MMM d, uuuu HH:mm XXX")
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "activity-window-fixture").toFile()
        val bytes = ByteArray(32_768) { (it % 211).toByte() }
        val file = folder.resolve("activity-window-fixture.bin").apply { writeBytes(bytes) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            file.name, listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16 * 1024))
        val hash = torrent.infoHashV1
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        var ownsTransfer = false
        try {
            val engine = LocalEngineHolder.get(context)
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            val added = engine.addStopped(torrent.torrent, folder) as LocalAddResult.AddedStopped
            ownsTransfer = true
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                val minute = Instant.now().atZone(zone).truncatedTo(ChronoUnit.MINUTES)
                val start = minute.minusMinutes(1)
                val end = minute.plusMinutes(2)
                val reviewed = LocalTransferConditions(activityWindow = LocalActivityWindow(
                    zone, setOf(start.dayOfWeek), start.toLocalTime(), end.toLocalTime()))
                assertTrue(store.save(originalSettings, reviewed))
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                lateinit var activity: MainActivity
                scenario.onActivity {
                    activity = it
                    LocalEngineService.start(it)
                }

                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
                fun await(text: String) = rule.waitUntil(20_000) {
                    rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
                }
                fun copy(text: String) {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    await(text)
                    LazyComposeActions.activateOnce(rule, hasText("Copy next activity change") and hasClickAction())
                    rule.observeClipboardTimeout(activity, ClipboardFocusCase.ACTIVITY_WINDOW) {
                        rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text }
                    }
                    assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                }
                await("Current conditions are met.")
                copy("Saved schedule closes ${end.format(format)} (UTC).")
                assertTrue(Instant.now() < end.toInstant())
                rule.waitUntil(160_000) {
                    Instant.now() >= end.toInstant() && engine.status(hash)?.stopped == true
                }
                await("Waiting for the Local activity window.")
                copy("Saved schedule opens ${start.plusWeeks(1).format(format)} (UTC).")
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$hash")
                rule.waitUntil(25_000) {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                LazyComposeActions.activateOnce(rule, hasText("Check Local start conditions") and hasClickAction())
                val next = "Local activity window opens ${start.plusWeeks(1).toOffsetDateTime()} (UTC)."
                val report = hasText(next, substring = true)
                rule.waitUntil(25_000) { rule.onAllNodes(report).fetchSemanticsNodes().size == 1 }
                val checked = rule.onNode(report).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                val checkedAt = Instant.parse(checked.lineSequence().first().removePrefix("Local start conditions checked "))
                assertTrue(checkedAt >= end.toInstant())
                assertTrue(checked.lineSequence().any { it == "The Local activity window · Unmet · UTC" })
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                LazyComposeActions.activateOnce(rule, hasText("Copy Local start conditions") and hasClickAction())
                rule.observeClipboardTimeout(activity, ClipboardFocusCase.ACTIVITY_WINDOW) {
                    rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == checked }
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(LocalCommandOutcome.REFUSED, engine.resume(hash).outcome)
                assertTrue(engine.status(hash)?.stopped == true)
                assertEquals(added.status.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
                assertEquals(reviewed, store.read())
                assertArrayEquals(bytes, file.readBytes())
                assertTrue(store.save(reviewed, originalSettings))
                assertTrue(engine.status(hash)?.stopped == true)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            if (ownsTransfer) assertTrue(requireNotNull(LocalEngineHolder.current()).removeKeepingData(hash))
            val current = store.read()
            if (originalSettings != current) assertTrue(store.save(current, originalSettings))
            assertTrue(folder.deleteRecursively())
        }
    }
}
