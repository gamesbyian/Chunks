package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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

/**
 * Production Add shortcut surface. No rTorrent transport or file operation is
 * performed: selecting one path must only invoke the draft's exact callback.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class RecentRemotePlacesLargeTextTest {
    @get:Rule val rule = createComposeRule()
    private val paths = (1..8).map {
        "/storage/downloads/season-$it/long-but-readable-folder"
    }

    private fun show(enabled: Boolean, choices: MutableList<String>, clear: (suspend () -> Boolean)? = null) {
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
                ChunksTheme { Surface {
                    LazyColumn(Modifier.fillMaxWidth()) {
                        item {
                            RecentRemotePlaces(paths, enabled, onClear = clear) { choices.add(it) }
                        }
                    }
                } }
            }
        }
    }

    @Test fun lastOfEightRecentPlacesRemainsReachableVerticallyAt320And200Percent() {
        val selected = mutableListOf<String>()
        show(true, selected)
        assertEquals("Displaying shortcuts alone must not choose a destination", 0, selected.size)
        rule.onNodeWithText("Recent save folders").assertExists()
        val last = rule.onNodeWithContentDescription("Use recent remote folder: " + paths.last())
        last.performScrollTo()
        val bounds = last.getUnclippedBoundsInRoot()
        assertTrue("A recent Place needs a 48dp-class touch target",
            bounds.bottom - bounds.top >= 48.dp)
        last.performClick()
        assertEquals(listOf(paths.last()), selected)
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun disabledShortcutsCannotChangeAnInFlightAddDraft() {
        val selected = mutableListOf<String>()
        show(false, selected)
        rule.onNodeWithContentDescription("Use recent remote folder: " + paths.first()).assertExists()
        assertEquals(0, selected.size)
    }

    @Test fun folderTextModeCopiesTheExactPathAndSuspendsChoiceAndClearing() {
        val path = "/storage/Chünks café/  long  reviewed  folder"
        val chosen = mutableListOf<String>()
        var cleared = 0
        rule.setContent {
            ChunksTheme { Surface {
                val owner = RemoteAddPlaceCopyOwner("fixture connection") { true }
                RemoteAddFolderText(listOf(path), listOf(path), owner, available = true) {
                    RecentRemotePlaces(listOf(path), true, onClear = { cleared++; true }) { chosen.add(it) }
                }
            } }
        }
        rule.onNodeWithText("Select folder text").performClick()
        rule.onNodeWithContentDescription("Use recent remote folder: $path").assertDoesNotExist()
        rule.onNodeWithText("Review clearing recent folders").assertDoesNotExist()
        rule.onNodeWithContentDescription("Copy folder path: $path").performClick()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals(path, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        rule.onNodeWithText("Done selecting folders").performClick()
        rule.onNodeWithContentDescription("Use recent remote folder: $path").assertExists()
        assertTrue(chosen.isEmpty())
        assertEquals(0, cleared)
    }

    @Test fun clearingRecentFoldersRequiresConfirmationAndDoesNotPickADestination() {
        val selected = mutableListOf<String>()
        var cleared = 0
        show(true, selected) { cleared++; true }
        val review = rule.onNodeWithText("Review clearing recent folders")
        review.performScrollTo().performClick()
        assertEquals(0, cleared)
        rule.onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(0, cleared)
        review.performScrollTo().performClick()
        rule.onNodeWithText("Clear recent folders").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(1, cleared)
            assertTrue(selected.isEmpty())
        }
    }

    @Test fun forgettingAnAccountClearsItsPinnedAndRecentFoldersWithoutChangingOtherAccountsOrDefaults() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = RecentRemotePlaceStore(context)
        val first = "fixture-account-one"
        val second = "fixture-account-two"
        assertTrue(store.recordVerifiedCustom(first, "/srv/one"))
        assertTrue(store.recordVerifiedCustom(second, "/srv/two"))
        assertTrue(store.replacePin(first, null, "/srv/one") { true })
        assertTrue(store.replacePin(second, null, "/srv/two") { true })
        assertTrue(store.setSavedDefault(first, "/srv/default"))

        assertTrue(store.clearForgottenAccountShortcuts(first))
        val reopened = RecentRemotePlaceStore(context)
        assertTrue(reopened.places(first).isEmpty())
        assertNull(reopened.pinned(first))
        assertEquals("/srv/default", reopened.savedDefault(first))
        assertEquals(listOf("/srv/two"), reopened.places(second))
        assertEquals("/srv/two", reopened.pinned(second))
    }
}
