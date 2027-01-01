package io.github.gamesbyian.chunks

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.SmartRoutingPolicyStore
import io.github.gamesbyian.chunks.model.SmartRoutingPreview
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.SnapshotManifestV1
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Before
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Universal Add holds ONE source (docs/UX.md, docs/ADD-SOURCE-INTAKE.md): the newest explicit
 * choice wins. Drives the actual MainActivity against a loopback read-only rTorrent fixture
 * and the real Android document picker contract. No Add is submitted and no write RPC may
 * reach the fixture. JVM/Robolectric evidence only, never device or real-peer acceptance.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-xxhdpi")
class UniversalAddSourcePrecedenceTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()

    @Before fun awaitShell() = rule.awaitAppShell()
    private var listening: ServerSocket? = null
    private val methods = CopyOnWriteArrayList<String>()

    @After fun stop() { listening?.close() }

    private fun str(s: String) = "<value><string>$s</string></value>"

    private fun answer(request: String): String {
        val method = Regex("<methodName>([^<]+)</methodName>").find(request)?.groupValues?.get(1).orEmpty()
        methods += method
        val value = when (method) {
            "system.client_version" -> str("0.9.8")
            "directory.default" -> str("/srv")
            "d.multicall2" -> "<value><array><data></data></array></value>"
            "view.size_not_visible" -> "<value><int>0</int></value>"
            else -> return "<?xml version=\"1.0\"?><methodResponse><fault><value><struct>" +
                "<member><name>faultCode</name><value><int>-506</int></value></member>" +
                "<member><name>faultString</name><value><string>not in fixture</string></value></member>" +
                "</struct></value></fault></methodResponse>"
        }
        return "<?xml version=\"1.0\"?><methodResponse><params><param>$value</param></params></methodResponse>"
    }

    private fun serve(socket: Socket) { socket.use {
        val reader = BufferedReader(InputStreamReader(it.getInputStream(), Charsets.UTF_8))
        reader.readLine() ?: return
        var length = 0
        while (true) {
            val line = reader.readLine() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", true)) length = line.substringAfter(":").trim().toInt()
        }
        val body = CharArray(length).also { chars ->
            var read = 0
            while (read < length) read += reader.read(chars, read, length - read)
        }
        val result = answer(String(body)).toByteArray()
        it.getOutputStream().apply {
            write(("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${result.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray())
            write(result); flush()
        }
    } }

    private fun list(): SemanticsNodeInteraction = rule.onNode(hasScrollToIndexAction())

    private fun waitForText(text: String) = rule.waitUntil(30_000) {
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun connect() {
        rule.openConnectionFormIfNeeded()
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).also { listening = it }
        Thread { while (!socket.isClosed) try { serve(socket.accept()) } catch (_: Exception) {} }
            .apply { isDaemon = true; start() }
        rule.onNodeWithContentDescription("Connections").performClick()
        rule.openConnectionFormIfNeeded(allowConnected = false)
        list().performScrollToNode(hasText("Seedbox hostname, ruTorrent URL or RPC address"))
        rule.onNodeWithText("Seedbox hostname, ruTorrent URL or RPC address")
            .performTextInput("http://127.0.0.1:${socket.localPort}/RPC2")
        list().performScrollToNode(hasText("Connect to rTorrent"))
        rule.onNodeWithText("Connect to rTorrent").performClick()
        waitForText("Continue to Connections")
        rule.onNodeWithText("Continue to Connections").performClick()
        rule.waitForIdle()
    }

    /** A real v1 single-file metainfo; its infohash is computed by the production reader. */
    private fun b(text: String) = "${text.toByteArray().size}:$text"
    private fun torrent(name: String) = ("d8:announce" + b("https://tracker.example/announce") +
        "4:infod6:lengthi5e4:name" + b(name) + "12:piece lengthi16384e6:pieces20:01234567890123456789ee")
        .toByteArray()
    private val document = torrent("newest.mkv")

    private fun pickTorrentThroughAndroidPicker(bytes: ByteArray = document, shownName: String = "newest.mkv") {
        val uri = Uri.parse("content://chunks.test.documents/" + shownName + ".torrent")
        TestDocuments.register(uri, bytes)
        AddFormActions.source(rule)
        // The server form is a lazy list; the device form is an ordinary scrolling column.
        runCatching { list().performScrollToNode(hasText("Open .torrent")) }
        rule.onNodeWithText("Open .torrent").performScrollTo().performClick()
        rule.waitForIdle()
        val started = shadowOf(rule.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.intent.action)
        shadowOf(rule.activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(uri))
        waitForText(shownName)
    }

    private fun assertNoWriteRpc() = assertFalse("Choosing sources/targets must not write: $methods",
        methods.any { it.startsWith("load.") || it == "d.start" || it == "d.erase" })

    @Test fun serverSnapshotChoiceSupersedesAnEarlierLocalDocumentWithoutWriting() {
        connect()
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_ADD))
        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.ADD_TARGET_DEVICE))
        pickTorrentThroughAndroidPicker(torrent("earlier-local.mkv"), "earlier-local.mkv")

        LazyComposeActions.activateOnce(rule, hasTestTag(ChunksSemantics.FOOTER_OPTIONS))
        LazyComposeActions.replaceText(rule, hasSetTextAction() and hasText("Search options"), "server backup")
        LazyComposeActions.activateOnce(rule, hasText(LocalOptionsShortcut.SERVER_BACKUP.where))
        LazyComposeActions.activateOnce(rule, hasText("Compare saved snapshot with rTorrent client"))

        val name = "chosen-from-snapshot.mkv"
        val original = torrent(name)
        val hash = requireNotNull(TorrentMetainfoReader.preview(original).infoHashV1)
        val archive = SnapshotManifestV1.encode(SnapshotManifestV1.Manifest(
            "chunks-android", "2026-11-21T07:00:00Z", SnapshotManifestV1.Source.LOCAL,
            listOf(SnapshotManifestV1.Item(hash, name, SnapshotManifestV1.Recovery.METAINFO))
        ), mapOf(hash to original))
        val archiveUri = Uri.parse("content://chunks.test.documents/review.chunksnap")
        TestDocuments.register(archiveUri, archive)
        LazyComposeActions.activateOnce(rule, hasText("Choose .chunksnap to compare"))
        rule.waitForIdle()
        val picker = shadowOf(rule.activity).nextStartedActivityForResult
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, picker.intent.action)
        shadowOf(rule.activity).receiveResult(picker.intent, Activity.RESULT_OK, Intent().setData(archiveUri))

        LazyComposeActions.activateOnce(rule, hasText("Review original .torrent in remote Add"))
        waitForText(name)
        val owner = androidx.lifecycle.ViewModelProvider(rule.activity)[LocalAddAttemptOwner::class.java]
        // The snapshot list names the file before the handoff lands, so wait for the draft itself.
        rule.waitUntil(30_000) { rule.runOnIdle { owner.reviewedTorrent.value?.preview?.infoHashV1 == hash } }
        val retained = owner.reviewedTorrent.value
        assertEquals("The handoff enters the shared draft before leaving rTorrent", hash, retained?.preview?.infoHashV1)
        assertNull("Snapshot bytes do not inherit the previously selected SAF document", retained?.originalDocument)
        assertTrue(rule.onAllNodesWithText("earlier-local.mkv", substring = true).fetchSemanticsNodes().isEmpty())
        assertNoWriteRpc()
    }

    /**
     * Regression for the #1649 defect class: an older typed magnet must not silently replace
     * a .torrent the person chose afterwards when the Add target changes. Before the fix,
     * re-selecting the server target discarded the file in favour of the stale magnet.
     */
    @Test fun torrentChosenAfterTypedMagnetSurvivesAddTargetSwitches() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        AddFormActions.source(rule)
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD))
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            .performTextReplacement("magnet:?xt=urn:btih:" + "c".repeat(40) + "&dn=OlderTypedMagnet")
        waitForText("OlderTypedMagnet")

        pickTorrentThroughAndroidPicker()
        // The newest explicit choice is the one source; the older text no longer competes.
        assertTrue(rule.onAllNodesWithText("OlderTypedMagnet", substring = true)
            .fetchSemanticsNodes().isEmpty())

        // Change target to this device and back. Neither switch may resurrect the old magnet.
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        assertTrue("Local target must not show the superseded magnet",
            rule.onAllNodesWithText("OlderTypedMagnet", substring = true).fetchSemanticsNodes().isEmpty())

        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        assertTrue("Server target must still review the chosen .torrent, not the old magnet",
            rule.onAllNodesWithText("OlderTypedMagnet", substring = true).fetchSemanticsNodes().isEmpty())
        assertNoWriteRpc()
    }

    /** A newer server-form .torrent replaces an older device-form .torrent on every target. */
    @Test fun newerServerTorrentReplacesOlderDeviceTorrentOnBothTargets() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        pickTorrentThroughAndroidPicker(torrent("older-device.mkv"), "older-device.mkv")
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("older-device.mkv")
        pickTorrentThroughAndroidPicker(torrent("newer-server.mkv"), "newer-server.mkv")

        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newer-server.mkv")
        // Requirement: never inherit the OLDER file's document authority. Since remote
        // Add gained Keep/Archive/Delete, the newer server-picked file carries its own.
        assertEquals("A different server-picked file carries only its own document URI",
            Uri.parse("content://chunks.test.documents/newer-server.mkv.torrent"),
            androidx.lifecycle.ViewModelProvider(rule.activity)[LocalAddAttemptOwner::class.java]
                .reviewedTorrent.value?.originalDocument)
        assertTrue("Device target must review the newer file",
            rule.onAllNodesWithText("older-device.mkv", substring = true).fetchSemanticsNodes().isEmpty())
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newer-server.mkv")
        assertTrue("Server target must not resurrect the older device file",
            rule.onAllNodesWithText("older-device.mkv", substring = true).fetchSemanticsNodes().isEmpty())
        assertNoWriteRpc()
    }

    /** The same ordering on the device target: its newer .torrent is what the server reviews. */
    @Test fun torrentOpenedOnDeviceAfterTypedMagnetIsWhatTheServerReviews() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).performScrollTo()
            .performTextReplacement("magnet:?xt=urn:btih:" + "e".repeat(40) + "&dn=OlderLocalMagnet")
        waitForText("OlderLocalMagnet")
        val uri = Uri.parse("content://chunks.test.documents/local.torrent")
        TestDocuments.register(uri, document)
        AddFormActions.source(rule)
        rule.onNodeWithText("Open .torrent").performScrollTo().performClick()
        rule.waitForIdle()
        val started = shadowOf(rule.activity).nextStartedActivityForResult
        shadowOf(rule.activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(uri))
        waitForText("newest.mkv")

        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        assertTrue("The server must review the newer .torrent, not the superseded magnet",
            rule.onAllNodesWithText("OlderLocalMagnet", substring = true).fetchSemanticsNodes().isEmpty())
        assertNoWriteRpc()
    }

    /**
     * When both a typed magnet and a .torrent exist, an explicit `.torrent file` choice is
     * retained across a target round trip, exactly as the Add screen itself retains it
     * when the text is unchanged since that choice.
     */
    @Test fun explicitFileChoiceOverSameTextSurvivesTargetRoundTrip() {
        connect()
        // Smart Routing suggests only a target whose folder it has read. The write check for a folder on
        // this device cannot run on the JVM, so the rule names the connected client, which reports one.
        val client = requireNotNull(EnvironmentSnapshots.serverId(
            "http://127.0.0.1:${requireNotNull(listening).localPort}/RPC2", "")).value
        val store = SmartRoutingPolicyStore(rule.activity)
        val saved = store.read() as SmartRoutingPolicyStore.Read.Ready
        val movieRule = SmartRoutingPreview.Rule("movie", 1, SmartRoutingPreview.Kind.MOVIE, 60, client)
        assertEquals(SmartRoutingPolicyStore.Save.SAVED,
            store.save(saved.revision, SmartRoutingPolicyStore.Policy(enabled = true, rules = listOf(movieRule))))
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        pickTorrentThroughAndroidPicker()
        val routingSuggestion = hasTestTag("chunks.add.routing.suggestion")
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_TARGET_REMOTE))
        rule.waitUntil(20_000) {
            rule.onAllNodes(routingSuggestion).fetchSemanticsNodes().size == 1
        }
        // A newer typed magnet becomes the source; the file remains an explicit alternative.
        AddFormActions.source(rule)
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD))
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD)
            .performTextReplacement("magnet:?xt=urn:btih:" + "d".repeat(40) + "&dn=NewerTypedMagnet")
        waitForText("Magnet for: NewerTypedMagnet")
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_TARGET_REMOTE))
        rule.onNode(routingSuggestion).assertDoesNotExist()
        list().performScrollToNode(hasText(".torrent file"))
        rule.onNodeWithText(".torrent file").performClick()
        rule.waitForIdle()
        // Protocol routes consume these same app-owned values directly. The
        // next client must not need the rTorrent-to-Local adapter to reconcile them.
        val owner = androidx.lifecycle.ViewModelProvider(rule.activity)[LocalAddAttemptOwner::class.java]
        assertEquals("", owner.sourceDraft.value)
        assertEquals(TorrentMetainfoReader.preview(document).infoHashV1, owner.reviewedTorrent.value?.preview?.infoHashV1)
        assertEquals(Uri.parse("content://chunks.test.documents/newest.mkv.torrent"),
            owner.reviewedTorrent.value?.originalDocument)
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_TARGET_REMOTE))
        rule.onNode(routingSuggestion).assertExists()

        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertExists()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assertDoesNotExist()
        assertTrue("The chosen file is immediately usable on Local; no competing text warning",
            rule.onAllNodesWithText("A newer torrent source is entered", substring = true)
                .fetchSemanticsNodes().isEmpty())
        assertTrue("The superseded magnet must not become Local's active source",
            rule.onAllNodesWithText("NewerTypedMagnet", substring = true).fetchSemanticsNodes().isEmpty())

        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        // The one source is still the selected file. The alternate-source chips
        // disappear once the inactive text is cleared; their presence is not a contract.
        rule.onNodeWithTag(ADD_CHOSEN_SOURCE).assertExists()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assertDoesNotExist()
        assertNoWriteRpc()
    }
    /** A text edit after file selection is newer authority when changing targets. */
    @Test fun newerRemoteTextIsKeptWhenSwitchingToLocal() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        pickTorrentThroughAndroidPicker()
        val newer = "magnet:?xt=urn:btih:" + "f".repeat(40) + "&dn=LatestExplicitText"
        AddFormActions.source(rule)
        list().performScrollToNode(hasTestTag(ChunksSemantics.ADD_SOURCE_FIELD))
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).performTextReplacement(newer)
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(ChunksSemantics.ADD_SOURCE_FIELD).assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString(newer)))
        waitForText("LatestExplicitText")
        assertNoWriteRpc()
    }

    /** Source-file handling authority survives only a round trip of the identical source. */
    @Test fun localDocumentAuthoritySurvivesAnUnchangedRemoteTargetRoundTrip() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        pickTorrentThroughAndroidPicker()
        val owner = androidx.lifecycle.ViewModelProvider(rule.activity)[LocalAddAttemptOwner::class.java]
        val original = requireNotNull(owner.reviewedTorrent.value)
        assertNotNull("Android picker retains source-document authority", original.originalDocument)
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newest.mkv")
        assertSame("Returning to Local preserves the exact document review and its handling authority",
            original, owner.reviewedTorrent.value)
        assertNoWriteRpc()
    }

    @Test fun reselectingLocalCannotRestoreAnInactiveServerFileOverANewerLocalReview() {
        connect()
        rule.onNodeWithTag(ChunksSemantics.FOOTER_ADD).performClick()
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_REMOTE).performScrollTo().performClick()
        pickTorrentThroughAndroidPicker(torrent("older-server.mkv"), "older-server.mkv")
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        pickTorrentThroughAndroidPicker(torrent("newer-local.mkv"), "newer-local.mkv")
        val owner = androidx.lifecycle.ViewModelProvider(rule.activity)[LocalAddAttemptOwner::class.java]
        val newer = requireNotNull(owner.reviewedTorrent.value)
        rule.onNodeWithTag(ChunksSemantics.ADD_TARGET_DEVICE).performScrollTo().performClick()
        rule.waitForIdle()
        waitForText("newer-local.mkv")
        assertSame(newer, owner.reviewedTorrent.value)
        assertNoWriteRpc()
    }

}
