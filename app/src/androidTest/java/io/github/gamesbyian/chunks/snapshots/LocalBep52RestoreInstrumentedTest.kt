package io.github.gamesbyian.chunks.snapshots

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore.Outcome
import io.github.gamesbyian.chunks.snapshots.LocalBep52Restore.Finding
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentBuilder

class LocalBep52RestoreInstrumentedTest {
    private class Journal(val loseResult: Boolean) : SnapshotRestoreJournalV1.Store {
        val records = mutableMapOf<String, String>()
        var attempts = 0
        override fun read(key: String) = records[key]
        override fun compareAndCommit(key: String, expected: String?, value: String): Boolean {
            attempts++
            if (records[key] != expected || loseResult && expected != null) return false
            records[key] = value
            return true
        }
    }

    @Test fun pureV2RestoreIsStoppedAndCannotReplayOnAnEmptyInventory() = checkRestore(true)
    @Test fun hybridLostReceiptChecksTheColdRegistrationWithoutReplay() = checkRestore(false)

    @Test fun mixedGroupPreflightsEveryItemAndUsesTheSingleRestoreReceipts() = mixedGroup(false)
    @Test fun lostFirstReceiptNeverDispatchesTheSecondOrRestartsTheFirst() = mixedGroup(true)

    @Test fun cancellationBetweenRegistrationsKeepsTheFirstAndDoesNotJournalTheNext() =
        mixedGroup(lose = false, cancelAfterFirst = true)

    private fun mixedGroup(lose: Boolean, cancelAfterFirst: Boolean = false) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "group").toFile().canonicalFile
        try {
            val definitions = listOf("pure.bin", "hybrid.bin").associateWith { name ->
                val file = File(root, name).apply { writeBytes(ByteArray(65_539) { it.toByte() }) }
                TorrentBuilder().path(file).pieceSize(16_384)
                    .apply { if (name == "pure.bin") flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            }
            val statuses = definitions.map { (name, bytes) ->
                val id = TorrentMetainfoReader.inspectV2(bytes).identity
                LocalTransferStatus(id.legacyLocator(), name, LocalTransferState.DOWNLOADING, true, 0, 65_539L,
                    0, 0, 0, 0, "/history", null, nativeReviewToken = name, verifiedV2Identity = id)
            }
            val capture = LocalResumeMetainfoSourceV1.capture(root, statuses, Instant.EPOCH) { definitions[it.name] }
            val archive = SnapshotManifestV1.decode(capture.toArchive())
            val group = LocalBep52Restore.Group(archive, emptyList(), 1)
            assertTrue(group.eligible)
            val journal = Journal(lose)
            val target = "2".repeat(64)
            val folder = File(root, "chosen").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                fun run(current: Boolean = true) =
                    LocalBep52Restore.restoreGroup(group, engine, journal, target, folder) {
                        current && (!cancelAfterFirst || journal.attempts < 2)
                    }
                assertEquals(0, run(false).verified)
                val bad = archive.metainfoByHash.getValue(requireNotNull(group.rows.last().identity.v2))
                val end = bad.last()
                bad[bad.lastIndex] = 0
                assertEquals(0, run().verified)
                bad[bad.lastIndex] = end
                val conflict = File(folder, group.rows.last().originalName).apply { writeText("original") }
                assertEquals(0, run().verified)
                assertEquals("original", conflict.readText())
                assertTrue(conflict.delete())
                assertTrue(engine.list().isEmpty())
                assertEquals(0, journal.attempts)
                val result = run()
                assertEquals(if (lose) 0 else if (cancelAfterFirst) 1 else 2, result.verified)
                assertEquals(if (lose) 1 else null, result.uncertain)
                assertEquals(if (lose || cancelAfterFirst) 2 else 4, journal.attempts)
                assertEquals(0, run().verified)
                assertTrue(engine.list().all { it.stopped && it.savePath == folder.path && it.doneBytes == 0L })
            }
            val previous = journal.records.toMap()
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val observed = cold.list().map(SnapshotRestorePreviewV1::observe)
                assertEquals(if (lose || cancelAfterFirst) 1 else 2, observed.size)
                val inspection = LocalBep52Restore.Group(archive, observed, 2)
                assertTrue(inspection.canInspect)
                assertFalse(inspection.eligible)
                val attempts = journal.attempts
                fun inspect(place: File = folder, read: (String) -> String? = journal::read) =
                    LocalBep52Restore.inspectGroup(inspection, cold, read, target, place) { true }
                val second = if (lose || cancelAfterFirst) Finding.ABSENT else Finding.VERIFIED
                assertEquals(listOf(Finding.VERIFIED, second), inspect())
                val other = File(root, "another").apply { check(mkdir()) }
                assertEquals(listOf(Finding.DIFFERENT,
                    if (second == Finding.ABSENT) second else Finding.DIFFERENT), inspect(other))
                val nonexistent = File(root, "missing")
                assertNull(inspect(nonexistent))
                assertFalse(nonexistent.exists())
                assertNull(LocalBep52Restore.inspectGroup(group, cold, journal::read, target, folder) { true })
                assertNull(LocalBep52Restore.inspectGroup(inspection, cold, journal::read, target, folder) { false })
                var reads = 0
                assertNull(inspect { key -> if (++reads > 2) "changed" else journal.read(key) })
                assertEquals(attempts, journal.attempts)
                assertEquals(previous, journal.records)
                assertEquals(observed.toSet(), cold.list().map(SnapshotRestorePreviewV1::observe).toSet())
                val first = LocalBep52Restore.Review(archive, group.rows.first(), observed, 2)
                assertEquals(Outcome.VERIFIED, LocalBep52Restore.execute(first, cold, journal, target, folder, true))
                assertEquals(Outcome.BLOCKED, LocalBep52Restore.execute(first, cold, journal, target, folder, false))
                assertEquals(previous, journal.records)
                assertTrue(cold.list().all { it.stopped && it.doneBytes == 0L })
            }
        } finally { check(root.deleteRecursively()) }
    }

    private fun checkRestore(pure: Boolean) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "restore").toFile().canonicalFile
        try {
            val payload = File(root, "sample.bin").apply { writeBytes(ByteArray(65_537) { it.toByte() }) }
            val metadata = TorrentBuilder().path(payload).pieceSize(16_384)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(metadata).identity
            val status = LocalTransferStatus(id.legacyLocator(), payload.name, LocalTransferState.DOWNLOADING,
                true, 0, payload.length(), 0, 0, 0, 0, savePath = "/historical", error = null,
                nativeReviewToken = "old-device", verifiedV2Identity = id)
            val capture = LocalResumeMetainfoSourceV1.capture(root, listOf(status), Instant.EPOCH) { metadata }
            val archive = SnapshotManifestV1.decode(capture.toArchive())
            val row = archive.manifest.bep52.single()
            val empty = LocalBep52Restore.Review(archive, row, emptyList(), 1L)
            val folder = File(root, "chosen").apply { check(mkdir()) }
            val other = File(root, "other").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"))
            val journal = Journal(!pure)
            val target = "1".repeat(64)
            fun run(engine: LocalTorrentEngine, review: LocalBep52Restore.Review, inspect: Boolean,
                    place: File = folder) = LocalBep52Restore.execute(review, engine, journal, target, place, inspect)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertEquals(Outcome.NO_RECORD, run(engine, empty, true))
                assertEquals(0, journal.attempts)
                val stale = LocalBep52Restore.Review(archive, row, listOf(SnapshotRestorePreviewV1.observe(status)), 1L)
                assertEquals(Outcome.BLOCKED, run(engine, stale, false))
                assertEquals(if (pure) Outcome.VERIFIED else Outcome.UNKNOWN, run(engine, empty, false))
                assertEquals(2, journal.attempts)
                assertTrue(requireNotNull(engine.exactStatus(id)).stopped)
                assertTrue(folder.listFiles()!!.isEmpty())
            }
            val persisted = journal.records.toMap()
            assertFalse(persisted.toString().contains(folder.path))
            assertTrue(persisted.values.single().contains(id.encode()))
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val actual = requireNotNull(cold.exactStatus(id))
                val observed = LocalBep52Restore.Review(archive, row, listOf(SnapshotRestorePreviewV1.observe(actual)), 3L)
                assertEquals(Outcome.NO_RECORD, run(cold, observed, true, other))
                assertEquals(Outcome.VERIFIED, run(cold, observed, true))
                assertEquals(Outcome.BLOCKED, run(cold, observed, false))
                val labels = archive.manifest.copy(bep52 = listOf(row.copy(displayAlias = "My label",
                    filePriorities = listOf(SnapshotFilePriorities.Level.LOW))))
                val labeled = SnapshotManifestV1.decode(SnapshotManifestV1.encode(labels, archive.metainfoByHash))
                val fresh = LocalBep52Restore.Review(labeled, labeled.manifest.bep52.single(), observed.inventory, 3L)
                assertEquals(Outcome.VERIFIED, run(cold, fresh, true))
                assertEquals(Outcome.BLOCKED, run(cold, fresh, false))
                assertFalse(LocalBep52Restore.applyAlias(fresh, cold, { false }) { _, _ -> error("stale") })
                val changed = LocalBep52Restore.Review(labeled, fresh.row,
                    listOf(observed.inventory.single().copy(registration = "other")), 3L)
                assertFalse(LocalBep52Restore.applyAlias(changed, cold, { true }) { _, _ -> error("replaced") })
                assertTrue(LocalBep52Restore.applyAlias(fresh, cold, { true }) { exact, alias ->
                    assertEquals(id, exact)
                    assertEquals("My label", alias)
                    true
                })
                val priorities = requireNotNull(LocalSnapshotPriorityRestore.plan(fresh,
                    cold.readStoppedFilePriorities(id.legacyLocator(), id)))
                assertEquals(1, priorities.changeCount)
                assertEquals(io.github.gamesbyian.chunks.engine.LocalFileBatchOutcome.VERIFIED,
                    cold.applyStoppedFilePriorities(priorities.target, priorities.desiredByIndex))
                assertEquals(folder.path, actual.savePath)
                assertTrue(actual.stopped)
                assertEquals(0L, actual.payloadDownloadedBytes)
            }
            LocalTorrentEngine(config).use { reopened ->
                reopened.start()
                val saved = requireNotNull(reopened.readStoppedFilePriorities(id.legacyLocator(), id))
                assertEquals(1, saved.files.single().priority)
                assertTrue(requireNotNull(reopened.exactStatus(id)).stopped)
            }
            // An empty engine cannot clear an old write-ahead record.
            LocalTorrentEngine(config.copy(stateDirectory = File(root, "empty"))).use { absent ->
                absent.start()
                assertEquals(Outcome.UNKNOWN, run(absent, empty, true))
                assertEquals(Outcome.BLOCKED, run(absent, empty, false))
                assertEquals(emptyList<String>(), absent.completeIdentityInventory())
            }
            assertEquals(2, journal.attempts)
            assertEquals(persisted, journal.records)
        } finally { assertTrue(root.deleteRecursively()) }
    }
}
