package io.github.gamesbyian.chunks

import com.sun.net.httpserver.HttpServer
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalDiscoveryOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.NativeEngineFixtures
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TransferActionKind
import io.github.gamesbyian.chunks.model.TransferActionLog
import io.github.gamesbyian.chunks.model.TransferActionOrigin
import io.github.gamesbyian.chunks.model.TransferActionResult
import io.github.gamesbyian.chunks.model.TransferActionRule
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.LifecycleOutcome
import io.github.gamesbyian.chunks.rpc.RTorrentRemote
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/** F13.14: each command funnel reports one action, its real origin and no more certainty than its outcome. */
class TransferActionLogTest {
    private data class Row(val environment: String, val identity: String, val kind: TransferActionKind,
                           val origin: TransferActionOrigin, val results: MutableList<TransferActionResult> = mutableListOf())
    private class Memory : TransferActionLog.Sink {
        val rows = mutableListOf<Row>()
        var broken = false
        @Synchronized override fun requested(environment: String, identity: String, kind: TransferActionKind,
                                             origin: TransferActionOrigin): Long? {
            if (broken) error("disk")
            rows += Row(environment, identity, kind, origin)
            return rows.lastIndex.toLong()
        }
        @Synchronized override fun settled(id: Long, result: TransferActionResult) {
            if (broken) error("disk")
            rows[id.toInt()].results += result
        }
    }

    @get:Rule val temp = TemporaryFolder()
    private val engines = NativeEngineFixtures()
    private val sink = Memory()
    private var before: TransferActionLog.Sink? = null
    private val hash = "ab".repeat(20)
    private val profile = "cd".repeat(32)

    @Before fun install() { before = TransferActionLog.sink; TransferActionLog.sink = sink }
    @After fun restore() { engines.close(); TransferActionLog.sink = before }

    @Test fun aLateReadbackCannotReleaseLaterCommandCoverageOrSettleAnotherSink() {
        val before = TransferActionLog.begin("late-readback-fixture", hash, TransferActionKind.START)
        before.settled(TransferActionResult.UNCERTAIN)
        val later = TransferActionLog.begin("late-readback-fixture", hash, TransferActionKind.STOP)
        val secondSink = Memory()
        TransferActionLog.sink = secondSink
        try {
            before.settled(TransferActionResult.FOUND_PRESENT)
            TransferActionLog.finished("late-readback-fixture", hash, TransferActionKind.STOP, TransferActionResult.VERIFIED)
            assertTrue(secondSink.rows.isEmpty())
            later.settled(TransferActionResult.VERIFIED)
            TransferActionLog.finished("late-readback-fixture", hash, TransferActionKind.STOP, TransferActionResult.VERIFIED)
            assertEquals(1, secondSink.rows.size)
            assertEquals(listOf(TransferActionResult.UNCERTAIN, TransferActionResult.FOUND_PRESENT), sink.rows[0].results)
            assertEquals(listOf(TransferActionResult.VERIFIED), sink.rows[1].results)
        } finally {
            later.settled(TransferActionResult.VERIFIED)
        }
    }

    @Test fun theRealEngineReportsEachCommandOnceWithItsOrigin() {
        DesktopLibtorrent.ensureLoaded()
        val src = File(temp.newFolder("src"), "payload").apply { mkdirs() }
        File(src, "a.bin").writeBytes(ByteArray(256 * 1024) { it.toByte() })
        val torrent = TorrentBuilder().path(src).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val engine = engines.start(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        val place = temp.newFolder("dl")
        val id = (engine.addStoppedChecked(torrent, place) as LocalAddResult.AddedStopped).status.infoHash
        assertTrue(engine.addStoppedChecked(torrent, place) is LocalAddResult.Refused)
        assertEquals("an accepted choice is read back",
            LocalDiscoveryOutcome.APPLIED, engine.setDiscovery(id, dht = false, pex = false).let {
                if (it == LocalDiscoveryOutcome.APPLIED_NOT_SAVED) LocalDiscoveryOutcome.APPLIED else it })
        assertEquals(listOf(
            Triple(id, TransferActionKind.ADD, listOf(TransferActionResult.VERIFIED)),
            Triple(id, TransferActionKind.ADD, listOf(TransferActionResult.REFUSED)),
            Triple(id, TransferActionKind.OPTION, listOf(TransferActionResult.VERIFIED))),
            sink.rows.map { Triple(it.identity.lowercase(), it.kind, it.results.toList()) })
        sink.rows.clear()
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(id).outcome)
        val running = requireNotNull(engine.status(id))
        TransferActionLog.by(TransferActionOrigin.STORAGE) {
            assertEquals(LocalCommandOutcome.REFUSED, engine.pauseIfMatching(running) { false }.outcome)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pauseIfMatching(running) { true }.outcome)
        }
        assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckStopped(id).outcome)
        assertTrue(engine.removeKeepingData(id))
        assertEquals("a transfer that is gone cannot own a record", LocalCommandOutcome.NOT_FOUND, engine.pause(id).outcome)
        assertTrue(sink.rows.all { it.environment == EnvironmentSnapshots.LOCAL.value && it.identity == id })
        assertEquals(listOf(
            Triple(TransferActionKind.START, TransferActionOrigin.PERSON, listOf(TransferActionResult.VERIFIED)),
            Triple(TransferActionKind.STOP, TransferActionOrigin.STORAGE, listOf(TransferActionResult.REFUSED)),
            Triple(TransferActionKind.STOP, TransferActionOrigin.STORAGE, listOf(TransferActionResult.VERIFIED)),
            Triple(TransferActionKind.RECHECK, TransferActionOrigin.PERSON, listOf(TransferActionResult.VERIFIED)),
            Triple(TransferActionKind.REMOVE, TransferActionOrigin.PERSON, listOf(TransferActionResult.ACCEPTED))),
            sink.rows.map { Triple(it.kind, it.origin, it.results.toList()) })
    }

    @Test fun aDeviceSettingIsOneRowOfThisDeviceAndNoTransfer() {
        val journal = object : LocalPeerBlockJournal {
            var saved = emptyMap<String, Long>()
            var writable = true
            override fun read() = saved
            override fun write(blocks: Map<String, Long>) = writable.also { if (it) saved = blocks }
        }
        LocalPeerBlocks.block(null, journal, "192.0.2.7", 10_000, 1)
        journal.writable = false
        LocalPeerBlocks.unblock(null, journal, "192.0.2.7", 2)
        assertEquals(listOf(TransferActionResult.UNCERTAIN, TransferActionResult.REFUSED), sink.rows.map { it.results.single() })
        assertTrue(sink.rows.all { it.environment == EnvironmentSnapshots.LOCAL.value && it.kind == TransferActionKind.PEER_BAN &&
            it.identity == io.github.gamesbyian.chunks.rpc.ClientSettingRecord.WHOLE_CLIENT })
    }

    @Test fun aChangeToManyFilesIsOneActionAndUncertainWhenItStopsPartway() = runBlocking {
        suspend fun write(result: TransferActionResult, sends: Boolean = true) =
            TransferActionLog.remote(profile, hash, TransferActionKind.FILE_PRIORITY, { r: TransferActionResult -> r }) {
                if (sends) it()
                result
            }
        TransferActionLog.batch({ _: Unit -> true }) { repeat(600) { write(TransferActionResult.VERIFIED) } }
        assertEquals(listOf(TransferActionResult.VERIFIED), sink.rows.single().results)
        TransferActionLog.batch({ done: Boolean -> done }) { write(TransferActionResult.VERIFIED); false }
        assertEquals(listOf(TransferActionResult.UNCERTAIN), sink.rows.last().results)
        TransferActionLog.batch({ _: Unit -> true }) {
            write(TransferActionResult.ACCEPTED)
            write(TransferActionResult.VERIFIED)
        }
        assertEquals(listOf(TransferActionResult.ACCEPTED), sink.rows.last().results)
        TransferActionLog.batch({ _: Unit -> true }) { write(TransferActionResult.VERIFIED, sends = false) }
        assertEquals("a batch that sent nothing leaves no record", 3, sink.rows.size)
    }

    @Test fun aReceiptRecordsFromDispatchAndALaterReadRefinesIt() {
        val owner = ProtocolOperationReceiptOwner()
        val key = ProtocolOperationReceiptOwner.Key(profile, hash)
        owner.cancel(requireNotNull(owner.begin(key, "g", ProtocolOperationKind.START)))
        assertTrue("nothing was sent", sink.rows.isEmpty())
        val ticket = requireNotNull(owner.begin(key, "g", ProtocolOperationKind.REMOVE_DATA))
        assertTrue(owner.possibleWrite(ticket))
        assertEquals("the engine under a reviewed command adds no second row", 7, TransferActionLog.blocking(
            profile, TransferActionKind.REMOVE_DATA, { hash }, { _: Int -> TransferActionResult.VERIFIED }) { 7 })
        owner.complete(ticket, ClientOperationOutcome.Uncertain(hash, "lost"))
        assertTrue(owner.reconcile(ticket, present = false))
        val row = sink.rows.single()
        assertEquals(TransferActionKind.REMOVE_DATA, row.kind)
        assertEquals(listOf(TransferActionResult.UNCERTAIN, TransferActionResult.FOUND_ABSENT), row.results)
        assertTrue(owner.possibleWrite(requireNotNull(owner.begin(key, "g", ProtocolOperationKind.STOP))))
        assertEquals("the settled command no longer hides later ones", 2, sink.rows.size)
    }

    @Test fun rtorrentRecordsOnlyAfterItsChecksAndKeepsALostReplyUncertain() = runBlocking {
        var answers = true
        var known = hash
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/RPC2") { exchange ->
            val method = Regex("<methodName>([^<]+)<").find(exchange.requestBody.bufferedReader().readText())!!.groupValues[1]
            if (method != "d.hash" && !answers) { exchange.sendResponseHeaders(502, -1); exchange.close(); return@createContext }
            val value = if (method == "d.hash") "<string>$known</string>" else "<int>0</int>"
            val xml = "<methodResponse><params><param><value>$value</value></param></params></methodResponse>".toByteArray()
            exchange.sendResponseHeaders(200, xml.size.toLong())
            exchange.responseBody.use { it.write(xml) }
        }
        server.start()
        try {
            val remote = RTorrentRemote(RemoteCredentials("http://127.0.0.1:${server.address.port}/RPC2", "", ""))
            kotlinx.coroutines.withContext(TransferActionRule(TransferActionOrigin.SEEDING)) {
                assertEquals(LifecycleOutcome.Verified(false), remote.setStarted(hash, false))
            }
            known = "ef".repeat(20)
            assertThrows(IllegalStateException::class.java) { runBlocking { remote.setStarted(hash, true) } }
            assertEquals("a refusal before the write leaves no row", 1, sink.rows.size)
            known = hash
            answers = false
            assertEquals(LifecycleOutcome.Uncertain(true), remote.setStarted(hash, true))
            val environment = EnvironmentSnapshots.serverIdOfAliasScope(remote.addAccountScope())?.value
            assertEquals(listOf(
                Row(environment!!, hash, TransferActionKind.STOP, TransferActionOrigin.SEEDING, mutableListOf(TransferActionResult.VERIFIED)),
                Row(environment, hash, TransferActionKind.START, TransferActionOrigin.PERSON, mutableListOf(TransferActionResult.UNCERTAIN))),
                sink.rows)
            sink.broken = true
            answers = true
            assertEquals("a failing record never changes a command",
                LifecycleOutcome.Verified(false), remote.setStarted(hash, false))
        } finally { server.stop(0) }
    }
}
