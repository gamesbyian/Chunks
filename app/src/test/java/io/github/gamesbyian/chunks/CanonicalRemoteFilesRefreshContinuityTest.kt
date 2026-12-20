package io.github.gamesbyian.chunks

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemoteTransfer
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Canonical Details files: an ordinary inventory refresh re-reads the exact job's files without
 * discarding the person's search/selection (TransferFilePager's own contract), keeps writes
 * disabled while stale, and still drops the list for another exact job. Loopback read-only
 * rTorrent fixture; JVM evidence only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w412dp-h892dp-mdpi")
class CanonicalRemoteFilesRefreshContinuityTest {
    @get:Rule val rule = createComposeRule()
    private var socket: java.net.ServerSocket? = null
    private val methods = CopyOnWriteArrayList<String>()

    @After fun stop() { socket?.close() }

    private fun rows(count: Int) = (0 until count).joinToString("") {
        "<value><array><data><value><string>Season 1/Episode $it.mkv</string></value>" +
            "<value><i8>${1_000L + it}</i8></value><value><i8>1</i8></value></data></array></value>"
    }

    private fun serve(listening: java.net.ServerSocket, replyFor: ((String, String) -> String)? = null) {
        Thread {
            while (!listening.isClosed) try { listening.accept().use { connection ->
                val reader = connection.getInputStream().bufferedReader()
                reader.readLine() ?: return@use
                var length = 0
                while (true) {
                    val line = reader.readLine() ?: return@use
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", true)) length = line.substringAfter(":").trim().toInt()
                }
                val body = CharArray(length).also { var read = 0; while (read < length) read += reader.read(it, read, length - read) }
                val method = Regex("<methodName>([^<]+)</methodName>").find(String(body))!!.groupValues[1]
                methods += method
                // Each read is distinguishable: request N reports 89 + N files.
                val reply = replyFor?.invoke(method, String(body)) ?: if (method == "f.multicall")
                    "<params><param><value><array><data>${rows(89 + methods.size)}</data></array></value></param></params>"
                else "<fault><value><struct><member><name>faultCode</name><value><int>1</int></value></member>" +
                    "<member><name>faultString</name><value><string>no</string></value></member></struct></value></fault>"
                val bytes = "<methodResponse>$reply</methodResponse>".toByteArray()
                connection.getOutputStream().apply {
                    write(("HTTP/1.1 200 OK\r\nContent-Type: text/xml\r\nContent-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray())
                    write(bytes); flush()
                }
            } } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }
    }

    @Test fun closedJobRestoresJustTheConfirmedSlotLimitAcrossTheStaleLease() {
        val listening = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        socket = listening
        val job = RemoteTransfer("a".repeat(40), "Season", 100, 30, false, "/shows")
        var maximum = 50L
        serve(listening) { method, request ->
            val response = when (method) {
                "system.client_version" -> "<string>0.16.17</string>"
                "system.multicall" -> listOf(job.hash, job.name, job.directory, 100L, 30L, 0L, 0L, 0L, 0L,
                    0L, 0L, 0L, 0L, 123L, 100L, 200L, 0L, 50L, 0L, maximum)
                    .joinToString("", "<array><data>", "</data></array>") {
                        val value = if (it is Long) "<i8>$it</i8>" else "<string>$it</string>"
                        "<value><array><data><value>$value</value></data></array></value>"
                    }
                "d.downloads_max.set" -> {
                    check(request.contains(job.hash))
                    maximum = request.substringAfter("<i8>").substringBefore("</i8>").toLong()
                    "<i8>0</i8>"
                }
                else -> error("Unexpected request")
            }
            "<params><param><value>$response</value></param></params>"
        }
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${listening.localPort}/RPC2", "", ""))
        val stale = mutableStateOf(false)
        var starts = 0
        var settlements = 0
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            CanonicalRemoteFilesControls(remote, job, remote.addAccountScope(), stale.value, true, 1L,
                onMutationStarted = { starts++; stale.value = true; true },
                onSettled = { settlements++; stale.value = false })
        } } } }
        fun click(label: String) = rule.onNodeWithText(label).performScrollTo().performClick()
        fun awaitText(label: String) = rule.waitUntil(15_000) {
            rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        click("Review peer and slot limits")
        awaitText("Transfer native settings")
        click("Transfer native settings")
        val report = PortableNativeSettings.export(PortableNativeSettings.Client.RTORRENT_TRANSFER,
            mapOf("d.downloads_max" to 23L, "d.peers_min" to 17L))
        rule.onNode(hasSetTextAction() and hasText("Saved native settings text")).performScrollTo().performTextInput(report)
        click("Compare native settings")
        click("Review saved Maximum download slots: 23")
        assertEquals(0, starts)
        assertTrue(methods.none { it.endsWith(".set") })
        click("Confirm maximum download slots · 50 → 23")
        awaitText("Verified maximum download slots at 23.")
        assertEquals(listOf("d.downloads_max.set"), methods.filter { it.endsWith(".set") })
        assertEquals(1, starts)
        assertEquals(1, settlements)
    }

    @Test fun refreshKeepsFileSearchAndSelectionButNotAnotherJob() {
        val listening = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        socket = listening
        serve(listening)
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${listening.localPort}/RPC2", "", ""))
        val scope = remote.addAccountScope()
        val first = RemoteTransfer("a".repeat(40), "Season", 100, 30, false, "/shows", 0, 0)
        val transfer = mutableStateOf(first)
        val stale = mutableStateOf(false)
        val revision = mutableLongStateOf(1L)
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            CanonicalRemoteFilesControls(remote, transfer.value, scope, snapshotStale = stale.value,
                mainView = true, snapshotRevision = revision.longValue,
                onMutationStarted = { error("Reading and refreshing files never writes") }, onSettled = {},
                retainDuringRefresh = true)
        } } } }

        rule.onNodeWithText("Files & priorities…").performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithText("90 client-reported files").fetchSemanticsNodes().isNotEmpty() }
        rule.onNode(hasSetTextAction() and hasText("Search this transfer's files"))
            .performTextInput("Episdoe 77")
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Showing 1 of 90 file paths · filtered").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithContentDescription("Change priority for file 78: Season 1/Episode 77.mkv")
            .performScrollTo().performClick()
        rule.onNodeWithText("Edit one file priority").assertExists()

        // An ordinary refresh: inventory goes stale, then a new accepted revision arrives.
        rule.runOnIdle { stale.value = true }
        rule.waitForIdle()
        // The last verified list stays visible, but no change can be reviewed from it.
        rule.onNodeWithText("78. Season 1/Episode 77.mkv", substring = true).assertExists()
        assertTrue(rule.onAllNodesWithText("Review priority change").fetchSemanticsNodes().isEmpty())
        rule.runOnIdle { stale.value = false; revision.longValue = 2L }
        rule.waitUntil(15_000) { methods.count { it == "f.multicall" } == 2 && rule.onAllNodesWithText(
            "Reading this transfer's files", substring = true).fetchSemanticsNodes().isEmpty() }
        // Search and the selected file survived the refresh and its fresh exact-job re-read.
        rule.onNode(hasSetTextAction() and hasText("Episdoe 77")).assertExists()
        rule.waitUntil(15_000) { rule.onAllNodesWithText("Showing 1 of 91 file paths · filtered").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Edit one file priority").assertExists()
        rule.onNodeWithText("Review priority change").performScrollTo().assertIsNotEnabled()

        // A different exact job never inherits the previous job's list or selection.
        rule.runOnIdle { transfer.value = first.copy(hash = "b".repeat(40), name = "Other") }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("Season 1/Episode 77.mkv", substring = true)
            .fetchSemanticsNodes().isEmpty())
        assertEquals(listOf("f.multicall", "f.multicall"), methods.toList())
        assertFalse(methods.any { it.startsWith("f.priority") || it.startsWith("d.") })
    }

    @Test fun offlineOrNoLongerListedOwnerDropsTheFileList() {
        val listening = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        socket = listening
        serve(listening)
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${listening.localPort}/RPC2", "", ""))
        val transfer = RemoteTransfer("a".repeat(40), "Season", 100, 30, false, "/shows", 0, 0)
        val stale = mutableStateOf(false)
        val transient = mutableStateOf(true)
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            CanonicalRemoteFilesControls(remote, transfer, remote.addAccountScope(), snapshotStale = stale.value,
                mainView = true, snapshotRevision = 1L,
                onMutationStarted = { error("Reading files never writes") }, onSettled = {},
                retainDuringRefresh = transient.value)
        } } } }
        rule.onNodeWithText("Files & priorities…").performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithText("90 client-reported files").fetchSemanticsNodes().isNotEmpty() }
        rule.runOnIdle { stale.value = true; transient.value = false }
        rule.waitForIdle()
        assertTrue("An offline/locked/missing owner keeps no previous file list",
            rule.onAllNodesWithText("90 client-reported files").fetchSemanticsNodes().isEmpty())
        rule.onNodeWithText("Waiting for a current remote inventory", substring = true).assertExists()
        assertEquals(listOf("f.multicall"), methods.toList())
    }

    @Test fun plexNameCheckUsesTheListAlreadyReadAndSendsNothing() {
        val listening = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
        socket = listening
        serve(listening)
        val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${listening.localPort}/RPC2", "", ""))
        val transfer = RemoteTransfer("a".repeat(40), "Season", 100, 30, false, "/shows", 0, 0)
        rule.setContent { ChunksTheme { Surface { Column(Modifier.verticalScroll(rememberScrollState())) {
            CanonicalRemoteFilesControls(remote, transfer, remote.addAccountScope(), snapshotStale = false,
                mainView = true, snapshotRevision = 1L,
                onMutationStarted = { error("A name check never writes") }, onSettled = {})
        } } } }
        rule.onNodeWithText("Files & priorities…").performClick()
        rule.waitUntil(15_000) { rule.onAllNodesWithText("90 client-reported files").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("Check names for Plex (preview only)").performScrollTo().performClick()
        // "Season 1/Episode N.mkv" carries no season/episode marker or year: nothing is invented.
        rule.waitUntil(5_000) { rule.onAllNodesWithText("Needs review: 90").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(rule.onAllNodesWithText("Suggested:", substring = true).fetchSemanticsNodes().isEmpty())
        assertEquals("The check reads no file and sends no request", listOf("f.multicall"), methods.toList())
    }
}
