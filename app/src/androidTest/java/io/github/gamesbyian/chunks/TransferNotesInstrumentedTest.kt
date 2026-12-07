package io.github.gamesbyian.chunks

import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.core.content.IntentCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android preferences and the production editor; no remote/network fixtures required. */
@RunWith(AndroidJUnit4::class)
class TransferNotesInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun waitText(text: String) {
        rule.waitUntil(10_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun saveReopenAndClearNotesWithoutCrossingClientScope() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TransferNotesStore(context)
        val hash = "61".repeat(20)
        val local = TransferCollectionStore.LOCAL_ENGINE_SCOPE
        val remote = "https://test.invalid/RPC2\u0000private-note-native"
        val selected = mutableStateOf(local)
        try {
            store.save(local, hash, store.read(local, hash).text, "")
            store.save(remote, hash, store.read(remote, hash).text, "")
            rule.setContent {
                ChunksTheme {
                    Column(Modifier.verticalScroll(rememberScrollState()).imePadding()) {
                        TransferNotesSection(selected.value, hash)
                    }
                }
            }
            waitText("No private note")
            rule.onNodeWithText("Edit private note").performScrollTo().performClick()
            rule.onNodeWithTag("private-transfer-note-input").performTextInput("Local note")
            rule.onNodeWithText("Save private note").performScrollTo().performClick()
            waitText("Private note saved.")
            assertEquals("Local note", TransferNotesStore(context).read(local, hash).text)

            rule.runOnIdle { selected.value = remote }
            waitText("No private note")
            rule.onNodeWithText("Local note").assertDoesNotExist()
            rule.onNodeWithText("Edit private note").performScrollTo().performClick()
            rule.onNodeWithTag("private-transfer-note-input").performTextInput("Remote note")
            rule.onNodeWithText("Save private note").performScrollTo().performClick()
            waitText("Private note saved.")
            assertEquals("Remote note", TransferNotesStore(context).read(remote, hash).text)

            rule.runOnIdle { selected.value = local }
            waitText("Local note")
            rule.onNodeWithText("Remote note").assertDoesNotExist()
            rule.onNodeWithText("Edit private note").performScrollTo().performClick()
            rule.onNodeWithTag("private-transfer-note-input").performTextClearance()
            rule.onNodeWithText("Save empty note (clear)").performScrollTo().performClick()
            waitText("Private note cleared.")
            assertEquals("", TransferNotesStore(context).read(local, hash).text)
            assertEquals("Remote note", TransferNotesStore(context).read(remote, hash).text)
        } finally {
            store.save(local, hash, store.read(local, hash).text, "")
            store.save(remote, hash, store.read(remote, hash).text, "")
        }
    }

    @Test fun reviewedShareUsesTheRealReadOnlyProviderAndStopsWhenTheClientOptInIsRevoked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TransferNotesStore(context)
        val hash = "62".repeat(20)
        val scope = "https://test.invalid/RPC2\u0000private-note-share-native"
        val note = "First private line – exact bytes\nSecond line"
        val opened = AtomicReference<Intent?>()
        val capture = object : ContextWrapper(rule.activity) {
            override fun startActivity(intent: Intent) { opened.set(intent) }
        }
        try {
            assertTrue(store.setSharingAllowed(scope, false))
            val saved = store.save(scope, hash, store.read(scope, hash).text, note)
            assertEquals(TransferNotesStore.SaveStatus.VERIFIED, saved.status)
            rule.setContent {
                CompositionLocalProvider(LocalContext provides capture) {
                    ChunksTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            TransferNotesSection(scope, hash)
                        }
                    }
                }
            }
            val enable = "Allow note sharing for this client"
            val review = "Review note sharing…"
            val share = "Choose app to share note"
            waitText(enable)
            rule.onNodeWithText(review).assertDoesNotExist()
            rule.onNodeWithText(enable).performScrollTo().performClick()
            waitText(review)
            rule.onNodeWithText(review).performScrollTo().performClick()
            assertTrue(store.setSharingAllowed(scope, false))
            rule.onNodeWithText(share).performScrollTo().performClick()
            waitText("The note or sharing permission changed. Review the saved note again.")
            assertNull(opened.get())
            rule.onNodeWithText(enable).performScrollTo().performClick()
            waitText(review)
            rule.onNodeWithText(review).performScrollTo().performClick()
            rule.onNodeWithText(share).performScrollTo().performClick()
            rule.waitUntil(10_000) { opened.get() != null }
            val chooser = requireNotNull(opened.get())
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val sent = requireNotNull(IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java))
            assertEquals(Intent.ACTION_SEND, sent.action)
            assertEquals("text/plain", sent.type)
            assertTrue(sent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertFalse(sent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0)
            val uri = requireNotNull(IntentCompat.getParcelableExtra(sent, Intent.EXTRA_STREAM, Uri::class.java))
            val output = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            assertArrayEquals(note.toByteArray(), output)
            assertEquals(note, store.read(scope, hash).text)
        } finally {
            store.setSharingAllowed(scope, false)
            store.save(scope, hash, store.read(scope, hash).text, "")
        }
    }
}
