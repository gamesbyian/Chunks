package io.github.gamesbyian.chunks

import android.os.Bundle
import android.os.SystemClock
import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.model.RemoteBackendIdentity
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.model.Units
import io.github.gamesbyian.chunks.rpc.TransportFailure
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.BandwidthEditOutcome
import io.github.gamesbyian.chunks.rpc.BandwidthField
import io.github.gamesbyian.chunks.rpc.BandwidthTarget
import io.github.gamesbyian.chunks.rpc.ClientBandwidthEditor
import io.github.gamesbyian.chunks.rpc.NativeBandwidth
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientHashes
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc
import io.github.gamesbyian.chunks.rpc.RemoteAdmission
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.QueueField
import io.github.gamesbyian.chunks.rpc.QueueOrderMove
import io.github.gamesbyian.chunks.rpc.QueueTarget
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTorrentClients
import io.github.gamesbyian.chunks.rpc.TorrentClient
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.rpc.TransmissionClient
import io.github.gamesbyian.chunks.rpc.TransmissionReadOnlyRpc
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONObject

/**
 * Installed app against one disposable Transmission, qBittorrent or Deluge
 * daemon on the CI runner. The test preloads a
 * unique stopped fixture with the real client, then drives the app's own
 * Connections form (Transmission type) → canonical Transfers → Details
 * Start → Remove (keep files), with independent client readback after each.
 * It also verifies what Add can claim after a real daemon's reply is withheld.
 */
@RunWith(AndroidJUnit4::class)
class ProtocolClientInstalledJourneyTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val args: Bundle get() = InstrumentationRegistry.getArguments()
    private fun decoded(name: String): String =
        String(Base64.decode(requireNotNull(args.getString(name)) { name }, Base64.NO_WRAP), Charsets.UTF_8)

    private fun stage(name: String) {
        val diagnostic = args.getString("chunks_protocol_diagnostic_stages")
        if (diagnostic == "transmission") {
            when (name) {
                "add-fault-drop-one-write-present-origin-unverified",
                "add-fault-timeout-one-write-present-origin-unverified",
                "add-delayed-valid-ack-then-exact-verified-readback",
                "changed-default-refused-without-write" -> android.util.Log.i("ChunksTransmissionStages", name)
            }
            return
        }
        if (diagnostic == "authorized") {
            // Keep diagnostic milestones outside the strict AndroidJUnitRunner stream.
            when (name) {
                "smart-routing-exact-live-default-no-write",
                "native-bandwidth-confirmed-deluge",
                "native-bandwidth-options-exact-deluge",
                "native-bandwidth-edit-verified-and-restored-deluge",
                "add-dispatched-once",
                "transfer-receipt-kept-across-recreation",
                "add-receipt-kept-across-recreation",
                "move-source-deluge-public-definition-verified",
                "move-to-device-dispatched-once",
                "move-copy-verified-on-device",
                "move-source-retired-independently",
                "move-from-device-dispatched-once",
                "move-back-copy-verified-on-remote",
                "move-back-local-retired-independently",
                "choices-source-review-applied",
                "choices-source-review-preserved-with-blank-draft",
                "move-timeout-device-read-present",
                "move-timeout-device-read-not-observed",
                "move-timeout-device-read-unavailable",
                "move-timeout-copy-receipt-blocked",
                "move-timeout-copy-receipt-final",
                "move-timeout-copy-receipt-missing" -> android.util.Log.i("ChunksDelugeStages", name)
            }
        } else {
            InstrumentationRegistry.getInstrumentation().sendStatus(0,
                Bundle().apply { putString("chunks_stage", name) })
        }
    }

    private fun visible(text: String) =
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitFor(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        try {
            rule.waitUntil(timeoutMs, condition)
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            val count = rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().size
            throw AssertionError("Timed out: $what ($count lazy scrollers)", failure)
        }
    }

    private fun scrollToNode(matcher: androidx.compose.ui.test.SemanticsMatcher) {
        // Lazy lists compose rows only when scrolled to; Details is a plain
        // scrolling column. Try the lazy path, then the composed node itself.
        if (rule.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty())
            runCatching { rule.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(matcher) }
        rule.onAllNodes(matcher).onFirst().performScrollTo()
    }

    private fun typeInto(label: String, value: String) {
        var last: Throwable? = null
        repeat(5) {
            try {
                scrollToNode(hasText(label))
                rule.waitForIdle()
                rule.onNodeWithText(label).performTextReplacement(value)
                rule.waitForIdle()
                return
            } catch (failure: AssertionError) {
                last = failure
                Thread.sleep(400)
            } catch (failure: IllegalStateException) {
                // Compose may dispose a lazy text node between scroll/lookup and
                // its focus request. No text action was dispatched; re-locate it.
                if (failure.message?.contains("visitAncestors called on an unattached node") != true)
                    throw failure
                last = failure
                Thread.sleep(400)
            }
        }
        throw AssertionError("Could not enter $label", last)
    }

    /**
     * Make "Start when added" OFF deterministically before a stopped Add: read the
     * toggle's own state, activate it once through its click action only if it is
     * on, then require it to read off. A missed coordinate tap previously left
     * Start on, so the app correctly started the job (installed runs 44428021753,
     * 44430524897: a confirmed Add, then Downloading/metaDL on readback).
     */
    private fun ensureStartWhenAddedOff() {
        val toggle = hasText("Start when added")
        fun state() = rule.onNode(toggle).fetchSemanticsNode().config
            .getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState) { null }
        scrollToNode(toggle)
        rule.waitForIdle()
        if (state() == androidx.compose.ui.state.ToggleableState.On)
            rule.onNode(toggle).performSemanticsAction(SemanticsActions.OnClick)
        waitFor("Start when added is off", 10_000) {
            runCatching { state() == androidx.compose.ui.state.ToggleableState.Off }.getOrDefault(false)
        }
    }

    private fun artworkChoiceIs(expected: androidx.compose.ui.state.ToggleableState) {
        val matcher = hasTestTag(ChunksSemantics.ADD_ARTWORK_CHOICE)
        waitFor("per-Add artwork choice available") {
            runCatching {
                scrollToNode(matcher)
                true
            }.getOrDefault(false)
        }
        rule.waitForIdle()
        val state = rule.onNode(matcher).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.ToggleableState]
        assertEquals("per-Add artwork choice", expected, state)
    }

    private fun showArtworkChoice() {
        val matcher = hasTestTag(ChunksSemantics.ADD_ARTWORK_CHOICE)
        if (rule.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) {
            AddFormActions.options(rule)
            val disclosure = hasText("Artwork & metadata")
            waitFor("artwork disclosure") {
                runCatching { scrollToNode(disclosure); true }.getOrDefault(false)
            }
            val node = rule.onNode(disclosure)
            if (node.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.StateDescription] == "Collapsed")
                node.performSemanticsAction(SemanticsActions.OnClick)
        }
    }

    private val addJourney get() = InstalledUniversalAddJourney(rule)
    private fun receiptVerified() = addJourney.hasReceiptState("Verified")

    /** Bounded, credential-free panel state for a control that never became enabled (#2109). */
    private fun operationPanelState(): String {
        val status = runCatching {
            rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS), useUnmergedTree = true)
                .fetchSemanticsNodes().joinToString(" | ") { node ->
                    node.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.Text) { null }
                        ?.joinToString(" ") { it.text }.orEmpty()
                }
        }.getOrDefault("unreadable")
        // #2109: distinguish a retained receipt, an out-of-date list (a failed
        // post-command refresh retries only after its 5 min backoff) and a
        // failed session read; each disables Remove for a different reason.
        return "status=[" + status.take(240) + "] paused=" +
            visible("Commands are paused until a read-only check.") +
            " listOutOfDate=" + visible("The transfer list is out of date or locked") +
            " sessionUnavailable=" + visible("Controls unavailable:")
    }

    /** One dispatch of a control, after polling only until it is enabled. */
    private fun clickOnce(tag: String, what: String, timeoutMs: Long = 30_000) {
        val matcher = hasTestTag(tag)
        try {
            waitFor("enabled $what", timeoutMs) {
                runCatching {
                    scrollToNode(matcher)
                    rule.onNode(matcher, useUnmergedTree = true).assertIsEnabled()
                    true
                }.getOrDefault(false)
            }
        } catch (timeout: AssertionError) {
            // Captured at the moment of the timeout, not before waiting.
            throw AssertionError("${timeout.message}; ${operationPanelState()}", timeout)
        }
        // A lazy row can be disposed between the check and the tap (IME,
        // insets). "No node" fails BEFORE any click is dispatched, so
        // re-locating is safe; an accepted click is never repeated.
        var last: AssertionError? = null
        repeat(5) {
            try {
                runCatching { scrollToNode(matcher) }
                rule.waitForIdle()
                rule.onNode(matcher, useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnClick) {
                    assertTrue("$what must accept the click", it())
                }
                return
            } catch (missing: AssertionError) {
                if (missing.message?.contains("could not find any node") != true) throw missing
                last = missing
                Thread.sleep(300)
            }
        }
        throw AssertionError("Could not locate $what to click", last)
    }

    private var typedConnectBaseline: Long? = null

    private fun connect(
        kind: RemoteBackendKind, appUrl: String, user: String, pass: String,
        recordStage: (String) -> Unit = ::stage
    ) {
        rule.waitForIdle()
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS), scrollToTarget = false)
        waitFor("Connections") {
            runCatching { scrollToNode(hasTestTag(ChunksSemantics.CONNECTION_ADD)); true }.getOrDefault(false)
        }
        rule.openConnectionFormIfNeeded()
        when (kind) {
            RemoteBackendKind.TRANSMISSION -> {
                clickOnce("connection-backend-transmission", "Transmission type")
                typeInto("Transmission RPC URL", appUrl)
                typeInto("Username, if required", user)
            }
            RemoteBackendKind.QBITTORRENT -> {
                clickOnce("connection-backend-qbittorrent", "qBittorrent type")
                typeInto("qBittorrent WebUI root URL", appUrl)
                typeInto("Username, if required", user)
            }
            RemoteBackendKind.DELUGE -> {
                clickOnce("connection-backend-deluge", "Deluge type")
                typeInto("Deluge Web JSON URL", appUrl)
            }
            else -> error("rTorrent has its own installed journeys")
        }
        typeInto("Password", pass)
        typedConnectBaseline = TypedConnectStageWitness.baseline(InstrumentationRegistry.getInstrumentation().targetContext)
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_CONNECT), useUnmergedTree = true)
        recordStage("connect-dispatched-once")
    }

    private fun fixture(tag: String, privateTorrent: Boolean = false): TorrentMetainfoBuilder.Result {
        val random = SecureRandom()
        val name = "chunks-installed-$tag-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val bytes = ByteArray(64 * 1024).also(random::nextBytes)
        return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), private = privateTorrent, pieceLength = 16 * 1024))
    }

    @Test fun transmissionDetailsReviewsMixedDownloadAdmission() {
        assumeTrue("Disposable runner only", args.getString("chunks_transmission_admission") == "authorized")
        val url = decoded("chunks_protocol_url_b64")
        require(url == "http://127.0.0.1:19091/transmission/rpc")
        val user = decoded("chunks_protocol_user_b64")
        val password = decoded("chunks_protocol_pass_b64")
        val credentials = RemoteCredentials(url, user, password)
        val queue = TransmissionClient(credentials)
        val original = runBlocking {
            assertTrue(queue.torrents().isEmpty())
            requireNotNull(queue.nativeQueue()).also { require(it.downloads.limited && it.downloads.slots > 0) }
        }
        val jobs = List(3) { fixture("admission-$it", privateTorrent = true) }
        val ids = jobs.map { it.infoHashV1 }
        val active = ids.take(2).associateWith { ClientRunState.DOWNLOADING } + (ids.last() to ClientRunState.STOPPED)
        fun states() = runBlocking { TransmissionClient(credentials).torrents().associate { it.hash to it.runState } }
        fun activate(label: String) {
            val node = hasText(label)
            waitFor(label) { runCatching { scrollToNode(node) }.isSuccess }
            LazyComposeActions.activateOnce(rule, node)
        }
        try {
            runBlocking {
                queue.setNativeQueue(original, QueueField.DOWNLOADS, QueueTarget.Slots(2))
                for (job in jobs) queue.add(ClientAddRequest(ClientAddSource.TorrentFile(job.torrent), null, startNow = false))
            }
            waitFor("three stopped Transmission downloads") { states() == ids.associateWith { ClientRunState.STOPPED } }
            runBlocking { ids.take(2).forEach { queue.setStarted(it, true) } }
            waitFor("two active downloads") { states() == active }
            ActivityScenario.launch(MainActivity::class.java).use {
                connect(RemoteBackendKind.TRANSMISSION, url, user, password, ::mappingStage)
                val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
                fun targetProfile() = profiles.list().singleOrNull {
                    it.backend == RemoteBackendKind.TRANSMISSION && it.credentials.endpoint == url
                }
                waitFor("the exact Transmission profile") { targetProfile() != null }
                val profileId = requireNotNull(targetProfile()).id
                val name = TorrentMetainfoReader.preview(jobs.last().torrent).name
                // A saved profile is not a navigation receipt. Enter the same Transfers
                // destination as the other installed profile journeys, then narrow the
                // live list to the exact hash before looking up its attached Details action.
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                val search = hasTestTag(ChunksSemantics.TRANSFERS_SEARCH)
                LazyComposeActions.replaceText(rule, search, ids.last())
                rule.waitUntil(10_000) {
                    rule.onAllNodes(search).fetchSemanticsNodes().singleOrNull()?.config
                        ?.getOrNull(SemanticsProperties.EditableText)?.text.equals(ids.last(), ignoreCase = true)
                }
                val tag = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$profileId.${ids.last()}")
                val label = hasContentDescription("Details for $name", substring = true)
                val details = tag and label
                try {
                    rule.waitUntil(30_000) {
                        runCatching {
                            rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN), useUnmergedTree = true)
                                .performScrollToNode(details)
                            rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                        }.getOrDefault(false)
                    }
                } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    fun count(matcher: SemanticsMatcher) = runCatching {
                        rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size.coerceAtMost(9)
                    }.getOrDefault(-1)
                    throw AssertionError("Transmission admission lookup: lists=${count(hasScrollToIndexAction())} " +
                        "tag=${count(tag)} label=${count(label)} exact=${count(details)}", failure)
                }
                LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true, scrollToTarget = false)
                val start = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Start")
                LazyComposeActions.activateOnce(rule, start, 45_000)
                activate("Select all for Stop")
                activate("Review Make room and start")
                activate("Cancel without changes")
                waitFor("read-only cancellation") { visible("Review cancelled") && states() == active }
                LazyComposeActions.activateOnce(rule, start)
                activate("Select all for Stop")
                val removeName = TorrentMetainfoReader.preview(jobs[1].torrent).name
                LazyComposeActions.activateOnce(rule, hasContentDescription(
                    "Switch to Remove, keep files · $removeName · ${ids[1]} · ", substring = true))
                activate("Review Make room and start")
                assertEquals(active, states())
                activate("Remove, keep files and apply choices")
                waitFor("Transmission mixed admission") {
                    visible("Stopped · 1. Removed · 1. No data deletion requested.") &&
                        states() == mapOf(ids.first() to ClientRunState.STOPPED, ids.last() to ClientRunState.DOWNLOADING)
                }
            }
        } finally {
            runBlocking {
                for (id in ids) if (queue.torrent(id) != null) queue.remove(id, deleteData = false)
                queue.setNativeQueue(requireNotNull(queue.nativeQueue()), QueueField.DOWNLOADS,
                    QueueTarget.Slots(original.downloads.slots))
                assertEquals(original, queue.nativeQueue())
            }
            waitFor("fixture retirement") { states().isEmpty() }
        }
    }

    @Test fun installedQueueReviewMovesOnlyAfterConfirmationAndVerifiesTheStoppedRoster() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_queue") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        val address = decoded("chunks_protocol_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val pass = decoded("chunks_protocol_pass_b64")
        require(kind == RemoteBackendKind.QBITTORRENT)
        val queue = QBittorrentClient(RemoteCredentials(address, user, pass))
        runBlocking {
            val current = requireNotNull(queue.nativeQueue())
            if (current.queueing != true) {
                queue.setNativeQueue(current, QueueField.QUEUEING,
                    QueueTarget.Switch(true))
            }
        }
        assertEquals("The fixture daemon starts with an empty queue", 0, runBlocking { queue.queueRoster().size })
        val fixtures = (1..3).map { fixture("reviewed-queue-$it") }
        runBlocking {
            fixtures.forEach { source ->
                queue.add(ClientAddRequest(ClientAddSource.TorrentFile(source.torrent), "/downloads", startNow = false))
            }
        }
        val before = runBlocking {
            withTimeout(12_000L) {
                var observed = queue.queueRoster()
                while (observed.size != fixtures.size || !observed.allStopped) {
                    delay(100)
                    observed = queue.queueRoster()
                }
                observed
            }
        }
        assertEquals(listOf(1, 2, 3), fixtures.map { before.position(it.infoHashV1) })
        val selected = fixtures.last()
        val name = TorrentMetainfoReader.preview(selected.torrent).name
        val exact = selected.infoHashV1

        fun activate(label: String) {
            val target = hasText(label)
            waitFor(label) { runCatching { scrollToNode(target) }.isSuccess }
            LazyComposeActions.activateOnce(rule, target)
        }

        // The disposable connection can be lost during an independent queue observation.
        // Keep polling the read-only predicate within its original deadline. Immediate evidence checks and writes still fail normally.
        fun waitForQueue(what: String, observe: () -> Boolean) {
            waitFor(what) {
                try {
                    observe()
                } catch (failure: TransportFailure) {
                    if (failure.stage != TransportFailure.Stage.CONNECTION_LOST) throw failure
                    false
                }
            }
        }

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            connect(kind, address, user, pass, ::mappingStage)
            val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
            fun exactProfile() = profiles.list().singleOrNull {
                it.backend == kind && it.credentials.endpoint == address
            }
            waitFor("the exact reviewed qBittorrent profile") { exactProfile() != null }
            val profileId = requireNotNull(exactProfile()).id
            // Connect dispatch alone does not establish that the Transfers list is in view.
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
            val search = hasTestTag(ChunksSemantics.TRANSFERS_SEARCH)
            LazyComposeActions.replaceText(rule, search, exact)
            waitFor("the exact queue registration search", 10_000) {
                rule.onAllNodes(search).fetchSemanticsNodes().singleOrNull()?.config
                    ?.getOrNull(SemanticsProperties.EditableText)?.text.equals(exact, ignoreCase = true)
            }
            val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$profileId.$exact") and
                hasContentDescription("Details for $name", substring = true)
            waitFor("exact queue fixture in canonical Transfers") {
                runCatching {
                    rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN), useUnmergedTree = true)
                        .performScrollToNode(details)
                    rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true, scrollToTarget = false)
            DetailsActions.section(rule, DetailsSection.PRIORITY)
            activate("Review queue order")
            activate("Move to front…")
            // Require the Chunks window itself, with the same one-shot system
            // ANR handling used by this client's piece clipboard journey.
            awaitPieceClipboardFocus(scenario)
            val clipboard = InstrumentationRegistry.getInstrumentation().targetContext
                .getSystemService(ClipboardManager::class.java)
            activate("Copy reviewed queue order")
            val expected = "Full client queue · position 3 of 3. All transfers are stopped.\n" +
                "Move this transfer from position 3 to 1. Other transfers keep their relative order."
            waitFor("the exact sensitive review text") {
                clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected
            }
            assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
            mappingStage("reviewed-queue-clipboard-verified")
            assertEquals("Preview must not change the full daemon roster", before, runBlocking { queue.queueRoster() })
            activate("Confirm queue move")
            val atFront = requireNotNull(before.move(exact, QueueOrderMove.FRONT))
            waitForQueue("confirmed front move") {
                visible("Change queue order: confirmed") && runBlocking { queue.queueRoster() } == atFront
            }
            assertTrue(atFront.allStopped)
            mappingStage("reviewed-queue-front-verified")
            activate("Review queue order")
            activate("Move to back…")
            assertEquals("The reverse preview must also be read-only", atFront, runBlocking { queue.queueRoster() })
            activate("Confirm queue move")
            waitForQueue("confirmed back move") {
                visible("Change queue order: confirmed") && runBlocking { queue.queueRoster() } == before
            }
            assertTrue(before.allStopped)
            mappingStage("reviewed-queue-back-verified")

            // Only this isolated daemon is writable. Leave position three stopped and
            // fill its two download slots through a different authenticated connection.
            val active = fixtures.take(2).map { it.infoHashV1 }.toSet()
            runBlocking {
                queue.setNativeQueue(requireNotNull(queue.nativeQueue()), QueueField.DOWNLOADS, QueueTarget.Slots(2))
                assertEquals(2L, requireNotNull(queue.nativeQueue()).downloads.slots)
                active.forEach { queue.setStarted(it, true) }
            }
            fun matches(downloading: Set<String>): Boolean = runBlocking {
                val states = queue.torrents().associate { it.hash to it.runState }
                states == fixtures.associate { it.infoHashV1 to
                    if (it.infoHashV1 in downloading) ClientRunState.DOWNLOADING else ClientRunState.STOPPED }
            }
            waitForQueue("two independent active registrations") { matches(active) }
            val start = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Start")
            LazyComposeActions.activateOnce(rule, start)
            activate("Select all for Stop")
            waitFor("both selected") { visible("2 selected of 2 active") }
            activate("Review Make room and start")
            activate("Cancel without changes")
            waitForQueue("read-only cancellation") { visible("Review cancelled") && matches(active) }
            LazyComposeActions.activateOnce(rule, start)
            activate("Queue next")
            activate("Confirm Queue next")
            waitForQueue("waiting without preemption") {
                visible("Queued next on qBittorrent") && runBlocking {
                    queue.torrents().associate { it.hash to it.runState } ==
                        active.associateWith { ClientRunState.DOWNLOADING } + (exact to ClientRunState.QUEUED)
                }
            }
            activate("Stop queued download")
            // A daemon-side Stop can precede the ticket readback and subsequent
            // inventory reload. Observe all three before looking for Start.
            waitFor("queued Stop confirmed") { visible("Stop: confirmed") }
            waitForQueue("waiting cancelled without preemption") { matches(active) }
            waitFor("Details ready to start again") {
                rule.onAllNodes(start and isEnabled()).fetchSemanticsNodes().size == 1
            }
            LazyComposeActions.activateOnce(rule, start)
            activate("Select all for Stop")
            activate("Review Make room and start")
            assertTrue("No Stops before the final confirmation", matches(active))
            activate("Apply stops and start")
            try {
                waitForQueue("daemon confirms two stopped bystanders and an active target") { matches(setOf(exact)) }
                mappingStage("reviewed-queue-admission-daemon-verified")
                waitFor("app confirms admission after both stops") {
                    visible("Download admitted on qBittorrent after 2 confirmed stops")
                }
            } catch (failure: AssertionError) {
                val states = runCatching { runBlocking {
                    withTimeout(4_000L) { queue.torrents().associate { it.hash to it.runState } }
                } }.getOrNull()
                val stopped = states?.let { roster -> active.count { roster[it] == ClientRunState.STOPPED } }
                val target = states?.get(exact)?.name ?: "UNAVAILABLE"
                val receipt = runCatching {
                    when {
                        visible("Download admitted on qBittorrent") -> "confirmed"
                        visible("Review cancelled") -> "cancelled"
                        visible("Start withheld") || visible("Start: refused") -> "refused"
                        visible("not yet confirmed") -> "pending"
                        visible("Command interrupted") -> "interrupted"
                        visible("Apply stops and start") -> "approval-visible"
                        else -> "unobserved"
                    }
                }.getOrDefault("unobserved")
                android.util.Log.i("ChunksQueueWitness", "CHUNKS_SAFE_DIAG qbit-admission " +
                    "bystandersStopped=${stopped ?: "unavailable"} target=$target receipt=$receipt")
                throw failure
            }
            assertTrue("The daemon admission still holds after the app reports confirmation", matches(setOf(exact)))
            mappingStage("reviewed-queue-admission-verified")

            // Restore the same pressure, then pick different actions on the two active jobs.
            val stop = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Stop")
            waitFor("target ready to Stop") {
                rule.onAllNodes(stop and isEnabled()).fetchSemanticsNodes().size == 1
            }
            LazyComposeActions.activateOnce(rule, stop)
            waitForQueue("target Stop before mixed review") { visible("Stop: confirmed") && matches(emptySet()) }
            runBlocking { active.forEach { queue.setStarted(it, true) } }
            waitForQueue("all bystanders active again") {
                matches(active) && rule.onAllNodes(start and isEnabled()).fetchSemanticsNodes().size == 1
            }
            val removed = fixtures.first()
            val removedName = TorrentMetainfoReader.preview(removed.torrent).name
            val remove = hasContentDescription(
                "Switch to Remove, keep files · $removedName · ${removed.infoHashV1} · ", substring = true)
            LazyComposeActions.activateOnce(rule, start)
            activate("Select all for Stop")
            LazyComposeActions.activateOnce(rule, remove)
            activate("Review Make room and start")
            waitFor("distinct removal review") {
                runCatching { scrollToNode(hasText("Remove registration, keep files")) }.isSuccess &&
                    visible("Remove registration, keep files")
            }
            assertTrue("The mixed preview is read-only", matches(active))
            activate("Remove, keep files and apply choices")
            waitForQueue("one absence, one held, one admitted") {
                visible("Stopped · 1. Removed · 1. No data deletion requested.") && runBlocking {
                    queue.torrents().associate { it.hash to it.runState } == mapOf(
                        fixtures[1].infoHashV1 to ClientRunState.STOPPED, exact to ClientRunState.DOWNLOADING)
                }
            }
            mappingStage("reviewed-queue-mixed-verified")
        }
        verifySeedAdmission(queue, exact, fixtures[1].infoHashV1)
        mappingStage("reviewed-queue-seeds-verified")
    }

    private fun verifySeedAdmission(queue: QBittorrentClient, download: String, held: String) = runBlocking {
        // The runner independently hashes all three real payloads before and after this journey.
        queue.setNativeQueue(requireNotNull(queue.nativeQueue()), QueueField.SEEDS, QueueTarget.Slots(2))
        val seeds = (1..3).map { number ->
            val name = "completed-$number.bin"
            val bytes = ByteArray(16384) { number.toByte() }
            val fixture = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
                listOf(TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = bytes.size))
            queue.add(ClientAddRequest(ClientAddSource.TorrentFile(fixture.torrent), "/downloads", startNow = false))
            fixture.infoHashV1
        }
        suspend fun awaitState(hash: String, state: ClientRunState) = withTimeout(15_000L) {
            while (queue.torrents().singleOrNull { it.hash == hash }?.runState != state) delay(150)
        }
        val target = seeds.first()
        for (hash in seeds) {
            awaitState(hash, ClientRunState.STOPPED)
            queue.setStarted(hash, true)
            awaitState(hash, ClientRunState.SEEDING)
            if (hash == target) {
                queue.setStarted(hash, false)
                awaitState(hash, ClientRunState.STOPPED)
            }
        }
        val plan = requireNotNull(queue.reviewAdmission(target))
        assertTrue(plan.ready && plan.target.seed && plan.seeds == 2 && plan.downloads == 1)
        // On this qualified WebUI, regular queueing offers no safe seed choice in
        // a mixed roster. Force remains a separately reviewed manual override.
        assertFalse(plan.canWait)
        assertTrue(plan.canForce)
        val mode = RemoteAdmission.Mode.MAKE_ROOM
        assertTrue(!plan.permits(mode, setOf(download)))
        val drop = setOf(seeds[1])
        var writes = 0
        kotlinx.coroutines.withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
            val removed = queue.applyAdmissionStep(plan, mode, drop, emptySet(), drop)
            assertTrue(removed is ClientOperationOutcome.Verified && removed.hash == seeds[1])
            assertEquals(1, writes)
            val admitted = queue.applyAdmissionStep(plan, mode, drop, drop, drop)
            assertTrue(admitted is ClientOperationOutcome.Verified && admitted.hash == target)
            assertEquals(2, writes)
        }
        assertEquals(mapOf(download to ClientRunState.DOWNLOADING, held to ClientRunState.STOPPED,
            target to ClientRunState.SEEDING, seeds.last() to ClientRunState.SEEDING),
            queue.torrents().associate { it.hash to it.runState })
    }

    private fun awaitPieceClipboardFocus(scenario: ActivityScenario<MainActivity>) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val packageName = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        var nextProbe = 0L
        var waitClicked = false
        var focused = false
        try {
            waitFor("Chunks clipboard window focus") {
                scenario.onActivity { focused = it.hasWindowFocus() }
                val now = SystemClock.elapsedRealtime()
                if (!focused && !waitClicked && now >= nextProbe) {
                    nextProbe = now + 500L
                    waitClicked = dismissExactUnrelatedSystemAnr(device)
                }
                focused
            }
        } finally {
            android.util.Log.i("ChunksPieceWitness", "CHUNKS_SAFE_DIAG remote-piece-focus " +
                "focused=$focused foregroundIsChunks=${device.currentPackageName == packageName} waitClicked=$waitClicked")
        }
    }

    @Test fun qbittorrentDetailsReadsTheExactMissingPieceAndCopiesTheVisibleReport() {
        val exact = args.getString("chunks_protocol_piece_map")
        assumeTrue("Requires a digest-pinned disposable qBittorrent", exact?.matches(Regex("[0-9a-f]{40}")) == true)
        val name = "synthetic-qb-piece-state.bin"
        val address = decoded("chunks_protocol_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val password = decoded("chunks_protocol_pass_b64")
        val direct = QBittorrentClient(RemoteCredentials(address, user, password))
        val before = requireNotNull(runBlocking { direct.torrent(requireNotNull(exact)) })
        assertEquals(ClientRunState.STOPPED, before.runState)
        assertEquals(32768L, before.completedBytes)
        assertEquals(listOf(before.hash), runBlocking { direct.torrents().map { it.hash } })

        fun activate(label: String) {
            val target = hasText(label) or hasContentDescription(label)
            waitFor(label) { runCatching { scrollToNode(target) }.isSuccess }
            LazyComposeActions.activateOnce(rule, target)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            connect(RemoteBackendKind.QBITTORRENT, address, user, password, ::mappingStage)
            val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
            val profiles = RememberedRemoteProtocolProfiles(targetContext)
            fun exactProfile() = profiles.list().singleOrNull {
                it.backend == RemoteBackendKind.QBITTORRENT && it.credentials.endpoint == address
            }
            val profile = try {
                waitFor("exact qBittorrent profile") { exactProfile() != null }
                requireNotNull(exactProfile())
            } catch (failure: AssertionError) {
                android.util.Log.i("ChunksPieceWitness", TypedConnectStageWitness.receipt(typedConnectBaseline))
                val ui = runCatching {
                    scrollToNode(hasText("Connection unsuccessful"))
                    when {
                        visible("The login was refused. Check the username and password.") -> "login"
                        visible("Could not reach or verify this client.") -> "unverified"
                        io.github.gamesbyian.chunks.rpc.TransportFailure.Stage.entries.any { visible(it.explanation) } -> "transport"
                        visible("The client answered with an error") -> "http"
                        else -> "other"
                    }
                }.getOrDefault("unavailable")
                val independent = try {
                    runBlocking {
                        withTimeout(8_000L) {
                            RemoteProtocolConnect.connect(RemoteBackendKind.QBITTORRENT, address, user, password, "")
                        }
                    }
                    "verified"
                } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    "timeout"
                } catch (_: TransportFailure) {
                    "transport"
                } catch (_: io.github.gamesbyian.chunks.rpc.RpcHttpStatusException) {
                    "http"
                } catch (problem: java.io.IOException) {
                    if (problem.message?.startsWith("qBittorrent authentication refused") == true) "login" else "unverified"
                } catch (_: IllegalArgumentException) {
                    "invalid"
                }
                android.util.Log.i("ChunksPieceWitness", "CHUNKS_SAFE_DIAG qbit-connect ui=$ui independent=$independent")
                throw failure
            }
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
            val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${profile.id}.$exact") and
                hasContentDescription("Details for $name", substring = true)
            waitFor("exact piece fixture in canonical Transfers") {
                runCatching {
                    rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_SCREEN), useUnmergedTree = true)
                        .performScrollToNode(details)
                    rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true, scrollToTarget = false)
            assertFalse(visible("2 of 3 pieces downloaded · qBittorrent report"))
            DetailsActions.section(rule, DetailsSection.PIECES)
            activate("Review piece states…")
            val summary = "2 of 3 pieces downloaded · qBittorrent report"
            val rows = listOf(
                "Piece 1 · 1 downloaded · 0 requested or downloading · 0 not downloaded",
                "Piece 2 · 0 downloaded · 0 requested or downloading · 1 not downloaded",
                "Piece 3 · 1 downloaded · 0 requested or downloading · 0 not downloaded"
            )
            waitFor("native two-of-three piece states") { visible(summary) }
            DetailsActions.dashboard(rule)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            awaitPieceClipboardFocus(scenario)
            activate("Copy reviewed piece states")
            val expected = (listOf(summary) + rows).joinToString("\n")
            var sensitive = false
            waitFor("exact reviewed Android clipboard value") {
                var text: String? = null
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
                    sensitive = clipboard.primaryClipDescription?.extras
                        ?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                }
                text == expected
            }
            assertTrue("The reviewed information must use the sensitive flag", sensitive)
            DetailsActions.dashboard(rule)
            assertFalse(visible(summary))
        }
        val after = requireNotNull(runBlocking { direct.torrent(requireNotNull(exact)) })
        assertEquals(before.completedBytes, after.completedBytes)
        assertEquals(before.runState, after.runState)
        assertEquals(before.downloadDirectory, after.downloadDirectory)
        assertEquals(listOf(before.hash), runBlocking { direct.torrents().map { it.hash } })
        mappingStage("exact-piece-clipboard-and-native-baseline-verified")
    }

    @Test fun transmissionDetailsCorroboratesTheExactShortTailAndMissingPiece() {
        val exact = args.getString("chunks_protocol_transmission_pieces")
        assumeTrue("Requires the pinned disposable daemon and closed torrent", exact?.matches(Regex("[0-9a-f]{40}")) == true)
        val address = decoded("chunks_protocol_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val password = decoded("chunks_protocol_pass_b64")
        val direct = TransmissionClient(RemoteCredentials(address, user, password))
        val before = requireNotNull(runBlocking { direct.torrent(requireNotNull(exact)) })
        assertEquals(ClientRunState.STOPPED, before.runState)
        assertEquals(18384L, before.completedBytes)
        assertEquals(listOf(before.hash), runBlocking { direct.torrents().map { it.hash } })

        fun activate(label: String) {
            val target = hasText(label)
            waitFor(label) { runCatching { scrollToNode(target) }.isSuccess }
            LazyComposeActions.activateOnce(rule, target)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            connect(RemoteBackendKind.TRANSMISSION, address, user, password, ::mappingStage)
            val details = hasContentDescription("Details for chunks-transmission-three-piece-fixture.bin", substring = true)
            waitFor("exact piece fixture in canonical Transfers") { runCatching { scrollToNode(details) }.isSuccess }
            rule.onAllNodes(details).onFirst().performClick()
            DetailsActions.section(rule, DetailsSection.PIECES)
            val summary = "2 of 3 pieces verified · Transmission report"
            val rows = listOf("Piece 1 · 1 reported verified · 0 absent", "Piece 2 · 0 reported verified · 1 absent",
                "Piece 3 · 1 reported verified · 0 absent")
            waitFor("corroborated bitfield") { visible(summary) }
            DetailsActions.dashboard(rule)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            awaitPieceClipboardFocus(scenario)
            activate("Copy reviewed piece states")
            val expected = (listOf(summary) + rows).joinToString("\n")
            waitFor("exact Transmission review clipboard") {
                var copied = false
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    copied = clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected &&
                        clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                }
                copied
            }
            DetailsActions.dashboard(rule)
            assertFalse(visible(summary))
        }
        val after = requireNotNull(runBlocking { direct.torrent(requireNotNull(exact)) })
        assertEquals(before.completedBytes, after.completedBytes)
        assertEquals(before.runState, after.runState)
        assertEquals(before.downloadDirectory, after.downloadDirectory)
        assertEquals(listOf(before.hash), runBlocking { direct.torrents().map { it.hash } })
        mappingStage("transmission-exact-piece-clipboard-and-registration-verified")
    }

    @Test fun delugeAdmissionConfirmsWaitingAndMixedActions() {
        assumeTrue(args.getString("chunksDelugeAdmission") == "authorized")
        val hash = requireNotNull(args.getString("chunksDelugeTarget"))
        require(hash.matches(Regex("[0-9a-f]{40}")))
        val password = decoded("chunksDelugeAdmissionTokenB64")
        val endpoint = "http://127.0.0.1:19102/json"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasClickAction() and hasText(text))
        ActivityScenario.launch(MainActivity::class.java).use {
            connect(RemoteBackendKind.DELUGE, endpoint, "", password, recordStage = {})
            val profiles = RememberedRemoteProtocolProfiles(context)
            waitFor("the exact Deluge client is connected") {
                profiles.list().any { it.backend == RemoteBackendKind.DELUGE && it.credentials.endpoint == endpoint }
            }
            val profileId = profiles.list().single { it.backend == RemoteBackendKind.DELUGE && it.credentials.endpoint == endpoint }.id
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
            val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$profileId.$hash")
            waitFor("the exact fixture has a Details entry") {
                runCatching {
                    scrollToNode(details)
                    rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)

            val start = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Start")
            LazyComposeActions.activateOnce(rule, start)
            action("Queue next")
            action("Confirm Queue next")
            waitFor("download queued without preemption") { visible("Queued next on Deluge") }
            action("Stop queued download")
            waitFor("queued registration held again") { visible("Stop: confirmed") }
            waitFor("refreshed target") {
                rule.onAllNodes(start and isEnabled()).fetchSemanticsNodes().size == 1
            }
            LazyComposeActions.activateOnce(rule, start)
            action("Select all for Stop")
            LazyComposeActions.activateOnce(rule,
                hasContentDescription("Switch to Remove, keep files · pressure-1.bin · ", substring = true))
            action("Review Make room and start")
            waitFor("explicit keep-files review") {
                runCatching { scrollToNode(hasText("Remove registration, keep files")) }.isSuccess &&
                    visible("Remove registration, keep files")
            }
            action("Remove, keep files and apply choices")
            waitFor("Deluge mixed admission receipt") {
                visible("Stopped · 1. Removed · 1. No data deletion requested.")
            }
        }
    }

    @Test fun delugeDetailsReviewsAndCopiesTheExactStoppedPieceReport() {
        assumeTrue(args.getString("chunksDelugePieceReport") == "authorized")
        val hash = requireNotNull(args.getString("chunksDelugePieceHash"))
        require(hash.matches(Regex("[0-9a-f]{40}")))
        val password = decoded("chunksDelugePieceTokenB64")
        val endpoint = "http://127.0.0.1:19102/json"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val expected = listOf("2 of 3 pieces verified · Deluge report",
            "Piece 1 · 1 verified · 0 downloading · 0 known available · 0 missing with no known source",
            "Piece 2 · 0 verified · 0 downloading · 0 known available · 1 missing with no known source",
            "Piece 3 · 1 verified · 0 downloading · 0 known available · 0 missing with no known source").joinToString("\n")
        fun action(text: String) = LazyComposeActions.activateOnce(rule, hasClickAction() and hasText(text))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            connect(RemoteBackendKind.DELUGE, endpoint, "", password, recordStage = {})
            val profiles = RememberedRemoteProtocolProfiles(context)
            waitFor("the exact Deluge client is connected") {
                profiles.list().any { it.backend == RemoteBackendKind.DELUGE && it.credentials.endpoint == endpoint }
            }
            val profileId = profiles.list().single { it.backend == RemoteBackendKind.DELUGE && it.credentials.endpoint == endpoint }.id
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
            val details = hasTestTag("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$profileId.$hash")
            waitFor("the exact fixture has a Details entry") {
                runCatching {
                    scrollToNode(details)
                    rule.onAllNodes(details, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, details, useUnmergedTree = true)
            DetailsActions.section(rule, DetailsSection.PIECES)
            waitFor("Deluge verified piece grid") { visible("2 of 3 pieces verified · Deluge report") }
            DetailsActions.dashboard(rule)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            awaitPieceClipboardFocus(scenario)
            scenario.onActivity {
                val clipboard = it.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(InformationClipboard.plainTextClip("Unrelated clipboard fixture", true))
                assertEquals("Unrelated clipboard fixture", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            }
            action("Copy reviewed piece states")
            rule.waitUntil(10_000) {
                var matched = false
                scenario.onActivity {
                    val clipboard = it.getSystemService(ClipboardManager::class.java)
                    matched = clipboard.primaryClip?.getItemAt(0)?.text?.toString() == expected &&
                        clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true
                }
                matched
            }
            DetailsActions.dashboard(rule)
            rule.onNode(hasText("Copy reviewed piece states")).assertDoesNotExist()
        }
    }

    @Test fun qbittorrentDetailsVerifiesReadOnlyFolderAndRefusesChangedBytesAndRevokedGrant() {
        assumeTrue("Requires the installed disposable mapping lane", args.getString("chunks_qbit_mapping") == "authorized")
        val url = "http://127.0.0.1:18080/"
        val appUrl = "http://127.0.0.1:18181/"
        val user = decoded("chunks_protocol_user_b64")
        val password = decoded("chunks_protocol_pass_b64")
        val remoteRoot = decoded("chunks_protocol_custom_folder_b64")
        require(remoteRoot.startsWith('/') && remoteRoot.endsWith("/interop/dl/chunks-qbit-mapping"))
        val kind = RemoteBackendKind.QBITTORRENT
        val clientId = RemoteBackendIdentity.of(kind, appUrl, user, null).value
        val direct = QBittorrentClient(RemoteCredentials(url, user, password))
        val operations = ClientOperations(direct, 60, 500)
        val name = "Chunks mapping payload"
        // Identical fixture bytes are staged under the disposable daemon's root by the runner.
        val members = linkedMapOf(
            "disc/first.bin" to ByteArray(49_152) { (it * 17 + 3).toByte() },
            "second.bin" to ByteArray(49_152) { (it * 29 + 7).toByte() }
        )
        val metainfo = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            members.map { (path, bytes) -> TorrentMetainfoBuilder.Entry(path.split('/'), bytes.size.toLong()) {
                bytes.inputStream()
            } }, pieceLength = 16 * 1024))
        val hash = metainfo.infoHashV1
        assertNull("Only a new disposable job may be staged", runBlocking { direct.torrent(hash) })

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = RemotePathRuleStore(context)
        assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), store.read(clientId))
        val localRoot = Files.createTempDirectory(FixtureDocumentsProvider.baseDir(context).apply { mkdirs() }
            .toPath(), "Mapping on device ").toFile()
        val tree = DocumentsContract.buildTreeDocumentUri(FixtureDocumentsProvider.authority(context), "root/${localRoot.name}")
        try {
            members.forEach { (path, bytes) -> File(localRoot, "$name/$path").apply {
                check(parentFile!!.isDirectory || parentFile!!.mkdirs())
                writeBytes(bytes)
            } }
            val registered = runBlocking {
                operations.add(ClientAddRequest(ClientAddSource.TorrentFile(metainfo.torrent), remoteRoot, startNow = true))
            }
            assertTrue("The real daemon must register the fixture",
                registered is ClientOperationOutcome.Verified || registered is ClientOperationOutcome.Pending)
            val seeded = runBlocking { withTimeout(65_000) {
                var job = direct.torrent(hash)
                while (job == null || job.completedBytes != metainfo.totalBytes || job.runState != ClientRunState.SEEDING) {
                    delay(500)
                    job = direct.torrent(hash)
                }
                job
            } }
            assertTrue("The daemon reports the staged folder", seeded.downloadDirectory?.trimEnd('/') == remoteRoot)
            val exported = requireNotNull(runBlocking { direct.metainfo(hash) })
            assertEquals(hash, TorrentMetainfoReader.preview(exported).infoHashV1)
            val inventory = runBlocking { direct.torrents().map { it.hash }.toSet() }
            mappingStage("qbit-mapping-real-complete-export")

            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                connect(kind, appUrl, user, password, ::mappingStage)
                val profiles = RememberedRemoteProtocolProfiles(context)
                waitFor("Connect saved the exact disposable mapping client") {
                    profiles.list().any { it.id == clientId && it.backend == kind && it.credentials.endpoint == appUrl }
                }
                fun openDetails() = clickOnce("${ChunksSemantics.TRANSFERS_ROW_DETAILS}.$clientId.$hash",
                    "exact mapping job Details", 60_000)
                fun activate(suffix: String) = clickOnce("$REMOTE_PATHS_TAG.$suffix", "mapping $suffix")
                fun awaitStatus(text: String) = waitFor("mapping status: $text", 30_000) {
                    val status = hasTestTag("$REMOTE_PATHS_TAG.status") and hasText(text, substring = true)
                    runCatching { scrollToNode(status); true }.getOrDefault(false)
                }
                fun assertNoResults() = rule.onAllNodes(hasTestTag("$REMOTE_PATHS_TAG.open")).assertCountEquals(0)
                fun assertBothResults() {
                    for (path in members.keys) {
                        val result = hasTestTag("$REMOTE_PATHS_TAG.open") and hasText("Open $name/$path")
                        scrollToNode(result)
                        rule.onNode(result).assertExists()
                    }
                }
                openDetails()
                mappingStage("qbit-mapping-exact-details-open")
                DetailsActions.section(rule, DetailsSection.STORAGE)
                activate("setup")
                waitFor("the daemon's exact download directory is shown") {
                    val root = hasTestTag("$REMOTE_PATHS_TAG.root")
                    runCatching {
                        scrollToNode(root)
                        rule.onNode(root).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == remoteRoot
                    }.getOrDefault(false)
                }
                val picker = DebugFixtureFolderPicker(localRoot.name, listOf(name), "mapping")
                fun activityFocused(): Boolean {
                    var focused = false
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    return focused
                }
                picker.requireForeground("before-launch", ::activityFocused)
                activate("others")
                activate("choose")
                picker.choose()
                picker.requireForeground("after-confirmation", ::activityFocused)
                val chosen = hasTestTag("$REMOTE_PATHS_TAG.choose") and hasText("Change folder")
                try {
                    waitFor("Details shows the real chooser result", 20_000) {
                        runCatching { scrollToNode(chosen); true }.getOrDefault(false)
                    }
                } catch (failure: AssertionError) {
                    val mappingPresent = rule.onAllNodes(hasTestTag(REMOTE_PATHS_TAG), useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                    throw AssertionError("Folder selection did not return to mapping. " +
                        "mapping_panel=$mappingPresent readback_stale=${visible("The transfer list is out of date or locked")}",
                        failure)
                }
                assertEquals(RemotePathRuleStore.Read.Rules(emptyList()), store.read(clientId))
                assertFalse("Choosing the folder alone does not persist its grant", AndroidTreeReadGrants.hasRead(context, tree))
                mappingStage("qbit-mapping-tree-chosen-uncommitted")
                activate("test")
                awaitStatus("4 pieces match")
                val saved = (store.read(clientId) as RemotePathRuleStore.Read.Rules).rules.single()
                assertTrue("Persisted rule must name the exact verified transfer and selected tree",
                    saved.remoteRoot == remoteRoot && saved.treeUri == tree.toString() && saved.proof.infoHash == hash &&
                        saved.proof.pieces == 4 && saved.proof.files == 2)
                val grant = context.contentResolver.persistedUriPermissions.single { it.uri == tree }
                assertTrue(grant.isReadPermission)
                assertFalse(grant.isWritePermission)
                assertBothResults()
                mappingStage("qbit-mapping-saved-after-pieces-read-only")

                // The fixed footer is outside the scrollable Details panel.
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_TRANSFERS))
                waitFor("the first Details route has closed") {
                    rule.onAllNodes(hasTestTag(ChunksSemantics.DETAILS_SCREEN), useUnmergedTree = true)
                        .fetchSemanticsNodes().isEmpty()
                }
                openDetails()
                DetailsActions.section(rule, DetailsSection.STORAGE)
                activate("find")
                awaitStatus("Found 2 files here; 4 pieces match")
                assertBothResults()
                mappingStage("qbit-mapping-reopened-exact-results")

                val first = File(localRoot, "$name/disc/first.bin")
                val original = members.getValue("disc/first.bin")
                first.writeBytes(original.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() })
                activate("find")
                awaitStatus("do not match this torrent")
                assertNoResults()
                first.writeBytes(original)
                mappingStage("qbit-mapping-same-name-decoy-refused")

                context.contentResolver.releasePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertFalse(AndroidTreeReadGrants.hasRead(context, tree))
                activate("find")
                awaitStatus("can no longer read the folder you chose")
                assertNoResults()
                assertTrue("Refusal leaves the exact saved rule unchanged",
                    store.read(clientId) == RemotePathRuleStore.Read.Rules(listOf(saved)))
                mappingStage("qbit-mapping-revoked-grant-refused")
            }
            val fresh = QBittorrentClient(RemoteCredentials(url, user, password))
            assertEquals(inventory, runBlocking { fresh.torrents().map { it.hash }.toSet() })
            val after = requireNotNull(runBlocking { fresh.torrent(hash) })
            assertTrue("The exact remote folder is unchanged", seeded.downloadDirectory == after.downloadDirectory)
            assertEquals(ClientRunState.SEEDING, after.runState)
            assertEquals(metainfo.totalBytes, after.completedBytes)
            members.forEach { (path, bytes) -> assertArrayEquals(bytes, File(localRoot, "$name/$path").readBytes()) }
            mappingStage("qbit-mapping-daemon-and-device-bytes-unchanged")
        } finally {
            store.remove(clientId, remoteRoot)
            AndroidTreeReadGrants.releaseUnused(context, tree)
            localRoot.deleteRecursively()
            runBlocking { operations.remove(hash, deleteData = false) }
        }
    }

    private fun mappingStage(name: String) {
        // The dedicated phase parses the strict AndroidJUnitRunner case stream.
        android.util.Log.i("ChunksMappingJourney", name)
    }

    /** The same loopback endpoint spelled with `localhost` instead of `127.0.0.1` (a separate owner key). */
    private fun independentLoopbackSpelling(url: String): String {
        val uri = URI(url)
        require(uri.host == "127.0.0.1") { "expected a 127.0.0.1 disposable endpoint" }
        return URI(uri.scheme, uri.userInfo, "localhost", uri.port, uri.path, uri.query, uri.fragment).toString()
    }

    /** Restore the saved upload value first, then the original enabled state; each step verified. */
    private suspend fun restoreUpload(witness: TorrentClient, original: NativeBandwidth, changed: NativeBandwidth) {
        val editor = ClientBandwidthEditor(witness)
        var current = changed
        if (original.upload.bytesPerSecond > 0) {
            val saved = editor.apply(current, BandwidthField.UPLOAD, BandwidthTarget.Limit(original.upload.bytesPerSecond))
            current = (saved as? BandwidthEditOutcome.Verified)?.observed ?: error("upload restore: $saved")
        }
        if (!original.upload.enabled) {
            val off = editor.apply(current, BandwidthField.UPLOAD, BandwidthTarget.Unlimited)
            if (off !is BandwidthEditOutcome.Verified) error("unlimited restore: $off")
        }
    }

    private fun verifyNativeBandwidthInConnections(
        kind: RemoteBackendKind, url: String, witnessCredentials: RemoteCredentials, witness: TorrentClient
    ) {
        val inventory = runBlocking { witness.torrents().map { it.hash }.toSet() }
        val expectedDownload = runBlocking {
            // qBittorrent's configured rates are corroborated by its active mode, like the others' reads.
            val observed = if (kind == RemoteBackendKind.TRANSMISSION) {
                TransmissionClient(witnessCredentials).authenticatedNativeBandwidth()
            } else witness.nativeBandwidth()
            val limit = requireNotNull(observed).download
            val rate = "${Units.bytes(limit.bytesPerSecond)}/s"
            when {
                limit.enabled -> "Download limit · $rate"
                limit.bytesPerSecond > 0 -> "Download limit off · saved $rate"
                else -> "Download limit off"
            }
        }
        val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
        val profileId = profiles.list().single { it.backend == kind && it.credentials.endpoint == url }.id
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        clickOnce("protocol-profile-manage-$profileId", "Manage exact bandwidth profile")
        val entry = hasText("Speed, queue and network") and isEnabled()
        waitFor("exact profile client settings") {
            runCatching { scrollToNode(entry); true }.getOrDefault(false)
        }
        LazyComposeActions.activateOnce(rule, entry)
        val rate = hasText(expectedDownload)
        waitFor("daemon-confirmed bandwidth in Connections") {
            runCatching { scrollToNode(rate); true }.getOrDefault(false)
        }
        val refresh = hasText("Refresh bandwidth limits") and isEnabled()
        scrollToNode(refresh)
        LazyComposeActions.activateOnce(rule, refresh)
        waitFor("daemon-confirmed bandwidth after explicit refresh") {
            rule.onAllNodes(rate).fetchSemanticsNodes().isNotEmpty() &&
                rule.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("Bandwidth view preserved exact transfer inventory", inventory,
            runBlocking { witness.torrents().map { it.hash }.toSet() })
        stage("native-bandwidth-confirmed-" + kind.name.lowercase())
        if (witness is TransmissionClient) {
            verifyInstalledTransmissionScheduleDays(rule, witness)
            stage("native-schedule-custom-days-verified-and-restored-transmission")
        }

        val before = runBlocking { requireNotNull(witness.nativeBandwidth()) }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
        typeInto("Search options", "native bandwidth")
        val option = hasText("Remote client settings") and hasClickAction() and isEnabled()
        waitFor("remote client settings in Options") {
            runCatching { scrollToNode(option); true }.getOrDefault(false)
        }
        LazyComposeActions.activateOnce(rule, option)
        waitFor("Options opens the exact client's native settings") {
            runCatching { scrollToNode(rate); true }.getOrDefault(false) &&
                rule.onAllNodes(rate).fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("Opening settings from Options preserved bandwidth", before, runBlocking { witness.nativeBandwidth() })
        assertEquals("Opening settings from Options preserved exact transfer inventory", inventory,
            runBlocking { witness.torrents().map { it.hash }.toSet() })
        stage("native-bandwidth-options-exact-" + kind.name.lowercase())

        if (witness is QBittorrentClient) {
            val beforeCheck = requireNotNull(runBlocking { witness.peerConnectionStatus() })
            val check = hasText("Check peer connection status") and hasClickAction() and isEnabled()
            waitFor("qBittorrent peer connection check") { runCatching { scrollToNode(check); true }.getOrDefault(false) }
            LazyComposeActions.activateOnce(rule, check)
            waitFor("qBittorrent reports its native peer connection status") {
                rule.onAllNodes(hasText("qBittorrent reports Connected.") or hasText("qBittorrent reports Firewalled.") or
                    hasText("qBittorrent reports Disconnected.")).fetchSemanticsNodes().isNotEmpty()
            }
            val afterCheck = requireNotNull(runBlocking { witness.peerConnectionStatus() })
            assertTrue("The displayed state must agree with the selected daemon before or after reading",
                setOf(beforeCheck, afterCheck).any { state ->
                    val label = state.name.lowercase().replaceFirstChar { it.uppercase() }
                    rule.onAllNodes(hasText("qBittorrent reports $label.")).fetchSemanticsNodes().isNotEmpty()
                })
            assertEquals(inventory, runBlocking { witness.torrents().map { it.hash }.toSet() })
            assertEquals(before, runBlocking { witness.nativeBandwidth() })
            stage("native-peer-connection-state-qbittorrent")
        }

        // One explicit, reviewed client-wide change through the screen. The witness reads it back
        // independently, then restores the disposable daemon's original limits exactly.
        val step = before.nativeStepBytes ?: 1024L
        val steps = before.upload.bytesPerSecond / step + 29
        val change = hasText("Change upload limit") and isEnabled()
        waitFor("upload limit change action") { runCatching { scrollToNode(change); true }.getOrDefault(false) }
        LazyComposeActions.activateOnce(rule, change)
        rule.onNode(hasSetTextAction() and hasText("New upload limit", substring = true))
            .performTextReplacement(steps.toString())
        LazyComposeActions.activateOnce(rule, hasText("Review limit") and isEnabled())
        val apply = hasText("Apply change") and isEnabled()
        waitFor("reviewed change") { runCatching { scrollToNode(apply); true }.getOrDefault(false) }
        LazyComposeActions.activateOnce(rule, apply)
        waitFor("client-confirmed upload limit change") {
            rule.onAllNodes(hasText("Changed: the client now reports the new upload limit."))
                .fetchSemanticsNodes().isNotEmpty()
        }
        val after = runBlocking { requireNotNull(witness.nativeBandwidth()) }
        assertEquals(NativeBandwidth.Limit(true, steps * step), after.upload.copy(unlimitedWireValue = null))
        assertTrue("Only the upload limit changed",
            ClientBandwidthEditor.unchangedExcept(before, after, BandwidthField.UPLOAD))
        runBlocking { restoreUpload(witness, before, after) }
        assertEquals(before, runBlocking { witness.nativeBandwidth() })
        assertEquals("Bandwidth change preserved exact transfer inventory", inventory,
            runBlocking { witness.torrents().map { it.hash }.toSet() })
        stage("native-bandwidth-edit-verified-and-restored-" + kind.name.lowercase())
        // The global Transfers footer can leave this exact client view. Use
        // the managed profile's own route before resuming the file journey.
        val exactTransfers = hasText("View transfers") and isEnabled()
        waitFor("return to the managed profile's transfers") {
            runCatching { scrollToNode(exactTransfers); true }.getOrDefault(false)
        }
        LazyComposeActions.activateOnce(rule, exactTransfers)
    }

    @Test fun protocolClientConnectTransfersDetailsAddAndRemove() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_disposable") == "authorized")
        val kind = io.github.gamesbyian.chunks.model.RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        val url = decoded("chunks_protocol_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val pass = decoded("chunks_protocol_pass_b64")
        // #2165: the test's own Deluge witness must not share the app's in-process Web UI lock.
        // Compose v2 test effects run on a scheduler pumped only by this instrumentation thread, so
        // a runBlocking witness read that waits behind an app-held bracket (the Add screen's session
        // read, waiting to resume on that scheduler) deadlocked the journey. DelugeRoutingOwner is
        // keyed by endpoint spelling, so the witness addresses the same loopback Web UI as
        // `localhost` while the app uses the URL it was given. One daemon per lane: no slot race.
        val witnessUrl = if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE)
            independentLoopbackSpelling(url) else url
        val credentials = RemoteCredentials(witnessUrl,
            if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE) "" else user, pass)
        val daemon = if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE) runBlocking {
            io.github.gamesbyian.chunks.rpc.DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single()
        } else null
        val client = io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(kind, credentials, daemon)
        val witness = ClientOperations(client, 40, 500)
        // The fixture owner and the installed app establish separate Web UI
        // sessions. Always use a NEW independent authenticated connection for
        // post-app readback, not the potentially stale fixture-preload cookie.
        // This remains real-daemon evidence and never replays the app's write.
        // #2165: bounded. A hang becomes an explicit failure that names the Deluge bracket holder;
        // a timeout never becomes "absent" (callers assert null), it throws.
        suspend fun independentRead(hash: String) = try {
            kotlinx.coroutines.withTimeout(60_000) {
                io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(kind, credentials, daemon).torrent(hash)
            }
        } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
            val owner = if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE)
                "witness " + io.github.gamesbyian.chunks.rpc.DelugeRoutingOwner.forEndpoint(URI(witnessUrl)).diagnostics() +
                    " app " + io.github.gamesbyian.chunks.rpc.DelugeRoutingOwner.forEndpoint(URI(url)).diagnostics()
                else "n/a"
            throw AssertionError("Independent ${kind.name} read did not answer within 60 s\n" +
                "CHUNKS_SAFE_DIAG independent-read-timeout kind=${kind.name} $owner", timeout)
        }
        stage("client-" + kind.name.lowercase())

        /** Two unique files in one folder; returns the metainfo and the shared file-name suffix. */
        fun multiFileFixture(): Pair<TorrentMetainfoBuilder.Result, String> {
            val random = SecureRandom()
            val suffix = java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36) + ".bin"
            val folder = "chunks-installed-choices-" + suffix.removeSuffix(".bin")
            val a = ByteArray(48 * 1024).also(random::nextBytes)
            val b = ByteArray(48 * 1024).also(random::nextBytes)
            return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(folder, listOf(
                TorrentMetainfoBuilder.Entry(listOf("keep-$suffix"), a.size.toLong()) { a.inputStream() },
                TorrentMetainfoBuilder.Entry(listOf("skip-$suffix"), b.size.toLong()) { b.inputStream() }),
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024)) to suffix
        }
        /** Three episode files deliberately NOT in metainfo order. */
        fun episodeFixture(): TorrentMetainfoBuilder.Result {
            val random = SecureRandom()
            val folder = "chunks-installed-fio-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
            val entries = listOf("Show S01E03.mkv", "Show S01E01.mkv", "Show S01E02.mkv").map { name ->
                val bytes = ByteArray(24 * 1024).also(random::nextBytes)
                TorrentMetainfoBuilder.Entry(listOf(name), bytes.size.toLong()) { bytes.inputStream() }
            }
            return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(folder, entries,
                trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
        }
        // Use two distinct info dictionaries over the same multi-file paths,
        // as in the real-daemon byte-preservation interop witness.
        val sharedName = "chunks-installed-shared-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val sharedBytes = listOf(ByteArray(64 * 1024).also(SecureRandom()::nextBytes),
            ByteArray(48 * 1024).also(SecureRandom()::nextBytes))
        fun sharedFixture(pieceLength: Int) = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(
            sharedName, sharedBytes.mapIndexed { index, bytes ->
                TorrentMetainfoBuilder.Entry(listOf("part-$index.bin"), bytes.size.toLong()) { bytes.inputStream() }
            }, trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = pieceLength))
        val preload = sharedFixture(16 * 1024)
        val sibling = sharedFixture(32 * 1024)
        check(preload.infoHashV1 != sibling.infoHashV1)
        val name = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(preload.torrent).name
        val hash = preload.infoHashV1
        val added = runBlocking {
            witness.add(ClientAddRequest(ClientAddSource.TorrentFile(preload.torrent), null, startNow = false))
        }
        assertTrue("Fixture preload: $added", added is ClientOperationOutcome.Verified)
        stage("fixture-preloaded-stopped")

        ActivityScenario.launch(MainActivity::class.java).use {
            connect(kind, url, user, pass)

            waitFor("fixture row in canonical Transfers", 90_000) {
                runCatching { scrollToNode(hasText(name, substring = true)); true }.getOrDefault(false) && visible(name)
            }
            stage("transfers-shows-fixture")
            verifyNativeBandwidthInConnections(kind, url, credentials, client)
            waitFor("exact fixture reappears after bandwidth review", 90_000) {
                runCatching { scrollToNode(hasText(name, substring = true)); true }.getOrDefault(false) && visible(name)
            }

            // Read-only file selection is deliberately independent of the
            // lifecycle batch review. Exercise the real canonical host and
            // this exact daemon's roster, then leave selection before Details.
            val reportedPaths = runBlocking { client.files(hash) }.map { it.path }
            assertTrue("Exact fixture has reported files", reportedPaths.isNotEmpty())
            val expectedPath = reportedPaths.first()
            clickOnce("transfers-list-menu", "List tools")
            clickOnce("transfers-saved-tasks", "Saved tasks and Smart Routing")
            val select = hasContentDescription("Select $name on", substring = true)
            waitFor("exact fixture is selectable for file search") {
                runCatching { scrollToNode(select); true }.getOrDefault(false)
            }
            rule.onAllNodes(select).onFirst().performClick()
            val transferFilter = hasTestTag(ChunksSemantics.TRANSFERS_SEARCH)
            scrollToNode(transferFilter)
            rule.onNode(transferFilter).performTextReplacement("no-matching-fixture-${hash.take(12)}")
            val hidden = hasText("Some selected transfers are hidden.", substring = true)
            waitFor("hidden selection denies file search") {
                runCatching { scrollToNode(hidden); true }.getOrDefault(false)
            }
            assertTrue("Hidden selection cannot start file metadata reads", !visible("Search selected files"))
            scrollToNode(transferFilter)
            rule.onNode(transferFilter).performTextReplacement("")
            val disclosure = hasText("Find files across selected transfers")
            LazyComposeActions.activateOnce(rule, disclosure)
            val input = hasTestTag("selected-file-search-query")
            LazyComposeActions.replaceText(rule, input, expectedPath)
            val submit = hasText("Search selected files")
            LazyComposeActions.activateOnce(rule, submit)
            try {
                waitFor("exact file result from live client", 60_000) {
                    visible(expectedPath) && visible("Open transfer details")
                }
            } catch (failure: AssertionError) {
                // Report only synthetic state flags; never dump paths, names,
                // credentials, query contents, or the semantics tree.
                throw AssertionError("File search did not yield an exact result. " +
                    "expanded=${visible("Close file search")} " +
                    "reading=${visible("Reading selected transfers")} " +
                    "searching=${visible("Searching")} " +
                    "revoked=${visible("Search stopped because")} " +
                    "coverageGap=${visible("Some selected transfers were not fully searched")} " +
                    "resultSummary=${visible("matches in observed file metadata")} " +
                    "openAction=${visible("Open transfer details")}", failure)
            }
            assertTrue("File selection cannot arm a Start/Stop review",
                !visible("Start selected") && !visible("Stop selected"))
            assertEquals("Read-only search leaves fixture registered and stopped", ClientRunState.STOPPED,
                runBlocking { independentRead(hash) }?.runState)
            val openResult = hasText("Open transfer details")
            scrollToNode(openResult)
            rule.onNode(openResult).performClick()
            waitFor("exact Details from file result") { visible(name) && !visible("Open transfer details") }
            stage("selected-file-search-live-exact-read-only")
            stage("details-open")

            // Exact Details is already open before the identically named sibling
            // is registered. Require the shared-file refusal, not an unrelated
            // disabled action, stale scope or missing delete capability.
            val reviewedRoot = requireNotNull(runBlocking { independentRead(hash) }?.downloadDirectory)
            val siblingHash = sibling.infoHashV1
            try {
                val siblingAdded = runBlocking {
                    witness.add(ClientAddRequest(ClientAddSource.TorrentFile(sibling.torrent), reviewedRoot, startNow = false))
                }
                assertTrue("Shared sibling registered", siblingAdded is ClientOperationOutcome.Verified)
                assertTrue("Sibling uses exact reviewed root", ClientHashes.sameDirectory(
                    runBlocking { independentRead(siblingHash) }?.downloadDirectory, reviewedRoot))
                clickOnce(ChunksSemantics.TRANSFER_REMOVE, "Review shared payload Remove", 60_000)
                clickOnce(ChunksSemantics.TRANSFER_REMOVE_DATA, "Explicit Remove transfer + data", 60_000)
                val inActivity = hasAnyAncestor(hasTestTag(ChunksSemantics.ACTIVITY_STRIP))
                val explanation = inActivity and hasText(
                    "Another transfer in this client uses some of these files", substring = true)
                val expand = inActivity and hasClickAction() and
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed")
                waitFor("shared payload deletion refused", 60_000) {
                    rule.onAllNodes(explanation or expand, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
                if (rule.onAllNodes(expand, useUnmergedTree = true).fetchSemanticsNodes().size == 1)
                    rule.onNode(expand, useUnmergedTree = true).performClick()
                waitFor("overlap explanation in activity details", 60_000) {
                    rule.onAllNodes(explanation, useUnmergedTree = true).fetchSemanticsNodes().size == 1
                }
                assertEquals("Reviewed registration remains", hash, runBlocking { independentRead(hash) }?.hash)
                assertEquals("Shared sibling registration remains", siblingHash,
                    runBlocking { independentRead(siblingHash) }?.hash)
                stage("shared-payload-delete-refused-both-registrations-retained")
            } finally {
                if (runBlocking { independentRead(siblingHash) } != null) {
                    val cleanup = runBlocking { witness.remove(siblingHash, deleteData = false) }
                    assertTrue("Disposable sibling removed without data deletion", cleanup is ClientOperationOutcome.Verified)
                }
            }

            clickOnce(ChunksSemantics.PROTOCOL_START_STOP, "Start", 60_000)
            waitFor("Start confirmed", 60_000) { visible("Start: confirmed") }
            val started = runBlocking { independentRead(hash) }
            assertTrue("Independent readback: started", started != null &&
                started.runState != ClientRunState.STOPPED)
            stage("start-verified-independently")

            clickOnce(ChunksSemantics.TRANSFER_REMOVE, "Remove", 60_000)
            clickOnce(ChunksSemantics.TRANSFER_REMOVE_KEEP, "Remove transfer")
            waitFor("Remove confirmed returns to Transfers", 60_000) {
                rule.onAllNodesWithTag(ChunksSemantics.DETAILS_SCREEN).fetchSemanticsNodes().isEmpty() }
            assertNull("Independent readback: removed", runBlocking { independentRead(hash) })
            stage("remove-verified-independently")

            // Universal Add to this exact client, stopped, from a magnet.
            val profile = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
                .list().single { it.backend == kind }
            val profileId = profile.id
            val second = fixture("add")
            val magnet = requireNotNull(second.magnet)
            val routingForAdd = SmartRoutingPolicyStore(
                InstrumentationRegistry.getInstrumentation().targetContext)
            val previousRoutingForAdd = routingForAdd.read() as SmartRoutingPolicyStore.Read.Ready
            val liveRule = SmartRoutingPreview.Rule("installed-add-live-client", 1,
                SmartRoutingPreview.Kind.TV, 60, profileId)
            assertEquals(SmartRoutingPolicyStore.Save.SAVED,
                routingForAdd.save(previousRoutingForAdd.revision,
                    SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(liveRule))))
            // Details may hide the footer: go back to Transfers first.
            if (rule.onAllNodes(hasTestTag(ChunksSemantics.FOOTER_ADD)).fetchSemanticsNodes().isEmpty()) {
                it.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            }
            waitFor("Add footer") { rule.onAllNodes(hasTestTag(ChunksSemantics.FOOTER_ADD)).fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
            waitFor("Add source for live Smart Routing", 30_000) {
                runCatching { scrollToNode(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)); true }.getOrDefault(false)
            }
            val routingMagnet = "magnet:?xt=urn:btih:${second.infoHashV1}&dn=Show.S01E02.mkv"
            rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).performTextReplacement(routingMagnet)
            val routingSuggestion = hasTestTag("chunks.add.routing.suggestion")
            waitFor("real client offers its own checked default", 60_000) {
                runCatching {
                    scrollToNode(routingSuggestion)
                    rule.onAllNodes(routingSuggestion and hasText(profile.label, substring = true))
                        .fetchSemanticsNodes().size == 1
                }.getOrDefault(false)
            }
            assertNull("Read-only routing may not Add",
                runBlocking { independentRead(second.infoHashV1) })
            clickOnce("chunks.add.routing.use", "exact-client routing suggestion")
            waitFor("routing selected the exact live protocol client", 30_000) {
                runCatching {
                    scrollToNode(hasTestTag("chunks.add.target.protocol.$profileId"))
                    rule.onNodeWithTag("chunks.add.target.protocol.$profileId").assertIsSelected()
                    true
                }.getOrDefault(false)
            }
            assertNull("Selecting a destination is only draft state",
                runBlocking { independentRead(second.infoHashV1) })
            stage("smart-routing-exact-live-default-no-write")
            val refreshedRoutingForAdd = routingForAdd.read() as SmartRoutingPolicyStore.Read.Ready
            assertEquals(SmartRoutingPolicyStore.Save.SAVED,
                routingForAdd.save(refreshedRoutingForAdd.revision, previousRoutingForAdd.policy))
            AddFormActions.awaitReviewedSource(rule)
            AddFormActions.source(rule)
            LazyComposeActions.replaceText(rule, hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD), magnet)
            rule.waitForIdle()
            ensureStartWhenAddedOff()
            showArtworkChoice()
            artworkChoiceIs(androidx.compose.ui.state.ToggleableState.On)
            rule.onNodeWithTag(ChunksSemantics.ADD_ARTWORK_CHOICE).performSemanticsAction(SemanticsActions.OnClick)
            artworkChoiceIs(androidx.compose.ui.state.ToggleableState.Off)
            stage("add-artwork-opt-out-selected")
            addJourney.submit()
            stage("add-dispatched-once")
            val submitting = addJourney.hasReceiptState("Adding")
            if (submitting) {
                addJourney.activate(ChunksSemantics.FOOTER_TRANSFERS)
                addJourney.awaitTransferReceipt("Adding", "Verified")
            }
            it.recreate()
            if (submitting) {
                addJourney.awaitTransferReceipt("Adding", "Verified")
                addJourney.backToAdd()
                stage("transfer-receipt-kept-across-recreation")
            }
            waitFor("Add verified (shared receipt)", 90_000) { addJourney.backToAdd(); receiptVerified() }
            // The attempt is app-owned like Local and rTorrent: Activity recreation must
            // keep this exact receipt and must not re-enable a second Add of the same source.
            it.recreate()
            waitFor("receipt kept across recreation", 30_000) { addJourney.backToAdd(); receiptVerified() }
            stage("add-receipt-kept-across-recreation")
            // Newly registered magnets may briefly report a queue/check state while
            // the daemon settles the explicitly requested Start-off option. Never
            // accept QUEUED as STOPPED: it can become runnable without permission.
            var observed = runBlocking { independentRead(second.infoHashV1) }
            val settleUntil = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20)
            while (observed?.runState != ClientRunState.STOPPED &&
                System.nanoTime() < settleUntil) {
                Thread.sleep(500)
                observed = runBlocking { independentRead(second.infoHashV1) }
            }
            assertTrue("Independent readback: added stopped ($observed)", observed != null &&
                observed.runState == ClientRunState.STOPPED)
            // A fleeting paused observation cannot prove a stable stopped Add.
            Thread.sleep(1_500)
            val settled = runBlocking { independentRead(second.infoHashV1) }
            assertTrue("Independent settled readback: remained stopped ($settled)",
                settled?.runState == ClientRunState.STOPPED)
            stage("add-stopped-verified-independently")
            val appContext = InstrumentationRegistry.getInstrumentation().targetContext
            val automation = io.github.gamesbyian.chunks.media.FileMediaAutomationPreferences(
                java.io.File(appContext.filesDir, "media/automation.json"))
            fun artworkExcluded(environment: io.github.gamesbyian.chunks.model.EnvironmentId) = automation.isExcluded(
                io.github.gamesbyian.chunks.media.MediaTransferKey.of(
                    io.github.gamesbyian.chunks.model.UnifiedTransferKey.of(environment, second.infoHashV1)))
            assertTrue("Opt-out persisted for the exact protocol profile and hash",
                artworkExcluded(io.github.gamesbyian.chunks.model.EnvironmentId(profileId)))
            assertTrue("The same hash on Local is unaffected by the protocol opt-out",
                !artworkExcluded(io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL))
            stage("add-exact-profile-artwork-opt-out-persisted")


            // View transfer from Add must locate the exact hash on the selected
            // protocol client, rather than merely opening that client's inventory.
            addJourney.viewExactTransfer(profileId, second.infoHashV1)
            addJourney.awaitTransferReceipt("Verified")
            stage("add-view-exact-hash-navigation")

            // Start a separate review and deliberately request an existing hash.
            // This must refuse while the exact independently witnessed job stays stopped.
            addJourney.backToAdd()
            addJourney.activate(ChunksSemantics.ADD_ANOTHER)
            typeInto(UniversalAddSourceText.FIELD_LABEL, magnet)
            ensureStartWhenAddedOff()
            addJourney.submit()
            waitFor("Duplicate hash refused") {
                addJourney.hasReceiptState("Not added") && visible("Already in this client")
            }
            assertEquals("Duplicate refusal must keep the existing job stopped", ClientRunState.STOPPED,
                runBlocking { independentRead(second.infoHashV1) }?.runState)
            stage("add-another-duplicate-refused")
            if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE ||
                kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.TRANSMISSION) runBlocking {
                // The trackerless stopped magnet has no source for metadata.
                // Deluge and Transmission need metadata before they can prove a single public v1 topic for Copy.
                if (client.transferSource(second.infoHashV1) == null) {
                    val replacement = witness.remove(second.infoHashV1, deleteData = false)
                    assertTrue("Disposable magnet removed with its files kept", replacement is ClientOperationOutcome.Verified)
                    assertNull(independentRead(second.infoHashV1))
                    assertTrue("Supply the exact original definition without requesting Start",
                        witness.add(ClientAddRequest(ClientAddSource.TorrentFile(second.torrent), null, startNow = false))
                            is ClientOperationOutcome.Verified)
                }
                assertEquals(second.infoHashV1, client.transferSource(second.infoHashV1)?.infoHash)
                assertEquals(ClientRunState.STOPPED, independentRead(second.infoHashV1)?.runState)
                if (kind == io.github.gamesbyian.chunks.model.RemoteBackendKind.DELUGE)
                    stage("move-source-deluge-public-definition-verified")
            }
            addJourney.activate(ChunksSemantics.FOOTER_TRANSFERS)

            // The enabled Finish move action is the verified Copy handoff.
            // Its availability is independent of whether the Activity strip is expanded.
            val finishMove = hasTestTag(ChunksSemantics.PROTOCOL_MOVE_RETIRE) and isEnabled()
            fun awaitCopy(what: String) = waitFor(what, 90_000) {
                runCatching { scrollToNode(finishMove) }.isSuccess &&
                    rule.onAllNodes(finishMove).fetchSemanticsNodes().size == 1
            }

            // Cached remote and live Local rows may temporarily have the same
            // original name and hash. Open the exact owner before each move.
            val rowTag = ChunksSemantics.TRANSFERS_ROW_DETAILS
            val localId = io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL.value
            clickOnce("$rowTag.$profileId.${second.infoHashV1}", "exact remote job Details", 90_000)
            DetailsActions.section(rule, DetailsSection.COPY)
            clickOnce(ChunksSemantics.PROTOCOL_MOVE, "Copy or move", 60_000)
            clickOnce(ChunksSemantics.PROTOCOL_MOVE + "." + localId, "Copy job to This device")
            stage("move-to-device-dispatched-once")
            try {
                awaitCopy("verified copy to This device can finish")
            } catch (failure: AssertionError) {
                // Read the exact destination and receipt without dispatching Copy again.
                // Only fixed observations leave this disposable fixture.
                val evidence = java.util.concurrent.FutureTask {
                    val key = ProtocolOperationReceiptOwner.Key(localId, second.infoHashV1)
                    val receipt = ProtocolOperationReceipts.owner.receipt(key)
                    val registered = LocalEngineHolder.current()?.status(second.infoHashV1) != null
                    registered to receipt
                }
                Thread(evidence, "chunks-copy-failure-readback").apply { isDaemon = true; start() }
                val observed = try { evidence.get(3, java.util.concurrent.TimeUnit.SECONDS) }
                    catch (_: Exception) { evidence.cancel(true); null }
                stage(when (observed?.first) {
                    true -> "move-timeout-device-read-present"
                    false -> "move-timeout-device-read-not-observed"
                    null -> "move-timeout-device-read-unavailable"
                })
                if (observed != null) stage(when (observed.second?.blocksWrites) {
                    true -> "move-timeout-copy-receipt-blocked"
                    false -> "move-timeout-copy-receipt-final"
                    null -> "move-timeout-copy-receipt-missing"
                })
                // Which of the app's own fixed Copy sentences is on screen; no screen text leaves the fixture.
                val screen = listOf(
                    "running" to "Copying job to",
                    "connection-changed" to "The selected connection changed",
                    "source-unavailable" to "Source client unavailable",
                    "source-cannot-export" to "Source cannot export this job",
                    "source-unread" to "Could not read the source first",
                    "source-missing" to "Transfer is not in the source client",
                    "not-reproducible" to "This job cannot be re-created faithfully",
                    "needs-torrent-file" to "The destination needs the .torrent file",
                    "no-destination" to "Could not open the destination",
                    "unconfirmed" to "The destination result could not be confirmed",
                    "refused" to "refused"
                ).firstOrNull { visible(it.second) }?.first ?: "none"
                stage("move-timeout-copy-screen-$screen")
                throw failure
            }
            val local = requireNotNull(LocalEngineHolder.current()) { "Local engine not started by the Move" }
            assertTrue("Independent Local readback: job registered", local.status(second.infoHashV1) != null)
            stage("move-copy-verified-on-device")
            clickOnce(ChunksSemantics.PROTOCOL_MOVE_RETIRE, "Finish move")
            waitFor("source retired", 60_000) { runBlocking { client.torrent(second.infoHashV1) } == null }
            stage("move-source-retired-independently")
            // Chunks confirms the removal itself as well. Leaving Details before that stops its check, and an unconfirmed
            // removal rightly blocks a copy back to this client.
            val retired = ProtocolOperationReceiptOwner.Key(profileId, second.infoHashV1)
            waitFor("source removal confirmed by Chunks", 60_000) {
                ProtocolOperationReceipts.owner.receipt(retired)?.blocksWrites != true
            }
            assertTrue("Local copy kept after retiring the source", local.status(second.infoHashV1) != null)

            // And back: the Local job's own Details move-only panel → the same remote client.
            rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
            // The list may be scoped to the remote client; show This device as a person would.
            val hiddenLocal = hasContentDescription("Hidden: On this device", substring = true)
            if (rule.onAllNodes(hiddenLocal).fetchSemanticsNodes().isNotEmpty())
                rule.onAllNodes(hiddenLocal).onFirst().performClick()
            clickOnce("$rowTag.$localId.${second.infoHashV1}", "exact Local job Details", 90_000)
            DetailsActions.section(rule, DetailsSection.COPY)
            clickOnce(ChunksSemantics.PROTOCOL_MOVE, "Copy or move (from this device)", 60_000)
            clickOnce(ChunksSemantics.PROTOCOL_MOVE + "." + profileId, "Copy job back to the remote client")
            stage("move-from-device-dispatched-once")
            awaitCopy("verified copy to the remote client can finish")
            assertTrue("Independent remote readback: job registered again",
                runBlocking { client.torrent(second.infoHashV1) } != null)
            stage("move-back-copy-verified-on-remote")
            clickOnce(ChunksSemantics.PROTOCOL_MOVE_RETIRE, "Finish move from this device")
            waitFor("local job retired", 60_000) { local.status(second.infoHashV1) == null }
            stage("move-back-local-retired-independently")
            runBlocking { witness.remove(second.infoHashV1, deleteData = false) }

            // Universal Add of a reviewed multi-file .torrent (Open With, as a person
            // would) to this exact client with ONE file unticked, stopped. The real
            // daemon must show that file skipped and the other one wanted.
            val choices = multiFileFixture()
            val kept = "keep-" + choices.second
            val skipped = "skip-" + choices.second
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val tree = io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider.treeUri(context)
            val root = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
            val document = requireNotNull(android.provider.DocumentsContract.createDocument(
                context.contentResolver, root, "application/x-bittorrent", "chunks-choices.torrent"))
            requireNotNull(context.contentResolver.openOutputStream(document, "wt")).use {
                out -> out.write(choices.first.torrent)
            }
            // ActivityScenario tracks its launch identity; a genuine onNewIntent replaces it.
            var launchIntent: android.content.Intent? = null
            it.onActivity { activity -> launchIntent = activity.intent }
            it.onActivity { activity ->
                activity.startActivity(android.content.Intent(activity, MainActivity::class.java).apply {
                    action = android.content.Intent.ACTION_VIEW
                    setDataAndType(document, "application/x-bittorrent")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
                })
            }
            stage("choices-torrent-opened")
            val targetChip = hasTestTag("chunks.add.target.protocol.$profileId")
            waitFor("Add after Open With", 30_000) {
                rule.onAllNodes(targetChip).fetchSemanticsNodes().isNotEmpty() ||
                    rule.onAllNodes(hasTestTag(ChunksSemantics.FOOTER_ADD)).fetchSemanticsNodes().isNotEmpty()
            }
            if (rule.onAllNodes(targetChip).fetchSemanticsNodes().isEmpty())
                rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
            clickOnce("chunks.add.target.protocol.$profileId", "Add target chip (file choices)", 30_000)
            // The earlier magnet draft is still there: the app asks before replacing it
            // (neither choice adds anything). Choose the new source once, as a person would.
            val choicesName = choices.first.let {
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(it.torrent).name
            }
            waitFor("shared .torrent offered or adopted", 30_000) {
                visible("Use new source") || visible(choicesName)
            }
            if (visible("Use new source")) {
                scrollToNode(hasText("Use new source"))
                rule.onNodeWithText("Use new source").performClick()
                stage("choices-new-source-accepted")
            }
            // The accepted provider result is read asynchronously. A text edit while
            // that read still owns the previous draft can legitimately supersede it.
            // Prove the exact review exists before exercising blank-field preservation.
            val chosenSource = hasTestTag(ADD_CHOSEN_SOURCE) and
                hasAnyDescendant(hasText(choicesName)) and hasAnyDescendant(hasText(" · 2 files", substring = true))
            fun chosenDocumentIsShown() = rule.onAllNodes(chosenSource).fetchSemanticsNodes().size == 1
            waitFor("shared .torrent applied to this protocol draft", 30_000) { chosenDocumentIsShown() }
            stage("choices-source-review-applied")
            clickOnce(ADD_CHANGE_SOURCE, "Change reviewed .torrent source")
            waitFor("protocol Add source") {
                runCatching { scrollToNode(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD)); true }.getOrDefault(false)
            }
            val sourceField = rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            // Incomplete text masks the retained review without replacing it.
            val incompleteSource = "magnet:?"
            sourceField.assertIsEnabled().performTextReplacement(incompleteSource)
            waitFor("incomplete draft masks the document without replacing it") {
                sourceField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text == incompleteSource &&
                    !chosenDocumentIsShown() &&
                    rule.onAllNodes(hasTestTag(ADD_KEEP_SOURCE)).fetchSemanticsNodes().isEmpty()
            }
            sourceField.performTextReplacement("")
            val keepSource = hasTestTag(ADD_KEEP_SOURCE)
            waitFor("reviewed .torrent available after clearing the incomplete draft", 30_000) {
                chosenDocumentIsShown() ||
                    (rule.onAllNodes(keepSource).fetchSemanticsNodes().size == 1 &&
                        sourceField.fetchSemanticsNode().config[SemanticsProperties.EditableText].text.isEmpty())
            }
            if (!chosenDocumentIsShown()) clickOnce(ADD_KEEP_SOURCE, "Keep the exact reviewed .torrent")
            waitFor("reviewed .torrent in protocol Add", 30_000) { chosenDocumentIsShown() }
            stage("choices-source-review-preserved-with-blank-draft")
            clickOnce(ChunksSemantics.ADD_FILE_CHOICE, "Files to download", 30_000)
            waitFor("both reviewed files listed") {
                runCatching { scrollToNode(hasText(skipped)); true }.getOrDefault(false) && visible(kept)
            }
            // The row's own toggle action, not a coordinate tap: clearing the source
            // field above can move the list while the keyboard settles (e56c116).
            rule.onNodeWithText(skipped).performSemanticsAction(SemanticsActions.OnClick)
            waitFor("one of two files chosen") { visible("Files to download (1 of 2") }
            stage("choices-one-file-unticked")
            // Add-time priority: raise the kept file to High (every client stores High).
            val keptIndex = requireNotNull(AddFileChoices.declared(
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(choices.first.torrent)))
                .single { f -> f.path.endsWith(kept) }.index
            val keptPriority = ChunksSemantics.ADD_FILE_PRIORITY + "." + keptIndex
            clickOnce(keptPriority, "kept file priority", 30_000)
            waitFor("kept file raised to High") {
                runCatching { rule.onNodeWithTag(keptPriority).assertTextEquals("High"); true }.getOrDefault(false)
            }
            stage("choices-kept-file-high")
            AddFormActions.place(rule)
            val customFolder = decoded("chunks_protocol_custom_folder_b64")
            typeInto("Absolute folder on ${profile.label}", customFolder)
            stage("choices-custom-folder-reviewed")
            // A Chunks-only display name for this Add: stored for this exact profile only
            // after the verified NEW registration, never sent to the client.
            val choicesAlias = "Chunks alias " + kind.name.lowercase()
            AddFormActions.options(rule)
            typeInto("Display name in Chunks (optional)", choicesAlias)
            stage("choices-display-name-entered")
            ensureStartWhenAddedOff()
            showArtworkChoice()
            artworkChoiceIs(androidx.compose.ui.state.ToggleableState.On)
            stage("next-add-artwork-default-checked")
            addJourney.submit()
            stage("choices-add-dispatched-once")
            val choicesHash = choices.first.infoHashV1
            // Independent readback is the authority: the job exists, stays stopped,
            // and the daemon's own file priorities match the review exactly.
            waitFor("file choices applied on the real client", 90_000) {
                val files = runCatching {
                    runBlocking {
                        io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(kind, credentials, daemon)
                            .files(choicesHash)
                    }
                }.getOrNull().orEmpty()
                files.size == 2 &&
                    files.single { f -> f.path.endsWith(skipped) }.priority ==
                        io.github.gamesbyian.chunks.rpc.ClientFilePriority.SKIP &&
                    files.single { f -> f.path.endsWith(kept) }.priority ==
                        io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH
            }
            waitFor("Add receipt verified", 60_000) { addJourney.backToAdd(); receiptVerified() }
            val customJob = runBlocking { independentRead(choicesHash) }
            assertEquals("Add with file choices stayed stopped", ClientRunState.STOPPED, customJob?.runState)
            assertTrue("Exact custom folder independently verified",
                io.github.gamesbyian.chunks.rpc.ClientHashes.sameDirectory(customJob?.downloadDirectory, customFolder))
            stage("choices-skip-and-high-verified-independently")
            scrollToNode(hasTestTag(ChunksSemantics.ADD_REMOTE_SAVE_TO))
            val useDefault = hasText("Use default") and hasClickAction()
            if (rule.onAllNodes(useDefault).fetchSemanticsNodes().isEmpty()) addJourney.activate(ADD_CHANGE_PLACE)
            LazyComposeActions.activateOnce(rule, useDefault)
            val recentFolder = hasContentDescription("Use recent remote folder: $customFolder")
            if (rule.onAllNodes(recentFolder).fetchSemanticsNodes().isEmpty())
                LazyComposeActions.activateOnce(rule, hasText("Recent and pinned folders") and hasClickAction())
            LazyComposeActions.activateOnce(rule, recentFolder)
            LazyComposeActions.activateOnce(rule, hasText("Pin selected folder") and hasClickAction())
            val pinnedFolder = hasContentDescription("Use pinned remote folder: $customFolder")
            waitFor("verified custom folder is pinned") { rule.onAllNodes(pinnedFolder).fetchSemanticsNodes().isNotEmpty() }
            LazyComposeActions.activateOnce(rule, hasText("Review clearing recent folders") and hasClickAction())
            LazyComposeActions.activateOnce(rule, hasText("Clear recent folders") and hasClickAction())
            waitFor("the pin remains after clearing recents") {
                rule.onAllNodes(pinnedFolder).fetchSemanticsNodes().isNotEmpty() &&
                    rule.onAllNodes(hasText("Recent save folders")).fetchSemanticsNodes().isEmpty()
            }
            LazyComposeActions.activateOnce(rule, pinnedFolder)
            val afterFolderShortcut = runBlocking { independentRead(choicesHash) }
            assertEquals(ClientRunState.STOPPED, afterFolderShortcut?.runState)
            assertEquals(customJob?.downloadDirectory, afterFolderShortcut?.downloadDirectory)
            stage("choices-exact-folder-shortcuts-no-daemon-mutation")
            assertEquals("display name stored for this exact profile", choicesAlias,
                TransferAliasStore(InstrumentationRegistry.getInstrumentation().targetContext)
                    .get(ProtocolAliasScope.of(profileId), choicesHash))
            rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
            // View transfer's injected hash is cleared when a new Add begins.
            // Otherwise this second, independently verified job stays hidden.
            waitFor("previous Add navigation search cleared", 30_000) {
                rule.onAllNodes(hasContentDescription("Clear search")).fetchSemanticsNodes().isEmpty()
            }
            waitFor("canonical Transfers shows the Chunks display name", 90_000) {
                runCatching { scrollToNode(hasText(choicesAlias, substring = true)); true }.getOrDefault(false)
            }
            stage("choices-display-name-shown-in-transfers")
            runBlocking { witness.remove(choicesHash, deleteData = false) }
            // Restore only the test monitor's identity after all assertions (as the
            // Open With handoff tests do); the shared source is never redispatched.
            it.onActivity { activity -> launchIntent?.let { original -> activity.intent = original } }

            // Finish in Order from this client's Details on a real preloaded episode job:
            // review the detected order once; the real daemon must show E01 at High.
            val episodes = episodeFixture()
            val episodesName = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(episodes.torrent).name
            val episodesHash = episodes.infoHashV1
            val preloaded = runBlocking {
                witness.add(ClientAddRequest(ClientAddSource.TorrentFile(episodes.torrent), null, startNow = false))
            }
            assertTrue("Episode fixture preload: $preloaded", preloaded is ClientOperationOutcome.Verified)
            stage("fio-fixture-preloaded")
            val routing = SmartRoutingPolicyStore(context)
            val originalRouting = routing.read() as SmartRoutingPolicyStore.Read.Ready
            val episodeRule = SmartRoutingPreview.Rule("episodes", 1, SmartRoutingPreview.Kind.TV, 60, localId)
            assertEquals(SmartRoutingPolicyStore.Save.SAVED, routing.save(originalRouting.revision,
                SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(episodeRule))))
            if (rule.onAllNodes(hasTestTag(ChunksSemantics.FOOTER_TRANSFERS)).fetchSemanticsNodes().isEmpty()) {
                it.onActivity { activity -> activity.onBackPressedDispatcher.onBackPressed() }
            }
            rule.onNodeWithTag(ChunksSemantics.FOOTER_TRANSFERS).performClick()
            val episodesDetails = hasContentDescription("Details for $episodesName", substring = true)
            waitFor("episode job row", 90_000) {
                runCatching { scrollToNode(episodesDetails); true }.getOrDefault(false)
            }
            rule.onAllNodes(episodesDetails).onFirst().performClick()
            DetailsActions.section(rule, DetailsSection.COPY)
            clickOnce(ChunksSemantics.PROTOCOL_MOVE, "Copy or move episode job")
            val advice = hasTestTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION)
            waitFor("the files suggest the observed Local client") {
                rule.onAllNodes(advice and hasText("This device", substring = true))
                    .fetchSemanticsNodes().size == 1
            }
            assertNull("Advice must never register a Local job", local.status(episodesHash))
            assertEquals("Advice must keep the source stopped", ClientRunState.STOPPED,
                runBlocking { independentRead(episodesHash) }?.runState)
            stage("move-suggestion-live-exact-client-no-write")
            clickOnce(ChunksSemantics.PROTOCOL_MOVE, "Hide copy or move")
            val currentRouting = routing.read() as SmartRoutingPolicyStore.Read.Ready
            assertEquals(SmartRoutingPolicyStore.Save.SAVED, routing.save(currentRouting.revision, originalRouting.policy))
            DetailsActions.section(rule, DetailsSection.FILES)
            waitFor("Finish in Order entry", 60_000) {
                runCatching { scrollToNode(hasText("Finish in Order…") and isEnabled()); true }.getOrDefault(false)
            }
            rule.onNodeWithText("Finish in Order…").performSemanticsAction(SemanticsActions.OnClick)
            waitFor("detected episode order", 30_000) {
                runCatching { scrollToNode(hasText("Start Finish in Order")); true }.getOrDefault(false) &&
                    visible("Found an episode order")
            }
            rule.onNodeWithText("Start Finish in Order").performSemanticsAction(SemanticsActions.OnClick)
            stage("fio-start-dispatched-once")
            val firstEpisode = "Show S01E01.mkv"
            waitFor("E01 at High on the real client", 90_000) {
                val files = runCatching {
                    runBlocking {
                        io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(kind, credentials, daemon)
                            .files(episodesHash)
                    }
                }.getOrNull().orEmpty()
                files.size == 3 && files.single { f -> f.path.endsWith(firstEpisode) }.priority ==
                    io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH &&
                    files.filter { f -> !f.path.endsWith(firstEpisode) }
                        .none { f -> f.priority == io.github.gamesbyian.chunks.rpc.ClientFilePriority.HIGH }
            }
            assertEquals("Finish in Order never starts a stopped job", ClientRunState.STOPPED,
                runBlocking { independentRead(episodesHash) }?.runState)
            stage("fio-e01-high-verified-independently")
            runBlocking { witness.remove(episodesHash, deleteData = false) }

            // Observe the same open Move review before and after live BEP 9 metadata.
            // Run this Local-to-remote transition once in the shared five-client campaign.
            if (kind == RemoteBackendKind.TRANSMISSION) {
                val root = java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(), "move-metadata-").toFile()
                val publisher = File(root, "publisher").apply { check(mkdir()) }
                val receiver = File(root, "receiver").apply { check(mkdir()) }
                val title = "Chunks Metadata Fixture S01E02.mkv"
                val payload = ByteArray(32 * 1024).also(SecureRandom()::nextBytes)
                File(publisher, title).writeBytes(payload)
                val definition = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(title,
                    listOf(TorrentMetainfoBuilder.Entry(listOf(title), payload.size.toLong()) { payload.inputStream() }),
                    trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
                val lateHash = definition.infoHashV1
                val savedRouting = routing.read() as SmartRoutingPolicyStore.Read.Ready
                val ruleForRemote = SmartRoutingPreview.Rule("late", 1, SmartRoutingPreview.Kind.TV, 60, profileId)
                assertEquals(SmartRoutingPolicyStore.Save.SAVED, routing.save(savedRouting.revision,
                    SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(ruleForRemote))))
                try {
                    LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                        allowMultipleConnectionsPerIp = true, enableDht = false)).use { publisherEngine ->
                        publisherEngine.start()
                        assertTrue(publisherEngine.addStopped(definition.torrent, publisher) is LocalAddResult.AddedStopped)
                        assertEquals(LocalCommandOutcome.VERIFIED, publisherEngine.resume(lateHash).outcome)
                        waitFor("independently verified publisher seed") {
                            publisherEngine.status(lateHash)?.state == LocalTransferState.SEEDING
                        }
                        val magnetWithoutPeer = requireNotNull(definition.magnet)
                        assertTrue(local.addMagnet(magnetWithoutPeer, receiver) is LocalAddResult.FetchingMetadata)
                        addJourney.activate(ChunksSemantics.FOOTER_TRANSFERS)
                        clickOnce("$rowTag.$localId.$lateHash", "exact metadata-pending Local Details", 90_000)
                        DetailsActions.section(rule, DetailsSection.COPY)
                        clickOnce(ChunksSemantics.PROTOCOL_MOVE, "Open metadata-pending job Move review")
                        assertEquals(false, local.status(lateHash)?.metadataKnown)
                        rule.onNodeWithTag(ChunksSemantics.PROTOCOL_MOVE_SUGGESTION).assertDoesNotExist()
                        assertNull(runBlocking { independentRead(lateHash) })
                        stage("move-late-metadata-pending-no-advice")

                        assertTrue(local.connectPeer(lateHash, InetSocketAddress("127.0.0.1", publisherEngine.listenPort())))
                        waitFor("peer metadata and stopped Local readback") {
                            local.status(lateHash)?.let { it.metadataKnown && it.stopped } == true
                        }
                        waitFor("same open Move review suggests the Transmission destination") {
                            rule.onAllNodes(advice).fetchSemanticsNodes().size == 1
                        }
                        assertNull("Advice leaves the remote inventory unchanged", runBlocking { independentRead(lateHash) })
                        assertEquals(0L, local.status(lateHash)?.payloadDownloadedBytes)
                        stage("move-late-metadata-advice-no-write")
                    }
                } finally {
                    if (local.status(lateHash) != null) assertTrue(local.removeKeepingData(lateHash))
                    val latestRouting = routing.read() as SmartRoutingPolicyStore.Read.Ready
                    assertEquals(SmartRoutingPolicyStore.Save.SAVED, routing.save(latestRouting.revision, savedRouting.policy))
                }
            }

            // Smart Seeding through the installed UI: this client's default upload limit and its
            // explicit "Apply while Chunks is open" switch. A transfer added after activation gets
            // the client's own per-transfer cap, read back from the real daemon (no peers needed).
            val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
            val profileLabel = RememberedRemoteProtocolProfiles(targetContext).list().single { p -> p.backend == kind }.label
            val seedingEnvironment = io.github.gamesbyian.chunks.seeding.RemoteSeeding.protocolEnvironment(profileId)
            val switch = io.github.gamesbyian.chunks.seeding.RemoteSeeding.EnforcementSwitch(targetContext)
            try {
                rule.onNodeWithTag(ChunksSemantics.FOOTER_OPTIONS).performClick()
                typeInto("Search options", "")
                clickOnce(OptionsCategory.SEEDING.tag, "Seeding options category")
                val seedingRules = hasText("Seeding rules…") and androidx.compose.ui.test.hasClickAction()
                waitFor("Seeding rules entry") { runCatching { scrollToNode(seedingRules); true }.getOrDefault(false) }
                rule.onNode(seedingRules).performSemanticsAction(SemanticsActions.OnClick)
                val reviewDefaults = hasText("Review defaults", substring = true)
                waitFor("Seeding rules screen") { runCatching { scrollToNode(reviewDefaults); true }.getOrDefault(false) }
                rule.onNode(reviewDefaults).performSemanticsAction(SemanticsActions.OnClick)
                if (visible("Find client defaults")) typeInto("Find client defaults", profileLabel)
                waitFor("this client's default") { runCatching { scrollToNode(hasText("Change default")); true }.getOrDefault(false) }
                assertEquals("only this client's default is shown", 1,
                    rule.onAllNodesWithText("Change default").fetchSemanticsNodes().size)
                rule.onNodeWithText("Change default").performSemanticsAction(SemanticsActions.OnClick)
                typeInto("Upload limit per transfer (blank: none), e.g. 24 KiB/s", "128 kB/s")
                scrollToNode(hasText("Save default"))
                rule.onNodeWithText("Save default").performSemanticsAction(SemanticsActions.OnClick)
                waitFor("default saved") { visible("Saved.") }
                assertEquals(false, switch.enabled(seedingEnvironment))
                clickOnce(ChunksSemantics.SEEDING_REMOTE_ENFORCEMENT, "Apply while Chunks is open")
                waitFor("switch saved on") { switch.enabled(seedingEnvironment) }
                stage("seeding-switch-on-via-ui")
                // The app's 30 s Smart Seeding loop is a LaunchedEffect delay, which under this
                // (v2) Compose rule runs on the virtual main clock: advance it explicitly, one
                // tick at a time, and let each tick's real client IO finish before the next.
                fun oneTick() {
                    rule.mainClock.advanceTimeBy(31_000)
                    rule.waitForIdle()
                    Thread.sleep(2_000)
                }
                val assignments = io.github.gamesbyian.chunks.seeding.PreferencesAssignmentStore(targetContext, seedingEnvironment)
                // The first tick records activation: transfers present then stay unmanaged.
                for (attempt in 0 until 10) { if (assignments.epoch() != null) break; oneTick() }
                assertTrue("the activation tick ran", assignments.epoch() != null)
                stage("seeding-activation-recorded")
                val capped = fixture("seeding-cap")
                assertTrue(runBlocking {
                    witness.add(ClientAddRequest(ClientAddSource.TorrentFile(capped.torrent), null, startNow = false))
                } is ClientOperationOutcome.Verified)
                fun cap() = runBlocking {
                    runCatching {
                        io.github.gamesbyian.chunks.rpc.RemoteTorrentClients.create(kind, credentials, daemon)
                            .uploadCapBytesPerSecond(capped.infoHashV1)
                    }.getOrNull()
                }
                for (attempt in 0 until 10) { if (cap() == 128_000L) break; oneTick() }
                assertEquals("the client's own per-transfer cap set by the rule", 128_000L, cap())
                stage("seeding-cap-applied-and-read-back")
                runBlocking { witness.remove(capped.infoHashV1, deleteData = false) }
            } finally {
                // Leave the disposable profile's opt-in off for any later run.
                switch.set(seedingEnvironment, false)
            }

        }
        val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext).list()
        assertEquals("The verified login was saved once", 1,
            profiles.count { it.credentials.endpoint == url && it.backend == kind })
        stage("profile-saved")
    }

    // ---- #2026 retained typed-Stop receipt across process death ----------
    // Phase 1 and phase 2 run as separate instrumentations from
    // tools/installed_protocol_client.sh; the first kills its own app process
    // while a real, daemon-accepted Stop reply is withheld by the relay.
    private val receiptJournal get() = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("chunks_protocol_receipts_v1", android.content.Context.MODE_PRIVATE)
    private fun retainedStopEntry(hash: String): JSONObject? = retainedEntry(hash, "STOP")
    private fun retainedEntry(hash: String, kind: String): JSONObject? {
        val entries = org.json.JSONArray(receiptJournal.getString("entries", "[]") ?: "[]")
        return (0 until entries.length()).map { entries.getJSONObject(it) }
            .singleOrNull { it.optString("h").equals(hash, ignoreCase = true) && it.optString("k") == kind }
    }
    private val removeWitnessFile get() =
        File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "chunks-remove-witness.json")
    // Instrumentation runs as the app UID; app data survives the kill (cleared only before phase 1).
    private val stopWitnessFile get() =
        File(InstrumentationRegistry.getInstrumentation().targetContext.noBackupFilesDir, "chunks-stop-witness.json")

    /**
     * Observe the same durable backend/endpoint predicate once per poll. The prior red
     * timed out after Connect but before any Remove. An empty list alone cannot tell us
     * whether remembering is disabled, the encrypted roster is missing, or it is unreadable.
     * Keep the last completed list observation and separately sampled failure-time flags.
     */
    private fun waitForDurableExactClientProfile(
        kind: RemoteBackendKind, appUrl: String, journey: DurableProfileWaitWitness.Journey
    ) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val profiles = RememberedRemoteProtocolProfiles(context)
        var last: DurableProfileWaitWitness.Counts? = null
        try {
            rule.waitUntil(60_000) {
                last = null
                val rows = profiles.list()
                val matchingBackend = rows.filter { it.backend == kind }
                val exact = matchingBackend.count { it.credentials.endpoint == appUrl }
                last = DurableProfileWaitWitness.Counts(rows.size, matchingBackend.size, exact)
                exact > 0
            }
            // Calibrate the same observer on a genuine successful durable wait, without
            // requiring a later UI publication to have completed at this poll boundary.
            runCatching { stage(TypedConnectStageWitness.receipt(typedConnectBaseline)) }
        } catch (failure: Throwable) {
            // No additional list/decrypt, Compose lookup, network read or action.
            // Sample only policy and key presence, never the encrypted value itself.
            val diagnostic = runCatching {
                val remembering = runCatching { RememberedRemoteLogin(context).rememberingEnabled() }.getOrNull()
                val rosterPresent = runCatching {
                    context.getSharedPreferences(RememberedRemoteProtocolProfiles.PREFS,
                        android.content.Context.MODE_PRIVATE).contains("roster")
                }.getOrNull()
                val profile = DurableProfileWaitWitness.receipt(journey, last, remembering, rosterPresent)
                // No extra semantics lookup, connect, credential read or persistence operation.
                val owner = TypedConnectStageWitness.receipt(typedConnectBaseline)
                android.util.Log.i(journey.logTag, profile)
                android.util.Log.i(journey.logTag, owner)
                "$profile\n$owner"
            }.getOrNull()
            if (failure is androidx.compose.ui.test.ComposeTimeoutException) {
                // Preserve the original timeout as cause; do not make a fresh UI lookup
                // which could mask it, or report a later snapshot as the failed poll.
                throw AssertionError("Timed out: durable exact-client profile" +
                    (diagnostic?.let { "\n$it" } ?: ""), failure)
            }
            diagnostic?.let { runCatching { failure.addSuppressed(AssertionError(it)) } }
            throw failure
        }
    }

    @Test fun typedStopAckHeldThenKillTheAppProcess() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_stop_death") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        assumeTrue("The relay faults only Transmission's typed Stop", kind == RemoteBackendKind.TRANSMISSION)
        val appUrl = decoded("chunks_protocol_app_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val pass = decoded("chunks_protocol_pass_b64")
        val credentials = RemoteCredentials(decoded("chunks_protocol_url_b64"), user, pass)
        suspend fun independentRead(hash: String) = RemoteTorrentClients.create(kind, credentials, null).torrent(hash)
        val relay = InstalledAddResponseFault(appUrl)

        val preload = fixture("stop-death")
        val name = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(preload.torrent).name
        val hash = preload.infoHashV1
        val added = runBlocking {
            ClientOperations(RemoteTorrentClients.create(kind, credentials, null), 40, 500)
                .add(ClientAddRequest(ClientAddSource.TorrentFile(preload.torrent), null, startNow = true))
        }
        assertTrue("Fixture preload: $added", added is ClientOperationOutcome.Verified)
        assertTrue("Fixture is started before the Stop",
            runBlocking { independentRead(hash) }?.runState != ClientRunState.STOPPED)
        stopWitnessFile.writeText(JSONObject().put("hash", hash).put("name", name).toString())
        stage("stop-death-fixture-started")

        ActivityScenario.launch(MainActivity::class.java).use {
            connect(kind, appUrl, user, pass)
            waitForDurableExactClientProfile(kind, appUrl, DurableProfileWaitWitness.Journey.STOP)
            waitFor("fixture row in canonical Transfers", 90_000) {
                runCatching { scrollToNode(hasText(name, substring = true)); true }.getOrDefault(false) && visible(name)
            }
            val details = hasContentDescription("Details for $name", substring = true)
            waitFor("Details control") { runCatching { scrollToNode(details); true }.getOrDefault(false) }
            rule.onAllNodes(details).onFirst().performClick()
            waitFor("Stop offered for the started fixture", 60_000) {
                rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Stop"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            relay.arm("hold-stop")
            clickOnce(ChunksSemantics.PROTOCOL_START_STOP, "Stop", 60_000)
            stage("stop-dispatched-once")
            // Kill well inside the app's 15 s read timeout: the journal must
            // already hold the possible write before any reply could arrive.
            rule.waitUntil(10_000) { relay.hasWithheldReply() }
            // Transmission acknowledges torrent-stop before the status flips;
            // read independently (direct port) until it settles, bounded.
            waitFor("daemon reports the executed Stop", 10_000) {
                runBlocking { independentRead(hash) }?.runState == ClientRunState.STOPPED
            }
            stage("stop-executed-by-daemon-reply-withheld")
            val entry = requireNotNull(retainedStopEntry(hash)) { "No durable Stop receipt before the kill" }
            assertTrue("Durable possible write, credential-free: $entry",
                entry.optString("s") in setOf("POSSIBLE_WRITE", "UNKNOWN") && !entry.toString().contains(pass))
            stage("stop-durable-possible-write-before-kill")
            android.util.Log.i("ChunksStopDeath", "process-death-stop-awaits-ack")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    @Test fun freshProcessKeepsStopUnknownUntilReadOnlyCheck() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_stop_death") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        assumeTrue("The relay faults only Transmission's typed Stop", kind == RemoteBackendKind.TRANSMISSION)
        val appUrl = decoded("chunks_protocol_app_url_b64")
        val credentials = RemoteCredentials(decoded("chunks_protocol_url_b64"),
            decoded("chunks_protocol_user_b64"), decoded("chunks_protocol_pass_b64"))
        val direct = ClientOperations(RemoteTorrentClients.create(kind, credentials, null), 40, 500)
        val relay = InstalledAddResponseFault(appUrl)
        val saved = JSONObject(stopWitnessFile.readText())
        val hash = saved.getString("hash")
        val name = saved.getString("name")
        val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
        val profileId = profiles.list().single { it.backend == kind && it.credentials.endpoint == appUrl }.id

        relay.requireOneStopAndNoReplay()
        assertTrue("The retained receipt survived process death",
            retainedStopEntry(hash)?.optString("s") in setOf("POSSIBLE_WRITE", "UNKNOWN"))
        stage("stop-receipt-survived-process-death")

        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitForIdle()
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS), scrollToTarget = false)
            // A remembered typed profile is offered on its own saved card after
            // relaunch; viewing it reconnects that exact profile.
            val viewExactProfile = hasTestTag("protocol-profile-view-$profileId") and isEnabled()
            waitFor("exact remembered typed profile is offered", 90_000) {
                runCatching { scrollToNode(hasTestTag("protocol-profile-view-$profileId")); true }
                    .getOrDefault(false) && rule.onAllNodes(viewExactProfile).fetchSemanticsNodes().isNotEmpty()
            }
            LazyComposeActions.activateOnce(rule, viewExactProfile)
            stage("stop-death-reconnected-exact-profile")
            waitFor("fixture row after relaunch", 90_000) {
                runCatching { scrollToNode(hasText(name, substring = true)); true }.getOrDefault(false) && visible(name)
            }
            val details = hasContentDescription("Details for $name", substring = true)
            waitFor("Details control") { runCatching { scrollToNode(details); true }.getOrDefault(false) }
            rule.onAllNodes(details).onFirst().performClick()

            waitFor("retained UNKNOWN Stop is shown", 60_000) {
                visible("Its result is unknown") && visible("Commands are paused until a read-only check.")
            }
            assertEquals("UNKNOWN", retainedStopEntry(hash)?.optString("s"))
            scrollToNode(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP))
            rule.onNode(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP), useUnmergedTree = true).assertIsNotEnabled()
            relay.requireOneStopAndNoReplay()
            stage("stop-unknown-retained-writes-blocked-no-replay")

            val check = hasText("Check this transfer without changing it")
            waitFor("read-only Check offered") {
                runCatching { scrollToNode(check); rule.onNode(check).assertIsEnabled(); true }.getOrDefault(false)
            }
            LazyComposeActions.activateOnce(rule, check)
            waitFor("read-only Check reconciles the exact receipt", 60_000) {
                visible("read-only check found the transfer still registered")
            }
            assertNull("Only this exact receipt is released", retainedStopEntry(hash))
            relay.requireOneStopAndNoReplay()
            assertEquals("Still stopped after the read-only Check; nothing replayed",
                ClientRunState.STOPPED, runBlocking { direct.client.torrent(hash) }?.runState)
            waitFor("write controls return after reconciliation") {
                runCatching {
                    scrollToNode(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP))
                    rule.onNode(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP), useUnmergedTree = true)
                        .assertIsEnabled(); true
                }.getOrDefault(false)
            }
            stage("stop-read-only-check-released-exact-receipt")
        }
        // Disposable fixture cleanup through the DIRECT daemon port, never the relay.
        // Job-only removal (keep files on the disposable daemon), then confirm
        // absence with an independent read; payload deletion is not claimed here.
        val removed = runBlocking { direct.remove(hash, deleteData = false) }
        assertNull("Disposable fixture job removed ($removed)", runBlocking { direct.client.torrent(hash) })
        stopWitnessFile.delete()
    }

    // ---- #2026 retained typed-Remove receipt for a job that is gone --------
    @Test fun typedRemoveAckHeldThenKillTheAppProcess() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_remove_death") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        assumeTrue("The relay faults only Transmission's typed Remove", kind == RemoteBackendKind.TRANSMISSION)
        val appUrl = decoded("chunks_protocol_app_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val pass = decoded("chunks_protocol_pass_b64")
        val credentials = RemoteCredentials(decoded("chunks_protocol_url_b64"), user, pass)
        suspend fun independentRead(hash: String) = RemoteTorrentClients.create(kind, credentials, null).torrent(hash)
        val relay = InstalledAddResponseFault(appUrl)

        val preload = fixture("remove-death")
        val name = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(preload.torrent).name
        val hash = preload.infoHashV1
        val added = runBlocking {
            ClientOperations(RemoteTorrentClients.create(kind, credentials, null), 40, 500)
                .add(ClientAddRequest(ClientAddSource.TorrentFile(preload.torrent), null, startNow = false))
        }
        assertTrue("Fixture preload: $added", added is ClientOperationOutcome.Verified)
        removeWitnessFile.writeText(JSONObject().put("hash", hash).put("name", name).toString())
        stage("remove-death-fixture-stopped")

        ActivityScenario.launch(MainActivity::class.java).use {
            connect(kind, appUrl, user, pass)
            waitForDurableExactClientProfile(kind, appUrl, DurableProfileWaitWitness.Journey.REMOVE)
            waitFor("fixture row in canonical Transfers", 90_000) {
                runCatching { scrollToNode(hasText(name, substring = true)); true }.getOrDefault(false) && visible(name)
            }
            val details = hasContentDescription("Details for $name", substring = true)
            waitFor("Details control") { runCatching { scrollToNode(details); true }.getOrDefault(false) }
            rule.onAllNodes(details).onFirst().performClick()
            clickOnce(ChunksSemantics.TRANSFER_REMOVE, "Remove", 60_000)
            relay.arm("hold-remove")
            clickOnce(ChunksSemantics.TRANSFER_REMOVE_KEEP, "Remove transfer")
            stage("remove-dispatched-once")
            rule.waitUntil(10_000) { relay.hasWithheldReply() }
            waitFor("daemon no longer lists the removed job", 10_000) {
                runBlocking { independentRead(hash) } == null
            }
            stage("remove-executed-by-daemon-reply-withheld")
            val entry = requireNotNull(retainedEntry(hash, "REMOVE")) { "No durable Remove receipt before the kill" }
            assertTrue("Durable possible write, credential-free: $entry",
                entry.optString("s") in setOf("POSSIBLE_WRITE", "UNKNOWN") && !entry.toString().contains(pass))
            stage("remove-durable-possible-write-before-kill")
            android.util.Log.i("ChunksRemoveDeath", "process-death-remove-awaits-ack")
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    @Test fun freshProcessReachesTheRemovedJobsReceiptFromTransfers() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_remove_death") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        assumeTrue("The relay faults only Transmission's typed Remove", kind == RemoteBackendKind.TRANSMISSION)
        val appUrl = decoded("chunks_protocol_app_url_b64")
        val credentials = RemoteCredentials(decoded("chunks_protocol_url_b64"),
            decoded("chunks_protocol_user_b64"), decoded("chunks_protocol_pass_b64"))
        val direct = ClientOperations(RemoteTorrentClients.create(kind, credentials, null), 40, 500)
        val relay = InstalledAddResponseFault(appUrl)
        val saved = JSONObject(removeWitnessFile.readText())
        val hash = saved.getString("hash")
        val name = saved.getString("name")
        val profileId = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
            .list().single { it.backend == kind && it.credentials.endpoint == appUrl }.id

        relay.requireOneRemoveAndNoReplay()
        assertNull("The job is really gone from the daemon", runBlocking { direct.client.torrent(hash) })
        assertTrue("The retained Remove receipt survived process death",
            retainedEntry(hash, "REMOVE")?.optString("s") in setOf("POSSIBLE_WRITE", "UNKNOWN"))
        stage("remove-receipt-survived-process-death")

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            rule.waitForIdle()
            LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS), scrollToTarget = false)
            val viewExactProfile = hasTestTag("protocol-profile-view-$profileId") and isEnabled()
            waitFor("exact remembered typed profile is offered", 90_000) {
                runCatching { scrollToNode(hasTestTag("protocol-profile-view-$profileId")); true }
                    .getOrDefault(false) && rule.onAllNodes(viewExactProfile).fetchSemanticsNodes().isNotEmpty()
            }
            LazyComposeActions.activateOnce(rule, viewExactProfile)
            val card = hasTestTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPTS)
            try {
                waitFor("Transfers offers the removed job's receipt", 90_000) {
                    runCatching { scrollToNode(card); true }.getOrDefault(false)
                }
            } catch (failure: AssertionError) {
                var focused = "unavailable"
                runCatching { scenario.onActivity { focused = it.hasWindowFocus().toString() } }
                fun seen(matcher: androidx.compose.ui.test.SemanticsMatcher) = runCatching {
                    rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty().toString()
                }.getOrDefault("unavailable")
                val receipt = runCatching { retainedEntry(hash, "REMOVE")?.optString("s") }.getOrNull()
                val state = when (receipt) {
                    "POSSIBLE_WRITE", "UNKNOWN" -> receipt
                    null -> "unavailable"
                    else -> "unexpected"
                }
                stage("remove-card-not-observed focused=$focused transfersSearch=${seen(hasTestTag(ChunksSemantics.TRANSFERS_SEARCH))} " +
                    "exactProfileAction=${seen(viewExactProfile)} receiptCard=${seen(card)} retainedState=$state")
                throw failure
            }
            assertTrue("The removed job has no row to open", !visible(name))
            assertTrue(visible("Remove: the previous request may have reached this client"))
            assertEquals("UNKNOWN", retainedEntry(hash, "REMOVE")?.optString("s"))
            relay.requireOneRemoveAndNoReplay()
            stage("remove-unknown-reachable-without-a-row-no-replay")

            val check = hasTestTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_CHECK + "." + hash)
            waitFor("read-only Check offered") { runCatching { scrollToNode(check); true }.getOrDefault(false) }
            LazyComposeActions.activateOnce(rule, check)
            val result = hasTestTag(ChunksSemantics.PROTOCOL_ABSENT_RECEIPT_RESULT + "." + hash)
            waitFor("read-only Check reconciles the exact receipt", 60_000) {
                runCatching { scrollToNode(result); true }.getOrDefault(false) &&
                    visible("read-only check found the transfer not registered")
            }
            assertNull("Only this exact receipt is released", retainedEntry(hash, "REMOVE"))
            relay.requireOneRemoveAndNoReplay()
            assertNull("Still absent; nothing was re-added", runBlocking { direct.client.torrent(hash) })
            stage("remove-read-only-check-released-exact-receipt")
        }
        removeWitnessFile.delete()
    }

    private fun faultSubmitUiFacts(profileId: String): String {
        val submit = hasTestTag(ChunksSemantics.ADD_SUBMIT)
        fun count(matcher: SemanticsMatcher) =
            rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size.coerceAtMost(9)
        val exactTarget = hasTestTag("chunks.add.target.protocol.$profileId")
        val receipt = when {
            addJourney.hasReceiptState("Adding") -> "adding"
            addJourney.hasReceiptState("Add unverified") -> "unverified"
            addJourney.hasReceiptState("Present, origin unverified") -> "present_unattributed"
            addJourney.hasReceiptState("Not added") -> "not_added"
            addJourney.hasReceiptState("Verified") -> "verified"
            else -> "unobserved"
        }
        return "submit=${count(submit)} enabled=${count(submit and isEnabled())} " +
            "source=${count(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD))} " +
            "exactTarget=${count(exactTarget)} exactSelected=${count(exactTarget and isSelected())} " +
            "receipt=$receipt"
    }

    @Test fun installedAddAfterTheDaemonResponseIsWithheld() {
        assumeTrue("Disposable runner daemon only", args.getString("chunks_protocol_disposable") == "authorized")
        val kind = RemoteBackendKind.valueOf(decoded("chunks_protocol_kind_b64"))
        val appUrl = decoded("chunks_protocol_app_url_b64")
        val user = decoded("chunks_protocol_user_b64")
        val pass = decoded("chunks_protocol_pass_b64")
        val credentials = RemoteCredentials(decoded("chunks_protocol_url_b64"),
            if (kind == RemoteBackendKind.DELUGE) "" else user, pass)
        val daemon = if (kind == RemoteBackendKind.DELUGE) runBlocking {
            DelugeReadOnlyRpc(credentials, "unselected").registeredDaemonIds().single()
        } else null
        suspend fun independentRead(hash: String) = RemoteTorrentClients.create(kind, credentials, daemon).torrent(hash)
        val witness = ClientOperations(RemoteTorrentClients.create(kind, credentials, daemon), 40, 500)
        val responseFault = InstalledAddResponseFault(appUrl)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            connect(kind, appUrl, user, pass)
            val profiles = RememberedRemoteProtocolProfiles(InstrumentationRegistry.getInstrumentation().targetContext)
            waitForDurableExactClientProfile(kind, appUrl, DurableProfileWaitWitness.Journey.ADD_FAULT)
            val profileId = profiles.list().single { it.backend == kind && it.credentials.endpoint == appUrl }.id

            // The roster commit can finish before the connection owner publishes its UI route.
            val exactEnvironment = hasTestTag(ChunksSemantics.TRANSFERS_ENVIRONMENT_TOGGLES + ".$profileId")
            waitFor("the exact connected client is visible in Transfers") {
                runCatching { scrollToNode(exactEnvironment) }.isSuccess &&
                    rule.onAllNodes(exactEnvironment).fetchSemanticsNodes().size == 1
            }
            addJourney.activate(ChunksSemantics.FOOTER_ADD)
            clickOnce("chunks.add.target.protocol.$profileId", "Add target chip")
            for (fault in listOf("drop", "timeout")) {
                val pending = fixture(fault)
                val pendingHash = pending.infoHashV1
                assertNull("The exact fixture must be absent before its Add", runBlocking { independentRead(pendingHash) })
                typeInto(UniversalAddSourceText.FIELD_LABEL, requireNotNull(pending.magnet))
                ensureStartWhenAddedOff()
                responseFault.arm(fault)
                try {
                    addJourney.submit()
                } catch (failure: AssertionError) {
                    val facts = runCatching { faultSubmitUiFacts(profileId) }.getOrDefault("ui=unavailable")
                    stage("add-fault-$fault-submit-failed $facts")
                    throw failure
                }
                stage("add-fault-$fault-dispatched-once")

                var observedState = "unavailable"
                try {
                    waitFor("exact real daemon job while the response is withheld") {
                        val state = try {
                            runBlocking { independentRead(pendingHash) }?.runState
                        } catch (_: io.github.gamesbyian.chunks.rpc.QBittorrentClient.RegistrationAppeared) {
                            // The one Add crossed the two reads. Only a fresh exact stopped row can pass.
                            observedState = "registration-changing"
                            return@waitFor false
                        }
                        observedState = state?.name ?: "absent"
                        state == ClientRunState.STOPPED
                    }
                } catch (failure: AssertionError) {
                    val counters = runCatching { responseFault.addDiagnostic() }.getOrDefault("relay=unavailable")
                    stage("add-fault-$fault-stopped-job-not-observed daemonState=$observedState $counters")
                    throw failure
                }
                addJourney.activate(ChunksSemantics.FOOTER_TRANSFERS)
                addJourney.awaitTransferReceipt("Adding", "Add unverified", "Present, origin unverified")
                scenario.recreate()
                addJourney.awaitTransferReceipt("Adding", "Add unverified", "Present, origin unverified")
                addJourney.activate(ChunksSemantics.TRANSFERS_ADD_REVIEW + ".$profileId")
                waitFor("existing transfer confirmed, original registration unverified") {
                    addJourney.hasReceiptState("Present, origin unverified")
                }
                assertTrue("An exact match cannot establish who registered the job", !receiptVerified())
                addJourney.requireSubmitBlocked()
                addJourney.viewExactTransfer(profileId, pendingHash)
                addJourney.awaitTransferReceipt("Present, origin unverified")

                responseFault.requireOneWriteAndNoStart()
                assertEquals("Independent readback still finds the job stopped", ClientRunState.STOPPED,
                    runBlocking { independentRead(pendingHash) }?.runState)
                stage("add-fault-$fault-one-write-present-origin-unverified")
                addJourney.activate(ChunksSemantics.TRANSFERS_ADD_REVIEW + ".$profileId")
                addJourney.activate(ChunksSemantics.ADD_ANOTHER)
                runBlocking { witness.remove(pendingHash, deleteData = false) }
            }
            if (kind == RemoteBackendKind.TRANSMISSION) {
                val delayed = fixture("delayed-ack")
                val delayedHash = delayed.infoHashV1
                assertNull(runBlocking { independentRead(delayedHash) })
                typeInto(UniversalAddSourceText.FIELD_LABEL, requireNotNull(delayed.magnet))
                ensureStartWhenAddedOff()
                responseFault.arm("delay")
                addJourney.submit()
                waitFor("daemon accepted the delayed request", 8_000) { responseFault.hasWithheldReply() }
                assertEquals(ClientRunState.STOPPED, runBlocking { independentRead(delayedHash) }?.runState)
                addJourney.activate(ChunksSemantics.FOOTER_TRANSFERS)
                addJourney.awaitTransferReceipt("Adding")
                assertTrue("Exact inventory alone cannot settle an Add with a reply outstanding", !receiptVerified())
                responseFault.releaseDelayedResponse()
                scenario.recreate()
                addJourney.awaitTransferReceipt("Adding", "Verified")
                addJourney.backToAdd()
                addJourney.awaitAddReceipt("Verified")
                addJourney.viewExactTransfer(profileId, delayedHash)
                responseFault.requireOneWriteAndNoStart()
                stage("add-delayed-valid-ack-then-exact-verified-readback")
                addJourney.backToAdd()
                addJourney.activate(ChunksSemantics.ADD_ANOTHER)
                runBlocking { witness.remove(delayedHash, deleteData = false) }

                val original = runBlocking { requireNotNull(witness.session(refresh = true).defaultDownloadDirectory) }
                val changed = decoded("chunks_protocol_custom_folder_b64")
                assertTrue("The disposable folder for the policy change must differ",
                    !ClientHashes.sameDirectory(original, changed))
                val pending = fixture("changed-default")
                typeInto(UniversalAddSourceText.FIELD_LABEL, requireNotNull(pending.magnet))
                ensureStartWhenAddedOff()
                val reviewedDefault = hasTestTag(ChunksSemantics.ADD_REMOTE_SAVE_TO) and hasText("$original (default)")
                waitFor("the original default is still the reviewed Save to folder") {
                    runCatching { scrollToNode(reviewedDefault) }.isSuccess &&
                        rule.onAllNodes(reviewedDefault).fetchSemanticsNodes().size == 1
                }
                assertNull(runBlocking { independentRead(pending.infoHashV1) })
                try {
                    runBlocking { setDisposableTransmissionDefault(credentials, changed) }
                    assertTrue(ClientHashes.sameDirectory(changed,
                        runBlocking { witness.session(refresh = true).defaultDownloadDirectory }))
                    responseFault.arm("drop")
                    addJourney.submit()
                    addJourney.awaitAddReceipt("Not added")
                    assertTrue(visible("The reviewed default folder could not be confirmed"))
                    responseFault.requireNoWrite()
                    assertNull("The exact job must still be absent", runBlocking { independentRead(pending.infoHashV1) })
                    stage("changed-default-refused-without-write")
                } finally {
                    runBlocking { setDisposableTransmissionDefault(credentials, original) }
                }
            }
        }
    }

    private suspend fun setDisposableTransmissionDefault(credentials: RemoteCredentials, directory: String) {
        require(credentials.endpoint == "http://127.0.0.1:19091/transmission/rpc")
        val endpoint = URI(credentials.endpoint)
        val authorization = "Basic " + Base64.encodeToString(
            "${credentials.username}:${credentials.password}".toByteArray(), Base64.NO_WRAP)
        val wire = TransmissionReadOnlyRpc.HttpWire
        val probe = wire.exchange(TransmissionReadOnlyRpc.Request(endpoint,
            """{"method":"session-get"}""".toByteArray(), authorization, null))
        val token = when (probe.status) {
            409 -> probe.header("X-Transmission-Session-Id").single()
            200 -> null
            else -> error("Disposable Transmission session validation failed")
        }
        val update = JSONObject().put("method", "session-set")
            .put("arguments", JSONObject().put("download-dir", directory)).toString().toByteArray()
        val reply = wire.exchange(TransmissionReadOnlyRpc.Request(endpoint, update, authorization, token))
        assertEquals(200, reply.status)
        assertEquals("success", JSONObject(reply.body).getString("result"))
    }
}
