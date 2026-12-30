package io.github.gamesbyian.chunks

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.engine.LocalRateLimits
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h1300dp")
class LocalSpeedCalendarUiTest {
    @get:Rule val rule = createComposeRule()

    @Test fun existingLocalSpeedSettingsSaveAReviewedCalendarIndependentlyOfNormalLimits() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val normal = LocalRateLimits(128 * 1024, 32 * 1024)
        assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, normal))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { LocalSpeedLimits() }
            }
        }
        rule.onNodeWithText("Speed calendar…").performScrollTo().performClick()
        waitText("Save speed calendar")
        rule.onNodeWithText("Save speed calendar").assertIsNotEnabled()
        rule.onNodeWithText("Enable this schedule").performScrollTo().performClick()
        rule.onNode(hasSetTextAction() and hasText("Scheduled download limit (KiB/s)"))
            .performScrollTo().performTextInput("48")
        rule.onNodeWithText("Save speed calendar").performScrollTo().performClick()
        waitText("Speed calendar saved.")
        val saved = requireNotNull(LocalSpeedCalendarStore.shared(context).read()?.calendar)
        assertTrue(saved.enabled)
        assertEquals(LocalRateLimits(48 * 1024, 0), saved.limits)
        assertEquals(normal, LocalEngineHolder.rateLimitsPreferred(context))
        assertNull(LocalEngineHolder.current())
    }

    @Test fun copiesConfirmedExactNormalAndCalendarValuesWithoutCopyingDrafts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val normal = LocalRateLimits(1025, 0)
        val calendar = LocalSpeedCalendar(true, "Café schedule", ZoneId.of("UTC"), setOf(DayOfWeek.MONDAY),
            LocalTime.of(22, 0), LocalTime.of(5, 0), LocalRateLimits(2049, 0))
        assertTrue(LocalEngineHolder.setRateLimitsPreferred(context, normal))
        assertTrue(LocalSpeedCalendarStore.shared(context).save(LocalSpeedCalendarState(calendar)))
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { LocalSpeedLimits() } } }
        rule.onNode(hasText("Download") and hasSetTextAction()).performScrollTo().performTextReplacement("999")
        rule.onNodeWithText("Copy exact saved normal limits").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("Saved Local normal speed limits\nDownload · 1025 B/s\nUpload · Unlimited",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        }

        rule.onNodeWithText("Speed calendar…").performScrollTo().performClick()
        waitText("Copy saved speed calendar")
        rule.onNode(hasText("Profile name") and hasSetTextAction()).performScrollTo().performTextReplacement("Unreviewed")
        rule.onNodeWithText("Copy saved speed calendar").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("Saved speed calendar · Café schedule\nEnabled\nMonday\n22:00–05:00 (UTC)\n" +
                "Scheduled Local speed limits\nDownload · 2049 B/s\nUpload · Unlimited",
                clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        assertEquals(calendar, LocalSpeedCalendarStore.shared(context).read()?.calendar)
        assertEquals(normal, LocalEngineHolder.rateLimitsPreferred(context))
        assertNull(LocalEngineHolder.current())
    }

    private fun waitText(text: String) = rule.waitUntil(5_000) {
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }
}
