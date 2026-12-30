package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.util.Base64
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledRTorrentPieceMapTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun canonicalDetailsCopiesTheCheckedStoppedRTorrentPieceMap() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Requires the disposable native rTorrent fixture",
            args.getString("chunksRTorrentPieceMap") == "authorized" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val hash = requireNotNull(args.getString("chunksRTorrentPieceHash"))
        require(hash.matches(Regex("[0-9a-f]{40}")))
        val password = Base64.decode(requireNotNull(args.getString("chunksRTorrentPieceTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val endpoint = "http://127.0.0.1:19093/RPC2"
        val scope = RTorrentRemote(RemoteCredentials(endpoint, "fixture", password)).addAccountScope()
        val client = requireNotNull(EnvironmentSnapshots.serverIdOfAliasScope(scope))
        val context = instrumentation.targetContext
        val expected = listOf("2 of 3 pieces verified · rTorrent report",
            "Piece 1 · 1 reported verified · 0 absent", "Piece 2 · 0 reported verified · 1 absent",
            "Piece 3 · 1 reported verified · 0 absent").joinToString("\n")
        fun activate(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun enter(label: String, value: String) = LazyComposeActions.replaceText(rule, hasText(label), value)
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(launch).use { scenario ->
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
            rule.openConnectionFormIfNeeded(allowConnected = false)
            rule.openConnectionFormIfNeeded()
            enter("Seedbox hostname, ruTorrent URL or RPC address", endpoint)
            enter("Username, if required", "fixture")
            enter("Password", password)
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_CONNECT), useUnmergedTree = true)
            LazyComposeActions.activateOnce(rule, hasText("Continue to Connections") and hasClickAction(), timeoutMillis = 90_000)
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS))
            val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${client.value}.$hash")
            rule.waitUntil(30_000) {
                rule.mainClock.advanceTimeBy(1_200)
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                    rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
            DetailsActions.section(rule, DetailsSection.PIECES)
            val device = UiDevice.getInstance(instrumentation)
            var recovered = false
            rule.waitUntil(15_000) {
                var focused = false
                scenario.onActivity { focused = it.hasWindowFocus() }
                if (!focused && !recovered) recovered = dismissExactUnrelatedSystemAnr(device)
                focused
            }
            rule.waitUntil(35_000) {
                rule.onAllNodes(hasTestTag("whole-transfer-piece-grid")).fetchSemanticsNodes().size == 1
            }
            rule.onNode(hasText("2 of 3 pieces verified · rTorrent report")).assertExists()
            DetailsActions.dashboard(rule)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            activate("Copy reviewed piece states")
            rule.waitUntil(10_000) {
                var matched = false
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    matched = clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected &&
                        clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                }
                matched
            }
            DetailsActions.dashboard(rule)
            rule.onNode(hasText("Copy reviewed piece states")).assertDoesNotExist()
        }
    }
}
