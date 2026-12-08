package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ComposeFoundationFlags
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.rpc.EffectiveBandwidth
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/** Native clipboard and Android floating selection toolbar on a disposable test device. */
@RunWith(AndroidJUnit4::class)
class InformationClipboardInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun displayedMagnetCopyUsesTheExactHashAndSensitiveFlag() {
        val hash = "1234567890".repeat(4)
        val check = MagnetDraftCheck.Valid(
            infoHash = hash,
            displayName = "Fixture 雪",
            trackerCount = 1,
            normalized = "magnet:?xt=urn:btih:$hash&tr=https%3A%2F%2Fexample.invalid%2Fsecret-fixture",
            convertedFromBase32 = false
        )
        rule.setContent {
            ChunksTheme { Column(Modifier.padding(32.dp)) { MagnetDraftSummary(check) } }
        }
        awaitClipboardFocus()
        rule.onNodeWithText("Copy infohash").performClick()
        awaitClipboard(hash)
    }

    @Test fun effectiveClientLimitsCopyExactBytesPerSecond() {
        rule.setContent {
            ChunksTheme {
                NativeBandwidthSettings("Fixture client", "qBittorrent", EnvironmentId("fixture"), editor = null) {
                    BandwidthReading.Effective(EffectiveBandwidth(false, 1025L, 0L))
                }
            }
        }
        rule.waitUntil(5_000L) {
            runCatching { rule.onNodeWithText("Copy exact bandwidth limits").fetchSemanticsNode() }.isSuccess
        }
        awaitClipboardFocus()
        rule.onNodeWithText("Copy exact bandwidth limits").performClick()
        awaitClipboard("Normal limits active\nEffective download · 1025 B/s\nEffective upload · Unlimited\n" +
            "Saved limits for the inactive mode are unavailable from this client.")
    }

    @Test fun ordinaryProseCopiesAnExactNativeSubstring() = copyProse("café", CopyAction.VISIBLE)

    @Test fun accessibleSelectionCopyWritesAnExactNativeSubstring() = copyProse("naïve", CopyAction.ACCESSIBILITY)

    @Test fun floatingToolbarCopiesAnExactNativeSubstring() = copyProse("café", CopyAction.PLATFORM_TOOLBAR)

    @Test fun keyboardCopiesAnExactNativeSubstring() = copyProse("naïve", CopyAction.KEYBOARD)

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun legacyComposeToolbarCopiesAnExactNativeSubstring() {
        val original = ComposeFoundationFlags.isNewContextMenuEnabled
        try {
            ComposeFoundationFlags.isNewContextMenuEnabled = false
            copyProse("café", CopyAction.PLATFORM_TOOLBAR, simulatedTouch = true)
        } finally {
            ComposeFoundationFlags.isNewContextMenuEnabled = original
        }
    }

    @Test fun stockAndroidEditTextToolbarCopiesAnExactSubstring() {
        val phrase = "Before café after"
        lateinit var edit: EditText
        rule.runOnUiThread {
            edit = EditText(rule.activity).apply {
                setText(phrase)
                textSize = 20f
                isSingleLine = true
                showSoftInputOnFocus = false
            }
            rule.activity.setContentView(FrameLayout(rule.activity).apply {
                addView(edit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
            })
        }
        val device = awaitClipboardFocus()
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        val (x, y) = rule.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "Unrelated clipboard fixture"))
            val layout = requireNotNull(edit.layout)
            val offset = phrase.indexOf("café") + 1
            val location = IntArray(2).also(edit::getLocationOnScreen)
            val horizontal = (layout.getPrimaryHorizontal(offset) + layout.getPrimaryHorizontal(offset + 1)) / 2
            (location[0] + edit.totalPaddingLeft + horizontal.toInt() - edit.scrollX) to
                (location[1] + edit.totalPaddingTop + (layout.getLineTop(0) + layout.getLineBottom(0)) / 2 - edit.scrollY)
        }
        platformLongPress(x, y)
        rule.runOnIdle {
            val start = minOf(edit.selectionStart, edit.selectionEnd)
            val end = maxOf(edit.selectionStart, edit.selectionEnd)
            assertTrue("Stock Android must create a nonempty selection", start >= 0 && end > start)
            assertEquals("Stock Android must select the same word on a real long press", "café",
                edit.text.substring(start, end))
        }
        val copy = findNativeCopy(device)
        assertNotNull("Stock Android EditText should expose its selection Copy action", copy)
        copy!!.click()
        rule.waitUntil(5_000L) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "café" }
    }

    private enum class CopyAction { VISIBLE, ACCESSIBILITY, PLATFORM_TOOLBAR, KEYBOARD }

    private fun copyProse(expected: String, via: CopyAction, simulatedTouch: Boolean = false) {
        val text = "Before $expected after"
        rule.setContent {
            ChunksTheme {
                val clipboard = rememberInformationClipboard(text, sensitive = true) { true }
                Column(Modifier.padding(48.dp)) {
                    SelectableInformation(clipboard) {
                        Text(text, modifier = Modifier.testTag("selectable-fixture"))
                    }
                }
            }
        }
        val device = awaitClipboardFocus()
        val node = rule.onNodeWithTag("selectable-fixture")
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val midpoint = layouts.single().getBoundingBox(text.indexOf(expected) + 1).center
        if (via == CopyAction.PLATFORM_TOOLBAR && !simulatedTouch) {
            // Match the stock widget control with a real platform gesture and wall clock.
            val position = node.fetchSemanticsNode().positionInWindow + midpoint
            val (dx, dy) = rule.runOnIdle {
                val decor = rule.activity.window.decorView
                val screen = IntArray(2).also(decor::getLocationOnScreen)
                val window = IntArray(2).also(decor::getLocationInWindow)
                (screen[0] - window[0]) to (screen[1] - window[1])
            }
            val x = position.x.toInt() + dx
            val y = position.y.toInt() + dy
            platformLongPress(x, y)
        } else {
            // The Compose dispatcher keeps the pointer down across the virtual timeout.
            rule.mainClock.autoAdvance = false
            try {
                node.performTouchInput { down(midpoint) }
                rule.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout().toLong() + 150L)
                node.performTouchInput { up() }
            } finally {
                rule.mainClock.autoAdvance = true
            }
        }
        val selectionActions = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions),
            useUnmergedTree = true)
        val action = selectionActions.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .firstOrNull { it.label == "Copy selected text" }
        assertNotNull("The installed long press must select the displayed word", action)
        if (via == CopyAction.VISIBLE) {
            rule.onNodeWithText("Copy selected text").assertHeightIsAtLeast(48.dp).performClick()
        } else if (via == CopyAction.PLATFORM_TOOLBAR) {
            val copy = findNativeCopy(device)
            assertNotNull("Android should expose its selection Copy action", copy)
            copy!!.click()
        } else if (via == CopyAction.KEYBOARD) {
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        } else {
            rule.runOnIdle { assertTrue(action!!.action()) }
        }
        awaitClipboard(expected)
    }

    private fun platformLongPress(x: Int, y: Int) {
        val startedAt = SystemClock.uptimeMillis()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun send(action: Int) {
            val event = MotionEvent.obtain(startedAt, SystemClock.uptimeMillis(), action, x.toFloat(), y.toFloat(), 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN)
        try { SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 300L) }
        finally { send(MotionEvent.ACTION_UP) }
    }

    private fun findNativeCopy(device: UiDevice): UiObject2? {
        val copyLabel = Pattern.compile("^copy$", Pattern.CASE_INSENSITIVE)
        return device.wait(Until.findObject(By.text(copyLabel)), 8_000L)
            ?: device.findObject(By.desc(copyLabel))
            ?: device.findObject(By.desc(Pattern.compile("(?i)more options")))?.let { overflow ->
                overflow.click()
                device.wait(Until.findObject(By.text(copyLabel)), 8_000L)
            }
    }

    private fun awaitClipboardFocus(): UiDevice {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        // A previous instrumented case may leave Android's clipboard preview.
        // Preserve the real foreground precondition before any gesture or write.
        device.wait(Until.gone(By.res("com.android.systemui", "clipboard_overlay")), 8_000L)
        var dismissedExactSystemAnr = false
        var nextProbe = 0L
        rule.waitUntil(15_000L) {
            val focused = rule.activity.hasWindowFocus()
            val now = SystemClock.elapsedRealtime()
            if (!focused && !dismissedExactSystemAnr && now >= nextProbe) {
                nextProbe = now + 500L
                dismissedExactSystemAnr = dismissExactUnrelatedSystemAnr(device)
            }
            focused
        }
        return device
    }

    private fun awaitClipboard(expected: String) {
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(5_000L) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
        rule.runOnIdle { assertClipboard(expected) }
    }

    private fun assertClipboard(expected: String) {
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        assertEquals(expected, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
    }
}
