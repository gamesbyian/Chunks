package io.github.gamesbyian.chunks

import android.content.Intent
import android.os.Build
import androidx.compose.ui.test.hasClickAction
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
                val altered = original.saved.copy(allTiers = true, allTrackers = true, preferUdp = false, dhtFallback = true)
                press("Announce to every tier")
                press("Use all trackers in each selected tier")
                press("Prefer UDP on the same host")
                press("Only use DHT as a fallback for announces")
                for (target in listOf(altered, original.saved)) {
                    if (target == original.saved) press("Use tracker defaults")
                    val before = LocalEngineHolder.trackerPolicy(context)
                    press("Review tracker policy")
                    rule.waitUntil(20_000) { shown("Apply to all Local transfers, including private torrents?") }
                    assertEquals(before, LocalEngineHolder.trackerPolicy(context))
                    press("Apply tracker policy")
                    rule.waitUntil(20_000) {
                        shown("Tracker policy saved.") &&
                            LocalEngineHolder.trackerPolicy(context) == LocalTrackerReview(target, true, target)
                    }
                    assertTrue(!LocalEngineHolder.dhtPreferred(context))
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
                assertEquals(false, engine.superSeeding(hash))
                tag(ChunksSemantics.DETAILS_LOCAL_SUPER_SEEDING)
                for (value in listOf(true, false)) {
                    press(if (value) "Turn super-seeding on" else "Turn super-seeding off")
                    rule.waitUntil(25_000) {
                        shown(if (value) "Turn super-seeding off" else "Turn super-seeding on") &&
                            engine.superSeeding(hash) == value
                    }
                }
                assertEquals(false to false, engine.uploadOnlyFlags(hash))
                tag(ChunksSemantics.DETAILS_LOCAL_UPLOAD_ONLY)
                for (value in listOf(true, false)) {
                    press(if (value) "Turn upload only on" else "Turn upload only off")
                    rule.waitUntil(25_000) {
                        shown(if (value) "Turn upload only off" else "Turn upload only on") &&
                            engine.uploadOnlyFlags(hash) == (value to value)
                    }
                }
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
