package io.github.gamesbyian.chunks

import android.app.Notification
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.test.ComposeTimeoutException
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
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalWatchdogNoticeTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun aRealWriteErrorLeavesOneReadOnlyRetryReceiptForTheExactJob() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Requires the disposable Local watchdog campaign",
            InstrumentationRegistry.getArguments().getString("chunksWatchdogNotice") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(context.packageName,
            android.Manifest.permission.POST_NOTIFICATIONS)
        val manager = context.getSystemService(NotificationManager::class.java)
        val journal = LocalWatchdogStore(context)
        assertTrue(journal.read().isEmpty())
        val device = LocalEngineHolder.get(context)
        assertTrue(device.list().isEmpty())
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.2:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true, minReconnectSeconds = 1)).also { it.start() }
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "watchdog-notice").toFile()
        val seed = File(root, "seed").apply { check(mkdir()) }
        val dest = File(root, "dest").apply { check(mkdir()) }
        val name = "private-watch-fixture"
        val filename = "original.bin"
        val seeded = File(File(seed, name).apply { check(mkdir()) }, filename)
        val bytes = Random(19).nextBytes(8 * 1024 * 1024)
        seeded.writeBytes(bytes)
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(filename), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16_384))
        val title = "Chunks stopped retrying"
        fun notices() = manager.activeNotifications.filter {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
        }
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        fun waitFor(block: () -> Boolean) = rule.waitUntil(40_000) {
            rule.mainClock.advanceTimeBy(1_200)
            block()
        }
        var registered: String? = null
        try {
            seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 256 * 1024))
            val source = (seeder.addStopped(torrent.torrent, seed) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(source.infoHash).outcome)
            waitFor { seeder.status(source.infoHash)?.state == LocalTransferState.SEEDING }
            val added = (device.addStoppedChecked(torrent.torrent, dest,
                listOf(InetSocketAddress("127.0.0.2", seeder.listenPort()))) as LocalAddResult.AddedStopped).status
            registered = added.infoHash
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.${added.infoHash}")
                waitFor {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                action("Watch this transfer for errors")
                action("Notify when retries end after a failure")
                waitFor {
                    journal.read()[added.infoHash]?.let { it.notifyWhenEnded && it.nativeRegistration == added.nativeReviewToken } == true
                }
                assertEquals(LocalCommandOutcome.VERIFIED, device.resume(added.infoHash).outcome)
                scenario.onActivity { LocalEngineService.start(it) }
                device.connectPeer(added.infoHash, InetSocketAddress("127.0.0.2", seeder.listenPort()))
                waitFor { journal.read()[added.infoHash]?.armed == true &&
                    (device.status(added.infoHash)?.doneBytes ?: 0) >= 512 * 1024 }
                assertTrue(notices().isEmpty())

                val folder = File(dest, name)
                assertTrue(folder.deleteRecursively())
                folder.writeText("Existing path is no longer a directory")
                waitFor {
                    device.status(added.infoHash)?.let { it.stopped && it.retryableError } == true &&
                        journal.read()[added.infoHash]?.failingSince != null
                }
                // Represent the already recorded retry limit without racing three real ten-minute cooldowns.
                val watch = requireNotNull(journal.read()[added.infoHash])
                assertTrue(journal.write(mapOf(added.infoHash to watch.copy(attempts = LocalWatchdogPolicy.MAX_ATTEMPTS))))
                try {
                    waitFor { journal.read()[added.infoHash]?.ended == LocalWatchdogPolicy.Ended.GAVE_UP && notices().size == 1 }
                } catch (timeout: ComposeTimeoutException) {
                    val ended = journal.read()[added.infoHash]?.ended?.name ?: "NONE"
                    val foreground = manager.activeNotifications.any { it.id == LocalEngineService.NOTIFICATION_ID }
                    val allowed = manager.areNotificationsEnabled()
                    val channel = manager.getNotificationChannel(LocalEngineService.CHANNEL_ID)?.importance ?: -1
                    instrumentation.sendStatus(0, Bundle().apply {
                        putString("chunks_watchdog_terminal", "ended=$ended service=$foreground allowed=$allowed channel=$channel")
                    })
                    throw timeout
                }
                val ended = requireNotNull(journal.read()[added.infoHash])
                assertEquals(added.nativeReviewToken, ended.nativeRegistration)
                val description = LocalWatchdog.describe(ended)
                waitFor { rule.onAllNodes(hasText(description)).fetchSemanticsNodes().isNotEmpty() }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val expected = description + "\nRetries used · 3 of 3\nNetwork requirement · Online connection\nEnd notice preference · On"
                action("Copy reviewed retry status")
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(ended, journal.read()[added.infoHash])
                assertTrue(device.status(added.infoHash)?.stopped == true)
                val notice = notices().single()
                assertEquals(Notification.VISIBILITY_SECRET, notice.notification.visibility)
                assertEquals("Open Transfers on this device for the reason.",
                    notice.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())
                assertTrue(device.status(added.infoHash)?.stopped == true)
                assertArrayEquals(bytes, seeded.readBytes())
                assertEquals("Existing path is no longer a directory", folder.readText())
                manager.cancel(notice.id)
                waitFor { manager.activeNotifications.none { it.id == LocalEngineService.NOTIFICATION_ID || it.id == notice.id } }
                scenario.onActivity { LocalEngineService.start(it) }
                SystemClock.sleep(3_000)
                assertTrue(notices().isEmpty())
                assertTrue(device.status(added.infoHash)?.stopped == true)
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            notices().forEach { manager.cancel(it.id) }
            journal.write(emptyMap())
            registered?.let(device::removeKeepingData)
            seeder.close()
            root.deleteRecursively()
        }
    }
}
