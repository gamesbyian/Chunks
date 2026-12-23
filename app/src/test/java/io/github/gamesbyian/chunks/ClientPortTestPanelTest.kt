package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O078: a client's own external port test. Only a clear answer counts; a failed test is never "closed". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h1200dp-xhdpi")
class ClientPortTestPanelTest {
    @get:Rule val rule = createComposeRule()
    private val calls = CopyOnWriteArrayList<String>()
    @Volatile private var reply = """{"result":"success","arguments":{"port-is-open":true}}"""

    private val transmission = TransmissionClient(
        RemoteCredentials("https://fixture.example/transmission/rpc", "user", "fixture"),
        TransmissionReadOnlyRpc.Wire { request ->
            if (request.csrfSession == null) return@Wire TransmissionReadOnlyRpc.Response(409,
                mapOf("X-Transmission-Session-Id" to listOf("fixture-token")), "")
            calls += JSONObject(request.body.decodeToString()).getString("method")
            TransmissionReadOnlyRpc.Response(200, emptyMap(), reply)
        })

    private fun deluge(methods: String, ports: ArrayDeque<Any>, answer: Any): DelugeClient {
        val host = "a".repeat(32)
        return DelugeClient(RemoteCredentials("https://fixture.example/json", "", "fixture"), host,
            DelugeReadOnlyRpc.Wire { request ->
                val body = JSONObject(request.body.decodeToString())
                val method = body.getString("method")
                if (method.startsWith("core.")) calls += method
                val result: Any = when (method) {
                    "auth.login", "auth.check_session", "web.connected" -> true
                    "web.get_hosts" -> JSONArray("""[["$host","127.0.0.1",58846,"localclient"]]""")
                    "web.get_host_status" -> JSONArray("""["$host","Connected","2.1.1"]""")
                    "daemon.get_method_list" -> JSONArray(methods)
                    "core.get_listen_port" -> ports.removeFirst()
                    "core.test_listen_port" -> answer
                    else -> error("Unexpected call $method")
                }
                val cookie = if (method == "auth.login")
                    mapOf("Set-Cookie" to listOf("_session_id=" + "b".repeat(40) + "; Path=/")) else emptyMap()
                DelugeReadOnlyRpc.Response(200, JSONObject().put("id", body.get("id"))
                    .put("error", JSONObject.NULL).put("result", result).toString(), cookie)
            })
    }

    @Test fun delugeNamesThePortOnlyWhenItStayedTheSame() = runBlocking {
        val both = """["core.get_listen_port","core.test_listen_port"]"""
        assertEquals(ClientPortTest(false, 6881), deluge(both, ArrayDeque(listOf(6881, 6881)), false).testIncomingPort())
        assertEquals(listOf("core.get_listen_port", "core.test_listen_port", "core.get_listen_port"), calls.toList())
        assertEquals(ClientPortTest(true, 6881), deluge(both, ArrayDeque(listOf(6881, 6881)), true).testIncomingPort())
        assertNull("the port moved during the test",
            deluge(both, ArrayDeque(listOf(6881, 6882)), true).testIncomingPort())
        assertNull("the service gave Deluge no answer",
            deluge(both, ArrayDeque(listOf(6881, 6881)), JSONObject.NULL).testIncomingPort())
        calls.clear()
        assertNull(deluge("""["core.get_listen_port"]""", ArrayDeque(listOf(6881)), true).testIncomingPort())
        assertTrue(calls.isEmpty())
    }

    @Test fun theTestRunsOncePerRequestAndNeverTurnsAFailureIntoClosed() {
        var shown by mutableStateOf(true)
        rule.setContent { ChunksTheme { ClientPortTestPanel(transmission, "Transmission") { shown } } }
        rule.onNodeWithText("That service sees the address", substring = true).assertExists()
        val button = rule.onNodeWithText("Test incoming port")
        button.assertHeightIsAtLeast(48.dp)
        assertTrue("nothing leaves before the person asks", calls.isEmpty())
        listOf(
            reply to "Open at",
            """{"result":"success","arguments":{"port-is-open":false}}""" to "Closed at",
            """{"result":"Couldn't test port: No Response (0)","arguments":{}}""" to "Unknown at",
            """{"result":"success","arguments":{"port-is-open":"false"}}""" to "Unknown at",
            """{"result":"success","arguments":{}}""" to "Unknown at"
        ).forEachIndexed { index, (body, expected) ->
            reply = body
            button.performClick()
            rule.waitUntil(10_000) { calls.size == index + 1 &&
                rule.onAllNodesWithText(expected, substring = true).fetchSemanticsNodes().isNotEmpty() }
        }
        assertEquals(List(5) { "port-test" }, calls.toList())
        shown = false
        rule.waitForIdle()
        rule.onNodeWithText("Test incoming port").assertDoesNotExist()
    }

    @Test fun clientsWithoutATestOfferNone() {
        val other = QBittorrentClient(RemoteCredentials("https://fixture.example/", "fixture", "password")) { error("no request") }
        rule.setContent { ChunksTheme { ClientPortTestPanel(other, "qBittorrent") { true } } }
        rule.onNodeWithText("Test incoming port").assertDoesNotExist()
    }
}
