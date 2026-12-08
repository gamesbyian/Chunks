package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledLocalAvcProfileTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun exactAvcDetailsAndSensitiveCopyFollowEachVerifiedSeedingFile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-avc-profile").toFile()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val formats = listOf("tracks.mkv" to 11, "tracks.mp4" to 22)
            val files = formats.map { (name, level) ->
                val bytes = instrumentation.context.assets.open(name).use { it.readBytes() }
                val source = root.resolve(name).apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(source).pieceSize(16_384).generate().entry().bencode()
                val added = engine.addStopped(definition, root) as LocalAddResult.AddedStopped
                val hash = added.status.infoHash
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                Triple(hash, level, source to bytes)
            }
            val selected = mutableStateOf(files.first().first)
            val port = EngineLocalDetailsPort(engine)
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        val hash = selected.value
                        key(hash) {
                            LocalDetailsOperations(hash, current = true, stale = false,
                                copyOwner = DetailCopyOwner(hash) { hash == selected.value }, engine = { port })
                        }
                    }
                }
            }
            val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            fun copyDisplayedReport() {
                rule.waitUntil(12_000) {
                    if (!rule.activity.hasWindowFocus() && listOf(
                            "Pixel Launcher isn't responding", "Messages isn't responding"
                        ).any { device.findObject(By.text(it)) != null }) {
                        device.findObject(By.text("Wait"))?.click()
                    }
                    rule.activity.hasWindowFocus()
                }
                press("Copy displayed media details")
            }
            val avc = hasText("AVC profile indication", substring = true)
            val showTracks = hasClickAction() and hasText("Show ", substring = true) and hasText(" tracks", substring = true)
            for ((hash, level, witness) in files) {
                rule.runOnIdle { selected.value = hash }
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.DETAILS_LOCAL_FILES))
                press("Inspect media")
                rule.waitUntil(15_000) { rule.onAllNodes(showTracks).fetchSemanticsNodes().size == 1 }
                assertTrue(rule.onAllNodes(avc).fetchSemanticsNodes().isEmpty())
                LazyComposeActions.activateOnce(rule, showTracks)
                val expected = "AVC profile indication 244 (High 4:4:4 Predictive) · Compatibility 0x00 · Level indication $level"
                val shown = avc and hasText(expected, substring = true)
                rule.waitUntil(15_000) { rule.onAllNodes(shown).fetchSemanticsNodes().size == 1 }
                assertEquals(1, rule.onAllNodes(avc).fetchSemanticsNodes().size)
                copyDisplayedReport()
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.contains(expected) == true }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                press("Hide tracks")
                copyDisplayedReport()
                rule.waitUntil(12_000) {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.let { "AVC profile indication" !in it } == true
                }
                assertArrayEquals(witness.second, witness.first.readBytes())
                assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
            }
            assertEquals(files.map { it.first }.toSet(), engine.completeIdentityInventory()?.toSet())
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
