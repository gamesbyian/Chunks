package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.os.StatFs
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.gamesbyian.chunks.model.LocalFolderInventoryProbe
import java.nio.file.Files
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledDeviceStorageReadingTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun localOptionsCopiesTheDeviceAndFolderReadingsWithinTheirVisibleScope() {
        val activity = rule.activity
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val context = activity.applicationContext
        val folder = requireNotNull(LocalDownloadPlaces.measuredRoot(context))
        val fixture = Files.createTempDirectory(folder.toPath(), "storage-report-fixture").toFile()
        val bytes = ByteArray(32_769) { (it % 251).toByte() }
        val file = fixture.resolve("private storage example.bin").apply { writeBytes(bytes) }
        val capStore = LocalCapPreferenceStore(context)
        val previous = capStore.get(folder)
        val cap = 1024L * 1024 * 1024
        try {
            val logical = LocalFolderInventoryProbe.measure(folder)
            val logicalBytes = requireNotNull(logical.logicalBytes)
            assertTrue(logical.complete && logicalBytes >= bytes.size)
            assertTrue(capStore.set(folder, cap))
            val reportNode = hasText("Local device storage readings", substring = true)
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
            fun review(): String {
                press("Review exact storage readings")
                val measured = hasText("Chunks download-folder logical bytes · $logicalBytes bytes", substring = true)
                rule.waitUntil(12_000) { rule.onAllNodes(measured).fetchSemanticsNodes().size == 1 }
                return rule.onNode(reportNode).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            }
            fun verifyCopy(expected: String) {
                rule.waitUntil(15_000) {
                    if (!activity.hasWindowFocus() && listOf(
                            "Pixel Launcher isn't responding", "Messages isn't responding"
                        ).any { device.findObject(By.text(it)) != null }) {
                        device.findObject(By.text("Wait"))?.click()
                    }
                    activity.hasWindowFocus()
                }
                press("Copy exact storage readings")
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            }

            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
            press("Check local device storage")
            val simple = review()
            val independent = StatFs(context.filesDir.path)
            assertTrue("Device app volume capacity · ${independent.totalBytes} bytes" in simple.lines())
            val free = simple.lineSequence().single { it.startsWith("Device app volume available · ") }
                .removePrefix("Device app volume available · ").removeSuffix(" bytes").toLong()
            assertTrue(abs(free - independent.availableBytes) <= 64L * 1024 * 1024)
            assertTrue("Counted regular files · ${logical.regularFiles}" in simple.lines())
            assertTrue("Current download-folder advisory limit · $cap bytes" in simple.lines())
            assertTrue("Logical headroom within the advisory limit · ${cap - logicalBytes} bytes" in simple.lines())
            assertTrue("block survey" !in simple && "allocation" !in simple)
            assertTrue(folder.path !in simple && file.name !in simple)
            verifyCopy(simple)

            press("Advanced local device storage")
            rule.waitUntil(12_000) { rule.onAllNodes(reportNode).fetchSemanticsNodes().isEmpty() }
            val allocation = LocalAllocatedFolderProbe.measure(folder)
            val advanced = review()
            if (allocation.complete && allocation.allocatedBytes != null) {
                assertTrue("Observed Chunks download-folder allocation · ${allocation.allocatedBytes} bytes" in advanced.lines())
                assertTrue("Unique files in the block survey · ${allocation.uniqueInodes}" in advanced.lines())
            } else assertTrue("Complete Chunks download-folder block survey unavailable" in advanced.lines())
            verifyCopy(advanced)
            press("Refresh local space")
            rule.waitUntil(12_000) { rule.onAllNodes(reportNode).fetchSemanticsNodes().isEmpty() }
            assertEquals(cap, capStore.get(folder))
            assertArrayEquals(bytes, file.readBytes())
        } finally {
            assertTrue(capStore.set(folder, previous))
            assertTrue(fixture.deleteRecursively())
        }
    }
}
