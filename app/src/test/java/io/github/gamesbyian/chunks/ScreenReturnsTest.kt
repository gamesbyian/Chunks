package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenReturnsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun eachScreenReturnsToTheOneThatOpenedIt() {
        val connections = ScreenReturns.open("", Section.SERVER, Section.OPTIONS)
        assertEquals(Section.OPTIONS, ScreenReturns.nearest(connections))
        val rules = ScreenReturns.open(connections, Section.SEEDING, Section.SERVER)
        assertEquals(Section.SERVER, ScreenReturns.nearest(rules))
        assertEquals("back on Connections, Options is still behind it", connections, ScreenReturns.leave(rules))
        assertEquals("", ScreenReturns.leave(connections))
        assertNull(ScreenReturns.nearest(""))
        assertEquals("a screen already behind is returned to", connections, ScreenReturns.open(rules, Section.SERVER, Section.SEEDING))
    }

    @Test fun systemBackReturnsToOptionsAndOnlyThenLeavesTheApp() {
        var section by mutableStateOf(Section.SERVER)
        var behind by mutableStateOf(ScreenReturns.open("", Section.SERVER, Section.OPTIONS))
        var nested by mutableStateOf(true)
        rule.setContent {
            ScreenBack(section, behind, false, { section = ScreenReturns.nearest(behind)!!; behind = ScreenReturns.leave(behind) }, {})
            if (section == Section.SERVER) BackHandler(nested) { nested = false }
        }
        val back = rule.activity.onBackPressedDispatcher
        rule.runOnIdle { back.onBackPressed() }
        rule.waitForIdle()
        assertFalse("an open client closes first", nested)
        assertEquals(Section.SERVER, section)
        // Closed and opened again later, a nested page still goes first.
        rule.runOnIdle { nested = true }
        rule.runOnIdle { back.onBackPressed() }
        rule.waitForIdle()
        assertEquals(Section.SERVER, section)
        rule.runOnIdle { back.onBackPressed() }
        rule.waitForIdle()
        assertEquals(Section.OPTIONS, section)
        assertFalse("Options itself is a first screen", back.hasEnabledCallbacks())
    }

    @Test fun connectionsOpenedFromTheFooterIsAFirstScreen() {
        var local by mutableStateOf(false)
        var left = 0
        rule.setContent { ScreenBack(if (local) Section.LOCAL else Section.SERVER, "", local, {}, { left++ }) }
        rule.waitForIdle()
        assertFalse(rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        local = true
        rule.waitForIdle()
        assertTrue(rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        assertEquals(1, left)
    }
}
