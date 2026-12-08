package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.hasClickAction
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalUnmeteredHoldTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun meteredWifiHoldsTheSameNativeTransferUntilExplicitStart() {
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
        fun assertFixtureWifi() {
            assertTrue("The default Wi-Fi connection must be the configured emulator fixture",
                Regex("(?:connected to|SSID:) \"?AndroidWifi(?:\"|,|$)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(shell("cmd wifi status")))
        }
        val originalWifi = shell("settings get global wifi_on")
        val originalData = shell("settings get global mobile_data")
        assertTrue(originalWifi in setOf("0", "1") && originalData in setOf("0", "1"))
        val store = LocalTransferConditionStore(context)
        val original = store.read()
        assertTrue(!original.enabled && !LocalEngineHolder.dhtPreferred(context))
        val approved = LocalTransferConditions(requireWifi = true, requireUnmetered = true)
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "unmetered-native-hold").toFile()
        val bytes = ByteArray(32_768) { (it % 233).toByte() }
        val file = folder.resolve("unmetered-hold.bin").apply { writeBytes(bytes) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(file.name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16_384))
        val hash = torrent.infoHashV1
        var registered = false
        try {
            shell("svc data disable")
            shell("cmd wifi set-wifi-enabled enabled")
            shell("cmd wifi connect-network AndroidWifi open")
            shell("cmd netpolicy set metered-network AndroidWifi false")
            rule.waitUntil(45_000) {
                val reading = DeviceTransferConditions.read(context)
                reading.wifi == true && reading.unmetered == true
            }
            assertFixtureWifi()
            val engine = LocalEngineHolder.get(context)
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            val added = engine.addStopped(torrent.torrent, folder) as LocalAddResult.AddedStopped
            registered = true
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
                fun await(label: String) = rule.waitUntil(20_000) {
                    rule.onAllNodes(hasText(label)).fetchSemanticsNodes().isNotEmpty()
                }
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
                action("Require Wi-Fi")
                action("Require an unmetered connection")
                action("Review transfer conditions")
                assertEquals(original, store.read())
                action("Apply transfer conditions")
                await("Current conditions are met.")
                assertEquals(approved, store.read())
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                scenario.onActivity { LocalEngineService.start(it) }
                shell("cmd netpolicy set metered-network AndroidWifi true")
                rule.waitUntil(30_000) {
                    val reading = DeviceTransferConditions.read(context)
                    reading.wifi == true && reading.unmetered == false
                }
                assertFixtureWifi()
                await("Waiting for an unmetered connection.")
                rule.waitUntil(30_000) { engine.status(hash)?.stopped == true }
                assertEquals(LocalCommandOutcome.REFUSED, engine.resume(hash).outcome)
                assertEquals(added.status.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
                assertEquals(listOf(hash), engine.completeIdentityInventory())
                assertArrayEquals(bytes, file.readBytes())
                shell("cmd netpolicy set metered-network AndroidWifi false")
                rule.waitUntil(30_000) {
                    val reading = DeviceTransferConditions.read(context)
                    reading.wifi == true && reading.unmetered == true
                }
                assertFixtureWifi()
                await("Current conditions are met.")
                assertTrue(engine.status(hash)?.stopped == true)
                assertEquals(approved, store.read())
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                assertArrayEquals(bytes, file.readBytes())
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            shell("cmd netpolicy set metered-network AndroidWifi undefined")
            shell("svc data " + if (originalData == "1") "enable" else "disable")
            shell("svc wifi " + if (originalWifi == "1") "enable" else "disable")
            if (registered) assertTrue(requireNotNull(LocalEngineHolder.current()).removeKeepingData(hash))
            val now = store.read()
            if (now != original) assertTrue(store.save(now, original))
            assertTrue(folder.deleteRecursively())
        }
    }
}
