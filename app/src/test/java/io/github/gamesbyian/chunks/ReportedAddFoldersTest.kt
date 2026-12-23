package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportedAddFoldersTest {
    @get:Rule val rule = createComposeRule()

    @Test fun exactPathsOnlyWithNoParentInference() {
        assertEquals(listOf("/music", "/ARCHIVE/", "/Music"), reportedAddFolders(listOf(
            "/music", "/Music", "/ARCHIVE/", "/music", null, "/", "../relative", "/foo/../bar",
            "/dir//bar", "/dir\u202efoo", "/dir ", " /dir", "/dir\n", "/x\\y", "/x/./file")))
    }

    @Test fun searchAllPagesAndRequireCurrentOwnerBeforeUsingAPath() {
        val current = AtomicBoolean(true)
        val calls = AtomicInteger()
        var draft: String? = null
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReportedAddFolders(DetailCopyOwner("fixture", current = current::get), {
                        calls.incrementAndGet()
                        (1..9).map { "/data/Disc $it" }
                    }) { draft = it }
                }
            }
        }
        assertEquals(0, calls.get())
        rule.onNodeWithText("Find folders used by transfers").performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Filter reported folders").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Use /data/Disc 9").assertDoesNotExist()
        rule.onNodeWithText("Filter reported folders").performScrollTo().performTextInput("disc 9")
        rule.onNodeWithText("Use /data/Disc 9").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("/data/Disc 9", draft)
            assertEquals(1, calls.get())
            draft = null
            current.set(false)
        }
        rule.onNodeWithText("Use /data/Disc 9").performClick()
        rule.runOnIdle { assertNull(draft) }
    }
}
