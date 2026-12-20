package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.gamesbyian.chunks.engine.LocalFileDiskCheck
import io.github.gamesbyian.chunks.engine.LocalTransferFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LocalFilesOnDiskCheckTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val temp = TemporaryFolder()

    @Test fun checkRunsOnlyWhenAskedAndListsProblemFiles() {
        val root = temp.newFolder("save")
        File(root, "Show").mkdirs()
        File(root, "Show/ep1.mkv").writeBytes(ByteArray(10))
        val files = listOf(
            LocalTransferFile(0, "Show/ep1.mkv", 10, 10, true),
            LocalTransferFile(1, "Show/ep2.mkv", 10, 10, true)
        )
        var calls = 0
        rule.setContent {
            ChunksTheme {
                LocalFilesOnDiskCheck("a".repeat(40), root.path, files,
                    check = { dir, list -> calls++; LocalFileDiskCheck.check(dir, list) })
            }
        }
        assertEquals(0, calls)
        rule.onNodeWithText("Check files on disk (read-only)").performClick()
        rule.waitUntil(5_000) { calls == 1 && rule.onAllNodes(
            androidx.compose.ui.test.hasText("1 of 2 files need attention", substring = true))
            .fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Show/ep2.mkv", substring = true).assertIsDisplayed()
        // Read-only: nothing was created for the missing file.
        assertTrue(!File(root, "Show/ep2.mkv").exists())
    }

    @Test fun allProblemsAreReachableAndSizeDifferencesAreExplicit() {
        val root = temp.newFolder("disk")
        File(root, "file-20.bin").writeBytes(ByteArray(3))
        val files = List(21) { LocalTransferFile(it, "file-$it.bin", 10, 10, true) }
        rule.setContent { ChunksTheme { LocalFilesOnDiskCheck("d".repeat(40), root.path, files) } }
        rule.onNodeWithText("Check files on disk (read-only)").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText("Next problems"))
            .fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Next problems").performClick()
        rule.onNodeWithText("3 bytes on disk · 10 expected", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Previous problems").performClick()
        rule.onNodeWithText("file-0.bin", substring = true).assertIsDisplayed()
    }

    @Test fun replacingARegistrationAtTheSamePathRetiresTheReportAndCopyControl() {
        val root = temp.newFolder("same")
        val hash = "a".repeat(40)
        var token by androidx.compose.runtime.mutableStateOf("one")
        rule.setContent {
            val owner = io.github.gamesbyian.chunks.engine.LocalFolderOwner(
                io.github.gamesbyian.chunks.model.TorrentIdentity(hash, null), token, root.path)
            val file = LocalTransferFile(0, "gone.bin", 31, 4, true, registration = owner)
            ChunksTheme { LocalFilesOnDiskCheck(hash, root.path, listOf(file), DetailCopyOwner(owner) { true }) }
        }
        rule.onNodeWithText("Check files on disk (read-only)").performClick()
        val label = "Copy disk check and displayed files"
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText(label)).fetchSemanticsNodes().isNotEmpty() }
        token = "two"
        rule.waitForIdle()
        rule.onNodeWithText(label).assertDoesNotExist()
        rule.onNodeWithText("gone.bin", substring = true).assertDoesNotExist()
    }

    @Test fun changingTheSaveFolderClearsTheOldResult() {
        val first = temp.newFolder("first")
        val second = temp.newFolder("second")
        val files = listOf(LocalTransferFile(0, "x.bin", 10, 10, true))
        var path by androidx.compose.runtime.mutableStateOf(first.path)
        rule.setContent {
            ChunksTheme { LocalFilesOnDiskCheck("c".repeat(40), path, files) }
        }
        rule.onNodeWithText("Check files on disk (read-only)").performClick()
        rule.waitUntil(5_000) { rule.onAllNodes(
            androidx.compose.ui.test.hasText("1 of 1 files need attention", substring = true))
            .fetchSemanticsNodes().isNotEmpty() }
        path = second.path
        rule.waitForIdle()
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.hasText("need attention", substring = true))
            .fetchSemanticsNodes().isEmpty())
    }

    @Test fun nonFilePathFolderExplainsInsteadOfChecking() {
        rule.setContent {
            ChunksTheme {
                LocalFilesOnDiskCheck("b".repeat(40), "content://downloads/tree/1",
                    listOf(LocalTransferFile(0, "x", 1, 0, true)))
            }
        }
        rule.onNodeWithText("can't be checked here", substring = true).assertIsDisplayed()
    }

    @Test fun comparesPartialProgressInBothDirectionsAndResetsPaging() {
        val root = temp.newFolder("partial")
        val files = List(24) { i ->
            File(root, "item-$i").writeBytes(ByteArray(if (i == 20) 10 else 5))
            LocalTransferFile(i, "item-$i", 10, when(i) { 21 -> 7; 22 -> 5; else -> 0 }, i != 23)
        }
        val report = LocalFileDiskCheck.check(root, files)
        assertEquals((0..20).toList(), report.recheckCandidates.map { it.file.index })
        assertEquals(LocalFileDiskCheck.Status.SHORT, report.problems.single().status)
        rule.setContent { ChunksTheme { LocalFilesOnDiskCheck("disk", root.path, files, check = { _, _ -> report }) } }
        rule.onNodeWithText("Check files on disk (read-only)").performClick()
        val show = "Show files ahead of progress (21)"
        rule.waitUntil(5_000) { rule.onAllNodes(androidx.compose.ui.test.hasText(show)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText(show).performClick()
        rule.onNodeWithText("Next files").performClick()
        rule.onNodeWithText("item-20 ·", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Back to problems (1)").performClick()
        rule.onNodeWithText("item-21 · shorter than engine progress", substring = true).assertIsDisplayed()
    }
}
