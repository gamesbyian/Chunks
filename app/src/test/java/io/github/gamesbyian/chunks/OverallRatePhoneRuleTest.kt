package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O040: a device rule on a real aria2, whose overall limits go through [OverallRateClient]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverallRatePhoneRuleTest {
    @Test fun aLiveAria2HoldsTheRuleAndGetsItsEarlierLimitBack() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_ARIA2_URL").orEmpty()
        assumeTrue("Only with an explicitly configured real client", url.isNotBlank())
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val saved = AdditionalFeedRig.profile(RemoteBackendKind.ARIA2,
            RemoteCredentials(url, "", System.getenv("CHUNKS_INTEROP_ARIA2_SECRET").orEmpty()))
        val binding = CompletionHandoff.clientBinding(saved)
        val rules = PhoneSpeedRules.Store(context)
        val client = requireNotNull(OverallRateClient.of(saved))
        val before = requireNotNull(client.nativeBandwidth())
        suspend fun pass(wifi: Boolean, now: Long) = PhoneSpeedRules.tick(context, saved.id, binding, { true }, { client },
            { DeviceTransferConditions(wifi, wifi, false, 50) }, { now })
        try {
            assertTrue(rules.put(PhoneSpeedRules.Rule(saved.id, binding, BandwidthField.UPLOAD, PhoneSpeedRules.While.WIFI, 33L * 1024)))
            assertTrue(pass(true, 1_000_000).sent)
            assertEquals(33L * 1024, client.nativeBandwidth()?.upload?.bytesPerSecond)
            assertTrue(pass(false, 1_030_000).changed)
            TemporarySpeedMode.runOnce(context, profiles = { listOf(saved) }, locked = { false }, now = { 1_031_000 })
            val after = requireNotNull(client.nativeBandwidth())
            assertEquals(TimedLimits.targetOf(before.upload), TimedLimits.targetOf(after.upload))
            assertEquals(before.download, after.download)
            println("CHUNKS_ARIA2_PHONE_RULE: held=read_back ended=read_back download=unchanged")
        } finally {
            val left = requireNotNull(client.nativeBandwidth())
            val was = TimedLimits.targetOf(before.upload)
            if (TimedLimits.targetOf(left.upload) != was) ClientBandwidthEditor(client).apply(left, BandwidthField.UPLOAD, was)
        }
    }
}
