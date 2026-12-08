package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.engine.LocalPeerProxy
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalNetworkCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun optionsCopiesTheExactSavedProxyAndBlocklistWithoutStartingTheEngine() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue("Requires the disposable Local network copy fixture",
            InstrumentationRegistry.getArguments().getString("chunksNetworkOptionCopy") == "authorized" &&
                Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = instrumentation.targetContext
        val proxyStore = LocalPeerProxyStore(context)
        val blocklistStore = LocalBlocklistStore(context)
        assertNull(proxyStore.read())
        assertNull(blocklistStore.read())
        assertNull(LocalEngineHolder.current())
        val proxy = LocalPeerProxy("2001:DB8::A", 1080, "synthetic-user", "synthetic-password")
        val rawList = "Org:198.51.100.0-198.51.100.255\n".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(rawList)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val blocklist = LocalPeerBlocklists.review("Local policy fixture.p2p", rawList.inputStream(), 1_700_000_000_000)
            as LocalPeerBlocklists.Review.Ready
        val device = UiDevice.getInstance(instrumentation)
        fun action(label: String) = LazyComposeActions.activateOnce(rule, hasClickAction() and hasText(label))
        fun atOption(query: String, result: String, visit: (ActivityScenario<MainActivity>) -> Unit) {
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.replaceText(rule, hasSetTextAction() and hasText("Search options"), query)
                action(result)
                visit(scenario)
            }
        }
        fun copy(scenario: ActivityScenario<MainActivity>, label: String, expected: String) {
            var recovered = false
            rule.waitUntil(15_000) {
                var focused = false
                scenario.onActivity { focused = it.hasWindowFocus() }
                if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                focused
            }
            scenario.onActivity {
                val clipboard = it.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(InformationClipboard.plainTextClip("Unrelated clipboard fixture", true))
                assertEquals("Unrelated clipboard fixture", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
            action(label)
            rule.waitUntil(10_000) {
                var matched = false
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    matched = clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected &&
                        clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                }
                matched
            }
        }
        try {
            assertTrue(proxyStore.write(proxy))
            assertEquals(LocalPeerBlocklists.Result.SavedNotConfirmed, LocalPeerBlocklists.use(null, blocklistStore, blocklist))
            atOption("peer proxy", "SOCKS5 proxy for peers and trackers on this device · in Privacy & network") { scenario ->
                copy(scenario, "Copy saved proxy address", "[2001:DB8::A]:1080")
                LazyComposeActions.replaceText(rule, hasTestTag("$PEER_PROXY_TAG.host"), "other-fixture.example")
                copy(scenario, "Copy saved proxy address", "[2001:DB8::A]:1080")
                assertEquals(SavedPeerProxy.Usable(proxy), proxyStore.read())
            }
            atOption("blocklist", "Refuse peers listed in a file you choose · in Privacy & network") { scenario ->
                copy(scenario, "Copy saved blocklist SHA-256", digest)
                assertEquals(blocklist.provenance, blocklistStore.read()?.second)
            }
            assertNull(LocalEngineHolder.current())
        } finally {
            assertTrue(proxyStore.write(null))
            assertTrue(blocklistStore.clear())
        }
    }
}
