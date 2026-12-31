package io.github.gamesbyian.chunks.engine

import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.snapshots.*
import java.time.Instant
import kotlinx.coroutines.runBlocking
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalFullSnapshotPrioritiesInstrumentedTest {
    @get:Rule val temp = TemporaryFolder(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)

    @Test fun v1SnapshotReadsOnlyTheCurrentSavedDatabaseRegistration() {
        val source = temp.newFile("sample-v1.bin").apply { writeBytes(ByteArray(32_769) { it.toByte() }) }
        val place = temp.newFolder("snapshot-target").canonicalFile
        val state = temp.newFolder("snapshot-state")
        val bytes = TorrentBuilder().path(source).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val definition = TorrentMetainfoReader.preview(bytes)
        val hash = definition.infoHashV1
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(bytes, place) as LocalAddResult.AddedStopped
            assertTrue(engine.saveReviewedStop(added.status, timeoutMs = 15_000))
            val reviewed = requireNotNull(engine.status(hash))
            assertTrue(reviewed.stopped)
            assertFalse(File(state, "$hash.resume").exists())
            assertNull(engine.savedV1ResumeForSnapshot(reviewed.copy(nativeReviewToken = "stale")))
            assertNull(engine.savedV1ResumeForSnapshot(reviewed.copy(savePath = state.path)))
            val snapshot = LocalResumeMetainfoSourceV1.capture(listOf(reviewed), Instant.EPOCH,
                readSavedResume = engine::savedV1ResumeForSnapshot)
            assertEquals(1, snapshot.verifiedRestorableCount)
            val restored = SnapshotManifestV1.decode(snapshot.toArchive())
            assertEquals(hash, restored.manifest.items.single().infoHashV1)
            assertEquals(definition.name, restored.manifest.items.single().originalName)
            assertTrue(place.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun bothOwnerKeysAndPartFilesVetoStaleChangesAndExactVectorSurvivesColdRestore() {
        for (hybrid in listOf(false, true)) {
            val source = temp.newFolder("set-$hybrid")
            val place = temp.newFolder("target-$hybrid").canonicalFile
            val state = temp.newFolder("state-$hybrid")
            for (i in 1..3) File(source, "file-$i").writeBytes(ByteArray(17_000 + i) { i.toByte() })
            val bytes = TorrentBuilder().path(source).pieceSize(16_384).apply {
                if (!hybrid) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val identity = TorrentMetainfoReader.inspectV2(bytes).identity
            val full = requireNotNull(identity.v2)
            val key = identity.legacyLocator()
            val other = identity.copy(v2 = full.dropLast(1) + if (full.last() == '0') "1" else "0")
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
            fun review(engine: LocalTorrentEngine): LocalStoppedFilePriorityReview {
                val end = System.nanoTime() + 5_000_000_000L
                do {
                    engine.readStoppedFilePriorities(key, identity)?.let { return it }
                    Thread.sleep(50)
                } while (System.nanoTime() < end)
                error("No verified stopped priority record")
            }
            val levels = listOf(1, 7, 0)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(engine.addStoppedChecked(bytes, place, identity) is LocalAddResult.AddedStopped)
                val row = review(engine)
                assertNull(engine.readStoppedFilePriorities(key))
                assertNull(engine.readStoppedFilePriorities(key, other))
                assertEquals(3, row.files.size)
                val wanted = row.files.map { it.index }.zip(levels).toMap()
                for (stale in listOf(row.copy(verifiedV2Identity = other), row.copy(verifiedV2Identity = null),
                        row.copy(registration = "stale"), row.copy(place = source.path))) {
                    assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.applyStoppedFilePriorities(stale, wanted))
                }
                for (alias in setOf(key, full.take(40))) {
                    val sidecar = File(place, ".$alias.parts").apply { writeText("bystander") }
                    assertNull(engine.readStoppedFilePriorities(key, identity))
                    assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.applyStoppedFilePriorities(row, wanted))
                    assertEquals("bystander", sidecar.readText())
                    assertTrue(sidecar.delete())
                }
                val current = requireNotNull(engine.exactStatus(identity))
                val captured = LocalResumeMetainfoSourceV1.capture(listOf(current), Instant.EPOCH) { bytes }
                val settings = SnapshotSettingsCapture({ null }) { owner ->
                    assertEquals(if (hybrid) identity.encode() else full, owner)
                    row.files.zip(levels) { file, priority ->
                        SnapshotFilePriorities.Observation(
                            SnapshotFilePriorities.File(file.index, file.path, file.sizeBytes), priority)
                    }
                }
                val manifest = runBlocking { settings.collect(captured.manifest, captured.metainfoByHash) }
                val archive = SnapshotManifestV1.encode(manifest, captured.metainfoByHash)
                val original = SnapshotArchiveV1.decode(archive)
                val json = original.manifestJson.decodeToString()
                assertTrue(json.contains("\"schemaVersion\":6"))
                assertTrue(json.contains("\"filePriorities\":\"lhs\""))
                for (wrong in listOf(json.replace("lhs", "lh"), json.replace("lhs", "lxh"),
                        json.replace("\"schemaVersion\":6", "\"schemaVersion\":5"))) {
                    assertThrows(IllegalArgumentException::class.java) {
                        SnapshotManifestV1.decode(SnapshotArchiveV1.encode(wrong.toByteArray(), original.metainfoByHash))
                    }
                }
                val verified = SnapshotManifestV1.decode(archive)
                val selected = LocalBep52Restore.Review(verified, verified.manifest.bep52.single(),
                    listOf(SnapshotRestorePreviewV1.observe(current)), 1L)
                for (changed in listOf(row.copy(verifiedV2Identity = other), row.copy(place = state.path),
                        row.copy(registration = "changed"), row.copy(files = row.files.reversed()))) {
                    assertNull(LocalSnapshotPriorityRestore.plan(selected, changed))
                }
                assertTrue(selected.eligible)
                assertTrue(selected.present)
                val observed = selected.inventory.single()
                assertEquals(row.registration, observed.registration)
                assertEquals(row.place, observed.place)
                assertEquals(row.name, selected.row.originalName)
                val alias = LocalBep52Restore.Review(verified, selected.row,
                    listOf(observed.copy(place = File(place, ".").path)), 1L)
                assertNull(LocalSnapshotPriorityRestore.plan(alias, row))
                val plan = requireNotNull(LocalSnapshotPriorityRestore.plan(selected, row))
                assertEquals(wanted, plan.desiredByIndex)
                assertEquals(LocalFileBatchOutcome.VERIFIED,
                    engine.applyStoppedFilePriorities(plan.target, plan.desiredByIndex))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.applyStoppedFilePriorities(row, wanted))
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val saved = review(engine)
                assertEquals(identity, saved.verifiedV2Identity)
                assertEquals(levels, saved.files.map { it.priority })
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW,
                    engine.applyStoppedFilePriorities(saved, saved.files.associate { it.index to 4 }))
                val live = requireNotNull(engine.exactStatus(identity))
                assertTrue(live.stopped)
                assertEquals(0L, live.payloadDownloadedBytes)
                assertTrue(place.listFiles().orEmpty().isEmpty())
            }
        }
    }
}
