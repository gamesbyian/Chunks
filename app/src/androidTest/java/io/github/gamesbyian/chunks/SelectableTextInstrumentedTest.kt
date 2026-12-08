package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SelectableTextInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun nativeSelectionAndWholeValueReachThePlatformClipboard() {
        val text = "alpha marker omega\n  雪🐈 E\u0301 "
        val authorized = mutableStateOf(true)
        val clipboard = requireNotNull(rule.activity.getSystemService(ClipboardManager::class.java))
        rule.setContent {
            ChunksTheme {
                if (authorized.value) TextCopyScope(enabled = true, generation = "synthetic-profile", sensitive = true) {
                    Column {
                        SelectableInfoText(text, MaterialTheme.typography.bodyMedium)
                        CopyTextButton(CopyTextValue("Copy full value", text))
                    }
                }
            }
        }
        val body = rule.onNodeWithText(text)
        val layout = mutableListOf<TextLayoutResult>()
        body.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layout) }
        val marker = layout.single().getBoundingBox(text.indexOf("marker") + 2).center
        body.performTouchInput { longClick(marker) }
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val copy = device.wait(Until.findObject(By.text("Copy")), 5_000)
        assertNotNull("Android's selection menu did not offer Copy", copy)
        copy!!.click()
        rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "marker" }
        assertEquals(true, clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE"))

        rule.onNodeWithText("Copy full value").performClick()
        rule.waitUntil(5_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text }
        rule.runOnIdle { authorized.value = false }
        body.assertDoesNotExist()
        rule.onNodeWithText("Copy full value").assertDoesNotExist()
        assertEquals(text, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
