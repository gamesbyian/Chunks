package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.engine.peerDelivered
import io.github.gamesbyian.chunks.engine.*
import io.github.gamesbyian.chunks.model.EnvironmentSnapshots
import io.github.gamesbyian.chunks.model.UnifiedTransferObservations
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalDonorGroupTest {
    @get:Rule val temp = TemporaryFolder()

    /** The assembled image, copied out while its originals are still pinned. */
    private fun staged(engine: LocalTorrentEngine, review: LocalStoppedSwarmReview.Review, cancelled: () -> Boolean,
                       progress: (Long) -> Unit): ByteArray? =
        LocalStoppedSwarmReview.prepare(engine, review, cancelled, progress) { image ->
            ByteArray(image.size.toInt()).also { image.read(0, it, 0, it.size) }
        }

    @Test fun interruptedBeforeNativeSwitchRequiresExplicitOriginalCheckpointAfterRestart() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("app-state").canonicalFile
        val place = temp.newFolder("original").canonicalFile
        val file = File(place, "payload.bin")
        val bytes = kotlin.random.Random(401).nextBytes(65536)
        file.writeBytes(bytes)
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(definition).identity
        val original = bytes.copyOf().apply { fill(0, 32768) }
        file.writeBytes(original)
        val id = LocalStoppedReconstruction.newId()
        val staged = File(LocalStoppedReconstruction.destination(root, id).apply { check(mkdir()) }, file.name)
        staged.writeBytes(bytes)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val log = File(File(root, "stopped-merge-receipts").apply { check(mkdir()) }, "$id.log")
        fun digest(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(data).toHexString()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(definition, place, owner) as LocalAddResult.AddedStopped
            val row = requireNotNull(engine.recheckRegistration(added.status).status)
            val sample = requireNotNull(LocalStoppedSwarmReview.originalTarget(engine, row))
            val pins = "${digest(bytes)}:${LocalStoppedReconstruction.originalScope(sample)}:${digest(original)}"
            val source = io.github.gamesbyian.chunks.model.TorrentIdentity(null, "a".repeat(64))
            log.writeText("V1 ${source.encode()} ${owner.encode()} 32768 65536 $pins\nSWITCH\n")
            assertTrue(engine.saveResumeDataFor(row.infoHash))
        }
        val receipt = log.readText()
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = requireNotNull(engine.exactStatus(owner))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            val token = row.nativeReviewToken
            var offer: LocalStoppedReconstruction.Interrupted? = null
            LocalStoppedReconstruction.history(root, engine, owner, token, place.path) { offer = it }
            val reviewed = requireNotNull(offer)
            assertTrue(reviewed.originalFolder)
            assertFalse(LocalStoppedReconstruction.readyForNextMerge(root, engine, owner, token, place.path) { false })
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { true })
            file.writeBytes(original.copyOf().apply { this[lastIndex]++ })
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false })
            file.writeBytes(original)
            assertTrue(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false })
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false })
            assertTrue(LocalStoppedReconstruction.readyForNextMerge(root, engine, owner, token, place.path) { false })
            val current = requireNotNull(engine.exactStatus(owner))
            assertTrue(current.stopped)
            assertEquals(place.path, current.savePath)
            assertEquals(32768L, current.doneBytes)
            assertEquals(receipt, log.readText())
            assertArrayEquals(original, file.readBytes())
            assertArrayEquals(bytes, staged.readBytes())
        }
    }

    /** Far past the in-memory limit: every input is read a piece at a time and the copy is verified on disk. */
    @Test fun rebuildsAFileTooLargeToHoldInMemoryAndKeepsBothOriginals() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("app-state").canonicalFile
        val donorPlace = temp.newFolder("donor").canonicalFile
        val targetPlace = temp.newFolder("target").canonicalFile
        val bytes = kotlin.random.Random(88).nextBytes(StoppedPieceComparison.LIMIT + 3 * 65536 + 123)
        val donorFile = File(donorPlace, "payload.bin").apply { writeBytes(bytes) }
        val targetFile = File(targetPlace, "payload.bin").apply { writeBytes(bytes) }
        fun definition(file: File, piece: Int) = TorrentBuilder().path(file).pieceSize(piece).generate().entry().bencode()
        val donorDefinition = definition(donorFile, 32768)
        val targetDefinition = definition(targetFile, 65536)
        val donorId = TorrentMetainfoReader.inspectV2(donorDefinition).identity
        val targetId = TorrentMetainfoReader.inspectV2(targetDefinition).identity
        // The destination keeps only its first half on disk.
        val partial = bytes.copyOf().apply { fill(0, size / 2) }
        targetFile.writeBytes(partial)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun add(definition: ByteArray, place: File, owner: io.github.gamesbyian.chunks.model.TorrentIdentity) =
                requireNotNull(engine.recheckRegistration(
                    (engine.addStoppedChecked(definition, place, owner) as LocalAddResult.AddedStopped).status).status)
            val donor = add(donorDefinition, donorPlace, donorId)
            val target = add(targetDefinition, targetPlace, targetId)
            val source = requireNotNull(LocalStoppedSwarmReview.source(engine, requireNotNull(donorId.v2)))
            val destination = requireNotNull(LocalStoppedSwarmReview.job(requireNotNull(engine.exactStatus(targetId))))
            val review = requireNotNull(LocalStoppedSwarmReview.review(engine, source, destination, { true }) {})
            assertTrue(review.recoverable && review.completeTarget)
            var read = 0L
            val result = LocalStoppedReconstruction.run(engine, review, root, LocalStoppedReconstruction.newId(),
                { false }) { read = it }
            assertTrue(result.message, result.recovered > 0 && "Every piece verified." in result.message)
            assertTrue(read > bytes.size)
            val moved = requireNotNull(engine.exactStatus(targetId))
            assertEquals(1_000_000, moved.progressPpm)
            assertNotEquals(targetPlace.path, moved.savePath)
            assertArrayEquals(bytes, File(moved.savePath, "payload.bin").readBytes())
            assertArrayEquals(partial, targetFile.readBytes())
            assertArrayEquals(bytes, donorFile.readBytes())
            assertTrue(engine.status(donor.infoHash)!!.stopped)
            assertEquals(target.nativeReviewToken, moved.nativeReviewToken)
        }
    }

    /** O179: past both former limits, 8 MiB and 2,048 pieces, with gaps spread over the whole file. */
    @Test fun runningDownloadImportsAFileTooLargeToHoldInMemory() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("app-state").canonicalFile
        val bytes = kotlin.random.Random(179).nextBytes(36 * 1024 * 1024 + 77)
        val source = File(temp.newFolder("donor").canonicalFile, "payload.bin").apply { writeBytes(bytes) }
        fun definition(file: File, piece: Int) = TorrentBuilder().path(file).pieceSize(piece).generate().entry().bencode()
        val donorDefinition = definition(source, 32768)
        val donorId = TorrentMetainfoReader.inspectV2(donorDefinition).identity
        val partial = bytes.copyOf().apply { for (i in 0..size / 16384 step 3) fill(0, i * 16384, minOf(size, (i + 1) * 16384)) }
        val state = temp.newFolder("state")
        val savedState = File(temp.root, "saved-state")
        var resumed: Pair<String, Pair<Int, Int>>? = null
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = state)
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun add(definition: ByteArray, place: File) = requireNotNull(engine.recheckRegistration((engine.addStoppedChecked(
                definition, place, TorrentMetainfoReader.inspectV2(definition).identity) as LocalAddResult.AddedStopped).status).status)
            val donor = add(donorDefinition, source.parentFile)
            val job = requireNotNull(LocalStoppedSwarmReview.source(engine, requireNotNull(donorId.v2)))
            fun running(name: String): Triple<LocalTransferStatus, File, LocalStoppedSwarmReview.Suggestion> {
                val file = File(temp.newFolder(name).canonicalFile, "$name.bin").apply { writeBytes(bytes) }
                val definition = definition(file, 16384)
                file.writeBytes(partial)
                val row = add(definition, file.parentFile)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
                assertEquals(LocalUploadOnlyOutcome.APPLIED, engine.setUploadOnly(row.infoHash, true))
                val live = requireNotNull(engine.status(row.infoHash))
                val match = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine,
                    UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, live), verify = listOf(job)) { true }).single()
                return Triple(live, file, match)
            }
            fun observed(row: LocalTransferStatus) =
                UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, requireNotNull(engine.status(row.infoHash)))

            val (row, file, match) = running("complete")
            val target = observed(row)
            val review = requireNotNull(LocalActiveMerge.review(engine, target, match) { true })
            assertEquals((0..bytes.size / 16384 step 3).toList(), review.missing)
            assertEquals(LocalCommandOutcome.REFUSED, LocalActiveMerge.execute(root, engine, review) { false })
            assertArrayEquals(partial, file.readBytes())
            // Just enough space: every written piece uses some of it.
            var written = 0
            val free = { _: File -> match.bytes + LocalPayloadCopy.SPACE_MARGIN_BYTES - written * 16384L }
            assertEquals(LocalCommandOutcome.VERIFIED, LocalActiveMerge.execute(root, engine, review,
                beforePiece = { written = it; true }, space = free) { true })
            assertArrayEquals(bytes, file.readBytes())
            assertArrayEquals(bytes, source.readBytes())
            assertEquals(1_000_000, engine.status(row.infoHash)!!.progressPpm)
            assertEquals("no peer gave these bytes", 0L, engine.status(row.infoHash)!!.payloadDownloadedBytes)
            assertEquals(LocalActiveMerge.Recovery.Recorded(match.bytes.toLong()),
                LocalActiveMerge.recover(root, engine, observed(row)) { true })
            assertEquals("one attempt", LocalCommandOutcome.REFUSED, LocalActiveMerge.execute(root, engine, review) { true })

            // The donor changes after its review: the damaged piece is caught before it is written.
            val (second, damaged, secondMatch) = running("damaged")
            val approved = requireNotNull(LocalActiveMerge.review(engine, observed(second), secondMatch) { true })
            val victim = approved.missing[100]
            assertEquals(LocalCommandOutcome.UNCERTAIN, LocalActiveMerge.execute(root, engine, approved, { index ->
                if (index == 100) java.io.RandomAccessFile(source, "rw").use {
                    it.seek(victim * 16384L); it.write(ByteArray(16384))
                }
                true
            }) { true })
            // Pieces imported since the last checkpoint are saved even when the import ends early.
            state.copyRecursively(savedState)
            resumed = second.infoHash to (approved.missing[99] to victim)
            assertEquals(false, engine.hasVerifiedPiece(second.infoHash, victim))
            assertEquals(true, engine.hasVerifiedPiece(second.infoHash, approved.missing[99]))
            val after = damaged.readBytes()
            assertArrayEquals(ByteArray(16384), after.copyOfRange(victim * 16384, (victim + 1) * 16384))
            val left = approved.missing.drop(100).sumOf { minOf(bytes.size - it * 16384, 16384).toLong() }
            assertEquals(LocalActiveMerge.Recovery.Unread(left), LocalActiveMerge.recover(root, engine, observed(second)) { true })
            assertTrue(engine.status(donor.infoHash)!!.stopped)
        }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = savedState)).use { engine ->
            engine.start()
            val (hash, pieces) = requireNotNull(resumed)
            val deadline = System.nanoTime() + 15_000_000_000L
            while (engine.hasVerifiedPiece(hash, pieces.first) != true && System.nanoTime() < deadline) Thread.sleep(50)
            assertEquals(true, engine.hasVerifiedPiece(hash, pieces.first))
            assertEquals(false, engine.hasVerifiedPiece(hash, pieces.second))
        }
    }

    @Test fun interruptedSwitchUsesExactStoppedBytesEvenBesideAnUnreadableLog() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("root").canonicalFile
        val id = LocalStoppedReconstruction.newId()
        val folder = LocalStoppedReconstruction.destination(root, id).apply { check(mkdir()) }
        val payload = kotlin.random.Random(72).nextBytes(65536)
        val file = File(folder, "example.bin").apply { writeBytes(payload) }
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(definition).identity
        val logs = File(root, "stopped-merge-receipts").apply { check(mkdir()) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
        val source = io.github.gamesbyian.chunks.model.TorrentIdentity(null, "a".repeat(64))
        val receipt = "V1 ${source.encode()} ${owner.encode()} 32768 65536 $sha\nSWITCH\n"
        val valid = File(logs, "$id.log").apply { writeText(receipt) }
        val torn = File(logs, "${LocalStoppedReconstruction.newId()}.log").apply { writeText("incomplete") }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(definition, folder, owner) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added.status).outcome)
            val token = added.status.nativeReviewToken
            fun history(place: String = folder.path) = LocalStoppedReconstruction.history(root, engine, owner, token, place)
            assertThrows(IllegalArgumentException::class.java) { history("/moved") }
            val result = history()
            assertEquals(2, result.size)
            assertTrue(result.first().contains("independently verifies"))
            assertTrue(result.last().contains("across all transfers: 1"))
            file.writeBytes(ByteArray(payload.size))
            assertTrue(history().first().contains("unconfirmed"))
            assertArrayEquals(ByteArray(payload.size), file.readBytes())
            assertEquals(receipt, valid.readText())
            assertEquals("incomplete", torn.readText())
            file.writeBytes(payload)
            var recovery: LocalStoppedReconstruction.Interrupted? = null
            fun inspect() = LocalStoppedReconstruction.history(root, engine, owner, token, folder.path) { recovery = it }
            inspect()
            assertNull(recovery)
            assertTrue(torn.delete())
            inspect()
            val offer = requireNotNull(recovery)
            assertEquals(payload.size.toLong(), offer.verifiedBytes)
            assertTrue(LocalStoppedReconstruction.checkpoint(root, engine, offer) { false })
            assertTrue(history().single().contains("later stopped checkpoint"))
            assertEquals(receipt, valid.readText())
            assertArrayEquals(payload, file.readBytes())
            assertTrue(requireNotNull(engine.exactStatus(owner)).stopped)
        }
    }

    @Test fun laterMergeCanSettleAnInterruptedPartialSwitchOnlyAfterAnExactSavedMap() =
        interruptedPartialSwitch(false)

    @Test fun interruptedPartialSwitchPreservesNewVerifiedPiecesAcrossRestart() =
        interruptedPartialSwitch(true)

    private fun interruptedPartialSwitch(advanced: Boolean) {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("private").canonicalFile
        val id = LocalStoppedReconstruction.newId()
        val folder = LocalStoppedReconstruction.destination(root, id).apply { check(mkdir()) }
        val payload = kotlin.random.Random(42).nextBytes(65536)
        val file = File(folder, "partial.bin").apply { writeBytes(payload) }
        val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
        val owner = TorrentMetainfoReader.inspectV2(definition).identity
        val staged = payload.copyOf().apply { fill(0, 32768) }
        payload.fill(0, if (advanced) 49152 else 32768)
        file.writeBytes(payload)
        val logs = File(root, "stopped-merge-receipts").apply { check(mkdir()) }
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(staged).toHexString()
        val source = io.github.gamesbyian.chunks.model.TorrentIdentity(null, "a".repeat(64))
        val receipt = "R2 ${source.encode()} ${owner.encode()} 16384 65536 $sha 1100 32768\nSWITCH\n"
        val valid = File(logs, "$id.log").apply { writeText(receipt) }
        val proof = File(root, "stopped-merge-checkpoints/$id.log")
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val added = engine.addStoppedChecked(definition, folder, owner) as LocalAddResult.AddedStopped
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added.status).outcome)
            val token = added.status.nativeReviewToken
            fun ready(review: String = token, stop: Boolean = false) =
                LocalStoppedReconstruction.readyForNextMerge(root, engine, owner, review, folder.path) { stop }
            assertFalse(ready("stale"))
            assertFalse(ready(stop = true))
            valid.writeText(receipt.replace("1100", "1010"))
            assertFalse(ready())
            assertFalse(proof.exists())
            valid.writeText(receipt)
            val row = requireNotNull(engine.exactStatus(owner))
            assertEquals(if (advanced) 49152L else 32768L, row.doneBytes)
            if (advanced) {
                // A still-missing block may have changed without a new native have bit.
                file.writeBytes(payload.copyOf().apply { this[lastIndex] = 1 })
                assertFalse(ready())
                file.writeBytes(payload.copyOf().apply { this[0]++ })
                assertFalse(ready())
                file.writeBytes(staged)
                assertFalse(ready())
                assertFalse(proof.exists())
                file.writeBytes(payload)
            }
            val expected = listOf(true, true, advanced, false)
            assertEquals(expected, expected.indices.map { engine.hasVerifiedPiece(row.infoHash, it) })
            val history = LocalStoppedReconstruction.history(root, engine, owner, token, folder.path)
            assertTrue(history.single().contains("independently verifies"))
            assertFalse(proof.exists())
            var offered: LocalStoppedReconstruction.Interrupted? = null
            LocalStoppedReconstruction.history(root, engine, owner, token, folder.path) { offered = it }
            val reviewed = requireNotNull(offered)
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { true })
            valid.writeText(receipt.replace("16384 65536", "8192 65536"))
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false })
            assertFalse(proof.exists())
            valid.writeText(receipt)
            val settled = LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false }
            assertFalse(LocalStoppedReconstruction.checkpoint(root, engine, reviewed) { false })
            // Decode an independent copy before close can write another snapshot.
            val state = requireNotNull(config.stateDirectory)
            val saved = LocalResumeDatabase.open(state, LocalResumeDirectoryInventory.prepare(state)).use {
                requireNotNull(it.current(row.infoHash))
            }
            val error = org.libtorrent4j.swig.error_code()
            val raw = org.libtorrent4j.swig.libtorrent.read_resume_data_ex(
                org.libtorrent4j.Vectors.bytes2byte_vector(saved), error)
            assertEquals(0, error.value())
            val params = org.libtorrent4j.AddTorrentParams(raw)
            assertEquals(owner, LocalResumeIdentity.read(params.infoHashes))
            assertEquals(owner, LocalResumeIdentity.read(requireNotNull(params.torrentInfo)))
            assertEquals(folder, File(params.savePath))
            assertTrue(params.flags.and_(org.libtorrent4j.TorrentFlags.PAUSED).non_zero())
            assertFalse(params.flags.and_(org.libtorrent4j.TorrentFlags.AUTO_MANAGED).non_zero())
            val have = raw.get_have_pieces()
            assertEquals(8, have.size())
            assertTrue((4 until 8).none { have.get_bit(it) })
            assertEquals(expected, expected.indices.map { have.get_bit(it) })
            assertTrue(engine.registrationStillStopped(row))
            assertTrue(proof.isFile)
            assertTrue(settled)
            assertTrue(ready())
            assertEquals(receipt, valid.readText())
            assertArrayEquals(payload, file.readBytes())
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val row = requireNotNull(engine.exactStatus(owner))
            assertTrue(row.stopped)
            val history = LocalStoppedReconstruction.history(root, engine, owner, row.nativeReviewToken, folder.path)
            assertTrue(history.single().contains("later stopped checkpoint"))
            assertArrayEquals(payload, file.readBytes())
        }
    }

    @Test fun consecutiveApprovedDonorsCompleteAStoppedHybridAcrossRestartWithoutChangingAnyPriorBacking() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("private").canonicalFile
        val bytes = kotlin.random.Random(145).nextBytes(65536)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val originals = mutableMapOf<File, ByteArray>()
        val fence = LocalScreenObservationRevision()
        fun setup(engine: LocalTorrentEngine, name: String, kind: Int, from: Int, to: Int): LocalTransferStatus {
            val parent = temp.newFolder(name).canonicalFile
            val file = File(parent, "$name.bin").apply { writeBytes(bytes) }
            val definition = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (kind == 1) flags(TorrentBuilder.V1_ONLY)
                if (kind == 2) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val initial = ByteArray(bytes.size)
            bytes.copyInto(initial, from, from, to)
            file.writeBytes(initial)
            originals[file] = initial
            val added = if (kind == 1) engine.addStoppedChecked(definition, parent)
                else engine.addStoppedChecked(definition, parent, TorrentMetainfoReader.inspectV2(definition).identity)
            val row = (added as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            assertTrue(engine.saveResumeDataFor(row.infoHash))
            return requireNotNull(engine.status(row.infoHash))
        }
        fun recover(engine: LocalTorrentEngine, source: LocalTransferStatus, target: LocalTransferStatus,
                    expected: ByteArray, gain: Long): File {
            val observed = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            val donor = requireNotNull(LocalStoppedSwarmReview.job(source))
            val pair = requireNotNull(LocalStoppedSwarmReview.comparisonPair(engine, observed, donor.key.storedIdentity(), donor))
            val review = requireNotNull(LocalStoppedSwarmReview.review(engine, pair.first.single(), pair.second, { true }, fence) {})
            val id = LocalStoppedReconstruction.newId()
            val result = LocalStoppedReconstruction.run(engine, review, root, id, { false }) {}
            assertEquals(result.message, gain, result.recovered)
            val folder = LocalStoppedReconstruction.destination(root, id)
            val file = File(folder, "target.bin")
            assertArrayEquals(expected, file.readBytes())
            val moved = requireNotNull(engine.status(target.infoHash))
            assertTrue(moved.stopped)
            assertEquals(folder.path, moved.savePath)
            assertNull(LocalStoppedSwarmReview.comparisonPair(engine, observed, donor.key.storedIdentity(), donor))
            originals.forEach { (path, content) -> assertArrayEquals(content, path.readBytes()) }
            return file
        }
        val partial = bytes.copyOf().apply { fill(0, 32768, 49152) }
        val (owner, second) = LocalTorrentEngine(config).use { engine ->
            engine.start()
            val first = setup(engine, "first", 1, 0, 32768)
            val second = setup(engine, "second", 2, 32768, 49152)
            val target = setup(engine, "target", 3, 49152, 65536)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(target).outcome)
            fun live() = requireNotNull(engine.status(target.infoHash))
            val running = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, live())
            val donor = requireNotNull(LocalStoppedSwarmReview.job(first))
            val match = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running,
                verify = listOf(donor)) { true }).single()
            assertEquals(32768, match.bytes)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, donor, match) { false })
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(
                running.copy(localRegistration = "stale"), donor, match) { true })
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(
                running.copy(reportedSaveFolder = first.savePath), donor, match) { true })
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(
                running, donor.copy(token = "stale"), match) { true })
            val file = File(first.savePath, "first.bin")
            val original = File(first.savePath, "original")
            java.nio.file.Files.move(file.toPath(), original.toPath())
            original.copyTo(file)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, donor, match) { true })
            assertFalse(live().stopped)
            val fresh = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running,
                verify = listOf(donor)) { true }).single()
            assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(running, donor, fresh) { true })
            assertTrue(live().stopped)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, donor, match) { true })
            assertTrue(engine.list().all { it.stopped })
            originals.forEach { (path, content) -> assertArrayEquals(content, path.readBytes()) }
            // Substitute an equal-byte file between the last staged read and the native switch.
            val refusals = temp.newFolder("refused-switches").canonicalFile
            for (swap in listOf(file, File(target.savePath, "target.bin"))) {
                val review = requireNotNull(LocalStoppedSwarmReview.review(engine, donor,
                    requireNotNull(LocalStoppedSwarmReview.job(live())), { true }, fence) {})
                val id = LocalStoppedReconstruction.newId()
                val kept = File(swap.parentFile, "kept-before-switch")
                val result = LocalStoppedReconstruction.run(engine, review, refusals, id, { false }, switching = {
                    java.nio.file.Files.move(swap.toPath(), kept.toPath())
                    kept.copyTo(swap)
                }) {}
                assertEquals(0L, result.recovered)
                assertEquals(target.savePath, live().savePath)
                assertTrue(live().stopped)
                assertArrayEquals(partial, File(LocalStoppedReconstruction.destination(refusals, id), "target.bin").readBytes())
                assertTrue(LocalStoppedReconstruction.history(refusals, engine, running.key.identity,
                    target.nativeReviewToken, target.savePath).all { it.contains("switch refused") })
                java.nio.file.Files.move(swap.toPath(), File(swap.parentFile, "replacement").toPath())
                java.nio.file.Files.move(kept.toPath(), swap.toPath())
            }
            originals[recover(engine, first, live(), partial, 32768)] = partial
            requireNotNull(target.verifiedV2Identity) to requireNotNull(second.verifiedV2Identity)
        }
        val completed = LocalTorrentEngine(config).use { engine ->
            engine.start()
            val target = requireNotNull(engine.exactStatus(owner))
            val donor = requireNotNull(engine.exactStatus(second))
            for (row in listOf(target, donor)) assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
            recover(engine, requireNotNull(engine.exactStatus(second)), requireNotNull(engine.exactStatus(owner)), bytes, 16384)
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val target = requireNotNull(engine.exactStatus(owner))
            assertTrue(target.stopped)
            assertEquals(completed.parent, target.savePath)
            assertArrayEquals(bytes, completed.readBytes())
            originals.forEach { (path, content) -> assertArrayEquals(content, path.readBytes()) }
            val history = LocalStoppedReconstruction.history(root, engine, owner, target.nativeReviewToken, target.savePath)
            assertEquals(2, history.size)
            assertTrue(history.first().contains("Current destination."))
            assertTrue(history.first().contains("Reviewed source · v2 ${second.v2}"))
            assertTrue(history.first().contains("65536 of 65536 bytes"))
            assertTrue(history.last().contains("Reviewed source · v1 "))
            assertTrue(history.last().contains("49152 of 65536 bytes"))
            assertEquals(1_000_000, engine.recheckRegistration(target).status?.progressPpm)
            val definition = requireNotNull(engine.comparisonMetainfo(target.infoHash))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(target.infoHash).outcome)
            val receive = temp.newFolder("independent")
            LocalTorrentEngine(config.copy(stateDirectory = temp.newFolder("receiver-state"))).use { receiver ->
                receiver.start()
                val peer = java.net.InetSocketAddress("127.0.0.1", engine.listenPort())
                val added = receiver.addStoppedChecked(definition, receive, owner, listOf(peer))
                assertTrue(added is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(target.infoHash).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (receiver.exactStatus(owner)?.progressPpm != 1_000_000 ||
                    !peerDelivered(receiver.exactStatus(owner), engine.exactStatus(owner), bytes.size.toLong())) {
                    assertTrue("Recovered seed did not deliver to the independent peer", System.nanoTime() < end)
                    Thread.sleep(80)
                }
                assertTrue(receiver.flushCompletedForLibraryRead(target.infoHash))
                assertArrayEquals(bytes, File(receive, "target.bin").readBytes())
            }
            assertEquals(0L, requireNotNull(engine.exactStatus(owner)).payloadDownloadedBytes)
            originals.forEach { (path, content) -> assertArrayEquals(content, path.readBytes()) }
        }
    }

    @Test fun runningZeroPieceTargetNeedsACompleteDonorAndSeparateStoppedReview() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(311).nextBytes(65536)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("empty-state"))
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun create(name: String, full: Boolean): Pair<LocalTransferStatus, File> {
                val root = temp.newFolder(name)
                val file = File(root, "$name.bin").apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(file).pieceSize(16384).generate().entry().bencode()
                if (!full) file.writeBytes(ByteArray(bytes.size))
                val owner = TorrentMetainfoReader.inspectV2(definition).identity
                val added = engine.addStoppedChecked(definition, root, owner) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status) to file
            }
            val (initial, declared) = create("donor", true)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(initial).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (engine.status(initial.infoHash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline)
                Thread.sleep(40)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(initial.infoHash).outcome)
            val before = requireNotNull(engine.status(initial.infoHash))
            val original = File(declared.parentFile, "current.bin")
            java.nio.file.Files.move(declared.toPath(), original.toPath())
            val relink = engine.relinkFiles(before.infoHash, before.nativeReviewToken, before.savePath,
                mapOf(0 to original.name), mapOf(0 to requireNotNull(LocalBackingIdentity.of(original.toPath()))))
            assertTrue("$relink", relink is LocalFileRelink.Relinked && relink.verified)
            val source = requireNotNull(engine.status(initial.infoHash))
            val (target, file) = create("empty", false)
            val started = requireNotNull(engine.toggleReviewed(target).status)
            assertFalse(started.stopped)
            assertEquals(0L, started.doneBytes)
            val active = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, started)
            val donor = requireNotNull(LocalStoppedSwarmReview.source(engine, source.infoHash))
            val match = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                verify = listOf(donor)) { true }).single()
            assertEquals(bytes.size.toLong(), match.bytes)
            val metadata = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                sourceHash = source.infoHash, includeUnmatched = true) { true }).single()
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, donor, metadata) { true })
            assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(active, donor, match) { true })
            val row = requireNotNull(engine.status(target.infoHash))
            assertTrue(row.stopped)
            assertFalse(engine.checkpointStoppedReconstruction(row, List(4) { false }))
            val review = requireNotNull(LocalStoppedSwarmReview.review(engine, donor,
                requireNotNull(LocalStoppedSwarmReview.job(row)), { true }) {})
            assertTrue(review.completeTarget)
            assertArrayEquals(bytes, staged(engine, review, { false }) {})
            assertArrayEquals(ByteArray(bytes.size), file.readBytes())
            assertArrayEquals(bytes, original.readBytes())
            java.nio.file.Files.move(original.toPath(), declared.toPath())
            original.writeBytes(bytes)
            assertNull(staged(engine, review, { false }) {})
            assertArrayEquals(bytes, declared.readBytes())
        }
    }

    @Test fun twoRunningPartialJobsRequireSeparateStopsAndFreshSourceProof() = runningPair(true)

    @Test fun matchingFilesWithOnlyTheSamePiecesCannotOfferSourceStop() = runningPair(false)

    @Test fun stoppedDestinationCanRequestSourceStopWithoutStarting() = runningPair(true, keepStopped = true)

    @Test fun emptyRunningHybridCanStopLongerV2DonorWithFullCoverage() = runningPair(true, empty = true)

    @Test fun emptyStoppedHybridCannotStopADonorWithOnlyPartialCoverage() =
        runningPair(false, keepStopped = true, empty = true)

    private fun runningPair(complementary: Boolean, keepStopped: Boolean = false, empty: Boolean = false) {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("merge").canonicalFile
        val bytes = kotlin.random.Random(177).nextBytes(65536)
        val source = File(temp.newFolder("source"), "seed.bin").apply { writeBytes(bytes) }
        val wanted = if (empty && complementary) bytes.copyOf(32768) else bytes
        val target = File(temp.newFolder("target"), "target.bin").apply { writeBytes(wanted) }
        val left = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        val right = TorrentBuilder().path(target).pieceSize(if (empty) 16384 else 32768).generate().entry().bencode()
        val first = bytes.copyOf().apply { fill(0, 32768, size) }
        val partial = if (empty) ByteArray(wanted.size) else if (complementary) bytes.copyOf().apply { fill(0, 0, 32768) } else first.copyOf()
        source.writeBytes(first)
        target.writeBytes(partial)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val owner = TorrentMetainfoReader.inspectV2(left).identity
        val destination = TorrentMetainfoReader.inspectV2(right).identity
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun add(file: File, data: ByteArray): LocalTransferStatus {
                val added = engine.addStoppedChecked(data, file.parentFile,
                    TorrentMetainfoReader.inspectV2(data).identity) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            val seed = add(source, left)
            val stopped = add(target, right)
            val observation = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, stopped)
            val hash = requireNotNull(owner.v2)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(seed.infoHash).outcome)
            val active = if (keepStopped) observation else UnifiedTransferObservations.fromLocal(
                EnvironmentSnapshots.LOCAL, requireNotNull(engine.toggleReviewed(stopped).status))
            assertEquals(listOf(true, true, false, false),
                engine.swarmSearchPieces(owner, seed.nativeReviewToken, seed.savePath))
            assertEquals(if (empty) List(wanted.size / 16384) { false } else listOf(!complementary, complementary),
                engine.swarmSearchPieces(destination, stopped.nativeReviewToken, stopped.savePath))
            if (!complementary) {
                assertNull(LocalSwarmSourceStop.review(engine, active, hash) { true })
                assertFalse(requireNotNull(engine.exactStatus(owner)).stopped)
                assertEquals(keepStopped, requireNotNull(engine.exactStatus(destination)).stopped)
                return
            }
            assertNull(LocalSwarmSourceStop.review(engine, active, hash.take(40)) { true })
            assertNull(LocalSwarmSourceStop.review(engine, active, hash) { false })
            assertNull(LocalSwarmSourceStop.review(engine, active.copy(started = keepStopped), hash) { true })
            val review = requireNotNull(LocalSwarmSourceStop.review(engine, active, hash) { true })
            assertEquals(32768, review.possible)
            for (bad in listOf(review.copy(source = review.source.copy(token = "replacement")),
                review.copy(target = review.target.copy(place = root.path)),
                review.copy(target = review.target.copy(stopped = !keepStopped)),
                review.copy(source = review.source.copy(have = listOf(false))))) {
                assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active, bad) { true })
            }
            assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active, review) { false })
            assertFalse(requireNotNull(engine.exactStatus(owner)).stopped)
            assertEquals(LocalSwarmSourceStop.Result.SAVED, LocalSwarmSourceStop.stop(engine, active, review) { true })
            assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, active, review) { true })
            assertEquals(keepStopped, requireNotNull(engine.exactStatus(destination)).stopped)
            assertArrayEquals(first, source.readBytes())
            assertArrayEquals(partial, target.readBytes())
            val donor = requireNotNull(LocalStoppedSwarmReview.source(engine, hash))
            val checked = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                verify = listOf(donor)) { true }).single()
            assertEquals(32768, checked.bytes)
            assertEquals(if (keepStopped) LocalSwarmHandoff.REFUSED else LocalSwarmHandoff.READY,
                engine.stopForSwarmReview(active, donor, checked) { true })
            val pair = requireNotNull(LocalStoppedSwarmReview.comparisonPair(engine, observation, hash, donor))
            val approved = requireNotNull(LocalStoppedSwarmReview.review(engine, pair.first.single(), pair.second, { true }) {})
            val id = LocalStoppedReconstruction.newId()
            val result = LocalStoppedReconstruction.run(engine, approved, root, id, { false }) {}
            assertEquals(result.message, 32768L, result.recovered)
            assertArrayEquals(wanted, File(LocalStoppedReconstruction.destination(root, id), target.name).readBytes())
            assertArrayEquals(first, source.readBytes())
            assertArrayEquals(partial, target.readBytes())
            assertTrue(engine.list().all { it.stopped && it.payloadDownloadedBytes == 0L })
        }
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun verifyCold(row: LocalTransferStatus, expected: Long) {
                assertTrue(row.stopped)
                val checked = engine.recheckRegistration(row)
                assertEquals(LocalCommandOutcome.VERIFIED, checked.outcome)
                assertEquals(expected, requireNotNull(checked.status).doneBytes)
            }
            verifyCold(requireNotNull(engine.exactStatus(owner)), 32768L)
            verifyCold(requireNotNull(engine.exactStatus(destination)), wanted.size.toLong())
        }
    }

    @Test fun explicitlyChosenCompleteSeedStaysActiveWhileStoppedTargetRecovers() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("merge").canonicalFile
        val bytes = kotlin.random.Random(177).nextBytes(65536)
        val source = File(temp.newFolder("source"), "seed.bin").apply { writeBytes(bytes) }
        val target = File(temp.newFolder("target"), "target.bin").apply { writeBytes(bytes) }
        val left = TorrentBuilder().path(source).pieceSize(16384).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        val right = TorrentBuilder().path(target).pieceSize(32768).generate().entry().bencode()
        val partial = bytes.copyOf().apply { fill(0, 32768) }
        target.writeBytes(partial)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val owner = TorrentMetainfoReader.inspectV2(left).identity
        val destination = TorrentMetainfoReader.inspectV2(right).identity
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            fun add(file: File, data: ByteArray): LocalTransferStatus {
                val added = engine.addStoppedChecked(data, file.parentFile,
                    TorrentMetainfoReader.inspectV2(data).identity) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            val seed = add(source, left)
            val stopped = add(target, right)
            val observation = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, stopped)
            val hash = requireNotNull(owner.v2)
            fun startSeed() {
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(seed.infoHash).outcome)
                val end = System.nanoTime() + 30_000_000_000L
                while (engine.exactStatus(owner)?.state != LocalTransferState.SEEDING) {
                    check(System.nanoTime() < end)
                    Thread.sleep(40)
                }
            }
            fun review(): LocalStoppedSwarmReview.Review {
                val pair = requireNotNull(LocalStoppedSwarmReview.comparisonPair(engine, observation, hash, null))
                val selected = pair.first.single()
                assertTrue(selected.seeding)
                return requireNotNull(LocalStoppedSwarmReview.review(engine, selected, pair.second, { true }) {})
            }
            startSeed()
            assertNull(LocalStoppedSwarmReview.source(engine, hash))
            assertNull(LocalStoppedSwarmReview.comparisonPair(engine, observation, hash.take(40), null))
            val stale = review()
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(seed.infoHash).outcome)
            assertNull(staged(engine, stale, { false }) {})
            startSeed()
            val running = requireNotNull(engine.toggleReviewed(stopped).status)
            assertFalse(running.stopped)
            val active = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, running)
            assertTrue(requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active) { true }).isEmpty())
            val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                sourceHash = hash, includeUnmatched = true) { true }).single()
            assertTrue(hint.source.seeding)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, hint.source, hint) { true })
            fun compare() = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                verify = listOf(hint.source)) { true }).single()
            val first = compare()
            assertEquals(32768, first.bytes)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(seed.infoHash).outcome)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, hint.source, first) { true })
            assertFalse(requireNotNull(engine.exactStatus(destination)).stopped)
            startSeed()
            val fresh = compare()
            assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(active, hint.source, fresh) { true })
            assertFalse(requireNotNull(engine.exactStatus(owner)).stopped)
            assertArrayEquals(partial, target.readBytes())
            val pair = requireNotNull(LocalStoppedSwarmReview.comparisonPair(engine, observation, hash, hint.source))
            val approved = requireNotNull(LocalStoppedSwarmReview.review(engine, pair.first.single(), pair.second, { true }) {})
            val id = LocalStoppedReconstruction.newId()
            val result = LocalStoppedReconstruction.run(engine, approved, root, id, { false }) {}
            assertEquals(result.message, 32768L, result.recovered)
            val live = requireNotNull(engine.exactStatus(owner))
            assertFalse(live.stopped)
            assertEquals(LocalTransferState.SEEDING, live.state)
            assertEquals(seed.nativeReviewToken, live.nativeReviewToken)
            val moved = requireNotNull(engine.exactStatus(destination))
            assertTrue(moved.stopped)
            assertEquals(0L, moved.payloadDownloadedBytes)
            assertArrayEquals(bytes, File(LocalStoppedReconstruction.destination(root, id), target.name).readBytes())
            assertArrayEquals(partial, target.readBytes())
            assertArrayEquals(bytes, source.readBytes())
        }
    }

    @Test fun combinedCheckRejectsStaleOrCorruptSourcesAndKeepsOriginals() = recoverGroup(false)

    @Test fun emptyHybridNeedsBothPartialDonorsAndRetainsTheGroupReceiptCold() = recoverGroup(true)

    @Test fun runningEmptyHybridRefusesMixedChecksThenStopsAndRequiresNewGroupApproval() =
        recoverGroup(true, running = true)

    @Test fun partialGroupKeepsTheGapUnverifiedAcrossInterruptedCheckpointAndColdReview() =
        recoverGroup(false, gap = 16384)

    @Test fun twoMembersOfOneHybridCanStopAndRecoverAnEmptyDestination() =
        recoverGroup(true, running = true, siblings = true)

    @Test fun interruptedPartialSiblingRecoveryKeepsOneOwnerAndTheExactGap() =
        recoverGroup(false, gap = 16384, siblings = true)

    private fun recoverGroup(empty: Boolean, running: Boolean = false, gap: Int = 0, siblings: Boolean = false) {
        DesktopLibtorrent.ensureLoaded()
        val bytes = kotlin.random.Random(88).nextBytes(65536 + gap)
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val engine = LocalTorrentEngine(config)
        val storage = temp.newFolder("private").canonicalFile
        val operation = LocalStoppedReconstruction.newId()
        val destination = LocalStoppedReconstruction.destination(storage, operation)
        val needed = if (empty) bytes.size else 49152
        val staged = bytes.copyOf().apply { fill(0, needed, needed + gap) }
        lateinit var owner: io.github.gamesbyian.chunks.model.TorrentIdentity
        lateinit var donors: List<io.github.gamesbyian.chunks.model.TorrentIdentity>
        engine.use {
            engine.start()
            fun register(name: String, start: Int, end: Int, kind: Int): Pair<LocalTransferStatus, File> {
                val root = temp.newFolder(name)
                val file = File(root, "$name.bin").apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(file).pieceSize(16384).apply {
                    if (kind == 1) flags(TorrentBuilder.V1_ONLY)
                    if (kind == 2) flags(TorrentBuilder.V2_ONLY)
                }.generate().entry().bencode()
                val payload = ByteArray(bytes.size)
                bytes.copyInto(payload, start, start, end)
                file.writeBytes(payload)
                val result = if (kind == 1) engine.addStoppedChecked(definition, root)
                    else engine.addStoppedChecked(definition, root, TorrentMetainfoReader.inspectV2(definition).identity)
                val row = (result as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                return requireNotNull(engine.status(row.infoHash)) to file
            }
            val (left, right) = if (!siblings) {
                fun source(pair: Pair<LocalTransferStatus, File>) =
                    requireNotNull(LocalStoppedSwarmReview.job(pair.first)) to pair.second
                source(register("left", 0, 32768, 1)) to source(register("right", 16384, needed, 2))
            } else {
                val root = temp.newFolder("source")
                val set = File(root, "pair").apply { check(mkdir()) }
                val a = File(set, "left.bin").apply { writeBytes(bytes) }
                val b = File(set, "right.bin").apply { writeBytes(bytes) }
                val definition = TorrentBuilder().path(set).pieceSize(16384).generate().entry().bencode()
                a.writeBytes(bytes.copyOf().apply { fill(0, 32768) })
                b.writeBytes(bytes.copyOf().apply { fill(0, 0, 16384); fill(0, needed) })
                val added = engine.addStoppedChecked(definition, root, TorrentMetainfoReader.inspectV2(definition).identity)
                    as LocalAddResult.AddedStopped
                val row = requireNotNull(engine.recheckRegistration(added.status).status)
                val choices = LocalStoppedSwarmReview.choices(engine, requireNotNull(LocalStoppedSwarmReview.job(row)))
                (choices.single { it.member?.path == "pair/left.bin" } to a) to
                    (choices.single { it.member?.path == "pair/right.bin" } to b)
            }
            val (first, a) = left
            val (second, b) = right
            val (initial, c) = register("target", needed + gap, bytes.size, 3)
            val (_, duplicate) = register("duplicate", 0, 32768, 1)
            val duplicateBytes = duplicate.readBytes()
            val originals = listOf(a, b, c).map { file -> file.readBytes() }
            val target = if (!running) initial else {
                val started = requireNotNull(engine.toggleReviewed(initial).status)
                val active = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, started)
                fun proof() = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                    verify = listOf(first, second)) { true })
                val group = proof()
                assertEquals(2, group.size)
                assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, group.take(1)) { true })
                assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, listOf(group.first(), proof().last())) { true })
                assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, group) { false })
                assertFalse(requireNotNull(engine.status(started.infoHash)).stopped)
                assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(active, group) { true })
                assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, group) { true })
                assertFalse(destination.exists())
                requireNotNull(engine.status(started.infoHash)).also { assertTrue(it.stopped) }
            }
            val expected = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            owner = requireNotNull(target.verifiedV2Identity)
            donors = listOf(first.key.identity, second.key.identity)
            val hints = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected) { true })
            assertEquals(3, hints.size)
            val suggested = hints.filter { it.suggestedGain > 0 }
            assertEquals(2, suggested.size)
            assertEquals(needed.toLong(), suggested.sumOf { it.suggestedGain })
            assertTrue(suggested.any { it.source == second })
            val checked = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, expected,
                verify = suggested.map { it.source }) { true })
            assertEquals(needed.toLong(), checked.sumOf { it.additional })
            assertArrayEquals(duplicateBytes, duplicate.readBytes())
            fun checkGroup(vararg sources: LocalStoppedSwarmReview.Job) =
                LocalStoppedSwarmReview.metadataSuggestions(engine, expected, verify = sources.toList()) { true }
            assertNull(checkGroup(first, first))
            assertNull(checkGroup(first, second.copy(token = "old")))
            val partial = requireNotNull(checkGroup(first)).single().coverage
            assertEquals((needed + gap).toLong(), partial.missing)
            assertEquals(listOf(2..((needed + gap) / 16384 - 1)), partial.gaps)
            val combined = requireNotNull(checkGroup(first, second))
            assertEquals(needed.toLong(), combined.first().coverage.matched)
            assertEquals(if (gap == 0) emptyList<IntRange>() else listOf(3..3), combined.first().coverage.gaps)
            assertEquals(listOf(32768L, needed - 16384L).sorted(), combined.map { it.bytes }.sorted())
            assertEquals(needed.toLong(), combined.sumOf { it.additional })
            listOf(a, b, c).forEachIndexed { i, file -> assertArrayEquals(originals[i], file.readBytes()) }
            val job = requireNotNull(LocalStoppedSwarmReview.job(target))
            fun review(vararg selected: LocalStoppedSwarmReview.Job) =
                LocalStoppedSwarmReview.reviewSources(engine, selected.toList(), job, { true }) {}
            assertNull(review(first, first))
            assertNull(review(first, second.copy(token = "stale")))
            if (empty) assertFalse(requireNotNull(review(first)).recoverable)
            val approved = requireNotNull(review(first, second))
            assertEquals(gap == 0, approved.completeTarget)
            assertEquals(gap.toLong(), approved.remaining)
            assertEquals(needed.toLong(), approved.evidence.compatible)
            assertArrayEquals(staged, staged(engine, approved, { false }) {})
            b.writeBytes(ByteArray(bytes.size))
            assertNull(checkGroup(first, second))
            assertArrayEquals(originals.last(), c.readBytes())
            assertEquals(0L, LocalStoppedReconstruction.run(engine, approved, storage, operation, { false }) {}.recovered)
            assertFalse(destination.exists())
            assertEquals(target.savePath, engine.status(target.infoHash)?.savePath)
            b.writeBytes(originals[1])
            val fresh = requireNotNull(review(first, second))
            val result = LocalStoppedReconstruction.run(engine, fresh, storage, operation, { false }) {}
            assertEquals(result.message, needed.toLong(), result.recovered)
            assertEquals(0L, LocalStoppedReconstruction.run(engine, fresh, storage, operation, { false }) {}.recovered)
            assertTrue(engine.list().all { row -> row.stopped })
            listOf(a, b, c).forEachIndexed { i, file -> assertArrayEquals(originals[i], file.readBytes()) }
            assertArrayEquals(duplicateBytes, duplicate.readBytes())
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val row = requireNotNull(cold.exactStatus(owner))
            assertTrue(row.stopped)
            assertEquals(destination.path, row.savePath)
            assertEquals((bytes.size - gap).toLong(), cold.recheckRegistration(row).status?.doneBytes)
            assertArrayEquals(staged, File(destination, "target.bin").readBytes())
            val history = LocalStoppedReconstruction.history(storage, cold, owner, row.nativeReviewToken).single()
            donors.forEach { donor -> assertTrue(history.contains(donor.v2 ?: requireNotNull(donor.v1))) }
            assertTrue(history.contains("$needed recovered bytes"))
            if (gap > 0) {
                assertFalse(requireNotNull(cold.hasVerifiedPiece(row.infoHash, 3)))
                val log = File(storage, "stopped-merge-receipts/$operation.log")
                assertTrue(log.readText().startsWith(if (siblings) "R2 " else "G2 "))
                log.writeText(log.readText().removeSuffix("VERIFIED\n"))
                var proposal: LocalStoppedReconstruction.Interrupted? = null
                LocalStoppedReconstruction.history(storage, cold, owner, row.nativeReviewToken) { proposal = it }
                val checkpoint = requireNotNull(proposal)
                assertTrue(LocalStoppedReconstruction.checkpoint(storage, cold, checkpoint) { false })
                assertFalse(LocalStoppedReconstruction.checkpoint(storage, cold, checkpoint) { false })
                assertFalse(requireNotNull(cold.hasVerifiedPiece(row.infoHash, 3)))
                assertArrayEquals(staged, File(destination, "target.bin").readBytes())
            }
        }
    }

    @Test fun explicitRunningSeedCanCombineTwoFilesWhileOnlyTheEmptyDestinationStops() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("seed")
        val folder = File(source, "pair").apply { check(mkdir()) }
        val target = temp.newFolder("target")
        val privateRoot = temp.newFolder("private").canonicalFile
        val bytes = kotlin.random.Random(917).nextBytes(65536)
        val left = File(folder, "left.bin").apply { writeBytes(bytes.copyOf(32768)) }
        val right = File(folder, "right.bin").apply { writeBytes(bytes.copyOfRange(32768, bytes.size)) }
        val file = File(target, "whole.bin").apply { writeBytes(bytes) }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384).generate().entry().bencode()
        val pair = definition(folder)
        val whole = definition(file)
        file.writeBytes(ByteArray(bytes.size))
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val identity = TorrentMetainfoReader.inspectV2(whole).identity
        val seed = TorrentMetainfoReader.inspectV2(pair).identity
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val donor = engine.addStoppedChecked(pair, source, seed) as LocalAddResult.AddedStopped
            val receiver = engine.addStoppedChecked(whole, target, identity) as LocalAddResult.AddedStopped
            fun startSeed() {
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(donor.status.infoHash).outcome)
                val deadline = System.nanoTime() + 30_000_000_000L
                while (engine.exactStatus(seed)?.state != LocalTransferState.SEEDING || engine.exactStatus(seed)?.stopped != false) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(40)
                }
            }
            startSeed()
            val initial = requireNotNull(engine.recheckRegistration(receiver.status).status)
            val running = requireNotNull(engine.toggleReviewed(initial).status)
            val active = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, running)
            assertTrue(requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active) { true }).isEmpty())
            val jobs = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                sourceHash = requireNotNull(seed.v2)) { true }).map { it.source }
            assertEquals(2, jobs.size)
            assertTrue(jobs.all { it.seeding })
            fun checkBoth() = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, active,
                verify = jobs) { true })
            val stale = checkBoth()
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(donor.status.infoHash).outcome)
            assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(active, stale) { true })
            assertFalse(requireNotNull(engine.exactStatus(identity)).stopped)
            startSeed()
            assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(active, checkBoth()) { true })
            val stopped = requireNotNull(LocalStoppedSwarmReview.job(requireNotNull(engine.exactStatus(identity))))
            fun review() = requireNotNull(LocalStoppedSwarmReview.reviewSources(engine, jobs, stopped, { true }) {})
            val previous = review()
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(donor.status.infoHash).outcome)
            assertNull(staged(engine, previous, { false }) {})
            startSeed()
            val approved = review()
            assertTrue(approved.completeTarget)
            val result = LocalStoppedReconstruction.run(engine, approved, privateRoot,
                LocalStoppedReconstruction.newId(), { false }) {}
            assertEquals(result.message, bytes.size.toLong(), result.recovered)
            assertFalse(requireNotNull(engine.exactStatus(seed)).stopped)
            assertArrayEquals(bytes, left.readBytes() + right.readBytes())
            assertArrayEquals(ByteArray(bytes.size), file.readBytes())
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val row = requireNotNull(cold.exactStatus(identity))
            assertTrue(row.stopped)
            assertEquals(bytes.size.toLong(), cold.recheckRegistration(row).status?.doneBytes)
            assertArrayEquals(bytes, File(row.savePath, file.name).readBytes())
        }
    }

    @Test fun paddedV1DonorAuthenticatesTheTailButCopiesOnlyPhysicalBytes() {
        DesktopLibtorrent.ensureLoaded()
        val original = kotlin.random.Random(67).nextBytes(24576)
        val other = kotlin.random.Random(68).nextBytes(16384)
        val source = temp.newFolder("donor")
        val folder = File(source, "set").apply { check(mkdir()) }
        val first = File(folder, "a.bin").apply { writeBytes(original) }
        val second = File(folder, "b.bin").apply { writeBytes(other) }
        val destination = temp.newFolder("destination")
        val file = File(destination, "whole.bin").apply { writeBytes(original) }
        val targetBytes = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val incomplete = original.copyOf().apply { fill(0, 16384) }
        file.writeBytes(incomplete)
        val digest = java.security.MessageDigest.getInstance("SHA-1")
        fun padded(gap: Int = 8192, nonzero: Boolean = false): ByteArray {
            val stream = original + ByteArray(gap) { if (nonzero) 1 else 0 } + other
            val hashes = java.io.ByteArrayOutputStream()
            for (start in stream.indices step 16384)
                hashes.write(digest.digest(stream.copyOfRange(start, minOf(start + 16384, stream.size))))
            return ("d4:infod5:filesld6:lengthi24576e4:pathl5:a.binee" +
                "d4:attr1:p6:lengthi${gap}e4:pathl4:.pad${gap.toString().length}:${gap}ee" +
                "d6:lengthi16384e4:pathl5:b.bineee4:name3:set12:piece lengthi16384e6:pieces${hashes.size()}:")
                .toByteArray() + hashes.toByteArray() + "ee".toByteArray()
        }
        val definition = padded()
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = temp.newFolder("state"))
        val targetId = TorrentMetainfoReader.reviewForAdd(targetBytes).identity
        LocalTorrentEngine(config).use { engine ->
            engine.start()
            val seed = engine.addStoppedChecked(definition, source) as LocalAddResult.AddedStopped
            val hash = seed.status.infoHash
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (engine.status(hash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline)
                Thread.sleep(40)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
            val files = requireNotNull(engine.files(hash))
            assertEquals(listOf(0, 2), files.map { it.index })
            fun plans(bytes: ByteArray, rows: List<LocalTransferFile> = files) =
                StoppedPieceComparison.donors(bytes, TorrentMetainfoReader.reviewForAdd(bytes).identity, rows)
            val plans = requireNotNull(plans(definition))
            assertEquals(2, plans.getValue(files.last()).firstNativePiece)
            val tail = plans.getValue(files.first())
            assertNull(tail.v1MemberKey())
            assertTrue(tail.verifiesWholeFile(PieceBytes.Memory(original)) { false })
            assertFalse(tail.verifiesWholeFile(PieceBytes.Memory(incomplete)) { false })
            assertNull(plans(padded(8191)))
            assertNull(plans(definition, listOf(files.first(), files.last().copy(index = 1))))
            assertFalse(requireNotNull(plans(padded(nonzero = true))).getValue(files.first())
                .verifiesWholeFile(PieceBytes.Memory(original)) { false })
            val added = engine.addStoppedChecked(targetBytes, destination) as LocalAddResult.AddedStopped
            val target = requireNotNull(engine.recheckRegistration(added.status).status)
            val donor = requireNotNull(LocalStoppedSwarmReview.source(engine, hash))
            val selected = LocalStoppedSwarmReview.choices(engine, donor).single { it.member?.index == 0 }
            val job = requireNotNull(LocalStoppedSwarmReview.job(target))
            val review = requireNotNull(LocalStoppedSwarmReview.review(engine, selected, job, { true }) {})
            assertEquals(8192, review.evidence.compatible)
            val result = LocalStoppedReconstruction.run(engine, review, temp.newFolder("storage").canonicalFile,
                LocalStoppedReconstruction.newId(), { false }) {}
            assertEquals(result.message, 8192L, result.recovered)
            assertArrayEquals(original, first.readBytes())
            assertArrayEquals(other, second.readBytes())
            assertArrayEquals(incomplete, file.readBytes())
            assertFalse(File(folder, ".pad/8192").exists())
        }
        LocalTorrentEngine(config).use { cold ->
            cold.start()
            val row = requireNotNull(cold.exactStatus(targetId.legacyLocator()))
            assertTrue(row.stopped)
            assertEquals(original.size.toLong(), cold.recheckRegistration(row).status?.doneBytes)
            assertArrayEquals(original, File(row.savePath, file.name).readBytes())
        }
    }

    @Test fun stoppedHybridRecoversOneMemberWithoutChangingOriginalOrSiblings() = memberRecovery(true)
    @Test fun stoppedV1RecoversOneMemberWithoutChangingOriginalOrSiblings() = memberRecovery(false)

    @Test fun stoppedPureV2RecoversOneMemberAndSeedsAfterColdReopen() {
        DesktopLibtorrent.ensureLoaded()
        StoppedMemberFixture.run(temp, 2)
    }

    @Test fun recoverAbsentV1MemberFromRunningSeed() = missingMember(1)
    @Test fun recoverAbsentPureV2MemberFromRunningSeed() = missingMember(2)
    @Test fun recoverAbsentHybridMemberFromRunningSeed() = missingMember(3)

    private fun missingMember(family: Int) {
        DesktopLibtorrent.ensureLoaded()
        StoppedMemberFixture.run(temp, family, activeSeed = true, missing = true)
    }

    private fun memberRecovery(hybrid: Boolean) {
        DesktopLibtorrent.ensureLoaded()
        StoppedMemberFixture.run(temp, if (hybrid) 3 else 1)
    }

    @Test fun smallMemberOfLargeSourceCanReconstructWithoutReadingItsSibling() {
        DesktopLibtorrent.ensureLoaded()
        val source = temp.newFolder("seed")
        val folder = File(source, "set").apply { check(mkdir()) }
        val targetRoot = temp.newFolder("partial")
        val bytes = kotlin.random.Random(43).nextBytes(StoppedPieceComparison.LIMIT + 16384)
        File(folder, "a.bin").writeBytes(bytes.copyOf(32768))
        File(folder, "b.bin").writeBytes(ByteArray(StoppedPieceComparison.LIMIT + 16384))
        val file = File(targetRoot, "wanted.bin").apply { writeBytes(bytes.copyOf(32768)) }
        fun definition(path: File) = TorrentBuilder().path(path).pieceSize(16384)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val donor = v1FolderDefinition(folder, 16384)
        val receiver = definition(file)
        val partial = bytes.copyOf(32768).apply { fill(0, 0, 16384) }
        file.writeBytes(partial)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("state"))).use { engine ->
            engine.start()
            fun register(torrent: ByteArray, root: File): LocalTransferStatus {
                val added = engine.addStoppedChecked(torrent, root) as LocalAddResult.AddedStopped
                return requireNotNull(engine.recheckRegistration(added.status).status)
            }
            // A stopped check does not discharge a checked Add's first Start survey.
            val initial = register(donor, source)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(initial).outcome)
            val deadline = System.nanoTime() + 30_000_000_000L
            while (engine.status(initial.infoHash)?.state != LocalTransferState.SEEDING) {
                check(System.nanoTime() < deadline) { "Waiting for the checked source seed" }
                Thread.sleep(40)
            }
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(initial.infoHash).outcome)
            val seed = requireNotNull(engine.status(initial.infoHash))
            val target = register(receiver, targetRoot)
            val observation = UnifiedTransferObservations.fromLocal(EnvironmentSnapshots.LOCAL, target)
            val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observation) { true }).single()
            assertEquals("set/a.bin", hint.source.member?.path)
            assertEquals(16384, hint.additional)
            assertTrue(hint.source.matches(seed))
            // No suggestion while an earlier command still waits for a fresh list.
            val fence = LocalScreenObservationRevision()
            assertTrue(fence.beginMutation())
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observation, fence = fence) { true })
            fence.settledMutation()
            assertNull(LocalStoppedSwarmReview.metadataSuggestions(engine, observation, fence = fence) { true })
            assertTrue(fence.acceptObservation(fence.snapshot(), emptyList<Any>()))
            assertEquals(hint.source, LocalStoppedSwarmReview.metadataSuggestions(engine, observation, fence = fence) { true }?.single()?.source)
            fun pair(expected: LocalStoppedSwarmReview.Job, place: String = target.savePath) =
                LocalStoppedSwarmReview.comparisonPair(engine, observation.copy(reportedSaveFolder = place),
                    hint.source.key.storedIdentity(), expected)
            // The large sibling is selectable too; only the chosen member is ever read.
            val offered = requireNotNull(pair(hint.source)).first
            assertEquals(listOf("set/a.bin", "set/b.bin"), offered.map { it.member?.path })
            assertEquals(hint.source, offered.first())
            assertNull(pair(hint.source.copy(token = "stale")))
            assertNull(pair(hint.source, source.path))
            assertNull(pair(hint.source.copy(member = requireNotNull(hint.source.member).copy(path = "set/c.bin"))))
            val sourceJob = requireNotNull(LocalStoppedSwarmReview.source(engine, seed.infoHash))
            assertEquals(offered, LocalStoppedSwarmReview.choices(engine, sourceJob))
            val job = requireNotNull(LocalStoppedSwarmReview.job(target))
            assertEquals(hint.source, requireNotNull(LocalStoppedSwarmReview.suggestions(engine, job) { true }).single().source)
            val approval = requireNotNull(LocalStoppedSwarmReview.review(engine, hint.source, job, { true }) {})
            assertTrue(approval.completeTarget)
            var progress = 0L
            val staged = staged(engine, approval, { false }) { progress = it }
            assertArrayEquals(bytes.copyOf(32768), staged)
            assertEquals(4L * 32768, progress)
            assertNull(staged(engine, approval, { true }) {})
            val moved = File(folder, "picked.bin")
            java.nio.file.Files.move(File(folder, "a.bin").toPath(), moved.toPath())
            val index = requireNotNull(hint.source.member).index
            val result = engine.relinkFiles(seed.infoHash, seed.nativeReviewToken, seed.savePath,
                mapOf(index to "set/picked.bin"), mapOf(index to requireNotNull(LocalBackingIdentity.of(moved.toPath()))))
            assertTrue("$result", result is LocalFileRelink.Relinked && result.verified)
            assertNull(pair(hint.source))
            assertNull(staged(engine, approval, { false }) {})
            val selected = requireNotNull(LocalStoppedSwarmReview.suggestions(engine, job) { true }).single().source
            assertEquals("set/picked.bin", selected.member?.path)
            assertNotNull(pair(selected))
            val current = requireNotNull(LocalStoppedSwarmReview.review(engine, selected, job, { true }) {})
            assertArrayEquals(staged, staged(engine, current, { false }) {})
            java.nio.file.Files.move(moved.toPath(), File(folder, "other.bin").toPath())
            moved.writeBytes(bytes.copyOf(32768))
            assertNull(staged(engine, current, { false }) {})
            assertTrue(engine.list().all { it.stopped })
            assertArrayEquals(partial, file.readBytes())
        }
    }
}
