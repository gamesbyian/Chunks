package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Canonical installed Details driven by exact payload traffic between two real native engines. */
@RunWith(AndroidJUnit4::class)
class InstalledLocalPayloadTrafficTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun payloadCountersMatchBothNativePeersAndCopyOnlyExactObservedValues() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Runs only with the disposable Local observations campaign",
            InstrumentationRegistry.getArguments().getString("chunksLocalObservations") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val leecher = LocalEngineHolder.get(context)
        assertTrue(leecher.list().isEmpty())
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-local-diagnostics").toFile()
        val seedRoot = File(root, "seed").apply { check(mkdir()) }
        val downloadRoot = File(root, "downloads").apply { check(mkdir()) }
        val name = "private-synthetic-report-fixture.bin"
        val payload = ByteArray(256 * 1024) { (it % 223).toByte() }
        val original = File(seedRoot, name).apply { writeBytes(payload) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), payload.size.toLong()) { payload.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16_384))
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, rateLimitLocalPeers = true))
        val settings = CombinedViewPreferences(context)
        val originalView = settings.load()
        val exact = torrent.infoHashV1

        fun waitFor(condition: () -> Boolean) = rule.waitUntil(30_000) {
            rule.mainClock.advanceTimeBy(1_200)
            condition()
        }
        fun visible(text: String) = rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
        fun activate(label: String) {
            val action = hasText(label) and hasClickAction()
            waitFor { rule.onAllNodes(action and isEnabled()).fetchSemanticsNodes().size == 1 }
            LazyComposeActions.activateOnce(rule, action)
        }

        try {
            settings.save(UnifiedTransferQuery())
            assertEquals(UnifiedTransferQuery(), settings.load())
            seeder.start()
            seeder.setRateLimits(LocalRateLimits(uploadBytesPerSecond = 64 * 1024))
            assertTrue(seeder.addStoppedChecked(torrent.torrent, seedRoot) is LocalAddResult.AddedStopped)
            seeder.resume(exact)
            waitFor { seeder.status(exact)?.state == LocalTransferState.SEEDING && seeder.listenPort() > 0 }
            assertTrue(leecher.addStoppedChecked(torrent.torrent, downloadRoot,
                listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) is LocalAddResult.AddedStopped)
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$exact")
                waitFor {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                DetailsActions.section(rule, DetailsSection.SPEED)
                assertFalse(visible("Downloaded 0 B (0 bytes)"))
                activate("Chart cumulative payload traffic")
                waitFor { visible("Downloaded 0 B (0 bytes)") }
                assertEquals(0L, leecher.status(exact)?.payloadDownloadedBytes)
                leecher.resume(exact)
                waitFor { leecher.status(exact)?.doneBytes == payload.size.toLong() }
                assertArrayEquals(payload, File(downloadRoot, name).readBytes())
                assertArrayEquals(payload, original.readBytes())
                // Native traffic totals have their own sampling cadence and may include repeat payload.
                // Corroborate the exact values the app shows separately from the independently read file.
                waitFor {
                    val downloaded = leecher.status(exact)?.payloadDownloadedBytes ?: 0
                    downloaded >= 16_384 && (seeder.status(exact)?.payloadUploadedBytes ?: 0) >= 16_384 &&
                        visible("Downloaded ${Units.bytes(downloaded)} ($downloaded bytes)")
                }

                // Pause the only other peer after corroborating both native counters.
                // Copy returns the displayed sample, so compare to the same bounded native read.
                assertEquals(LocalCommandOutcome.VERIFIED, seeder.pause(exact).outcome)
                var displayedCounters: Pair<String, String>? = null
                waitFor {
                    val actual = leecher.status(exact) ?: return@waitFor false
                    val down = actual.payloadDownloadedBytes
                    val up = actual.payloadUploadedBytes
                    val download = "Downloaded ${Units.bytes(down)} ($down bytes)"
                    val upload = "Uploaded ${Units.bytes(up)} ($up bytes)"
                    if (down < 16_384 || !visible(download) || !visible(upload)) return@waitFor false
                    displayedCounters = download to upload
                    true
                }
                val (download, upload) = requireNotNull(displayedCounters)
                val device = UiDevice.getInstance(instrumentation)
                var recovered = false
                fun hasFocus(): Boolean {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    return focused
                }
                waitFor { hasFocus() }
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val sentinel = "Unrelated payload report clipboard value"
                clipboard.setPrimaryClip(InformationClipboard.plainTextClip(sentinel, sensitive = true))
                waitFor { hasFocus() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == sentinel }
                activate("Copy payload counters")
                try {
                    waitFor {
                        val lines = clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.lines().orEmpty()
                        lines.size == 3 && lines[0].startsWith("Observed ") &&
                            lines[1] == download && lines[2] == upload
                    }
                } catch (failure: ComposeTimeoutException) {
                    val clip = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                    val lines = clip?.lines().orEmpty()
                    Log.i("ChunksPayloadWitness", "CHUNKS_SAFE_DIAG payload-copy " +
                        "hasClip=${clip != null} sentinel=${clip == sentinel} " +
                        "downloadMatches=${lines.getOrNull(1) == download} uploadMatches=${lines.getOrNull(2) == upload}")
                    throw failure
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                val copied = requireNotNull(clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertFalse(copied.contains(name) || copied.contains(exact) || copied.contains(root.path))
                activate("Close payload traffic chart")
                waitFor { !visible("Copy payload counters") }
                DetailsActions.dashboard(rule)
                waitFor { visible("100%") }
            }
        } finally {
            settings.save(originalView)
            leecher.removeKeepingData(exact)
            seeder.close()
            root.deleteRecursively()
        }
    }
}
