package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LocalArchiveFileListTest {
    @get:Rule val rule = createComposeRule()

    @Test fun everyFileCanBeReachedAPageAtATime() {
        rule.setContent {
            var shown by remember { mutableIntStateOf(ARCHIVE_FILES_SHOWN) }
            MoreArchiveFiles(shown, 65) { shown += ARCHIVE_FILES_SHOWN }
        }
        rule.onNodeWithText("Showing 32 of 65 files.", substring = true).assertExists()
        rule.onNodeWithText("Show 32 more files").performClick()
        rule.onNodeWithText("Show 1 more file").performClick()
        rule.onAllNodesWithText("Show", substring = true).assertCountEquals(0)
    }
}
