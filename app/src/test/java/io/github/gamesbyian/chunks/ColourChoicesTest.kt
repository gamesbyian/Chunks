package io.github.gamesbyian.chunks

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.ui.graphics.Color
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.EnvironmentHue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ColourChoicesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun choose(state: ColourChoices.State) = assertTrue(runBlocking { ColourChoices.choose(context, state) })

    @After fun themeColoursAgain() {
        choose(ColourChoices.State())
        ChunksColors.palette = ChunksDarkPalette
    }

    @Test fun nothingLooksDifferentUntilAColourIsChosen() {
        for (palette in listOf(ChunksDarkPalette, ChunksLightPalette)) {
            ChunksColors.palette = palette
            assertEquals(palette.cyan, ColourRole.STATUS_ACTIVE.color)
            assertEquals(palette.cyan, ColourRole.PROGRESS_CHECKING.color)
            assertEquals(palette.muted, ColourRole.STATUS_WAITING.color)
            assertEquals(palette.textSecondary, ColourRole.PROGRESS_WAITING.color)
            assertEquals(palette.pink, ColourRole.RATE_UP.color)
            assertEquals(palette.purpleLight, ColourRole.ACCENT.color)
            assertEquals(ChunksDarkPalette.blue, ColourRole.STORAGE_USED.color)
        }
    }

    @Test fun aRatioStandsOnTheColourOfTheTwoDecimalsThatAreShown() {
        fun ground(thousandths: Long) = RatioDisplay.text(thousandths) to RatioDisplay.ground(RatioDisplay.reached(thousandths))
        val hues = listOf(null) + EnvironmentHue.entries
        for (palette in listOf(ChunksDarkPalette, ChunksLightPalette)) {
            ChunksColors.palette = palette
            choose(ColourChoices.State())
            val green = RatioDisplay.ground(true)
            val red = RatioDisplay.ground(false)
            assertTrue("$green is green", green.green > green.red && green.green > green.blue)
            assertTrue("$red is red", red.red > red.green && red.red > red.blue)
            assertEquals("0.99" to red, ground(994))
            assertEquals("1.00" to green, ground(995))
            assertEquals("1.00" to green, ground(1_000))
            assertEquals("0.00" to red, ground(0))
            assertEquals("12.35" to green, ground(12_345))
            // Whatever colour is chosen, the theme's own text stays readable on it, live or last known.
            for (hue in hues) {
                choose(ColourChoices.State(listOfNotNull(hue).associateBy { ColourRole.RATIO_REACHED }))
                for (fresh in listOf(true, false))
                    assertTrue("$hue $fresh", contrast(palette.text, RatioDisplay.ground(true, fresh)) >= 4.5f)
                assertEquals("the other band keeps its own", red, RatioDisplay.ground(false))
            }
            choose(ColourChoices.State(ratio = false))
            assertEquals("neutral without colour coding", palette.surfaceRaised, RatioDisplay.ground(true))
            assertEquals(palette.surfaceRaised, RatioDisplay.ground(false))
        }
    }

    @Test fun clientRatioTextKeepsRoundingAndExtremeRemoteTelemetry() {
        for (value in listOf(-12_345L, -5L, -1L, 0L, 1L, 5L, 994L, 995L, 12_345L,
            Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong(), Int.MAX_VALUE + 1L, Long.MIN_VALUE, Long.MAX_VALUE)) {
            val previous = String.format(java.util.Locale.US, "%.2f", value / 1_000.0)
            assertEquals(previous, RatioDisplay.text(value))
        }
    }

    @Test fun everyChosenColourStaysReadable() {
        for (palette in listOf(ChunksDarkPalette, ChunksLightPalette)) {
            ChunksColors.palette = palette
            for (role in ColourRole.entries.filter { it.group != ColourGroup.STORAGE }) for (hue in EnvironmentHue.entries) {
                val shown = role.shown(hue)
                for (ground in listOf(palette.background, palette.surface, palette.surfaceRaised))
                    assertTrue("$role $hue", contrast(shown, ground) >= 4.5f)
                assertTrue("words on a badge: $role $hue", contrast(palette.onAccent, shown) >= 4.5f)
                if (role.group == ColourGroup.PROGRESS)
                    assertTrue("beside an empty chunk: $role $hue", contrast(shown, ChunksColors.ProgressSlot) >= 3f)
            }
        }
        for (hue in EnvironmentHue.entries)
            assertTrue("$hue on the storage bar", contrast(ColourRole.STORAGE_USED.shown(hue), ChunksDarkPalette.onAccent) >= 3f)
    }

    @Test fun badgesAndBarsAreIndependent() {
        choose(ColourChoices.State(mapOf(ColourRole.STATUS_COMPLETE to EnvironmentHue.PINK)))
        assertEquals(ChunksDarkPalette.pink, ChunksTone.COMPLETE.badge.color)
        assertEquals(ChunksDarkPalette.green, ChunksTone.COMPLETE.progress.color)
        val fixed = Color.Gray
        assertEquals("a place with its own usual colour keeps it", fixed, ColourRole.RATE_DOWN.or(fixed))
        choose(ColourChoices.State(mapOf(ColourRole.RATE_DOWN to EnvironmentHue.GREEN)))
        assertEquals(ChunksDarkPalette.green, ColourRole.RATE_DOWN.or(fixed))
    }

    @Test fun choicesSurviveARestartAndResettingKeepsEverythingElse() {
        runBlocking { AppThemePreference.choose(context, AppTheme.LIGHT) }
        val chosen = ColourChoices.State(mapOf(ColourRole.ACCENT to EnvironmentHue.GREEN, ColourRole.RATE_UP to EnvironmentHue.RED), ratio = false)
        choose(chosen)
        ColourChoices.load(context)
        assertEquals(chosen, ColourChoices.state)
        val group = chosen.without(ColourGroup.RATES.roles)
        assertEquals(setOf(ColourRole.ACCENT), group.hues.keys)
        val all = chosen.without(ColourRole.entries)
        assertEquals(ColourChoices.State(ratio = false), all)
        choose(all)
        AppThemePreference.load(context)
        assertEquals(AppTheme.LIGHT, AppThemePreference.current)
        runBlocking { AppThemePreference.choose(context, AppTheme.DARK) }
    }

    @Test fun aSavedTextIsReadStrictlyFromAFileAndLenientlyFromThisDevice() {
        val hues = mapOf(ColourRole.STATUS_ERROR to EnvironmentHue.ORANGE, ColourRole.ACCENT to EnvironmentHue.BLUE)
        assertEquals(hues, ColourChoices.read(ColourChoices.write(hues), strict = true))
        assertEquals("", ColourChoices.write(emptyMap()))
        val later = ColourChoices.write(hues) + ",SOMETHING_NEW=BLUE"
        assertNull(ColourChoices.read(later, strict = true))
        assertEquals(hues, ColourChoices.read(later, strict = false))
        val entry = DevicePreferences.all.single { it.setting == SettingsRegistry.interfaceColours }
        assertTrue(entry.accepts(ColourChoices.write(hues)))
        assertTrue(!entry.accepts("ACCENT=BLUE,STATUS_ERROR=ORANGE")) // not the one written form
        assertEquals("Theme colours", entry.describe(""))
    }

    @Test fun cancelledEditorPublishesAnAdmittedCommitAndAQueuedStaleEditIsRefused() = runBlocking {
        val reviewed = AppThemePreference.current
        val next = if (reviewed == AppTheme.LIGHT) AppTheme.DARK else AppTheme.LIGHT
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val prefs = AppearancePreferences.preferences(context)
        val held = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                object : SharedPreferences by prefs {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = prefs.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun commit(): Boolean {
                                entered.complete(Unit)
                                check(release.await(10, TimeUnit.SECONDS))
                                return editor.commit()
                            }
                        }
                    }
                }
        }
        val picker = launch { AppThemePreference.choose(held, next, reviewed) }
        try {
            withTimeout(10_000) { entered.await() }
            assertEquals(reviewed, AppThemePreference.current)
            val stale = async(start = CoroutineStart.UNDISPATCHED) {
                AppThemePreference.choose(context, AppTheme.SYSTEM, reviewed)
            }
            picker.cancel()
            release.countDown()
            picker.join()
            assertFalse(stale.await())
            assertEquals(next, AppThemePreference.current)
            assertEquals(next.name, prefs.getString("theme", null))
        } finally {
            release.countDown()
            picker.join()
            AppThemePreference.choose(context, reviewed)
        }
    }
}
