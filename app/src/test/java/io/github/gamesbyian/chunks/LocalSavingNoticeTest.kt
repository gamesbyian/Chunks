package io.github.gamesbyian.chunks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.engine.LocalSavingProblem
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalSavingNoticeTest {
    @get:Rule val compose = createComposeRule()

    @Test fun eachStateSaysWhatIsAtRiskAndWhenItWasLastSafe() {
        val never = localSavingText(LocalSavingProblem(null, true)) { error("no time is known") }
        val since = localSavingText(LocalSavingProblem(5, true)) { "at $it" }
        val saving = localSavingText(LocalSavingProblem(5, false)) { "at $it" }
        assertTrue(since, "at 5" in since)
        for (text in listOf(never, since)) assertTrue(text, "downloaded files are kept" in text && "may need checking" in text)
        assertFalse(saving, "not saving" in saving)
        val restart = localSavingText(LocalSavingProblem(5, false, needRestart = 2)) { "at $it" }
        assertTrue(restart, "not being saved" in restart && ": 2" in restart && "open it again" in restart)
    }

    @Test fun tryingAgainRunsOnceAtATimeAndAFailureLeavesTheNotice() {
        val release = CountDownLatch(1)
        val tries = AtomicInteger()
        var problem by mutableStateOf<LocalSavingProblem?>(LocalSavingProblem(5, true))
        compose.setContent {
            ChunksTheme { LocalSavingNotice(problem) { tries.incrementAndGet(); release.await(); error("still failing") } }
        }
        compose.onNodeWithText("This device last saved", substring = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Try saving again").assertHeightIsAtLeast(48.dp).performClick()
        compose.onNodeWithText("Trying…").assertIsNotEnabled().performClick()
        release.countDown()
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithText("Try saving again").assertExists() }.isSuccess }
        assertEquals(1, tries.get())

        problem = LocalSavingProblem(5, false)
        compose.onNodeWithText("Saving works again", substring = true).assertExists()
        compose.onNodeWithText("Try saving again").assertDoesNotExist()
        problem = null
        compose.onNodeWithTag(LOCAL_SAVING_NOTICE_TAG).assertDoesNotExist()
    }
}
