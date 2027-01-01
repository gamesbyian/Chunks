package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.Modifier
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalSpaceGuardOptionsTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs get() = context.getSharedPreferences("chunks_local_space_guard_v1", 0)

    @Before fun clean() { prefs.edit().clear().commit() }

    @Test fun offByDefaultPersistsAndUnreadableJournalMeansOff() {
        val store = LocalSpaceGuardStore(context)
        assertFalse("no floor without consent", store.read().settings.enabled)
        assertTrue(store.setSettings(LocalSpaceGuardPolicy.Settings(true, 5 * LocalSpaceGuardPolicy.GIB)))
        assertTrue(store.writeMarks(mapOf("a".repeat(40) to LocalSpaceGuardPolicy.Mark.HELD), 123L))
        val back = store.read()
        assertSame(back.marks, store.read().marks)
        assertEquals(LocalSpaceGuardPolicy.Settings(true, 5 * LocalSpaceGuardPolicy.GIB), back.settings)
        assertEquals(1, back.held); assertEquals(123L, back.lastFreeBytes)
        prefs.edit().putString("marks", "{not json").commit()
        val broken = store.read()
        assertFalse("an unreadable journal never starts new holds", broken.settings.enabled)
        assertTrue(broken.marks.isEmpty())
        assertTrue(LocalSpaceGuardStore(context).writeMarks(mapOf("b".repeat(40) to LocalSpaceGuardPolicy.Mark.ATTEMPT), 123L))
        assertEquals(mapOf("b".repeat(40) to LocalSpaceGuardPolicy.Mark.ATTEMPT), store.read().marks)
    }

    @Test fun switchFloorAndHeldStatusAreShownAndSaved() {
        LocalSpaceGuardStore(context).writeMarks(mapOf(
            "a".repeat(40) to LocalSpaceGuardPolicy.Mark.HELD,
            "b".repeat(40) to LocalSpaceGuardPolicy.Mark.ATTEMPT,
            "c".repeat(40) to LocalSpaceGuardPolicy.Mark.OVERRIDE), 512L * 1024 * 1024)
        rule.setContent { LocalSpaceGuardOptions() }
        rule.waitUntil(30_000) { runCatching { rule.onNodeWithTag("chunks.options.space_guard.status").assertExists() }.isSuccess }
        rule.onNodeWithText("1 download is paused for low storage (512 MiB free at last check)", substring = true).assertExists()
        rule.onNodeWithText("1 low-storage pause request is unconfirmed", substring = true).assertExists()
        rule.onNodeWithText("Chunks will not resume them by itself", substring = true).assertExists()
        rule.onNodeWithTag("chunks.options.space_guard").assertIsOff().performClick()
        rule.waitUntil(30_000) { LocalSpaceGuardStore(context).read().settings.enabled }
        rule.waitUntil(30_000) { runCatching { rule.onNodeWithTag("chunks.options.space_guard").assertIsOn() }.isSuccess }
        rule.onNodeWithText("5.0 GiB").performClick()
        rule.waitUntil(30_000) { LocalSpaceGuardStore(context).read().settings.floorBytes == 5 * LocalSpaceGuardPolicy.GIB }
        assertEquals("Chunks never resumes by itself",
            "1 download was paused because only 1.5 GiB is free. Completed transfers keep sharing. Free some space, then resume them in Transfers.",
            LocalSpaceGuardText.notice(1, 1536L * 1024 * 1024))
    }

    @Test fun reviewedReportKeepsExactRecordedBytesAndSeparatesUnconfirmedPauses() {
        val store = LocalSpaceGuardStore(context)
        assertTrue(store.setSettings(LocalSpaceGuardPolicy.Settings(enabled = true)))
        val pendingHash = "a".repeat(40)
        val saved = mapOf(pendingHash to LocalSpaceGuardPolicy.Mark.ATTEMPT)
        assertTrue(store.writeMarks(saved, 512L * 1024 * 1024 + 7))
        rule.setContent {
            Column(Modifier.verticalScroll(rememberScrollState())) { LocalSpaceGuardOptions() }
        }
        rule.waitUntil(30_000) { runCatching { rule.onNodeWithText("Review low-storage report").assertExists() }.isSuccess }
        rule.onNodeWithText("Review low-storage report").performScrollTo().performClick()
        val report = """
            Local low-storage protection
            Saved protection · On
            Saved free-space floor · 2147483648 bytes
            Lowest recorded free space among checked locations · 536870919 bytes
            Confirmed low-storage holds · 0
            Unconfirmed pause requests · 1
            Recorded Resume overrides · 0
        """.trimIndent()
        rule.waitUntil(30_000) { runCatching { rule.onNodeWithText(report).assertExists() }.isSuccess }
        assertEquals(saved, store.read().marks)
        rule.onNodeWithText("Done reviewing storage").performScrollTo().performClick()
        rule.waitUntil(30_000) { rule.onAllNodesWithText(report).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun limitEnforcementIsOffByDefaultAndSaysWhenNoLimitExists() {
        rule.setContent { LocalSpaceGuardOptions() }
        rule.waitForIdle()
        rule.onNodeWithTag("chunks.options.storage_limits").assertIsOff().performClick()
        rule.waitUntil(30_000) { LocalSpaceGuardStore(context).read().settings.enforceLimits }
        assertFalse("the free-space floor stays off", LocalSpaceGuardStore(context).read().settings.enabled)
        rule.waitUntil(30_000) {
            rule.onAllNodesWithText("No storage limit is saved, so nothing is paused for one.").fetchSemanticsNodes().size == 1
        }
    }
}
