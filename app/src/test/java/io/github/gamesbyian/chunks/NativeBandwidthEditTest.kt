package io.github.gamesbyian.chunks

import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performScrollTo
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientSpeedModeEditor
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentClientKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Client settings: one reviewed client-wide change at a time, never sent without explicit Apply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class NativeBandwidthEditTest {
    @get:Rule val rule = createComposeRule()

    private class Daemon(var value: NativeBandwidth) : TorrentClient {
        override val kind = TorrentClientKind.QBITTORRENT
        var reads = 0
        val writes = mutableListOf<Pair<BandwidthField, BandwidthTarget>>()
        /** Simulates someone else changing the client between the review and Apply. */
        var changeBeforeNextRead: NativeBandwidth? = null
        override suspend fun nativeBandwidth(): NativeBandwidth {
            reads++
            changeBeforeNextRead?.let { value = it; changeBeforeNextRead = null }
            return value
        }
        override suspend fun setNativeBandwidth(reviewed: NativeBandwidth, field: BandwidthField, target: BandwidthTarget) {
            writes += field to target
            val bytes = (target as BandwidthTarget.Limit).bytesPerSecond
            value = when (field) {
                BandwidthField.UPLOAD -> value.copy(upload = NativeBandwidth.Limit(true, bytes, 0))
                else -> error("unused")
            }
        }
        val modeWrites = mutableListOf<Boolean>()
        override suspend fun setAlternativeLimitsActive(reviewed: NativeBandwidth, active: Boolean) {
            modeWrites += active
            value = value.copy(alternate = value.alternate!!.copy(enabled = active))
        }
        override suspend fun session() = error("unused")
        override suspend fun torrents() = error("unused")
        override suspend fun torrent(hash: String) = error("unused")
        override suspend fun files(hash: String) = error("unused")
        override suspend fun add(request: ClientAddRequest) = error("unused")
        override suspend fun setStarted(hash: String, started: Boolean) = error("unused")
        override suspend fun remove(hash: String, deleteData: Boolean) = error("unused")
        override suspend fun setFilePriorities(hash: String, priorities: Map<Int, ClientFilePriority>) = error("unused")
        override suspend fun setLocation(hash: String, directory: String, moveData: Boolean) = error("unused")
        override suspend fun recheck(hash: String) = error("unused")
    }

    private val initial = NativeBandwidth(NativeBandwidth.Limit(true, 72_704, 0), NativeBandwidth.Limit(false, 0, 0),
        NativeBandwidth.Alternate(false, 19_456, 0, zeroIsUnlimited = true), 1024)

    private fun render(daemon: Daemon, restartNote: String? = null) {
        val editor = ClientBandwidthEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
        val modeEditor = ClientSpeedModeEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
        rule.setContent {
            ChunksTheme {
                NativeBandwidthSettings("Studio", "qBittorrent", null, editor, restartNote, modeEditor = modeEditor) {
                    BandwidthReading.Configured(daemon.nativeBandwidth())
                }
            }
        }
        waitForText("Upload limit off")
    }

    private fun waitForText(text: String) = rule.waitUntil(10_000) {
        rule.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun reviewedUploadChangeIsSentOnceAndShownFromAFreshRead() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Change upload limit").performClick()
        rule.onNodeWithText("New upload limit (KiB/s)").performTextInput("64")
        rule.onNodeWithText("Review limit").performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Set the upload limit on Studio to 64.0 KiB/s? This changes the client itself and " +
            "applies to every transfer on it, not only those added with Chunks.").assertExists()
        rule.onNodeWithText("Apply change").performClick()
        waitForText("Changed: the client now reports the new upload limit.")
        waitForText("Upload limit · 64.0 KiB/s")
        assertEquals(listOf(BandwidthField.UPLOAD to BandwidthTarget.Limit(65_536)), daemon.writes)
    }

    /** O037/O043: switching back to normal limits is reviewed, sent once and shown from a fresh read. */
    @Test fun scheduleRefreshReplacesStaleModeAndRetiresOpenConfirmationWithoutWriting() {
        val daemon = Daemon(initial)
        val epoch = androidx.compose.runtime.mutableIntStateOf(0)
        val editor = ClientBandwidthEditor(daemon, 2, 0)
        val mode = ClientSpeedModeEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                NativeBandwidthSettings("Studio", "qBittorrent", null, editor, modeEditor = mode,
                    scheduleRevision = epoch.intValue) { BandwidthReading.Configured(daemon.nativeBandwidth()) }
            }
        }
        waitForText("Alternative limits inactive")
        rule.onNodeWithTag("chunks.native_bandwidth.mode").performClick()
        rule.onNodeWithTag("chunks.native_bandwidth.mode.apply").assertExists()
        rule.runOnIdle {
            daemon.value = initial.copy(alternate = initial.alternate!!.copy(enabled = true))
            epoch.intValue++
        }
        waitForText("Alternative limits active")
        rule.onNodeWithTag("chunks.native_bandwidth.mode.apply").assertDoesNotExist()
        rule.onNodeWithTag("chunks.native_bandwidth.mode").assertTextEquals("Switch to normal limits now")
        assertTrue(daemon.modeWrites.isEmpty() && daemon.writes.isEmpty())
    }

    @Test fun switchingTheModeIsReviewedSentOnceAndExplained() {
        val daemon = Daemon(initial.copy(alternate = initial.alternate!!.copy(enabled = true)))
        render(daemon)
        waitForText("Alternative limits active")
        rule.onNodeWithTag("chunks.native_bandwidth.mode").assertHeightIsAtLeast(48.dp).assertTextEquals("Switch to normal limits now").performClick()
        assertTrue(daemon.modeWrites.isEmpty())
        rule.onNodeWithText("turning the schedule off does not switch back by itself", substring = true).assertExists()
        rule.onNodeWithText("Cancel").performClick()
        assertTrue("cancel sends nothing", daemon.modeWrites.isEmpty())
        rule.onNodeWithTag("chunks.native_bandwidth.mode").performClick()
        rule.onNodeWithTag("chunks.native_bandwidth.mode.apply").assertHeightIsAtLeast(48.dp).performClick()
        waitForText("Switched: the client now reports its normal limits active.")
        waitForText("Alternative limits inactive")
        assertEquals(listOf(false), daemon.modeWrites)
        rule.onNodeWithTag("chunks.native_bandwidth.mode").assertTextEquals("Switch to alternative limits now")
    }

    @Test fun cancellingAReviewSendsNothing() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Change upload limit").performClick()
        rule.onNodeWithText("New upload limit (KiB/s)").performTextInput("64")
        rule.onNodeWithText("Review limit").performClick()
        rule.onNodeWithText("Cancel").performClick()
        rule.onNodeWithText("Change upload limit").assertExists()
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun aClientChangedSinceTheReviewIsNotWritten() {
        val daemon = Daemon(initial)
        render(daemon)
        rule.onNodeWithText("Change upload limit").performClick()
        rule.onNodeWithText("New upload limit (KiB/s)").performTextInput("64")
        rule.onNodeWithText("Review limit").performClick()
        val elsewhere = initial.copy(download = NativeBandwidth.Limit(true, 1_024, 0))
        daemon.changeBeforeNextRead = elsewhere
        rule.onNodeWithText("Apply change").performClick()
        waitForText("No change sent: the client's limits changed since you reviewed them. Check the current values.")
        waitForText("Download limit · 1.0 KiB/s")
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun aLiveOnlyClientSaysSoOnTheScreenAndInTheReview() {
        val daemon = Daemon(initial)
        render(daemon, RTORRENT_LIVE_ONLY_NOTE)
        rule.onNodeWithText(RTORRENT_LIVE_ONLY_NOTE).assertExists()
        rule.onNodeWithText("Change upload limit").performClick()
        rule.onNodeWithText("New upload limit (KiB/s)").performTextInput("64")
        rule.onNodeWithText("Review limit").performClick()
        rule.onNodeWithText("Set the upload limit on Studio to 64.0 KiB/s? This changes the client itself and " +
            "applies to every transfer on it, not only those added with Chunks. $RTORRENT_LIVE_ONLY_NOTE").assertExists()
        assertTrue(daemon.writes.isEmpty())
    }
    @Test fun importedModeOpensTheOrdinaryReviewAndSwitchesOnlyAfterApply() {
        val daemon = Daemon(initial)
        val editor = ClientBandwidthEditor(daemon, 2, 0)
        val mode = ClientSpeedModeEditor(daemon, 2, 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeBandwidthSettings("Studio", "qBittorrent", null, editor, modeEditor = mode) {
                        BandwidthReading.Configured(daemon.nativeBandwidth())
                    }
                }
            }
        }
        waitForText("Upload limit off")
        rule.onNodeWithText("Transfer native settings").performScrollTo().performClick()
        val kind = requireNotNull(NativeSettingsGroup.section("qBittorrent", NativeSettingsGroup.Category.BANDWIDTH))
        val saved = PortableNativeSettings.export(kind,
            PortableBandwidthSettings.capture(initial) + ("alternate-active" to 1L))
        rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextReplacement(saved)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Alternative mode: Active").performScrollTo().performClick()
        assertTrue(daemon.modeWrites.isEmpty())
        rule.onNodeWithTag("chunks.native_bandwidth.mode.apply").performScrollTo().performClick()
        waitForText("Alternative limits active")
        assertEquals(listOf(true), daemon.modeWrites)
        assertTrue(daemon.writes.isEmpty())
    }

    @Test fun importedUploadOpensExistingConfirmationAndWritesOnlyAfterApply() {
        val daemon = Daemon(initial)
        val editor = ClientBandwidthEditor(daemon, readbackAttempts = 2, readbackDelayMillis = 0)
        rule.setContent {
            ChunksTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    NativeBandwidthSettings("Studio", "qBittorrent", null, editor) {
                        BandwidthReading.Configured(daemon.nativeBandwidth())
                    }
                }
            }
        }
        waitForText("Upload limit off")
        rule.onNodeWithText("Transfer native settings").performScrollTo().performClick()
        val kind = requireNotNull(NativeSettingsGroup.section("qBittorrent", NativeSettingsGroup.Category.BANDWIDTH))
        val saved = PortableNativeSettings.export(kind, mapOf("upload-policy" to 65_536L))
        rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextReplacement(saved)
        rule.onNodeWithText("Compare native settings").performScrollTo().performClick()
        rule.onNodeWithText("Review saved Normal upload limit: 65536 B/s").performScrollTo().performClick()
        assertTrue(daemon.writes.isEmpty())
        rule.onNodeWithText("Apply change").performScrollTo().performClick()
        waitForText("Changed: the client now reports the new upload limit.")
        assertEquals(listOf(BandwidthField.UPLOAD to BandwidthTarget.Limit(65_536)), daemon.writes)
    }

}
