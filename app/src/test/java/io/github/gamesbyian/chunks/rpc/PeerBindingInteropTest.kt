package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.model.RemoteBackendKind
import io.github.gamesbyian.chunks.rpc.NativeNetwork.Encryption
import java.net.ServerSocket
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** O041 on real clients: the peer port, encryption and network change, take effect where the client says so, and are put back. */
class PeerBindingInteropTest {
    private fun env(kind: RemoteBackendKind, name: String) = System.getenv("CHUNKS_INTEROP_${kind.name}_$name").orEmpty()
    private fun login(kind: RemoteBackendKind) = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))

    private suspend fun change(editor: PeerBindingEditor, from: ClientPeerBinding, field: PeerBindingField, target: PeerBindingTarget): ClientPeerBinding {
        val outcome = editor.apply(from, field, target)
        assertTrue("$field $outcome", outcome is SettingEditOutcome.Verified)
        return requireNotNull(editor.read())
    }

    private suspend fun journey(kind: RemoteBackendKind, client: PeerBindingClient, networks: suspend (PeerBindingEditor, ClientPeerBinding) -> String) {
        val editor = PeerBindingEditor(client)
        val first = requireNotNull(editor.read())
        val port = ServerSocket(0).use { it.localPort.toLong() }
        val network = try {
            var now = change(editor, first, PeerBindingField.PORT, PeerBindingTarget.Port(port))
            for (rule in first.encryptions.filter { it != first.encryption } + first.encryption)
                now = change(editor, now, PeerBindingField.ENCRYPTION, PeerBindingTarget.Rule(rule))
            // An older review never overwrites a newer value.
            assertTrue(editor.apply(first, PeerBindingField.ENCRYPTION, PeerBindingTarget.Rule(Encryption.REQUIRED)) is SettingEditOutcome.ChangedSinceReview)
            networks(editor, now)
        } finally {
            client.setPeerBinding(PeerBindingField.PORT, PeerBindingTarget.Port(first.ports.first))
            client.setPeerBinding(PeerBindingField.ENCRYPTION, PeerBindingTarget.Rule(first.encryption))
        }
        assertEquals(first, editor.read())
        println("CHUNKS_PEER_BINDING: ${kind.name} port=changed encryption=${first.encryptions.size} network=$network restored=true")
    }

    @Test fun transmission(): Unit = runBlocking {
        val kind = RemoteBackendKind.TRANSMISSION
        assumeTrue(env(kind, "URL").isNotBlank())
        journey(kind, TransmissionClient(login(kind))) { editor, binding ->
            val on = change(editor, binding, PeerBindingField.RANDOM, PeerBindingTarget.Switch(binding.random != true))
            change(editor, on, PeerBindingField.RANDOM, PeerBindingTarget.Switch(binding.random == true))
            "none"
        }
    }

    @Test fun qbittorrent(): Unit = runBlocking {
        val kind = RemoteBackendKind.QBITTORRENT
        assumeTrue(env(kind, "URL").isNotBlank())
        val client = QBittorrentClient(login(kind))
        journey(kind, client) { editor, binding ->
            val loopback = binding.networks.single { it.value == "lo" }
            try {
                var now = change(editor, binding, PeerBindingField.NETWORK, PeerBindingTarget.Place(loopback.value))
                assertTrue("${now.addresses}", "127.0.0.1" in now.addresses)
                now = change(editor, now, PeerBindingField.ADDRESS, PeerBindingTarget.Place("127.0.0.1"))
                assertTrue(editor.apply(now, PeerBindingField.NETWORK, PeerBindingTarget.Place("chunks-none")) is SettingEditOutcome.Refused)
                now = change(editor, now, PeerBindingField.ADDRESS, PeerBindingTarget.Place(""))
                change(editor, now, PeerBindingField.NETWORK, PeerBindingTarget.Place(""))
            } finally {
                client.setPeerBinding(PeerBindingField.ADDRESS, PeerBindingTarget.Place(binding.address.orEmpty()))
                client.setPeerBinding(PeerBindingField.NETWORK, PeerBindingTarget.Place(binding.network.orEmpty()))
            }
            "chosen"
        }
    }

    @Test fun deluge(): Unit = runBlocking {
        val kind = RemoteBackendKind.DELUGE
        assumeTrue(env(kind, "URL").isNotBlank())
        val client = DelugeClient(login(kind), env(kind, "DAEMON_ID").ifBlank { DelugeReadOnlyRpc(login(kind), "unselected").registeredDaemonIds().single() })
        journey(kind, client) { editor, binding ->
            suspend fun open(expected: Long): Boolean {
                repeat(20) { if (editor.read()?.openPort == expected) return true; delay(250) }
                return false
            }
            assertTrue("the new port is open", open(binding.ports.first))
            try {
                var now = change(editor, binding, PeerBindingField.LISTEN_ON, PeerBindingTarget.Place("chunks-none"))
                assertTrue("a missing network leaves no open port", open(0))
                now = change(editor, now, PeerBindingField.LISTEN_ON, PeerBindingTarget.Place("lo"))
                assertTrue("the loopback network works", open(binding.ports.first))
                now = change(editor, now, PeerBindingField.LISTEN_ON, PeerBindingTarget.Place(""))
                now = change(editor, now, PeerBindingField.CONNECT_FROM, PeerBindingTarget.Place("lo"))
                change(editor, now, PeerBindingField.CONNECT_FROM, PeerBindingTarget.Place(""))
            } finally {
                client.setPeerBinding(PeerBindingField.LISTEN_ON, PeerBindingTarget.Place(binding.listenOn.orEmpty()))
                client.setPeerBinding(PeerBindingField.CONNECT_FROM, PeerBindingTarget.Place(binding.connectFrom.orEmpty()))
            }
            "listen_and_connect"
        }
    }

    /** The port rTorrent really has open is proven by connecting to it, before and after each change. */
    @Test fun rtorrent(): Unit = runBlocking {
        val kind = RemoteBackendKind.RTORRENT
        assumeTrue(env(kind, "URL").isNotBlank())
        val client = RTorrentClientAdapter(RTorrentRemote(login(kind)))
        val editor = PeerBindingEditor(client)
        val first = requireNotNull(editor.read())
        fun accepts(port: Long, host: String = "127.0.0.1") = try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port.toInt()), 2_000) }; true
        } catch (_: java.io.IOException) { false }
        val port = ServerSocket(0).use { it.localPort.toLong() }
        try {
            var now = change(editor, first, PeerBindingField.PORT, PeerBindingTarget.Port(port))
            assertEquals(port, now.openPort)
            assertTrue("the new port is open", accepts(port))
            assertFalse("the old port is closed", accepts(first.ports.first))
            // One loopback address accepts and another no longer does, so the bound address is the one asked for.
            assertTrue(accepts(port, "127.0.0.2"))
            now = change(editor, now, PeerBindingField.EVERY_PEER, PeerBindingTarget.Place("127.0.0.1"))
            assertTrue(accepts(port))
            assertFalse("only the chosen address", accepts(port, "127.0.0.2"))
            ServerSocket(0).use { taken ->
                val refused = editor.apply(now, PeerBindingField.PORT, PeerBindingTarget.Port(taken.localPort.toLong()))
                assertTrue("$refused", refused is SettingEditOutcome.Refused)
            }
            assertTrue(editor.apply(now, PeerBindingField.EVERY_PEER, PeerBindingTarget.Place("192.0.2.1")) is SettingEditOutcome.Refused)
            assertEquals("a refusal keeps the earlier port and address", now, editor.read())
            assertTrue(accepts(port))
            change(editor, now, PeerBindingField.EVERY_PEER, PeerBindingTarget.Place(""))
            assertTrue(accepts(port, "127.0.0.2"))
        } finally {
            client.setPeerBinding(PeerBindingField.EVERY_PEER, PeerBindingTarget.Place(first.everyPeerOn.orEmpty()))
            client.setPeerBinding(PeerBindingField.PORT, PeerBindingTarget.Port(first.ports.first))
        }
        assertEquals(first, editor.read())
        println("CHUNKS_PEER_BINDING: RTORRENT port=changed address=changed refusal=restored restored=true")
    }
}
