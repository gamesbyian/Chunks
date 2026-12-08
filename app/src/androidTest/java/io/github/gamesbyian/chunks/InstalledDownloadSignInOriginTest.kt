package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledDownloadSignInOriginTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun savedSiteCopyContainsOnlyTheExactCanonicalOrigin() {
        val activity = rule.activity
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val store = DownloadSignInStore(activity)
        val origin = "https://private-download.example:8443"
        val syntheticValue = "Bearer synthetic-identity-only"
        val action = hasText("Copy site address for private-download.example:8443") and hasClickAction()
        assertTrue(store.entries().isEmpty())
        try {
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
            LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.PRIVACY.tag))
            fun fill(field: String, value: String) =
                LazyComposeActions.replaceText(rule, hasTestTag("$DOWNLOAD_SIGNIN_TAG.$field"), value)
            fill("site", "https://Private-Download.Example:8443/private?source=temporary#fragment")
            fill("name", "Authorization")
            fill("value", syntheticValue)
            LazyComposeActions.activateOnce(rule, hasTestTag("$DOWNLOAD_SIGNIN_TAG.save"))
            rule.waitUntil(15_000) {
                if (!activity.hasWindowFocus() && listOf(
                        "Pixel Launcher isn't responding", "Messages isn't responding"
                    ).any { device.findObject(By.text(it)) != null }) {
                    device.findObject(By.text("Wait"))?.click()
                }
                store.hasUniqueOrigin(origin) && activity.hasWindowFocus()
            }
            LazyComposeActions.activateOnce(rule, action)
            val clipboard = activity.getSystemService(ClipboardManager::class.java)
            rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == origin }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            val saved = store.lookup(origin, 0L) as DownloadSignInLookup.Usable
            assertEquals(DownloadSignIn(origin, DownloadSignIn.Kind.HEADER, "Authorization", syntheticValue), saved.signIn)
            LazyComposeActions.activateOnce(rule, hasTestTag("$DOWNLOAD_SIGNIN_TAG.remove.private-download.example:8443"))
            rule.waitUntil(12_000) { !store.hasUniqueOrigin(origin) && rule.onAllNodes(action).fetchSemanticsNodes().isEmpty() }
            assertEquals(origin, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            store.remove(origin)
        }
    }
}
