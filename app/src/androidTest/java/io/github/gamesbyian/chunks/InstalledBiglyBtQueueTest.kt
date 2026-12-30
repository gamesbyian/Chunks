package io.github.gamesbyian.chunks

import android.content.ClipboardManager
import android.content.Intent
import android.provider.DocumentsContract
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InstalledBiglyBtQueueTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Test fun reviewsAndMovesOnlyTheExactStoppedJob() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("chunksBiglyBtQueue") == "authorized")
        val password = Base64.decode(requireNotNull(args.getString("chunksBiglyBtTokenB64")), Base64.NO_WRAP)
            .toString(Charsets.UTF_8)
        val context = rule.activity.applicationContext
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val profiles = RememberedRemoteProtocolProfiles(context)
        val before = profiles.list().map { it.id }
        val queue = hasText("BiglyBT queue · 3 jobs", substring = true)
        fun press(label: String) = LazyComposeActions.activateOnce(rule, hasText(label) and hasClickAction())
        fun count(label: String) = rule.onAllNodes(hasText(label)).fetchSemanticsNodes().size
        fun shown(): String {
            rule.waitUntil(40_000) { rule.onAllNodes(queue).fetchSemanticsNodes().size == 1 }
            return rule.onNode(queue).fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        }
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        LazyComposeActions.activateOnce(rule, hasTestTag(ConnectionTool.OTHER_CLIENTS.tag) and hasClickAction())
        press("Review BiglyBT queue")
        LazyComposeActions.replaceText(rule, hasText("HTTPS RPC address"), "http://127.0.0.1:19096/transmission/rpc")
        LazyComposeActions.replaceText(rule, hasText("WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("WebUI password"), password)
        press("Read BiglyBT queue")
        val initial = shown()
        assertTrue("3 · Witness-2.bin" in initial.lines())
        assertTrue("All jobs are stopped and have metadata." in initial.lines())
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        rule.waitUntil(15_000) {
            if (device.currentPackageName != context.packageName && listOf(
                    "Pixel Launcher isn't responding", "Messages isn't responding"
                ).any { device.findObject(By.text(it)) != null }) {
                device.findObject(By.text("Wait"))?.click()
            }
            device.currentPackageName == context.packageName
        }
        rule.onNodeWithText("Copy displayed queue").performScrollTo().performClick()
        rule.waitUntil(15_000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == initial }
        assertTrue(clipboard.primaryClipDescription?.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true)
        press("Review move for position 3")
        press("Move one position earlier")
        assertEquals(1, count("Move this job from position 3 to 2. Other jobs keep their relative order."))
        press("Cancel queue move")
        assertEquals(initial, shown())
        press("Review move for position 3")
        press("Move one position earlier")
        press("Confirm BiglyBT queue move")
        rule.waitUntil(40_000) { count("New BiglyBT queue order confirmed.") == 1 }
        press("Read BiglyBT queue")
        val after = shown()
        assertTrue("1 · Witness-0.bin" in after.lines())
        assertTrue("2 · Witness-2.bin" in after.lines())
        assertTrue("3 · Witness-1.bin" in after.lines())
        press("Close BiglyBT queue")
        assertEquals(before, profiles.list().map { it.id })

        LazyComposeActions.activateOnce(rule, hasText("Connections") and hasClickAction() and
            !hasTestTag(ChunksSemantics.FOOTER_CONNECTIONS))
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_ADD))
        LazyComposeActions.activateOnce(rule, hasTestTag("connection-backend-biglybt"))
        LazyComposeActions.replaceText(rule, hasText("BiglyBT XMWebUI RPC URL"), "http://127.0.0.1:19096")
        LazyComposeActions.replaceText(rule, hasText("BiglyBT WebUI username"), "chunks-fixture")
        LazyComposeActions.replaceText(rule, hasText("Password"), password)
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.CONNECTION_CONNECT))
        rule.waitUntil(50_000) { count("Witness-2.bin") == 1 }
        val reopened = RememberedRemoteProtocolProfiles(context)
        val saved = reopened.list().single { it.id !in before }
        try {
            assertEquals(RemoteBackendKind.BIGLYBT, saved.backend)
            assertEquals("http://127.0.0.1:19096/transmission/rpc", saved.credentials.endpoint)
            assertTrue(RemoteProtocolCombinedProfiles.saved(listOf(saved)).isEmpty())
            val account = BiglyAccount(saved.credentials, saved.label, saved = saved)
            val fresh = runBlocking { BiglyAccount.Read.authenticate(account) }
            assertEquals((0..2).map { "Witness-$it.bin" }.toSet(), fresh.review.rows.map { it.name }.toSet())
            assertEquals(saved.id, fresh.owner.id)
            press("Open BiglyBT queue order")
            press("Read BiglyBT queue")
            assertEquals(after, shown())
            press("Close BiglyBT queue")
            press("Open BiglyBT client settings")
            // Another outcome ends the wait at its own line, so a hosted failure says which one it was.
            fun confirmed(text: String) {
                val refused = "No change sent. Review the latest settings and jobs."
                val unknown = "Change unconfirmed. Refresh before another edit. No automatic retry."
                rule.waitUntil(65_000) { count(text) + count(refused) + count(unknown) > 0 }
                assertEquals("refused before sending: $text", 0, count(refused))
                assertEquals("sent but not confirmed: $text", 0, count(unknown))
                assertEquals(1, count(text))
            }
            fun change(label: String, target: Int, cancel: Boolean = false) {
                press("Change $label")
                val rate = label.endsWith("speed limit")
                val expected = if (!rate) target.toString() else if (target == 0) "Unlimited" else "$target KiB/s"
                LazyComposeActions.replaceText(rule, hasText(when {
                    rate -> label.substringBefore(' ') + " KiB/s"
                    label == "Incoming TCP port" -> "Port"
                    else -> "BiglyBT slots"
                }), target.toString())
                press("Review BiglyBT limit")
                if (cancel) press("Cancel limit edit")
                else {
                    press("Apply BiglyBT limit")
                    confirmed("Verified on BiglyBT · $label · $expected")
                }
            }
            change("All active transfers", 9, cancel = true)
            change("All active transfers", 9)
            change("Active downloads", 2)
            change("Active downloads", 4)
            change("All active transfers", 4)
            change("Download speed limit", 125)
            change("Download speed limit", 0)
            change("Upload speed limit", 40)
            change("Upload speed limit", 0)
            change("Incoming TCP port", 51_515)
            press("Change Default folder")
            LazyComposeActions.replaceText(rule, hasText("Default folder on BiglyBT"), "/fixture/other")
            press("Review BiglyBT folder")
            press("Apply BiglyBT folder")
            confirmed("Verified on BiglyBT · Default folder · /fixture/other")
            press("Change Default folder")
            LazyComposeActions.replaceText(rule, hasText("Default folder on BiglyBT"), "/fixture/default")
            press("Review BiglyBT folder")
            press("Apply BiglyBT folder")
            confirmed("Verified on BiglyBT · Default folder · /fixture/default")
            for (ratio in listOf("2.25", "0")) {
                press("Change Stop ratio")
                LazyComposeActions.replaceText(rule, hasText("Stop ratio"), ratio)
                press("Review BiglyBT limit")
                press("Apply BiglyBT limit")
                val expected = if (ratio == "0") "Off" else ratio
                confirmed("Verified on BiglyBT · Stop ratio · $expected")
            }
            fun toggle(label: String, expected: String) {
                press("Change $label")
                press("Apply BiglyBT default")
                confirmed("Verified on BiglyBT · $label · $expected")
            }
            toggle("Automatic start for new transfers", "Off")
            toggle("Automatic start for new transfers", "On")
            toggle("Incomplete file suffix", "On")
            toggle("Incomplete file suffix", "Off")
            toggle("Peer encryption", "Required")
            toggle("Peer encryption", "Preferred")
            press("Measure client traffic")
            rule.waitUntil(30_000) { rule.onAllNodes(hasText("BiglyBT · all time · Down ", substring = true))
                .fetchSemanticsNodes().size == 1 }
            press("Back to inventory")
            press("Close inspection")
            LazyComposeActions.activateOnce(rule, hasTestTag("protocol-profile-view-" + saved.id), 45_000)
            rule.waitUntil(45_000) { count("View in Transfers") == 1 }
            val config = io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient.Configuration(saved.backend, saved.credentials)
            val confirmed = runBlocking { io.github.gamesbyian.chunks.model.RemoteProtocolReadOnlyClient().inspect(config) }
            val profile = RemoteProtocolCombinedProfiles.transient(config, confirmed, saved.label)
            assertTrue(profile.operations == null && profile.addOperations == null)
            assertEquals(saved.id, confirmed.environment.value)
            val rules = previewRuleSnapshot(profile, runBlocking { profile.inspect() }, System.currentTimeMillis())
            assertTrue(profile.rulePreviewOnly && rules.applyStore == null && rules.listed == 3)
            assertTrue(rules.transfers.all { it.isPrivate == false && it.trackerUrls == null })
            assertEquals((0..2).map { "Witness-$it.bin" }.toSet(), confirmed.snapshot.transfers.map { it.displayName }.toSet())
            val row = confirmed.snapshot.transfers.single { it.displayName == "Witness-0.bin" }
            press("Offer stopped Add for this session")
            press("View in Transfers")
            LazyComposeActions.activateOnce(rule, hasTestTag(
                "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${saved.id}.${row.key.infoHash}"), 45_000)
            rule.waitUntil(45_000) {
                rule.onAllNodes(hasText("BiglyBT · Read-only transfer.", substring = true)).fetchSemanticsNodes().size == 1
            }
            assertEquals(0, rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP)).fetchSemanticsNodes().size)
            fun reportContains(text: String) = rule.waitUntil(45_000) {
                rule.onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            DetailsActions.section(rule, DetailsSection.DIAGNOSTICS)
            press("Review BiglyBT inventory snapshot")
            reportContains("Verified BiglyBT inventory · ")
            assertEquals(1, rule.onAllNodes(hasText("Share inventory file")).fetchSemanticsNodes().size)
            press("Cancel inventory share")
            press("Read BiglyBT files")
            reportContains("Files for Witness-0.bin")
            reportContains("0 of 25600 bytes reported")
            press("Close file report")
            press("Read BiglyBT pieces")
            reportContains("Total pieces · 2")
            reportContains("Nominal piece size · 16384 bytes")
            press("Close piece report")
            press("Review BiglyBT controls")
            fun fileRow(priority: String) =
                androidx.compose.ui.test.hasContentDescription("#0 · Witness-0.bin, priority $priority", substring = true)
            fun file(priority: String) = LazyComposeActions.activateOnce(rule, fileRow(priority), 45_000)
            for (raise in listOf(true, false)) {
                DetailsActions.section(rule, DetailsSection.FILES)
                if (raise) file("normal") else {
                    file("high")
                    // Skip is only a draft step. The relay allows just High and Normal writes.
                    file("skip")
                    file("low")
                }
                rule.waitUntil(45_000) { rule.onAllNodes(fileRow(if (raise) "high" else "normal")).fetchSemanticsNodes().size == 1 }
                press("Apply 1 priority change")
                reportContains("File priorities: confirmed")
            }
            DetailsActions.section(rule, DetailsSection.SPEED)
            for (mode in listOf("on", "off")) {
                press("Turn $mode sequential download…")
                press("Turn $mode sequential download")
                reportContains("Turn sequential download $mode: confirmed")
            }
            DetailsActions.dashboard(rule)
            for (start in listOf(true, false)) {
                val action = if (start) "Start" else "Stop"
                val toggle = hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText(action)
                LazyComposeActions.activateOnce(rule, toggle, 45_000)
                val status = hasTestTag(ChunksSemantics.PROTOCOL_OPERATION_STATUS) and
                    hasText("$action: confirmed", substring = true)
                rule.waitUntil(60_000) { rule.onAllNodes(status).fetchSemanticsNodes().size == 1 }
                if (start) {
                    rule.waitUntil(30_000) {
                        rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_START_STOP) and hasText("Stop"))
                            .fetchSemanticsNodes().size == 1
                    }
                    assertEquals(0, rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_REMOVE)).fetchSemanticsNodes().size)
                }
                val latest = runBlocking { profile.inspect() }.snapshot.transfers
                assertEquals(start, latest.single { it.key == row.key }.started)
                assertEquals(2, latest.count { it.key != row.key && it.started == false })
            }
            // A stopped job now permits a registration-only review. A running job never does.
            assertEquals(0, rule.onAllNodes(hasTestTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM)).fetchSemanticsNodes().size)
            val app = context
            val bytes = ByteArray(30720) { it.toByte() }
            fun sha1(from: Int, to: Int) = java.security.MessageDigest.getInstance("SHA-1")
                .digest(bytes.copyOfRange(from, to))
            val source = "d4:infod6:lengthi30720e4:name9:plain.bin12:piece lengthi16384e6:pieces40:".toByteArray() +
                sha1(0, 16384) + sha1(16384, bytes.size) + "ee".toByteArray()
            val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(source)
            val tree = io.github.gamesbyian.chunks.debug.FixtureDocumentsProvider.treeUri(app)
            val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val document = requireNotNull(DocumentsContract.createDocument(
                app.contentResolver, root, "application/x-bittorrent", "bigly-add.torrent"))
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
                // The real client reports its default folder, and the folder its jobs were added to.
                rule.waitUntil(45_000) { count("Fill from the default folder") == 1 }
                press("Find folders used by transfers")
                rule.waitUntil(45_000) { count("Use /fixture/payloads") == 1 }
                press("Use /fixture/payloads")
                rule.waitUntil(5_000) {
                    rule.onAllNodes(hasText("/fixture/payloads") and hasSetTextAction()).fetchSemanticsNodes().size == 1
                }
                add.chooseStartPreference(androidx.compose.ui.state.ToggleableState.On)
                add.requireSubmitBlocked()
                add.chooseStopped()
                add.submit()
                add.awaitAddReceipt("Verified")

                add.viewExactTransfer(saved.id, preview.infoHashV1)

                val updated = runBlocking { profile.inspect() }.snapshot.transfers
                val added = updated.single { it.key.infoHash == preview.infoHashV1 }
                assertEquals(4, updated.size)
                assertEquals(false, added.started)
                assertEquals(preview.name, added.displayName)
                assertEquals(confirmed.snapshot.transfers.map { it.key }.toSet(), (updated - added).map { it.key }.toSet())
                assertTrue(requireNotNull(app.contentResolver.openInputStream(document)).use {
                    it.readBytes().contentEquals(source)
                })
                LazyComposeActions.activateOnce(rule, hasTestTag(
                    "${ChunksSemantics.TRANSFERS_ROW_DETAILS}.${saved.id}.${preview.infoHashV1}"), 45_000)
                press("Review BiglyBT controls")
                val remove = hasTestTag(ChunksSemantics.PROTOCOL_REMOVE)
                LazyComposeActions.activateOnce(rule, remove)
                reportContains("Remove only this stopped BiglyBT registration.")
                assertEquals(0, rule.onAllNodes(hasText("Also delete its downloaded files on the remote client"))
                    .fetchSemanticsNodes().size)
                press("Cancel remove")
                assertEquals(updated.map { it.key }.toSet(),
                    runBlocking { profile.inspect() }.snapshot.transfers.map { it.key }.toSet())
                LazyComposeActions.activateOnce(rule, remove)
                LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.PROTOCOL_REMOVE_CONFIRM))
                val key = ProtocolOperationReceiptOwner.Key(saved.id, preview.infoHashV1)
                rule.waitUntil(45_000) {
                    ProtocolOperationReceipts.owner.receipt(key) == null &&
                        runCatching { runBlocking { profile.inspect() }.snapshot.transfers.map { it.key }.toSet() ==
                            confirmed.snapshot.transfers.map { it.key }.toSet() }.getOrDefault(false)
                }
                assertTrue(requireNotNull(app.contentResolver.openInputStream(document)).use {
                    it.readBytes().contentEquals(source)
                })
            } finally {
                rule.runOnUiThread { activity.intent = original }
                DocumentsContract.deleteDocument(app.contentResolver, document)
            }
            val stale = RemoteCredentialLock.capture()
            RemoteCredentialLock.invalidate()
            assertTrue(!reopened.saveInventory(fresh, stale, "Stale"))
            assertEquals(saved, reopened.list().single { it.id == saved.id })
        } finally {
            assertTrue(reopened.forget(saved.id))
        }
        assertEquals(before, profiles.list().map { it.id })
    }
}
