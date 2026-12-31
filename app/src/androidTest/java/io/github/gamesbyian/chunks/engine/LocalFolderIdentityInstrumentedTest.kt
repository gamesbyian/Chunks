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

    @Test fun interruptedShareExitKeepsExactChoicesAcrossColdHybridRestarts() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "share-choices").toFile().canonicalFile
        try {
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"),
                enableDht = false, enableLsd = false)
            val file = File(root, "video.bin").apply { writeBytes(ByteArray(65_536) { 42 }) }
            val metadata = TorrentBuilder().path(file).pieceSize(16_384).generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(metadata).identity
            val key = requireNotNull(id.v1)
            assertNotNull(id.v2)
            val place = File(root, "payload").apply { check(mkdir()) }
            val record = File(root, "state-share-mode/$key.share")
            val saved = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val row = (engine.addStoppedChecked(metadata, place, id) as LocalAddResult.AddedStopped).status
                assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(key, engine.files(key)!!.single(), 1))
                assertEquals(LocalShareModeOutcome.ENTERED, engine.enterShareMode(requireNotNull(engine.exactStatus(id))))
                assertEquals(LocalShareModeStatus(true, true, true), engine.shareMode(key))
                @Suppress("UNCHECKED_CAST")
                val handles = LocalTorrentEngine::class.java.getDeclaredField("handles").apply { isAccessible = true }
                    .get(engine) as Map<String, org.libtorrent4j.TorrentHandle>
                handles.getValue(row.infoHash).unsetFlags(org.libtorrent4j.TorrentFlags.SHARE_MODE)
                assertTrue(engine.saveResumeDataFor(key))
                record.readBytes()
            }
            val original = File(root, "original")
            assertTrue(record.renameTo(original))
            Files.createSymbolicLink(record.toPath(), original.toPath())
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val held = requireNotNull(engine.exactStatus(id))
                assertTrue(held.stopped)
                assertEquals(LocalShareModeStatus(false, false, true), engine.shareMode(key))
                assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(held).outcome)
                assertEquals(LocalShareModeOutcome.NO_RECORD, engine.exitShareMode(held))
                assertArrayEquals(saved, original.readBytes())
                assertTrue(Files.isSymbolicLink(record.toPath()))
                assertTrue(record.delete())
                assertTrue(original.renameTo(record))
                assertEquals(LocalShareModeOutcome.EXITED, engine.exitShareMode(held))
                assertFalse(record.exists())
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
                assertEquals(LocalShareModeStatus(false, false, true), engine.shareMode(key))
                assertEquals(1, engine.files(key)!!.single().priority)
            }
            assertFalse(File(place, "video.bin").exists())
        } finally {
            root.deleteRecursively()
        }
    }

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

    @Test fun pureV2RenameAndConflictingColdIntent() = rename(false)
    @Test fun hybridRenameAndConflictingColdIntent() = rename(true)

    @Test fun pureV2RestoresTheOriginalNameThenVerifiesItCold() = rename(false, true)
    @Test fun hybridRestoresTheOriginalNameThenVerifiesItCold() = rename(true, true)

    private fun rename(hybrid: Boolean, restore: Boolean = false) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "rename-owner").toFile().canonicalFile
        try {
            val state = File(root, "state")
            val place = File(root, "files").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                stateDirectory = state, fileRenameRoots = { listOf(root) })
            val bytes = ByteArray(65539).also { java.util.Random(91).nextBytes(it) }
            val before = File(place, "before.bin").apply { writeBytes(bytes) }
            val after = File(place, "after.bin")
            val torrent = TorrentBuilder().path(before).pieceSize(16384)
                .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val identity = TorrentMetainfoReader.inspectV2(torrent).identity
            val locator = identity.legacyLocator()
            val moved = File(root, "moved")
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(engine.addStoppedChecked(torrent, place, identity) is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(locator).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (engine.exactStatus(identity)?.state != LocalTransferState.SEEDING) {
                    assertTrue("seed not ready", System.nanoTime() < end)
                    Thread.sleep(100)
                }
                assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(locator).outcome)
                val row = requireNotNull(engine.exactStatus(identity))
                val file = requireNotNull(engine.files(locator)).single { it.index == 0 }
                val owner = LocalFolderOwner(identity, row.nativeReviewToken, row.savePath)
                val reviewed = requireNotNull(LocalRenameSource.capture(owner, file))
                val held = File(root, "held.bin")
                Files.move(before.toPath(), held.toPath())
                before.writeBytes(bytes)
                assertTrue(engine.renameFile(reviewed, after.name) is LocalFileRelink.Refused)
                assertArrayEquals(bytes, before.readBytes())
                assertArrayEquals(bytes, held.readBytes())
                assertFalse(after.exists())
                check(before.delete())
                Files.move(held.toPath(), before.toPath())
                val result = engine.renameFile(requireNotNull(LocalRenameSource.capture(owner, file)), after.name)
                assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
                assertArrayEquals(bytes, after.readBytes())
                assertFalse(before.exists())
                assertTrue(engine.saveResumeDataFor(locator))
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val restored = requireNotNull(engine.exactStatus(identity))
                assertEquals(after.name, engine.files(locator)!!.first { it.index == 0 }.path)
                assertEquals(1_000_000, engine.recheckRegistration(restored).status?.progressPpm)
                if (restore) {
                    val owner = LocalFolderOwner(identity, restored.nativeReviewToken, restored.savePath)
                    assertEquals(mapOf(0 to before.name), engine.originalNamesForRename(owner))
                    val file = requireNotNull(engine.files(locator)).single { it.index == 0 }
                    val source = requireNotNull(LocalRenameSource.capture(owner, file))
                    val returned = engine.renameFile(source, before.name)
                    assertTrue("$returned", returned is LocalFileRelink.Relinked && returned.verified)
                    assertTrue(engine.saveResumeDataFor(locator))
                    // A return has no native rename entries but still binds the original inode.
                    val copy = File(root, "copy").apply { check(mkdir()) }
                    assertNull(engine.copyStoppedPayload(locator, copy).first)
                    assertTrue(requireNotNull(copy.list()).isEmpty())
                    assertTrue(place.renameTo(moved))
                    val original = File(moved, before.name)
                    val saved = File(root, "original")
                    Files.move(original.toPath(), saved.toPath())
                    original.writeBytes(bytes)
                    fun find() = (engine.findMovedFolder(locator, listOf(moved)) as LocalMovedFolderFinder.Result.Found)
                        .candidates.single()
                    assertTrue(engine.rebindMovedFolder(locator, find()) is LocalMovedFolderRebind.Refused)
                    assertTrue(original.delete())
                    Files.move(saved.toPath(), original.toPath())
                    val candidate = find()
                    val switched = engine.rebindMovedFolder(locator, candidate)
                    assertTrue("$switched", switched is LocalMovedFolderRebind.Rebound && switched.persisted && switched.untouched)
                    assertEquals(LocalCommandOutcome.REFUSED, engine.resume(locator).outcome)
                }
            }
            if (restore) {
                LocalTorrentEngine(config).use { cold ->
                    cold.start()
                    val row = requireNotNull(cold.exactStatus(identity))
                    assertTrue(row.stopped)
                    assertEquals(LocalCommandOutcome.REFUSED, cold.resume(locator).outcome)
                    assertEquals(before.name, cold.files(locator)!!.first { it.index == 0 }.path)
                    assertEquals(1_000_000, cold.recheckRegistration(row).status?.progressPpm)
                    assertEquals(moved.path, row.savePath)
                    assertArrayEquals(bytes, File(moved, before.name).readBytes())
                    assertFalse(File(moved, after.name).exists())
                    assertEquals(LocalCommandOutcome.VERIFIED, cold.resume(locator).outcome)
                }
                return
            }
            val journal = LocalRenameJournal(File(state, "file-renames"))
            val digest = requireNotNull(identity.v2)
            val wrong = identity.copy(v2 = digest.dropLast(1) + if (digest.last() == 'a') "b" else "a")
            assertEquals(locator, wrong.legacyLocator())
            val intent = LocalRenameJournal.Entry(0, after.name, before.name,
                requireNotNull(LocalExclusiveRename.observe(after.toPath())).identity,
                requireNotNull(LocalExclusiveRename.folder(place.toPath())), wrong)
            assertTrue(journal.write(locator, intent))
            assertTrue(after.renameTo(before))
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertEquals(LocalCommandOutcome.REFUSED, engine.resume(locator).outcome)
                assertEquals(LocalRenameJournal.FileEntries(listOf(intent), intent.owner), journal.read(locator))
                assertFalse(after.exists())
                assertArrayEquals(bytes, before.readBytes())
            }
        } finally { check(root.deleteRecursively()) }
    }
}
