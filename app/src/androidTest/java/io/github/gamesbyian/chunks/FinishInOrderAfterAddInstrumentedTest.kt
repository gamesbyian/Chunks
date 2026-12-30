package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalPendingDefinition
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

/** The Add-review option on the real native engine: policy + first step while still stopped. */
@RunWith(AndroidJUnit4::class)
class FinishInOrderAfterAddInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var work: File
    private var engine: LocalTorrentEngine? = null
    private var owner: String? = null

    @Before fun setUp() { work = File(context.filesDir, "fio-add-test").apply { deleteRecursively(); mkdirs() } }
    @After fun tearDown() {
        owner?.let { FinishInOrderStore(context).remove(it) }
        engine?.close(); work.deleteRecursively()
    }

    @Test fun addReviewOptionPrioritisesTheFirstEpisodeBeforeStart() = runBlocking {
        val season = File(work, "Season 1").apply { mkdirs() }
        for (n in 3 downTo 1) File(season, "Public S01E0$n.mkv").writeBytes(ByteArray(32 * 1024) { (n + it).toByte() })
        val bytes = TorrentBuilder().path(season).pieceSize(16 * 1024).generate().entry().bencode()
        val target = File(work, "target").apply { mkdirs() }
        val identity = TorrentMetainfoReader.inspectV2(bytes).identity
        assertNotNull(identity.v1)
        val store = FinishInOrderStore(context)
        // The raw hybrid has metadata but no durable dual-digest binding. A locator
        // alone must never gain a policy or authorize native priority changes.
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { raw ->
            raw.start()
            val row = (raw.addStopped(bytes, File(work, "raw").apply { mkdirs() }) as LocalAddResult.AddedStopped).status
            assertTrue(row.metadataKnown && row.identityUnresolved)
            val before = requireNotNull(raw.files(row.infoHash)).map { it.priority }
            assertTrue(enableFinishInOrderAfterAdd(context, raw, row).contains("Confirm the transfer identity"))
            assertEquals(before, requireNotNull(raw.files(row.infoHash)).map { it.priority })
            assertNull(store.get(row.infoHash))
            assertNull(store.get(identity.encode()))
        }
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = File(work, "state").apply { mkdirs() })).also { it.start(); engine = it }
        val added = local.addStoppedChecked(bytes, target, identity) as LocalAddResult.AddedStopped
        assertEquals(identity, added.status.verifiedV2Identity)
        owner = identity.encode()
        val note = enableFinishInOrderAfterAdd(context, local, added.status)
        assertTrue(note, note.startsWith("Finish in Order is on for 3 files"))
        val files = requireNotNull(local.files(added.status.infoHash)).associateBy { it.path.substringAfterLast('/') }
        assertEquals(7, files.getValue("Public S01E01.mkv").priority)
        assertEquals(4, files.getValue("Public S01E02.mkv").priority)
        assertEquals(1, files.getValue("Public S01E03.mkv").priority)
        assertTrue("still stopped", requireNotNull(local.status(added.status.infoHash)).stopped)
        assertNotNull(store.get(identity.encode()))
        assertNull(store.get(added.status.infoHash))
    }

    @Test fun magnetRequestIsSetUpOnTheFirstTickAfterTheFileListExists() {
        val season = File(work, "Season 2").apply { mkdirs() }
        for (n in 1..3) File(season, "Public S02E0$n.mkv").writeBytes(ByteArray(32 * 1024) { (n * 7 + it).toByte() })
        val bytes = TorrentBuilder().path(season).pieceSize(16 * 1024).generate().entry().bencode()
        val target = File(work, "target2").apply { mkdirs() }
        val shared = LocalEngineHolder.get(context)
        val identity = TorrentMetainfoReader.inspectV2(bytes).identity
        val store = FinishInOrderStore(context)
        val locator = requireNotNull(identity.v1)
        val fullV2 = requireNotNull(identity.v2)
        val orderId = "1".repeat(32)
        val magnet = "magnet:?xt=urn:btih:$locator&xt=urn:btmh:1220$fullV2"
        assertTrue(shared.addMagnet(magnet, target, orderId = orderId) is LocalAddResult.FetchingMetadata)
        val request = "$orderId|${identity.encode()}"
        owner = identity.encode()
        try {
            assertTrue(store.requestAfterMetadata(locator, fullV2, orderId))
            assertEquals(LocalCommandOutcome.VERIFIED, shared.pause(locator).outcome)
            FinishInOrderController.tick(context, shared, shared.policyInventory())
            assertNull(store.get(identity.encode()))
            assertTrue(locator in store.afterMetadataRequests())

            val pending = requireNotNull(shared.status(locator))
            val definition = requireNotNull(
                LocalPendingDefinition.review(shared, locator, pending.nativeReviewToken, pending.savePath, bytes)
            )
            assertEquals(LocalCommandOutcome.VERIFIED, shared.supplyPendingDocument(definition) { true })
            assertEquals(orderId, shared.orderCheckpoint(requireNotNull(shared.exactStatus(identity)))?.confirmedId)
            FinishInOrderController.tick(context, shared, shared.policyInventory())
            assertNotNull("policy created once metadata is known", store.get(identity.encode()))
            assertNull(store.get(locator))
            assertTrue(store.afterMetadataRequests().isEmpty())
            val first = requireNotNull(shared.files(locator))
                .single { it.path.endsWith("Public S02E01.mkv") }
            assertEquals(7, first.priority)
        } finally {
            store.clearAfterMetadata(request)
            shared.removeKeepingData(locator)
        }
    }
}
