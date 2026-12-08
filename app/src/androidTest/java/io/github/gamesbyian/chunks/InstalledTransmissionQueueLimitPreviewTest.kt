package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.rpc.ClientQueueEditor
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledTransmissionQueueLimitPreviewTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun reviewsTheExactWaitingDownloadBeforeApplyingOneNativeLimit() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksTransmissionSlotReview") == "authorized")
        val client = TransmissionClient(RemoteCredentials("http://127.0.0.1:19131/transmission/rpc", "chunks", "chunkspass"))
        val device = UiDevice.getInstance(instrumentation)
        rule.setContent {
            ChunksTheme {
                val editor = remember(client) { ClientQueueEditor(client) }
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeQueueSettings("Disposable Studio", "Transmission", editor, client::queueLimitActivity) {
                        client.nativeQueue()
                    }
                }
            }
        }
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun await(label: String) = rule.waitUntil(30_000) { rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size == 1 }
        await("Active downloads · 1")
        press("Change active download limit")
        LazyComposeActions.replaceText(rule, hasText("New active download limit (transfers)") and hasSetTextAction(), "2")
        press("Review limit")
        await("Waiting for a download slot · 1")
        await("Queue position 2 · queue-Café  waiting.bin")
        assertEquals(1L, runBlocking { client.nativeQueue()?.downloads?.slots })
        rule.waitUntil(15_000) {
            if (!rule.activity.hasWindowFocus() && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            rule.activity.hasWindowFocus()
        }
        press("Copy queue limit review")
        val expected = """
            Queue review for Disposable Studio
            Requested limit · 2 transfers
            Waiting for a download slot · 1
            Transmission can start eligible waiting jobs when slots become available.
            Queue position 2 · queue-Café  waiting.bin
        """.trimIndent()
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Apply change")
        await("Changed: the client now reports the new active download limit.")
        await("Active downloads · 2")
        assertEquals(2L, runBlocking { client.nativeQueue()?.downloads?.slots })
    }
}
