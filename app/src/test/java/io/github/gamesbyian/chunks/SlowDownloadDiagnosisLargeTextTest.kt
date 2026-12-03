package io.github.gamesbyian.chunks

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.SwarmHealthFacts
import io.github.gamesbyian.chunks.model.UnifiedTransferDetails
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 320dp at 100% and 200% text: the diagnosis controls stay 48dp and unclipped, and findings wrap, not clip. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h2400dp-xhdpi")
class SlowDownloadDiagnosisLargeTextTest {
    @get:Rule val rule = createComposeRule()
    private val key = UnifiedTransferKey.of(EnvironmentId("diagnosis-large-text"), "ab".repeat(20))
    private fun detail(at: Long) = UnifiedTransferDetails.resolve(key, listOf(EnvironmentTransferSnapshot(key.environment,
        EnvironmentAvailability.LIVE, true, at, listOf(UnifiedTransferObservation(key, "Film", "Film", 1_000L, 250_000, true,
            0L, 0L, null, swarm = SwarmHealthFacts("Local engine", 0, 0, null, null, 40, null))))), null, at + 10)

    private fun assertFits(tag: String) {
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        val target = rule.onNodeWithTag(tag)
        target.assertHeightIsAtLeast(48.dp)
        val b = target.getUnclippedBoundsInRoot()
        assertTrue("$tag not clipped horizontally: $b in $root", b.left >= root.left && b.right <= root.right)
    }

    @Test fun controlsKeepTheTouchTargetAtDefaultTextSize() {
        // Material's default button height is 40dp; the explicit minimum is what makes these 48dp at 100% text.
        rule.setContent { ChunksTheme { SlowDownloadDiagnosisSection(detail(1_000)) } }
        assertFits("slow-download-diagnosis-start")
        rule.onNodeWithTag("slow-download-diagnosis-start").performClick()
        rule.waitForIdle()
        assertFits("slow-download-diagnosis-cancel")
    }

    @Test fun controlsAndFindingsFitAtTwoHundredPercent() {
        val current = mutableStateOf(detail(1_000))
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, 2f)) {
                ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { SlowDownloadDiagnosisSection(current.value) } }
            }
        }
        assertFits("slow-download-diagnosis-start")
        rule.onNodeWithTag("slow-download-diagnosis-start").performClick()
        rule.waitForIdle()
        assertFits("slow-download-diagnosis-cancel")
        current.value = detail(12_000)
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("40 peer addresses are known", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        assertFits("slow-download-diagnosis-start")
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        val status = rule.onNodeWithTag("slow-download-diagnosis-status").getUnclippedBoundsInRoot()
        assertTrue("findings wrap within the width: $status in $root", status.left >= root.left && status.right <= root.right)
    }
}
