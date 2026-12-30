package io.github.gamesbyian.chunks

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.media.MediaActivityLog
import io.github.gamesbyian.chunks.media.MediaActivityStep
import io.github.gamesbyian.chunks.media.MediaTransferKey
import io.github.gamesbyian.chunks.model.EnvironmentAvailability
import io.github.gamesbyian.chunks.model.EnvironmentId
import io.github.gamesbyian.chunks.model.EnvironmentTransferSnapshot
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.model.UnifiedTransferObservation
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
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xhdpi")
class ActivityStripTest {
    @get:Rule val rule = createComposeRule()
    private val open = EnvironmentId("open")
    private val locked = EnvironmentId("locked")
    private fun row(env: EnvironmentId, n: Int) = UnifiedTransferObservation(UnifiedTransferKey.of(env, "$n".repeat(40)), "Job $n", "Job $n",
        null, null, null, null, null, null)
    private fun snapshot(env: EnvironmentId, vararg rows: UnifiedTransferObservation) = EnvironmentTransferSnapshot(env,
        if (rows.isEmpty()) EnvironmentAvailability.LOCKED else EnvironmentAvailability.LIVE, true, 100L, rows.toList())
    private fun media(env: EnvironmentId, n: Int) = MediaTransferKey.of(row(env, n).key)

    @Test fun itTakesItsOwnRoomAboveTheFooterAndNoneWhenIdle() {
        var items by mutableStateOf(emptyList<StripItem>())
        rule.setContent { ChunksTheme { Surface { Column(Modifier.fillMaxSize().background(ChunksColors.Background)) {
            Box(Modifier.weight(1f).fillMaxWidth().testTag("list")) { Text("Transfers") }
            ActivityStrip(items)
            Box(Modifier.testTag("footer")) {
                AuthenticatedTransfersFooter(optionsOpen = null, onTransfers = {}, onAdd = {}, onOptions = {}, onConnections = {}) }
        } } } }
        fun bounds(tag: String) = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        assertEquals(bounds("footer").top, bounds("list").bottom)
        rule.onNodeWithTag(ChunksSemantics.ACTIVITY_STRIP).assertDoesNotExist()
        rule.runOnIdle { items = listOf(StripItem("a", "Getting artwork", true, done = 3, details = listOf("Job 1: getting artwork", "Job 2: artwork found")),
            StripItem("b", "Setting file priority", true, 2, 8)) }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ACTIVITY_STRIP).assertExists()
        assertEquals("the list ends where the strip begins", bounds("list").bottom, bounds(ChunksSemantics.ACTIVITY_STRIP).top)
        assertEquals("nothing is drawn over the footer", bounds("footer").top, bounds(ChunksSemantics.ACTIVITY_STRIP).bottom)
        rule.onNodeWithText("Getting artwork · 3 done").assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/activity-strip-running.png")
        rule.onNodeWithText("Job 2: artwork found").assertDoesNotExist()
        rule.onNodeWithText("+1").performClick()
        rule.onNodeWithText("Setting file priority · 2 of 8").assertExists()
        rule.onNodeWithText("Job 2: artwork found").assertExists()
        rule.onRoot().captureRoboImage("build/chunks-visual/activity-strip-expanded.png")
        rule.runOnIdle { items = emptyList() }
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ACTIVITY_STRIP).assertDoesNotExist()
        assertEquals(bounds("footer").top, bounds("list").bottom)
    }

    @Test @Config(qualifiers = "w320dp-h700dp-xhdpi", fontScale = 2f)
    fun largeTextKeepsTheStripReadableAndTappable() {
        rule.setContent { ChunksTheme { Surface { ActivityStrip(listOf(
            StripItem("a", "Artwork: 12 found, 3 unavailable, 1 failed", false, problem = true, details = listOf("Job 1: failed, will be tried again")))) } } }
        rule.onNodeWithTag(ChunksSemantics.ACTIVITY_STRIP).assertHeightIsAtLeast(48.dp)
        rule.onRoot().captureRoboImage("build/chunks-visual/activity-strip-320-200pct.png")
    }

    @Test fun rootShowsConcurrentExactReceiptsAndHidesAnUnadmittedClient() {
        val local = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL
        var showAddRoot by mutableStateOf(true)
        var failure by mutableStateOf(true)
        val job = StripItem("checking", "Checking the Add on this device", true)
        val unknown = StripItem("unadmitted", "Other account receipt", false, problem = true)
        rule.setContent { ChunksTheme { Surface {
            Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth().testTag("root")) {
                    Text(if (showAddRoot) "Add workspace" else "Options workspace")
                }
                RootTransferActivity(listOf(local to job, locked to unknown), null, {}, null, "", emptyList(), {},
                    if (failure) StripItem("local-screen", "Removal unconfirmed", false,
                        problem = true, dismiss = { failure = false }) else null)
                Box(Modifier.testTag("footer")) {
                    AuthenticatedTransfersFooter(optionsOpen = null, onTransfers = {}, onAdd = {}, onOptions = {}, onConnections = {})
                }
            }
        } } }
        rule.waitUntil(10_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText("Checking the Add on this device"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        rule.onNodeWithText("+1").performClick()
        rule.onNodeWithText("Removal unconfirmed").assertExists()
        rule.onNodeWithText("Other account receipt").assertDoesNotExist()
        rule.runOnIdle { showAddRoot = false }
        rule.onNodeWithText("Options workspace").assertExists()
        rule.onNodeWithText("Removal unconfirmed").assertExists()
        rule.onNode(androidx.compose.ui.test.hasContentDescription("Dismiss Removal unconfirmed")).performClick()
        rule.onNodeWithText("Removal unconfirmed").assertDoesNotExist()
        rule.onNodeWithText("Checking the Add on this device").assertExists()
        assertEquals(rule.onNodeWithTag("footer").getUnclippedBoundsInRoot().top,
            rule.onNodeWithTag(ChunksSemantics.ACTIVITY_STRIP).getUnclippedBoundsInRoot().bottom)
    }

    @Test fun rootOperationDisplayStateKeepsLocalButClearsRemoteNoticesOnAccountChange() {
        var account by mutableStateOf("first-account")
        lateinit var operations: RootOperationActivityState
        val local = StripItem("local", "Local result", false, problem = true)
        val lifecycle = StripItem("lifecycle", "Remote lifecycle result", false, problem = true)
        val copy = StripItem("copy", "Remote copy result", false, problem = true)
        rule.setContent { operations = rememberRootOperationActivity(null, account) }
        rule.runOnIdle {
            operations.local.value = local
            operations.remoteLifecycle.value = lifecycle
            operations.remoteCopy.value = copy
        }
        rule.runOnIdle {
            assertEquals(lifecycle, operations.remoteLifecycle.value)
            assertEquals(copy, operations.remoteCopy.value)
            account = "second-account"
        }
        rule.runOnIdle {
            assertEquals(local, operations.local.value)
            assertEquals(null, operations.remoteLifecycle.value)
            assertEquals(null, operations.remoteCopy.value)
        }
    }

    @Test fun legacyBatchNoticeLeavesWithItsAuthenticatedAccount() {
        val alias = RemoteVerifiedUiIdentity.aliasScopeOf(
            io.github.gamesbyian.chunks.rpc.RemoteCredentials("https://fixture.example/rpc", "fixture", "local-test"))
        val remote = requireNotNull(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.serverIdOfAliasScope(alias))
        var connected by mutableStateOf(true)
        val item = StripItem("legacy-batch", "One remote transfer confirmed", false, justNow = true)
        rule.setContent {
            ChunksTheme {
                RootTransferActivity(emptyList(), null, {}, remote.takeIf { connected }, alias, emptyList(), {}, null,
                    remoteActivity = listOf(item))
            }
        }
        rule.waitUntil(10_000) {
            rule.onAllNodes(androidx.compose.ui.test.hasText(item.text)).fetchSemanticsNodes().size == 1
        }
        rule.runOnIdle { connected = false }
        rule.onNodeWithText(item.text).assertDoesNotExist()
    }

    @Test fun artworkWorkOfALockedClientIsNeverNamedOrCounted() {
        var steps by mutableStateOf(mapOf(media(open, 1) to MediaActivityStep.IDENTIFYING, media(locked, 2) to MediaActivityStep.IDENTIFYING))
        var shown: StripItem? = null
        rule.setContent { shown = artworkActivity(steps, listOf(snapshot(open, row(open, 1)), snapshot(locked))) }
        rule.runOnIdle {
            assertEquals(listOf("Job 1: identifying"), shown!!.details)
            assertEquals(0, shown!!.done)
        }
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { steps = steps + (media(open, 1) to MediaActivityStep.FOUND)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications() }
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeBy(1_000)
        assertEquals("the locked client's own work keeps nothing busy here", "Artwork: 1 found", shown!!.text)
        rule.mainClock.advanceTimeBy(6_000)
        assertEquals("a result is shown briefly, then the strip is idle", null, shown)
    }

    @Test fun outcomesAreToldApartAndMissingArtworkAloneIsNotWork() {
        val log = MediaActivityLog()
        val names = (1..4).associate { media(open, it) to "Job $it" }
        assertTrue("nothing asked for means nothing listed", log.steps.value.isEmpty())
        val ends = listOf(MediaActivityStep.FOUND, MediaActivityStep.UNAVAILABLE, MediaActivityStep.FAILED, null)
        val pieces = names.keys.map { log.begin(it, MediaActivityStep.QUEUED) }
        assertEquals("Identifying artwork", artworkStripItem(log.steps.value, names).text)
        ends.zip(pieces) { end, piece -> if (end != null) piece.outcome = end; piece.end() }
        val done = artworkStripItem(log.steps.value, names)
        assertEquals("Artwork: 1 found, 1 unavailable, 1 failed, 1 to try later", done.text)
        assertTrue(!done.running && done.problem)
        log.begin(media(open, 1), MediaActivityStep.RETRIEVING)
        assertEquals("a new wave counts only its own transfers", setOf(media(open, 1)), log.steps.value.keys)
    }

    @Test fun verifiedRestoreExpiresAndUncertainRestoreStaysDismissible() {
        lateinit var recovery: MutableState<StripItem?>
        rule.setContent {
            recovery = rememberRecoveryStripItem(row(open, 1).key, 0)
            ChunksTheme { ActivityStrip(listOfNotNull(recovery.value)) }
        }
        rule.runOnIdle { recovery.value = StripItem("restore", "Files verified and transfer started.", false, justNow = true) }
        rule.onNodeWithText("Files verified and transfer started.").assertExists()
        rule.mainClock.advanceTimeBy(6_000)
        rule.onNodeWithText("Files verified and transfer started.").assertDoesNotExist()
        rule.runOnIdle {
            recovery.value = StripItem("restore", "Restore needs attention", false, problem = true,
                details = listOf("Start is unconfirmed"), dismiss = { recovery.value = null })
        }
        rule.mainClock.advanceTimeBy(6_000)
        rule.onNodeWithText("Restore needs attention").performClick()
        rule.onNodeWithText("Start is unconfirmed").assertExists()
        rule.onNodeWithContentDescription("Dismiss Restore needs attention").performClick()
        rule.onNodeWithText("Restore needs attention").assertDoesNotExist()
    }

    @Test fun nestedWorkOnOneTransferEndsOnce() {
        val log = MediaActivityLog()
        val key = media(open, 1)
        val lookup = log.begin(key, MediaActivityStep.IDENTIFYING)
        val image = log.begin(key, MediaActivityStep.RETRIEVING)
        lookup.outcome = MediaActivityStep.FOUND
        lookup.end()
        lookup.end()
        assertEquals("its image is still on the way", MediaActivityStep.RETRIEVING, log.steps.value[key])
        image.outcome = MediaActivityStep.FAILED
        image.end()
        assertEquals(MediaActivityStep.FAILED, log.steps.value[key])
    }
}
