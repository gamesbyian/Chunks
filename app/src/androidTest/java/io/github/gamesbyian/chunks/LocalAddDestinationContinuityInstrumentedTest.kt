package io.github.gamesbyian.chunks

import android.content.Context
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Uses actual Android exclusive-file/write probes; Robolectric cannot grant this capability. */
@RunWith(AndroidJUnit4::class)
class LocalAddDestinationContinuityInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    private fun clickReady(text: String) {
        rule.waitUntil(20_000) {
            runCatching { rule.onNodeWithText(text).performScrollTo().assertIsEnabled() }.isSuccess
        }
        rule.onNodeWithText(text).performClick()
    }

    private fun awaitPlace() = rule.waitUntil(20_000) {
        rule.onAllNodesWithText("For this Add only. Saving a local default is a separate action.")
            .fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun oneTimeDestinationSubfolderAndStoppedChoiceSurviveNavigationAndRecreation() {
        val context = rule.activity.applicationContext
        val shortcuts = context.getSharedPreferences("local-place-shortcuts-v1", Context.MODE_PRIVATE)
        val previousRecent = shortcuts.getString("recent", null)
        val root = requireNotNull(context.getExternalFilesDir("Downloads"))
        val appPlace = LocalPlaceShortcuts.key(LocalDownloadPlace(LocalPlaceKind.APP_STORAGE, root, "", ""))
        val recent = (listOf(appPlace) + LocalPlaceShortcutStore(context).read().recent).distinct().take(8)
        val expectedRecent = JSONArray(recent).toString()
        var choiceDispatched = false
        AutoCloseable {
            if (choiceDispatched) {
                val current = shortcuts.getString("recent", null)
                if (current == expectedRecent && current != previousRecent) {
                    assertTrue("Restore the Local Add fixture's exact recent Place",
                        shortcuts.edit().putString("recent", previousRecent).commit())
                    assertTrue("Local Add teardown left its exact recent Place preference",
                        previousRecent == shortcuts.getString("recent", null))
                }
            }
        }.use {
            verifyDestination(onChoose = { choiceDispatched = true }) {
                // The one-time selection itself is synchronous. The picker remains disabled
                // until its separate shortcut commit and readback have returned from IO.
                rule.waitUntil(20_000) {
                    shortcuts.getString("recent", null) == expectedRecent &&
                        rule.onAllNodes(hasText("Use local default for this Add") and isEnabled())
                            .fetchSemanticsNodes().size == 1
                }
            }
        }
        assertTrue("Local Add teardown left its exact recent Place preference",
            previousRecent == shortcuts.getString("recent", null))
    }

    private fun verifyDestination(onChoose: () -> Unit, awaitRecentCommit: () -> Unit) {
        val prefs = rule.activity.getSharedPreferences("local-download-place", Context.MODE_PRIVATE)
        val oldKind = prefs.getString("default-kind", null)
        val oldRoot = prefs.getString("resolved-root", null)
        try {
            rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
            rule.waitUntil(20_000) {
                rule.onAllNodesWithText("Change download location").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Change download location").performScrollTo().performClick()
            val destination = rule.onNodeWithText("Chunks app folder").performScrollTo().assertIsEnabled()
            onChoose()
            destination.performClick()
            awaitRecentCommit()
            awaitPlace()
            rule.onNodeWithText("Optional local download subfolder").performScrollTo().performTextInput("chosen-once")
            rule.onNodeWithText("Start when added").performScrollTo()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            rule.onNodeWithText("Start when added").assertIsOff()
            rule.onNodeWithText("Magnet or torrent link").performScrollTo()
                .performTextInput("magnet:?xt=urn:btih:" + "b".repeat(40))
            val optionsSearch = hasText("Search options") and hasSetTextAction()
            val addSource = hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)
            fun awaitScreen(expected: SemanticsMatcher, previous: SemanticsMatcher) {
                rule.waitUntil(20_000) {
                    val nodes = rule.onAllNodes(expected or previous)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    nodes.count(expected::matches) == 1 && nodes.none(previous::matches)
                }
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS), scrollToTarget = false)
            awaitScreen(optionsSearch, addSource)
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_ADD), scrollToTarget = false)
            awaitScreen(addSource, optionsSearch)
            awaitPlace()
            rule.onNodeWithText("Optional local download subfolder").assertTextContains("chosen-once")
            rule.onNodeWithText("Start when added").assertIsOff()
            org.junit.Assert.assertEquals("A one-time choice must not persist", oldKind, prefs.getString("default-kind", null))
            rule.activityRule.scenario.recreate()
            awaitPlace()
            rule.onNodeWithText("Optional local download subfolder").assertTextContains("chosen-once")
            rule.onNodeWithText("Start when added").assertIsOff()
            org.junit.Assert.assertEquals(oldKind, prefs.getString("default-kind", null))
            clickReady("Save this location as local default")
            rule.waitUntil(20_000) {
                prefs.getString("default-kind", null) == LocalPlaceKind.APP_STORAGE.key &&
                    runCatching { rule.onNodeWithText("Use local default for this Add").assertIsEnabled() }.isSuccess
            }
            rule.onNodeWithText("Local default: Chunks app folder").assertExists()
            rule.activityRule.scenario.recreate()
            awaitPlace()
            rule.onNodeWithText("Local default: Chunks app folder").assertExists()
            clickReady("Use local default for this Add")
            rule.onNodeWithText("Your saved default for future local downloads.").assertExists()
            clickReady("Use automatic location for new local downloads")
            rule.waitUntil(20_000) { prefs.getString("default-kind", null) == null }
        } finally {
            prefs.edit().apply {
                if (oldKind == null) remove("default-kind") else putString("default-kind", oldKind)
                if (oldRoot == null) remove("resolved-root") else putString("resolved-root", oldRoot)
            }.commit()
        }
    }
}
