package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A2611-08 cancellation controls for the rTorrent write paths beyond `load.verbose`
 * ([RemoteAddCancellationTest]): each non-idempotent write is held at the loopback gateway after
 * dispatch, the caller is cancelled, and cancellation must propagate. It never becomes a returned
 * outcome (Uncertain, StartNotVerified, Pending), and the write is never replayed. Loopback only.
 */
class RTorrentWriteCancellationTest {
    private val hash = "ab".repeat(20)
    private val dir = "/srv/test"
    private val name = "Fixture"
    private val metainfo = ("d4:infod6:lengthi5e4:name8:test.txt12:piece lengthi16384e6:pieces20:" +
        "01234567890123456789ee").toByteArray(Charsets.UTF_8)

    private fun value(v: String) =
        "<methodResponse><params><param><value>$v</value></param></params></methodResponse>"
    private fun absent() = """<methodResponse><fault><value><struct>
        <member><name>faultCode</name><value><int>-501</int></value></member>
        <member><name>faultString</name><value><string>Could not find info-hash.</string></value></member>
        </struct></value></fault></methodResponse>"""

    /** Replies for a session that does not yet hold the job: an Add's preflight finds it absent. */
    private val emptySession: (String) -> String = { method ->
        when (method) {
            "d.multicall2" -> value("<array><data></data></array>")
            "d.name" -> absent()
            else -> value("<int>0</int>")
        }
    }

    /** Replies for a session holding the exact reviewed job, idle and not hashing. */
    private val presentSession: (String) -> String = { method ->
        when (method) {
            "d.hash" -> value("<string>$hash</string>")
            "d.name" -> value("<string>$name</string>")
            "d.directory" -> value("<string>$dir</string>")
            // One main-view row in the extended layout: hash, name, size, completed, state, directory, rates, ratio.
            "d.multicall2" -> value("<array><data><value><array><data><value><string>$hash</string></value>" +
                "<value><string>$name</string></value><value><i8>5</i8></value><value><i8>5</i8></value>" +
                "<value><i8>0</i8></value><value><string>$dir</string></value><value><i8>0</i8></value>" +
                "<value><i8>0</i8></value><value><i8>0</i8></value></data></array></value></data></array>")
            // One file row: path, size, priority (normal).
            "f.multicall" -> value("<array><data><value><array><data><value><string>a.bin</string></value>" +
                "<value><i8>5</i8></value><value><i8>1</i8></value></data></array></value></data></array>")
            else -> value("<int>0</int>")
        }
    }

    private fun cancelledAfterDispatch(write: String, replies: (String) -> String, action: suspend (RTorrentRemote) -> Any?) {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val writeSeen = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        http.createContext("/RPC2") { exchange ->
            val xml = exchange.requestBody.bufferedReader().use { it.readText() }
            val method = Regex("<methodName>([^<]+)</methodName>").find(xml)?.groupValues?.get(1).orEmpty()
            calls.add(method)
            if (method == write) { writeSeen.countDown(); release.await(20, TimeUnit.SECONDS) }
            val reply = replies(method).toByteArray()
            exchange.sendResponseHeaders(200, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        http.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${http.address.port}/RPC2", "", ""))
            var returned: Any? = null
            runBlocking {
                val job = launch(Dispatchers.IO) { returned = action(remote) }
                assertTrue("$write was dispatched (calls: $calls)", writeSeen.await(15, TimeUnit.SECONDS))
                job.cancel()
                // The gateway is still withholding the reply. Joining must retire the client call.
                withTimeout(3_000) { job.join() }
                assertTrue(job.isCancelled)
                assertEquals(0, ClientRpcHttp.inFlight)
                release.countDown()
            }
            assertNull("a cancelled $write returns no outcome (it propagates): $returned", returned)
            assertEquals("$write is never replayed", 1, calls.count { it == write })
        } finally {
            release.countDown()
            http.stop(0)
        }
    }

    @Test fun stoppedMetainfoLoad() = cancelledAfterDispatch("load.raw_verbose", emptySession) {
        it.loadStoppedTorrentBytes(metainfo, dir)
    }

    @Test fun startedMagnetLoad() = cancelledAfterDispatch("load.start", emptySession) {
        it.loadStarted(StoppedRemoteAddPlan.fromMagnet("magnet:?xt=urn:btih:$hash", dir))
    }

    @Test fun startedMetainfoLoad() = cancelledAfterDispatch("load.raw_start", emptySession) {
        it.loadStartedTorrentBytes(metainfo, dir)
    }

    @Test fun start() = cancelledAfterDispatch("d.open", presentSession) { it.setStarted(hash, true) }

    @Test fun stop() = cancelledAfterDispatch("d.stop", presentSession) { it.setStarted(hash, false) }

    @Test fun sessionRemove() = cancelledAfterDispatch("d.erase", presentSession) {
        it.eraseFromSession(hash, name, dir)
    }

    @Test fun filePriority() = cancelledAfterDispatch("f.priority.set", presentSession) {
        it.setFilePriority(hash, 0, "a.bin", 5, 1, 0)
    }

    @Test fun recheck() = cancelledAfterDispatch("d.check_hash", presentSession) {
        it.requestHashRecheck(hash, name, dir)
    }
}
