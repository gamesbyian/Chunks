package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

class LocalFolderIdentityInstrumentedTest {
    @Test fun stoppedPureV2FindMoveAndColdRecovery() = verify(hybrid = false)

    @Test fun stoppedHybridFindMoveAndColdRecovery() = verify(hybrid = true)

    private fun verify(hybrid: Boolean) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "folder-owner").toFile().canonicalFile
        try {
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            val places = File(root, "places").apply { check(mkdir()) }
            val from = File(places, "original").apply { check(mkdir()) }
            val found = File(places, "moved")
            val to = File(places, "destination").apply { check(mkdir()) }
            val bytes = ByteArray(65_539).also { java.util.Random(29).nextBytes(it) }
            val name = "video.bin"
            val source = File(from, name).apply { writeBytes(bytes) }
            val metadata = TorrentBuilder().path(source).pieceSize(16_384)
                .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val identity = TorrentMetainfoReader.inspectV2(metadata).identity
            val locator = identity.legacyLocator()
            val digest = requireNotNull(identity.v2)
            val wrong = identity.copy(v2 = digest.dropLast(1) + if (digest.last() == 'a') "b" else "a")
            assertEquals(locator, wrong.legacyLocator())
            val history = LocalFolderHistory(root)
            val copy = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val row = (engine.addStoppedChecked(metadata, from, identity) as LocalAddResult.AddedStopped).status
                val owner = LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
                assertEquals(1_000_000, engine.recheckRegistration(row).status?.progressPpm)
                assertTrue(engine.flushCompletedForLibraryRead(locator))
                assertTrue(from.renameTo(found))
                assertNull(engine.findFolder(locator, listOf(places), { false }, owner.copy(identity = wrong)))
                val scan = engine.findFolder(locator, listOf(places), { false }, owner) as LocalMovedFolderFinder.Result.Found
                val candidate = scan.candidates.single()
                val review = requireNotNull(candidate.rebindReview)
                assertEquals(identity, review.identity)
                assertTrue(engine.rebindMovedFolder(locator, candidate.copy(rebindReview = review.copy(identity = wrong)))
                    is LocalMovedFolderRebind.Refused)
                assertEquals(from.path, engine.status(locator)?.savePath)
                val moved = history.switch(candidate, false) { engine.rebindMovedFolder(locator, candidate) } as LocalMovedFolderRebind.Rebound
                assertTrue(moved.persisted && moved.untouched)
                assertEquals(1_000_000, engine.recheckRebound(candidate).status?.progressPpm)
                val current = owner.copy(place = found.path)
                for (stale in listOf(owner, current.copy(identity = wrong), current.copy(token = "retired"))) {
                    assertNull(engine.copyReviewedPayload(locator, to, { false }, {}, stale).first)
                    assertTrue(requireNotNull(to.list()).isEmpty())
                }
                val made = requireNotNull(history.copy(current, to) {
                    engine.copyReviewedPayload(locator, to, { false }, {}, current)
                }.first)
                assertArrayEquals(bytes, File(to, name).readBytes())
                val switched = history.switch(made.candidate, true) { engine.switchToCopy(made) } as LocalMovedFolderRebind.Rebound
                assertTrue(switched.persisted && switched.untouched)
                assertEquals(1_000_000, engine.recheckRebound(made.candidate).status?.progressPpm)
                val approval = requireNotNull(made.candidate.rebindReview)
                val mismatch = made.copy(candidate = made.candidate.copy(rebindReview = approval.copy(identity = wrong)))
                assertTrue(engine.removeOriginalFiles(mismatch) is LocalOriginalRemoval.Refused)
                assertArrayEquals(bytes, File(found, name).readBytes())
                assertTrue(engine.saveResumeDataFor(locator))
                made
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val observed = requireNotNull(engine.exactStatus(identity))
                assertTrue(observed.stopped)
                assertEquals(to.path, observed.savePath)
                val current = LocalFolderOwner(identity, observed.nativeReviewToken, observed.savePath)
                val records = LocalFolderHistory(root).review(current, engine)
                assertEquals(3, records.size)
                assertTrue(records.all { "Earlier registration" in it })
                assertEquals(2, records.count { "Currently at the destination" in it })
                assertTrue(LocalFolderHistory(root).read(current.copy(identity = wrong)).isEmpty())
                assertTrue(history.remove(copy) { engine.removeOriginalFiles(copy) } is LocalOriginalRemoval.Refused)
                assertTrue(history.read(current).any { "Remove originals. Refused." in it })
                assertEquals(1_000_000, engine.recheckRegistration(observed).status?.progressPpm)
                assertArrayEquals(bytes, File(found, name).readBytes())
                assertArrayEquals(bytes, File(to, name).readBytes())
            }
        } finally { check(root.deleteRecursively()) }
    }
}
