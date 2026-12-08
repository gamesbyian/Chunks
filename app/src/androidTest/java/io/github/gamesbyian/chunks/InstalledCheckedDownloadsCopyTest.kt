package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication
import java.security.MessageDigest
import java.util.UUID
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledCheckedDownloadsCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun checkedReceiptCopiesRecordedFactsAndSeparatelyReportsChangedBytes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val resolver = context.contentResolver
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val device = UiDevice.getInstance(instrumentation)
        val data = ByteArray(1025) { (it % 229).toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val saved = OwnedMediaStoreDocumentPublication.publish(context, "receipt-" + UUID.randomUUID() + ".txt",
            "text/plain", data)
        val planned = listOf("Downloads export receipt", "Operation ID: ${saved.operationId}",
            "Recorded name: ${saved.publishedName}", "Recorded size: 1025 bytes", "Recorded SHA-256: $digest")
            .joinToString("\n")
        val verified = "The published Downloads file matches the verified bytes."
        val changed = "The current Downloads file could not be confirmed."
        val originalClipboard = "Unrelated clipboard fixture"
        fun click(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        fun await(text: String) = rule.waitUntil(20_000) {
            rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
        }
        fun clip(scenario: ActivityScenario<MainActivity>): String? {
            var observed: String? = null
            scenario.onActivity { if (it.hasWindowFocus()) observed = clipboard.primaryClip?.getItemAt(0)?.text?.toString() }
            return observed
        }

        try {
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                click("Downloads & storage")
                click("Review Downloads export receipts")
                rule.onNode(hasText("Copy checked export receipt")).assertDoesNotExist()
                var recovered = false
                rule.waitUntil(15_000) {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                    focused
                }
                scenario.onActivity { clipboard.setPrimaryClip(InformationClipboard.plainTextClip(originalClipboard, true)) }
                rule.waitUntil(6_000) { clip(scenario) == originalClipboard }
                click("Check export ${saved.publishedName}")
                await(verified)
                await(planned)
                rule.waitUntil(6_000) { clip(scenario) == originalClipboard }
                click("Copy checked export receipt")
                val accepted = planned + "\nCurrent check: " + verified
                rule.waitUntil(10_000) { clip(scenario) == accepted }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertArrayEquals(data, resolver.openInputStream(saved.uri)?.use { it.readBytes() })

                val altered = data.copyOf().apply { this[0] = 42 }
                requireNotNull(resolver.openOutputStream(saved.uri, "wt")).use { it.write(altered) }
                click("Check export ${saved.publishedName}")
                await(changed)
                rule.waitUntil(6_000) { clip(scenario) == accepted }
                click("Copy checked export receipt")
                val refused = planned + "\nCurrent check: " + changed
                rule.waitUntil(10_000) { clip(scenario) == refused }
                assertArrayEquals(altered, resolver.openInputStream(saved.uri)?.use { it.readBytes() })
                click("Hide Downloads export receipts")
                rule.onNode(hasText("Copy checked export receipt")).assertDoesNotExist()
                rule.waitUntil(6_000) { clip(scenario) == refused }
                assertNull(LocalEngineHolder.current())
            }
        } finally {
            resolver.delete(saved.uri, null, null)
        }
    }
}
