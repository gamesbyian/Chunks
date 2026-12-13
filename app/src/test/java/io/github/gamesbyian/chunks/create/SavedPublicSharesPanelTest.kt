package io.github.gamesbyian.chunks.create

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.gamesbyian.chunks.ChunksColors
import io.github.gamesbyian.chunks.ChunksTheme
import java.io.ByteArrayInputStream
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SavedPublicSharesPanelTest {
    @get:Rule val rule = createComposeRule()

    private val storage = object : PublicShareCollectionStore.Storage {
        var raw: String? = null
        override fun read() = raw
        override fun commit(value: String): Boolean { raw = value; return true }
    }
    private val store = PublicShareCollectionStore(storage, PublicShareCollectionStore.Authority())

    private fun entry(name: String): PublicShareManifest {
        val data = name.toByteArray()
        val created = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("fixture.bin",
            listOf(TorrentMetainfoBuilder.Entry(listOf("fixture.bin"), data.size.toLong()) {
                ByteArrayInputStream(data)
            })))
        return PublicShareManifest.review(created, false, name, "", Instant.parse("2026-01-01T00:00:00Z"))
    }

    private fun start(): List<PublicShareManifest> {
        val entries = listOf(entry("First public fixture"), entry("Second public fixture"))
        entries.forEach {
            assertEquals(PublicShareCollectionStore.Result.VERIFIED,
                store.addNew(requireNotNull(store.observe()), it) { true })
        }
        rule.setContent {
            ChunksTheme {
                Surface(color = ChunksColors.Background) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SavedPublicSharesPanel(isCurrent = { true }, suppliedStore = store)
                    }
                }
            }
        }
        click("Manage saved public shares")
        waitText("Saved public entries: 2")
        return entries
    }

    private fun click(text: String) = rule.onNodeWithText(text).performScrollTo().performClick()
    private fun waitText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun localRemovalRequiresReviewAndPreservesOtherEntry() {
        val entries = start()
        rule.onNodeWithText("Export selected public entries").assertDoesNotExist()
        click(entries[0].title)
        click("Review removal of selected entry")
        rule.onNodeWithText("Title: " + entries[0].title).performScrollTo().assertIsDisplayed()
        click("Cancel saved entry review")
        assertEquals(2, requireNotNull(store.observe()).entries.size)
        rule.onNodeWithText("Remove reviewed saved entry").assertDoesNotExist()
        click(entries[0].title)
        click("Review removal of selected entry")
        click("Remove reviewed saved entry")
        waitText("Saved public entries: 1")
        val left = requireNotNull(store.observe()).entries.single()
        assertEquals(entries[1].shareId, left.shareId)
        assertTrue(entries[1].bytes().contentEquals(left.bytes()))
        rule.onNodeWithText(entries[0].title).assertDoesNotExist()
        rule.onNodeWithText("Export selected public entries").assertDoesNotExist()
    }

    @Test fun aDifferentStoreRevisionRevokesTheDisplayedExportReview() {
        val entries = start()
        click(entries[0].title)
        click(entries[1].title)
        click("Review selected public entries (2)")
        rule.onNodeWithText("Review exactly these 2 public entries for export").assertExists()
        val snapshot = requireNotNull(store.observe())
        assertEquals(PublicShareCollectionStore.Result.VERIFIED,
            store.remove(snapshot, entries[0].shareId) { true })
        click("Export selected public entries")
        rule.onNodeWithText("The saved collection changed. Nothing was shared. Reload and review again.")
            .performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Export selected public entries").assertDoesNotExist()
        click("Reload saved entries")
        waitText("Saved public entries: 1")
        rule.onNodeWithText(entries[0].title).assertDoesNotExist()
        rule.onNodeWithText(entries[1].title).performScrollTo().assertIsDisplayed()
    }
}
