package io.github.gamesbyian.chunks

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed native Compose proof: the exact percentage is announced and the drawn chunks
 * match it. Not physical handset acceptance.
 */
@RunWith(AndroidJUnit4::class)
class ChunkedProgressBarInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun partialSegmentStillAnnouncesExactProgress() {
        rule.setContent {
            MaterialTheme {
                ChunkedProgressBar(progress = 0.31f, modifier = Modifier.fillMaxWidth())
            }
        }
        rule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0.31f, 0f..1f)
            )
        ).assertExists()
    }

    @Test fun invalidProgressDoesNotAnnounceACompletedTransfer() {
        rule.setContent {
            MaterialTheme {
                ChunkedProgressBar(progress = Float.NaN, modifier = Modifier.fillMaxWidth())
            }
        }
        rule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                ProgressBarRangeInfo(0f, 0f..1f)
            )
        ).assertExists()
    }

    @Test fun renderedChunksFillInOrderAndKeepEmptyChunksVisible() {
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(280.dp)) {
                    ChunkedProgressBar(progress = .5f, activeColor = Color.Red,
                        modifier = Modifier.testTag("chunk-progress"))
                }
            }
        }
        val image = rule.onNodeWithTag("chunk-progress").captureToImage().toPixelMap()
        val y = image.height / 2
        fun sample(fraction: Float): Color = image[(image.width * fraction).toInt(), y]
        assertTrue("The first chunk is filled", sample(.07f).red > .8f)
        assertTrue("The middle chunk is filled up to the exact share", sample(.47f).red > .8f)
        assertTrue("The rest of the middle chunk is empty", sample(.53f).red < .6f)
        assertTrue("The last chunk is empty", sample(.93f).red < .6f)
    }
}
