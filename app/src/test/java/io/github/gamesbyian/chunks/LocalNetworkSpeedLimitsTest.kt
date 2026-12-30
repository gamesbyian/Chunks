package io.github.gamesbyian.chunks

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.LocalNetworkKind.METERED
import io.github.gamesbyian.chunks.LocalNetworkKind.UNMETERED
import io.github.gamesbyian.chunks.LocalNetworkKind.VPN
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h1300dp")
class LocalNetworkSpeedLimitsTest {
    @get:Rule val rule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val store = LocalNetworkSpeedLimitStore(context)
    private val normal = LocalRateLimits(500 * 1024, 0)
    private val metered = LocalRateLimits(100 * 1024, 20 * 1024)
    private val vpn = LocalRateLimits(0, 10 * 1024)

    @Before fun reset() {
        store.save(LocalNetworkSpeedLimits())
        LocalSpeedCalendarStore.shared(context).save(LocalSpeedCalendarState())
        assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, normal))
    }
    @After fun clear() = reset()

    private fun network(transport: Int, unmetered: Boolean) {
        val seen = ShadowNetworkCapabilities.newInstance()
        shadowOf(seen).addTransportType(transport)
        if (unmetered) shadowOf(seen).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        else shadowOf(seen).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, seen)
    }
    private fun expected() = LocalEngineHolder.readSpeedStatus(context).expectedLimits

    @Test fun limitsOnlyLowerAndEveryFittingOrUnknownNetworkApplies() {
        val limits = LocalNetworkSpeedLimits(mapOf(METERED to metered, VPN to vpn))
        assertEquals(normal, limits.cap(normal) { setOf(UNMETERED) })
        assertEquals(metered, limits.cap(normal) { setOf(METERED) })
        assertEquals("a lower normal limit stays", LocalRateLimits(1024, 20 * 1024), limits.cap(LocalRateLimits(1024, 0)) { setOf(METERED) })
        val both = LocalRateLimits(100 * 1024, 10 * 1024)
        assertEquals(both, limits.cap(normal) { setOf(METERED, VPN) })
        assertEquals(both, limits.cap(normal) { null })
        assertEquals("no saved limit reads no network", normal, LocalNetworkSpeedLimits().cap(normal) { error("read") })
    }

    @Test fun theCurrentNetworkLowersTheSameLimitTheCalendarUses() {
        assertTrue(LocalEngineHolder.saveNetworkSpeed(context, LocalNetworkSpeedLimits(), LocalNetworkSpeedLimits(mapOf(METERED to metered, VPN to vpn))))
        network(NetworkCapabilities.TRANSPORT_CELLULAR, unmetered = false)
        val meteredSample = LocalEngineHolder.readSpeedStatus(context, showNetwork = true)
        assertEquals(setOf(METERED), meteredSample.networks)
        assertEquals(metered, meteredSample.networkLimits?.caps?.get(METERED))
        assertEquals(metered, meteredSample.expectedLimits)
        network(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)
        assertEquals(normal, expected())
        network(NetworkCapabilities.TRANSPORT_VPN, unmetered = true)
        assertEquals(LocalRateLimits(500 * 1024, 10 * 1024), expected())
        val always = LocalSpeedCalendar(true, "All day", ZoneId.of("UTC"), DayOfWeek.entries.toSet(), LocalTime.of(0, 0),
            LocalTime.of(23, 59), LocalRateLimits(50 * 1024, 0))
        val state = LocalSpeedCalendarState(always.copy(end = LocalTime.of(0, 0), start = LocalTime.of(0, 1)))
        assertTrue(LocalEngineHolder.saveSpeedCalendar(context, LocalSpeedCalendarState(), state))
        if (state.calendar!!.windowAt(java.time.Instant.now()) != null)
            assertEquals(LocalRateLimits(50 * 1024, 10 * 1024), expected())
        assertEquals("the normal limit itself is kept", normal, LocalEngineHolder.rateLimitsPreferred(context))
    }

    @Test fun staleOrUnreadableLimitsAreNeverReplacedByGuessing() {
        val saved = LocalNetworkSpeedLimits(mapOf(METERED to metered))
        assertTrue(LocalEngineHolder.saveNetworkSpeed(context, LocalNetworkSpeedLimits(), saved))
        assertFalse(LocalEngineHolder.saveNetworkSpeed(context, LocalNetworkSpeedLimits(), LocalNetworkSpeedLimits(mapOf(VPN to vpn))))
        assertEquals(saved, store.read())
        context.getSharedPreferences("chunks_local_network_speed_v1", 0).edit().putString("METERED.down", "x").commit()
        assertNull(store.read())
        assertNull("no limit is invented", expected())
        assertFalse(LocalEngineHolder.setRateLimitsPreferred(context, LocalRateLimits()))
        assertFalse(LocalEngineHolder.saveNetworkSpeed(context, null, saved))
        assertTrue(LocalEngineHolder.saveNetworkSpeed(context, null, LocalNetworkSpeedLimits()))
        assertEquals(normal, expected())
    }

    @Test fun speedLimitsSaveANetworkLimitAndNameTheNetworkNow() {
        network(NetworkCapabilities.TRANSPORT_CELLULAR, unmetered = false)
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { LocalSpeedLimits() } } }
        rule.onNodeWithText("Limits by network…").performScrollTo().performClick()
        waitText("Network now: ${METERED.label}")
        rule.onNodeWithText("Save limits by network").performScrollTo().assertIsNotEnabled()
        rule.onNode(hasSetTextAction() and hasText("${METERED.label}: download (KiB/s)")).performScrollTo().performTextInput("64")
        rule.onNodeWithText("Save limits by network").performScrollTo().performClick()
        waitText("Limits by network saved.")
        assertEquals(LocalNetworkSpeedLimits(mapOf(METERED to LocalRateLimits(64 * 1024, 0))), store.read())
        assertEquals(LocalRateLimits(64 * 1024, 0), expected())
        assertNull(LocalEngineHolder.current())
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
}
