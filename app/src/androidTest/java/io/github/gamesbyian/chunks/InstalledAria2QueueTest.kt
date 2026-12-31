package io.github.gamesbyian.chunks

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import io.github.gamesbyian.chunks.snapshots.SnapshotFilePriorities.Level
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import kotlinx.coroutines.withContext
import io.github.gamesbyian.chunks.rpc.ClientOperationWriteBoundary
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.RemoteWriteOwnerFence
import io.github.gamesbyian.chunks.rpc.Aria2Limit
import io.github.gamesbyian.chunks.rpc.Aria2TransferLimit
import io.github.gamesbyian.chunks.rpc.Aria2Rpc
import io.github.gamesbyian.chunks.rpc.TransportFailure
import io.github.gamesbyian.chunks.rpc.SettingEditOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledAria2QueueTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewsTheFullWaitingListAndMovesOnlyTheSelectedPausedTorrent() {
        try {
            exerciseInstalledClient()
        } catch (failure: io.github.gamesbyian.chunks.rpc.TransportFailure) {
            android.util.Log.i("ChunksAriaStages", "transport-" + failure.stage.name)
            throw failure
        }
    }

    private fun limitResult(outcome: SettingEditOutcome<*>) = "result-" + when (outcome) {
        is SettingEditOutcome.ChangedSinceReview -> if (outcome.observed == null) "unreadable" else "changed"
        is SettingEditOutcome.Unchanged -> "unchanged"
        is SettingEditOutcome.Pending -> "pending"
        is SettingEditOutcome.Refused -> "refused"
        is SettingEditOutcome.Uncertain -> "uncertain"
        is SettingEditOutcome.Verified -> "verified"
    }

    /** Substitute only the system picker response. Exercise the provider, decoder, UI and real Add. */
    private fun reviewSnapshotChoices(source: ByteArray, hash: String, name: String, root: android.net.Uri) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = instrumentation.targetContext.contentResolver
        val item = SnapshotManifestV1.Item(hash, name, SnapshotManifestV1.Recovery.METAINFO,
            settings = SnapshotManifestV1.Settings(filePriorities = listOf(Level.HIGH, Level.SKIP, Level.NORMAL)))
        val archive = SnapshotManifestV1.encode(SnapshotManifestV1.Manifest("chunks-android",
            "2026-11-23T00:00:00Z", SnapshotManifestV1.Source.QBITTORRENT, listOf(item)), mapOf(hash to source))
        val uri = requireNotNull(DocumentsContract.createDocument(
            resolver, root, "application/octet-stream", "selection.chunksnap"))
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? =
                if (intent.action == Intent.ACTION_OPEN_DOCUMENT)
                    Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
                else null
        }
        try {
            requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(archive) }
            instrumentation.addMonitor(monitor)
            try {
                LazyComposeActions.activateOnce(rule, hasText("Load file choices from .chunksnap") and hasClickAction())
                rule.waitUntil(15_000) {
                    rule.onAllNodes(hasText("Use saved selection only")).fetchSemanticsNodes().size == 1
                }
            } finally { instrumentation.removeMonitor(monitor) }
            rule.onNode(hasText("Files to download (3 of 3", substring = true)).assertExists()
            LazyComposeActions.activateOnce(rule, hasText("Use saved selection only") and hasClickAction())
            rule.waitUntil(10_000) {
                rule.onAllNodes(hasText("Files to download (2 of 3", substring = true)).fetchSemanticsNodes().size == 1
            }
            assertTrue(requireNotNull(resolver.openInputStream(uri)).use { it.readBytes().contentEquals(archive) })
        } finally { DocumentsContract.deleteDocument(resolver, uri) }
    }

    private fun exerciseInstalledClient() {
        fun stage(name: String) = android.util.Log.i("ChunksAriaStages", name)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksAria2Queue") == "authorized")
        val credential = Base64.decode(requireNotNull(args.getString("chunksAria2TokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val app = rule.activity.applicationContext
        val device = UiDevice.getInstance(instrumentation)
        val profiles = RememberedRemoteProtocolProfiles(app)
        val before = profiles.list().map { it.id }
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun count(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size
        fun report(): String {
            val shown = hasText("aria2 waiting queue · 4 jobs", substring = true)
            rule.waitUntil(35_000) { rule.onAllNodes(shown).fetchSemanticsNodes().size == 1 }
            return rule.onNode(shown).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        LazyComposeActions.activateOnce(rule, hasTestTag(ConnectionTool.OTHER_CLIENTS.tag) and hasClickAction())
        press("Review aria2 queue")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19097/jsonrpc")
        LazyComposeActions.replaceText(rule, hasText("RPC secret token"), credential)
        press("Read aria2 queue")
        val initial = report()
        assertTrue("1 · Other download" in initial.lines() && "4 · queue-fixture-2.bin" in initial.lines())
        assertEquals(0, count("Review move for position 1"))
        rule.waitUntil(15_000) {
            if (device.currentPackageName != app.packageName && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            device.currentPackageName == app.packageName
        }
        rule.onNodeWithText("Copy displayed aria2 queue").performScrollTo().performClick()
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == initial }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Review move for position 4")
        press("Move one position earlier")
        assertEquals(1, count("Move this torrent from position 4 to 3. All other waiting jobs keep their relative order."))
        press("Cancel queue move")
        assertEquals(initial, report())
        press("Review move for position 4")
        press("Move one position earlier")
        press("Confirm aria2 queue move")
        rule.waitUntil(35_000) { count("New aria2 queue order confirmed.") == 1 }
        press("Refresh aria2 queue")
        val after = report()
        assertTrue("1 · Other download" in after.lines())
        assertTrue("3 · queue-fixture-2.bin" in after.lines() && "4 · queue-fixture-1.bin" in after.lines())
        press("Close aria2 queue")
        assertEquals(before, profiles.list().map { it.id })

        LazyComposeActions.activateOnce(rule, hasText("Connections") and hasClickAction() and
            !hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        // Leave the form on the selected backend while the native checks run.
        // No credentials are entered and no profile exists until the explicit Connect below.
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_ADD))
        LazyComposeActions.activateOnce(rule, hasTestTag("connection-backend-aria2"))
        // Finish independent RPC edits before opening live Details.
        // Its normal adaptive inventory read retires the previous registration
        // and its sensitive reports. Do not disable refresh or hold an old row.
        stage("inventory")
        val reviewed = runBlocking {
            // Capture only the failure category before the shared setting editor converts a
            // failed fresh read into ChangedSinceReview(null). Never log the wire body.
            val observed = Aria2Rpc.Wire { endpoint, bytes ->
                try { Aria2Rpc.HttpWire.exchange(endpoint, bytes) }
                catch (failure: TransportFailure) {
                    stage("transport-" + failure.stage.name)
                    throw failure
                }
            }
            val owner = Aria2Rpc("http://127.0.0.1:19097/jsonrpc", credential, observed).inspectForLifecycle()
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { }) {
                val hash = owner.snapshot.torrents.single { it.name == "queue-fixture-0.bin" }.infoHash
                val ops = owner.operations(hash)
                val files = ops.files(hash)
                check(files.size == 3 && files.all { it.priority == ClientFilePriority.NORMAL })
                check(ops.setReviewedFilePriorities(hash, files, files.associate { it.index to ClientFilePriority.SKIP })
                    is ClientOperationOutcome.Refused)
                check(ops.setReviewedFilePriorities(hash, files, mapOf(2 to ClientFilePriority.SKIP))
                    is ClientOperationOutcome.Verified)
                check(ops.setReviewedFilePriorities(hash, files, mapOf(1 to ClientFilePriority.SKIP))
                    is ClientOperationOutcome.Refused)
                val current = ops.files(hash)
                check(ops.setReviewedFilePriorities(hash, current, mapOf(2 to ClientFilePriority.NORMAL))
                    is ClientOperationOutcome.Verified)
            }
            val editor = owner.limitEditor { true }
            val original = owner.limits()
            check(original.idle && original.queue.rows.size == 4)
            for (field in Aria2Limit.entries) {
                val target = when {
                    field == Aria2Limit.CONCURRENT -> 3L
                    field.isSwitch -> 1L - original[field]
                    field == Aria2Limit.OPEN_FILES -> 64L
                    field == Aria2Limit.SELECTOR -> 3L
                    field.choices != null -> field.range.first { it != original[field] }
                    field == Aria2Limit.MIN_SPLIT -> 3145728L
                    field.range.last >= 65537L -> 65537L
                    else -> 7L
                }
                stage("limit-" + field.name + "-apply")
                val change = editor.apply(original, field, target)
                if (change !is SettingEditOutcome.Verified) stage(limitResult(change))
                check(change is SettingEditOutcome.Verified && change.observed[field] == target)
                stage("limit-" + field.name + "-restore")
                val restore = editor.apply(change.observed, field, original[field])
                if (restore !is SettingEditOutcome.Verified) stage(limitResult(restore))
                check(restore is SettingEditOutcome.Verified && restore.observed == original)
            }
            stage("per-transfer-limits")
            val row = owner.snapshot.torrents.single { it.name == "queue-fixture-0.bin" }
            val client = owner.operations(row.infoHash).client as io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
            val first = client.transferLimits()
            val receipts = ProtocolOperationReceiptOwner()
            val key = ProtocolOperationReceiptOwner.Key("aria2-fixture", row.infoHash)
            var prior = first
            val cleanup = Aria2TransferLimit.REMOVE_SKIPPED
            check(first[cleanup] == 0L)
            withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { error("Unsafe cleanup") }) {
                check(client.changeLimit(row.infoHash, first, cleanup, 1L) is ClientOperationOutcome.Refused)
            }
            // These peer-only fixtures have no web seed addresses.
            check(first.available.none { it.webSeed })
            for (field in Aria2TransferLimit.entries.filterNot { it == cleanup || it.webSeed }) {
                val target = when (field) {
                    Aria2TransferLimit.PEERS -> 42L
                    Aria2TransferLimit.TRACKER_CONNECT, Aria2TransferLimit.TRACKER_TIMEOUT -> 7L
                    else -> 65537L
                }
                for (value in listOf(target, first[field])) {
                    val ticket = requireNotNull(receipts.begin(key, "fixture", ProtocolOperationKind.TRANSFER_LIMIT))
                    val outcome = withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary {
                        check(receipts.possibleWrite(ticket))
                    }) { client.changeLimit(row.infoHash, prior, field, value) }
                    receipts.complete(ticket, outcome)
                    check(outcome is ClientOperationOutcome.Verified && !receipts.blocksWrite(key))
                    val observed = client.transferLimits()
                    check(observed[field] == value && prior.unchangedExcept(observed, field))
                    prior = observed
                }
            }
            check(prior == first)
            owner.snapshot.torrents.associate { it.gid to it.infoHash }
        }
        assertEquals(before, profiles.list().map { it.id })

        // The review above must remain ephemeral. Only explicit Connect saves this fixture.
        stage("connect")
        LazyComposeActions.replaceText(rule, hasText("aria2 JSON-RPC URL"), "http://127.0.0.1:19097")
        LazyComposeActions.replaceText(rule, hasText("Password"), credential)
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_CONNECT))
        rule.waitUntil(45_000) {
            rule.onAllNodes(hasText("queue-fixture-2.bin", substring = true)).fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodes(hasText("queue-fixture-0.bin", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        val reopened = RememberedRemoteProtocolProfiles(app)
        val saved = reopened.list().single { it.id !in before }
        try {
            assertEquals(RemoteBackendKind.ARIA2, saved.backend)
            assertEquals("http://127.0.0.1:19097/jsonrpc", saved.credentials.endpoint)
            val profile = RemoteProtocolCombinedProfiles.saved(listOf(saved)).single()
            assertTrue(profile.operations == null)
            stage("saved")
            val receipt = runBlocking { profile.inspect() }
            assertEquals(saved.id, receipt.snapshot.environment.value)
            assertEquals((0..2).map { "queue-fixture-$it.bin" }.toSet(),
                receipt.snapshot.transfers.map { it.displayName }.toSet())
            assertTrue(receipt.snapshot.transfers.all { it.started == false })
            val rules = previewRuleSnapshot(profile, receipt, System.currentTimeMillis())
            assertTrue(profile.rulePreviewOnly && rules.applyStore == null && rules.listed == 3)
            assertTrue(rules.transfers.all { it.isPrivate == null && it.trackerUrls == listOf("https://127.0.0.1/") })
            val connected = requireNotNull(receipt.ariaRegistration)
            assertEquals(reviewed, connected.snapshot.torrents.associate { it.gid to it.infoHash })
            val hash = receipt.snapshot.transfers.single { it.displayName == "queue-fixture-1.bin" }.key.infoHash
            val row = "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${saved.id}.$hash"
            LazyComposeActions.activateOnce(rule, hasTestTag(row), 45_000)
            fun reportContains(text: String) = rule.waitUntil(45_000) {
                rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            // The daemon has metadata but reports zero totalLength until allocation.
            assertNull(connected.snapshot.torrents.single { it.infoHash == hash }.totalBytes)
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            press("Review aria2 inventory snapshot")
            reportContains("Verified aria2 inventory · ")
            assertEquals(1, rule.onAllNodes(hasText("Share inventory file")).fetchSemanticsNodes().size)
            press("Cancel inventory share")
            press("Read aria2 files")
            reportContains("0 of 131072 bytes reported · Wanted")
            press("Close file report")
            press("Read aria2 pieces")
            reportContains("Total pieces · 8")
            reportContains("Nominal piece size · 16384 bytes")
            press("Close piece report")
            // The independent daemon relay accepts exactly one unpause and one
            // pause of this GID. A separate GID must wait, then return to paused
            // while the first keeps its single fixture slot.
            DetailsActions.dashboard(rule)
            for (start in listOf(true, false)) {
                val action = if (start) "Start" else "Stop"
                val toggle = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText(action)
                LazyComposeActions.activateOnce(rule, toggle, 45_000)
                val confirmed = hasTestTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS) and
                    hasText("$action: confirmed", substring = true)
                rule.waitUntil(60_000) { rule.onAllNodes(confirmed).fetchSemanticsNodes().size == 1 }
                assertEquals(saved, reopened.list().single { it.id == saved.id })
                stage(if (start) "active" else "paused")
                val source = runBlocking { profile.inspect() }
                assertEquals(start, source.snapshot.transfers.single { it.key.infoHash == hash }.started)
                assertEquals(2, source.snapshot.transfers.count { it.key.infoHash != hash && it.started == false })
                if (start) runBlocking {
                    val active = requireNotNull(source.ariaRegistration)
                    val target = active.snapshot.torrents.single { it.name == "queue-fixture-2.bin" }
                    val ops = active.operations(target.infoHash)
                    val client = ops.client as io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient
                    val admission = client.reviewQueue()
                    assertEquals(1, admission.limit)
                    assertEquals(3, admission.position)
                    var writes = 0
                    withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
                        check(ops.queueAria2(target.infoHash, admission) is ClientOperationOutcome.Verified)
                        val afterQueue = profile.inspect()
                        val waiting = afterQueue.snapshot.transfers.single { it.key.infoHash == target.infoHash }
                        assertTrue(waiting.waitingToDownload && waiting.started == null)
                        val refreshed = requireNotNull(afterQueue.ariaRegistration).operations(target.infoHash)
                        check(refreshed.stopWaiting(target.infoHash) is ClientOperationOutcome.Verified)
                        assertEquals(2, writes)
                    }
                }
            }
            val remove = hasTestTag(ChunksSemantics.TRANSFER_REMOVE)
            val keepFiles = hasTestTag(ChunksSemantics.TRANSFER_REMOVE_KEEP)
            LazyComposeActions.activateOnce(rule, remove, 45_000)
            reportContains("This client can't delete files from here.")
            assertEquals(0, rule.onAllNodes(hasTestTag(ChunksSemantics.TRANSFER_REMOVE_DATA) and isEnabled())
                .fetchSemanticsNodes().size)
            LazyComposeActions.activateOnce(rule, hasContentDescription("Cancel removing queue-fixture-1.bin"))
            stage("cancel")
            val cancelled = runBlocking { profile.inspect() }
            assertEquals(3, cancelled.snapshot.transfers.size)
            assertEquals(false, cancelled.snapshot.transfers.single { it.key.infoHash == hash }.started)
            LazyComposeActions.activateOnce(rule, remove)
            LazyComposeActions.activateOnce(rule, keepFiles)
            stage("confirm")
            val targetKey = receipt.snapshot.transfers.single { it.key.infoHash == hash }.key
            rule.waitUntil(45_000) {
                TransferRemovals.run(targetKey)?.phase?.let { it != RemovalPhase.RUNNING } == true
            }
            val removal = requireNotNull(TransferRemovals.run(targetKey))
            if (!removal.phase.jobGone) {
                stage(when {
                    "support REMOVE" in removal.text -> "remove-capability"
                    "connection changed" in removal.text.lowercase() -> "remove-owner"
                    "earlier request" in removal.text.lowercase() -> "remove-receipt"
                    "paused" in removal.text || "queue" in removal.text -> "remove-queue"
                    "listed" in removal.text -> "remove-registration"
                    "verify the transfer" in removal.text -> "remove-preflight"
                    else -> "remove-unconfirmed"
                })
            }
            val survivors = reviewed.filterValues { it != hash }
            rule.waitUntil(60_000) {
                val current = runBlocking { profile.inspect() }
                requireNotNull(current.ariaRegistration).snapshot.torrents.associate { it.gid to it.infoHash } == survivors
            }
            rule.waitUntil(30_000) {
                ProtocolOperationReceipts.owner.receipt(ProtocolOperationReceiptOwner.Key(saved.id, hash)) == null
            }
            // Reconcile an independently retained uncertainty against that same real
            // inventory. The relay has already consumed its only removal permission.
            stage("reconcile")
            val journal = ProtocolOperationReceiptOwner()
            val key = ProtocolOperationReceiptOwner.Key(saved.id, hash)
            val ticket = requireNotNull(journal.begin(key, profile.identityWitness, ProtocolOperationKind.REMOVE))
            check(journal.possibleWrite(ticket))
            journal.cancel(ticket)
            val pending = requireNotNull(journal.receipt(key))
            runBlocking {
                val listing = requireNotNull(profile.inspect().ariaRegistration)
                assertEquals(ProtocolReceiptCheck.NOT_CHECKABLE,
                    checkRetainedProtocolReceipt(journal, pending, null, listing) { false })
                assertEquals(ProtocolReceiptCheck.RELEASED,
                    checkRetainedProtocolReceipt(journal, pending, null, listing) { true })
            }
            assertEquals(ProtocolOperationReceiptOwner.Phase.RECONCILED_ABSENT, journal.receipt(key)?.phase)
            // Use a genuine Open With document and select this authenticated saved destination.
            stage("open")
            val source = Base64.decode(requireNotNull(args.getString("chunksAria2Source")), Base64.NO_WRAP)
            val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(source)
            val tree = io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider.treeUri(app)
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val document = requireNotNull(DocumentsContract.createDocument(
                app.contentResolver, root, "application/x-bittorrent", "aria2-add.torrent"))
            requireNotNull(app.contentResolver.openOutputStream(document, "wt")).use { it.write(source) }
            val activity = rule.activity
            val original = rule.runOnUiThread { activity.intent }
            try {
                rule.runOnUiThread {
                    activity.startActivity(Intent(activity, MainActivity::class.java).apply {
                        action = Intent.ACTION_VIEW
                        setDataAndType(document, "application/x-bittorrent")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    })
                }
                val add = InstalledUniversalAddJourney(rule)
                val target = "chunks.add.target.protocol.${saved.id}"
                rule.waitUntil(30_000) {
                    rule.onAllNodes(hasTestTag(target)).fetchSemanticsNodes().isNotEmpty() ||
                        rule.onAllNodes(hasTestTag(ChunksSemantics.FOOTER_ADD)).fetchSemanticsNodes().isNotEmpty()
                }
                if (rule.onAllNodes(hasTestTag(target)).fetchSemanticsNodes().isEmpty())
                    add.activate(ChunksSemantics.FOOTER_ADD)
                add.activate(target)
                add.chooseStartPreference(androidx.compose.ui.state.ToggleableState.On)
                add.requireSubmitBlocked()
                add.chooseStopped()
                add.activate(ChunksSemantics.ADD_FILE_CHOICE)
                press("1.bin")
                rule.waitUntil(10_000) { rule.onAllNodes(
                    hasText("Files to download (2 of 3", substring = true)).fetchSemanticsNodes().size == 1 }
                // Restore the manual baseline, then take the final selection from the snapshot.
                press("1.bin")
                stage("snapshot")
                reviewSnapshotChoices(source, preview.infoHashV1, preview.name, root)
                add.activate(ChunksSemantics.ADD_FILE_CHOICE)
                stage("submit")
                add.submit()
                try {
                    add.awaitAddReceipt("Verified")
                } catch (failure: androidx.compose.ui.test.ComposeTimeoutException) {
                    // Diagnostic only. No second submit, arbitrary text or change to acceptance.
                    runCatching {
                        stage(when {
                            add.hasReceiptState("Not added") -> "add-refused"
                            add.hasReceiptState("Adding") -> "add-submitting"
                            add.hasReceiptState("Added, checking") -> "add-checking"
                            add.hasReceiptState("Add unverified") -> "add-unverified"
                            else -> "add-unclassified"
                        })
                    }
                    throw failure
                }
                stage("receipt")
                add.viewExactTransfer(saved.id, preview.infoHashV1)
                stage("readback")
                val jobs = requireNotNull(runBlocking { profile.inspect() }.ariaRegistration).snapshot.torrents
                val added = jobs.single { it.infoHash == preview.infoHashV1 }
                assertEquals(preview.name, added.name)
                assertEquals(io.github.gamesbyian.chunks.rpc.Aria2Rpc.State.PAUSED, added.state)
                assertEquals(survivors, (jobs - added).associate { it.gid to it.infoHash })
                assertTrue(requireNotNull(app.contentResolver.openInputStream(document)).use {
                    it.readBytes().contentEquals(source)
                })
            } finally {
                rule.runOnUiThread { activity.intent = original }
                DocumentsContract.deleteDocument(app.contentResolver, document)
            }
            stage("spare")
            runBlocking {
                var writes = 0
                withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
                    val first = requireNotNull(profile.inspect().ariaRegistration)
                    val hash = first.snapshot.torrents.single { it.name == "queue-fixture-2.bin" }.infoHash
                    check(first.operations(hash).setStarted(hash, true) is ClientOperationOutcome.Verified)
                    val second = requireNotNull(profile.inspect().ariaRegistration)
                    val ops = second.operations(preview.infoHashV1)
                    val admission = (ops.client as io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient).reviewQueue()
                    assertTrue(admission.startsNow)
                    assertEquals(1, admission.occupied)
                    assertEquals(5, admission.limit)
                    check(ops.queueAria2(preview.infoHashV1, admission) is ClientOperationOutcome.Verified)
                    assertEquals(2, writes)
                }
            }
            stage("make-room")
            runBlocking {
                val target = preview.infoHashV1
                var writes = 0
                withContext(RemoteWriteOwnerFence { true } + ClientOperationWriteBoundary { writes++ }) {
                    // Relay verifies the spare-slot witness before saturating the disposable queue.
                    val spare = requireNotNull(profile.inspect().ariaRegistration)
                    check(spare.operations(target).setStarted(target, false) is ClientOperationOutcome.Verified)
                    val full = requireNotNull(profile.inspect().ariaRegistration)
                    val ops = full.operations(target)
                    val review = (ops.client as io.github.gamesbyian.chunks.rpc.Aria2LifecycleClient).reviewQueue()
                    assertEquals(1, review.limit)
                    assertEquals("queue-fixture-2.bin", review.candidates.single().name)
                    val receipts = ProtocolOperationReceiptOwner()
                    val outcome = applyAria2Admission(ops, target, review, review.candidates,
                        saved.id, "installed", receipts) {}
                    check(outcome is ClientOperationOutcome.Verified)
                    assertTrue(receipts.checkable(saved.id).isEmpty())
                    assertEquals(2, writes) // setup pause and target Start, selected pause has its own ticket
                }
            }
            assertEquals(saved, reopened.list().single { it.id == saved.id })
        } finally {
            assertTrue(reopened.forget(saved.id))
        }
        assertEquals(before, profiles.list().map { it.id })
    }
}
