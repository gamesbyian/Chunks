package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi")
class RemoteBatchLifecycleLargeTextTest {
    @get:Rule val rule = createComposeRule()

    private val selected = listOf(
        RemoteTransfer("1".repeat(40), "First stopped item", 1000, 100, false, "/p"),
        RemoteTransfer("2".repeat(40), "Second started item", 1000, 100, true, "/p")
    )

    @Test fun narrowTwoHundredPercentActionsFitTwoAcrossAndCannotBypassMutationLease() {
        var attempts = 0
        var settled = 0
        val commands = mutableListOf<String>()
        rule.setContent {
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, 2f)) {
                ChunksTheme {
                    Surface {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            RemoteBatchLifecyclePanel(
                                selected = selected,
                                enabled = true,
                                onMutationStarted = { attempts++; false },
                                onSettled = { settled++ },
                                performLifecycle = { hash, _ ->
                                    commands += hash
                                    LifecycleOutcome.Verified(true)
                                }
                            )
                        }
                    }
                }
            }
        }

        val start = rule.onNode(hasText("Start 1") and hasClickAction()).getUnclippedBoundsInRoot()
        val stop = rule.onNode(hasText("Stop 1") and hasClickAction()).getUnclippedBoundsInRoot()
        assertEquals("Start/Stop must share one row at 200% text", start.top, stop.top)
        assertTrue("Start/Stop targets must not overlap", start.right <= stop.left)
        assertTrue(start.bottom - start.top >= 48.dp)
        assertTrue(stop.bottom - stop.top >= 48.dp)
        
        rule.onNodeWithText("Start 1").performClick()

        rule.onNodeWithText("Cancel").performScrollTo()
        val confirm = rule.onNode(hasText("Confirm Start") and hasClickAction()).getUnclippedBoundsInRoot()
        val cancel = rule.onNode(hasText("Cancel") and hasClickAction()).getUnclippedBoundsInRoot()
        assertEquals("Confirm/Cancel must share one row at 200% text", confirm.top, cancel.top)
        assertTrue("Confirmation controls must not overlap", confirm.right <= cancel.left)
        assertTrue(confirm.bottom - confirm.top >= 48.dp)
        assertTrue(cancel.bottom - cancel.top >= 48.dp)
        
        rule.onNodeWithText("Cancel").performClick()
        assertEquals(0, attempts)

        rule.onNodeWithText("Stop 1").performScrollTo().performClick()
        rule.onNodeWithText("Confirm Stop").performScrollTo().performClick()
        rule.onNodeWithText("Another remote change or refresh is in progress. Nothing was sent.")
            .assertExists()
        assertEquals(1, attempts)
        assertEquals(0, settled)
        assertTrue("Gate refusal must never send a lifecycle RPC", commands.isEmpty())
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun legacyBatchesShareTheStripAndKeepIndependentResults() {
        val lifecycle = mutableStateOf<StripItem?>(null)
        val copy = mutableStateOf<StripItem?>(null)
        rule.setContent {
            ChunksTheme {
                Surface {
                    Column(Modifier.fillMaxSize()) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            RemoteBatchLifecyclePanel(selected, enabled = true, onMutationStarted = { true },
                                onSettled = {}, performLifecycle = { _, start -> LifecycleOutcome.Uncertain(start) },
                                activity = { lifecycle.value = it })
                            RemoteBatchLocalCopyPanel(selected, enabled = true,
                                run = { BatchCopyFeedback("Two Local destinations confirmed.", true) },
                                activity = { copy.value = it })
                        }
                        ActivityStrip(listOfNotNull(lifecycle.value, copy.value))
                    }
                }
            }
        }
        rule.onNodeWithText("Start 1").performScrollTo().performClick()
        rule.onNodeWithText("Confirm Start").performScrollTo().performClick()
        rule.waitUntil(5_000) { lifecycle.value?.problem == true }
        rule.onNodeWithText("Copy Transfer to the local device (2)…").performScrollTo().performClick()
        rule.onNodeWithText("Confirm copy to the local device").performScrollTo().performClick()
        rule.waitUntil(5_000) { copy.value?.justNow == true }
        rule.onNodeWithText("+1").performClick()
        val failure = requireNotNull(lifecycle.value)
        rule.onNodeWithContentDescription("Dismiss ${failure.text}").performClick()
        rule.onNodeWithText("Two Local destinations confirmed.").assertExists()
        assertNull(lifecycle.value)
    }

    @Test
    fun replacingOneSelectedJobClosesBothBatchReviewsEvenWhenCountsMatch() {
        val rows = mutableStateOf(selected)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    RemoteBatchLifecyclePanel(rows.value, enabled = true,
                        onMutationStarted = { error("The review did not authorize a command") },
                        onSettled = {}, performLifecycle = { _, _ -> error("No command was authorized") })
                    RemoteBatchLocalCopyPanel(rows.value, enabled = true,
                        run = { error("The review did not authorize a copy") })
                }
            }
        }
        rule.onNodeWithText("Start 1").performScrollTo().performClick()
        rule.onNodeWithText("Copy Transfer to the local device (2)…").performScrollTo().performClick()
        rule.onNodeWithText("Confirm Start").assertExists()
        rule.onNodeWithText("Confirm copy to the local device").assertExists()

        rule.runOnIdle { rows.value = listOf(selected.first().copy(hash = "3".repeat(40)), selected.last()) }

        rule.onNodeWithText("Confirm Start").assertDoesNotExist()
        rule.onNodeWithText("Confirm copy to the local device").assertDoesNotExist()
        rule.onNodeWithText("Start 1").assertExists()
        rule.onNodeWithText("Copy Transfer to the local device (2)…").assertExists()
    }

    @Test
    @Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
    fun largeTextRetainsLegibleBatchReviewOnWiderLocals() {
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                ChunksTheme {
                    Surface {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                            RemoteBatchLifecyclePanel(selected, enabled = false,
                                onMutationStarted = { false }, onSettled = {},
                                performLifecycle = { _, _ -> LifecycleOutcome.Verified(true) })
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("Start 1").assertExists()
        rule.onNodeWithText("Stop 1").assertExists()
        rule.onNodeWithText("Batch Start / Stop").assertExists()
    }
}
