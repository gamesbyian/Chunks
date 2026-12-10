package io.github.gamesbyian.chunks.rpc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O037/O043 qBittorrent wire: the mode is changed only with the exact `transfer/setSpeedLimitsMode`, never with
 * `toggleSpeedLimitsMode`. A qBittorrent without the exact set answers 404, which is refused, not retried as a toggle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeedModeWireTest {
    private class Wire(val supportsExactSet: Boolean) : QBittorrentReadOnlyRpc.Wire {
        val calls = ArrayList<String>()
        override suspend fun exchange(request: QBittorrentReadOnlyRpc.Request): QBittorrentReadOnlyRpc.Response {
            val path = request.url.path.substringAfter("/api/v2/")
            if (path == "auth/login") return QBittorrentReadOnlyRpc.Response(200, "Ok.",
                mapOf("Set-Cookie" to listOf("SID=fictional-session-000456")))
            calls += path + (request.body?.toString(Charsets.UTF_8)?.let { " $it" } ?: "")
            return when (path) {
                "transfer/setSpeedLimitsMode" ->
                    if (supportsExactSet) QBittorrentReadOnlyRpc.Response(200, "") else QBittorrentReadOnlyRpc.Response(404, "")
                else -> error("Unexpected qBittorrent RPC $path")
            }
        }
    }

    private val reviewed = NativeBandwidth(NativeBandwidth.Limit(false, 0, 0), NativeBandwidth.Limit(false, 0, 0),
        NativeBandwidth.Alternate(false, 10_240, 0, zeroIsUnlimited = true), 1024)

    private fun client(wire: Wire) = QBittorrentClient(RemoteCredentials("http://127.0.0.1/", "fixture", "disposable"), wire)

    @Test fun theModeIsSetExactlyNeverToggled(): Unit = runBlocking {
        val wire = Wire(supportsExactSet = true)
        client(wire).setAlternativeLimitsActive(reviewed, true)
        client(wire).setAlternativeLimitsActive(reviewed, false)
        assertEquals(listOf("transfer/setSpeedLimitsMode mode=1", "transfer/setSpeedLimitsMode mode=0"), wire.calls)
    }

    @Test fun aClientWithoutTheExactSetIsRefusedAndNotToggled(): Unit = runBlocking {
        val wire = Wire(supportsExactSet = false)
        val refused = runCatching { client(wire).setAlternativeLimitsActive(reviewed, true) }.exceptionOrNull()
        assertTrue("$refused", refused is ClientRefusedException)
        assertEquals(listOf("transfer/setSpeedLimitsMode mode=1"), wire.calls)
    }
}
