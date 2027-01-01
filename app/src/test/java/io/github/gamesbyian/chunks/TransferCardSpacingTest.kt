package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w360dp-h640dp")
class TransferCardSpacingTest {
    @get:Rule val rule = createComposeRule()

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot()

    @Test fun cardsStandAtHalfTheScreenInsetAndHalfTheGapWhileOtherContentStays() {
        rule.setContent {
            Column(Modifier.width(360.dp).padding(horizontal = ScreenInset),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.fillMaxWidth().height(20.dp).testTag("heading"))
                repeat(2) { card ->
                    Box(Modifier.transferCardSpacing(10.dp)) {
                        Box(Modifier.fillMaxWidth().height(40.dp).testTag("card$card"))
                    }
                }
            }
        }
        assertEquals(16f, bounds("heading").left.value, .5f)
        assertEquals(8f, bounds("card0").left.value, .5f)
        assertEquals(352f, bounds("card0").right.value, .5f)
        assertEquals(40f, (bounds("card0").bottom - bounds("card0").top).value, .5f)
        assertEquals(5f, (bounds("card1").top - bounds("card0").bottom).value, .5f)
    }
}
