package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.platform.ClipEntry
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class InformationClipboardTest {
    @Test fun nativeSelectionAndFullValuePreserveTextAndRejectRevokedDispatch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val system = context.getSystemService(ClipboardManager::class.java)
        val exactText = " cafe\u0301\n雪 " + "🧩".repeat(500) + " "
        var authorized = true
        val privateClipboard = InformationClipboard(context, sensitive = true) { authorized }
        privateClipboard.copy(exactText)
        assertEquals(exactText, system.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(system.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))

        val selected = ClipEntry(ClipData.newPlainText("Selection", "cafe\u0301\n雪"))
        privateClipboard.setClipEntry(selected)
        assertEquals("cafe\u0301\n雪", system.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(system.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))

        val publicClipboard = InformationClipboard(context, sensitive = false) { true }
        publicClipboard.copy("Unrelated text")
        authorized = false
        privateClipboard.setClipEntry(selected)
        authorized = true
        privateClipboard.dispose()
        privateClipboard.copy(exactText)
        assertEquals("Unrelated text", system.primaryClip!!.getItemAt(0).text.toString())
        assertFalse(system.primaryClipDescription!!.extras?.getBoolean("android.content.extra.IS_SENSITIVE")
            ?: false)
    }
}
