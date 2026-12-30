package io.github.gamesbyian.chunks.engine

import android.database.sqlite.SQLiteDatabase
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.InfoHash
import org.libtorrent4j.SessionManager
import org.libtorrent4j.SessionParams
import org.libtorrent4j.SettingsPack
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.TorrentHandle
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.bitfield
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.settings_pack
import org.libtorrent4j.swig.sha256_hash
import org.libtorrent4j.swig.torrent_flags_t

@RunWith(AndroidJUnit4::class)
class LocalVerifiedRegistrationInstrumentedTest {
    private class Fixture(private val root: File, hybrid: Boolean, multi: Boolean) {
        val state = File(root, "state").apply { check(mkdir()) }
        val place = File(root, "approved-place").apply { check(mkdir()) }
        val bytes = ByteArray(32_769) { (it % 251).toByte() }
        val base = if (multi) File(place, "bundle").apply { check(mkdir()) } else place
        val sibling = if (multi) File(base, "other.bin").apply { writeBytes(bytes.reversedArray()) } else null
        val payload = File(base, "payload.bin").apply { writeBytes(bytes) }
        val metainfo = TorrentBuilder().path(if (multi) base else payload).pieceSize(16_384).apply {
            if (!hybrid) flags(TorrentBuilder.V2_ONLY)
        }.generate().entry().bencode()
        val identity = TorrentMetainfoReader.inspectV2(metainfo).identity
        val key = identity.legacyLocator()

        fun store() = LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state))

        fun database() = SQLiteDatabase.openDatabase(
            File(File(state, LocalResumeDatabase.DIRECTORY), LocalResumeDatabase.DATABASE).absolutePath,
            null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        )

        fun snapshot(configure: AddTorrentParams.() -> Unit = {}): ByteArray {
            val info = TorrentInfo(metainfo)
            val params = AddTorrentParams().apply {
                setTorrentInfo(info)
                setInfoHashes(info.infoHashes())
                setSavePath(place.absolutePath)
                setFlags(TorrentFlags.PAUSED)
                configure()
            }
            return AddTorrentParams.writeResumeDataBuf(params)
        }
    }

    private fun withFixture(hybrid: Boolean = false, multi: Boolean = false, block: (Fixture) -> Unit) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath()
        val root = Files.createTempDirectory(cache, "chunks-verified-registration-").toFile()
        try { block(Fixture(root, hybrid, multi)) } finally { root.deleteRecursively() }
    }

    @Test fun pureV2AndHybridPersistTogetherThenRestoreAndRecheckStopped() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            assertEquals(hybrid, fixture.identity.v1 != null)
            val snapshot = fixture.snapshot()
            fixture.store().use { store ->
                assertTrue(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
                assertFalse(store.canRegister(fixture.key))
            }
            fixture.store().use { store ->
                assertArrayEquals(snapshot, store.current(fixture.key))
                assertArrayEquals(fixture.metainfo, store.retainedMetainfo(fixture.key))
                assertEquals(fixture.identity, store.boundIdentity(fixture.key))
            }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val restored = requireNotNull(engine.status(fixture.key))
                assertEquals(fixture.identity, restored.verifiedV2Identity)
                assertTrue(restored.stopped)
                assertEquals(fixture.place.canonicalPath, File(restored.savePath).canonicalPath)
                val digests = requireNotNull(engine.readVerifiedInfohashes(fixture.key))
                assertEquals(fixture.identity, digests.identity)
                assertEquals(restored.nativeReviewToken, digests.nativeRegistration)
                assertEquals(64, digests.identity.v2?.length)
                val partial = fixture.bytes.copyOf().apply { this[16_384] = (this[16_384].toInt() xor 1).toByte() }
                fixture.payload.writeBytes(partial)
                val checkedPartial = engine.recheckStopped(fixture.key)
                assertEquals(LocalCommandOutcome.VERIFIED, checkedPartial.outcome)
                assertTrue(requireNotNull(checkedPartial.status).stopped)
                assertEquals(16_385L, checkedPartial.status?.doneBytes)
                assertEquals(true, engine.hasVerifiedPiece(fixture.key, 0))
                assertEquals(false, engine.hasVerifiedPiece(fixture.key, 1))
                assertEquals(true, engine.hasVerifiedPiece(fixture.key, 2))
                assertArrayEquals(partial, fixture.payload.readBytes())
                fixture.payload.writeBytes(fixture.bytes)
                val recheck = engine.recheckStopped(fixture.key)
                assertEquals(LocalCommandOutcome.VERIFIED, recheck.outcome)
                assertEquals(1_000_000, recheck.status?.progressPpm)
            }
            fixture.store().use { store ->
                assertEquals(fixture.identity, store.boundIdentity(fixture.key))
                assertArrayEquals(fixture.metainfo, store.retainedMetainfo(fixture.key))
            }
            assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        }
    }

    @Test fun checkedEnginePublishesOnlyDurableStoppedV2AndHybridRegistrations() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            val wrong = ByteArray(fixture.bytes.size) { (fixture.bytes[it].toInt() xor 0xff).toByte() }
            fixture.payload.writeBytes(wrong)
            val canary = File(fixture.place, "unrelated.bin").apply { writeText("preserve this file") }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertNull(engine.exactStatus(fixture.identity))
                val v2 = requireNotNull(fixture.identity.v2)
                val wrongIdentity = fixture.identity.copy(v2 = v2.dropLast(1) + (if (v2.endsWith('0')) '1' else '0'))
                assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, wrongIdentity) is LocalAddResult.Refused)
                assertTrue(engine.list().isEmpty())
                val added = engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity)
                    as LocalAddResult.AddedStopped
                assertTrue(added.status.stopped)
                assertEquals(fixture.identity, added.status.verifiedV2Identity)
                assertEquals(fixture.identity, engine.list().single().verifiedV2Identity)
                assertTrue(added.status.nativeReviewToken.isNotBlank())
                assertEquals(fixture.key, engine.list().single().infoHash)
                assertEquals(listOf(fixture.key), engine.completeIdentityInventory())
                assertEquals(fixture.place.absolutePath, engine.exactStatus(fixture.key)?.savePath)
                val exact = requireNotNull(engine.exactStatus(fixture.identity))
                assertEquals(added.status.nativeReviewToken, exact.nativeReviewToken)
                val token = exact.nativeReviewToken
                for (stale in listOf(exact.copy(verifiedV2Identity = wrongIdentity),
                    exact.copy(verifiedV2Identity = null), exact.copy(nativeReviewToken = "other"))) {
                    assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(stale).outcome)
                    assertFalse(engine.saveReviewedStop(stale))
                }
                assertEquals(LocalCommandOutcome.REFUSED, engine.setVerifiedStarted(wrongIdentity, token, true).outcome)
                assertEquals(LocalCommandOutcome.REFUSED, engine.setVerifiedStarted(fixture.identity, "other", true).outcome)
                assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
                assertEquals(fixture.place.absolutePath, exact.savePath)
                assertThrows(IOException::class.java) { engine.exactStatus(wrongIdentity) }
                if (hybrid) {
                    assertThrows(IOException::class.java) { engine.exactStatus(fixture.identity.copy(v1 = null)) }
                }
                fixture.store().use { committed ->
                    assertEquals(fixture.identity, committed.boundIdentity(fixture.key))
                    assertArrayEquals(fixture.metainfo, committed.retainedMetainfo(fixture.key))
                    val resume = requireNotNull(committed.current(fixture.key))
                    assertEquals(fixture.identity, LocalResumeIdentity.verifyInitialV2Snapshot(
                        resume, fixture.metainfo, fixture.place))
                }
                assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) is LocalAddResult.Refused)
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(requireNotNull(engine.exactStatus(fixture.key)).stopped)
                assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckStopped(fixture.key).outcome)
                assertEquals(0, engine.status(fixture.key)?.progressPpm)
            }
            assertArrayEquals(wrong, fixture.payload.readBytes())
            assertEquals("preserve this file", canary.readText())
        }
    }

    @Test fun reviewedFilePrioritiesRequireNewConsentAfterColdOpen() {
        for (hybrid in listOf(false, true)) withFixture(hybrid, multi = true) { fixture ->
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            val hash = fixture.key
            val place = File(fixture.place.parentFile, "empty").apply { check(mkdir()) }
            val old = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val added = engine.addStoppedChecked(fixture.metainfo, place, fixture.identity)
                    as LocalAddResult.AddedStopped
                val rows = requireNotNull(engine.files(hash))
                assertEquals(2, rows.size)
                assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilesWantedBatch(hash, rows, false))
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.setFilesWantedBatch(hash, rows, true))
                val skipped = requireNotNull(engine.files(hash))
                assertTrue(skipped.none { it.wanted })
                assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilesWantedBatch(hash, skipped, true))
                val selected = requireNotNull(engine.files(hash)).first()
                assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(hash, selected, 7))
                assertTrue(engine.saveReviewedStop(added.status))
                requireNotNull(engine.files(hash)).first()
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val row = requireNotNull(engine.exactStatus(fixture.identity))
                assertTrue(row.stopped)
                val current = requireNotNull(engine.files(hash)).first()
                assertEquals(old.index, current.index)
                assertEquals(7, current.priority)
                assertEquals(LocalFileBatchOutcome.STALE_REVIEW, engine.setFilePriority(hash, old, 1))
                assertEquals(LocalCommandOutcome.REFUSED, engine.setFileWanted(hash, old, false))
                assertEquals(LocalFileBatchOutcome.VERIFIED, engine.setFilePriority(hash, current, 1))
                assertEquals(1, requireNotNull(engine.files(hash)).first().priority)
                assertEquals(0L, requireNotNull(engine.exactStatus(fixture.identity)).payloadDownloadedBytes)
            }
        }
    }

    @Test fun unconfirmedEngineAddStaysPrivateAndHoldsThePlaceUntilRestart() = withFixture { fixture ->
        val canary = File(fixture.place, "unrelated.bin").apply { writeText("preserve this file") }
        val competing = TorrentBuilder().path(fixture.payload).pieceSize(32_768)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            // Install the fault after the engine has validated the normal schema.
            fixture.database().use { db ->
                db.execSQL("CREATE TRIGGER refuse_definition BEFORE INSERT ON resume_metainfo " +
                    "BEGIN SELECT RAISE(ABORT, 'controlled definition refusal'); END")
            }
            assertThrows(IOException::class.java) {
                engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity)
            }
            assertTrue(engine.list().isEmpty())
            assertNull(engine.status(fixture.key))
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.key) }
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.identity) }
            assertNull(engine.completeIdentityInventory())
            assertEquals(LocalCommandOutcome.UNCERTAIN, engine.resume(fixture.key).outcome)
            assertFalse(engine.removeKeepingData(fixture.key))
            assertEquals(0, engine.saveResumeData())
            assertThrows(IOException::class.java) {
                engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity)
            }
            val overlap = engine.addStoppedChecked(competing, fixture.place) as LocalAddResult.Refused
            assertTrue(overlap.reason.contains("unconfirmed Local registration"))
        }
        fixture.database().use { it.execSQL("DROP TRIGGER refuse_definition") }
        fixture.store().use { store ->
            assertNull(store.current(fixture.key))
            assertNull(store.retainedMetainfo(fixture.key))
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertNull(engine.exactStatus(fixture.key))
            assertNull(engine.exactStatus(fixture.identity))
            assertTrue(engine.list().isEmpty())
            assertEquals(emptyList<String>(), engine.completeIdentityInventory())
            assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) is LocalAddResult.AddedStopped)
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        assertEquals("preserve this file", canary.readText())
    }

    @Test fun changedCommittedDefinitionFailsReadbackAndStaysUnpublished() = withFixture(hybrid = true) { fixture ->
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
        val unaffectedBytes = "unrelated saved Local torrent".toByteArray()
        val unaffected = File(fixture.place, "unrelated-saved.bin").apply { writeBytes(unaffectedBytes) }
        val healthy = TorrentBuilder().path(unaffected).pieceSize(16_384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val healthyHash = TorrentInfo(healthy).infoHash().toHex()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertTrue(engine.addStoppedChecked(healthy, fixture.place) is LocalAddResult.AddedStopped)
            fixture.database().use { db ->
                db.execSQL("CREATE TRIGGER alter_definition AFTER INSERT ON resume_metainfo " +
                    "BEGIN UPDATE resume_metainfo SET definition=zeroblob(length(NEW.definition)) WHERE hash=NEW.hash; END")
            }
            assertThrows(IOException::class.java) {
                engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity)
            }
            assertNull(engine.status(fixture.key))
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.key) }
        }
        fixture.database().use { it.execSQL("DROP TRIGGER alter_definition") }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertEquals(listOf(healthyHash), engine.list().map { it.infoHash })
            val savedHealthy = requireNotNull(engine.exactStatus(healthyHash))
            assertTrue(savedHealthy.stopped)
            assertTrue(engine.restoreProblems.isNotEmpty())
            assertNull(engine.completeIdentityInventory())
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.key) }
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.identity) }
            assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) is LocalAddResult.Refused)

            val competing = TorrentBuilder().path(fixture.payload).pieceSize(32_768)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val competingHash = TorrentInfo(competing).infoHash().toHex()
            assertTrue(competingHash != fixture.key)
            val result = engine.addStoppedChecked(competing, fixture.place)
            assertTrue("A different identity cannot admit the unresolved durable backing: " +
                result.javaClass.simpleName, result is LocalAddResult.Refused)
            assertTrue(engine.addStopped(competing, fixture.place) is LocalAddResult.Refused)
            assertTrue(engine.addMagnet("magnet:?xt=urn:btih:$competingHash", fixture.place,
                autoStartAfterMetadata = true) is LocalAddResult.Refused)
            assertNull(engine.exactStatus(competingHash))
            assertEquals(LocalCommandOutcome.REFUSED, engine.resume(healthyHash).outcome)
            assertTrue(engine.previewDeleteWithData(savedHealthy) is LocalDeleteDataPreview.Blocked)
            assertTrue(engine.status(healthyHash)?.stopped == true)
        }
        assertArrayEquals(unaffectedBytes, unaffected.readBytes())
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
    }

    @Test fun typedStatusNeedsTheRetainedOriginalDefinition() = withFixture { fixture ->
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) is LocalAddResult.AddedStopped)
            assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
            fixture.database().use { db ->
                assertEquals(1, db.delete("resume_metainfo", "hash=?", arrayOf(fixture.key)))
            }
            assertThrows(IOException::class.java) { engine.exactStatus(fixture.identity) }
            val token = requireNotNull(engine.status(fixture.key)).nativeReviewToken
            assertEquals(LocalCommandOutcome.REFUSED, engine.setVerifiedStarted(fixture.identity, token, true).outcome)
            assertFalse(engine.saveVerifiedStop(fixture.identity, token, 5_000))
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
    }

    @Test fun reviewedV2AndHybridFetchVerifiedBytesFromAnExactLoopbackPeer() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            val destination = File(fixture.place.parentFile, "receiver-place").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
            LocalTorrentEngine(config).use { seeder ->
                seeder.start()
                assertTrue(seeder.addStopped(fixture.metainfo, fixture.place) is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(fixture.key).outcome)
                awaitTransfer { seeder.status(fixture.key)?.state == LocalTransferState.SEEDING }
                val port = seeder.listenPort()
                assertTrue(port > 0)
                LocalTorrentEngine(config.copy(stateDirectory = fixture.state)).use { receiver ->
                    receiver.start()
                    val added = receiver.addStoppedChecked(fixture.metainfo, destination, fixture.identity)
                        as LocalAddResult.AddedStopped
                    assertTrue(added.status.stopped)
                    assertEquals(0, added.status.progressPpm)
                    assertEquals(LocalCommandOutcome.VERIFIED, receiver.setVerifiedStarted(
                        fixture.identity, added.status.nativeReviewToken, true).outcome)
                    assertTrue(receiver.connectPeer(fixture.key, InetSocketAddress("127.0.0.1", port)))
                    awaitTransfer { receiver.exactStatus(fixture.identity)?.state == LocalTransferState.SEEDING }
                    assertTrue(receiver.flushCompletedForLibraryRead(fixture.key, timeoutMs = 30_000L))
                    val observed = requireNotNull(receiver.exactStatus(fixture.identity))
                    assertEquals(1_000_000, observed.progressPpm)
                    assertEquals(fixture.bytes.size.toLong(), observed.doneBytes)
                    for (piece in 0 until 3) assertEquals(true, receiver.hasVerifiedPiece(fixture.key, piece))
                    assertArrayEquals(fixture.bytes, File(destination, fixture.payload.name).readBytes())
                    awaitTransfer {
                        (receiver.status(fixture.key)?.payloadDownloadedBytes ?: 0) >= observed.doneBytes &&
                            (seeder.status(fixture.key)?.payloadUploadedBytes ?: 0) >= observed.doneBytes
                    }
                }
            }
            assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        }
    }

    /**
     * Public E1 Add: the shared Universal Add executor re-derives both digests from
     * the exact frozen hybrid bytes, registers through the verified path, starts only
     * when asked, survives restart with its bound identity, and refuses a duplicate.
     */
    @Test fun publicHybridAddThroughTheSharedExecutorIsVerifiedDurableAndExact() = withFixture(hybrid = true) { fixture ->
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
        val reviewed = TorrentMetainfoReader.reviewForAdd(fixture.metainfo)
        assertEquals(fixture.identity, reviewed.hybridIdentity())
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val execution = kotlinx.coroutines.runBlocking {
                io.github.gamesbyian.chunks.LocalAddExecution.torrent(engine, fixture.metainfo, fixture.place,
                    skipsRequested = false, reviewedSkips = { null }, startNow = false)
            }
            val added = execution.added as LocalAddResult.AddedStopped
            assertEquals(fixture.key, added.status.infoHash)
            assertNull(execution.start)
            assertEquals(fixture.identity, requireNotNull(engine.readVerifiedInfohashes(fixture.key)).identity)
            assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
            val again = kotlinx.coroutines.runBlocking {
                io.github.gamesbyian.chunks.LocalAddExecution.torrent(engine, fixture.metainfo, fixture.place,
                    skipsRequested = false, reviewedSkips = { null }, startNow = true)
            }
            assertTrue(again.added is LocalAddResult.Refused)
            assertNull(again.start)
            assertEquals(1, engine.list().size)
        }
        fixture.store().use { store ->
            assertEquals(fixture.identity, store.boundIdentity(fixture.key))
            assertArrayEquals(fixture.metainfo, store.retainedMetainfo(fixture.key))
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertEquals(fixture.identity, requireNotNull(engine.readVerifiedInfohashes(fixture.key)).identity)
            val recheck = engine.recheckStopped(fixture.key)
            assertEquals(LocalCommandOutcome.VERIFIED, recheck.outcome)
            assertEquals(1_000_000, recheck.status?.progressPpm)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(fixture.key).outcome)
            assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped.not())
            val token = requireNotNull(engine.status(fixture.key)).nativeReviewToken
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setVerifiedStarted(fixture.identity, token, false).outcome)
            assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
            assertFalse(engine.saveVerifiedStop(fixture.identity, "other", 5_000))
            assertTrue(engine.saveVerifiedStop(fixture.identity, token, 5_000))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.setVerifiedStarted(fixture.identity, token, true).outcome)
            val live = requireNotNull(engine.exactStatus(fixture.identity))
            assertFalse(live.stopped)
            assertFalse(engine.saveReviewedStop(live.copy(stopped = true)))
            val stopped = engine.toggleReviewed(live)
            assertEquals(LocalCommandOutcome.VERIFIED, stopped.outcome)
            val observed = requireNotNull(stopped.status)
            assertTrue(engine.saveReviewedStop(observed))
            assertEquals(LocalCommandOutcome.REFUSED, engine.toggleReviewed(live).outcome)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(observed).outcome)
            assertFalse(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
    }

    /**
     * E1 magnet metadata binding: a v1 magnet whose metadata is hybrid fetches its definition
     * and payload from an exact loopback peer. Once the piece layers are complete, the
     * durable record gains the full verified identity and the original definition without
     * a restart, and the same identity survives a cold restore.
     */
    @Test fun hybridMagnetMetadataGainsTheVerifiedFullIdentityWithoutARestart() = withFixture(hybrid = true) { fixture ->
        val destination = File(fixture.place.parentFile, "magnet-place").apply { check(mkdir()) }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
        val receiverConfig = config.copy(stateDirectory = fixture.state)
        LocalTorrentEngine(config).use { seeder ->
            seeder.start()
            assertTrue(seeder.addStopped(fixture.metainfo, fixture.place) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(fixture.key).outcome)
            awaitTransfer { seeder.status(fixture.key)?.state == LocalTransferState.SEEDING }
            val peer = InetSocketAddress("127.0.0.1", seeder.listenPort())
            LocalTorrentEngine(receiverConfig).use { receiver ->
                receiver.start()
                val magnet = "magnet:?xt=urn:btih:${requireNotNull(fixture.identity.v1)}"
                assertTrue(receiver.addMagnet(magnet, destination, listOf(peer)) is LocalAddResult.FetchingMetadata)
                awaitTransfer { receiver.status(fixture.key)?.let { it.metadataKnown && it.stopped } == true }
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(fixture.key).outcome)
                assertTrue(receiver.connectPeer(fixture.key, peer))
                awaitTransfer { receiver.status(fixture.key)?.state == LocalTransferState.SEEDING }
                assertTrue(receiver.flushCompletedForLibraryRead(fixture.key, timeoutMs = 30_000L))
                awaitTransfer { receiver.readVerifiedInfohashes(fixture.key)?.identity == fixture.identity }
                assertEquals(fixture.bytes.size.toLong(), requireNotNull(receiver.exactStatus(fixture.identity)).doneBytes)
                assertArrayEquals(fixture.bytes, File(destination, fixture.payload.name).readBytes())
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.pause(fixture.key).outcome)
            }
        }
        fixture.store().use { store ->
            assertEquals(fixture.identity, store.boundIdentity(fixture.key))
            assertEquals(fixture.identity, TorrentMetainfoReader.inspectV2(requireNotNull(store.retainedMetainfo(fixture.key))).identity)
        }
        LocalTorrentEngine(receiverConfig).use { engine ->
            engine.start()
            assertEquals(fixture.identity, requireNotNull(engine.readVerifiedInfohashes(fixture.key)).identity)
            assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        assertArrayEquals(fixture.bytes, File(destination, fixture.payload.name).readBytes())
    }

    @Test fun interruptedPendingDefinitionRetainsOriginalRequestUntilCommitted() =
        withFixture(hybrid = true, multi = true) { fixture ->
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            val key = fixture.key
            val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220${fixture.identity.v2}&so=0"
            val original = File(fixture.state, "pending-magnets/$key.magnet")
            val order = "a".repeat(32)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(engine.addMagnet(magnet, fixture.place, orderId = order) is LocalAddResult.FetchingMetadata)
            }
            val request = original.readBytes()
            fun proposal(engine: LocalTorrentEngine): LocalPendingDefinition {
                val row = requireNotNull(engine.status(key))
                assertTrue(row.stopped && !row.metadataKnown)
                assertEquals("0", engine.pendingRequest(key, row.nativeReviewToken, row.savePath)?.indices)
                return requireNotNull(LocalPendingDefinition.review(engine, key, row.nativeReviewToken,
                    row.savePath, fixture.metainfo))
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val review = proposal(engine)
                fixture.database().use { db ->
                    db.execSQL("CREATE TRIGGER refuse_pending BEFORE INSERT ON resume_metainfo " +
                        "BEGIN SELECT RAISE(ABORT, 'controlled failure after resume insert'); END")
                }
                assertEquals(LocalCommandOutcome.UNCERTAIN, engine.supplyPendingDocument(review) { true })
                assertArrayEquals(request, original.readBytes())
                assertNull(engine.status(key))
            }
            fixture.database().use { db -> db.execSQL("DROP TRIGGER refuse_pending") }
            fixture.store().use { db ->
                assertTrue(db.canRegister(key))
                assertNull(db.boundIdentity(key))
                assertNull(db.current(key))
            }
            val pending = LocalPendingMagnets(File(fixture.state, "pending-magnets"))
            val digest = requireNotNull(pending.witness(requireNotNull(pending.saved(key))))
            val committed = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val review = proposal(engine)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.supplyPendingDocument(review) { true })
                assertFalse(original.exists())
                assertEquals(LocalCommandOutcome.REFUSED, engine.supplyPendingDocument(review) { true })
                assertEquals(0L, requireNotNull(engine.exactStatus(fixture.identity)).payloadDownloadedBytes)
                val bytes = fixture.database().use { db ->
                    db.rawQuery("SELECT payload FROM resumes WHERE hash=?", arrayOf(key)).use { cursor ->
                        check(cursor.moveToFirst())
                        cursor.getBlob(0)
                    }
                }
                assertTrue("commit must pin the original request", LocalRetainedFileMap.Fields(bytes).matchesMagnetRequest(digest, false))
                assertTrue(engine.saveResumeDataFor(key))
                bytes
            }
            // An ordinary later checkpoint has retired the witness. Replaying an older
            // magnet must leave a visible conflict, even for the same pair and folder.
            fixture.store().use { store ->
                assertFalse(LocalRetainedFileMap.Fields(requireNotNull(store.current(key))).matchesMagnetRequest(digest, false))
            }
            original.writeBytes(request)
            LocalTorrentEngine(config).use { stale ->
                stale.start()
                assertTrue(stale.restoreProblems.any { it.contains("conflicts with a restored registration") })
                assertArrayEquals(request, original.readBytes())
                assertTrue(requireNotNull(stale.exactStatus(fixture.identity)).stopped)
                assertEquals(LocalCommandOutcome.REFUSED, stale.resume(key).outcome)
            }
            // Restore both sides of the exact post-commit, pre-retirement boundary.
            fixture.store().use { store -> store.save(key, committed) }
            assertArrayEquals(request, original.readBytes())
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                assertTrue(cold.restoreProblems.isEmpty())
                assertFalse(original.exists())
                val row = requireNotNull(cold.exactStatus(fixture.identity))
                assertTrue(row.stopped && row.metadataKnown)
                assertEquals(order, cold.orderCheckpoint(row)?.confirmedId)
                assertEquals(listOf(0), requireNotNull(cold.files(key)).filter { it.wanted }.map { it.index })
                assertEquals(LocalCommandOutcome.VERIFIED, cold.recheckRegistration(row).outcome)
                assertEquals(0L, requireNotNull(cold.exactStatus(fixture.identity)).payloadDownloadedBytes)
                assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
                assertArrayEquals(fixture.bytes.reversedArray(), requireNotNull(fixture.sibling).readBytes())
            }
        }

    @Test fun pendingHybridRestartsStoppedButDamagedSelectionCannotReenterNative() = withFixture(hybrid = true) { fixture ->
        val destination = File(fixture.place.parentFile, "waiting").apply { check(mkdir()) }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
        val key = fixture.key
        val magnet = "magnet:?xt=urn:btih:$key&xt=urn:btmh:1220${fixture.identity.v2}&so=0"
        val pending = LocalPendingMagnets(File(fixture.state, "pending-magnets"))
        val file = File(fixture.state, "pending-magnets/$key.magnet")
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertTrue(engine.addMagnet(magnet, destination) is LocalAddResult.FetchingMetadata)
            assertEquals(magnet, pending.all().single().second?.magnet)
        }
        val original = file.readBytes()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = requireNotNull(engine.status(key))
            assertTrue(engine.restoreProblems.isEmpty())
            assertTrue(row.stopped && !row.metadataKnown)
            assertEquals(destination.path, row.savePath)
            assertEquals(0L, row.payloadDownloadedBytes)
            assertArrayEquals(original, file.readBytes())
        }
        val lines = file.readLines().toMutableList()
        assertEquals("chunks-pending-magnet-v3", lines.first())
        val folder = requireNotNull(LocalExclusiveRename.folder(destination.toPath()))
        assertEquals("${folder.device}:${folder.inode}", lines[3])
        lines[1] = java.util.Base64.getEncoder().encodeToString(magnet.replace("&so=0", "&so=1").toByteArray())
        val damaged = lines.joinToString("\n", postfix = "\n").toByteArray()
        assertEquals(original.size, damaged.size)
        file.writeBytes(damaged)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            assertNull(engine.status(key))
            assertEquals(1, engine.restoreProblems.size)
            assertTrue(engine.addMagnet(magnet, destination) is LocalAddResult.Refused)
            assertNull(engine.status(key))
            assertArrayEquals(damaged, file.readBytes())
        }
        assertTrue(requireNotNull(destination.list()).isEmpty())
    }

    @Test fun stoppedMagnetBindsSelectedLayersWithoutDownloadingOrReplayingAdd() = bindLayers(false)
    @Test fun stoppedMagnetRebuildsFromSelectedBytesWithoutPossessionOrReplay() = bindLayers(true)

    @Test fun stoppedHybridBindsMultipleCopiesAcrossColdOpen() = bindLayers(true, multi = true)

    private fun bindLayers(usePayload: Boolean, multi: Boolean = false) = withFixture(hybrid = true, multi = multi) { fixture ->
        val copies = listOfNotNull(fixture.bytes, fixture.sibling?.readBytes())
        val expected = if (usePayload) TorrentMetainfoReader.trackerlessV2Copy(fixture.metainfo, fixture.identity)
            else fixture.metainfo
        fun checkSource(engine: LocalTorrentEngine, row: LocalTransferStatus) = if (usePayload)
            LocalDefinitionBinding.fromPayload(engine, row, copies.map { PieceBytes.Memory(it) })
        else LocalDefinitionBinding.review(engine, row, fixture.metainfo)
        val destination = File(fixture.place.parentFile, "magnet-place").apply { check(mkdir()) }
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
        val receiverConfig = config.copy(stateDirectory = fixture.state)
        lateinit var stale: LocalDefinitionBinding
        LocalTorrentEngine(config).use { seeder ->
            seeder.start()
            assertTrue(seeder.addStopped(fixture.metainfo, fixture.place) is LocalAddResult.AddedStopped)
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(fixture.key).outcome)
            awaitTransfer { seeder.status(fixture.key)?.state == LocalTransferState.SEEDING }
            val peer = InetSocketAddress("127.0.0.1", seeder.listenPort())
            LocalTorrentEngine(receiverConfig).use { receiver ->
                receiver.start()
                val magnet = "magnet:?xt=urn:btih:${requireNotNull(fixture.identity.v1)}"
                assertTrue(receiver.addMagnet(magnet, destination, listOf(peer)) is LocalAddResult.FetchingMetadata)
                awaitTransfer { receiver.status(fixture.key)?.let { it.metadataKnown && it.stopped } == true }
                assertTrue(receiver.saveResumeDataFor(fixture.key))
                val row = requireNotNull(receiver.status(fixture.key))
                assertTrue(row.identityUnresolved)
                assertNull(receiver.readVerifiedInfohashes(fixture.key))
                val damaged = fixture.metainfo.copyOf()
                damaged[damaged.lastIndex - 2] = (damaged[damaged.lastIndex - 2].toInt() xor 1).toByte()
                assertNull(LocalDefinitionBinding.review(receiver, row, damaged))
                assertNull(LocalDefinitionBinding.review(receiver, row.copy(nativeReviewToken = "other"), fixture.metainfo))
                assertNull(LocalDefinitionBinding.review(receiver, row.copy(savePath = fixture.place.path), fixture.metainfo))
                if (usePayload) {
                    val damagedCopy = fixture.bytes.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
                    assertNull(LocalDefinitionBinding.fromPayload(receiver, row, (listOf(damagedCopy) + copies.drop(1)).map { PieceBytes.Memory(it) }))
                    if (multi) assertNull(LocalDefinitionBinding.fromPayload(receiver, row, copies.take(1).map { PieceBytes.Memory(it) }))
                    assertNull(checkSource(receiver, row.copy(nativeReviewToken = "retired")))
                    assertNull(checkSource(receiver, row.copy(savePath = fixture.place.path)))
                }
                stale = requireNotNull(checkSource(receiver, row))
                assertArrayEquals(expected, stale.bytes())
                if (multi) {
                    val cache = File(fixture.place.parentFile, "peer-review").apply { check(mkdir()) }
                    assertNull(receiver.reviewStoppedPeerBinding(row, cache, listOf(peer)) { false })
                    assertNull(receiver.reviewStoppedPeerBinding(row.copy(nativeReviewToken = "retired"), cache, listOf(peer)) { true })
                    val fromPeers = requireNotNull(receiver.reviewStoppedPeerBinding(row, cache, listOf(peer)) { true })
                    assertArrayEquals(expected, fromPeers.bytes())
                    assertTrue(requireNotNull(cache.list()).isEmpty())
                    assertEquals(row.nativeReviewToken, receiver.status(fixture.key)?.nativeReviewToken)
                    assertEquals(0L, receiver.status(fixture.key)?.payloadDownloadedBytes)
                }
                assertNull(receiver.readVerifiedInfohashes(fixture.key))
                assertEquals(0L, row.payloadDownloadedBytes)
            }
            LocalTorrentEngine(receiverConfig).use { restored ->
                restored.start()
                val row = requireNotNull(restored.status(fixture.key))
                assertEquals(LocalDefinitionBinding.Outcome.BLOCKED, restored.bindStoppedDefinition(stale))
                val checked = requireNotNull(checkSource(restored, row))
                val review = if (multi) {
                    val cache = File(fixture.place.parentFile, "peer-review")
                    val peerReview = requireNotNull(restored.reviewStoppedPeerBinding(row, cache, listOf(peer)) { true })
                    assertArrayEquals(checked.bytes(), peerReview.bytes())
                    assertTrue(requireNotNull(cache.list()).isEmpty())
                    peerReview
                } else checked
                review.bytes().fill(0)
                assertEquals(LocalDefinitionBinding.Outcome.VERIFIED, restored.bindStoppedDefinition(review))
                assertEquals(LocalDefinitionBinding.Outcome.BLOCKED, restored.bindStoppedDefinition(review))
                assertEquals(listOf(fixture.key), restored.completeIdentityInventory())
                assertEquals(row.nativeReviewToken, restored.exactStatus(fixture.identity)?.nativeReviewToken)
            }
        }
        fixture.store().use { store ->
            assertEquals(fixture.identity, store.boundIdentity(fixture.key))
            assertArrayEquals(expected, store.retainedMetainfo(fixture.key))
        }
        LocalTorrentEngine(receiverConfig).use { cold ->
            cold.start()
            val row = requireNotNull(cold.exactStatus(fixture.identity))
            assertTrue(row.stopped)
            assertEquals(destination.path, row.savePath)
            assertEquals(0L, row.payloadDownloadedBytes)
            assertEquals(0L, row.doneBytes)
            assertEquals(fixture.identity, cold.readVerifiedInfohashes(fixture.key)?.identity)
            assertEquals(listOf(fixture.key), cold.completeIdentityInventory())
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        fixture.sibling?.let { assertArrayEquals(copies.last(), it.readBytes()) }
        assertFalse(File(destination, fixture.payload.relativeTo(fixture.place).path).exists())
        fixture.sibling?.let { assertFalse(File(destination, it.relativeTo(fixture.place).path).exists()) }
    }

    @Test fun bindingChecksBothCommittedRowsBeforePublishingIdentity() = withFixture(hybrid = true) { fixture ->
        val snapshot = fixture.snapshot()
        fixture.store().use { store ->
            store.save(fixture.key, snapshot)
            fixture.database().use { db ->
                db.execSQL("CREATE TRIGGER change_binding AFTER INSERT ON resume_metainfo " +
                    "BEGIN UPDATE resumes SET revision=revision+1 WHERE hash=NEW.hash; END")
            }
            assertThrows(IOException::class.java) {
                store.bindVerifiedIdentity(fixture.key, snapshot, fixture.identity, fixture.metainfo)
            }
            assertThrows(IOException::class.java) { store.boundIdentity(fixture.key) }
        }
        fixture.database().use { it.execSQL("DROP TRIGGER change_binding") }
        fixture.store().use { reopened ->
            assertArrayEquals(snapshot, reopened.current(fixture.key))
            assertEquals(fixture.identity, reopened.boundIdentity(fixture.key))
            assertArrayEquals(fixture.metainfo, reopened.retainedMetainfo(fixture.key))
        }
    }

    @Test fun policyCapAndPauseBelongToVerifiedRegistrationAcrossColdOpen() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            runBlocking {
                val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
                val owner = if (hybrid) fixture.identity.encode() else requireNotNull(fixture.identity.v2)
                lateinit var old: io.github.gamesbyian.chunks.seeding.LocalSeedingPort
                LocalTorrentEngine(config).use { engine ->
                    engine.start()
                    assertTrue(engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) is LocalAddResult.AddedStopped)
                    old = io.github.gamesbyian.chunks.seeding.LocalSeedingPort(engine)
                    assertEquals(owner, old.transfers().single().infoHash)
                    assertFalse(old.setUploadLimit(fixture.key, 1024))
                    assertNull(old.observe(fixture.key))
                    assertTrue(old.setUploadLimit(owner, 8192))
                    assertEquals(8192, old.uploadLimit(owner))
                }
                LocalTorrentEngine(config).use { engine ->
                    engine.start()
                    val port = io.github.gamesbyian.chunks.seeding.LocalSeedingPort(engine)
                    assertEquals(owner, port.transfers().single().infoHash)
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(fixture.key).outcome)
                    awaitTransfer { engine.status(fixture.key)?.state == LocalTransferState.SEEDING }
                    assertFalse(old.setUploadLimit(owner, 512))
                    assertFalse(old.pause(owner))
                    assertFalse(port.pause(fixture.key))
                    awaitTransfer { port.observe(owner)?.seeding == true }
                    assertTrue(port.pause(owner))
                    assertTrue(requireNotNull(engine.exactStatus(fixture.identity)).stopped)
                }
            }
        }
    }

    @Test fun uploadOnlyRestoresOnlyTheFullOwnerAndRejectsThePreviousToken() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            lateinit var first: LocalTransferStatus
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                first = (engine.addStoppedChecked(fixture.metainfo, fixture.place, fixture.identity) as LocalAddResult.AddedStopped).status
                assertFalse(first.identityUnresolved)
                assertEquals(fixture.identity, first.verifiedV2Identity)
                assertEquals(LocalUploadOnlyOutcome.APPLIED, engine.setUploadOnly(fixture.key, true, reviewed = first))
                first = requireNotNull(engine.exactStatus(fixture.identity))
                assertTrue(first.uploadOnlyChosen)
            }
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val row = requireNotNull(engine.exactStatus(fixture.identity))
                assertTrue(row.uploadOnlyChosen)
                assertEquals(LocalUploadOnlyOutcome.NOT_SAVED, engine.setUploadOnly(fixture.key, false, reviewed = first))
                assertEquals(true to true, engine.uploadOnlyFlags(fixture.key))
                assertEquals(LocalUploadOnlyOutcome.OFF_HELD, engine.setUploadOnly(fixture.key, false, reviewed = row))
                assertEquals(true to false, engine.uploadOnlyFlags(fixture.key))
            }
        }
    }

    private inline fun awaitTransfer(observe: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (observe()) return
            Thread.sleep(50L)
        }
        assertTrue("The exact peer transfer did not reach its verified state", observe())
    }

    @Test fun livePausedV2AndHybridCanBeCommittedWithoutClaimingExistingBytes() {
        for (hybrid in listOf(false, true)) withFixture(hybrid) { fixture ->
            val incorrect = ByteArray(fixture.bytes.size) { (fixture.bytes[it].toInt() xor 0xff).toByte() }
            fixture.payload.writeBytes(incorrect)
            val unrelated = File(fixture.place, "unrelated.bin").apply { writeText("preserve") }
            val native = SessionManager(false)
            val settings = SettingsPack().listenInterfaces("127.0.0.1:0").apply {
                setEnableDht(false)
                setEnableLsd(false)
                setBoolean(settings_pack.bool_types.enable_upnp.swigValue(), false)
                setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(), false)
            }
            val sessionParams = SessionParams(settings).apply { setPosixDiskIO() }
            val snapshot = try {
                native.start(sessionParams)
                val plan = AddTorrentParams().apply {
                    setTorrentInfo(TorrentInfo(fixture.metainfo))
                    setSavePath(fixture.place.absolutePath)
                    setFlags(TorrentFlags.PAUSED.or_(TorrentFlags.DUPLICATE_IS_ERROR))
                }
                val error = error_code()
                val raw = native.swig().add_torrent(plan.swig(), error)
                assertEquals(0, error.value())
                assertTrue(raw.is_valid)
                val handle = TorrentHandle(raw)
                assertTrue(handle.flags.and_(TorrentFlags.PAUSED).non_zero())
                assertEquals(fixture.place.absolutePath, handle.savePath())
                assertEquals(fixture.identity, LocalResumeIdentity.verifyV2Definition(
                    fixture.metainfo, requireNotNull(handle.torrentFile()))?.identity)
                val exactV2 = requireNotNull(fixture.identity.v2)
                val alternateV2 = exactV2.dropLast(1) + (if (exactV2.endsWith("0")) "f" else "0")
                val locator = sha256_hash.from_hex(alternateV2)
                val located = native.swig().find_torrent(locator)
                assertTrue(located.is_valid)
                assertEquals(fixture.identity,
                    LocalResumeIdentity.read(requireNotNull(TorrentHandle(located).torrentFile())))
                val conflicting = AddTorrentParams.parseMagnetUri("magnet:?xt=urn:btmh:1220$alternateV2").apply {
                    setSavePath(fixture.place.absolutePath)
                    setFlags(TorrentFlags.PAUSED.or_(TorrentFlags.DUPLICATE_IS_ERROR))
                }
                val duplicateError = error_code()
                assertFalse(native.swig().add_torrent(conflicting.swig(), duplicateError).is_valid)
                assertTrue(duplicateError.value() != 0)
                assertTrue(raw.is_valid)
                val resume = Vectors.byte_vector2bytes(libtorrent.write_resume_data_buf_ex(
                    raw.get_resume_data(TorrentHandle.SAVE_INFO_DICT)))
                fixture.store().use { store ->
                    assertTrue(store.registerVerifiedV2(fixture.key, resume, fixture.metainfo, fixture.place))
                }
                resume
            } finally {
                native.stop()
            }
            fixture.store().use { store ->
                assertArrayEquals(snapshot, store.current(fixture.key))
                assertArrayEquals(fixture.metainfo, store.retainedMetainfo(fixture.key))
                assertEquals(fixture.identity, store.boundIdentity(fixture.key))
            }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = fixture.state)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                assertTrue(requireNotNull(engine.status(fixture.key)).stopped)
                val recheck = engine.recheckStopped(fixture.key)
                assertEquals(LocalCommandOutcome.VERIFIED, recheck.outcome)
                assertEquals(0, recheck.status?.progressPpm)
            }
            assertArrayEquals(incorrect, fixture.payload.readBytes())
            assertEquals("preserve", unrelated.readText())
        }
    }

    @Test fun refusesUnverifiedOrClaimedSnapshotsAndRequiresAnExplicitNewGeneration() = withFixture(hybrid = true) { fixture ->
        val snapshot = fixture.snapshot()
        val header = "10:info-hash232:"
        val serialized = snapshot.toString(Charsets.ISO_8859_1)
        val headerAt = serialized.indexOf(header)
        check(headerAt >= 0 && headerAt == serialized.lastIndexOf(header))
        val missingV2Header = snapshot.copyOfRange(0, headerAt) +
            snapshot.copyOfRange(headerAt + header.length + 32, snapshot.size)
        val unboundHeader = fixture.snapshot { setInfoHashes(InfoHash()) }
        val running = fixture.snapshot { setFlags(torrent_flags_t()) }
        val autoManaged = fixture.snapshot { setFlags(TorrentFlags.PAUSED.or_(TorrentFlags.AUTO_MANAGED)) }
        val seeding = fixture.snapshot { setFlags(TorrentFlags.PAUSED.or_(TorrentFlags.SEED_MODE)) }
        val claimed = fixture.snapshot {
            val completed = bitfield(3, false)
            try {
                completed.set_bit(0)
                swig().set_have_pieces(completed)
            } finally { completed.delete() }
        }
        val aliased = fixture.snapshot {
            swig().set_renamed_files(org.libtorrent4j.swig.int_string_map().apply { put(0, "other.bin") })
        }
        val wrongPlace = File(fixture.place.parentFile, "different-place").apply { check(mkdir()) }
        val differentDefinition = TorrentBuilder().path(fixture.payload).pieceSize(32_768)
            .flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        fixture.store().use { store ->
            for (rejected in listOf(missingV2Header, unboundHeader, running, autoManaged, seeding, claimed, aliased)) {
                assertFalse(store.registerVerifiedV2(fixture.key, rejected, fixture.metainfo, fixture.place))
            }
            assertFalse(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, wrongPlace))
            assertFalse(store.registerVerifiedV2(fixture.key, snapshot, differentDefinition, fixture.place))
            assertNull(store.current(fixture.key))
            assertNull(store.retainedMetainfo(fixture.key))
            assertNull(store.boundIdentity(fixture.key))

            assertTrue(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
            assertFalse(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
            store.removeIntent(fixture.key)
            assertFalse(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
            assertTrue(store.restorableKeys().isEmpty())
            store.removeCommit(fixture.key)
            assertTrue(store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
        }
        assertArrayEquals(fixture.bytes, fixture.payload.readBytes())
        assertTrue(wrongPlace.list().isNullOrEmpty())
    }

    @Test fun definitionInsertFailureRollsBackTheResumeAndStaleWritersCannotReplaceIt() = withFixture { fixture ->
        val snapshot = fixture.snapshot()
        fixture.store().use { store ->
            fixture.database().use { db ->
                // Abort only the second write, after the resume row was prepared.
                db.execSQL("CREATE TRIGGER refuse_definition BEFORE INSERT ON resume_metainfo " +
                    "BEGIN SELECT RAISE(ABORT, 'controlled definition refusal'); END")
            }
            assertThrows(IOException::class.java) {
                store.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place)
            }
            assertThrows(IOException::class.java) { store.canRegister(fixture.key) }
        }
        fixture.database().use { db -> db.execSQL("DROP TRIGGER refuse_definition") }
        fixture.store().use { stale ->
            assertTrue(stale.canRegister(fixture.key))
            assertTrue(stale.restorableKeys().isEmpty())
            assertNull(stale.boundIdentity(fixture.key))
            assertNull(stale.retainedMetainfo(fixture.key))
            fixture.store().use { current ->
                assertTrue(current.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place))
            }
            assertThrows(IOException::class.java) {
                stale.registerVerifiedV2(fixture.key, snapshot, fixture.metainfo, fixture.place)
            }
        }
        fixture.store().use { store ->
            assertArrayEquals(snapshot, store.current(fixture.key))
            assertArrayEquals(fixture.metainfo, store.retainedMetainfo(fixture.key))
            assertEquals(fixture.identity, store.boundIdentity(fixture.key))
        }
    }

    /**
     * libtorrent#8012 on the installed verified path: a fully verified v2 or hybrid job whose resume
     * snapshot is over the store limit (lowered here so a small real payload crosses it) is saved
     * without the leaf hashes of its complete files, restores with its bound full identity and no
     * recheck, and still serves exact bytes to a reviewed receiver.
     */
    @Test fun oversizedVerifiedSnapshotIsSavedWithoutLeafHashesAndRestoresBoundWithoutRecheck() {
        for (hybrid in listOf(false, true)) {
            val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.toPath()
            val root = Files.createTempDirectory(cache, "chunks-large-v2-resume-").toFile()
            try {
                val state = File(root, "state").apply { check(mkdir()) }
                val place = File(root, "approved-place").apply { check(mkdir()) }
                val bytes = ByteArray(4 shl 20).also { java.util.Random(8012).nextBytes(it) }
                val payload = File(place, "large-v2.bin").apply { writeBytes(bytes) }
                val metainfo = TorrentBuilder().path(payload).pieceSize(1 shl 20).apply {
                    if (!hybrid) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val identity = TorrentMetainfoReader.inspectV2(metainfo).identity
                val key = identity.legacyLocator()
                val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state,
                    allowMultipleConnectionsPerIp = true, resumeSnapshotLimitBytes = 4_000)
                LocalTorrentEngine(config).use { engine ->
                    engine.start()
                    assertTrue(engine.addStoppedChecked(metainfo, place, identity) is LocalAddResult.AddedStopped)
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
                    awaitTransfer { engine.exactStatus(identity)?.state == LocalTransferState.SEEDING }
                    assertTrue(engine.saveResumeData() >= 1)
                    assertTrue("hybrid=$hybrid", engine.trimmedResumeSaveCount >= 1)
                    assertEquals(0, engine.oversizedResumeRefusalCount)
                }
                LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state)).use { store ->
                    val saved = requireNotNull(store.current(key))
                    assertTrue("Saved within the limit: ${saved.size}", saved.size <= 4_000)
                    assertEquals(identity, store.boundIdentity(key))
                    assertArrayEquals(metainfo, store.retainedMetainfo(key))
                }
                val receiverPlace = File(root, "receiver-place").apply { check(mkdir()) }
                LocalTorrentEngine(config).use { restarted ->
                    restarted.start()
                    assertTrue(restarted.restoreProblems.toString(), restarted.restoreProblems.isEmpty())
                    assertEquals(identity, requireNotNull(restarted.readVerifiedInfohashes(key)).identity)
                    assertEquals("Restored verified without a recheck", 1_000_000,
                        requireNotNull(restarted.exactStatus(identity)).progressPpm)
                    assertEquals(LocalCommandOutcome.VERIFIED, restarted.resume(key).outcome)
                    awaitTransfer { restarted.exactStatus(identity)?.state == LocalTransferState.SEEDING }
                    LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                        allowMultipleConnectionsPerIp = true, stateDirectory = File(root, "receiver-state")
                            .apply { check(mkdir()) })).use { receiver ->
                        receiver.start()
                        assertTrue(receiver.addStoppedChecked(metainfo, receiverPlace, identity) is LocalAddResult.AddedStopped)
                        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(key).outcome)
                        assertTrue(receiver.connectPeer(key, InetSocketAddress("127.0.0.1", restarted.listenPort())))
                        awaitTransfer { receiver.exactStatus(identity)?.state == LocalTransferState.SEEDING }
                        assertTrue(receiver.flushCompletedForLibraryRead(key, timeoutMs = 30_000L))
                    }
                }
                assertArrayEquals(bytes, File(receiverPlace, payload.name).readBytes())
                assertArrayEquals(bytes, payload.readBytes())
            } finally {
                root.deleteRecursively()
            }
        }
    }
}
