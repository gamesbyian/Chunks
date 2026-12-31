package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalPayloadRates
import io.github.gamesbyian.chunks.engine.LocalConnectionLimits
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** F05.09: a preset is saved only after readback, never while files are checked, and the previous one stays one tap away. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h1600dp-xxhdpi")
class LocalConnectionTuningTest {
    @get:Rule val rule = createComposeRule()

    private class Engine(var limits: LocalConnectionLimits = LocalConnectionPreset.STANDARD.limits,
                         val reports: LocalConnectionLimits? = null) : LocalConnectionLimitsAccess {
        val writes = ArrayList<LocalConnectionLimits>()
        override fun read() = limits
        override fun write(limits: LocalConnectionLimits): LocalConnectionLimits {
            writes += limits; this.limits = limits; return reports?.takeIf { writes.size == 1 } ?: limits
        }
    }

    private class Store(var current: LocalConnectionPreset = LocalConnectionPreset.STANDARD,
                        var previous: LocalConnectionPreset? = null, val writable: Boolean = true) : LocalConnectionPresetJournal {
        override fun read() = current to previous
        override fun write(current: LocalConnectionPreset, previous: LocalConnectionPreset?): Boolean {
            if (writable) { this.current = current; this.previous = previous }; return writable
        }
    }

    private fun status(state: LocalTransferState) = LocalTransferStatus("a".repeat(40), "x", state, false, 0, 10, 0, 0, 0, 0, "/d", null)

    @Test fun aPresetIsSavedOnlyAfterTheEngineReadsItBack() {
        val store = Store(); val engine = Engine()
        val checking = LocalConnectionTuning.choose(engine, store, LocalConnectionPreset.LIGHTER, listOf(status(LocalTransferState.CHECKING)))
        assertTrue(checking is LocalConnectionTuning.Result.Refused)
        assertTrue("nothing written while checking", engine.writes.isEmpty())
        assertTrue(LocalConnectionTuning.choose(null, store, LocalConnectionPreset.LIGHTER, emptyList()) is LocalConnectionTuning.Result.Refused)

        val result = LocalConnectionTuning.choose(engine, store, LocalConnectionPreset.LIGHTER, listOf(status(LocalTransferState.DOWNLOADING)))
        assertEquals(LocalConnectionTuning.Result.Applied(LocalConnectionPreset.STANDARD.limits, LocalConnectionPreset.LIGHTER.limits), result)
        assertEquals(LocalConnectionPreset.LIGHTER to LocalConnectionPreset.STANDARD, store.read())

        val stubborn = Engine(reports = LocalConnectionLimits(200, 8)); val kept = Store()
        assertTrue(LocalConnectionTuning.choose(stubborn, kept, LocalConnectionPreset.MORE, emptyList()) is LocalConnectionTuning.Result.Refused)
        assertEquals("a refused readback saves nothing", LocalConnectionPreset.STANDARD to null, kept.read())
        assertEquals("and the engine is set back", LocalConnectionPreset.STANDARD.limits, stubborn.limits)

        val unsaved = Engine()
        assertTrue(LocalConnectionTuning.choose(unsaved, Store(writable = false), LocalConnectionPreset.MORE, emptyList())
            is LocalConnectionTuning.Result.Refused)
        assertEquals("an unsaved choice is not left running", LocalConnectionPreset.STANDARD.limits, unsaved.limits)
    }

    @Test fun theSamplerComparesOnlyWithEnoughObservationsOnBothSides() {
        val sampler = LocalRateSampler()
        fun s(rate: Long) = LocalPayloadRates(rate, 0)
        sampler.add(0, s(1000)); sampler.add(2_000, s(1000)); sampler.add(4_000, s(1000))
        assertNull(sampler.comparison())
        sampler.markChange(5_000)
        sampler.add(6_000, s(4096)); sampler.add(8_000, s(4096))
        assertNull(sampler.comparison())
        sampler.add(10_000, s(4096))
        val text = sampler.comparison()!!
        assertTrue(text, text.contains("1000 B/s") && text.contains("4 KiB/s"))
    }

    private class Port(val store: Store, val engine: Engine) : LocalConnectionPort {
        override fun read() = store.read()
        override fun limits() = engine.limits
        override fun payloadRates() = LocalPayloadRates(0, 0)
        override fun choose(preset: LocalConnectionPreset) =
            LocalConnectionTuning.choose(engine, store, preset, emptyList())
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun thePanelShowsBeforeAndAfterAndOffersTheWayBack() {
        val port = Port(Store(), Engine())
        rule.setContent { LocalConnectionPresetOptions(portFactory = { port }) }
        waitText("The engine now uses 200 connections, 8 upload slots.")
        rule.onNodeWithTag("$CONNECTION_TAG.lighter").assertHeightIsAtLeast(48.dp).performClick()
        waitText("200 connections, 8 upload slots before, 60 connections, 4 upload slots now")
        rule.onNodeWithTag("$CONNECTION_TAG.revert").assertHeightIsAtLeast(48.dp).performClick()
        waitText("Standard is in use")
        assertEquals(LocalConnectionPreset.STANDARD.limits, port.engine.limits)
    }
}
