package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.model.LocalReachability
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import io.github.gamesbyian.chunks.rpc.RemotePeerSource
import io.github.gamesbyian.chunks.storage.LocalOpenSsh
import io.github.gamesbyian.chunks.storage.SftpDelivery
import java.net.InetAddress
import io.github.gamesbyian.chunks.rpc.RemotePeerAddress
import io.github.gamesbyian.chunks.rpc.ClientRouteLookup
import io.github.gamesbyian.chunks.rpc.ClientRouteSource
import io.github.gamesbyian.chunks.rpc.ClientTrusts
import java.net.ServerSocket
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.SSHClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PeerPortCheckTest {
    @get:Rule val temp = TemporaryFolder()
    private val here = InetAddress.getByName("127.0.0.1")
    private fun unused() = ServerSocket(0).use { it.localPort }

    private fun LocalOpenSsh.connection(): SSHClient = untilReady {
        SftpDelivery.connect("127.0.0.1", port, user, pin, { _, _, _ -> null }, login, { true }, false)
    }

    @Test fun aRealServerMakesTheConnectionAndARefusedPortIsNotAnUnavailableTest() {
        LocalOpenSsh(temp.newFolder("allowed")).use { server ->
            ServerSocket(0, 5, here).use { listener ->
                server.connection().use { ssh ->
                    assertEquals(PeerPortCheck.Result.OPEN, PeerPortCheck.fromServer(ssh, "127.0.0.1", listener.localPort))
                    listener.soTimeout = 5_000
                    listener.accept().use { assertEquals("nothing is sent", -1, it.getInputStream().read()) }
                    assertEquals(PeerPortCheck.Result.REFUSED, PeerPortCheck.fromServer(ssh, "127.0.0.1", unused()))
                }
            }
        }
        LocalOpenSsh(temp.newFolder("forbidden"), "AllowTcpForwarding no\n").use { server ->
            ServerSocket(0, 5, here).use { listener ->
                server.connection().use { ssh ->
                    assertEquals("a server that forbids the test says nothing about the port",
                        PeerPortCheck.Result.UNKNOWN, PeerPortCheck.fromServer(ssh, "127.0.0.1", listener.localPort))
                }
            }
        }
    }

    @Test fun thisDeviceIsOnlyTestedAtAPublicAddressPeersReported() {
        val facts = LocalReachability(51413, false, 0, 0, 0, 0, false)
        val never = { error("no connection") }
        assertTrue(PeerPortCheck.local(facts, "me@box") { never() }.single().startsWith("No peer has told"))
        assertTrue(PeerPortCheck.local(facts.copy(listenPort = null), "me@box") { never() }.single().contains("not listening"))
        val carrier = PeerPortCheck.local(facts.copy(externalAddresses = listOf("100.70.1.2")), "me@box") { never() }.single()
        assertTrue(carrier, carrier.contains("not a public address"))
        val reachable = facts.copy(externalAddresses = listOf("203.0.113.9"))
        assertTrue(PeerPortCheck.local(reachable, "me@box", current = { false }) { never() }.isEmpty())
    }

    @Test fun aServerReachedThroughAProxyIsNeitherLookedUpNorContacted() = runBlocking {
        val before = ClientTrusts.routes
        ClientTrusts.routes = object : ClientRouteSource {
            override fun lookup(origin: String) = ClientRouteLookup.None
            override fun covers(host: String) = host == "box.test"
        }
        try {
            fun never(host: String): List<InetAddress> = error("looked up $host")
            val source = RemotePeerSource.listener("box.test", 6881, "Box")
            val said = PeerPortCheck.client("Box", { source }, { "9:00" }, ::never)
            assertTrue(said, said.contains("only through a proxy"))
            val typed = RemotePeerAddress.resolve(source, ::never, "203.0.113.9")
            assertTrue(typed is RemotePeerAddress.Refused && !typed.addressProblem)
        } finally { ClientTrusts.routes = before }
    }

    @Test fun aProxyThatTakesOwnershipDuringLookupRefusesTheDirectAddress() {
        val before = ClientTrusts.routes
        var proxy = false
        ClientTrusts.routes = object : ClientRouteSource {
            override fun lookup(origin: String) = ClientRouteLookup.None
            override fun covers(host: String) = host == "box.test" && proxy
        }
        try {
            val source = RemotePeerSource.listener("box.test", 6881, "Box")
            val result = RemotePeerAddress.resolve(source, {
                proxy = true
                listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)))
            }, null)
            assertTrue(result is RemotePeerAddress.Refused && !result.addressProblem)
        } finally {
            ClientTrusts.routes = before
        }
    }

    @Test fun aClientsReportedPortIsTriedOnceAtItsOwnHost() = runBlocking {
        ServerSocket(0, 5, here).use { listener ->
            val open = PeerPortCheck.client("Box", { RemotePeerSource.listener("127.0.0.1", listener.localPort.toLong(), "Box") }, { "9:00" })
            assertTrue(open, open.startsWith("Open at 9:00. This device connected to Box at 127.0.0.1:${listener.localPort}."))
            assertTrue("a private address is not the internet", open.contains("private network"))
        }
        val closed = PeerPortCheck.client("Box", { RemotePeerSource.listener("127.0.0.1", unused().toLong(), "Box") }, { "9:00" })
        assertTrue(closed, closed.startsWith("Closed at 9:00."))
        assertTrue(PeerPortCheck.client("aria2", { null }).contains("nothing to test"))
        assertFalse(RemotePeerSource.listener("h", 1, "c").isActive)
    }

    @Test fun realClientsAnswerAtThePortTheyReport() = runBlocking {
        fun env(kind: String, name: String) = System.getenv("CHUNKS_INTEROP_${kind}_$name").orEmpty()
        fun account(kind: String) = RemoteCredentials(env(kind, "URL"), env(kind, "USER"), env(kind, "PASS"))
        assumeTrue("Needs the local clients", env("RTORRENT", "URL").isNotBlank() && env("QBITTORRENT", "URL").isNotBlank())
        val rtorrent = PeerPortCheck.client("rTorrent", { RTorrentRemote(account("RTORRENT")).peerListener() })
        assertTrue(rtorrent, rtorrent.startsWith("Open at"))
        val qb = PeerPortCheck.client("qBittorrent", {
            RemotePeerSource.listener("127.0.0.1", QBittorrentClient(account("QBITTORRENT")).nativeNetwork()!!.listenPort!!, "qBittorrent") })
        assertTrue(qb, qb.startsWith("Open at"))
        println("CHUNKS_PEER_PORT: rtorrent=open qbittorrent=open")
    }
}
