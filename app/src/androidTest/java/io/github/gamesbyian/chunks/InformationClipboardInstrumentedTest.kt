package io.github.gamesbyian.chunks

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.rpc.EffectiveBandwidth
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/** Native clipboard and Android floating selection toolbar on a disposable test device. */
@RunWith(AndroidJUnit4::class)
class InformationClipboardInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val copyBaselines = mutableMapOf<String, Long>()
    private data class ClipGeneration(val timestamp: Long, val label: String?)
    private val ownedGenerations = mutableMapOf<String, ClipGeneration>()

    private fun generation(clip: ClipData): ClipGeneration =
        ClipGeneration(clip.description.timestamp, clip.description.label?.toString())

    private fun clipText(clip: ClipData?): String? =
        clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()

    private fun expectCopy(expected: String) = rule.runOnUiThread {
        assertTrue("Clipboard owner must be focused before dispatch", rule.activity.hasWindowFocus())
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        val existing = clipboard.primaryClip
        copyBaselines[expected] = existing?.takeIf { clipText(it) == expected }?.description?.timestamp ?: -1L
    }

    private fun freshClip(clip: ClipData?, expected: String): ClipData? {
        val baseline = copyBaselines[expected] ?: return null
        return clip?.takeIf { clipText(it) == expected && it.description.timestamp > baseline }
    }

    private fun rememberCopy(snapshot: ClipData?, expected: String): ClipData {
        val current = freshClip(snapshot, expected)
        assertNotNull("Copy must produce a new clipboard generation with the exact text", current)
        val clip = requireNotNull(current)
        ownedGenerations[expected] = generation(clip)
        copyBaselines.remove(expected)
        return clip
    }

    private fun ownsClip(clip: ClipData?): Boolean {
        clip ?: return false
        val text = clipText(clip) ?: return false
        return ownedGenerations[text] == generation(clip)
    }

    private fun requireNoOwnedClip(clipboard: ClipboardManager) {
        assertFalse("Test-owned clipboard generation remains after cleanup", ownsClip(clipboard.primaryClip))
    }

    private fun retireOwnedClip(clipboard: ClipboardManager) {
        if (ownsClip(clipboard.primaryClip)) clipboard.clearPrimaryClip()
        requireNoOwnedClip(clipboard)
    }

    @After fun clearOnlyOwnedClipboardGeneration() {
        if (ownedGenerations.isEmpty() && copyBaselines.isEmpty()) return
        awaitClipboardFocus()
        rule.runOnUiThread {
            assertTrue("Clipboard verification requires the owning Activity's focus", rule.activity.hasWindowFocus())
            val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
            retireOwnedClip(clipboard)
            val remaining = clipboard.primaryClip
            val expected = clipText(remaining)
            // An interrupted action can leave a matching but unobserved write.
            // Android does not expose the publisher, so preserve it and fail at this owner.
            assertTrue("A possible fixture write was left without a verified owner",
                expected == null || freshClip(remaining, expected) == null)
        }
    }

    @Test fun clipboardTeardownDetectsAnOwnedGenerationAndPreservesALaterSameText() {
        val value = "Disposable clipboard ownership fixture"
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        awaitClipboardFocus()
        expectCopy(value)
        var firstTimestamp = -1L
        rule.runOnUiThread {
            clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", value))
            firstTimestamp = rememberCopy(clipboard.primaryClip, value).description.timestamp
            assertThrows(AssertionError::class.java) { requireNoOwnedClip(clipboard) }
        }
        awaitClipboardFocus()
        rule.waitUntil(5_000L) { System.currentTimeMillis() > firstTimestamp }
        rule.runOnUiThread {
            clipboard.setPrimaryClip(ClipData.newPlainText("Replacement fixture", value))
            val replacement = requireNotNull(clipboard.primaryClip)
            val replacementTimestamp = replacement.description.timestamp
            try {
                assertTrue(replacementTimestamp > firstTimestamp)
                retireOwnedClip(clipboard)
                val after = clipboard.primaryClip
                assertEquals(value, clipText(after))
                assertEquals(replacementTimestamp, after?.description?.timestamp)
            } finally {
                // This test itself injected the replacement as a separate writer control.
                ownedGenerations[value] = generation(replacement)
            }
        }
    }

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
        expectCopy(hash)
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
        val expected = "Normal limits active\nEffective download · 1025 B/s\nEffective upload · Unlimited\n" +
            "Saved limits for the inactive mode are unavailable from this client."
        expectCopy(expected)
        rule.onNodeWithText("Copy exact bandwidth limits").performClick()
        awaitClipboard(expected)
    }

    @Test fun ordinaryProseCopiesAnExactNativeSubstring() = copyProse("café", CopyAction.VISIBLE)

    @Test fun accessibleSelectionCopyWritesAnExactNativeSubstring() = copyProse("naïve", CopyAction.ACCESSIBILITY)

    @Test fun androidAccessibilitySelectAllCopiesExactMultilineText() {
        val text = "Before café 雪\nAfter naïve Ω"
        rule.setContent {
            ChunksTheme {
                val clipboard = rememberInformationClipboard(text, sensitive = true) { true }
                Column(Modifier.padding(48.dp)) { SelectableInformation(clipboard) { Text(text) } }
            }
        }
        awaitClipboardFocus()
        performAndroidAccessibilityAction("Select all text")
        expectCopy(text)
        performAndroidAccessibilityAction("Copy selected text")
        awaitClipboard(text)
    }

    @Test fun floatingToolbarCopiesAnExactNativeSubstring() = copyProse("café", CopyAction.PLATFORM_TOOLBAR)

    @Test fun keyboardCopiesAnExactNativeSubstring() = copyProse("naïve", CopyAction.KEYBOARD)

    @Test fun editableComposeFieldKeepsCopyAndEditing() {
        val text = "Before café after"
        rule.setContent {
            ChunksTheme {
                var value by remember { mutableStateOf(TextFieldValue(text)) }
                Column(Modifier.padding(48.dp)) {
                    BasicTextField(value, { value = it }, Modifier.testTag("editable-fixture"))
                }
            }
        }
        val device = awaitClipboardFocus()
        val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
        expectCopy("Unrelated clipboard fixture")
        rule.runOnIdle {
            clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "Unrelated clipboard fixture"))
            rememberCopy(clipboard.primaryClip, "Unrelated clipboard fixture")
        }
        // The sentinel itself can open Android's clipboard preview. Verify
        // the app is foreground again before selecting and typing the real shortcut.
        awaitClipboardFocus()
        val node = rule.onNodeWithTag("editable-fixture")
        val start = text.indexOf("café")
        longPressWord(node, start + 1)
        assertEquals(TextRange(start, start + "café".length),
            node.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            val copy = findNativeCopy(device)
            assertNotNull("The editable field should expose the Android Copy action", copy)
            expectCopy("café")
            copy!!.click()
        } else {
            awaitClipboardFocus()
            expectCopy("café")
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        }
        awaitClipboard("café", requireSensitive = false)
        node.assertTextEquals(text, includeEditableText = true)
        val replacement = "Replaced résumé"
        node.performTextReplacement(replacement)
        node.assertTextEquals(replacement, includeEditableText = true)
        assertEquals(TextRange(replacement.length),
            node.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        awaitClipboardFocus()
        assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_V, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        node.assertTextEquals(replacement + "café", includeEditableText = true)
    }

    private enum class CopyAction { VISIBLE, ACCESSIBILITY, PLATFORM_TOOLBAR, KEYBOARD }

    private fun copyProse(expected: String, via: CopyAction) {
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
        longPressWord(node, text.indexOf(expected) + 1)
        val selectionActions = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions),
            useUnmergedTree = true)
        val action = selectionActions.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            .firstOrNull { it.label == "Copy selected text" }
        assertNotNull("The installed long press must select the displayed word", action)
        expectCopy(expected)
        if (via == CopyAction.VISIBLE) {
            rule.onNodeWithText("Copy selected text").assertHeightIsAtLeast(48.dp).performClick()
        } else if (via == CopyAction.PLATFORM_TOOLBAR) {
            // The platform toolbar can live in another interactive window. Observe both its
            // text and icon labels as Compose advances, with one real Android Copy dispatch.
            withInteractiveAccessibilityWindows {
                try {
                    val copy = findNativeCopy(device)
                    assertNotNull("Android should expose its selection Copy action", copy)
                    copy!!.click()
                } catch (failure: Throwable) {
                    runCatching { rule.recordClipboardFocusOwner(rule.activity, device, ClipboardFocusCase.INFORMATION) }
                    throw failure
                }
            }
        } else if (via == CopyAction.KEYBOARD) {
            assertTrue(device.pressKeyCode(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON))
        } else {
            performAndroidAccessibilityAction("Copy selected text")
        }
        awaitClipboard(expected)
    }

    // UiAutomation is shared across the instrumentation invocation. Restore
    // the exact flags even when locating/dispatching the action fails; retain
    // the original failure if teardown itself also fails.
    private inline fun <T> withInteractiveAccessibilityWindows(block: (UiAutomation) -> T): T {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val service = automation.serviceInfo
        val originalFlags = service.flags
        var primaryFailure: Throwable? = null
        try {
            service.flags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            automation.serviceInfo = service
            return block(automation)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                val current = automation.serviceInfo
                current.flags = originalFlags
                automation.serviceInfo = current
                assertEquals("Restore exact UiAutomation flags", originalFlags, automation.serviceInfo.flags)
            } catch (cleanup: Throwable) {
                val earlier = primaryFailure
                if (earlier == null) throw cleanup else earlier.addSuppressed(cleanup)
            }
        }
    }

    @Test fun interactiveAccessibilityFlagsAreRestoredEvenWhenTheActionFails() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val original = automation.serviceInfo.flags
        val expected = AssertionError("Synthetic accessibility action failure")
        val outcome = runCatching {
            withInteractiveAccessibilityWindows { active ->
                assertTrue(active.serviceInfo.flags and
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS != 0)
                throw expected
            }
        }
        assertSame(expected, outcome.exceptionOrNull())
        assertEquals(original, automation.serviceInfo.flags)
        assertTrue("Teardown must not fail", expected.suppressed.isEmpty())
    }

    private fun performAndroidAccessibilityAction(label: String) = withInteractiveAccessibilityWindows { automation ->
        val ownPackage = rule.activity.packageName

        fun find(node: AccessibilityNodeInfo?): Pair<AccessibilityNodeInfo, Int>? {
            node ?: return null
            if (node.packageName?.toString() == ownPackage && node.isEnabled) {
                node.actionList.firstOrNull { it.label?.toString() == label }?.let { return node to it.id }
            }
            repeat(node.childCount) { index ->
                find(node.getChild(index))?.let { return it }
            }
            return null
        }

        var target: Pair<AccessibilityNodeInfo, Int>? = null
        rule.waitUntil(10_000) {
            target = find(automation.rootInActiveWindow)
                ?: automation.windows.firstNotNullOfOrNull { find(it.root) }
            target != null
        }
        val (node, actionId) = requireNotNull(target)
        assertTrue("Android accessibility must dispatch the displayed action", node.performAction(actionId))
    }

    private fun longPressWord(node: SemanticsNodeInteraction, characterIndex: Int) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val midpoint = layouts.single().getBoundingBox(characterIndex).center
        // The installed Compose test dispatcher drives long-press time. Keep the pointer
        // down across the timeout before delivering the release and opening the toolbar.
        val previousAutoAdvance = rule.mainClock.autoAdvance
        rule.mainClock.autoAdvance = false
        try {
            node.performTouchInput { down(midpoint) }
            rule.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout().toLong() + 150L)
            node.performTouchInput { up() }
        } finally {
            rule.mainClock.autoAdvance = previousAutoAdvance
        }
    }

    private fun findNativeCopy(device: UiDevice): UiObject2? {
        val copyLabel = Pattern.compile("^copy$", Pattern.CASE_INSENSITIVE)
        fun visibleCopy(): UiObject2? {
            var copy: UiObject2? = null
            try {
                rule.waitUntil(8_000L) {
                    copy = device.findObject(By.text(copyLabel)) ?: device.findObject(By.desc(copyLabel))
                    copy != null
                }
            } catch (_: androidx.compose.ui.test.ComposeTimeoutException) {
                return null
            }
            return copy
        }
        return visibleCopy() ?: device.findObject(By.desc(Pattern.compile("(?i)more options")))?.let { overflow ->
            overflow.click()
            visibleCopy()
        }
    }

    private fun awaitClipboardFocus(): UiDevice {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        return ForegroundFocusWitness.atBoundary(
            ForegroundFocusWitness.Stage.INFORMATION_CLIPBOARD_FOCUS, device,
            InstrumentationRegistry.getInstrumentation().targetContext.packageName,
            { rule.activity.hasWindowFocus() }
        ) {
            // A previous instrumented case may leave Android's clipboard preview.
            // Preserve the real foreground precondition before any gesture or write.
            device.wait(Until.gone(By.res("com.android.systemui", "clipboard_overlay")), 8_000L)
            var dismissedExactSystemAnr = false
            var nextProbe = 0L
            try {
                rule.waitUntil(15_000L) {
                    val focused = rule.activity.hasWindowFocus()
                    val now = SystemClock.elapsedRealtime()
                    if (!focused && !dismissedExactSystemAnr && now >= nextProbe) {
                        nextProbe = now + 500L
                        dismissedExactSystemAnr = dismissExactUnrelatedSystemAnr(device)
                    }
                    focused
                }
            } catch (failure: Throwable) {
                runCatching { rule.recordClipboardFocusOwner(rule.activity, device, ClipboardFocusCase.INFORMATION) }
                throw failure
            }
            device
        }
    }

    private fun awaitClipboard(expected: String, requireSensitive: Boolean = true) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ForegroundFocusWitness.atBoundary(
            ForegroundFocusWitness.Stage.INFORMATION_CLIPBOARD_READ, UiDevice.getInstance(instrumentation),
            instrumentation.targetContext.packageName, { rule.activity.hasWindowFocus() }
        ) {
            val clipboard = rule.activity.getSystemService(ClipboardManager::class.java)
            var readback: ClipData? = null
            rule.waitUntil(5_000L) {
                readback = freshClip(clipboard.primaryClip, expected)
                readback != null
            }
            rule.runOnIdle {
                val observed = rememberCopy(readback, expected)
                val current = clipboard.primaryClip
                assertTrue("The observed clipboard generation changed before verification",
                    current != null && clipText(current) == expected && generation(current) == generation(observed))
                if (requireSensitive) {
                    assertTrue(observed.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                }
            }
        }
    }

}
