package io.github.gamesbyian.chunks.discovery

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.gamesbyian.chunks.create.PublicShareManifest
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h2400dp")
class SharedCollectionItemsTest {
    @get:Rule val rule = createComposeRule()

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
