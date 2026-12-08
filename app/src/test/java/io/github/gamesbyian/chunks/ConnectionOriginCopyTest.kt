package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ConnectionOriginCopyTest {
    @get:Rule val rule = createComposeRule()

    @Test fun connectionOriginRefusesMalformedOrNonWebAddressesAndKeepsIpAndPort() {
        assertEquals("http://[::1]:8080", connectionClipboardOrigin("http://[::1]:8080/secret?token=hidden"))
        assertEquals("HTTPS://Example.test", connectionClipboardOrigin("HTTPS://Example.test/path"))
        assertNull(connectionClipboardOrigin("file:///private/path"))
        assertNull(connectionClipboardOrigin("https://name:token@bad host/?secret"))
        assertNull(connectionClipboardOrigin("https://example.test:70000/"))
        assertNull(connectionClipboardOrigin("https://example.test:0/"))
    }

    @Test fun nativeClipboardReceivesOnlyTheVisibleOriginAndStaleProfileCannotWrite() {
        val initial = "https://login:password@example.test:8443/secret-path?token=hidden#secret-fragment"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val native = context.getSystemService(ClipboardManager::class.java)
        val authorized = mutableStateOf(true)
        rule.setContent {
            ChunksTheme { Column { ConnectionOriginCopy("saved-account", initial) { authorized.value } } }
        }
        val origin = "https://example.test:8443"
        rule.onNodeWithText(origin).assertExists()
        rule.onNodeWithText(initial).assertDoesNotExist()
        val copy = rule.onNodeWithText("Copy connection origin")
        copy.performClick()
        rule.runOnIdle {
            assertEquals(origin, native.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(native.primaryClipDescription?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
            native.setPrimaryClip(ClipData.newPlainText("Test", "unchanged"))
            authorized.value = false
        }
        copy.performClick()
        rule.runOnIdle { assertEquals("unchanged", native.primaryClip?.getItemAt(0)?.text?.toString()) }
    }
}
