package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed Android clipboard Item.uri and multiple-item contracts.
 * All evidence is foreground, source-only: no network, provider read or Add.
 */
@RunWith(AndroidJUnit4::class)
class ClipboardUriIntakeInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val owner = "Chunks URI fixture ${UUID.randomUUID()}"
    private val publishedLabels = mutableSetOf<String>()

    private fun ownsClipboard(manager: ClipboardManager): Boolean =
        manager.primaryClipDescription?.label?.toString()?.let(publishedLabels::contains) == true

    @After fun clearOnlyOwnedClipboard() {
        if (publishedLabels.isEmpty()) return
        rule.waitUntil(5_000) { rule.activity.hasWindowFocus() }
        rule.runOnUiThread {
            assertTrue("Clipboard cleanup requires the owning Activity's focus", rule.activity.hasWindowFocus())
            val manager = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            if (ownsClipboard(manager)) manager.clearPrimaryClip()
            assertTrue("An owned URI fixture remains on the clipboard", !ownsClipboard(manager))
        }
    }

    @Test fun focusWitnessDistinguishesARealDialogInTheSameApp() {
        val showDialog = mutableStateOf(false)
        rule.setContent {
            Box(Modifier.fillMaxSize())
            if (showDialog.value) Dialog(onDismissRequest = {}) { Box(Modifier.size(48.dp)) }
        }
        rule.waitUntil(15_000) { rule.runOnUiThread { rule.activity.hasWindowFocus() } }
        rule.runOnIdle { showDialog.value = true }
        rule.waitUntil(5_000) {
            rule.runOnUiThread {
                val root = rule.activity.window.decorView
                root.isAttachedToWindow && !root.hasWindowFocus() &&
                    WindowInspector.getGlobalWindowViews().any { it !== root && it.hasWindowFocus() }
            }
        }
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        rule.recordClipboardFocusOwner(rule.activity, device, ClipboardFocusCase.URI)
        rule.runOnIdle { showDialog.value = false }
        rule.waitUntil(5_000) { rule.runOnUiThread { rule.activity.hasWindowFocus() } }
    }

    @Test fun singleCopiedUriPrefillsButAmbiguousOrUnrelatedUrisNeverDo() {
        // This test owns only the Android clipboard contract, not Chunks'
        // navigation/background initialization. A minimal foreground Activity
        // avoids unrelated MainActivity focus/launcher races; never proceed
        // without a genuinely focused Android window.
        rule.setContent { Box(Modifier.fillMaxSize()) }
        // API35 CI has repeatedly shown an unrelated Pixel Launcher ANR
        // stealing focus before this clipboard test starts. Dismiss ONLY its
        // exact "Wait" control, at most once; never a Chunks crash, privacy
        // prompt, or arbitrary overlay. The real foreground-focus assertion
        // remains mandatory before any clipboard read or Add decision.
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        var dismissedLauncherAnr = false
        var nextProbeAt = 0L
        try {
            rule.waitUntil(30_000) {
                if (rule.activity.hasWindowFocus()) true else {
                    val now = SystemClock.elapsedRealtime()
                    if (!dismissedLauncherAnr && now >= nextProbeAt) {
                        nextProbeAt = now + 500L
                        if (device.findObject(By.text("Pixel Launcher isn't responding")) != null) {
                            val wait = device.findObject(By.text("Wait"))
                            if (wait != null)
                                dismissedLauncherAnr = runCatching { wait.click(); true }.getOrDefault(false)
                        }
                    }
                    false
                }
            }
        } catch (failure: Throwable) {
            runCatching { rule.recordClipboardFocusOwner(rule.activity, device, ClipboardFocusCase.URI) }
            // Keep the foreground assertion strict. A bounded boolean-only
            // failure fingerprint separates a real target focus failure from
            // the external emulator Launcher ANR without publishing UI text,
            // clipboard contents, private torrent URIs or arbitrary packages.
            val targetFront = runCatching {
                device.currentPackageName == rule.activity.packageName
            }.getOrNull()
            val launcherAnr = runCatching {
                device.findObject(By.text("Pixel Launcher isn't responding")) != null
            }.getOrNull()
            val targetAnr = runCatching {
                device.findObject(By.text("Chunks isn't responding")) != null
            }.getOrNull()
            val targetFocused = runCatching { rule.activity.hasWindowFocus() }.getOrNull()
            Log.e("ChunksClipboardFocus",
                "required-focus-failed targetFocused=$targetFocused " +
                    "targetPackageForeground=$targetFront pixelLauncherAnr=$launcherAnr " +
                    "targetAnr=$targetAnr launcherAnrDismissed=$dismissedLauncherAnr")
            if (failure !is androidx.compose.ui.test.ComposeTimeoutException) throw failure
            throw AssertionError(
                "Installed clipboard journey did not acquire Chunks window focus; " +
                    "targetFocused=${targetFocused ?: "unavailable"}; " +
                    "targetPackageForeground=${targetFront ?: "unavailable"}; " +
                    "pixelLauncherAnr=${launcherAnr ?: "unavailable"}; " +
                    "targetAnr=${targetAnr ?: "unavailable"}; " +
                    "launcherAnrDismissed=$dismissedLauncherAnr. No clipboard read or transfer write was attempted.\n" +
                    "CHUNKS_SAFE_DIAG clipboard-focus targetFocused=${targetFocused ?: "unavailable"} " +
                    "targetPackageForeground=${targetFront ?: "unavailable"} " +
                    "pixelLauncherAnr=${launcherAnr ?: "unavailable"} " +
                    "targetAnr=${targetAnr ?: "unavailable"} launcherAnrDismissed=$dismissedLauncherAnr",
                failure)
        }
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40) + "&dn=ClipboardUri"
        val torrentLink = "https://example.org/releases/test.torrent"
        val manager = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        var fixture = 0
        // One additional recovery for the entire read sequence, not one per
        // fixture. A launcher ANR can steal focus after the initial check.
        var recoveredReadLauncherAnr = false
        var nextReadProbeAt = 0L
        fun evaluate(clip: ClipData): Pair<String?, String?> {
            fixture++
            val label = "$owner $fixture"
            val description = ClipDescription(label, Array(clip.description.mimeTypeCount) {
                clip.description.getMimeType(it)
            })
            val ownedClip = ClipData(description, clip.getItemAt(0))
            for (index in 1 until clip.itemCount) ownedClip.addItem(clip.getItemAt(index))
            rule.runOnUiThread {
                publishedLabels += label
                manager.setPrimaryClip(ownedClip)
            }
            // Clipboard changes cause asynchronous Android window/clipboard UI
            // work. Let those events run between fixtures, and require real
            // foreground focus for EACH read, not only before the entire batch.
            // The production read itself is invoked exactly once, never polled.
            rule.waitForIdle()
            try {
                rule.waitUntil(5_000) {
                    val focused = rule.activity.hasWindowFocus()
                    val now = SystemClock.elapsedRealtime()
                    if (!focused && !recoveredReadLauncherAnr && now >= nextReadProbeAt) {
                        nextReadProbeAt = now + 500L
                        // Reuse the narrowly scoped system-dialog helper only
                        // for the exact launcher ANR observed in this journey.
                        // Neither a clipboard write nor a read is retried.
                        if (device.findObject(By.res("android", "alertTitle"))?.text ==
                            "Pixel Launcher isn't responding") {
                            recoveredReadLauncherAnr = dismissExactUnrelatedSystemAnr(device)
                        }
                    }
                    focused
                }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                // #1699: say which kind of window held focus, never its title,
                // package or any clipboard content. The 5 s boundary is unchanged.
                val focus = focusedWindowKind(device, rule.activity.packageName)
                ForegroundFocusWitness.record(ForegroundFocusWitness.Stage.CLIPBOARD_URI_READ, device,
                    rule.activity.packageName) { rule.activity.hasWindowFocus() }
                Log.e("ChunksClipboardFocus", "per-read-focus-failed fixture=$fixture focus=$focus")
                throw AssertionError("Clipboard fixture $fixture: Activity did not regain window focus within 5 s.\n" +
                    "CHUNKS_SAFE_DIAG clipboard-read-focus fixture=$fixture focus=$focus", timeout)
            }
            var raw: String? = null
            rule.runOnUiThread {
                org.junit.Assert.assertTrue("Every clipboard read requires a focused Activity",
                    rule.activity.hasWindowFocus())
                raw = ClipboardMagnetPrefill.readText(rule.activity)
            }
            return raw to ClipboardMagnetPrefill.decide(
                enabled = true, currentDraft = "", otherSourcePresent = false, clipText = raw)
        }

        // A real URI-list ClipData.Item has no CharSequence text.
        assertEquals(magnet to magnet,
            evaluate(ClipData.newRawUri("magnet", Uri.parse(magnet))))
        assertEquals(torrentLink to torrentLink,
            evaluate(ClipData.newRawUri("torrent", Uri.parse(torrentLink))))

        // Text clips continue to work, including an HTTPS torrent link.
        assertEquals(magnet to magnet, evaluate(ClipData.newPlainText("magnet", magnet)))
        assertEquals(torrentLink to torrentLink,
            evaluate(ClipData.newPlainText("torrent", torrentLink)))

        // Content providers are not opened, coerced or mistaken for
        // .torrent sources just because their URI ends with .torrent.
        assertEquals(null to null, evaluate(ClipData.newRawUri(
            "provider", Uri.parse("content://documents.example/share/file.torrent"))))
        assertEquals(null to null, evaluate(ClipData.newRawUri(
            "insecure", Uri.parse("http://example.org/file.torrent"))))

        // Never silently select a first source from ambiguous clipboard
        // material. The person may copy one source explicitly instead.
        val multipleTexts = ClipData.newPlainText("first", magnet).apply {
            addItem(ClipData.Item(torrentLink))
        }
        assertEquals(null to null, evaluate(multipleTexts))
        val multipleUris = ClipData.newRawUri("first", Uri.parse(magnet)).apply {
            addItem(ClipData.Item(Uri.parse(torrentLink)))
        }
        assertEquals(null to null, evaluate(multipleUris))

        // A prior typed draft or external Share always overrides the
        // eligible URI-list clipboard suggestion.
        val raw = evaluate(ClipData.newRawUri("magnet", Uri.parse(magnet))).first
        assertNull(ClipboardMagnetPrefill.decide(true, "existing", false, raw))
        assertNull(ClipboardMagnetPrefill.decide(true, "", true, raw))
    }

}
