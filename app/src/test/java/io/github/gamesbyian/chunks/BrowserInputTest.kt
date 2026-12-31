package io.github.gamesbyian.chunks

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class BrowserInputTest {
    @get:Rule val rule = createComposeRule()

    @Test fun remotePasteUsesOnlyOneLiteralClipboardSource() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val manager = requireNotNull(context.getSystemService(android.content.ClipboardManager::class.java))
        val uri = android.net.Uri.parse("http://example.test/source")
        manager.setPrimaryClip(android.content.ClipData.newRawUri("link", uri))
        assertEquals(uri.toString(), AddSourceClipboard.remoteText(context))
        val providerUri = android.net.Uri.parse("content://test.document/example")
        manager.setPrimaryClip(android.content.ClipData.newRawUri("document", providerUri))
        assertEquals(null, AddSourceClipboard.remoteText(context))
        val multi = android.content.ClipData.newPlainText("two links", uri.toString()).apply {
            addItem(android.content.ClipData.Item("https://example.test/other"))
        }
        manager.setPrimaryClip(multi)
        assertEquals(null, AddSourceClipboard.remoteText(context))
    }

    @Test fun localPasteReadsOneBoundedTextItemWithoutResolvingUris() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)!!
        val uri = android.net.Uri.parse("content://example.test/code")
        clipboard.setPrimaryClip(android.content.ClipData.newRawUri("link", uri))
        assertEquals(null, AddSourceClipboard.localText(context))
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("link", "a".repeat(140_001)))
        assertEquals(null, AddSourceClipboard.localText(context))
        val clip = android.content.ClipData.newPlainText("link", "  example  ")
        clipboard.setPrimaryClip(clip)
        assertEquals("example", AddSourceClipboard.localText(context))
        clip.addItem(android.content.ClipData.Item("other"))
        clipboard.setPrimaryClip(clip)
        assertEquals(null, AddSourceClipboard.localText(context))
    }

    @Test fun fieldOnlyReviewsExactCodeAndLinkWithAnAvailableLocalOwner() {
        val code = javaClass.getResource("/browser-peer-code.txt")!!.readText().trim()
        val field = mutableStateOf("")
        val available = mutableStateOf(true)
        val reviews = mutableListOf<String?>()
        rule.setContent {
            ChunksTheme {
                UniversalAddSourceSection(field.value, { field.value = it }, true, {}, { error("Network") }, {},
                    captureQrSource = { { true } }, localDraft = true,
                    onBrowserDefinition = if (available.value) { draft -> reviews.add(draft.preview.expectedHash) } else null)
            }
        }
        val review = rule.onNodeWithText("Review browser definition offline")
        rule.onNodeWithText("Paste browser peer code or link").assertExists()
        review.assertDoesNotExist()
        rule.runOnIdle { field.value = code.dropLast(3) }
        review.performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("The site is never opened.", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.runOnIdle {
            assertEquals(0, reviews.size)
            available.value = false
            field.value = code
        }
        review.assertDoesNotExist()
        rule.runOnIdle { available.value = true }
        for ((index, input) in listOf(code, "https://host/#$code").withIndex()) {
            rule.runOnIdle { field.value = input }
            rule.onNodeWithText("Paste browser peer code or link").assertDoesNotExist()
            review.performClick()
            rule.waitUntil(5_000) { reviews.size == index + 1 }
            rule.runOnIdle { assertEquals("01dd74b7f34b9ee6f8cce17fdfc2cf96d45f9e58", reviews.last()) }
        }
    }
}
