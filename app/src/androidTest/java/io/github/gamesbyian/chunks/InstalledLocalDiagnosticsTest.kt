package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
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
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.exports.OwnedDiagnosticExportProvider
import io.github.gamesbyian.chunks.model.UnifiedTransferQuery
import io.github.gamesbyian.chunks.model.Units
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Canonical installed Details driven by exact payload traffic between two real native engines. */
@RunWith(AndroidJUnit4::class)
class InstalledLocalDiagnosticsTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun currentTrafficAndRedactedChangeExportMatchIndependentlyVerifiedPeerBytes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Runs only with the disposable installed diagnostics campaign",
            InstrumentationRegistry.getArguments().getString("chunksLocalDiagnostics") == "authorized" &&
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
        val exportFolder = OwnedDiagnosticExportProvider.folder(context)
        val originalExports = exportFolder.list()?.toSet().orEmpty()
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
            assertTrue(settings.save(UnifiedTransferQuery()))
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
                activate("Chart cumulative payload traffic")
                waitFor { visible("Downloaded 0 B (0 bytes)") && visible("No change seen since") }
                assertEquals(0L, leecher.status(exact)?.payloadDownloadedBytes)
                assertEquals(originalExports, exportFolder.list()?.toSet().orEmpty())
                leecher.resume(exact)
                waitFor { leecher.status(exact)?.doneBytes == payload.size.toLong() }
                assertArrayEquals(payload, File(downloadRoot, name).readBytes())
                assertArrayEquals(payload, original.readBytes())
                // Native traffic totals have their own sampling cadence and may include repeat payload.
                // Corroborate the exact values the app shows separately from the independently read file.
                waitFor {
                    val downloaded = leecher.status(exact)?.payloadDownloadedBytes ?: 0
                    downloaded >= 16_384 && (seeder.status(exact)?.payloadUploadedBytes ?: 0) >= 16_384 &&
                        visible("Downloaded ${Units.bytes(downloaded)} ($downloaded bytes)") && visible("Completed.")
                }
                activate("Review change report…")
                val reportNode = hasText("Changes seen by Chunks", substring = true)
                waitFor { rule.onAllNodes(reportNode).fetchSemanticsNodes().size == 1 }
                val expected = requireNotNull(rule.onNode(reportNode).fetchSemanticsNode().config
                    .getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text)
                assertTrue(expected.contains(" UTC") && expected.contains(" · Completed"))
                assertFalse(expected.contains(name) || expected.contains(exact) || expected.contains(root.path))
                assertEquals(originalExports, exportFolder.list()?.toSet().orEmpty())
                val device = UiDevice.getInstance(instrumentation)
                var recovered = false
                waitFor {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                activate("Copy change report")
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                waitFor { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                device.wait(Until.gone(By.res("com.android.systemui", "clipboard_overlay")), 8_000L)
                activate("Share change report")
                var result: File? = null
                waitFor {
                    result = exportFolder.listFiles().orEmpty().singleOrNull {
                        it.name !in originalExports && it.name.startsWith("transfer-changes-") && it.extension == "txt"
                    }?.takeIf { it.length() > 0 }
                    var focused = true
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    result != null && !focused
                }
                val export = requireNotNull(result)
                val uri = Uri.Builder().scheme("content").authority(OwnedDiagnosticExportProvider.authority(context))
                    .appendPath(export.name).build()
                assertArrayEquals(expected.toByteArray(), context.contentResolver.openInputStream(uri)?.use { it.readBytes() })
                try {
                    context.contentResolver.openOutputStream(uri, "w")?.close()
                    fail("The diagnostic export accepted a write")
                } catch (_: SecurityException) { }
                assertEquals(expected, export.readText())
            }
        } finally {
            settings.save(originalView)
            leecher.removeKeepingData(exact)
            seeder.close()
            root.deleteRecursively()
        }
    }
}
