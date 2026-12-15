package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.LocalClientPlaces
import io.github.gamesbyian.chunks.LocalTorrentClient
import io.github.gamesbyian.chunks.ProtocolOperationKind
import io.github.gamesbyian.chunks.ProtocolOperationReceiptOwner
import io.github.gamesbyian.chunks.ProtocolReceiptCheck
import io.github.gamesbyian.chunks.checkRetainedProtocolReceipt
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalReceiptIdentityInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun legacyReceiptsCannotSettleFromHybridOrTruncatedV2Locators() = runBlocking {
        val source = temp.newFolder("definitions")
        val folder = temp.newFolder("downloads")
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val jobs = (0..2).map { i ->
                val file = File(source, "file-$i.bin").apply { writeBytes(ByteArray(33_000) { i.toByte() }) }
                val bytes = TorrentBuilder().path(file).pieceSize(16_384).apply {
                    if (i == 0) flags(TorrentBuilder.V1_ONLY)
                    if (i == 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val added = if (i == 0) engine.addStoppedChecked(bytes, folder)
                    else engine.addStoppedChecked(bytes, folder, TorrentMetainfoReader.inspectV2(bytes).identity)
                (added as LocalAddResult.AddedStopped).status
            }
            val hybrid = requireNotNull(jobs[1].verifiedV2Identity)
            val pure = requireNotNull(jobs[2].verifiedV2Identity)
            val operations = ClientOperations(LocalTorrentClient(engine = { engine }, places = object : LocalClientPlaces {
                override fun defaultDirectory(): String? = null
                override fun resolve(directory: String?): File? = error("No Add")
            }))
            suspend fun checkReceipt(hash: String, expected: ProtocolReceiptCheck,
                                     profile: String = EnvironmentSnapshots.LOCAL.value) {
                val owner = ProtocolOperationReceiptOwner()
                val key = ProtocolOperationReceiptOwner.Key(profile, hash)
                val ticket = requireNotNull(owner.begin(key, "earlier", ProtocolOperationKind.STOP))
                assertTrue(owner.possibleWrite(ticket))
                owner.cancel(ticket)
                val receipt = requireNotNull(owner.receipt(key))
                assertEquals(expected, checkRetainedProtocolReceipt(owner, receipt, operations) { true })
                assertEquals(expected != ProtocolReceiptCheck.RELEASED, owner.blocksWrite(key))
            }
            checkReceipt(requireNotNull(hybrid.v1), ProtocolReceiptCheck.READ_FAILED)
            checkReceipt(requireNotNull(hybrid.v2).take(40), ProtocolReceiptCheck.READ_FAILED)
            checkReceipt(requireNotNull(pure.v2).take(40), ProtocolReceiptCheck.READ_FAILED)
            checkReceipt(jobs[0].infoHash, ProtocolReceiptCheck.NOT_CHECKABLE, "another-profile")
            checkReceipt(jobs[0].infoHash, ProtocolReceiptCheck.RELEASED)
            checkReceipt("f".repeat(40), ProtocolReceiptCheck.RELEASED)
            checkReceipt(hybrid.encode(), ProtocolReceiptCheck.RELEASED)
            checkReceipt(requireNotNull(pure.v2), ProtocolReceiptCheck.RELEASED)
            for ((full, locator) in listOf(hybrid.encode() to requireNotNull(hybrid.v1),
                requireNotNull(pure.v2) to requireNotNull(pure.v2).take(40))) {
                verifyDurableReadback(operations, full, locator)
            }
            assertEquals(jobs.map { it.nativeReviewToken }.toSet(), engine.list().map { it.nativeReviewToken }.toSet())
        }
    }

    private suspend fun verifyDurableReadback(operations: ClientOperations, full: String, locator: String) {
        val journal = object : ProtocolOperationReceiptOwner.Journal {
            var stored = emptyList<ProtocolOperationReceiptOwner.Persisted>()
            var failClear = false
            override fun load() = stored
            override fun save(entries: List<ProtocolOperationReceiptOwner.Persisted>): Boolean {
                if (failClear && entries.isEmpty()) return false
                stored = entries
                return true
            }
        }
        val key = ProtocolOperationReceiptOwner.Key(EnvironmentSnapshots.LOCAL.value, full)
        val alias = key.copy(hash = locator)
        val first = ProtocolOperationReceiptOwner().apply { attach(journal) }
        assertTrue(first.possibleWrite(requireNotNull(first.begin(key, "first", ProtocolOperationKind.STOP))))
        val restored = ProtocolOperationReceiptOwner().apply { attach(journal) }
        val receipt = requireNotNull(restored.receipt(key))
        journal.failClear = true
        assertEquals(ProtocolReceiptCheck.SAVE_FAILED,
            checkRetainedProtocolReceipt(restored, receipt, operations) { true })
        assertSame(receipt, restored.receipt(key))
        assertEquals(full, journal.load().single().hash)
        assertNull(restored.receipt(alias))
        assertNull(restored.begin(alias, "next", ProtocolOperationKind.START))
        assertNull(restored.reservePolicy(key.profileId, locator, ProtocolOperationKind.SMART_SEEDING))
        journal.failClear = false
        assertEquals(ProtocolReceiptCheck.RELEASED,
            checkRetainedProtocolReceipt(restored, receipt, operations) { true })
        assertFalse(restored.blocksWrite(alias))
        assertTrue(journal.load().isEmpty())
        assertFalse(ProtocolOperationReceiptOwner().apply { attach(journal) }.blocksWrite(key))
    }
}
