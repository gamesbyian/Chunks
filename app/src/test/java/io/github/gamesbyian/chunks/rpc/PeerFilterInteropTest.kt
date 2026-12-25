package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.model.RemoteBackendKind
import java.io.File
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O066 on real clients: a list is set, loaded, counted where the client says so, and everything is put back. */
class PeerFilterInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()
    private val list = "one:10.99.0.1-10.99.0.9\ntwo:10.99.1.0-10.99.1.255\n"

    private suspend fun change(editor: PeerFilterEditor, from: ClientPeerFilter, field: PeerFilterField, target: PeerFilterTarget): ClientPeerFilter {
        val outcome = editor.apply(from, field, target)
        assertTrue("$field $outcome", outcome is SettingEditOutcome.Verified || outcome is SettingEditOutcome.Unchanged)
        return requireNotNull(editor.read())
    }

    /** The client downloads the list itself, so the list is served on this machine's loopback address only. */
    private suspend fun downloads(kind: RemoteBackendKind, client: PeerFilterClient, failure: (SettingEditOutcome<ClientPeerFilter>) -> Boolean) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { call ->
            val found = call.requestURI.path == "/list.p2p"
            // Deluge cannot take an answer without a type.
            call.responseHeaders.add("Content-Type", "text/plain")
            call.sendResponseHeaders(if (found) 200 else 404, if (found) list.length.toLong() else -1)
            if (found) call.responseBody.use { it.write(list.toByteArray()) }
            call.close()
        }
        server.start()
        val base = "http://127.0.0.1:${server.address.port}"
        val editor = PeerFilterEditor(client)
        val first = requireNotNull(editor.read())
        try {
            var now = change(editor, first, PeerFilterField.ON, PeerFilterTarget.Switch(true))
            val source = now.source.orEmpty()
            try {
                now = change(editor, now, PeerFilterField.SOURCE, PeerFilterTarget.Source("$base/list.p2p?key=private"))
                assertEquals("127.0.0.1", now.shownSource)
                now = change(editor, now, PeerFilterField.UPDATE, PeerFilterTarget.Now)
                assertEquals(2L, now.rules)
                now = change(editor, now, PeerFilterField.SOURCE, PeerFilterTarget.Source("$base/missing"))
                val failed = PeerFilterEditor(client, readbackAttempts = 3).apply(now, PeerFilterField.UPDATE, PeerFilterTarget.Now)
                assertTrue("a failed download is not called done: $failed", failure(failed))
            } finally { client.setPeerFilter(PeerFilterField.SOURCE, PeerFilterTarget.Source(source)) }
            println("CHUNKS_PEER_FILTER: ${kind.name} rules=2 failed_download=reported")
        } finally {
            server.stop(0)
            client.setPeerFilter(PeerFilterField.ON, PeerFilterTarget.Switch(first.on))
        }
        assertEquals(first.on, editor.read()?.on)
    }

    @Test fun transmission(): Unit = runBlocking {
        val kind = RemoteBackendKind.TRANSMISSION
        assumeTrue(env(kind, "URL").isNotBlank())
        downloads(kind, TransmissionClient(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))) { it is SettingEditOutcome.Refused }
    }

    @Test fun deluge(): Unit = runBlocking {
        val kind = RemoteBackendKind.DELUGE
        assumeTrue(env(kind, "URL").isNotBlank())
        val login = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        val client = DelugeClient(login, env(kind, "DAEMON_ID").ifBlank { DelugeReadOnlyRpc(login, "unselected").registeredDaemonIds().single() })
        assumeTrue("This Deluge has the Blocklist plugin", client.peerFilter() != null)
        // Deluge gives the same answer as for a good download, so only its own time shows the failure.
        downloads(kind, client) { it is SettingEditOutcome.Pending }
    }

    @Test fun qbittorrent(): Unit = runBlocking {
        val kind = RemoteBackendKind.QBITTORRENT
        assumeTrue(env(kind, "URL").isNotBlank() && env(kind, "PAYLOAD_DIR").isNotBlank())
        val editor = PeerFilterEditor(QBittorrentClient(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))))
        val first = requireNotNull(editor.read())
        val file = File(env(kind, "PAYLOAD_DIR"), "chunks-filter-${System.nanoTime().toString(36)}.p2p").apply { writeText(list); setReadable(true, false) }
        try {
            var now = change(editor, first, PeerFilterField.SOURCE, PeerFilterTarget.Source(file.path))
            now = change(editor, now, PeerFilterField.ON, PeerFilterTarget.Switch(true))
            now = change(editor, now, PeerFilterField.TRACKERS, PeerFilterTarget.Switch(first.trackers != true))
            assertEquals(Triple(true, file.path, first.trackers != true), Triple(now.on, now.source, now.trackers))
            println("CHUNKS_PEER_FILTER: ${kind.name} file=set trackers=changed")
        } finally {
            val client = QBittorrentClient(RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS")))
            client.setPeerFilter(PeerFilterField.ON, PeerFilterTarget.Switch(first.on))
            client.setPeerFilter(PeerFilterField.TRACKERS, PeerFilterTarget.Switch(first.trackers == true))
            client.setPeerFilter(PeerFilterField.SOURCE, PeerFilterTarget.Source(first.source.orEmpty()))
            file.delete()
        }
        assertEquals(first, editor.read())
    }
}
