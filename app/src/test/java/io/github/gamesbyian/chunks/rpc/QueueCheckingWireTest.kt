package io.github.gamesbyian.chunks.rpc

import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O030 qBittorrent checking limit: read only where reported, one key per write, nothing sent for unsupported values. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueCheckingWireTest {
    private class Wire(var preferences: JSONObject) : QBittorrentReadOnlyRpc.Wire {
        val writes = ArrayList<String>()
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            val text = when (path) {
                "auth/login" -> return QBittorrentReadOnlyRpc.Response(200, "Ok.",
                    mapOf("Set-Cookie" to listOf("SID=fictional-session-000123")))
                "app/preferences" -> preferences.toString()
                "app/setPreferences" -> {
                    writes += URLDecoder.decode(request.body?.toString(Charsets.UTF_8).orEmpty(), "UTF-8"); ""
                }
                else -> error("Unexpected qBittorrent RPC $path")
            }
            return QBittorrentReadOnlyRpc.Response(200, text)
        }
    }

    private fun client(wire: Wire) = QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), wire)

    private fun queue() = JSONObject().put("queueing_enabled", true).put("max_active_downloads", 3)
        .put("max_active_uploads", 3).put("max_active_torrents", 5)

    @Test fun slowExemptionUsesOnlyTheReportedBoolean(): Unit = runBlocking {
        val key = "dont_count_slow_torrents"
        val wire = Wire(queue().put(key, "true"))
        val c = client(wire)
        val editor = ClientQueueEditor(c, 1, 0)
        val field = QueueField.EXEMPT_SLOW
        assertTrue(editor.apply(requireNotNull(c.nativeQueue()), field, QueueTarget.Switch(true)) is SettingEditOutcome.Refused)
        wire.preferences.put(key, false)
        val before = requireNotNull(c.nativeQueue())
        assertEquals(false, before.exemptSlow)
        c.setNativeQueue(before, field, QueueTarget.Switch(true))
        assertEquals(listOf("json={\"dont_count_slow_torrents\":true}"), wire.writes)
    }

    @Test fun theCheckingLimitIsReadOnlyWhereTheDaemonReportsIt(): Unit = runBlocking {
        assertNull(requireNotNull(client(Wire(queue())).nativeQueue()).checking)
        assertEquals(NativeQueue.Limit(true, 1),
            requireNotNull(client(Wire(queue().put("max_active_checking_torrents", 1))).nativeQueue()).checking)
        assertNull("not an exact integer",
            client(Wire(queue().put("max_active_checking_torrents", 1.5))).nativeQueue())
    }

    @Test fun oneWriteOfOnlyTheCheckingKeyAndNothingSentForUnlimited(): Unit = runBlocking {
        val wire = Wire(queue().put("max_active_checking_torrents", 1))
        val c = client(wire)
        val reviewed = requireNotNull(c.nativeQueue())
        c.setNativeQueue(reviewed, QueueField.CHECKING, QueueTarget.Slots(2))
        for (target in listOf(QueueTarget.Unlimited, QueueTarget.Slots(0))) {
            try {
                c.setNativeQueue(reviewed, QueueField.CHECKING, target)
                fail("$target must be refused")
            } catch (_: ClientRefusedException) {
            }
        }
        try {
            c.setNativeQueue(requireNotNull(client(Wire(queue())).nativeQueue()), QueueField.CHECKING, QueueTarget.Slots(2))
            fail("no checking key must be refused")
        } catch (_: ClientRefusedException) {
        }
        assertEquals(listOf("json={\"max_active_checking_torrents\":2}"), wire.writes)
        assertTrue(wire.writes.none { "max_active_torrents" in it })
    }
}
