package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.net.ConnectivityManager
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalStartConditionsTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun canonicalDetailsChecksRealDeviceFactsWithoutStartingTheExactJob() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val store = LocalTransferConditionStore(context)
        val previous = store.read()
        val saved = LocalTransferConditions(requireWifi = true, requireCharging = true, minimumBatteryPercent = 50)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-start-condition").toFile()
        val name = "local-policy-control.bin"
        val bytes = ByteArray(32_768) { (it % 211).toByte() }
        val source = File(root, name).apply { writeBytes(bytes) }
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16_384))
        val hash = metainfo.infoHashV1
        val engine = LocalEngineHolder.get(context)
        val settings = CombinedViewPreferences(context)
        val originalView = settings.load()

        fun open(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

        try {
            assertTrue(store.save(previous, saved))
            assertTrue(settings.save(UnifiedTransferQuery()))
            val registered = (engine.addStopped(metainfo.torrent, root) as LocalAddResult.AddedStopped).status
            assertTrue(registered.stopped)
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$hash")
                rule.waitUntil(25_000) {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                val report = hasText("Local start conditions checked", substring = true)
                rule.onNode(report).assertDoesNotExist()
                rule.waitUntil(15_000) {
                    val reading = DeviceTransferConditions.read(context)
                    connectivity.activeNetwork == null && reading.charging == false && reading.batteryPercent == 42
                }
                open("Check Local start conditions")
                rule.waitUntil(15_000) {
                    rule.onAllNodes(hasText("Battery at 50% or higher · Unmet · 42%", substring = true))
                        .fetchSemanticsNodes().size == 1
                }
                val first = rule.onNode(report).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                assertTrue(first.contains("Wi-Fi · Android report unavailable"))
                assertTrue(first.contains("Charging · Unmet"))

                shell("cmd battery set level 80")
                shell("cmd battery set status 2")
                rule.waitUntil(15_000) {
                    val reading = DeviceTransferConditions.read(context)
                    reading.charging == true && reading.batteryPercent == 80
                }
                open("Check Local start conditions")
                rule.waitUntil(15_000) {
                    rule.onAllNodes(hasText("Battery at 50% or higher · Met · 80%", substring = true))
                        .fetchSemanticsNodes().size == 1
                }
                val second = rule.onNode(report).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
                assertTrue(second.contains("Charging · Met") && second.contains("Wi-Fi · Android report unavailable"))
                var recovered = false
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                open("Copy Local start conditions")
                rule.waitUntil(10_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == second }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                val live = requireNotNull(engine.status(hash))
                assertEquals(registered.nativeReviewToken, live.nativeReviewToken)
                assertTrue(live.stopped)
                assertEquals(0L, live.payloadDownloadedBytes)
                assertEquals(saved, store.read())
                assertNull(connectivity.activeNetwork)
                assertArrayEquals(bytes, source.readBytes())
            }
        } finally {
            shell("cmd battery reset")
            store.save(saved, previous)
            settings.save(originalView)
            engine.removeKeepingData(hash)
            root.deleteRecursively()
        }
    }
}
