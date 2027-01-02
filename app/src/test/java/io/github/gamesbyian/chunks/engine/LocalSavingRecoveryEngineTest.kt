package io.github.gamesbyian.chunks.engine

import android.database.sqlite.SQLiteDatabase
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

/** Real libtorrent and real SQLite: one interrupted transaction, other transfers on the same engine, and a restart. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalSavingRecoveryEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    private lateinit var state: File
    private lateinit var payload: File

    @Before fun prepare() {
        DesktopLibtorrent.ensureLoaded()
        state = temp.newFolder("state")
        payload = temp.newFolder("payload")
    }
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(checkpointEvery: Long = 0) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        stateDirectory = state, resumeCheckpointIntervalMs = checkpointEvery)).also { it.start(); engines += it }

    private fun torrent(name: String, fill: Int, hybrid: Boolean = false): ByteArray {
        val file = File(payload, name).apply { writeBytes(ByteArray(40_000) { fill.toByte() }) }
        return TorrentBuilder().path(file).pieceSize(16384).apply { if (!hybrid) flags(TorrentBuilder.V1_ONLY) }
            .generate().entry().bencode()
    }
    private fun LocalTorrentEngine.add(bytes: ByteArray) =
        (addStoppedChecked(bytes, payload) as LocalAddResult.AddedStopped).status

    private fun sql(use: (SQLiteDatabase) -> Unit) = SQLiteDatabase.openDatabase(
        File(File(state, LocalResumeDatabase.DIRECTORY), LocalResumeDatabase.DATABASE).path, null,
        SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use(use)

    /** One more [phase] record for [hash] (any hash when null) aborts, as an interrupted write would. */
    private fun interrupt(phase: String, hash: String? = null) = sql {
        it.execSQL("CREATE TRIGGER interrupted BEFORE INSERT ON resumes WHEN NEW.phase='$phase'" +
            (if (hash == null) "" else " AND NEW.hash='$hash'") + " BEGIN SELECT RAISE(ABORT, 'interrupted'); END")
    }
    private fun repair() = sql { it.execSQL("DROP TRIGGER interrupted") }
    private fun stored(hash: String): Pair<String, Long>? {
        var found: Pair<String, Long>? = null
        sql { db -> db.rawQuery("SELECT phase, revision FROM resumes WHERE hash=?", arrayOf(hash)).use {
            if (it.moveToFirst()) found = it.getString(0) to it.getLong(1)
        } }
        return found
    }
    private fun await(what: String, ready: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000L
        while (!ready()) { check(System.nanoTime() < end) { what }; Thread.sleep(20) }
    }

    @Test fun oneInterruptedCheckpointStopsNeitherTheOtherTransferNorLaterSaves() {
        val first: String; val second: String
        engine().also { engine ->
            first = engine.add(torrent("first.bin", 1)).infoHash
            second = engine.add(torrent("second.bin", 2)).infoHash
            assertEquals(2, engine.saveResumeData())
            val before = stored(second)
            assertNull(engine.savingProblem)

            interrupt("SAVED", first)
            engine.recheckRegistration(engine.status(first)!!)
            await("the interrupted save is noticed") { engine.saveResumeData(500); engine.savingProblem != null }
            val problem = engine.savingProblem!!
            assertNotNull("The last confirmed save stays known", problem.lastConfirmedAt)
            assertTrue(problem.retrying)
            // The transfers stay readable and controllable, and a new Add says why it cannot be kept.
            assertEquals(setOf(first, second), engine.baseInventory().orEmpty().map { it.infoHash }.toSet())
            assertFalse(engine.status(second)!!.identityUnresolved)
            val refused = engine.addStoppedChecked(torrent("third.bin", 3), payload) as LocalAddResult.Refused
            assertTrue(refused.reason, refused.reason.contains("not saving"))
            assertFalse("Remove is not half done", engine.removeKeepingData(second))
            assertNotNull(engine.status(second))
            assertFalse("Still interrupted", engine.recoverSaving())
            assertNotNull(engine.savingProblem)

            repair()
            assertTrue(engine.recoverSaving())
            await("both transfers are saved afresh") { engine.savingProblem == null }
            assertEquals(2, engine.saveResumeData())
            assertEquals("SAVED", stored(first)!!.first)
            assertTrue(stored(second)!!.second >= before!!.second)
            assertTrue(engine.addStoppedChecked(torrent("third.bin", 3), payload) is LocalAddResult.AddedStopped)
            assertTrue(engine.removeKeepingData(second))
            engine.close()
        }
        engine().also { reopened ->
            assertEquals(emptyList<String>(), reopened.restoreProblems)
            val rows = reopened.baseInventory().orEmpty()
            assertEquals(2, rows.size)
            assertTrue(rows.any { it.infoHash == first })
            assertFalse("No resurrection", rows.any { it.infoHash == second })
            assertArrayEquals(ByteArray(40_000) { 2 }, File(payload, "second.bin").readBytes())
        }
    }

    @Test fun aRecoveryDoesNotHideATransferThatOnlyARestartCanSettle() {
        val engine = engine()
        val first = engine.add(torrent("first.bin", 1)).infoHash
        val second = engine.add(torrent("second.bin", 2)).infoHash
        interrupt("SAVED", first)
        await("the interrupted save is noticed") { engine.saveResumeData(500); engine.savingProblem != null }
        val layouts = LocalTorrentEngine::class.java.getDeclaredField("layouts").apply { isAccessible = true }
        (layouts.get(engine) as LocalFileLayouts).saveFailed(second)
        repair()
        assertTrue(engine.recoverSaving())
        await("the other transfer is saved afresh") { engine.savingProblem?.lastConfirmedAt == null }
        assertEquals(LocalSavingProblem(null, retrying = false, needRestart = 1), engine.savingProblem)
    }

    /** Stopping the engine joins the alert thread while it holds the engine's lock, so a save may never want that lock. */
    @Test fun aSaveIsStoredWhileAnotherCommandHoldsTheEngine() {
        val engine = engine()
        val hash = engine.add(torrent("first.bin", 1)).infoHash
        assertEquals(1, engine.saveResumeData())
        val before = stored(hash)!!.second
        synchronized(engine) {
            engine.recheckRegistration(engine.status(hash)!!)
            assertTrue("nothing to save", engine.saveResumeDataFor(hash, 10_000))
        }
        assertTrue(stored(hash)!!.second > before)
    }

    @Test fun anInterruptedRetirementIsFinishedOnceAndItsNeighbourKeepsSaving() {
        engine().also { engine ->
            val removed = engine.add(torrent("removed.bin", 1)).infoHash
            val kept = engine.add(torrent("kept.bin", 2)).infoHash
            interrupt("REMOVED", removed)
            assertFalse("The removal is not confirmed", engine.removeKeepingData(removed))
            assertNull("It has left the session", engine.status(removed))
            assertEquals("REMOVE_INTENT", stored(removed)!!.first)
            assertNotNull(engine.savingProblem)
            repair()
            assertTrue(engine.recoverSaving())
            assertEquals("REMOVED", stored(removed)!!.first)
            await("the neighbour is saved afresh") { engine.savingProblem == null }
            assertEquals(1, engine.saveResumeData())
            assertEquals("SAVED", stored(kept)!!.first)
            await("the old native job drains") { engine.retiredNativeHandleDrained(removed) }
            assertTrue(engine.addStoppedChecked(torrent("removed.bin", 1), payload) is LocalAddResult.AddedStopped)
            engine.close()
        }
        assertEquals(2, engine().baseInventory().orEmpty().size)
    }

    @Test fun anInterruptedReviewedRegistrationIsWithdrawnAndNoLongerBlocksEveryAdd() {
        engine().also { engine ->
            val bytes = torrent("hybrid.bin", 4, hybrid = true)
            val identity = TorrentMetainfoReader.inspectV2(bytes).identity
            val key = identity.legacyLocator()
            interrupt("SAVED", key)
            assertTrue(runCatching { engine.addStoppedChecked(bytes, payload, identity) }.exceptionOrNull() is java.io.IOException)
            repair()
            assertTrue(engine.recoverSaving())
            assertNull(stored(key))
            assertNull(engine.status(key))
            assertTrue(engine.addStoppedChecked(torrent("other.bin", 5), payload) is LocalAddResult.AddedStopped)
            // Nobody removed anything here, so a refusal before libtorrent lets go must not say so.
            await("the withdrawn native job drains") {
                when (val again = engine.addStoppedChecked(bytes, payload, identity)) {
                    is LocalAddResult.AddedStopped -> true
                    is LocalAddResult.Refused -> false.also {
                        assertTrue(again.reason, again.reason.startsWith("An earlier Add of this torrent could not be saved"))
                    }
                    else -> error("$again")
                }
            }
            assertArrayEquals(ByteArray(40_000) { 4 }, File(payload, "hybrid.bin").readBytes())
        }
    }

    @Test fun savingRecoversByItself() {
        val engine = engine(checkpointEvery = 200)
        val hash = engine.add(torrent("alone.bin", 6)).infoHash
        interrupt("SAVED", hash)
        engine.recheckRegistration(engine.status(hash)!!)
        await("the interrupted save is noticed") { engine.saveResumeData(500); engine.savingProblem != null }
        repair()
        await("no one had to ask") { engine.savingProblem == null }
        assertEquals("SAVED", stored(hash)!!.first)
    }
}
