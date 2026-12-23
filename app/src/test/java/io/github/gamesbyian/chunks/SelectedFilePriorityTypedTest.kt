package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.ResumeHostOsShadow
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.UnifiedTransferKey
import io.github.gamesbyian.chunks.rpc.ClientFilePriority
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** O202 for v2 and hybrid jobs, over the real engine and the resume database that pure v2 registration needs. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class SelectedFilePriorityTypedTest {
    @get:Rule val temp = TemporaryFolder()
    private var engine: LocalTorrentEngine? = null

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engine?.close() }

    @Test fun aV2OrHybridJobOnThisDeviceChangesOnlyUnderItsOwnVerifiedIdentity() = runBlocking {
        val save = temp.newFolder("typed").canonicalFile
        val live = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).also { it.start(); engine = it }
        for (pure in listOf(true, false)) {
            val folder = File(temp.newFolder("source-$pure"), if (pure) "pure" else "hybrid").apply { mkdir() }
            for (name in listOf("one.mkv", "two.mkv", "notes.txt"))
                File(folder, name).writeBytes((name + pure).toByteArray().copyOf(40_000))
            val torrent = TorrentBuilder().path(folder).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(torrent).identity
            assertTrue(live.addStoppedChecked(torrent, save, id) is LocalAddResult.AddedStopped)
            val key = UnifiedTransferKey.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(live.exactStatus(id)))
            assertEquals(id, key.identity)
            fun find() = runBlocking {
                (SelectedFileSearch.scan("", listOf(SelectedFileSearch.Target(key, "Device", "typed", false,
                    read = { requireNotNull(live.readSearchFiles(id, 100)).map { LocalTorrentClient.fileOf(it) } }, authorized = { true })),
                    { true }, filters = SelectedFileSearch.Filters(extension = "mkv")) as SelectedFileSearch.Outcome.Observed).result.matches
            }
            val receipts = ProtocolOperationReceiptOwner()
            val places = object : LocalClientPlaces {
                override fun defaultDirectory() = save.path
                override fun resolve(directory: String?) = save
            }
            fun change(verified: TorrentIdentity?, files: List<SelectedFileSearch.Match>) = runBlocking {
                val results = ArrayList<SelectedFilePriority.FileResult>()
                SelectedFilePriority.apply(files, ClientFilePriority.HIGH, mapOf(key to SelectedFilePriority.Writer("s", { true }) {
                    ClientOperations(LocalTorrentClient({ live }, places = places, fence = LocalWriteFence.singleWriter, verified = verified), 20, 50) }), receipts) { results += it }
                results.map { it.state }.distinct()
            }
            val files = find()
            assertEquals(2, files.size)
            // Neither a v1 view of the same locator nor another identity may change it.
            assertEquals(listOf(SelectedFilePriority.State.REFUSED), change(null, files))
            assertEquals(listOf(SelectedFilePriority.State.REFUSED),
                change(id.copy(v2 = requireNotNull(id.v2).reversed()), files))
            assertEquals(setOf(ClientFilePriority.NORMAL), find().map { it.priority }.toSet())
            assertEquals(listOf(SelectedFilePriority.State.CHANGED), change(id, files))
            assertEquals(setOf(ClientFilePriority.HIGH), find().map { it.priority }.toSet())
            assertEquals("The unchosen file is untouched", 4,
                requireNotNull(live.files(key.displayedClientId)).single { it.path.endsWith("notes.txt") }.priority)
            // A lost reply holds only this job, and a fresh read of this exact registration settles it.
            val held = requireNotNull(receipts.begin(ProtocolOperationReceiptOwner.Key(key.environment.value, key.storedIdentity()),
                "s", ProtocolOperationKind.FILE_PRIORITIES))
            assertTrue(receipts.possibleWrite(held))
            receipts.complete(held, ClientOperationOutcome.Uncertain(key.infoHash, "lost"))
            assertTrue(checkLocalStartReceipt(receipts, held, key, requireNotNull(live.exactStatus(id)).nativeReviewToken, live) { true })
        }
    }
}
