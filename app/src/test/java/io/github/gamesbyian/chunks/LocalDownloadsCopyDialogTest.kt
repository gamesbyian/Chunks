package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.model.LibraryCopyFile
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalDownloadsCopyDialogTest {
    @get:Rule val rule = createComposeRule()
    private fun source(paths: List<String>) = LocalLibraryCopySource(File("/data/pack"),
        paths.map { LibraryCopyFile(File("/data/pack", it), it, if (it.startsWith("empty")) 0 else 5) })

    @Test fun theFinalNamesAndTheFilesLeftOutAreShownBeforeCopying() {
        var confirmed: Set<String>? = null
        val source = source(listOf("CD1/01.mp3", "CD2/01.mp3", "readme.nfo", "empty.txt"))
        rule.setContent { MaterialTheme { LocalDownloadsCopyDialog.Dialog(source, LocalDownloadsCopyNames.plan(source.files), {}, { skipped, _ -> confirmed = skipped }) } }
        rule.onNodeWithText("CD1/01.mp3\nCopy as CD1 - 01.mp3 with a unique suffix").performScrollTo().assertExists()
        rule.onNodeWithText("readme.nfo\nCopy as readme.bin with a unique suffix").performScrollTo().performClick()
        rule.onNodeWithText("empty.txt").performScrollTo().assertExists()
        rule.onNodeWithText("Copy selected (2)").assertIsEnabled().performClick()
        assertEquals(setOf("readme.nfo"), confirmed)
        for (name in listOf("CD1", "CD2")) rule.onNodeWithText("$name/01.mp3\nCopy as $name - 01.mp3 with a unique suffix").performScrollTo().performClick()
        rule.onNodeWithText("Copy selected (0)").assertIsNotEnabled()
    }

    @Test fun aPackTooLargeForOneCopyStartsWithNothingChosen() {
        val large = LocalDownloadsCopyNames.plan(source((1..LocalMultiLibraryMediaStoreCopy.MAX_FILES + 1).map { "e$it.mkv" }).files)
        assertEquals(large.keys, LocalDownloadsCopyDialog.initiallySkipped(large))
        assertEquals(emptySet<String>(), LocalDownloadsCopyDialog.initiallySkipped(LocalDownloadsCopyNames.plan(source(listOf("a.mkv", "b.mkv")).files)))
    }
}
