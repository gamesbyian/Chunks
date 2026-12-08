package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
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
class InstalledLocalMediaComparisonTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun comparesTheExactTwoFilesInOneNativeSeedingJobAndRevokesTheCopy() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-media-comparison").toFile()
        val folder = root.resolve("Comparison collection").apply { check(mkdir()) }
        val names = listOf("tracks.mkv", "tracks.mp4")
        val contents = names.associateWith { name -> instrumentation.context.assets.open(name).use { it.readBytes() } }
        contents.forEach { (name, bytes) -> folder.resolve(name).writeBytes(bytes) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val metainfo = TorrentBuilder().path(folder).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
                .generate().entry().bencode()
            val added = engine.addStopped(metainfo, root) as LocalAddResult.AddedStopped
            val hash = added.status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
            val nativeRows = requireNotNull(engine.files(hash))
            assertEquals(2, nativeRows.size)
            val paths = names.map { name -> nativeRows.single { it.path.substringAfterLast('/') == name }.path }
            val authority = mutableStateOf(true)
            val port = EngineLocalDetailsPort(engine)
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(hash, current = authority.value, stale = false,
                            copyOwner = DetailCopyOwner(hash to added.status.nativeReviewToken) { authority.value },
                            engine = { port })
                    }
                }
            }
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.DETAILS_LOCAL_FILES))
            press("Compare two media files")
            paths.forEach { press("Add to comparison · $it") }
            press("Read both file headers")
            val target = hasText("Local media comparison", substring = true)
            rule.waitUntil(20_000) { rule.onAllNodes(target).fetchSemanticsNodes().size == 1 }
            val displayed = rule.onNode(target).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            val sections = displayed.split("\n\n")
            assertEquals("Local media comparison", sections[0])
            assertEquals(3, sections.size)
            assertEquals(paths, sections.drop(1).map { it.lineSequence().first() })
            assertTrue("Container · Matroska" in sections[1].lines() && "H.264 320×180" in sections[1])
            assertTrue("Container · MP4" in sections[2].lines() && "H.264 640×360" in sections[2])
            names.forEachIndexed { index, name ->
                assertTrue("File length · ${contents.getValue(name).size} bytes" in sections[index + 1].lines())
            }
            rule.waitUntil(15_000) {
                if (!rule.activity.hasWindowFocus() && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                rule.activity.hasWindowFocus()
            }
            press("Copy media comparison")
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == displayed }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            rule.runOnIdle { authority.value = false }
            rule.waitUntil(12_000) { rule.onAllNodes(hasText("Copy media comparison")).fetchSemanticsNodes().isEmpty() }
            assertEquals(displayed, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
            assertEquals(added.status.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
            contents.forEach { (name, bytes) -> assertArrayEquals(bytes, folder.resolve(name).readBytes()) }
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
