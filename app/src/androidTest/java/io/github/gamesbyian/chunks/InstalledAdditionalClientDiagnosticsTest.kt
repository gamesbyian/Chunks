package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.gamesbyian.chunks.rpc.TransportFailure
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledAdditionalClientDiagnosticsTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun refusedLoopbackCopiesOnlyTheSafeInspectionFailure() {
        val context = rule.activity.applicationContext
        val profiles = RememberedRemoteProtocolProfiles(context)
        val initial = profiles.list().map { it.id }
        val port = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
        val message = "Could not confirm this client. Check the HTTPS address, credentials and supported version."
        val explanation = TransportFailure.Stage.REFUSED.explanation
        val expected = "aria2\n$message\n$explanation"
        val copy = hasText("Copy client inspection error") and hasClickAction()
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        action("Inspect an additional client")
        action("aria2")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address") and hasSetTextAction(), "http://127.0.0.1:$port/jsonrpc")
        val secret = hasText("RPC secret token") and hasSetTextAction()
        LazyComposeActions.replaceText(rule, secret, "refusal-fixture-token")
        action("Read inventory")
        rule.waitUntil(20_000) { rule.onAllNodes(hasText(explanation)).fetchSemanticsNodes().size == 1 }
        rule.onNode(hasText(message)).assertExists()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        LazyComposeActions.activateOnce(rule, copy)
        rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        LazyComposeActions.replaceText(rule, secret, "new-fixture-token")
        rule.onNode(copy).assertDoesNotExist()
        action("Close inspection")
        assertEquals(initial, profiles.list().map { it.id })
    }
}
