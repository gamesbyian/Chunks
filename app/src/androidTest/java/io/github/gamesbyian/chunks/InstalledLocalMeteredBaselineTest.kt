package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalMeteredBaselineTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun copyReportsOnlyTheExactMeteredNativePayloadAndSample() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksMeteredBaseline") == "authorized" &&
            Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val activity = rule.activity
        val store = LocalDataBudgetStore(context)
        val original = store.read()
        val configured = LocalDataBudgetPolicy.Settings(enabled = true, meteredOnly = true)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "installed-metered-baseline").toFile()
        val seed = File(root, "seed").apply { check(mkdir()) }
        val copies = File(root, "copies").apply { check(mkdir()) }
        val sender = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true))
        val receiver = LocalEngineHolder.get(context)
        val hashes = mutableListOf<String>()

        fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

        fun prepare(tag: Int): Pair<String, ByteArray> {
            val name = "metered-epoch-$tag.bin"
            val bytes = ByteArray(384 * 1024) { ((it + tag) % 239).toByte() }
            File(seed, name).writeBytes(bytes)
            val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                emptyList(), private = true, pieceLength = 16_384))
            val hash = torrent.infoHashV1
            assertTrue(sender.addStopped(torrent.torrent, seed) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, sender.resume(hash).outcome)
            rule.waitUntil(25_000) { sender.status(hash)?.state == LocalTransferState.SEEDING }
            assertTrue(receiver.addStopped(torrent.torrent, copies) is LocalAddResult.AddedStopped)
            hashes += hash
            assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
            return name to bytes
        }

        fun counter(hash: String): Long = requireNotNull(receiver.status(hash)).let {
            it.payloadDownloadedBytes + it.payloadUploadedBytes
        }

        val network = "AndroidWifi"

        try {
            shell("cmd wifi set-wifi-enabled enabled")
            shell("cmd wifi connect-network $network open")
            rule.waitUntil(25_000) {
                val manager = context.getSystemService(android.net.ConnectivityManager::class.java)
                manager.getNetworkCapabilities(manager.activeNetwork)
                    ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            shell("cmd netpolicy set metered-network $network false")
            rule.waitUntil(20_000) { LocalDataBudget.metered(context) == false }
            assertTrue(store.setSettings(configured))
            sender.start()
            val first = prepare(1)
            val second = prepare(2)
            val (firstHash, secondHash) = hashes
            val peer = InetSocketAddress("127.0.0.1", sender.listenPort())
            assertTrue(peer.port > 0)
            rule.runOnUiThread { LocalEngineService.start(activity) }
            rule.waitUntil(25_000) {
                val usage = store.read().usage
                usage != null && usage.counters.keys == hashes.toSet() && usage.counters.values.all { it == 0L }
            }

            rule.waitUntil(30_000) {
                receiver.connectPeer(firstHash, peer)
                receiver.status(firstHash)?.state == LocalTransferState.SEEDING && counter(firstHash) >= first.second.size
            }
            assertArrayEquals(first.second, File(copies, first.first).readBytes())
            val alreadyObserved = counter(firstHash)
            rule.waitUntil(18_000) { store.read().usage?.counters?.get(firstHash) == alreadyObserved }
            assertEquals(0L, store.read().usage?.usedBytes)
            assertEquals(0L, counter(secondHash))

            shell("cmd netpolicy set metered-network $network true")
            rule.waitUntil(20_000) { LocalDataBudget.metered(context) == true }
            rule.waitUntil(30_000) {
                receiver.connectPeer(secondHash, peer)
                receiver.status(secondHash)?.state == LocalTransferState.SEEDING && counter(secondHash) >= second.second.size
            }
            val newlyObserved = counter(secondHash)
            rule.waitUntil(20_000) { store.read().usage?.counters?.get(secondHash) == newlyObserved }
            val readBack = store.read()
            assertEquals(alreadyObserved, readBack.usage?.counters?.get(firstHash))
            assertEquals(newlyObserved, readBack.usage?.usedBytes)
            assertTrue(readBack.marks.isEmpty())
            assertArrayEquals(second.second, File(copies, second.first).readBytes())
            assertArrayEquals(first.second, File(seed, first.first).readBytes())
            assertArrayEquals(second.second, File(seed, second.first).readBytes())
            fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
            action("Review exact data usage")
            val displayed = rule.onNode(hasText("Local monthly data usage", substring = true))
                .fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue("Recorded payload · $newlyObserved bytes" in displayed.lines())
            assertTrue(displayed.lines().any { it.startsWith("Last reading · ") })
            assertTrue(hashes.none(displayed::contains))
            action("Copy recorded data usage")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == displayed }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            assertEquals(newlyObserved, store.read().usage?.usedBytes)
            assertTrue(hashes.all { receiver.status(it)?.state == LocalTransferState.SEEDING })
            LazyComposeActions.activateOnce(rule, hasTestTag("chunks.options.data_budget"))
            rule.waitUntil(12_000) { !store.read().settings.enabled }
            rule.waitUntil(12_000) {
                rule.onAllNodes(hasText("Copy recorded data usage")).fetchSemanticsNodes().isEmpty()
            }

        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            shell("cmd netpolicy set metered-network $network undefined")
            store.setSettings(original.settings)
            hashes.forEach { receiver.removeKeepingData(it) }
            sender.close()
            root.deleteRecursively()
        }
    }
}
