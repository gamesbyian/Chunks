package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledVerifiedInfohashCopyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun pureV2AndHybridOnlyCopyTheirExactFullDigests() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "verified-infohash-copy").toFile()
        val state = root.resolve("state").apply { check(mkdir()) }
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state))
        try {
            engine.start()
            val registrations = listOf(false, true).map { hybrid ->
                val kind = if (hybrid) "hybrid" else "pure-v2"
                val folder = root.resolve(kind).apply { check(mkdir()) }
                val bytes = ByteArray(32_769) { (it % 251).toByte() }
                val source = folder.resolve("$kind.bin").apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(source).pieceSize(16_384).apply {
                    if (!hybrid) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val checked = TorrentMetainfoReader.inspectV2(definition).identity
                val added = engine.addStoppedChecked(definition, folder, checked) as LocalAddResult.AddedStopped
                assertTrue(added.status.stopped)
                Triple(added.status, checked, source to bytes)
            }
            val active = mutableStateOf(registrations.first())
            val provider = EngineLocalDetailsPort(engine)
            rule.setContent {
                val value = active.value.first
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        LocalDetailsOperations(value.infoHash, current = true, stale = false,
                            copyOwner = DetailCopyOwner(value.infoHash to value.nativeReviewToken) { active.value.first === value },
                            engine = { provider })
                    }
                }
            }
            fun action(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            fun copy(version: String, expected: String) {
                rule.onNode(hasText("$version infohash · $expected")).assertExists()
                action("Copy $version infohash")
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }
            action("Check full infohashes")
            val pure = registrations.first()
            val hybrid = registrations.last()
            val pureV2 = requireNotNull(pure.second.v2)
            assertEquals(64, pureV2.length)
            assertEquals(pureV2.take(40), pure.first.infoHash)
            rule.waitUntil(12_000) { rule.onAllNodes(hasText("Copy v2 infohash")).fetchSemanticsNodes().size == 1 }
            rule.onNode(hasText("Copy v1 infohash")).assertDoesNotExist()
            copy("v2", pureV2)
            rule.runOnIdle { active.value = hybrid }
            rule.onNode(hasText("Copy v2 infohash")).assertDoesNotExist()
            action("Check full infohashes")
            rule.waitUntil(12_000) { rule.onAllNodes(hasText("Copy v1 infohash")).fetchSemanticsNodes().size == 1 }
            copy("v1", requireNotNull(hybrid.second.v1))
            copy("v2", requireNotNull(hybrid.second.v2))
            assertEquals(registrations.map { it.first.infoHash }.toSet(), engine.completeIdentityInventory()?.toSet())
            registrations.forEach { (status, _, payload) ->
                assertEquals(status.nativeReviewToken, engine.status(status.infoHash)?.nativeReviewToken)
                assertTrue(engine.status(status.infoHash)?.stopped == true)
                assertArrayEquals(payload.second, payload.first.readBytes())
            }
        } finally {
            engine.close()
            root.deleteRecursively()
        }
    }
}
