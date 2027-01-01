package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi", shadows = [NoMagnifier::class])
class InPlaceTextSelectionTest {
    @get:Rule val rule = createComposeRule()
    private val clipboard get() = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)

    @Test fun aLongPressSelectsProseInPlaceAndTheButtonCopiesIt() {
        rule.setContent { ChunksTheme { InPlaceTextSelection { Column { Text("Explanation") } } } }
        rule.onNodeWithTag(COPY_SELECTED_TEXT).assertDoesNotExist()
        rule.onNodeWithText("Explanation").performTouchInput { longClick() }
        rule.onNodeWithTag(COPY_SELECTED_TEXT).performClick()
        assertEquals("Explanation", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        rule.onNodeWithTag(COPY_SELECTED_TEXT).assertDoesNotExist()
    }

    @Test fun aRowStillOpensOnTapAndSelectingItsTextNeverOpensIt() {
        var opened = 0
        rule.setContent { ChunksTheme { InPlaceTextSelection {
            Column(Modifier.clickable { opened++ }) { Text("Transfer") }
        } } }
        rule.onNodeWithText("Transfer").performClick()
        assertEquals(1, opened)
        rule.onNodeWithText("Transfer").performTouchInput { longClick() }
        rule.onNodeWithTag(COPY_SELECTED_TEXT).assertExists()
        assertEquals(1, opened)
    }

    @Test fun quickTapsOnAButtonAllCountAndSelectNothing() {
        var pressed = 0
        rule.setContent { ChunksTheme { InPlaceTextSelection { TextButton({ pressed++ }) { Text("Next") } } } }
        rule.onNodeWithText("Next").performTouchInput { repeat(4) { down(center); advanceEventTime(40); up(); advanceEventTime(80) } }
        assertEquals(4, pressed)
        rule.onNodeWithTag(COPY_SELECTED_TEXT).assertDoesNotExist()
    }

    @Test fun aDoubleTapStillSelectsAWordWhileEditing() {
        var value by mutableStateOf(androidx.compose.ui.text.input.TextFieldValue("Explanation"))
        rule.setContent { ChunksTheme { InPlaceTextSelection {
            androidx.compose.material3.OutlinedTextField(value, { value = it })
        } } }
        rule.onNodeWithText("Explanation").performClick()
        rule.mainClock.advanceTimeBy(1_000)
        rule.onNodeWithText("Explanation").performTouchInput { doubleClick(centerLeft + Offset(60f * density, 0f)) }
        rule.runOnIdle { assertEquals(androidx.compose.ui.text.TextRange(0, 11), value.selection) }
    }

    /** Compose counts text without height as beside every other text, and then cannot sort the screen's text. */
    @Test fun hiddenSettingsNeitherBreakSelectingNorForgetTheirState() {
        var shown by mutableStateOf(false)
        rule.setContent { ChunksTheme { InPlaceTextSelection { Column {
            Text("Explanation")
            OptionsSettingsGroup(shown) {
                var kept by remember { mutableIntStateOf(0) }
                Text("Kept $kept", Modifier.clickable { kept++ })
                repeat(150) { Text("Hidden $it", Modifier.padding(start = (it * 53 % 200).dp)) }
            }
            // Laid out bottom to top, so that the screen's text really needs sorting.
            androidx.compose.foundation.layout.Box { repeat(150) {
                Text("Line $it", Modifier.offset((it * 37 % 210).dp, ((150 - it) * 30).dp)) } }
        } } } }
        rule.onNodeWithText("Explanation").performTouchInput { longClick() }
        rule.onNodeWithTag(COPY_SELECTED_TEXT).performClick()
        assertEquals("Explanation", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        shown = true
        rule.onNodeWithText("Kept 0").performClick()
        shown = false
        rule.waitForIdle()
        shown = true
        rule.onNodeWithText("Kept 1").assertExists()
    }

    @Test fun aDialogsTextSelectsInPlaceBesideItsButtons() {
        var confirmed = 0
        rule.setContent { ChunksTheme { ReviewableAlertDialog(onDismissRequest = {}, text = { Text("Consequence") },
            confirmButton = { TextButton({ confirmed++ }) { Text("Confirm") } }) } }
        rule.onNodeWithText("Consequence").performTouchInput { longClick() }
        rule.onNodeWithTag(COPY_SELECTED_TEXT).performClick()
        assertEquals("Consequence", clipboard.primaryClip?.getItemAt(0)?.text.toString())
        assertEquals(0, confirmed)
        rule.onNodeWithText("Confirm").performClick()
        assertTrue(confirmed == 1)
    }
}

/** Android's selection magnifier needs a real window surface, which a JVM test has none of. */
@Implements(android.widget.Magnifier::class)
class NoMagnifier {
    @Implementation fun show(x: Float, y: Float) = Unit
    @Implementation fun show(x: Float, y: Float, magnifierX: Float, magnifierY: Float) = Unit
    @Implementation fun update() = Unit
    @Implementation fun dismiss() = Unit
}
