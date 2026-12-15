package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.model.CollectionNameRegistryRules
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CollectionListExportTest {
    @get:Rule val rule = createComposeRule()

    @Test fun exactFilteredNamesRoundTripAndChangedScopeContentsBlockCopy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val registry = CollectionNameRegistry(context)
        val scope = "test-collection-export"
        val selected = listOf("Audio", "Audiobooks")
        assertTrue(registry.importNames(scope, emptyList(), selected + "Private") { true })
        val names = registry.names(scope)
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                CollectionListExport(scope, registry, names, selected)
            }
        } }
        fun review() = rule.onNodeWithText("Review copying 2 displayed names").performScrollTo().performClick()
        review()
        rule.onNodeWithText("Copy reviewed names").performScrollTo().performClick()
        rule.runOnIdle {
            val text = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals("Audio\nAudiobooks", text)
            val additions = requireNotNull(CollectionNameRegistryRules.additions(emptyList(), text))
            assertTrue(registry.importNames("other-client", emptyList(), additions) { true })
            assertEquals(selected, registry.names("other-client"))
            clipboard.clearPrimaryClip()
        }
        review()
        assertTrue(registry.forget(scope, "Audio"))
        rule.onNodeWithText("Copy reviewed names").performScrollTo().performClick()
        rule.runOnIdle { assertNull(clipboard.primaryClip) }
    }
}
