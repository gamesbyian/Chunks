package io.github.gamesbyian.chunks

import android.content.ActivityNotFoundException
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConnectionNetworkAccessTest {
    @get:Rule val rule = createComposeRule()
    private val allow = "Allow local network access"
    private val on = "Local network access allowed"

    @Test fun olderAndroidDoesNotAskForTheNewGrant() {
        rule.setContent { ConnectionNetworkAccess() }
        rule.onNodeWithText(allow).assertDoesNotExist()
        rule.onNodeWithText("Android app settings").assertDoesNotExist()
    }

    @Test fun explicitRequestOnlyAndResumeReadsTheSystemAfterDenialGrantAndRevocation() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        fun resume() = rule.runOnIdle {
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        var granted = false
        var completed by mutableIntStateOf(0)
        var opened = 0
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                NetworkAccessControls({ granted }, completed, { completed++ }, { opened++ })
            }
        }
        resume()
        assertEquals(0, completed)
        assertEquals(0, opened)
        rule.onNodeWithText(allow).performClick()
        rule.onNodeWithText("Access is still off", substring = true).assertExists()
        rule.onNodeWithText("Android app settings").performClick()
        assertEquals(1, opened)
        granted = true
        resume()
        rule.onNodeWithText(on).assertExists()
        rule.onNodeWithText(allow).assertDoesNotExist()
        granted = false
        resume()
        rule.onNodeWithText(allow).assertExists()
        assertEquals(1, completed)
        granted = true
        rule.onNodeWithText(allow).performClick()
        rule.onNodeWithText(on).assertExists()
        assertEquals(1, completed)
    }

    @Test fun permissionResultRechecksTheGrantAndMissingSystemActivitiesHaveRecovery() {
        var granted = false
        var completed by mutableIntStateOf(0)
        rule.setContent {
            NetworkAccessControls({ granted }, completed, {
                granted = true
                completed++
            }, { throw ActivityNotFoundException("private") })
        }
        rule.onNodeWithText(allow).performClick()
        rule.onNodeWithText(on).assertExists()
        rule.onNodeWithText("Android app settings").performClick()
        rule.onNodeWithText("Open Settings on this device", substring = true).assertExists()
        rule.onNodeWithText("private", substring = true).assertDoesNotExist()
    }
}
