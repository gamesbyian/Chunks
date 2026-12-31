package io.github.gamesbyian.chunks

import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class KeepScreenOnWhileTest {
    @get:Rule val rule = createComposeRule()

    @Test fun overlappingOwnersRestoreTheOriginalValueOnlyAfterBothRelease() {
        val copying = mutableStateOf(false)
        val reviewing = mutableStateOf(false)
        lateinit var view: View
        rule.setContent {
            view = LocalView.current
            KeepScreenOnWhile(copying.value)
            KeepScreenOnWhile(reviewing.value)
        }
        for (original in listOf(false, true)) {
            rule.runOnIdle { view.keepScreenOn = original; copying.value = true }
            rule.runOnIdle { assertEquals(true, view.keepScreenOn); reviewing.value = true }
            rule.runOnIdle { assertEquals(true, view.keepScreenOn); copying.value = false }
            rule.runOnIdle { assertEquals(true, view.keepScreenOn); reviewing.value = false }
            rule.runOnIdle { assertEquals(original, view.keepScreenOn) }
        }
    }
}
