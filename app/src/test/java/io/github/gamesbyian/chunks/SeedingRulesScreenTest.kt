package io.github.gamesbyian.chunks

import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import io.github.gamesbyian.chunks.seeding.SeedingRuleStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SeedingRulesScreenTest {
    @get:Rule val rule = createComposeRule()
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val box = SeedingEnvironment.server("https://box.example/rutorrent2/plugins/httprpc/action.php", "ian")
    private val environments = listOf(SeedingEnvironment.local(), box)

    private fun field(label: String) = rule.onNode(hasSetTextAction() and hasText(label, substring = true))

    @Test fun compactExplanationLeavesRuleScopeTruthfulAndDetailsOneTapAway() {
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                SeedingRulesScreen(environments) {}
            } }
        }
        rule.onNodeWithText(
            "Rules apply only to new transfers. On a remote client they apply only after you turn them on for it."
        ).assertExists()
        rule.onNodeWithText("New transfers on this device get any matching upload limit", substring = true)
            .assertDoesNotExist()
        rule.onNodeWithText("What these rules do today").performClick()
        rule.onNodeWithText("New transfers on this device get any matching upload limit", substring = true)
            .assertExists()
        rule.onNodeWithText("Hide rule explanation").performClick()
        rule.onNodeWithText("New transfers on this device get any matching upload limit", substring = true)
            .assertDoesNotExist()
        rule.onNodeWithText("New rule").assertExists()
    }

    /** Saving runs off the main thread; the screen says "Saved." once the store has it. */
    private fun awaitSaved(ready: (SeedingRuleStore.Snapshot) -> Boolean) = rule.waitUntil(5_000) {
        ready(SeedingRuleStore(context).load()) && rule.onAllNodesWithText("Saved.").fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun createAScopedRuleWithExactUnitsAndItPersists() {
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } } }
        rule.onNodeWithText("What these rules do today").assertExists()
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("https://tracker.example/announce")
        rule.onNodeWithText("is not a tracker domain", substring = true).assertExists()
        rule.onNodeWithText("Save rule").performScrollTo().assertIsNotEnabled()
        field("Tracker domains").performTextReplacement("iptorrents.com")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        field("Upload limit").performScrollTo().performTextReplacement("24 kbps")
        rule.onNodeWithText("24 kbit/s (2.9 KiB/s)").assertExists()
        // Only the local device, not the server.
        rule.onNodeWithText(box.label).performScrollTo().performClick()
        rule.onRoot().captureRoboImage("build/chunks-visual/seeding-editor.png")
        rule.onNodeWithText("Save rule").performScrollTo().assertIsEnabled().performClick()
        awaitSaved { it.rules.size == 1 }
        rule.onNodeWithText("1. Iptorrents · Ratio 1.00 · 24 kbit/s").assertExists()
        rule.onNodeWithText("Applies to: On this device").assertExists()
        rule.onNodeWithText("Local: matching future additions only").assertExists()
        rule.onNodeWithText("Remote enforcement depends on each client’s settings.", substring = true).assertDoesNotExist()

        val stored = SeedingRuleStore(context).load().rules.single()
        assertEquals(setOf("iptorrents.com"), stored.trackerDomains)
        assertEquals(setOf(SeedingEnvironment.LOCAL_ID), stored.environments)
        assertEquals(3_000L, stored.policy.uploadLimit!!.bytesPerSecond)
        assertTrue("the server is known, so it is not a future client", box.id in stored.knownEnvironments)
        assertFalse(stored.nameIsCustom)
        // Searching changes only the visible list, never its persisted policy.
        field("Find seeding rules").performTextReplacement("unrelated-query")
        rule.onNodeWithText("No rules match this search.", substring = true).assertExists()
        assertEquals(1, SeedingRuleStore(context).load().rules.size)
        field("Find seeding rules").performTextReplacement("IPTORRENTS")
        rule.onNodeWithText("1. Iptorrents · Ratio 1.00 · 24 kbit/s").assertExists()
        assertEquals(1, matchingSeedingRules(listOf(stored), "ipt", mapOf(box.id to box.label)).size)
        rule.onRoot().captureRoboImage("build/chunks-visual/seeding-list.png")
    }

    @Test fun aria2GrantsOnlyTheDedicatedCapSwitch() {
        val switch = io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(context)
        val authority = "aria2-rule-caps:fixture"
        val env = SeedingEnvironment("remote:" + "ab".repeat(32), "aria2", true,
            previewOnly = true, ariaCapAuthority = authority)
        rule.setContent { ChunksTheme { Surface { SeedingRulesScreen(listOf(env)) {} } } }
        rule.onNodeWithText("Review defaults", substring = true).performClick()
        val toggle = hasText("Apply aria2 upload limits while Chunks is open") and isEnabled()
        for (wanted in listOf(true, false)) {
            rule.waitUntil(10_000) { rule.onAllNodes(toggle).fetchSemanticsNodes().isNotEmpty() }
            rule.onNode(toggle).performScrollTo().performClick()
            rule.waitUntil(10_000) { (switch.ariaActivation(authority) != null) == wanted }
            assertFalse(switch.enabled(env.id))
        }
    }

    @Test fun remoteEnforcementIsOffByDefaultAndTheSwitchShowsOnlyTheSavedValue() {
        val switch = io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(context)
        assertFalse(switch.enabled(box.id))
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } }
        }
        rule.onNodeWithText("Review defaults", substring = true).performClick()
        val toggle = rule.onNode(androidx.compose.ui.test.hasTestTag(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT))
        // The saved value is read, and each change saved, off the main thread. The switch is disabled meanwhile.
        fun awaitToggle() = rule.waitUntil(10_000) { rule.onAllNodes(isEnabled() and
            androidx.compose.ui.test.hasTestTag(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT)).fetchSemanticsNodes().isNotEmpty() }
        awaitToggle()
        rule.onNodeWithText("Off: nothing is sent to this remote client.").performScrollTo().assertExists()
        toggle.performScrollTo().assertIsEnabled()
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.ToggleableState,
                androidx.compose.ui.state.ToggleableState.Off))
        toggle.performClick()
        awaitToggle()
        assertTrue("persisted for this exact server only", switch.enabled(box.id))
        assertFalse(switch.enabled(SeedingEnvironment.LOCAL_ID))
        rule.onNodeWithText("Transfers added to this remote client from now on follow these rules", substring = true).assertExists()
        toggle.performClick()
        awaitToggle()
        assertFalse(switch.enabled(box.id))
    }

    @Test fun savedDefaultExplainsItsScopeAndCanBeResetWithoutChangingOtherPolicies() {
        val store = SeedingRuleStore(context)
        assertTrue(store.save(SeedingRuleStore.Snapshot(
            emptyList(), mapOf(SeedingEnvironment.LOCAL_ID to io.github.gamesbyian.chunks.seeding.SeedingPolicy())
        )))
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } }
        }
        rule.onNodeWithText("Review defaults · 2 clients · 1 saved").assertExists()
        rule.onNodeWithText("Using your saved preference", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Review defaults", substring = true).performClick()
        rule.onNodeWithText("Using your saved preference", substring = true).assertExists()
        rule.onNodeWithText("Reset to automatic").performScrollTo().performClick()
        rule.onNodeWithText("Restore the automatic default for On this device?", substring = true).assertExists()
        rule.onNodeWithText("Keep default").performClick()
        assertTrue(store.load().defaults.containsKey(SeedingEnvironment.LOCAL_ID))
        rule.onNodeWithText("Reset to automatic").performScrollTo().performClick()
        rule.onNodeWithText("Confirm reset").performClick()
        awaitSaved { !it.defaults.containsKey(SeedingEnvironment.LOCAL_ID) }
    }

    @Test
    @Config(sdk = [35], qualifiers = "w320dp-h700dp-mdpi", fontScale = 2.0f)
    fun searchingDefaultEnvironmentsIsReadOnlyAtSmallLargeTextSize() {
        val store = SeedingRuleStore(context)
        val saved = io.github.gamesbyian.chunks.seeding.SeedingPolicy()
        assertTrue(store.save(SeedingRuleStore.Snapshot(
            emptyList(), mapOf(SeedingEnvironment.LOCAL_ID to saved))))
        assertEquals(listOf(SeedingEnvironment.local()),
            matchingSeedingEnvironments(environments, "On THIS device"))
        assertEquals(environments,
            matchingSeedingEnvironments(environments, "  "))
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                SeedingRulesScreen(environments) {}
            } }
        }
        rule.onNodeWithText("Review defaults", substring = true).performScrollTo().performClick()
        field("Find client defaults").performScrollTo()
            .performTextReplacement("no-such-environment")
        rule.onNodeWithText("No client defaults match this search", substring = true)
            .assertExists()
        assertTrue(store.load().defaults.containsKey(SeedingEnvironment.LOCAL_ID))
        field("Find client defaults").performScrollTo().performTextReplacement("local")
        rule.onNodeWithText("Showing 1 of 2 client defaults").assertExists()
        rule.onNodeWithText("Using your saved preference", substring = true).assertExists()
        assertEquals(1, store.load().defaults.size)
    }

    @Test fun searchRemainsClearableWhenAnEnvironmentDisappears() {
        val available = mutableStateOf(environments)
        rule.setContent {
            ChunksTheme { Surface(color = ChunksColors.Background) {
                SeedingRulesScreen(available.value) {}
            } }
        }
        rule.onNodeWithText("Review defaults", substring = true).performClick()
        field("Find client defaults").performScrollTo().performTextReplacement("no-such-environment")
        rule.runOnIdle { available.value = listOf(SeedingEnvironment.local()) }
        field("Find client defaults").performScrollTo().performTextReplacement("")
        rule.onNodeWithText("Applies to new transfers on this device", substring = true).assertExists()
    }

    @Test fun ambiguousUnitsBlockSavingAndDeleteNeedsConfirmation() {
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        field("Upload limit").performScrollTo().performTextReplacement("24k")
        rule.onNodeWithText("is ambiguous", substring = true).assertExists()
        rule.onNodeWithText("Save rule").performScrollTo().assertIsNotEnabled()
        field("Upload limit").performScrollTo().performTextReplacement("")
        rule.onNodeWithText("Save rule").performScrollTo().performClick()
        awaitSaved { it.rules.size == 1 }
        rule.onNodeWithText("Delete…").performScrollTo().performClick()
        rule.onNodeWithText("Keep").performClick()
        assertEquals(1, SeedingRuleStore(context).load().rules.size)
        rule.onNodeWithText("Delete…").performScrollTo().performClick()
        rule.onNodeWithText("Delete rule").performClick()
        awaitSaved { it.rules.isEmpty() }
    }

    @Test fun tryingARuleShowsWhichSavedRuleWinsWhereTheyOverlapBeforeSaving() {
        val store = SeedingRuleStore(context)
        val club = io.github.gamesbyian.chunks.seeding.SeedingRule("club", "Club", true, setOf("iptorrents.com"),
            policy = io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = java.math.BigDecimal("2")),
            environments = setOf(SeedingEnvironment.LOCAL_ID), knownEnvironments = setOf(SeedingEnvironment.LOCAL_ID, box.id))
        assertTrue(store.save(SeedingRuleStore.Snapshot(listOf(club), emptyMap())))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("tracker.iptorrents.com")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        rule.onNodeWithText("\u201cClub\u201d is earlier in your saved order and also matches tracker.iptorrents.com on " +
            "${SeedingEnvironment.local().label} with different limits, so it applies there instead of this rule.")
            .performScrollTo().assertExists()
        rule.onNodeWithText("existing transfers keep the limits they were given", substring = true).assertExists()
        // A preview, not a save.
        assertEquals(listOf(club), SeedingRuleStore(context).load().rules)
        field("Tracker domains").performTextReplacement("other.example")
        rule.onNodeWithText("No other rule matches these trackers on these clients with different limits.")
            .performScrollTo().assertExists()
    }

    @Test fun checkingCurrentTransfersIsAReadOnlyDryRunOnlyOnRequestAndClearsWhenTheDraftChanges() {
        val store = SeedingRuleStore(context)
        assertTrue(store.save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        var reads = 0
        val ratio3 = io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = java.math.BigDecimal("3"))
        fun f(hash: String, host: String?) = io.github.gamesbyian.chunks.seeding.SeedingController.Facts(
            hash, 2_000, host?.let { listOf("https://$it/announce") }, if (host == null) null else false)
        val snapshot = SeedingDryRunSnapshot(listOf(f("a", "tracker.example.org"), f("b", null), f("c", "other.net"))) {
            if (it == "a") io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(ratio3,
                io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null) else null
        }
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = environment == SeedingEnvironment.LOCAL_ID
            override suspend fun read(environment: String): SeedingDryRunRead {
                assertEquals(SeedingEnvironment.LOCAL_ID, environment)
                reads++; return SeedingDryRunRead.Ready(snapshot)
            }
        }
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            SeedingRulesScreen(environments, dryRun = source) {}
        } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        rule.onNodeWithText("Current transfers on ${box.label} can't be checked until Chunks is connected to it.")
            .performScrollTo().assertExists()
        assertEquals("nothing is read before the owner asks", 0, reads)
        val label = SeedingEnvironment.local().label
        rule.onNodeWithText("Check current transfers on $label").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, reads)
        rule.onNodeWithText("Checked 3 transfers on $label now.").performScrollTo().assertExists()
        rule.onNodeWithText("This rule would apply to 1 if it were added after saving: 1 currently has different limits.")
            .assertExists()
        rule.onNodeWithText("1 transfer is still fetching tracker details, so it can't be checked yet.").assertExists()
        rule.onNodeWithText("Nothing was changed. Existing transfers keep the limits they were given.").assertExists()
        assertEquals("a dry run never saves", emptyList<io.github.gamesbyian.chunks.seeding.SeedingRule>(),
            SeedingRuleStore(context).load().rules)
        // A different draft never shows the earlier draft's result.
        field("Stop at ratio").performScrollTo().performTextReplacement("2")
        rule.onNodeWithText("Checked 3 transfers on $label now.").assertDoesNotExist()
    }

    @Test fun twoEqualClientLabelsRetainIndependentScopeColoursAndFollowTheSharedSwitch() {
        val ids = listOf("a".repeat(64), "b".repeat(64))
        val clients = ids.map { SeedingEnvironment("remote:$it", "Box", server = true, previewOnly = true) }
        val hues = listOf(io.github.gamesbyian.chunks.model.EnvironmentHue.CYAN,
            io.github.gamesbyian.chunks.model.EnvironmentHue.PINK)
        val palette = EnvironmentColourStore(context)
        assertTrue(palette.setShowEnvironmentColours(true))
        ids.forEachIndexed { i, id ->
            assertTrue(palette.choose(io.github.gamesbyian.chunks.model.EnvironmentId(id), hues[i]))
        }
        val saved = io.github.gamesbyian.chunks.seeding.SeedingRule("two", "Both", true, setOf("example.org"),
            policy = io.github.gamesbyian.chunks.seeding.SeedingPolicy(), environments = clients.map { it.id }.toSet())
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(listOf(saved), emptyMap())))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            SeedingRulesScreen(clients) {}
        } } }
        val label = "Applies to: Box, Box"
        fun spans() = rule.onNodeWithText(label).fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.Text].single().spanStyles
        rule.waitUntil(5_000) { spans().size == 2 }
        assertEquals(hues.map { androidx.compose.ui.graphics.Color(it.argb) }, spans().map { it.item.color })
        assertEquals(listOf(12 to 15, 17 to 20), spans().map { it.start to it.end })
        assertTrue(palette.setShowEnvironmentColours(false))
        rule.waitUntil(5_000) { spans().isEmpty() }
        assertEquals(saved.environments, SeedingRuleStore(context).load().rules.single().environments)
    }

    @Test fun previewOnlyChecksReportedHostsWithoutCreatingAnApplyPlan() {
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        val env = box.copy(label = "aria2", previewOnly = true)
        var reads = 0
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = environment == env.id
            override suspend fun read(environment: String): SeedingDryRunRead {
                assertEquals(env.id, environment)
                reads++
                val facts = io.github.gamesbyian.chunks.seeding.SeedingController.Facts(
                    "a".repeat(40), 0L, listOf("https://announce.example.org/"), null)
                return SeedingDryRunRead.Ready(SeedingDryRunSnapshot(listOf(
                    facts, facts.copy(infoHash = "b".repeat(40), trackerUrls = null))) { null })
            }
        }
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            SeedingRulesScreen(listOf(SeedingEnvironment.local(), env), dryRun = source) {}
        } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        rule.onNodeWithText("aria2 · preview only").assertExists()
        assertEquals(0, reads)
        rule.onNodeWithText("Check current transfers on aria2").performScrollTo().performClick()
        rule.onNodeWithText("Matching this rule · 1 · First in rule order · 1").performScrollTo().assertExists()
        rule.onNodeWithText("Unknown · 1 · No match · 0").assertExists()
        rule.onNodeWithText("Apply to existing transfers on aria2").assertDoesNotExist()
        assertEquals(1, reads)
    }

    @Test fun eachConnectedRemoteClientGetsItsOwnReadOnlyCheckAndAnUnavailableReadSaysWhy() {
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        val requested = mutableListOf<String>()
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = environment == box.id
            override suspend fun read(environment: String): SeedingDryRunRead {
                requested += environment
                return SeedingDryRunRead.Unavailable(
                    "This client's transfers are locked. Unlock them in Transfers, then check again.")
            }
        }
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            SeedingRulesScreen(environments, dryRun = source) {}
        } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        val local = SeedingEnvironment.local().label
        rule.onNodeWithText("Check current transfers on $local").assertDoesNotExist()
        rule.onNodeWithText("Current transfers on $local can't be checked until Chunks is connected to it.")
            .performScrollTo().assertExists()
        rule.onNodeWithText("Check current transfers on ${box.label}").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf(box.id), requested)
        rule.onNodeWithText("This client's transfers are locked. Unlock them in Transfers, then check again.")
            .performScrollTo().assertExists()
    }

    @Test fun applyingToExistingTransfersSavesTheRuleFirstAndReportsEachOutcome() {
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        val ratio2 = io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = java.math.BigDecimal("2"))
        val assignments = mutableMapOf(
            "a" to io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(ratio2,
                io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null),
            "b" to io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(ratio2,
                io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.DEFAULT, null,
                stopAttemptedReason = "earlier"))
        val store = object : io.github.gamesbyian.chunks.seeding.SeedingController.AssignmentStore {
            override fun epoch(): Long = 1
            override fun setEpoch(ms: Long) = false
            override fun get(infoHash: String) = assignments[infoHash]
            override fun put(infoHash: String, assignment: io.github.gamesbyian.chunks.seeding.SeedingController.Assignment): Boolean {
                assignments[infoHash] = assignment; return true
            }
        }
        val facts = listOf("a", "b").map {
            io.github.gamesbyian.chunks.seeding.SeedingController.Facts(it, 2_000, listOf("https://example.org/a"), false)
        }
        var enforcedOnBox = false
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = true
            override suspend fun read(environment: String) = SeedingDryRunRead.Ready(SeedingDryRunSnapshot(facts,
                applyStore = if (environment == box.id && !enforcedOnBox) null else store) { assignments[it] })
        }
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) {
            SeedingRulesScreen(environments, dryRun = source) {}
        } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        // A remote client where Smart Seeding is off offers no Apply.
        rule.onNodeWithText("Check current transfers on ${box.label}").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Smart Seeding isn't applying rules on ${box.label}", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("Review applying to 2 transfers on ${box.label}").assertDoesNotExist()
        val local = SeedingEnvironment.local().label
        rule.onNodeWithText("Check current transfers on $local").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("This can stop seeding sooner", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("Transfers already paused by a rule stay paused", substring = true).assertExists()
        rule.onNodeWithText("Review applying to 2 transfers on $local").performScrollTo().performClick()
        assertEquals("reviewing changes nothing", ratio2, assignments.getValue("a").policy)
        rule.onNodeWithText("Save this rule and change the limits of 2 existing transfers on $local?").performScrollTo().assertExists()
        rule.onNodeWithText("Save and apply").performScrollTo().performClick()
        rule.waitUntil(10_000) { rule.onAllNodesWithText("Changed the limits of 2 existing transfers on $local", substring = true)
            .fetchSemanticsNodes().isNotEmpty() }
        val saved = SeedingRuleStore(context).load().rules.single()
        assertEquals(java.math.BigDecimal("1"), saved.policy.ratioGoal)
        listOf("a", "b").forEach {
            assertEquals(saved.policy, assignments.getValue(it).policy)
            assertEquals(saved.id, assignments.getValue(it).ruleId)
        }
        assertEquals("an uncertain earlier Pause stays recorded", "earlier", assignments.getValue("b").stopAttemptedReason)
        rule.onNodeWithText("Changed the limits of 2 existing transfers on $local", substring = true).assertExists()
    }

    @Test fun aStoppingRuleThatCanMatchPrivateTorrentsSaysTrackerRequirementsAreUnchecked() {
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        // Seeding without a limit can't fall short of a tracker's minimum: no note.
        rule.onNodeWithText("Tracker requirements").assertDoesNotExist()
        field("Stop at ratio").performScrollTo().performTextReplacement("1")
        rule.onNodeWithText("This rule can match private torrents.", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("can't promise this rule meets them", substring = true).assertExists()
        rule.onNodeWithText("Private only").performScrollTo().performClick()
        rule.onNodeWithText("This rule is for private torrents.", substring = true).performScrollTo().assertExists()
        rule.onNodeWithText("Public only").performScrollTo().performClick()
        rule.onNodeWithText("Tracker requirements").assertDoesNotExist()
    }
    @Test fun anUploadLimitIsPerTransferAndNamesTheClientThatCannotApplyIt() {
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(emptyList(), emptyMap())))
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments) {} } } }
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        rule.onNodeWithText("for each matching transfer", substring = true).assertDoesNotExist()
        field("Upload limit per transfer").performScrollTo().performTextReplacement("24 KiB/s")
        rule.onNodeWithText("for each matching transfer, not a total shared by them.", substring = true)
            .performScrollTo().assertExists()
        // A new rule covers every client, including the rTorrent account, which is named.
        rule.onNodeWithText("${box.label} has no per-transfer upload limit, so it isn't applied there. " +
            "Chunks never turns it into a shared limit for all transfers.", substring = true).performScrollTo().assertExists()
        // Without the rTorrent account in scope there is nothing to name.
        rule.onNodeWithText(box.label).performScrollTo().performClick()
        rule.onNodeWithText("no per-transfer upload limit", substring = true).assertDoesNotExist()
        rule.onNodeWithText("not a total shared by them.", substring = true).assertExists()
    }
    @Test fun aDisconnectedClientShowsOnlyLabelledLastKnownRecordsForAnEditedRuleAndSendsNothing() {
        val ratio2 = io.github.gamesbyian.chunks.seeding.SeedingPolicy(ratioGoal = java.math.BigDecimal("2"))
        val club = io.github.gamesbyian.chunks.seeding.SeedingRule("club", "Club", true, setOf("example.org"),
            policy = ratio2, environments = setOf(box.id))
        assertTrue(SeedingRuleStore(context).save(SeedingRuleStore.Snapshot(listOf(club), emptyMap())))
        val store = io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore(context, box.id)
        val byClub = io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(ratio2,
            io.github.gamesbyian.chunks.seeding.SeedingResolution.Source.RULE, "club")
        assertTrue(store.put("1".repeat(40), byClub))
        assertTrue(store.put("2".repeat(40), byClub.copy(stoppedByRule = "ratio")))
        assertTrue(store.put("3".repeat(40), byClub.copy(stopAttemptedReason = "ratio")))
        assertTrue(store.put("4".repeat(40), byClub.copy(ruleId = "other")))
        assertTrue(store.put("5".repeat(40), io.github.gamesbyian.chunks.seeding.SeedingController.Assignment(null, null, null)))
        var reads = 0
        val source = object : SeedingDryRunSource {
            override fun checkable(environment: String) = false
            override suspend fun read(environment: String): SeedingDryRunRead { reads++; error("never read live") }
            override suspend fun lastKnown(environment: String, ruleId: String) =
                LocalOnlySeedingDryRunSource(context).lastKnown(environment, ruleId)
        }
        rule.setContent { ChunksTheme { Surface(color = ChunksColors.Background) { SeedingRulesScreen(environments, source) {} } } }
        // A new rule has no records anywhere yet: nothing to show.
        rule.onNodeWithText("New rule").performClick()
        field("Tracker domains").performTextReplacement("example.org")
        rule.onNodeWithText("Show last known for ${box.label}").assertDoesNotExist()
        rule.onNodeWithText("Cancel").performScrollTo().performClick()

        rule.onNodeWithText("Edit").performScrollTo().performClick()
        field("Stop at ratio").performScrollTo().performTextReplacement("3")
        rule.onNodeWithText("Show last known for ${box.label}").performScrollTo().performClick()
        rule.waitUntil(10_000) {
            rule.onAllNodes(hasText("own records", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        listOf(
            "Last known: 3 transfers on ${box.label} were given this rule's limits.",
            "3 have different limits than this edit. If saved, they keep them. Applying to existing transfers is " +
                "offered only after a check while ${box.label} is connected.",
            "1 was paused by this rule.",
            "1 has a Pause that was sent but never confirmed. Whether it is paused is uncertain, and Chunks won't send it again.",
            "This is from Chunks' own records, not read from ${box.label} now, which may have changed since. " +
                "Nothing is sent to ${box.label}, and no other client is changed."
        ).forEach { rule.onNodeWithText(it).performScrollTo().assertExists() }
        rule.onNodeWithText("Apply to existing transfers on ${box.label}").assertDoesNotExist()
        assertEquals(0, reads)
        // Reading the record changed none of them.
        assertEquals(byClub.copy(stopAttemptedReason = "ratio"), store.get("3".repeat(40)))
    }
}
