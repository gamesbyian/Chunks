package io.github.gamesbyian.chunks

import android.content.ClipData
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
import io.github.gamesbyian.chunks.engine.ForeignPartialAddPlan
import io.github.gamesbyian.chunks.engine.LocalAddResult
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class InstalledForeignPartialScanCopyTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun copiesRealScanResultsBeforeAddAndFromTheStoppedNativeJob() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val device = UiDevice.getInstance(instrumentation)
        // Stopped review adds a restriction outside approved Places. Compare like-for-like.
        val root = Files.createTempDirectory(context.filesDir.toPath(), "private-partial-root").toFile()
        val declared = root.resolve("Épisode  7.bin")
        val partial = root.resolve(declared.name + ".!qB")
        val auxiliary = root.resolve(declared.name + ".aria2")
        val bytes = ByteArray(32_768) { (it % 233).toByte() }
        val fragment = bytes.copyOf(16_384)
        val control = byteArrayOf(3, 1, 4)
        declared.writeBytes(bytes)
        val source = TorrentBuilder().path(declared).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        assertTrue(declared.delete())
        partial.writeBytes(fragment)
        auxiliary.writeBytes(control)
        val offer = requireNotNull(ForeignPartialAddPlan.offer(source, root))
        val engine = LocalEngineHolder.get(context)
        assertEquals(emptyList<String>(), engine.completeIdentityInventory())
        val registered = mutableStateOf<String?>(null)
        val authorized = mutableStateOf(true)
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        val reportNode = hasText("Partial file scan", substring = true)
        fun actualCopy(): String {
            rule.waitUntil(15_000) { rule.onAllNodes(hasText("Review partial file details")).fetchSemanticsNodes().size == 1 }
            press("Review partial file details")
            val report = rule.onNode(reportNode).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertTrue("Found · ${partial.name} · ${fragment.size} bytes" in report.lines())
            assertTrue("Torrent path · ${declared.name}" in report.lines())
            assertTrue("1 control or fragment file is not supported" in report)
            assertFalse(root.absolutePath in report)
            rule.waitUntil(15_000) {
                if (!rule.activity.hasWindowFocus() && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                rule.activity.hasWindowFocus()
            }
            rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "Empty scan witness")) }
            assertEquals("Empty scan witness", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            press("Copy partial file details")
            rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == report }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            return report
        }
        try {
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        val hash = registered.value
                        if (hash == null) ForeignPartialRecoveryPanel(offer, false, true) {
                            error("Copy must not opt into recovery")
                        } else LocalForeignPartialStartRecovery(hash, if (authorized.value)
                            DetailCopyOwner(hash) { authorized.value && registered.value == hash } else null)
                    }
                }
            }
            val addReport = actualCopy()
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            val job = engine.addStopped(source, root) as LocalAddResult.AddedStopped
            rule.runOnIdle { registered.value = job.status.infoHash }
            rule.waitUntil(15_000) {
                rule.onAllNodes(hasTestTag(ChunksSemantics.DETAILS_FOREIGN_PARTIAL)).fetchSemanticsNodes().size == 1
            }
            assertEquals(addReport, actualCopy())
            rule.runOnIdle { authorized.value = false }
            rule.waitUntil(15_000) { rule.onAllNodes(hasText("Copy partial file details")).fetchSemanticsNodes().isEmpty() }
            assertEquals(addReport, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(engine.status(job.status.infoHash)?.stopped == true)
            assertEquals(job.status.nativeReviewToken, engine.status(job.status.infoHash)?.nativeReviewToken)
            assertFalse(declared.exists())
            assertArrayEquals(fragment, partial.readBytes())
            assertArrayEquals(control, auxiliary.readBytes())
        } finally {
            registered.value?.let(engine::removeKeepingData)
            root.deleteRecursively()
        }
    }
}
