package io.github.gamesbyian.chunks.rpc

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class BitCometInventoryTest {
    private val hash = "a".repeat(40)
    private val zero = "0".repeat(64)
    private val task = """<task><type>BT</type><name>Café &amp; one</name><id>1000</id>
        <size>16384</size><state>running</state><infohash>$hash</infohash><infohash_v2>$zero</infohash_v2>
        <comment>private</comment><trackers><URL>https://private.invalid/announce</URL></trackers></task>"""
    private fun xml(body: String = task, count: Int = 1) =
        "<task_list><total_task_num>$count</total_task_num><running_task_num>1</running_task_num>$body</task_list>"
    private fun parse(value: String) = BitCometInventory.parse(value.toByteArray())

    @Test fun optionalTrafficAndProgressAreIndependentAndNeverDefaultToZero() {
        fun withCounters(bytes: String, progress: String) = parse(xml(task.replace("</task>",
            "<bytes_downloaded>$bytes</bytes_downloaded><progress_permillage>$progress</progress_permillage></task>")))
            .tasks.single()
        assertNull(parse(xml()).tasks.single().progressPermille)
        assertNull(parse(xml()).tasks.single().downloadedBytes)
        assertEquals(0, withCounters("0", "0").progressPermille)
        assertEquals(345, withCounters("9223372036854775808", "345").progressPermille)
        assertEquals(32768L, withCounters("32768", "1001").downloadedBytes)
        assertNull(withCounters("12", "1001").progressPermille)
        assertNull(withCounters("-1", "1000").downloadedBytes)
    }

    @Test fun exactReportedTaskAndNoOtherDetails() {
        val result = parse(xml(task + "<task><type>HTTP</type><id>1001</id></task>", 2))
        assertEquals(1, result.others)
        val row = result.tasks.single()
        assertEquals("Café & one", row.name)
        assertEquals(16384L, row.size)
        assertEquals(hash, row.hash)
        assertTrue(row.running)
        assertFalse(row.toString().contains(hash))
        assertFalse(parse(xml(task.replace("running", "other"))).tasks.single().running)
    }

    @Test fun rejectIncompleteAndAmbiguousLists() {
        for (bad in listOf(xml(task, 2), xml(task + task, 2), xml(task + task.replace("1000", "999"), 2),
            xml(task.replace(zero, "f".repeat(64))), xml(task.replace(hash, "0".repeat(40))),
            xml(task.replace("16384", "-9")), xml(task.replace("</name>", "</name><name>second</name>")),
            xml(task.replace("Café", "&#x202E;")), xml(task.replace("BT", "unknown")),
            xml(task.replace("<id>", "<id><id>1</id>")), xml(task.replace("Café", "a".repeat(2049))),
            xml(task.repeat(257), 257), xml().dropLast(2), "<!DOCTYPE task_list>" + xml())) {
            val failure = assertThrows(Exception::class.java) { parse(bad) }
            assertFalse(failure.message.orEmpty().contains("private"))
        }
        assertThrows(Exception::class.java) { BitCometInventory.parse(byteArrayOf(0xff.toByte())) }
        assertThrows(Exception::class.java) { BitCometInventory.parse(ByteArray(524289)) }
    }

    @Test fun challengedInventoryUsesOneAuthenticatedGetAndCancelsAHeldBody() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = CopyOnWriteArrayList<Triple<String, String, Boolean>>()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bytes = xml().toByteArray()
        server.createContext("/panel/task_list_xml") { exchange ->
            exchange.use {
                val authorized = it.requestHeaders.getFirst("Authorization") == "Basic YWxpY2U6Zml4dHVyZQ=="
                requests += Triple(it.requestMethod, it.requestURI.path, authorized)
                if (!authorized) {
                    it.responseHeaders.add("WWW-Authenticate", "Basic realm=\"inventory\"")
                    it.sendResponseHeaders(401, -1)
                } else {
                    it.responseHeaders.set("Content-Type", "text/xml; charset=UTF-8")
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    if (requests.size == 4) {
                        it.responseBody.write(bytes, 0, 1)
                        it.responseBody.flush()
                        held.countDown()
                        release.await(12, TimeUnit.SECONDS)
                    } else it.responseBody.write(bytes)
                }
            }
        }
        server.start()
        val credentials = RemoteCredentials("http://127.0.0.1:${server.address.port}/", "alice", "fixture")
        try {
            assertEquals(hash, BitCometInventory.inspect(credentials).tasks.single().hash)
            val inspect = launch { BitCometInventory.inspect(credentials) }
            assertTrue(withContext(Dispatchers.IO) { held.await(5, TimeUnit.SECONDS) })
            withTimeout(2_000) { inspect.cancelAndJoin() }
            assertEquals(listOf(false, true, false, true).map { Triple("GET", "/panel/task_list_xml", it) }, requests.toList())
        } finally {
            release.countDown()
            server.stop(0)
        }
    }

    @Test fun requireAnOriginWithoutUserDataOrPath() {
        for (bad in listOf("http://host.invalid/", "https://host.invalid/panel", "https://user@host.invalid",
            "https://host.invalid/?x", "https://host.invalid/#x", "https://host.invalid:65536"))
            assertThrows(Exception::class.java) { BitCometInventory.endpoint(bad) }
        assertEquals("https://host.invalid:8080/panel/task_list_xml",
            BitCometInventory.endpoint("https://host.invalid:8080/").toString())
    }
}
