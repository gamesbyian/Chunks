package io.github.gamesbyian.chunks

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasClickAction
import androidx.test.uiautomator.UiDevice
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.media.ChunksMedia
import io.github.gamesbyian.chunks.media.MediaPrivacySettings
import io.github.gamesbyian.chunks.debug.ArtworkFixtureHostActivity
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Installed Add-choice semantics only; no provider requests or BitTorrent writes. */
@RunWith(AndroidJUnit4::class)
class AddArtworkChoiceInstrumentedTest {
    @get:Rule val rule = createAndroidComposeRule<ArtworkFixtureHostActivity>()
    private val media by lazy {
        ChunksMedia.get(InstrumentationRegistry.getInstrumentation().targetContext)
    }
    private lateinit var previous: MediaPrivacySettings
    private val mounts = AtomicInteger()
    private val disposals = AtomicInteger()
    private val label = "Automatically identify and fetch artwork & metadata"

    private fun count(nodes: List<SemanticsNode>?, matcher: SemanticsMatcher): String =
        nodes?.count(matcher::matches)?.coerceAtMost(3)?.toString() ?: "unavailable"

    private fun setFixtureContent(content: @Composable () -> Unit) {
        rule.runOnUiThread { rule.activity.installFixture(content) }
    }

    @Before fun preserveSettings() {
        previous = media.loadSettings()
    }

    @After fun restoreSettings() {
        media.updateSettings(previous)
        org.junit.Assert.assertEquals("Restore this test's media settings", previous, media.loadSettings())
    }

    @Test fun defaultCheckedInAddWithoutOnlineConsentAndExplicitOptOutWorks() =
        verifyOptOut(recreateAfterClick = false)

    @Test fun explicitOptOutRemainsRenderedAfterRealActivityRecreation() =
        verifyOptOut(recreateAfterClick = true)

    private fun verifyOptOut(recreateAfterClick: Boolean) {
        media.updateSettings(MediaPrivacySettings(
            onlineLookupConsent = false, automaticLookup = false,
            showArtwork = true, downloadArtwork = true))
        val automatic = mutableStateOf(true)
        val changes = AtomicInteger()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        val tag = hasTestTag(ChunksSemantics.ADD_ARTWORK_CHOICE)
        val text = hasText(label)
        val target = tag and text
        val root = isRoot()
        setFixtureContent {
            DisposableEffect(Unit) {
                mounts.incrementAndGet()
                onDispose { disposals.incrementAndGet() }
            }
            MaterialTheme {
                AddArtworkChoice(automatic = automatic.value, enabled = true,
                    onAutomatic = { changes.incrementAndGet(); automatic.value = it })
            }
        }
        // Preserve a real single UI click. Require a unique actionable
        // control before each click; never replay an uncertain action.
        val disclosure = hasText("Artwork & metadata")
        ForegroundFocusWitness.atBoundary(
            ForegroundFocusWitness.Stage.ARTWORK_DISCLOSURE, device, rule.activity.packageName,
            { rule.runOnUiThread { rule.activity.hasWindowFocus() } }
        ) {
            rule.waitUntil(5_000) {
                rule.onAllNodes(disclosure and hasClickAction() and isEnabled()).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            rule.onNode(disclosure).performClick()
            rule.waitUntil(5_000) {
                rule.onAllNodes(target and isEnabled() and hasClickAction()).fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
        }
        rule.onNode(target).assertIsOn()
        var clickAttempted = false
        var lifecycle: Lifecycle.State? = null
        var focused: Boolean? = null
        var optedOut: Boolean? = null
        var nodes: Int? = null
        var renderedOff: Boolean? = null
        var snapshot: List<SemanticsNode>? = null
        val clickHost = rule.activity
        var sameActivity: Boolean? = null
        try {
            ForegroundFocusWitness.atBoundary(
                ForegroundFocusWitness.Stage.ARTWORK_TOGGLE, device, rule.activity.packageName,
                { rule.runOnUiThread { rule.activity.hasWindowFocus() } }
            ) {
                clickAttempted = true
                rule.onNode(target).performClick()
                if (recreateAfterClick) {
                    org.junit.Assert.assertEquals("Recreate only after the actual opt-out callback", 1, changes.get())
                    rule.activityRule.scenario.recreate()
                    org.junit.Assert.assertNotSame("A new Activity must own the next composition", clickHost, rule.activity)
                }
                // The callback can run before Compose publishes the updated semantics.
                // Read the same control again without dispatching another click.
                val off = SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off)
                rule.waitUntil(5_000) {
                    nodes = null
                    renderedOff = null
                    snapshot = null
                    rule.runOnUiThread {
                        lifecycle = rule.activity.lifecycle.currentState
                        focused = rule.activity.hasWindowFocus()
                        sameActivity = rule.activity === clickHost
                        optedOut = !automatic.value
                    }
                    // After the actual click and callback, read the resumed Compose
                    // hierarchy even if the Activity is not the focused window.
                    // A focus change neither proves nor invalidates rendered Off.
                    if (changes.get() == 0 || lifecycle != Lifecycle.State.RESUMED) return@waitUntil false
                    val observed = rule.onAllNodes(root or tag or text)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    snapshot = observed
                    val matching = observed.filter(target::matches)
                    nodes = matching.size
                    renderedOff = matching.singleOrNull()?.let(off::matches)
                    renderedOff == true
                }
                rule.onNode(target).assertIsOff()
                rule.runOnIdle {
                    org.junit.Assert.assertEquals("Exactly one opt-out callback", 1, changes.get())
                    org.junit.Assert.assertFalse(automatic.value)
                    org.junit.Assert.assertFalse(media.loadSettings().onlineLookupConsent)
                    if (recreateAfterClick) {
                        org.junit.Assert.assertTrue("The original composition must dispose", disposals.get() >= 1)
                        org.junit.Assert.assertTrue("The new Activity must mount the retained fixture", mounts.get() >= 2)
                    }
                }
                android.util.Log.i(ForegroundFocusWitness.TAG,
                    "CHUNKS_SAFE_DIAG artwork-toggle-ready focused=${focused ?: "unavailable"} " +
                        "sameActivity=${sameActivity ?: "unavailable"}")
            }
        } catch (failure: Throwable) {
            // Capture actual callback count without another semantics lookup.
            // Preserve the failure and do not replay the click.
            runCatching {
                val category = when (failure) {
                    is ComposeTimeoutException -> "timeout"
                    is AssertionError -> "assertion"
                    is IllegalStateException -> "illegal-state"
                    else -> "other"
                }
                android.util.Log.i(ForegroundFocusWitness.TAG,
                    "CHUNKS_SAFE_DIAG artwork-toggle attempted=$clickAttempted callbacks=${changes.get().coerceAtMost(3)}")
                android.util.Log.i(ForegroundFocusWitness.TAG,
                    "CHUNKS_SAFE_DIAG artwork-readback category=$category lifecycle=${lifecycle?.name ?: "unavailable"} " +
                        "focused=${focused ?: "unavailable"} optedOut=${optedOut ?: "unavailable"} " +
                        "nodes=${nodes?.coerceAtMost(3) ?: "unavailable"} renderedOff=${renderedOff ?: "unavailable"}")
                android.util.Log.i(ForegroundFocusWitness.TAG,
                    "CHUNKS_SAFE_DIAG artwork-toggle-host mounts=${mounts.get().coerceAtMost(3)} " +
                        "disposals=${disposals.get().coerceAtMost(3)} roots=${count(snapshot, root)} " +
                        "tagged=${count(snapshot, tag)} labelled=${count(snapshot, text)} " +
                        "sameActivity=${sameActivity ?: "unavailable"}")
            }
            throw failure
        }
    }


    @Test fun activeDetailsNeverOffersAddOnlyArtworkPreference() {
        media.updateSettings(MediaPrivacySettings(
            onlineLookupConsent = false, automaticLookup = false,
            showArtwork = true, downloadArtwork = true))
        val key = io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(
            io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, "a".repeat(40))
        setFixtureContent {
            DisposableEffect(Unit) {
                mounts.incrementAndGet()
                onDispose { disposals.incrementAndGet() }
            }
            MaterialTheme {
                TransferMediaDetailSection(key, "Hackers.1995")
            }
        }
        // A positive Details control must be composed before the absence
        // assertions can demonstrate that Add-only preferences are absent.
        // Keep the real shared section, rather than injecting a fake control.
        val root = isRoot()
        val choose = hasText("Choose artwork")
        val edit = hasText("Edit identification")
        val heading = hasText("Artwork & media information")
        val addPreference = hasText(label)
        val actionable = hasClickAction() and isEnabled()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        ForegroundFocusWitness.atBoundary(
            ForegroundFocusWitness.Stage.ARTWORK_DETAILS, device, rule.activity.packageName,
            { rule.runOnUiThread { rule.activity.hasWindowFocus() } }
        ) {
            var ready = 0
            var detailsSnapshot = emptyList<SemanticsNode>()
            var lastMatchingNodes: List<SemanticsNode>? = null
            try {
                rule.waitUntil(5_000) {
                    // An empty snapshot is still waiting for rendered Details.
                    // Sample the positive control and the absence witnesses together.
                    ready = 0
                    lastMatchingNodes = null
                    detailsSnapshot = rule.onAllNodes(root or choose or edit or heading or addPreference)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    val nodes = detailsSnapshot.filter(choose::matches)
                    ready = nodes.count(actionable::matches)
                    lastMatchingNodes = nodes
                    ready == 1
                }
            } catch (failure: Throwable) {
                runCatching {
                    val lifecycle = runCatching { rule.activity.lifecycle.currentState.name }
                        .getOrDefault("unavailable")
                    val nodes = lastMatchingNodes
                    val inRoot = runCatching {
                        nodes?.count {
                            val bounds = it.boundsInRoot
                            bounds.width > 0 && bounds.height > 0
                        }?.coerceAtMost(3)?.toString()
                    }.getOrNull() ?: "unavailable"
                    android.util.Log.i(ForegroundFocusWitness.TAG,
                        "CHUNKS_SAFE_DIAG artwork-details lifecycle=$lifecycle snapshot=${nodes != null} " +
                            "matching=${(nodes?.size ?: 0).coerceAtMost(3)} actionable=${ready.coerceAtMost(3)} " +
                            "inRoot=$inRoot")
                    val observed = detailsSnapshot.takeIf { nodes != null }
                    android.util.Log.i(ForegroundFocusWitness.TAG,
                        "CHUNKS_SAFE_DIAG artwork-details-host mounts=${mounts.get().coerceAtMost(3)} " +
                            "disposals=${disposals.get().coerceAtMost(3)} roots=${count(observed, root)} " +
                            "choose=${count(observed, choose)} edit=${count(observed, edit)}")
                }
                throw failure
            }
            org.junit.Assert.assertEquals("One rendered Choose artwork control", 1,
                detailsSnapshot.count(choose::matches))
            org.junit.Assert.assertFalse("The old artwork heading is absent",
                detailsSnapshot.any(heading::matches))
            org.junit.Assert.assertFalse("The Add-only artwork preference is absent from Details",
                detailsSnapshot.any(addPreference::matches))
        }
    }

    @Test fun globallyHiddenArtworkDoesNotOfferAddChoice() {
        media.updateSettings(MediaPrivacySettings(
            onlineLookupConsent = true, automaticLookup = true,
            showArtwork = false, downloadArtwork = true))
        setFixtureContent {
            MaterialTheme {
                AddArtworkChoice(automatic = true, enabled = true, onAutomatic = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Artwork & metadata").assertDoesNotExist()
        rule.onNodeWithText(label).assertDoesNotExist()
    }

    @Test fun globallyDisabledArtworkCollectionDoesNotOfferAddChoice() {
        media.updateSettings(MediaPrivacySettings(
            onlineLookupConsent = true, automaticLookup = true,
            showArtwork = true, downloadArtwork = false))
        setFixtureContent {
            MaterialTheme {
                AddArtworkChoice(automatic = true, enabled = true, onAutomatic = {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Artwork & metadata").assertDoesNotExist()
        rule.onNodeWithText(label).assertDoesNotExist()
    }
}
