package io.github.gamesbyian.chunks

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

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
        val context = rule.activity
        val prefs = context.getSharedPreferences("local-download-place", android.content.Context.MODE_PRIVATE)
        val oldKind = prefs.getString("default-kind", null)
        val oldRoot = prefs.getString("resolved-root", null)
        try {
            rule.onNodeWithText("+ Add").performClick()
            rule.waitUntil(20_000) {
                rule.onAllNodesWithText("Change download location").fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithText("Change download location").performScrollTo().performClick()
            rule.onNodeWithText("Chunks app folder").performScrollTo().assertIsEnabled().performClick()
            awaitPlace()
            rule.onNodeWithText("Optional local download subfolder").performScrollTo().performTextInput("chosen-once")
            rule.onNodeWithText("Start when added").performScrollTo()
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
            rule.onNodeWithText("Start when added").assertIsOff()
            rule.onNodeWithText("Magnet or torrent link").performScrollTo()
                .performTextInput("magnet:?xt=urn:btih:" + "b".repeat(40))
            rule.onNodeWithText("Options").performClick()
            rule.waitForIdle()
            rule.onNodeWithText("+ Add").performClick()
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
    @Test fun pinAndRecentReopenOnlyTheExactVerifiedDeviceLocation() {
        val context = rule.activity
        val store = LocalPlaceShortcutStore(context)
        val defaultPrefs = context.getSharedPreferences("local-download-place", android.content.Context.MODE_PRIVATE)
        fun openLocations() {
            val closed = hasText("Change download location") and hasClickAction()
            val opened = hasText("Done choosing location") and hasClickAction()
            rule.waitUntil(20_000) { rule.onAllNodes(closed or opened).fetchSemanticsNodes().size == 1 }
            if (rule.onAllNodes(opened).fetchSemanticsNodes().isEmpty()) {
                clickReady("Change download location")
            }
        }
        val originalDefault = defaultPrefs.getString("default-kind", null)
        val choices = LocalDownloadPlaces.choices(context)
        val app = choices.single { it.place.kind == LocalPlaceKind.APP_STORAGE && it.verified }
        val expectedKey = LocalPlaceShortcuts.key(app.place)
        val sentinel = File.createTempFile("place-shortcut-", ".txt", app.place.root)
        val bytes = "Original Place fixture".toByteArray()
        sentinel.writeBytes(bytes)
        try {
            assertEquals(LocalPlaceShortcuts(), store.read())
            assertNull(LocalEngineHolder.current())
            rule.onNodeWithText("+ Add").performClick()
            openLocations()
            clickReady("Chunks app folder")
            awaitPlace()
            openLocations()
            clickReady("Pin this download location")
            rule.waitUntil(20_000) { store.read() == LocalPlaceShortcuts(expectedKey, listOf(expectedKey)) }
            clickReady("Use local default for this Add")
            rule.waitForIdle()
            rule.activityRule.scenario.recreate()
            rule.onNodeWithText("+ Add").performClick()
            openLocations()
            clickReady("Use pinned location: Chunks app folder")
            awaitPlace()
            rule.onNodeWithText("Saves to: Chunks app folder").performScrollTo().assertIsDisplayed()
            clickReady("Use local default for this Add")
            openLocations()
            clickReady("Use recently chosen location: Chunks app folder")
            awaitPlace()
            clickReady("Change download location")
            clickReady("Clear recently chosen locations")
            rule.waitUntil(20_000) { store.read() == LocalPlaceShortcuts(expectedKey) }
            rule.onNodeWithText("Use recently chosen location: Chunks app folder").assertDoesNotExist()
            clickReady("Use pinned location: Chunks app folder")
            rule.onNodeWithText("Saves to: Chunks app folder").performScrollTo().assertIsDisplayed()
            assertEquals(originalDefault, defaultPrefs.getString("default-kind", null))
            assertTrue(sentinel.readBytes().contentEquals(bytes))
            assertNull(LocalEngineHolder.current())
        } finally {
            sentinel.delete()
            assertTrue(store.pin(null))
            assertTrue(store.clearRecent())
        }
    }

}
