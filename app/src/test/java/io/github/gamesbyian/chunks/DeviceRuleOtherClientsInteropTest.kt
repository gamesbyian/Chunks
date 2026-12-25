package io.github.gamesbyian.chunks

import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.media.CompletionHandoff
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O040: aria2 and BiglyBT hold a device rule through the same client that the running app gives them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceRuleOtherClientsInteropTest {
    @Test fun aRealRuleHoldsAndGoesBack() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val rules = PhoneSpeedRules.Store(context)
        val wifi = DeviceTransferConditions(true, true, false, 50)
        val away = DeviceTransferConditions(false, false, false, 50)
        val now = 1_000_000L
        fun env(name: String) = System.getenv("CHUNKS_INTEROP_$name").orEmpty()
        val clients = listOfNotNull(
            (RemoteBackendKind.ARIA2 to RemoteCredentials(env("ARIA2_URL"), "", env("ARIA2_SECRET"))).takeIf { env("ARIA2_URL").isNotBlank() },
            (RemoteBackendKind.BIGLYBT to RemoteCredentials(env("BIGLYBT_URL"), env("BIGLYBT_USER"), env("BIGLYBT_PASS")))
                .takeIf { env("BIGLYBT_URL").isNotBlank() })
        assumeTrue("Only with an explicitly configured real client", clients.isNotEmpty())
        for ((kind, credentials) in clients) {
            assertTrue(TimedLimits.Store(context).reset() && rules.reset() && TemporarySpeedMode.Store(context).reset())
            val saved = AdditionalFeedRig.profile(kind, credentials)
            val here = TimedSwitchTarget(saved.id, CompletionHandoff.clientBinding(saved))
            fun client() = requireNotNull(OverallRateClient.of(saved))
            suspend fun tick(state: DeviceTransferConditions) =
                PhoneSpeedRules.tick(context, here.profileId, here.binding, { true }, { client() }, { state }, { now })
            val start = requireNotNull(client().nativeBandwidth())
            assertTrue(rules.put(PhoneSpeedRules.Rule(here.profileId, here.binding, BandwidthField.DOWNLOAD, PhoneSpeedRules.While.WIFI, 102_400)))
            assertTrue("$kind", tick(wifi).sent)
            assertEquals(102_400L, client().nativeBandwidth()?.download?.bytesPerSecond)
            tick(away)
            TemporarySpeedMode.runOnce(context, profiles = { listOf(saved) }, clientFor = { client() }, locked = { false }, now = { now })
            assertEquals(start, client().nativeBandwidth())
            assertEquals(PhoneSpeedRules.State.IDLE, rules.rulesOrNull()!!.single().state)
            println("CHUNKS_DEVICE_RULE: $kind held=true restored=true")
        }
    }
}
