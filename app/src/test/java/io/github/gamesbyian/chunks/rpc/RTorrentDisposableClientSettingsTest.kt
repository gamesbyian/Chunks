package io.github.gamesbyian.chunks.rpc

import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * rTorrent client-wide settings (global throttles, peer limits and network switches) against
 * each disposable engine the probe workflow runs: legacy 0.9.8 and the accepted modern 0.16.x
 * build. One reviewed field at a time, verified by fresh readback with every other field
 * unchanged, then restored exactly. Only CI's per-run loopback /AUTHRPC is accepted.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RTorrentDisposableClientSettingsTest {
    private fun client(): TorrentClient {
        val url = System.getenv("CHUNKS_DISPOSABLE_AUTH_URL").orEmpty()
        assumeTrue("Explicit disposable auth fixture is required", url.isNotEmpty())
        val uri = URI(url)
        require(uri.scheme == "http" && uri.host == "127.0.0.1" && uri.port == 18080 && uri.rawPath == "/AUTHRPC" &&
            uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "Refusing a settings write outside exact loopback /AUTHRPC"
        }
        val user = System.getenv("CHUNKS_DISPOSABLE_AUTH_USER").orEmpty()
        val pass = System.getenv("CHUNKS_DISPOSABLE_AUTH_PASS").orEmpty()
        require(user == "chunks-disposable" && pass.length >= 32) { "Missing per-run synthetic disposable Basic credentials" }
        return RTorrentClientAdapter(RTorrentRemote(RemoteCredentials(url, user, pass)))
    }

    private val stage: (String) -> Unit = { println("CHUNKS_RTORRENT_SETTINGS: $it") }

    @Test fun globalThrottleEditsVerifyOneFieldAndRestoreExactly() = runBlocking {
        val client = client()
        stage("version=" + client.session().version)
        bandwidthEditJourney(client, stage)
    }

    @Test fun networkSwitchesAndPeerLimitsVerifyAndRestoreExactly() = runBlocking {
        networkEditJourney(client(), stage)
        connectionPresetJourney(client(), stage)
    }

    @Test fun pieceMemoryAndOpenFileLimitsVerifyAndRestoreExactly() = runBlocking {
        diskCacheEditJourney(client(), stage)
    }

    @Test fun downloadDefaultsVerifyAndRestoreExactly() = runBlocking {
        downloadsEditJourney(client(), stage)
    }
}
