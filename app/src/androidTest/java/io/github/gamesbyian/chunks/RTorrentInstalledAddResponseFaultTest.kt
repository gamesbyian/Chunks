package io.github.gamesbyian.chunks

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.util.Log
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.SessionEraseOutcome
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RTorrentInstalledAddResponseFaultTest {
    @get:Rule val rule = createEmptyComposeRule()

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val appUrl = "http://127.0.0.1:18190/RPC2"
    private val credentials = RemoteCredentials("http://127.0.0.1:18090/RPC2", "chunks", "chunkspass")
    private val witness = RTorrentRemote(credentials)
    private val faultRelay = InstalledAddResponseFault(appUrl)
    private val journey get() = InstalledUniversalAddJourney(rule)

    private fun requireDisposableRunner() {
        assumeTrue("The loopback rTorrent runner must opt in",
            InstrumentationRegistry.getArguments().getString("chunks_rtorrent_add_fault") == "authorized")
        if (Build.VERSION.SDK_INT >= 33)
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun stage(name: String) = instrumentation.sendStatus(0, Bundle().apply { putString("chunks_stage", name) })

    private fun enter(field: String, text: String) = LazyComposeActions.replaceText(rule, hasText(field), text)

    private fun connect() {
        journey.activate(ChunksSemantics.FOOTER_CONNECTIONS)
        rule.openConnectionFormIfNeeded(allowConnected = false)
        rule.openConnectionFormIfNeeded()
        enter("Seedbox hostname, ruTorrent URL or RPC address", appUrl)
        enter("Username, if required", credentials.username)
        enter("Password", credentials.password)
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_CONNECT), useUnmergedTree = true)
        rule.waitUntil(90_000) {
            rule.onAllNodes(hasText("Continue to Connections")).fetchSemanticsNodes().size == 1
        }
        rule.onNodeWithText("Continue to Connections").performClick()
    }

    private fun fixture(name: String): TorrentMetainfoBuilder.Result {
        val payload = ByteArray(24 * 1024)
        return TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            listOf(TorrentMetainfoBuilder.Entry(listOf(name), payload.size.toLong()) { payload.inputStream() }),
            trackerTiers = listOf(listOf("http://127.0.0.1:1/announce")), pieceLength = 16 * 1024))
    }

    private fun document(name: String, bytes: ByteArray): Uri {
        val tree = FixtureDocumentsProvider.treeUri(context)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val document = requireNotNull(DocumentsContract.createDocument(
            context.contentResolver, root, "application/x-bittorrent", "$name.torrent"))
        requireNotNull(context.contentResolver.openOutputStream(document, "wt")).use { it.write(bytes) }
        return document
    }

    private fun launchMain(): MainActivity = instrumentation.startActivitySync(
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    ) as MainActivity

    private fun openForStoppedAdd(activity: MainActivity, document: Uri, expectedHash: String): Intent? {
        // Establish the real authenticated destination before Android intake.
        // This avoids racing a post-Connect route transition with the new share,
        // and exercises the ordinary source-first form without a Local detour.
        journey.activate(ChunksSemantics.FOOTER_ADD)
        val remoteTarget = hasTestTag(ChunksSemantics.ADD_TARGET_REMOTE)
        rule.waitUntil(30_000) {
            rule.onAllNodes(remoteTarget).fetchSemanticsNodes().size == 1
        }
        val selectedRemote = remoteTarget and isSelected()
        if (rule.onAllNodes(selectedRemote).fetchSemanticsNodes().isEmpty())
            journey.activate(ChunksSemantics.ADD_TARGET_REMOTE)
        rule.waitUntil(30_000) {
            rule.onAllNodes(selectedRemote).fetchSemanticsNodes().size == 1
        }
        stage("add-fault-authenticated-target-ready")
        // Validate the disposable provider and exact metainfo independently
        // before the genuine Open With intent. No torrent Add is authorized.
        assertEquals(expectedHash, kotlinx.coroutines.runBlocking { SharedTorrentDocument.read(context.contentResolver, document) }.preview.infoHashV1)
        var originalIntent: Intent? = null
        instrumentation.runOnMainSync {
            originalIntent = activity.intent
            activity.startActivity(Intent(activity, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                setDataAndType(document, "application/x-bittorrent")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            })
        }
        stage("add-fault-document-open-with-delivered")
        // The selected client is already authenticated and visible. A second
        // Open With while another draft is held must be explicitly accepted.
        // Reveal lazy rows by semantics and never confuse a prior source with
        // this document's independently parsed exact hash.
        val replace = hasText("Use new source") and hasClickAction()
        val reviewed = hasText("Infohash: $expectedHash", substring = true)
        val chosen = hasTestTag(ADD_CHOSEN_SOURCE)
        fun revealed(matcher: androidx.compose.ui.test.SemanticsMatcher): Boolean = runCatching {
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(matcher)
            rule.onAllNodes(matcher).fetchSemanticsNodes().size == 1
        }.getOrDefault(false)
        try {
            rule.waitUntil(45_000) { revealed(replace) || revealed(chosen) }
        } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
            // Privacy-safe diagnosis: never log URI, source bytes, infohash,
            // account address, free text or credentials.
            val selected = rule.onAllNodes(selectedRemote).fetchSemanticsNodes().size == 1
            val importing = rule.onAllNodes(hasText("Reading .torrent document", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
            val invalid = rule.onAllNodes(hasText("could not be verified", substring = true))
                .fetchSemanticsNodes().isNotEmpty()
            throw AssertionError("Open With did not reach exact remote review: " +
                "remoteSelected=$selected importing=$importing readRefused=$invalid " +
                "replacementVisible=${rule.onAllNodes(replace).fetchSemanticsNodes().isNotEmpty()}", failure)
        }
        if (revealed(replace)) LazyComposeActions.activateOnce(rule, replace)
        rule.waitUntil(30_000) { revealed(chosen) }
        AddFormActions.options(rule)
        rule.waitUntil(30_000) { revealed(reviewed) }
        stage("add-fault-exact-remote-source-reviewed")
        journey.chooseStopped()
        val archiveSummary = hasTestTag(ChunksSemantics.ADD_ORIGINAL_HANDLING_SUMMARY)
        rule.waitUntil(30_000) {
            runCatching {
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(archiveSummary)
                rule.onAllNodes(hasText(OriginalTorrentHandling.ARCHIVE.label, substring = true))
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        return originalIntent
    }

    private fun recreateAfterIntake(activity: MainActivity, originalIntent: Intent?): MainActivity {
        instrumentation.runOnMainSync {
            originalIntent?.let { activity.intent = it }
            activity.recreate()
        }
        // Single-task Share reentry changes the task's Intent and can strand
        // ActivityScenario's original launch monitor on its PAUSED identity.
        // Observe the actual replacement Activity from Android's lifecycle.
        var resumed: MainActivity? = null
        rule.waitUntil(30_000) {
            instrumentation.runOnMainSync {
                resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MainActivity>().singleOrNull { it !== activity }
            }
            resumed != null
        }
        return requireNotNull(resumed)
    }

    private fun requireNoArchive(hash: String) {
        assertTrue("No archive is authorized without positive provenance",
            File(context.filesDir, SourceTorrentArchive.DIRECTORY).listFiles().orEmpty()
                .none { it.name.startsWith("$hash-") })
    }

    private fun submitFailureUiFacts(): String {
        val submit = hasTestTag(ChunksSemantics.ADD_SUBMIT)
        val actions = rule.onAllNodes(submit, useUnmergedTree = true).fetchSemanticsNodes().size
        val enabledActions = rule.onAllNodes(submit and isEnabled(), useUnmergedTree = true)
            .fetchSemanticsNodes().size
        val status = hasTestTag(ChunksSemantics.ADD_REMOTE_OPERATION_STATUS)
        val receipts = rule.onAllNodes(status, useUnmergedTree = true).fetchSemanticsNodes()
        val state = receipts.singleOrNull()?.config?.let {
            val property = SemanticsProperties.StateDescription
            if (property in it) it[property] else null
        }
        val receipt = when (state) {
            "Not added" -> "known_no_write"
            "Adding" -> "adding"
            "Added, checking" -> "checking"
            "Add unverified" -> "unconfirmed"
            "Present, origin unverified" -> "present_unattributed"
            "Start unverified" -> "start_unconfirmed"
            "Verified" -> "verified"
            else -> "unobserved"
        }
        fun reasonVisible(prefix: String) = rule.onAllNodes(hasAnyAncestor(status) and hasText(prefix, substring = true),
            useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        val authorizationRefused = reasonVisible("Add could not be authorized for this exact remote client.")
        val busy = reasonVisible("Another Add to this exact remote client is still settling.")
        return "submit_nodes=$actions enabled_submit_nodes=$enabledActions receipt_nodes=${receipts.size} receipt=$receipt " +
            "authorization_refused=$authorizationRefused client_busy=$busy"
    }

    @Test fun stoppedDocumentAddRemainsUnattributedAfterTheRealServerReplyIsLost() {
        requireDisposableRunner()
        val exactScope = EnvironmentSnapshots.serverId(appUrl, credentials.username).value
        val directory = runBlocking { requireNotNull(witness.defaultDirectory()) }
        assertTrue(OriginalTorrentHandlingStore(context).setDefault(OriginalTorrentHandling.ARCHIVE))
        var activity = launchMain()
        try {
            connect()

            for (fault in listOf("drop", "timeout")) {
                val name = "chunks-rtorrent-fault-${System.nanoTime().toString(16)}.bin"
                val fixture = fixture(name)
                val hash = fixture.infoHashV1
                assertNull("The exact disposable fixture must be absent", runBlocking { witness.lookupName(hash) })
                val document = document(name, fixture.torrent)
                val originalIntent = openForStoppedAdd(activity, document, hash)
                faultRelay.arm(fault)
                journey.submit()
                // A UI submit return is not independent evidence of an RPC dispatch.
                stage("add-fault-$fault-submit-returned")

                try {
                    rule.waitUntil(45_000) {
                        runBlocking { witness.listTransfers("main").singleOrNull { it.hash.equals(hash, true) } }
                            ?.let { it.name == name && !it.started } == true
                    }
                } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    // Diagnose the failed precondition without accepting an alternate
                    // success condition or retrying the mutation. Each observation is
                    // independent; a broken relay must not suppress the direct daemon checks.
                    val relay = try { faultRelay.addDiagnostic() }
                        catch (_: Exception) { "relay=unavailable" }
                    val session = try {
                        when (runBlocking { witness.lookupName(hash) }) {
                            null -> "absent"
                            name -> "exact"
                            else -> "name_mismatch"
                        }
                    } catch (_: Exception) { "unavailable" }
                    val main = try {
                        val rows = runBlocking { witness.listTransfers("main").filter { it.hash.equals(hash, true) } }
                        when {
                            rows.isEmpty() -> "absent"
                            rows.size != 1 -> "ambiguous"
                            rows.single().name != name -> "name_mismatch"
                            rows.single().started -> "started"
                            else -> "exact_stopped"
                        }
                    } catch (_: Exception) { "unavailable" }
                    // Fixed classifications and counts only. This read must not replace the first failure.
                    val ui = try { submitFailureUiFacts() } catch (_: Exception) { "ui=unavailable" }
                    stage("add-fault-$fault-registration-timeout $relay session=$session main=$main $ui")
                    throw AssertionError("Exact stopped registration did not appear: $relay session=$session main=$main $ui", failure)
                }
                stage("add-fault-$fault-exact-stopped-registration-observed")
                val hideFromMain = fault == "timeout"
                if (hideFromMain) runBlocking { witness.call("view.set_not_visible", listOf(hash, "main")) }
                try {
                    if (hideFromMain) {
                        assertEquals("The exact session still exists", name, runBlocking { witness.lookupName(hash) })
                        assertTrue("The job is absent from main while the app checks its exact session",
                            runBlocking { witness.listTransfers("main").none { it.hash.equals(hash, true) } })
                    }
                    journey.activate(ChunksSemantics.FOOTER_TRANSFERS)
                    journey.awaitTransferReceipt("Adding", "Add unverified", "Present, origin unverified")
                    activity = recreateAfterIntake(activity, originalIntent)
                    journey.awaitTransferReceipt("Adding", "Add unverified", "Present, origin unverified")
                    journey.activate(ChunksSemantics.TRANSFERS_ADD_REVIEW + ".$exactScope")
                    journey.awaitAddReceipt("Present, origin unverified")
                    assertFalse("Exact readback cannot prove who created the registration", journey.hasReceiptState("Verified"))
                    val submit = hasTestTag(ChunksSemantics.ADD_SUBMIT)
                    // Add lives outside the scrolling form, so its absence needs no scroll.
                    rule.onNode(hasScrollToIndexAction()).assertExists()
                    rule.onNode(submit).assertDoesNotExist()
                    journey.viewExactTransfer(exactScope, hash)
                    journey.awaitTransferReceipt("Present, origin unverified")

                    faultRelay.requireOneWriteAndNoStart()
                    if (hideFromMain) {
                        // The fixture independently proved that this exact
                        // stopped job was hidden before recovery. rTorrent may
                        // later repopulate 'main' from its own view events; that
                        // is not evidence of an app write. The proxy observes
                        // every RPC Chunks actually dispatched and rejects any
                        // view-changing request, including a batched method.
                        faultRelay.requireNoViewMutations()
                        val resurfaced = runBlocking {
                            witness.listTransfers("main").singleOrNull { it.hash.equals(hash, true) }
                        }
                        if (resurfaced != null) {
                            assertEquals("Only the same session may return to main", name, resurfaced.name)
                            assertFalse("Server must not start the job during recovery", resurfaced.started)
                            assertEquals("Server must not move the job during recovery",
                                directory.trimEnd('/'), resurfaced.directory.trimEnd('/'))
                            stage("add-fault-main-resurfaced-without-app-view-mutation")
                        }
                        stage("add-fault-hidden-main-session-found-with-origin-unverified")
                    }
                } finally {
                    if (hideFromMain) runBlocking { witness.call("view.set_visible", listOf(hash, "main")) }
                }
                val observed = runBlocking { witness.listTransfers("main").single { it.hash.equals(hash, true) } }
                assertFalse("The fixture must remain stopped", observed.started)
                assertTrue("The job stayed in the exact reviewed folder",
                    directory.trimEnd('/') == observed.directory.trimEnd('/'))
                requireNoArchive(hash)
                assertArrayEquals("The original remains unchanged", fixture.torrent,
                    requireNotNull(context.contentResolver.openInputStream(document)).use { it.readBytes() })
                stage("add-fault-$fault-one-write-present-origin-unverified")
                if (!hideFromMain) {
                    val reported = runBlocking {
                        io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(witness).files(hash)
                    }.single().path
                    // Search validates identity and file count on both sides of its read.
                    // Check that stricter contract independently of the ordinary files call.
                    val direct = runBlocking {
                        io.github.gamesbyian.chunks.rpc.RTorrentClientAdapter(witness)
                            .searchFiles(hash, SelectedFileSearch.MAX_FILES_PER_TRANSFER)
                    }
                    assertTrue("Direct search must confirm the exact single file",
                        direct.singleOrNull()?.path == reported)
                    stage("selected-file-search-direct-verified")
                    val find = hasTestTag("transfers-saved-tasks")
                    LazyComposeActions.activateOnce(rule, androidx.compose.ui.test.hasTestTag("transfers-list-menu"))
                    LazyComposeActions.activateOnce(rule, find)
                    LazyComposeActions.activateOnce(rule,
                        androidx.compose.ui.test.hasContentDescription("Select $name on", substring = true))
                    LazyComposeActions.activateOnce(rule, hasText("Find files across selected transfers"))
                    LazyComposeActions.replaceText(rule, hasTestTag("selected-file-search-query"), reported)
                    LazyComposeActions.activateOnce(rule, hasText("Search selected files"))
                    // The editable query itself contains the path even on an unavailable read.
                    val resultPath = hasText(reported) and !hasSetTextAction() and
                        hasAnySibling(hasText("Copy full file path"))
                    try {
                        rule.waitUntil(60_000) {
                            rule.onAllNodes(resultPath).fetchSemanticsNodes().size == 1 &&
                                rule.onAllNodes(hasText("Copy full file path")).fetchSemanticsNodes().size == 1 &&
                                rule.onAllNodes(hasText("Open transfer details")).fetchSemanticsNodes().size == 1
                        }
                    } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                        fun shown(text: String) = rule.onAllNodes(hasText(text, substring = true))
                            .fetchSemanticsNodes().isNotEmpty()
                        val observed = runCatching {
                            "expanded=${shown("Close file search")} reading=${shown("Reading selected transfers")} " +
                                "revoked=${shown("Search stopped because")} " +
                                "coverage_gap=${shown("Some selected transfers were not fully searched")} " +
                                "summary=${shown("matches in observed file metadata")} " +
                                "pending=${shown("Torrent metadata pending")} unavailable=${shown("File list unavailable")} " +
                                "empty=${shown("No file list confirmed")} limited=${shown("Search limit reached")} " +
                                "invalid=${shown("Ambiguous or invalid file metadata")} " +
                                "exact_path=${rule.onAllNodes(resultPath).fetchSemanticsNodes().size == 1} " +
                                "open_actions=${rule.onAllNodes(hasText("Open transfer details")).fetchSemanticsNodes().size}"
                        }.getOrDefault("ui_state=unavailable")
                        throw AssertionError("Exact rTorrent metadata search result did not appear: $observed", failure)
                    }
                    assertFalse("Read-only file search must leave the stopped job stopped",
                        runBlocking { witness.listTransfers("main").single { it.hash.equals(hash, true) }.started })
                    faultRelay.requireOneWriteAndNoStart()
                    faultRelay.requireNoViewMutations()
                    LazyComposeActions.activateOnce(rule, androidx.compose.ui.test.hasTestTag("transfers-list-menu"))
                    LazyComposeActions.activateOnce(rule, find)
                    assertTrue("Leaving search disposes file results",
                        rule.onAllNodes(hasText("Open transfer details")).fetchSemanticsNodes().isEmpty())
                    stage("selected-file-search-rtorrent-exact-read-only")
                }
                journey.activate(ChunksSemantics.TRANSFERS_ADD_REVIEW + ".$exactScope")
                journey.activate(ChunksSemantics.ADD_ANOTHER)
                assertTrue(runBlocking { witness.eraseFromSession(hash, name, observed.directory) } is
                    SessionEraseOutcome.VerifiedRemoved)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private val processDeathName = "chunks-process-kill-during-write.bin"

    private val exactProfileId get() = EnvironmentSnapshots.serverId(appUrl, credentials.username).value

    private fun hasDurableExactProfile(): Boolean =
        RememberedRemoteProfileRoster(context).list().any {
            it.id == exactProfileId && it.credentials.endpoint == appUrl &&
                it.credentials.username == credentials.username
        }

    @Test fun submitThenKillTheAppProcess() {
        requireDisposableRunner()
        val fixture = fixture(processDeathName)
        val hash = fixture.infoHashV1
        assertNull("The fixture must be absent before the one Add", runBlocking { witness.lookupName(hash) })
        assertTrue(OriginalTorrentHandlingStore(context).setDefault(OriginalTorrentHandling.ARCHIVE))
        val document = document(processDeathName, fixture.torrent)
        val activity = launchMain()
        try {
            connect()
            rule.waitUntil(30_000) { hasDurableExactProfile() }
            stage("process-death-exact-profile-saved-before-add")
            openForStoppedAdd(activity, document, hash)
            faultRelay.arm("hold")
            journey.submit()
            rule.waitUntil(10_000) { faultRelay.hasWithheldReply() }
            journey.awaitAddReceipt("Adding")
            Log.i("ChunksAddFault", "process-death-real-write-awaits-ack")
            Process.killProcess(Process.myPid())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    @Test fun freshProcessDoesNotReplayTheHeldAdd() {
        requireDisposableRunner()
        val fixture = fixture(processDeathName)
        val hash = fixture.infoHashV1
        val original = File(FixtureDocumentsProvider.baseDir(context), "$processDeathName.torrent")
        assertTrue("The exact authenticated profile survived the process kill", hasDurableExactProfile())
        faultRelay.requireOneWriteAndNoStart()
        faultRelay.holdNextConnectRead()
        ActivityScenario.launch(MainActivity::class.java).use {
            rule.waitUntil(10_000) { faultRelay.connectReadIsHeld() }
            journey.activate(ChunksSemantics.FOOTER_CONNECTIONS)
            stage("process-death-connections-selected-during-read-only-reconnect")
            faultRelay.releaseConnectRead()
            val exactProfile = hasTestTag("connection-profile-$exactProfileId")
            val connectedTransfers = hasTestTag(ChunksSemantics.CONNECTION_VIEW_TRANSFERS) and
                hasAnyAncestor(exactProfile) and isEnabled()
            val selectedTransfers = hasTestTag(ChunksSemantics.FOOTER_TRANSFERS) and isSelected()
            val selectedConnections = hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS) and isSelected()
            rule.waitUntil(75_000) {
                if (rule.onAllNodes(selectedTransfers).fetchSemanticsNodes().size == 1) {
                    true
                } else {
                    // The exact profile lives in a lazy roster. Reveal only its row,
                    // and only after observing that Connections still owns navigation.
                    if (rule.onAllNodes(selectedConnections).fetchSemanticsNodes().size == 1 &&
                        rule.onAllNodes(exactProfile).fetchSemanticsNodes().isEmpty()) {
                        runCatching {
                            rule.onNode(hasScrollToIndexAction()).performScrollToNode(exactProfile)
                        }
                    }
                    rule.onAllNodes(connectedTransfers).fetchSemanticsNodes().size == 1
                }
            }
            if (rule.onAllNodes(selectedTransfers).fetchSemanticsNodes().isNotEmpty())
                stage("process-death-startup-reconnect-overrode-connections")
            rule.onNode(selectedTransfers).assertDoesNotExist()
            LazyComposeActions.activateOnce(rule, connectedTransfers)
            stage("process-death-reconnected-to-exact-profile-in-connections")
            rule.waitUntil(45_000) {
                val name = hasText(processDeathName, substring = true)
                runCatching {
                    rule.onNode(hasScrollToIndexAction()).performScrollToNode(name)
                    rule.onAllNodes(name).fetchSemanticsNodes().isNotEmpty()
                }.getOrDefault(false)
            }
            rule.onNode(hasTestTag(ChunksSemantics.TRANSFERS_ADD_RECEIPT)).assertDoesNotExist()
            faultRelay.requireOneWriteAndNoStart()
            val observed = runBlocking { witness.listTransfers("main").single { it.hash.equals(hash, true) } }
            assertEquals(processDeathName, observed.name)
            assertFalse("The stopped job remained stopped through process loss", observed.started)
            requireNoArchive(hash)
            assertArrayEquals("The original document bytes remain unchanged", fixture.torrent, original.readBytes())
            assertTrue(runBlocking { witness.eraseFromSession(hash, observed.name, observed.directory) } is
                SessionEraseOutcome.VerifiedRemoved)
            stage("process-death-no-replay-no-start-original-unchanged")
        }
    }
}
