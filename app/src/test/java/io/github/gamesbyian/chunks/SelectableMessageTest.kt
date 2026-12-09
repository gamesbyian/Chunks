package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.material3.Surface
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Add and Places refusals are selectable and copy exactly, with sensitive clipboard metadata. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35])
class SelectableMessageTest {
    @get:Rule val rule = createComposeRule()

    private fun runAction(label: String) {
        val node = rule.onNode(SemanticsMatcher("has $label") { n ->
            n.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == label } == true
        }).fetchSemanticsNode()
        val action = node.config[SemanticsActions.CustomActions].single { it.label == label }
        rule.runOnIdle { assertTrue(action.action()) }
    }

    @Test fun refusalTextIsSelectableAndCopiesExactlyAsSensitive() {
        val message = "No local download location is available. Nothing was added.\n  Café “/storage/Chünks” 🧩"
        rule.setContent { ChunksTheme { Surface { SelectableMessage(message) } } }
        rule.onNodeWithText(message).assertExists()
        runAction("Select all text")
        rule.waitForIdle()
        runAction("Copy selected text")
        val system = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        assertEquals(message, system.primaryClip!!.getItemAt(0).text.toString())
        assertTrue(system.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
    }
}
