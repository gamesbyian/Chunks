package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed app, real Android clipboard, app in the foreground: an empty
 * local Add takes a copied magnet as a draft and says where it came from.
 * Nothing is added; the Add tile is never pressed.
 */
@RunWith(AndroidJUnit4::class)
class ClipboardPrefillInstrumentedTest {
    // Queue frame continuations on the Compose test scheduler. The legacy eager
    // scheduler can resume Android ripple work on an IO completion thread.
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val fixtureLabel = "Chunks magnet fixture ${UUID.randomUUID()}"
    private val clipboard get() = rule.activity.getSystemService(ClipboardManager::class.java)
    private var publicationAttempted = false

    private fun ownsActiveClip() = clipboard.primaryClipDescription?.label?.toString() == fixtureLabel

    @After fun retireOwnedMagnet() {
        if (!publicationAttempted) return
        rule.waitUntil(5_000) { rule.activity.hasWindowFocus() }
        rule.runOnUiThread {
            org.junit.Assert.assertTrue("Clipboard verification requires owning Activity focus", rule.activity.hasWindowFocus())
            if (ownsActiveClip()) clipboard.clearPrimaryClip()
            assertFalse("The fixture magnet is still active after this test", ownsActiveClip())
        }
    }

    /** On timeout, name what was expected and what the screen showed instead. */
    private fun waitOrExplain(what: String, ms: Long, focusBoundary: Boolean = false, condition: () -> Boolean) {
        try {
            rule.waitUntil(ms, condition)
        } catch (timeout: Throwable) {
            if (focusBoundary) runCatching {
                val device = UiDevice.getInstance(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation())
                rule.recordClipboardFocusOwner(rule.activity, device, ClipboardFocusCase.MAGNET)
            }
            val shown = rule.onAllNodes(hasText("", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().mapNotNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString() }
                .take(40)
            // The CI receipt omits exception text; a screenshot in the uploaded atlas folder shows the state.
            // Retain only booleans in the screenshot name; never export clipboard contents.
            var diagnosis = ""
            rule.runOnUiThread {
                diagnosis = "-enabled-${ClipboardMagnetPrefill.enabled(rule.activity)}" +
                    "-focus-${rule.activity.hasWindowFocus()}" +
                    "-usable-${ClipboardMagnetPrefill.decide(true, "", false, AddSourceClipboard.suggestion(rule.activity)) != null}" +
                    "-intent-source-${rule.activity.intent?.let { it.data != null || it.hasExtra(android.content.Intent.EXTRA_STREAM) || it.hasExtra(android.content.Intent.EXTRA_TEXT) } == true}"
            }
            runCatching { saveDiagnostic("clipboard-diagnostic-" + what.replace(Regex("[^a-z]+"), "-") + diagnosis) }
            throw AssertionError("Waited for $what; screen showed: $shown", timeout)
        }
    }

    private fun saveDiagnostic(name: String) {
        val image = rule.onNode(androidx.compose.ui.test.isRoot()).captureToImage().asAndroidBitmap()
        saveBitmap(name, image)
        // A composed background Activity can lack focus because another system
        // window is on top. Keep the full installed display as well as the app
        // root, so a recurring pre-write focus failure can be diagnosed. These
        // controlled PR fixtures contain no protected credentials/clipboard.
        runCatching {
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                .uiAutomation.takeScreenshot()?.let { saveBitmap("$name-system-window", it) }
        }
    }

    private fun saveBitmap(name: String, image: android.graphics.Bitmap) {
        val resolver = rule.activity.contentResolver
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                android.os.Environment.DIRECTORY_PICTURES + "/ChunksAddAtlas")
        }
        val uri = resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        resolver.openOutputStream(uri)?.use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun copiedMagnetPrefillsTheForegroundLocalAdd() {
        val link = "magnet:?xt=urn:btih:" + "f".repeat(40) + "&dn=Installed%20clipboard"
        // The canonical app launches Transfers-first and always exposes the
        // four-destination footer. The old local-pane gateway is no longer
        // part of the user journey; opening Add must work from Transfers itself.
        val transfersDestination = hasTestTag(ChunksSemantics.FOOTER_TRANSFERS)
        waitOrExplain("persistent Transfers destination", 30_000) {
            rule.onAllNodes(transfersDestination).fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNode(transfersDestination).performClick()
        rule.waitForIdle()
        // Real API35 snapshots show the unrelated system Pixel Launcher and
        // Messages ANR overlays can steal a healthy Chunks window's focus.
        // Allow only one *exact* system "Wait", and assert real focus before
        // any clipboard or Add action. Every product assertion is preserved. Never
        // override the enabled/usable clipboard or positive UI assertions.
        val device = UiDevice.getInstance(
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation())
        var unrelatedSystemDialogDismissed = false
        var nextDialogProbeAt = 0L
        waitOrExplain("foreground window focus", 15_000, focusBoundary = true) {
            if (rule.activity.hasWindowFocus()) true else {
                val now = SystemClock.elapsedRealtime()
                if (!unrelatedSystemDialogDismissed && now >= nextDialogProbeAt) {
                    nextDialogProbeAt = now + 500L
                    unrelatedSystemDialogDismissed = dismissExactUnrelatedSystemAnr(device)
                }
                false
            }
        }
        rule.runOnUiThread {
            org.junit.Assert.assertTrue("The app must own focus at the clipboard write", rule.activity.hasWindowFocus())
            org.junit.Assert.assertTrue("Clipboard prefill must be enabled for this journey", ClipboardMagnetPrefill.enabled(rule.activity))
            publicationAttempted = true
            clipboard.setPrimaryClip(ClipData.newPlainText(fixtureLabel, link))
        }
        rule.waitUntil(5_000) {
            rule.runOnUiThread {
                if (!rule.activity.hasWindowFocus()) return@runOnUiThread false
                val written = clipboard.primaryClip ?: return@runOnUiThread false
                written.description.label?.toString() == fixtureLabel &&
                    written.itemCount == 1 && written.getItemAt(0).text?.toString() == link
            }
        }

        rule.awaitFooter()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        // The connected-server chooser is a separate screen; make the
        // device choice explicit, and retain the original clipboard proof.
        if (rule.onAllNodesWithText("On this device").fetchSemanticsNodes().isNotEmpty())
            rule.onNodeWithText("On this device").performClick()
        // A valid prefill becomes the selected source, with editing available through Change source.
        waitOrExplain("the selected clipboard source", 10_000, focusBoundary = true) {
            rule.onAllNodes(hasText("Installed clipboard") and hasAnyAncestor(hasTestTag(ADD_CHOSEN_SOURCE)))
                .fetchSemanticsNodes().isNotEmpty()
        }
        waitOrExplain("the clipboard note", 5_000) {
            rule.onAllNodes(hasText("Filled from your clipboard. Nothing is added until you confirm."))
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithTag(ADD_CHANGE_SOURCE).performScrollTo().performClick()
        waitOrExplain("the exact clipboard magnet in the editor", 5_000) {
            rule.onAllNodes(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD) and hasSetTextAction() and hasText(link))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }
}
