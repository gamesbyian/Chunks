package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalRequiredRoute
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * O074: VPN required is saved before the engine is told (a failed change stays required), refused together with a
 * peer proxy, followed as Android's network changes only while on, and turned off only after the engine reads
 * back. An unreadable saved choice starts the engine held, never unbound.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xxhdpi")
class LocalVpnRequiredSettingsTest {
    @get:Rule val rule = createComposeRule()
    private val vpn = requireNotNull(LocalRequiredRoute.of(listOf("10.8.0.2")))
    private val rotated = requireNotNull(LocalRequiredRoute.of(listOf("10.8.0.6")))

    private class Engine(var route: LocalRequiredRoute? = null, var confirms: Boolean = true) : LocalRequiredRouteAccess {
        val sets = ArrayList<LocalRequiredRoute?>()
        override fun current() = route
        override fun set(route: LocalRequiredRoute?): Boolean {
            sets += route
            // Like the engine: a refused change leaves it held, never unbound.
            this.route = if (confirms) route else LocalRequiredRoute.HELD
            return confirms
        }
    }

    private class Journal(var saved: Boolean? = false, var writable: Boolean = true) : LocalVpnRequiredJournal {
        val writes = ArrayList<Boolean>()
        override fun read() = saved
        override fun write(required: Boolean): Boolean { if (!writable) return false; writes += required; saved = required; return true }
    }

    @Test fun theEngineStartsBoundOrHeldWhenRequiredOrUnreadableAndUnboundOnlyWhenOff() {
        assertEquals(vpn, LocalVpnRequiredSettings.startRoute(Journal(true)) { vpn })
        assertEquals(LocalRequiredRoute.HELD, LocalVpnRequiredSettings.startRoute(Journal(true)) { LocalRequiredRoute.HELD })
        assertEquals("unreadable is treated as required", vpn, LocalVpnRequiredSettings.startRoute(Journal(null)) { vpn })
        assertNull(LocalVpnRequiredSettings.startRoute(Journal(false)) { vpn })
    }

    @Test fun networkCallbacksKeepOnlyOneCurrentReadBehindAnInFlightRouteChange() {
        val latest = AtomicReference(vpn)
        val sampled = LinkedBlockingQueue<LocalRequiredRoute>()
        val release = CountDownLatch(1)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val monitor = LocalVpnRouteMonitor(context, latest::get) { route ->
            sampled.add(route)
            if (route == vpn) release.await(5, TimeUnit.SECONDS)
        }
        try {
            monitor.refresh()
            assertEquals(vpn, sampled.poll(5, TimeUnit.SECONDS))
            latest.set(rotated)
            repeat(100) { monitor.refresh() }
            latest.set(LocalRequiredRoute.HELD)
            monitor.refresh()
            release.countDown()
            assertEquals(LocalRequiredRoute.HELD, sampled.poll(5, TimeUnit.SECONDS))
            assertNull(sampled.poll(250, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown()
            monitor.close()
        }
        monitor.refresh()
        assertNull("a retired monitor admits no new sample", sampled.poll(250, TimeUnit.MILLISECONDS))
    }

    @Test fun requiringIsSavedFirstAndRefusedWithAPeerProxy() {
        val journal = Journal()
        val refused = LocalVpnRequiredSettings.require(Engine(), journal, proxySaved = true, observed = vpn)
        assertTrue(refused is LocalVpnRequiredSettings.Result.Refused)
        assertTrue(journal.writes.isEmpty())

        val unsaved = Journal(writable = false)
        val engine = Engine()
        assertTrue(LocalVpnRequiredSettings.require(engine, unsaved, false, vpn) is LocalVpnRequiredSettings.Result.Refused)
        assertTrue("nothing reaches the engine when the choice cannot be saved", engine.sets.isEmpty())

        val applied = LocalVpnRequiredSettings.require(engine, journal, false, vpn) as LocalVpnRequiredSettings.Result.Applied
        assertEquals(listOf(true), journal.writes)
        assertEquals(listOf<LocalRequiredRoute?>(vpn), engine.sets)
        assertTrue(applied.message, applied.message.contains("10.8.0.2"))

        // An engine that cannot confirm is left held, and says so.
        val stuck = Engine(confirms = false)
        val held = LocalVpnRequiredSettings.require(stuck, Journal(), false, vpn) as LocalVpnRequiredSettings.Result.Applied
        assertTrue(held.message, held.message.startsWith("Holding"))
    }

    @Test fun networkChangesAreFollowedOnlyWhileRequired() {
        val engine = Engine(route = vpn)
        assertTrue(LocalVpnRequiredSettings.follow(engine, Journal(true), vpn))
        assertTrue("an unchanged route sends nothing", engine.sets.isEmpty())
        assertTrue(LocalVpnRequiredSettings.follow(engine, Journal(true), rotated))
        assertTrue(LocalVpnRequiredSettings.follow(engine, Journal(true), LocalRequiredRoute.HELD))
        assertEquals(listOf<LocalRequiredRoute?>(rotated, LocalRequiredRoute.HELD), engine.sets)
        assertTrue(LocalVpnRequiredSettings.follow(engine, Journal(null), vpn))
        assertEquals("an unreadable choice still follows", vpn, engine.route)

        val off = Engine()
        assertTrue(LocalVpnRequiredSettings.follow(off, Journal(false), vpn))
        assertTrue("never bound while off", off.sets.isEmpty())
        assertTrue(LocalVpnRequiredSettings.follow(null, Journal(true), vpn))
    }

    @Test fun offIsSavedOnlyAfterTheEngineReadsBack() {
        val stuck = Engine(route = vpn, confirms = false)
        val journal = Journal(true)
        assertTrue(LocalVpnRequiredSettings.stop(stuck, journal) is LocalVpnRequiredSettings.Result.Refused)
        assertEquals("still required", true, journal.saved)

        val engine = Engine(route = vpn)
        val unsaved = Journal(true, writable = false)
        assertTrue(LocalVpnRequiredSettings.stop(engine, unsaved) is LocalVpnRequiredSettings.Result.Refused)
        assertEquals("a failed save holds the engine again", LocalRequiredRoute.HELD, engine.route)

        val ok = Engine(route = vpn)
        val saved = Journal(true)
        assertTrue(LocalVpnRequiredSettings.stop(ok, saved) is LocalVpnRequiredSettings.Result.Applied)
        assertEquals(false, saved.saved)
        assertNull(ok.route)
        assertTrue(LocalVpnRequiredSettings.stop(null, Journal(true)) is LocalVpnRequiredSettings.Result.Applied)
    }

    @Test fun thePanelSaysWhatTheEngineReportsAndWhatIsNotCovered() {
        class Port : LocalVpnRequiredPort {
            @Volatile var saved: Boolean? = false
            @Volatile var route: LocalRequiredRoute? = null
            override fun saved() = saved
            override fun engineRoute() = route
            override fun engineRunning() = true
            override fun require(): LocalVpnRequiredSettings.Result {
                saved = true; route = LocalRequiredRoute.HELD
                return LocalVpnRequiredSettings.Result.Applied(LocalVpnRequiredSettings.describeEngine(route))
            }
            override fun stop(): LocalVpnRequiredSettings.Result {
                saved = false; route = null
                return LocalVpnRequiredSettings.Result.Applied(LocalVpnRequiredSettings.describeEngine(null))
            }
        }
        val port = Port()
        rule.setContent { LocalVpnRequiredOptions(portFactory = { port }) }
        rule.onNodeWithText("VPN required").assertExists()
        rule.onNodeWithText("Chunks cannot check the VPN's own route", substring = true).assertExists()
        // Production reads and mutations run on Dispatchers.IO. Compose's
        // initial idle does not prove the read completed, nor does a fake
        // port write prove its postcondition has reached the screen.
        val off = "Off: transfers here use whichever network Android chooses."
        val on = "On: transfers here connect only through a VPN, and wait when there is none."
        val require = hasTestTag("$VPN_REQUIRED_TAG.require")
        val stop = hasTestTag("$VPN_REQUIRED_TAG.stop")
        fun awaitRenderedState(label: String, action: androidx.compose.ui.test.SemanticsMatcher) {
            rule.waitUntil(5_000) {
                rule.onAllNodes(hasTestTag("$VPN_REQUIRED_TAG.saved") and hasText(label))
                    .fetchSemanticsNodes().size == 1 &&
                    rule.onAllNodes(hasTestTag("$VPN_REQUIRED_TAG.engine")).fetchSemanticsNodes().size == 1 &&
                    rule.onAllNodes(action and isEnabled()).fetchSemanticsNodes().size == 1
            }
        }
        awaitRenderedState(off, require)
        rule.onNodeWithText(off).assertExists()
        rule.onNodeWithTag("$VPN_REQUIRED_TAG.require").assertHeightIsAtLeast(48.dp).performClick()
        awaitRenderedState(on, stop)
        assertEquals(true, port.saved)
        rule.onNodeWithTag("$VPN_REQUIRED_TAG.message").assertExists()
        rule.onNodeWithText(on).assertExists()
        rule.onNodeWithTag("$VPN_REQUIRED_TAG.require").assertDoesNotExist()
        rule.onNodeWithTag("$VPN_REQUIRED_TAG.stop").assertHeightIsAtLeast(48.dp).performClick()
        awaitRenderedState(off, require)
        assertFalse(port.saved!!)
        rule.onNodeWithText(off).assertExists()
        rule.onNodeWithTag("$VPN_REQUIRED_TAG.stop").assertDoesNotExist()
    }

    @Test fun theStoreRoundTripsAndDefaultsOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = LocalVpnRequiredStore(context)
        assertEquals(false, store.read())
        assertTrue(store.write(true))
        assertEquals(true, LocalVpnRequiredStore(context).read())
        assertTrue(store.write(false))
        assertEquals(false, store.read())
    }
}
