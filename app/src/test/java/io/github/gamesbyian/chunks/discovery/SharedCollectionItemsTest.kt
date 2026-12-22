package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.gamesbyian.chunks.create.PublicShareManifest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h2400dp")
class SharedCollectionItemsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun retainedComparisonUsesAllTopicsAndNeverStoresItemTextOrLinks() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val dir = context.noBackupFilesDir
        val store = SavedCollectionComparison
        val one = "magnet:?xt=urn:btih:" + "d".repeat(40)
        val hybrid = one + "&xt=urn:btmh:1220" + "e".repeat(64)
        val other = "magnet:?xt=urn:btih:" + "f".repeat(40)
        fun sample(topic: String, text: String, letter: String) =
            store.capture(PublicShareManifest.CollectionPreview(listOf(
                PublicShareManifest.Preview("first", "original", topic),
                PublicShareManifest.Preview("second", text, other)), letter.repeat(64)), java.time.Instant.EPOCH)
        val saved = sample(one, "Earlier description", "a")
        val next = sample(hybrid, "Updated description", "b")
        assertFalse(store.replace(dir, null, saved) { false })
        assertNull(store.read(dir))
        assertTrue(store.replace(dir, null, saved) { true })
        val restored = requireNotNull(store.read(dir))
        assertEquals(saved, restored)
        val record = restored.encode().decodeToString()
        assertFalse(record.contains("magnet") || record.contains("first") || record.contains("Earlier description"))
        val result = restored.differences(next)
        assertTrue(result.contains("New identities · 1 · items 1"))
        assertTrue(result.contains("Revised title or description · 1 · items 2"))
        assertTrue(result.contains("No longer listed · 1"))
        assertFalse(store.replace(dir, null, next) { true })
        assertTrue(store.replace(dir, saved, next) { true })
        assertFalse(store.replace(dir, saved, null) { true })
        assertTrue(store.replace(dir, next, null) { true })
        assertNull(store.read(dir))
    }

    @Test fun comparisonUsesFullTopicsAndOnlyOffersNewCollectionForAdd() {
        val v1 = "magnet:?xt=urn:btih:" + "b".repeat(40)
        val hybrid = v1 + "&xt=urn:btmh:1220" + "c".repeat(64)
        val other = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val old = PublicShareManifest.CollectionPreview(listOf(
            PublicShareManifest.Preview("First", "description", other),
            PublicShareManifest.Preview("Removed", "", v1)), "1".repeat(64))
        val fresh = PublicShareManifest.Preview("First", "description", hybrid)
        val next = PublicShareManifest.CollectionPreview(listOf(fresh,
            PublicShareManifest.Preview("First", "updated", other)), "2".repeat(64))
        var chosen: PublicShareManifest.Preview? = null
        val expected = mutableStateOf(old.digest)
        rule.setContent { Column { SharedCollectionItems(next, expected.value, { true }, old) { chosen = it } } }
        rule.onNodeWithText("New torrent identity").assertExists()
        rule.onNodeWithText("Same torrent · revised text").assertExists()
        rule.onNodeWithText("Show titles no longer listed").performClick()
        rule.onNodeWithText("Earlier item · Removed").assertExists()
        rule.onNodeWithText(v1).assertDoesNotExist()
        rule.onNodeWithText("Only revised text").performClick()
        rule.onNodeWithText("Review item 1 in Add").assertDoesNotExist()
        rule.onNodeWithText("Compare earlier text for item 2").performClick()
        rule.onNodeWithText("Earlier description · description").assertExists()
        rule.onNodeWithText("Copy description for item 2").assertIsNotEnabled()
        rule.onNodeWithText("Only new identities").performClick()
        rule.onNodeWithText("Review item 2 in Add").assertDoesNotExist()
        val add = rule.onNodeWithText("Review item 1 in Add")
        add.assertIsNotEnabled()
        rule.runOnIdle { expected.value = next.digest }
        rule.onNodeWithText("Copy title for item 1").assertIsEnabled()
        add.performClick()
        rule.runOnIdle { assertSame(fresh, chosen) }
    }

    @Test fun searchKeepsOriginalOrdinalAndRespectsChecksumAndWithdrawal() {
        val rows = (1..12).map { n ->
            PublicShareManifest.Preview("Series $n", if (n == 7) "Finale" else "",
                "magnet:?xt=urn:btih:" + n.toString(16).padStart(40, '0'))
        }
        val entries = PublicShareManifest.CollectionPreview(rows, "a".repeat(64))
        val expected = mutableStateOf("b".repeat(64))
        var allowed = false
        var chosen: PublicShareManifest.Preview? = null
        rule.setContent {
            Column { SharedCollectionItems(entries, expected.value, { allowed }) { chosen = it } }
        }
        rule.onNodeWithText("More shared items").performClick()
        rule.onNodeWithText("Copy magnet for item 7").assertIsNotEnabled()
        rule.onNodeWithText("Review item 7 in Add").assertIsNotEnabled()
        val search = rule.onNodeWithTag("shared.collection.search")
        search.performTextReplacement("FINALe")
        rule.onNodeWithText("Item 7 of 12").assertExists()
        rule.onNodeWithText("Previous shared items").assertDoesNotExist()
        search.performTextReplacement("not present")
        rule.onNodeWithText("No shared items match.").assertExists()
        search.performTextReplacement("00000000C")
        rule.runOnIdle { expected.value = entries.digest }
        val add = rule.onNodeWithText("Review item 12 in Add")
        add.assertIsEnabled().performClick()
        rule.runOnIdle { assertNull(chosen); allowed = true }
        add.performClick()
        rule.runOnIdle { assertSame(rows.last(), chosen) }
    }
}
