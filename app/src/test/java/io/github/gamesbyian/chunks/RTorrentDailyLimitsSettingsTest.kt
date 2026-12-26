package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits.Rates
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimits.Window
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimitsEditor
import io.github.gamesbyian.chunks.rpc.RTorrentDailyLimitsTarget
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O037: the daily limits rTorrent keeps for Chunks, over a loopback server answering as rTorrent 0.9.8 does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp")
class RTorrentDailyLimitsSettingsTest {
    @get:Rule val rule = createComposeRule()
    private var methods = RTorrentDailyLimits.METHODS + setOf("schedule2", "schedule_remove2")
    @Volatile private var record: String? = null
    /** How many of the three entries of a change fail, from the last. */
    private var failing = 0
    private val writes = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
        createContext("/RPC2") { exchange ->
            val request = exchange.requestBody.bufferedReader().use { it.readText() }
            val body = "<methodResponse><params><param>${reply(request)}</param></params></methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
    private val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "", ""))

    @After fun stop() = server.stop(0)

    private fun strings(xml: String) = Regex("<string>([^<]*)</string>").findAll(xml).map { it.groupValues[1] }.toList()
    private fun array(items: List<String>) = "<value><array><data>${items.joinToString("")}</data></array></value>"

    private fun reply(request: String): String {
        val method = Regex("<methodName>([^<]+)</methodName>").find(request)!!.groupValues[1]
        return when (method) {
            "system.listMethods" -> array((methods + if (record == null) emptySet() else setOf(RTorrentDailyLimits.RECORD))
                .map { "<value><string>$it</string></value>" })
            RTorrentDailyLimits.RECORD -> "<value><string>$record</string></value>"
            "system.multicall" -> {
                writes += strings(request)
                if (failing == 0) record = strings(request).last()
                array(List(3) { index ->
                    if (index < 3 - failing) array(listOf("<value><i8>0</i8></value>")) else
                        "<value><struct><member><name>faultCode</name><value><int>-506</int></value></member>" +
                            "<member><name>faultString</name><value><string>refused</string></value></member></struct></value>"
                })
            }
            else -> error("Unexpected $method")
        }
    }

    private val night = Window(22 * 60, 6 * 60 + 30, Rates(0, 500), Rates(2_000, 50))

    @Test fun recordsRoundTripAndAnythingElseIsUnreadable() {
        assertEquals(RTorrentDailyLimits(true, night), RTorrentDailyLimits.parse(night.record()))
        assertEquals(RTorrentDailyLimits(true, null), RTorrentDailyLimits.parse("off"))
        for (bad in listOf("", "v2 1 2 3 4 5 6", "v1 1 1 3 4 5 6", "v1 1 1440 3 4 5 6", "v1 1 2 3 4 3 4", "v1 1 2 -3 4 5 6", "v1 01 2 3 4 5 6"))
            assertNull(bad, RTorrentDailyLimits.parse(bad))
        assertFalse(night.copy(to = night.from).valid)
        assertFalse(night.copy(during = Rates(RTorrentDailyLimits.MAX_KIB + 1, 0)).valid)
    }

    @Test fun oneRequestSetsBothTimesAndAPartialReplyIsNeverCalledDone() = runBlocking {
        val editor = RTorrentDailyLimitsEditor(remote, 2, 0)
        val before = requireNotNull(editor.read())
        assertEquals(RTorrentDailyLimits(false, null), before)
        failing = 3
        assertTrue(editor.apply(before, RTorrentDailyLimitsTarget(night)) is SettingEditOutcome.Refused)
        failing = 1
        assertTrue(editor.apply(before, RTorrentDailyLimitsTarget(night)) is SettingEditOutcome.Uncertain)
        failing = 0
        writes.clear()
        val set = editor.apply(before, RTorrentDailyLimitsTarget(night))
        assertEquals(SettingEditOutcome.Verified(RTorrentDailyLimits(true, night)), set)
        assertEquals(listOf("schedule2", "", "chunks_daily_limits_start", "22:00:00", "24:00:00",
            "throttle.global_down.max_rate.set_kb=0 ; throttle.global_up.max_rate.set_kb=500",
            "schedule2", "", "chunks_daily_limits_end", "06:30:00", "24:00:00",
            "throttle.global_down.max_rate.set_kb=2000 ; throttle.global_up.max_rate.set_kb=50",
            "method.insert", "", "chunks.daily_limits", "string", night.record()),
            writes.single().filter { it !in setOf("methodName", "params") })
        assertTrue("a second person's earlier review", editor.apply(before, RTorrentDailyLimitsTarget(null)) is SettingEditOutcome.ChangedSinceReview)
        assertEquals(SettingEditOutcome.Verified(RTorrentDailyLimits(true, null)),
            editor.apply(RTorrentDailyLimits(true, night), RTorrentDailyLimitsTarget(null)))
        assertTrue("chunks.daily_limits.set" in writes.last())
        methods = methods - "schedule_remove2"
        assertNull("nothing is offered that could not be removed again", editor.read())
        methods = RTorrentDailyLimits.METHODS + setOf("schedule", "schedule.remove")
        assertEquals(SettingEditOutcome.Verified(RTorrentDailyLimits(true, night)),
            editor.apply(RTorrentDailyLimits(true, null), RTorrentDailyLimitsTarget(night)))
        assertTrue("later 0.16 lists only the new names", "schedule" in writes.last() && "schedule2" !in writes.last())
        editor.apply(RTorrentDailyLimits(true, night), RTorrentDailyLimitsTarget(null))
        assertTrue("schedule.remove" in writes.last() && "schedule_remove2" !in writes.last())
    }

    @Test fun reviewedTimesAreShownBeforeTheOneWrite() {
        val editor = RTorrentDailyLimitsEditor(remote, 2, 0)
        rule.setContent {
            ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
                RTorrentDailyLimitsSettings("Studio", editor, "account") { true }
            } }
        }
        fun await(text: String) = rule.waitUntil(10_000) { rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        await("No daily limits set by Chunks")
        rule.onNodeWithText("Set daily limits").performScrollTo().performClick()
        fun type(label: String, text: String) = rule.onNodeWithText(label).performScrollTo().performTextInput(text)
        type("First time (HH:MM, client time)", "22:00")
        type("Upload limit from then (KiB/s)", "500")
        type("Second time (HH:MM, client time)", "22:00")
        rule.onNodeWithText("Review daily limits").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        rule.onNodeWithText("Set daily limits").performScrollTo().performClick()
        type("First time (HH:MM, client time)", "22:00")
        type("Upload limit from then (KiB/s)", "500")
        type("Second time (HH:MM, client time)", "06:30")
        type("Download limit after that (KiB/s)", "2000")
        type("Upload limit after that (KiB/s)", "50")
        rule.onNodeWithText("Review daily limits").performScrollTo().performClick()
        rule.onNodeWithText("From 22:00 · Download unlimited · Upload 500 KiB/s", substring = true).assertExists()
        assertTrue(writes.isEmpty())
        rule.onNodeWithText("Apply daily limits change").performScrollTo().performClick()
        await("the client now reports the new daily speed limits")
        await("From 06:30 · Download 2000 KiB/s · Upload 50 KiB/s")
        assertEquals(night.record(), record)
        // A restart clears rTorrent's tasks and record. The same limits are offered again, and nothing is sent without a review.
        record = null
        val sent = writes.size
        rule.onNodeWithText("Refresh daily speed limits", substring = true).performScrollTo().performClick()
        await("rTorrent restarted and forgot the daily limits you set")
        rule.onNodeWithText("Set them again…").performScrollTo().performClick()
        rule.onNodeWithText("Review daily limits").performScrollTo().performClick()
        assertEquals(sent, writes.size)
        rule.onNodeWithText("Apply daily limits change").performScrollTo().performClick()
        rule.waitUntil(10_000) { record == night.record() }
        val memory = RTorrentDailyLimitsMemory(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        assertNull("another account", memory.read("other"))
        memory.keep("account", null)
        assertNull(memory.read("account"))
    }
}
