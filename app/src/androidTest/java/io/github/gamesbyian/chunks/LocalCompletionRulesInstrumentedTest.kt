package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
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

    @Test fun meteredWifiPostsOneNoticeForVerifiedLocalPeerBytes() = verifyWifiPolicy(send = true)

    @Test fun wifiLossSuppressesTheNoticeAndReconnectionDoesNotReplayIt() = verifyWifiPolicy(send = false)

    private fun verifyWifiPolicy(send: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        fun shell(command: String) {
            ParcelFileDescriptor.AutoCloseInputStream(
                instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        }
        fun wifi(enabled: Boolean) {
            shell("cmd wifi set-wifi-enabled " + if (enabled) "enabled" else "disabled")
            if (enabled) shell("cmd wifi connect-network AndroidWifi open")
            rule.waitUntil(30_000) { (DeviceTransferConditions.read(context).wifi == true) == enabled }
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(LocalEngineService.CHANNEL_ID, "Device transfers",
            NotificationManager.IMPORTANCE_LOW))
        assertTrue(LocalCompletionNotices.allowed(context))
        assertTrue(LocalCompletionNotices.clearHistory(context))
        val title = "Chunks download finished"
        assertTrue(manager.activeNotifications.none { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title })
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "completion-peer-fixture").toFile()
        try {
            // Give the disposable guest one eligible default network. Otherwise
            // making Wi-Fi metered may cause Android to prefer mobile data.
            shell("svc data disable")
            wifi(false)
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
                    rule.setContent {
                        ChunksTheme {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                LocalDetailsOperations(started.infoHash, current = true, stale = false, engine = { port })
                            }
                        }
                    }
                    await("Notify when selected files finish")
                    tap("Notify when selected files finish")
                    await("Preview only. No notice was scheduled.")
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])

                    val name = "Private evening fixture rule"
                    rule.onNode(hasText("Rule name") and hasSetTextAction()).performScrollTo().performTextReplacement(name)
                    tap("Only on Wi-Fi")
                    tap("Check current rule conditions")
                    rule.waitUntil(15_000) {
                        rule.onAllNodesWithText("Wi-Fi · unmet now", substring = true).fetchSemanticsNodes().isNotEmpty() ||
                            rule.onAllNodesWithText("Wi-Fi · Android status unknown", substring = true)
                                .fetchSemanticsNodes().isNotEmpty()
                    }
                    assertTrue(DeviceTransferConditions.read(context).wifi != true)
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    wifi(true)
                    shell("cmd netpolicy set metered-network AndroidWifi true")
                    rule.waitUntil(25_000) {
                        val observed = DeviceTransferConditions.read(context)
                        observed.wifi == true && observed.unmetered == false
                    }
                    tap("Check current rule conditions")
                    await("Selected condition group confirmed now", substring = true)
                    await("Wi-Fi · confirmed now", substring = true)
                    assertEquals(null, LocalCompletionNotices.watches.outcomes.value[key])
                    assertTrue(LocalCompletionNotices.readHistory(context)?.isEmpty() == true)
                    tap("Enable completion rule")
                    await("Watching this download while its current engine session runs.")
                    assertEquals(name, LocalCompletionNotices.watches.centre.value.single().activeName)
                    assertTrue(manager.activeNotifications.none { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == title })

                    if (!send) wifi(false)
                    download.connectPeer(started.infoHash, InetSocketAddress("127.0.0.2", seed.listenPort()))
                    rule.waitUntil(45_000) { download.observeCompletion(key.hash, key.generation)?.verifiedFilesComplete == true }
                    fun observe() = LocalCompletionNotices.observe(context, download.list()) {
                        download.observeCompletion(it.hash, it.generation)
                    }
                    observe()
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
                        wifi(true)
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
                }
            }
        } finally {
            try {
                wifi(true)
                shell("cmd netpolicy set metered-network AndroidWifi undefined")
            } finally {
                shell("svc data enable")
                manager.cancelAll()
                assertTrue(LocalCompletionNotices.clearHistory(context))
                root.deleteRecursively()
            }
        }
    }

    private fun engine(address: String) = LocalTorrentEngine(LocalEngineConfig(
        listenInterfaces = "$address:0", allowMultipleConnectionsPerIp = true, minReconnectSeconds = 1
    )).also { it.start() }

    private fun await(text: String, substring: Boolean = false) {
        rule.waitUntil(15_000) { rule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
}
