package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledNativeControlsTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Test fun reviewsTrackerPolicyAndVerifiesAnonymousUploadOnlyAndSuperSeeding() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("chunksLocalObservations") == "authorized")
        assertTrue(Build.HARDWARE in setOf("ranchu", "goldfish"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(!LocalEngineHolder.dhtPreferred(context))
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "native-controls-fixture").toFile()
        val bytes = ByteArray(32_768) { (it % 211).toByte() }
        val file = folder.resolve("native-controls-fixture.bin").apply { writeBytes(bytes) }
        val torrent = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            file.name, listOf(TorrentMetainfoBuilder.Entry(listOf(file.name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = emptyList(), private = true, pieceLength = 16 * 1024))
        val hash = torrent.infoHashV1
        val launch = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        var ownsTransfer = false
        try {
            val engine = LocalEngineHolder.get(context)
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            val added = engine.addStopped(torrent.torrent, folder) as LocalAddResult.AddedStopped
            ownsTransfer = true
            ActivityScenario.launch<MainActivity>(launch).use { scenario ->
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                rule.waitUntil(30_000) { engine.status(hash)?.state == LocalTransferState.SEEDING }
                scenario.onActivity { LocalEngineService.start(it) }

                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
                fun press(text: String) = LazyComposeActions.activateOnce(rule, hasText(text) and hasClickAction())
                fun tag(value: String) = LazyComposeActions.activateOnce(rule, hasTestTag(value))
                fun shown(text: String) = rule.onAllNodes(hasText(text)).fetchSemanticsNodes().size == 1
                tag(OptionsCategory.ABOUT.tag)
                press("Read engine statistics")
                rule.waitUntil(20_000) { shown("Copy engine totals") }
                press("Measure rates and peer errors")
                rule.waitUntil(20_000) {
                    shown("Copy rates and peer errors") && shown("Copy connection and µTP counts")
                }
                press("Review sharing this sample…")
                press("Cancel sharing")
                press("Hide engine statistics")
                rule.waitUntil(10_000) { !shown("Copy connection and µTP counts") }
                press("All options")
                tag(OptionsCategory.SEEDING.tag)
                val slow = LocalEngineHolder.slowQueueReview(context)
                val originalExemption = requireNotNull(engine.queueActivity()).ignoreSlow
                press("Check queue activity")
                press("Review slow transfer policy")
                press("Cancel slow transfer change")
                assertEquals(slow, LocalEngineHolder.slowQueueReview(context))
                for (count in listOf(!slow.count, slow.count)) {
                    press("Review slow transfer policy")
                    press(if (count) "Count slow transfers next start" else "Use engine default next start")
                    rule.waitUntil(20_000) {
                        shown(if (count) "Next start · Count slow transfers"
                            else "Next start · Engine default, slow transfers may be exempt") &&
                            LocalEngineHolder.slowQueueReview(context) == slow.copy(count = count)
                    }
                    assertEquals(originalExemption, requireNotNull(engine.queueActivity()).ignoreSlow)
                }
                press("Close queue activity")
                press("All options")
                tag(OptionsCategory.PRIVACY.tag)
                val original = LocalEngineHolder.trackerPolicy(context)
                assertTrue(original.running && original.editable)
                assertEquals(io.github.gamesbyian.chunks.engine.LocalAnnouncePolicy(), original.saved)
                assertEquals(false, engine.anonymousMode())
                for (value in listOf(true, false)) {
                    tag("$ANONYMOUS_MODE_TAG.toggle")
                    rule.waitUntil(20_000) {
                        shown(localAnonymousModeStatus(value, value)) &&
                            LocalEngineHolder.anonymousModePreferred(context) == value && engine.anonymousMode() == value
                    }
                }
                val altered = original.saved.copy(allTiers = true, allTrackers = true, preferUdp = false, dhtFallback = true,
                    dhtReadOnly = true, dhtPrivacyLookups = true, bootstrap = "93.184.216.34:6881")
                press("DHT bootstrap nodes…")
                LazyComposeActions.replaceText(rule, hasText("IPv4:port, one per line"), altered.bootstrap)
                press("Hide DHT bootstrap nodes")
                press("Announce to every tier")
                press("Use all trackers in each selected tier")
                press("Prefer UDP on the same host")
                press("Only use DHT as a fallback for announces")
                press("Use read-only DHT")
                press("Obscure initial DHT peer lookups")
                for (target in listOf(altered, original.saved)) {
                    if (target == original.saved) press("Use tracker defaults")
                    val before = LocalEngineHolder.trackerPolicy(context)
                    press("Review tracker policy")
                    rule.waitUntil(20_000) { shown("Apply to all Local transfers, including private torrents?") }
                    assertEquals(before, LocalEngineHolder.trackerPolicy(context))
                    press("Apply tracker policy")
                    rule.waitUntil(20_000) {
                        shown("Tracker policy saved.") &&
                            LocalEngineHolder.trackerPolicy(context) == LocalTrackerReview(target, true, target.copy(bootstrap = "")) &&
                            shown("Bootstrap changes are pending until the Local engine next starts.") == (target == altered)
                    }
                    assertTrue(!LocalEngineHolder.dhtPreferred(context))
                }

                val initialExchange = LocalEngineHolder.exchangeReview(context)
                assertEquals(false, initialExchange.blocked)
                assertEquals(false, initialExchange.runningBlock)
                press("Review blocking peer exchange")
                press("Cancel peer exchange change")
                assertEquals(initialExchange, LocalEngineHolder.exchangeReview(context))
                for (blocked in listOf(true, false)) {
                    press(if (blocked) "Review blocking peer exchange" else "Review using transfer settings")
                    press(if (blocked) "Block peer exchange next start" else "Use transfer settings next start")
                    rule.waitUntil(20_000) {
                        shown("Peer exchange policy saved for the next engine start.") &&
                            LocalEngineHolder.exchangeReview(context) == initialExchange.copy(blocked = blocked)
                    }
                }
                val transports = LocalEngineHolder.transportReview(context)
                assertEquals(15, transports.saved.bits)
                assertEquals(transports.saved, transports.running?.effective)
                press("Accept incoming TCP")
                for (choice in listOf(transports.saved.copy(acceptTcp = false), transports.saved)) {
                    if (choice == transports.saved) press("Use peer transport defaults")
                    val before = LocalEngineHolder.transportReview(context)
                    press("Review peer transports")
                    assertEquals(before, LocalEngineHolder.transportReview(context))
                    press("Save peer transports")
                    rule.waitUntil(20_000) {
                        shown("Peer transports saved for the next engine start.") &&
                            shown("Changes pending until the next Local engine start.") == (choice != transports.saved) &&
                            LocalEngineHolder.transportReview(context) == transports.copy(saved = choice)
                    }
                }

                assertEquals(3, engine.webSeedLimit())
                for (limit in listOf(1, 3)) {
                    val before = LocalEngineHolder.webSeedReview(context)
                    LazyComposeActions.replaceText(rule, hasTestTag("local.webSeedLimit.value"), limit.toString())
                    press("Review web seed limit")
                    assertEquals(before, LocalEngineHolder.webSeedReview(context))
                    press("Apply web seed limit")
                    rule.waitUntil(20_000) {
                        shown("Web seed limit saved.") &&
                            LocalEngineHolder.webSeedReview(context) == WebSeedLimitReview(limit, engine, limit)
                    }
                    assertEquals(limit, engine.webSeedLimit())
                    assertEquals(original, LocalEngineHolder.trackerPolicy(context))
                }

                tag(ChunksSemantics.FOOTER_TRANSFERS)
                val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.local.$hash")
                rule.waitUntil(25_000) {
                    runCatching {
                        rule.onNode(hasScrollToIndexAction()).performScrollToNode(details)
                        rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                    }.getOrDefault(false)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
                // Wait for the exact child of the expanded section. Starting a lazy
                // list search before its asynchronous native read can scroll the
                // parent away and cancel the read.
                fun toggle(control: String, label: String) {
                    val match = hasTestTag(control) and hasText(label) and hasClickAction()
                    rule.waitUntil(20_000) { rule.onAllNodes(match).fetchSemanticsNodes().size == 1 }
                    rule.waitUntil(20_000) { rule.onAllNodes(match and isEnabled()).fetchSemanticsNodes().size == 1 }
                    LazyComposeActions.activateOnce(rule, match, scrollToTarget = false)
                }
                assertEquals(false, engine.superSeeding(hash))
                assertEquals(LocalTransferState.SEEDING, engine.status(hash)?.state)
                assertTrue(engine.status(hash)?.error == null)
                rule.waitUntil(20_000) { !LocalMutationFence.revision.blocksMutations() }
                DetailsActions.section(rule, DetailsSection.SPEED)
                tag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING)
                for (value in listOf(true, false)) {
                    toggle(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING_TOGGLE,
                        if (value) "Turn super-seeding on" else "Turn super-seeding off")
                    try {
                        rule.waitUntil(25_000) { engine.superSeeding(hash) == value }
                    } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                        val outcome = LocalDetailsRuns.outcomes[hash]
                        throw AssertionError("Native super-seeding did not reach $value. Details reported: ${outcome ?: "unavailable"}", timeout)
                    }
                    val nextLabel = if (value) "Turn super-seeding off" else "Turn super-seeding on"
                    rule.waitUntil(25_000) { shown(nextLabel) }
                }
                assertEquals(false to false, engine.uploadOnlyFlags(hash))
                tag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY)
                for (value in listOf(true, false)) {
                    toggle(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY_TOGGLE,
                        if (value) "Turn upload only on" else "Turn upload only off")
                    rule.waitUntil(25_000) {
                        shown(if (value) "Turn upload only off" else "Turn upload only on") &&
                            engine.uploadOnlyFlags(hash) == (value to value)
                    }
                }
                val discovery = requireNotNull(engine.discovery(hash))
                assertEquals(true, discovery.privateTorrent)
                assertEquals(false, discovery.engineLsd)
                assertTrue(discovery.lsdAllowed)
                DetailsActions.section(rule, DetailsSection.PEERS)
                toggle(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_LSD, "Block local network announcements")
                rule.waitUntil(25_000) {
                    engine.discovery(hash) == discovery.copy(lsdAllowed = false) &&
                        shown("Local network announcements are blocked for this transfer.")
                }
                val restore = hasTestTag(ChunksSemantics.DETAILS_LOCAL_DISCOVERY_LSD)
                assertEquals(1, rule.onAllNodes(restore and androidx.compose.ui.test.isNotEnabled())
                    .fetchSemanticsNodes().size)
                assertEquals(added.status.nativeReviewToken, engine.status(hash)?.nativeReviewToken)
                assertArrayEquals(bytes, file.readBytes())
            }
        } finally {
            context.stopService(Intent(context, LocalEngineService::class.java))
            if (ownsTransfer) assertTrue(requireNotNull(LocalEngineHolder.current()).removeKeepingData(hash))
            assertTrue(folder.deleteRecursively())
        }
    }
}
