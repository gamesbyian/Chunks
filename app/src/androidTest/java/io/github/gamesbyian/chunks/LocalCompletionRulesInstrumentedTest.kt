package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipboardManager
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalCompletionRulesInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun aboveThresholdPostsOneAnonymousNoticeForVerifiedLocalPeerBytes() = verifyBatteryPolicy(send = true)

    @Test fun belowThresholdCompletesWithoutPostingOrReplayingTheNotice() = verifyBatteryPolicy(send = false)

    private fun verifyBatteryPolicy(send: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        fun level(percent: Int) {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand("cmd battery set level $percent")).use { it.readBytes() }
            rule.waitUntil(15_000) { DeviceTransferConditions.read(context).batteryPercent == percent }
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID, "Device transfers",
            NotificationManager.IMPORTANCE_LOW))
        assertTrue(LocalCompletionNotices.allowed(context))
        rule.waitUntil(15_000) { DeviceTransferConditions.read(context).charging == true }
        level(42)
        assertTrue(LocalCompletionNotices.clearHistory(context))
        val title = "Chunks download finished"
        assertTrue(manager.activeNotifications.none { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title })
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "completion-peer-fixture").toFile()
        try {
            val bytes = Random(208).nextBytes(512 * 1024)
            val fileName = "private selected fixture.bin"
            val seedRoot = File(root, "seed").apply { check(mkdir()) }
            val target = File(root, "download").apply { check(mkdir()) }
            File(seedRoot, fileName).writeBytes(bytes)
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(fileName,
                listOf(TorrentMetainfoBuilder.Entry(listOf(fileName), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = emptyList(), private = true, pieceLength = 16_384)).torrent
            engine("127.0.0.2").use { seed ->
                engine("127.0.0.1").use { download ->
                    val source = (seed.addStopped(torrent, seedRoot) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(source.infoHash).outcome)
                    rule.waitUntil(30_000) { seed.status(source.infoHash)?.state == LocalTransferState.SEEDING }
                    val started = (download.addStopped(torrent, target) as LocalAddResult.AddedStopped).status
                    assertEquals(LocalCommandOutcome.VERIFIED, download.resume(started.infoHash).outcome)
                    rule.waitUntil(30_000) { download.status(started.infoHash)?.let { LocalCompletionWatches.canWatch(it) } == true }
                    val key = LocalCompletionWatches.key(started)
                    val port = EngineLocalDetailsPort(download)
                    val showHistory = mutableStateOf(false)
                    rule.setContent {
                        ChunksTheme {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                if (showHistory.value) LocalCompletionAutomationOptions(openTransfers = null)
                                else LocalDetailsOperations(started.infoHash, current = true, stale = false, engine = { port })
                            }
                        }
                    }
                    await("Notify when selected files finish")
                    tap("Notify when selected files finish")
                    await("Preview only. No notice was scheduled.")
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])

                    val name = "Vérifier  la nuit 🌿"
                    rule.onNode(hasText("Rule name") and hasSetTextAction()).performScrollTo().performTextReplacement(name)
                    tap("Only while charging")
                    val threshold = rule.onNode(hasText("Minimum battery percent") and hasSetTextAction())
                    threshold.performScrollTo().performTextReplacement("101")
                    rule.onNodeWithText("Enable completion rule").performScrollTo().assertIsNotEnabled()
                    rule.onNodeWithText("Check current rule conditions").performScrollTo().assertIsNotEnabled()
                    threshold.performScrollTo().performTextReplacement("70")
                    tap("Check current rule conditions")
                    await("Battery at 70% or higher · unmet now · 42%", substring = true)
                    await("Selected condition group is unmet now", substring = true)
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    level(80)
                    tap("Check current rule conditions")
                    await("Selected condition group confirmed now", substring = true)
                    await("Charging · confirmed now", substring = true)
                    await("Battery at 70% or higher · confirmed now · 80%", substring = true)
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    tap("No conditions match")
                    awaitGone("Selected condition group confirmed now")
                    tap("Check current rule conditions")
                    await("Selected condition group is unmet now", substring = true)
                    await("Charging · confirmed now", substring = true)
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    assertTrue(manager.activeNotifications.none { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title })
                    tap("All conditions")
                    awaitGone("Selected condition group is unmet now")
                    tap("Enable completion rule")
                    await("Watching this download while its current engine session runs.")
                    assertEquals(name, LocalCompletionNotices.watches.centre.value.single().activeName)
                    assertTrue(manager.activeNotifications.none { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title })

                    val id = LocalCompletionNotices.watches.centre.value.single().id
                    rule.runOnIdle { showHistory.value = true }
                    tap("Review rule $id")
                    val active = """
                        $name
                        Scope · This device, current download session
                        When · The selected files are verified complete
                        Selection · 1 files · ${bytes.size} bytes
                        Only if · All conditions
                        Charging
                        Battery at 70% or higher
                        Then · Post one Android notification
                    """.trimIndent()
                    await(active)
                    val device = UiDevice.getInstance(instrumentation)
                    rule.waitUntil(15_000) {
                        if (device.currentPackageName != context.packageName && listOf(
                                "Pixel Launcher isn't responding", "Messages isn't responding"
                            ).any { device.findObject(By.text(it)) != null }) {
                            device.findObject(By.text("Wait"))?.click()
                        }
                        device.currentPackageName == context.packageName
                    }
                    LazyComposeActions.activateOnce(rule, hasText("Copy active rule") and hasClickAction(),
                        scrollToTarget = false)
                    val activeClipboard = context.getSystemService(ClipboardManager::class.java)
                    rule.waitUntil(15_000) { activeClipboard.primaryClip?.getItemAt(0)?.text?.toString() == active }
                    assertTrue(activeClipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                    assertEquals(LocalCompletionWatches.Outcome.WATCHING, LocalCompletionNotices.watches.outcomes.value[key])
                    assertTrue(fileName !in active && key.hash !in active)

                    if (!send) level(42)
                    download.connectPeer(started.infoHash, InetSocketAddress("127.0.0.2", seed.listenPort()))
                    rule.waitUntil(45_000) { download.observeCompletion(key.hash, key.generation)?.verifiedFilesComplete == true }
                    fun observe() = LocalCompletionNotices.observe(context, download.list()) {
                        download.observeCompletion(it.hash, it.generation)
                    }
                    observe()
                    awaitGone("Copy active rule")
                    assertEquals(active, activeClipboard.primaryClip?.getItemAt(0)?.text?.toString())
                    if (send) {
                        rule.waitUntil(8_000) {
                            manager.activeNotifications.any {
                                it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title
                            }
                        }
                        val posted = manager.activeNotifications.single {
                            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title
                        }
                        assertEquals(Notification.VISIBILITY_SECRET, posted.notification.visibility)
                        assertEquals("The selected files finished downloading.",
                            posted.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                        manager.cancel(posted.id)
                        rule.waitUntil(8_000) { manager.activeNotifications.none { it.id == posted.id } }
                    } else {
                        assertTrue(manager.activeNotifications.none {
                            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title
                        })
                        level(80)
                    }
                    assertArrayEquals(bytes, File(target, fileName).readBytes())
                    assertArrayEquals(bytes, File(seedRoot, fileName).readBytes())
                    val result = requireNotNull(LocalCompletionNotices.readHistory(context)).single()
                    assertEquals(if (send) LocalCompletionWatches.Outcome.DELIVERED else
                        LocalCompletionWatches.Outcome.CONDITION_UNMET, result.outcome)
                    assertTrue(name !in result.toString() && fileName !in result.toString() &&
                        key.hash !in result.toString())
                    repeat(2) { observe() }
                    assertTrue(manager.activeNotifications.none {
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title
                    })
                    assertEquals(listOf(result), LocalCompletionNotices.readHistory(context))
                    rule.runOnIdle { showHistory.value = true }
                    tap("Review rule history copy")
                    val expected = "${Instant.ofEpochMilli(result.recordedAt)} · ${result.outcome.description}"
                    await(expected)
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    LazyComposeActions.activateOnce(rule, hasText("Copy rule history") and hasClickAction(),
                        scrollToTarget = false)
                    rule.waitUntil(10_000) {
                        clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected
                    }
                    assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                    assertTrue(result.key !in expected && key.hash !in expected && name !in expected && fileName !in expected)
                    LazyComposeActions.activateOnce(rule, hasText("Done") and hasClickAction(), scrollToTarget = false)
                    tap("Clear rule history")
                    await("No recent rule activity.")
                    awaitGone("Review rule history copy")
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    assertArrayEquals(bytes, File(target, fileName).readBytes())
                }
            }
        } finally {
            manager.cancelAll()
            assertTrue(LocalCompletionNotices.clearHistory(context))
            root.deleteRecursively()
        }
    }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1
    )).also { it.start() }

    private fun await(text: String, substring: Boolean = false) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun awaitGone(text: String) = rule.waitUntil(15_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isEmpty()
    }

    private fun tap(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
}
