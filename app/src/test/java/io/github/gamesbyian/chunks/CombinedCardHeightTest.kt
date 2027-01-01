package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Cards with artwork are one size, whether their title takes one line or two. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h640dp")
class CombinedCardHeightTest {
    @get:Rule val rule = createComposeRule()

    private fun row(hash: Char, name: String) = UnifiedTransferObservation(
        UnifiedTransferKey.of(EnvironmentId("local"), hash.toString().repeat(40)), name, name, sizeBytes = 100,
        progressPpm = 500_000, started = true, downloadBytesPerSecond = 0, uploadBytesPerSecond = 0, peers = 0,
        ratioThousandths = 1000)

    @Test fun aOneLineTitleKeepsThePictureAndCardOfATwoLineTitle() {
        rule.setContent { ChunksTheme { Column(Modifier.width(360.dp)) {
            CombinedTransferRow(row('a', "Short"), "This device", null, source = null, onDetails = {})
            CombinedTransferRow(row('b', "A much longer release name that certainly needs a second line here"),
                "This device", null, source = null, onDetails = {})
        } } }
        fun sizes(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).let { nodes ->
            List(2) { i -> nodes[i].getUnclippedBoundsInRoot().let { it.right - it.left to it.bottom - it.top } }
        }
        sizes("combined-card-artwork").let { assertEquals(it[0], it[1]) }
        val bars = rule.onAllNodesWithTag("combined-card-progress", useUnmergedTree = true)
        val art = rule.onAllNodesWithTag("combined-card-artwork", useUnmergedTree = true)
        // The bar follows its own title, so it stands one line higher under the shorter one.
        val below = List(2) { (bars[it].getUnclippedBoundsInRoot().top - art[it].getUnclippedBoundsInRoot().top).value }
        assertEquals(19f, below[1] - below[0], 2f)
    }
}
