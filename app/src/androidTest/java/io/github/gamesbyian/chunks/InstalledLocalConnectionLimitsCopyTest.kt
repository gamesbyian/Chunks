package io.github.gamesbyian.chunks

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledLocalConnectionLimitsCopyTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun copyReadsTheActualLibtorrentLimitsAndRefusesAStaleObservation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val engine = LocalEngineHolder.get(context)
        val store = LocalConnectionPresetStore(context)
        val initial = store.read()
        val originalLimits = engine.connectionLimits()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val copy = hasText("Copy current connection limits") and hasClickAction()
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        try {
            assertEquals(LocalConnectionPreset.STANDARD, initial.first)
            ActivityScenario.launch<MainActivity>(intent).use {
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                LazyComposeActions.activateOnce(rule, hasTestTag(OptionsCategory.SEEDING.tag))
                LazyComposeActions.activateOnce(rule, hasTestTag("$CONNECTION_TAG.lighter"))
                rule.waitUntil(15_000) {
                    engine.connectionLimits() == LocalConnectionPreset.LIGHTER.limits &&
                        store.read().first == LocalConnectionPreset.LIGHTER &&
                        rule.onAllNodes(hasText("The engine now uses 60 connections, 4 upload slots.")).fetchSemanticsNodes().isNotEmpty()
                }
                val prefix = "Saved preset · Lighter on this device\nThe engine now uses "
                LazyComposeActions.activateOnce(rule, copy)
                rule.waitUntil(12_000) {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "${prefix}60 connections, 4 upload slots."
                }
                assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
                assertEquals(LocalConnectionPreset.LIGHTER.limits, engine.connectionLimits())
                val stale = requireNotNull(rule.onNode(copy).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                val sentry = "Unrelated clipboard text"
                rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", sentry)) }
                assertEquals(LocalConnectionPreset.MORE.limits, engine.setConnectionLimits(LocalConnectionPreset.MORE.limits))
                rule.runOnIdle { stale() }
                rule.waitUntil(15_000) {
                    rule.onAllNodes(hasText("The engine now uses 400 connections, 12 upload slots.")).fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(sentry, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                LazyComposeActions.activateOnce(rule, copy)
                rule.waitUntil(12_000) {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "${prefix}400 connections, 12 upload slots."
                }
                assertEquals(LocalConnectionPreset.LIGHTER, store.read().first)
                assertEquals(LocalConnectionPreset.MORE.limits, engine.connectionLimits())
                val stillOpen = requireNotNull(rule.onNode(copy).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
                rule.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", sentry)) }
                val search = hasText("Search options") and hasSetTextAction()
                LazyComposeActions.replaceText(rule, search, "connections")
                rule.waitUntil(12_000) { rule.onAllNodes(copy).fetchSemanticsNodes().isEmpty() }
                rule.runOnIdle { stillOpen() }
                assertEquals(sentry, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                LazyComposeActions.replaceText(rule, search, "")
                LazyComposeActions.activateOnce(rule, hasTestTag("$CONNECTION_TAG.revert"))
                rule.waitUntil(15_000) { engine.connectionLimits() == LocalConnectionPreset.STANDARD.limits }
                assertTrue(requireNotNull(engine.completeIdentityInventory()).isEmpty())
            }
        } finally {
            engine.setConnectionLimits(originalLimits)
            assertTrue(store.write(initial.first, initial.second))
        }
    }
}
