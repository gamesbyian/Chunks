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
    private fun client(): TorrentClient = RTorrentClientAdapter(remote())

    private fun remote(): RTorrentRemote {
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
        return RTorrentRemote(RemoteCredentials(url, user, pass))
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

    /** O037: rTorrent's own scheduler makes the reviewed change at the server's next minute, and is then cleared. */
    @Test fun dailyLimitsAreAppliedByRTorrentItselfAndRemoved() = runBlocking {
        val remote = remote()
        val editor = RTorrentDailyLimitsEditor(remote)
        val before = requireNotNull(editor.read()) { "This rTorrent offers no scheduler" }
        val rates = requireNotNull(remote.nativeBandwidth())
        check(before.window == null)
        val clock = remote.call("convert.time", listOf("", remote.call("system.time_seconds") as Long)) as String
        val (hour, minute, second) = clock.trim().split(':').map { it.toInt() }
        // Leave time to review and send the change before its first minute begins.
        val next = (hour * 60 + minute + if (second >= 45) 2 else 1) % RTorrentDailyLimits.DAY
        val during = RTorrentDailyLimits.Rates(1_234, 567)
        val window = RTorrentDailyLimits.Window(next, (next + 600) % RTorrentDailyLimits.DAY, during, RTorrentDailyLimits.Rates(0, 0))
        try {
            val set = editor.apply(before, RTorrentDailyLimitsTarget(window))
            check(set == SettingEditOutcome.Verified(RTorrentDailyLimits(true, window))) { "$set" }
            check(remote.nativeBandwidth() == rates) { "nothing changes before the time" }
            var applied = false
            for (attempt in 0 until 130) {
                val now = remote.nativeBandwidth()
                applied = now?.download == NativeBandwidth.Limit(true, during.downKiB * 1024) && now.upload == NativeBandwidth.Limit(true, during.upKiB * 1024)
                if (applied) break
                kotlinx.coroutines.delay(1_000)
            }
            check(applied) { "rTorrent did not change its limits at the scheduled time" }
        } finally {
            val removed = editor.apply(requireNotNull(editor.read()), RTorrentDailyLimitsTarget(null))
            check(removed == SettingEditOutcome.Verified(RTorrentDailyLimits(true, null))) { "$removed" }
            remote.setGlobalRateKiB(true, rates.download.let { if (it.enabled) it.bytesPerSecond / 1024 else 0 })
            remote.setGlobalRateKiB(false, rates.upload.let { if (it.enabled) it.bytesPerSecond / 1024 else 0 })
        }
        stage("daily_limits=applied_by_rtorrent removed=true")
    }
}
