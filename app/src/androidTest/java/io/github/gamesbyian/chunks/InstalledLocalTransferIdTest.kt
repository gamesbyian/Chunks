package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.engine.LocalAddResult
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
class InstalledLocalTransferIdTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun canonicalDetailsLabelsPureV2LocatorAndCopiesItsSeparateFullDigest() {
        val activity = rule.activity
        val context = activity.applicationContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val engine = LocalEngineHolder.get(context)
        val before = requireNotNull(engine.completeIdentityInventory()).toSet()
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "local-transfer-id").toFile()
        val bytes = ByteArray(32_769) { (it % 251).toByte() }
        val source = root.resolve("Local v2 identifier 雪.bin").apply { writeBytes(bytes) }
        val definition = TorrentBuilder().path(source).pieceSize(16_384).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val identity = TorrentMetainfoReader.inspectV2(definition).identity
        val digest = requireNotNull(identity.v2)
        val localId = identity.legacyLocator()
        assertEquals(40, localId.length)
        assertEquals(64, digest.length)
        assertTrue(localId !in before)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        try {
            val registered = engine.addStoppedChecked(definition, root, identity) as LocalAddResult.AddedStopped
            assertEquals(localId, registered.status.infoHash)
            assertTrue(registered.status.stopped)
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            fun await(label: String) = rule.waitUntil(25_000) { rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
            fun foreground(): Boolean {
                if (!activity.hasWindowFocus() && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                return activity.hasWindowFocus()
            }
            fun assertClipboard(expected: String) {
                rule.waitUntil(12_000) {
                    foreground() && clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
            assertEquals(before + localId, engine.completeIdentityInventory()?.toSet())
            val exactLocalRow = hasTestTag(
                "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value}.$localId") and
                hasContentDescription(" on On this device", substring = true)
            val showAll = hasText("Show all transfers") and hasClickAction()
            var revealedAll = false
            rule.waitUntil(45_000) {
                if (!revealedAll && rule.onAllNodes(showAll).fetchSemanticsNodes().size == 1) {
                    LazyComposeActions.activateOnce(rule, showAll)
                    revealedAll = true
                }
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(exactLocalRow)
                    rule.onAllNodes(exactLocalRow).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, exactLocalRow)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            await("Local transfer ID: $localId")
            rule.onNode(hasText("Exact infohash: $localId")).assertDoesNotExist()
            rule.waitUntil(15_000) { foreground() }
            press("Copy transfer information")
            rule.onNodeWithText("Copy Local transfer ID").performClick()
            assertClipboard(localId)
            press("Check full infohashes")
            await("v2 infohash · $digest")
            rule.onNode(hasText("Copy v1 infohash")).assertDoesNotExist()
            rule.waitUntil(15_000) { foreground() }
            rule.onNodeWithText("Copy v2 infohash").performScrollTo().performClick()
            assertClipboard(digest)
            assertEquals(before + localId, engine.completeIdentityInventory()?.toSet())
            assertEquals(registered.status.nativeReviewToken, engine.status(localId)?.nativeReviewToken)
            assertTrue(engine.status(localId)?.stopped == true)
            assertArrayEquals(bytes, source.readBytes())
        } finally {
            engine.removeKeepingData(localId)
            root.deleteRecursively()
        }
    }
}
