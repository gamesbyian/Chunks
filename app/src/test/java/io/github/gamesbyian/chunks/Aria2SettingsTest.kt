package io.github.gamesbyian.chunks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import io.github.gamesbyian.chunks.rpc.Aria2GlobalLimits
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2WaitingQueue
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Aria2SettingsTest {
    @get:Rule val rule = createComposeRule()
    private val sent = mutableListOf<Pair<Aria2Limit, Long>>()

    private fun open(active: Int, draft: NativeSettingsDraft? = null) {
        val values = JSONObject().put("max-concurrent-downloads", "5")
            .put("max-overall-download-limit", "0").put("max-overall-upload-limit", "65537")
            .put("bt-max-open-files", "100").put("seed-ratio", "1.0").put("enable-http-keep-alive", "true")
        val limits = Aria2GlobalLimits.from(Any(), values, Aria2WaitingQueue(active, 0, emptyList()))
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Aria2LimitForm("Studio", limits, draft) { field, target -> sent += field to target }
                }
            }
        }
    }

    private fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()

    @Test fun reviewSwitchAndCancelBeforeManualChange() {
        open(1, NativeSettingsDraft("enable-http-keep-alive", 0))
        rule.onNodeWithText("New HTTP download keep-alive on Studio · On → Off").assertExists()
        click("Cancel")
        click("Change New HTTP download keep-alive")
        assertTrue(sent.isEmpty())
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.KEEP_ALIVE to 0L), sent)
    }

    @Test fun portableDraftUsesOrdinaryConfirmationAndCannotWriteUntilApplied() {
        open(1, NativeSettingsDraft("max-overall-upload-limit", 0))
        rule.onNodeWithText("Overall upload on Studio · 65537 bytes/s → Unlimited").assertExists()
        assertTrue(sent.isEmpty())
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.UPLOAD to 0L), sent)
    }

    @Test fun portableSeedRatioKeepsItsHundredthsAndCommaEntryIsADecimalPoint() {
        open(1, NativeSettingsDraft("seed-ratio", 150))
        rule.onNodeWithText("New torrent seed ratio on Studio · 1 → 1.5").assertExists()
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.SEED_RATIO to 150L), sent)
        sent.clear()
        click("Cancel")
        click("Change New torrent seed ratio")
        rule.onNodeWithText("New torrent seed ratio").performTextInput("2,25")
        click("Review aria2 limit")
        rule.onNodeWithText("New torrent seed ratio on Studio · 1 → 2.25").assertExists()
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.SEED_RATIO to 225L), sent)
    }

    @Test fun portableDraftCannotOfferUnsupportedOrOutOfRangeValue() {
        open(0, NativeSettingsDraft("max-overall-upload-limit", Long.MAX_VALUE))
        rule.onNodeWithText("Change Overall upload").assertExists()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun portableOpenFilesDraftAlsoRequiresIdleQueue() {
        open(1, NativeSettingsDraft("bt-max-open-files", 200))
        rule.onNodeWithText("Change Open files across multi-file jobs").assertIsNotEnabled()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun portableDraftCannotBypassActiveQueueGuard() {
        open(1, NativeSettingsDraft("max-concurrent-downloads", 2))
        rule.onNodeWithText("Change Concurrent downloads").assertIsNotEnabled()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun keepSkippedFilesRequiresExplicitReviewAndNeverTravelsInReports() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50").put("bt-remove-unselected-file", "true")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("bt-remove-unselected-file", 0L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        assertFalse(PortableNativeSettings.capture(before).containsKey("bt-remove-unselected-file"))
        rule.onNodeWithText("Keep skipped files").assertDoesNotExist()
        click("Review keeping skipped files")
        assertNull(sentTransfer)
        click("Keep skipped files")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.REMOVE_SKIPPED to 0L, sentTransfer)
    }

    @Test fun portableTransferLimitsOpenExistingReviewWithoutChangingDaemonCaps() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("max-download-limit", 2048L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        rule.onNodeWithText("Download limit · 4096 bytes/s → 2048 bytes/s").assertExists()
        assertNull(sentTransfer)
        click("Apply transfer limit")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.DOWNLOAD to 2048L, sentTransfer)
    }

    @Test fun portableSeedRatioUsesHundredthsAndExplicitConfirmation() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50").put("seed-ratio", "1.0").put("seed-time", "20")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        val type = PortableNativeSettings.Client.ARIA2_TRANSFER
        val text = PortableNativeSettings.export(type, PortableNativeSettings.capture(before))
        assertEquals(100L, PortableNativeSettings.parse(type, text)?.get("seed-ratio"))
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("seed-ratio", 225L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        rule.onNodeWithText("Seed ratio · 1 → 2.25").assertExists()
        assertNull(sentTransfer)
        click("Apply transfer limit")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.SEED_RATIO to 225L, sentTransfer)
    }

    @Test fun portableSeedRatioKeepsItsHundredthsAndCommaEntryIsADecimalPoint() {
        open(1, NativeSettingsDraft("seed-ratio", 150))
        rule.onNodeWithText("New torrent seed ratio on Studio · 1 → 1.5").assertExists()
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.SEED_RATIO to 150L), sent)
        sent.clear()
        click("Cancel")
        click("Change New torrent seed ratio")
        rule.onNodeWithText("New torrent seed ratio").performTextInput("2,25")
        click("Review aria2 limit")
        rule.onNodeWithText("New torrent seed ratio on Studio · 1 → 2.25").assertExists()
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.WEB_MIN_SPLIT to 1048576L), sent)
    }

    @Test fun portableDraftCannotOfferUnsupportedOrOutOfRangeValue() {
        open(0, NativeSettingsDraft("max-overall-upload-limit", Long.MAX_VALUE))
        rule.onNodeWithText("Change Overall upload").assertExists()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun portableOpenFilesDraftAlsoRequiresIdleQueue() {
        open(1, NativeSettingsDraft("bt-max-open-files", 200))
        rule.onNodeWithText("Change Open files across multi-file jobs").assertIsNotEnabled()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun portableDraftCannotBypassActiveQueueGuard() {
        open(1, NativeSettingsDraft("max-concurrent-downloads", 2))
        rule.onNodeWithText("Change Concurrent downloads").assertIsNotEnabled()
        rule.onNodeWithText("Apply aria2 limit").assertDoesNotExist()
        assertTrue(sent.isEmpty())
    }

    @Test fun keepSkippedFilesRequiresExplicitReviewAndNeverTravelsInReports() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50").put("bt-remove-unselected-file", "true")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("bt-remove-unselected-file", 0L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        assertFalse(PortableNativeSettings.capture(before).containsKey("bt-remove-unselected-file"))
        rule.onNodeWithText("Keep skipped files").assertDoesNotExist()
        click("Review keeping skipped files")
        assertNull(sentTransfer)
        click("Keep skipped files")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.REMOVE_SKIPPED to 0L, sentTransfer)
    }

    @Test fun portableTransferLimitsOpenExistingReviewWithoutChangingDaemonCaps() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("max-download-limit", 2048L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        rule.onNodeWithText("Download limit · 4096 bytes/s → 2048 bytes/s").assertExists()
        assertNull(sentTransfer)
        click("Apply transfer limit")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.DOWNLOAD to 2048L, sentTransfer)
    }

    @Test fun webSeedReviewShowsBothUnchangedLimitsBeforeApplyingPortableSplitSize() {
        val row = io.github.gamesbyian.chunks.rpc.Aria2Rpc.Torrent(
            "1".repeat(16), "a".repeat(40), "test", "/tmp",
            io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, false, 128L, 0, 0, 0, 0)
        val options = JSONObject().put("max-download-limit", "4096").put("max-upload-limit", "0")
            .put("bt-max-peers", "50").put("split", "5").put("max-connection-per-server", "1").put("min-split-size", "20971520")
        val global = JSONObject().put("max-overall-download-limit", "10000").put("max-overall-upload-limit", "20000")
        val before = io.github.gamesbyian.chunks.rpc.Aria2TransferLimits.from(row, Any(), options, global)
        val type = PortableNativeSettings.Client.ARIA2_TRANSFER
        val text = PortableNativeSettings.export(type, PortableNativeSettings.capture(before))
        assertEquals(20971520L, PortableNativeSettings.parse(type, text)?.get("min-split-size"))
        var sentTransfer: Pair<io.github.gamesbyian.chunks.rpc.Aria2TransferLimit, Long>? = null
        rule.setContent { ChunksTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Aria2TransferLimitForm(before, "Studio", {}, NativeSettingsDraft("min-split-size", 1048576L)) { field, target ->
                    sentTransfer = field to target
                }
            }
        } }
        rule.onNodeWithText("Web seed minimum split size · 20971520 bytes → 1048576 bytes").assertExists()
        rule.onNodeWithText("Web seed connections per file stays at 5.").assertExists()
        rule.onNodeWithText("Web seed connections per server stays at 1.").assertExists()
        assertNull(sentTransfer)
        click("Apply transfer limit")
        assertEquals(io.github.gamesbyian.chunks.rpc.Aria2TransferLimit.WEB_MIN_SPLIT to 1048576L, sentTransfer)
    }

    @Test fun blockerNavigationUsesOriginalPagesAndWraps() {
        val reasons = List(18) { if (it == 0 || it == 17) listOf("Waiting") else emptyList() }
        val pages = mutableListOf<Int>()
        rule.setContent { ChunksTheme { Column(Modifier.verticalScroll(rememberScrollState())) { QueueBlockers(reasons) { pages.add(it) } } } }
        click("Show position 1 in queue")
        click("Next blocking job")
        click("Show position 18 in queue")
        click("Next blocking job")
        click("Show position 1 in queue")
        assertEquals(listOf(0, 2, 0), pages)
        assertTrue(sent.isEmpty())
    }

    @Test fun concurrencyIsIdleOnlyAndRequiresReviewEvenForOneSlot() {
        open(0)
        click("Change Concurrent downloads")
        val input = rule.onNode(hasSetTextAction())
        input.performTextReplacement("0")
        rule.onNodeWithText("Review aria2 limit").assertIsNotEnabled()
        input.performTextReplacement("1")
        click("Review aria2 limit")
        rule.onNodeWithText("Concurrent downloads on Studio · 5 → 1").assertExists()
        click("Cancel")
        assertTrue(sent.isEmpty())
    }

    @Test fun rateZeroMeansUnlimitedAndDoesNotOfferAnActiveQueueChange() {
        open(1)
        rule.onNodeWithText("Change Concurrent downloads").assertIsNotEnabled()
        click("Change Overall upload")
        rule.onNode(hasSetTextAction()).performTextReplacement("0")
        click("Review aria2 limit")
        rule.onNodeWithText("Overall upload on Studio · 65537 bytes/s → Unlimited").assertExists()
        assertTrue(sent.isEmpty())
        click("Apply aria2 limit")
        assertEquals(listOf(Aria2Limit.UPLOAD to 0L), sent)
    }
}
