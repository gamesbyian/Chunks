package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledArchiveTimingCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun unavailableWorkerReportsSavedTimingAndHidesReviewWhenSearching() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val settings = LocalArchiveAutomaticSettings(context)
        val previous = settings.read()
        val saved = LocalArchiveAutomaticSettings.Values(enabled = true, early = true)
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val copy = hasText("Copy archive timing settings") and hasClickAction()
        val expected = "Local RAR worker · Unavailable\nSaved automatic extraction · On\nSaved early extraction · On\n" +
            "Timing for approved transfers · Unavailable in this build"
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertFalse(LocalRarAndroidWorker.packaged(context))
        try {
            assertTrue(settings.save(saved))
            ActivityScenario.launch<MainActivity>(intent).use {
                fun action(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.DOWNLOADS.tag))
                action("Review archive timing settings")
                rule.onNode(hasText(expected)).assertExists()
                rule.onNode(hasText("Auto-extract archives")).assertIsNotEnabled()
                LazyComposeActions.activateOnce(rule, copy)
                rule.waitUntil(12_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                val sentry = "An unrelated clipboard value"
                rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", sentry)) }
                assertTrue(settings.save(saved.copy(early = false)))
                LazyComposeActions.activateOnce(rule, copy)
                assertEquals(sentry, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                assertTrue(settings.save(saved))
                val search = hasText("Search options") and hasSetTextAction()
                LazyComposeActions.replaceText(rule, search, "archive")
                rule.waitUntil(12_000) { rule.onAllNodes(copy).fetchSemanticsNodes().isEmpty() }
                assertEquals(sentry, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                LazyComposeActions.replaceText(rule, search, "")
                rule.onNode(copy).assertDoesNotExist()
                assertEquals(saved, settings.read())
            }
        } finally {
            assertTrue(settings.save(previous))
        }
    }
}
