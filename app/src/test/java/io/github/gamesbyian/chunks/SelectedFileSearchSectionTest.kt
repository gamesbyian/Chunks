package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientFile
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h900dp-xhdpi")
class SelectedFileSearchSectionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun everythingShownIsSelectedAtOnceAndNoMoreThanOneSearchCanTake() {
        fun row(i: Int) = io.github.gamesbyian.chunks.model.UnifiedTransferObservation(
            UnifiedTransferKey.of(EnvironmentId("test-local"), "%040x".format(i + 1)), "Job $i", "Job $i", null, null, null, null, null, null)
        val shown = mutableStateOf(List(3, ::row))
        val selected = mutableStateOf<Set<UnifiedTransferKey>>(emptySet())
        rule.setContent { Column { SelectAllForFileSearch(selected.value, shown.value) { selected.value = it } } }
        rule.onNodeWithText("Select all 3 shown").performClick()
        rule.waitForIdle()
        assertEquals(shown.value.map { it.key }.toSet(), selected.value)
        rule.onNodeWithTag("transfers-find-files-all").assertDoesNotExist()
        shown.value = List(SelectedFileSearch.MAX_TRANSFERS + 1, ::row)
        rule.waitForIdle()
        rule.onNodeWithTag("transfers-find-files-all").assertDoesNotExist()
    }

    @Test fun extensionOnlySearchRequiresSubmissionAndClearingDropsPrivateResults() {
        val exact = UnifiedTransferKey.of(EnvironmentId("test-local"), "a".repeat(64))
        var reads = 0
        val target = SelectedFileSearch.Target(exact, "Device", "Files", false, read = {
            reads++
            listOf(ClientFile(3, "folder/report.PDF", 42, null, ClientFilePriority.HIGH),
                ClientFile(5, "folder/report.txt", 10, null, ClientFilePriority.NORMAL))
        }, authorized = { true })
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(listOf(target), "session", { true }) {}
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithText("Filter files").performScrollTo().performClick()
        rule.onNodeWithTag("file-filter-extension").performScrollTo().performTextInput("pdf")
        rule.waitForIdle()
        assertEquals(0, reads)
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("folder/report.PDF").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("folder/report.txt").assertDoesNotExist()
        rule.onNodeWithText("Reported priority · High").assertExists()
        rule.onNodeWithText("Clear file filters").performScrollTo().performClick()
        rule.onNodeWithText("folder/report.PDF").assertDoesNotExist()
        assertEquals(1, reads)
    }

    @Test fun aPriorityChangeNeedsChosenFilesALevelAndReview() {
        val exact = UnifiedTransferKey.of(EnvironmentId("test-local"), "a".repeat(40))
        val target = SelectedFileSearch.Target(exact, "Device", "Films", false, read = {
            listOf(ClientFile(0, "a.mkv", 42, 0, ClientFilePriority.NORMAL),
                ClientFile(1, "b.mkv", 10, 0, ClientFilePriority.SKIP))
        }, authorized = { true }, writer = SelectedFilePriority.Writer("session", { true }) { error("Review only") })
        val run = SelectedFilePriorityRun()
        val applied = ArrayList<Pair<List<Int>, ClientFilePriority>>()
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(listOf(target), "session", { true }, run,
                        { files, level -> applied += files.map { it.index } to level }) {}
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithTag("selected-file-search-query").performTextInput("mkv")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Choose all matches").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("0 of 2 matching files chosen").assertExists()
        rule.onNodeWithText("Review priority change").assertDoesNotExist()
        rule.onNodeWithText("Choose all matches").performScrollTo().performClick()
        rule.onNodeWithText("High").performScrollTo().performClick()
        rule.onNodeWithText("Review priority change").performScrollTo().performClick()
        rule.onNodeWithText("a.mkv · now Normal").assertExists()
        rule.onNodeWithText("b.mkv · now Skip").assertExists()
        assertTrue(applied.isEmpty())
        rule.onNodeWithTag("selected-file-priority-apply").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(listOf(0, 1) to ClientFilePriority.HIGH), applied) }
    }

    @Test fun explicitSearchPagesMetadataAndDropsResultsOnPrivacyChange() {
        val exact = UnifiedTransferKey.of(EnvironmentId("test-local"), "a".repeat(40))
        val unavailable = UnifiedTransferKey.of(EnvironmentId("test-remote"), "b".repeat(40))
        var reads = 0
        var opened: UnifiedTransferKey? = null
        val permitted = mutableStateOf(true)
        val target = SelectedFileSearch.Target(exact, "Device", "Test transfer", false,
            read = {
                reads++
                listOf(ClientFile(14, "folder/target.mkv", 42, null, ClientFilePriority.NORMAL))
            }, authorized = { permitted.value })
        val unavailableTarget = SelectedFileSearch.Target(unavailable, "Other client", "Unavailable transfer",
            null, read = null, authorized = { false })
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(
                        targets = if (permitted.value) listOf(target, unavailableTarget) else emptyList(),
                        viewWitness = permitted.value,
                        viewCurrent = { permitted.value },
                        onOpen = { opened = it }
                    )
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        val resultPath = hasText("folder/target.mkv") and !hasSetTextAction() and
            hasAnySibling(hasText("Copy full file path"))
        rule.onNodeWithTag("selected-file-search-query").performTextInput("folder/target.mkv")
        rule.onNode(resultPath).assertDoesNotExist()
        rule.waitForIdle()
        assertEquals("Typing must not contact a client", 0, reads)
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(5_000) {
            rule.onAllNodes(resultPath).fetchSemanticsNodes().size == 1
        }
        assertEquals(1, reads)
        rule.onNodeWithText("Some selected transfers were not fully searched.").assertExists()
        rule.onNodeWithText("Other client: Unavailable transfer: File list unavailable").assertExists()
        rule.onNodeWithText("File index 14 · 42 bytes · completed: unknown").assertExists()
        rule.onNodeWithText("Open transfer details").performScrollTo().performClick()
        assertEquals(exact, opened)
        rule.runOnIdle { permitted.value = false }
        rule.onNodeWithText("folder/target.mkv").assertDoesNotExist()
        rule.onNodeWithText("Open transfer details").assertDoesNotExist()
        rule.runOnIdle { permitted.value = true }
        rule.onNodeWithText("Find files across selected transfers").assertExists()
        rule.onNodeWithText("folder/target.mkv").assertDoesNotExist()
        assertEquals(1, reads)
    }

    @Test fun fileCopyUsesTheExactPathAndSelectionSuspendsRowActivation() {
        val exact = UnifiedTransferKey.of(EnvironmentId("test-remote"), "c".repeat(40))
        val path = " cafe\u0301/" + "雪".repeat(125) + " target.mkv "
        val permitted = mutableStateOf(true)
        val clipboard = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        var opened = 0
        val target = SelectedFileSearch.Target(exact, "Test client", "Transfer", false,
            read = { listOf(ClientFile(0, path, 42, null, ClientFilePriority.NORMAL)) },
            authorized = { permitted.value })
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(listOf(target), "exact session", { permitted.value }) { opened++ }
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithTag("selected-file-search-query").performTextInput("target")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Copy full file path").fetchSemanticsNodes().isNotEmpty()
        }
        assertNull(clipboard.primaryClip)
        rule.onNodeWithText("Select text").performScrollTo().performClick()
        rule.onNodeWithText("Open transfer details").assertDoesNotExist()
        rule.onNodeWithText("Copy full file path").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals(path, clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertTrue(clipboard.primaryClipDescription!!.extras!!
                .getBoolean("android.content.extra.IS_SENSITIVE"))
            assertEquals(0, opened)
        }
        rule.onNodeWithText("Done selecting text").performScrollTo().performClick()
        rule.onNodeWithText("Open transfer details").performScrollTo().performClick()
        rule.runOnIdle { permitted.value = false }
        rule.onNodeWithText("Copy full file path").assertDoesNotExist()
        assertEquals(path, clipboard.primaryClip!!.getItemAt(0).text.toString())
        assertEquals(1, opened)
    }

    @Test fun displayedPathsCopyInOrderAndRequireEveryCurrentOwner() {
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        var second = true
        val targets = listOf("雪/target", "file/target ").mapIndexed { i, name ->
            val owner = UnifiedTransferKey.of(EnvironmentId("client-$i"), "c".repeat(40))
            SelectedFileSearch.Target(owner, "Client $i", "Transfer", false,
                read = { listOf(ClientFile(0, name, 42, null, ClientFilePriority.NORMAL)) },
                authorized = { i == 0 || second })
        }
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(targets, "session", { true }) { error("Navigation") }
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithTag("selected-file-search-query").performTextInput("target")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Select text").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Select text").performScrollTo().performClick()
        rule.onNodeWithText("Copy 2 paths on this page").performScrollTo().performClick()
        rule.runOnIdle {
            assertEquals("雪/target\nfile/target ", clipboard.primaryClip!!.getItemAt(0).text.toString())
            assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
            clipboard.clearPrimaryClip()
            second = false
        }
        rule.onNodeWithText("Copy 2 paths on this page").performClick()
        rule.runOnIdle { assertNull(clipboard.primaryClip) }
    }

    @Test fun sameTransferKeyOnReplacementOwnerNeverRetainsOrReplaysSearch() {
        val exact = UnifiedTransferKey.of(EnvironmentId("test-remote"), "c".repeat(40))
        val owner = mutableStateOf(1)
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        rule.setContent {
            val boundOwner = owner.value
            val target = SelectedFileSearch.Target(exact, "Client", "Same transfer", false,
                read = {
                    reads.incrementAndGet()
                    listOf(ClientFile(0, "owner-$boundOwner/target.mkv", 42, null, ClientFilePriority.NORMAL))
                }, authorized = { owner.value == boundOwner })
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    SelectedFileSearchSection(listOf(target), boundOwner,
                        { owner.value == boundOwner }, onOpen = {})
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithTag("selected-file-search-query").performTextInput("target")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("owner-1/target.mkv").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(1, reads.get())
        rule.runOnIdle { owner.value = 2 }
        rule.onNodeWithText("owner-1/target.mkv").assertDoesNotExist()
        rule.onNodeWithText("Open transfer details").assertDoesNotExist()
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithText("owner-2/target.mkv").assertDoesNotExist()
        assertEquals("Changing owner never replays a previous search", 1, reads.get())
        rule.onNodeWithTag("selected-file-search-query").performTextInput("target")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("owner-2/target.mkv").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("owner-1/target.mkv").assertDoesNotExist()
        assertEquals(2, reads.get())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h700dp-xhdpi")
    fun narrowLargeTextFullPageAndCoverageRemainReachable() {
        val targets = (0 until 24).map { i ->
            val exact = UnifiedTransferKey.of(EnvironmentId("test-$i"), "%040x".format(i + 1))
            SelectedFileSearch.Target(exact, "Client $i", "Transfer $i", false,
                read = if (i == 0) ({
                    (0 until 21).map { n ->
                        ClientFile(n, "folder/target-$n.mkv", 42, null, ClientFilePriority.NORMAL)
                    }
                }) else null, authorized = { i == 0 })
        }
        var opened: UnifiedTransferKey? = null
        rule.setContent {
            val original = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(original.density, 2f)) {
                ChunksTheme {
                    Surface {
                        LazyColumn {
                            item {
                                SelectedFileSearchSection(targets, "narrow", { true }, onOpen = { opened = it })
                            }
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Find files across selected transfers").performClick()
        rule.onNodeWithTag("selected-file-search-query").performScrollTo().performTextInput("target")
        rule.onNodeWithText("Search selected files").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodesWithText("Page 1 of 2").fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("Client 23: Transfer 23: File list unavailable").performScrollTo().assertExists()
        rule.onNodeWithText("Next files").performScrollTo().performClick()
        rule.onNodeWithText("Page 2 of 2").performScrollTo().assertExists()
        rule.onNodeWithText("Open transfer details").performScrollTo().performClick()
        assertEquals(targets.first().key, opened)
        rule.onNodeWithText("Previous files").performScrollTo().assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/selected-file-search-page-320x700-200pct.png")
        rule.onNodeWithText("Previous files").performScrollTo().performClick()
        rule.onNodeWithText("Page 1 of 2").performScrollTo().assertExists()
    }
}
