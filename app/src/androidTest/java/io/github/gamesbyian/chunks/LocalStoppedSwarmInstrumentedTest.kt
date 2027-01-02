package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import io.github.gamesbyian.chunks.engine.LocalTransferStatus
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalStoppedSwarmInstrumentedTest {
    // These native engines are isolated from the app and its screen observation pump.
    // Never consume or release the running app's outstanding command readback.
    private val fence = LocalScreenObservationRevision()

    /** A started job can read as queued or checking for a moment. A review needs it settled, as the screen shows it. */
    private fun awaitDownloading(engine: LocalTorrentEngine, locator: String): LocalTransferStatus {
        val deadline = System.nanoTime() + 30_000_000_000L
        while (true) {
            val row = requireNotNull(engine.status(locator))
            if (row.state == LocalTransferState.DOWNLOADING && !row.waitingForSlot) return row
            check(System.nanoTime() < deadline) { "${row.state} waiting=${row.waitingForSlot}" }
            Thread.sleep(40)
        }
    }

    private fun readBackPair(
        engine: LocalTorrentEngine, source: LocalStoppedSwarmReview.Job, target: LocalStoppedSwarmReview.Job
    ) {
        assertTrue(fence.blocksMutations())
        assertNull(LocalStoppedSwarmReview.review(engine, source, target, { true }, fence) { fail() })
        fence.settledMutation()
        assertTrue(fence.blocksMutations())
        assertNull(LocalStoppedSwarmReview.review(engine, source, target, { true }, fence) { fail() })
        val revision = fence.snapshot()
        val inventory = requireNotNull(engine.completeIdentityInventory())
        assertEquals(2, inventory.size)
        assertEquals(setOf(source.key.identity.legacyLocator(), target.key.identity.legacyLocator()), inventory.toSet())
        assertTrue(fence.acceptObservation(revision, inventory))
        assertFalse(fence.blocksMutations())
    }

    /** Only the manual emulator runner sets the disposable process and family arguments. */
    @Test fun activeV1Death() = activeNativePieceDeath(1)
    @Test fun activeV2Death() = activeNativePieceDeath(2)
    @Test fun activeHybridDeath() = activeNativePieceDeath(3)

    private fun activeNativePieceDeath(family: Int) {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("chunksActivePhase")
        org.junit.Assume.assumeTrue(phase == "dispatch" || phase == "recover")
        val nonce = requireNotNull(args.getString("chunksActiveRun"))
        require(nonce.matches(Regex("[0-9a-f-]{36}")))
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(parent, "active-$nonce-$family")
        val witness = File(root, "dispatched")
        val pid = android.os.Process.myPid()
        if (phase == "dispatch") {
            check(root.mkdir())
            io.github.gamesbyian.chunks.engine.ActivePiecePauseFixture.exercise(root, family) {
                witness.writeText(pid.toString())
                android.os.Process.killProcess(pid)
                error("Expected process termination")
            }
            fail("No active dispatch")
        } else {
            assertNotEquals(pid, witness.readText().toInt())
            io.github.gamesbyian.chunks.engine.ActivePiecePauseFixture.exercise(root, family, recovering = true)
            check(root.deleteRecursively())
        }
    }

    /** Diagnostic only: the exact-case workflow asks for many plain transfers to find a rare stall. */
    @Test fun repeatedPlainTransfersFinishInTime() {
        val rounds = InstrumentationRegistry.getArguments().getString("chunksSwarmRounds")?.toIntOrNull() ?: 0
        org.junit.Assume.assumeTrue(rounds in 1..200)
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        repeat(rounds) {
            val root = Files.createTempDirectory(parent.toPath(), "transfer").toFile().canonicalFile
            try { io.github.gamesbyian.chunks.engine.PeerTransferWitness.round(root, 10_000) } finally { root.deleteRecursively() }
        }
    }

    @Test fun activeNativePeerContention() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val temp = org.junit.rules.TemporaryFolder.builder().parentFolder(parent).assureDeletion().build()
        temp.create()
        try {
            for (family in 1..3) io.github.gamesbyian.chunks.engine.ActivePiecePauseFixture.exercise(
                temp.newFolder(), family, contention = true)
        } finally { temp.delete() }
    }

    @Test fun activeNativePiecePause() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val temp = org.junit.rules.TemporaryFolder.builder().parentFolder(parent).assureDeletion().build()
        temp.create()
        try { io.github.gamesbyian.chunks.engine.ActivePiecePauseFixture.run(temp) }
        finally { temp.delete() }
    }

    @Test fun isolatedPausedPieceSurvivesColdRecheckAndSeedsToIndependentLoopbackPeer() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val temp = org.junit.rules.TemporaryFolder.builder().parentFolder(parent).assureDeletion().build()
        temp.create()
        try {
            io.github.gamesbyian.chunks.engine.StoppedPieceImportFixture.run(temp)
        } finally {
            temp.delete()
        }
    }

    @Test fun independentCompleteCopySurvivesColdRestartAndSeedsWithoutChangingEitherIncompleteOriginal() =
        reconstruct(v2 = false, hybrid = false)

    @Test fun pureV2SourceRequiresAllDigestBytesBeforeReconstructingStoppedV1() =
        reconstruct(v2 = true, hybrid = false)

    @Test fun hybridSourceUsesBothDigestsAndSurvivesColdReconstruction() =
        reconstruct(v2 = true, hybrid = true)

    @Test fun pureV2DestinationRetainsFullReceiptAndSeedsAfterColdRestart() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true)

    @Test fun hybridDestinationVerifiesBothSetsOfPiecesAndSeedsAfterColdRestart() =
        reconstruct(v2 = true, hybrid = true, targetV2 = true)

    @Test fun partialHybridRecoveryRetainsOnlyProvenRangesAcrossRestart() =
        reconstruct(v2 = true, hybrid = true, targetV2 = true, partial = true)

    @Test fun partialV1RecoveryFromPureV2DoesNotClaimTheMissingMiddlePiece() =
        reconstruct(v2 = true, hybrid = false, partial = true)

    @Test fun shorterPureSourceCannotDonateAcrossItsEndToAHybridDestination() =
        reconstruct(true, false, targetV2 = true, partial = true, sourceLength = 49_152, hybridTarget = true)

    @Test fun longerSourceReconstructsOnlyTargetBytesAndSeedsAfterRestart() =
        reconstruct(false, false, targetV2 = true, sourceLength = 81_920)

    @Test fun paddedPureV2MemberDonatesToStoppedV1() = memberDonor(false)
    @Test fun paddedHybridMemberDonatesToStoppedV1() = memberDonor(true)

    @Test fun stoppedPureV2SeedDonatesOneCompleteMemberAfterPadding() = memberDonor(false, complete = true)
    @Test fun stoppedHybridSeedDonatesOneCompleteMemberAfterPadding() = memberDonor(true, complete = true)

    @Test fun liveHybridSeedDonatesOneMemberWithoutStoppingItsSiblings() =
        memberDonor(true, complete = true, live = true)
    @Test fun livePureV2SeedDonatesOneMemberWithoutStoppingItsSiblings() =
        memberDonor(false, complete = true, live = true)

    @Test fun runningHybridMemberRequiresTwoSeparateStops() = memberDonor(true, live = true)
    @Test fun runningAlignedV1MemberRequiresTwoSeparateStops() = memberDonor(false, v1 = true, live = true)

    @Test fun alignedV1MemberDonatesOnlyItsOwnPieces() = memberDonor(false, v1 = true)
    @Test fun sharedV1BoundaryDisqualifiesBothMembers() = memberDonor(false, v1 = true, shared = true)

    // The native v1 builder may enumerate b.bin first. Fix the declared order
    // independently so both the nonzero piece offset and shared edge are real.
    private fun orderedV1(first: ByteArray, second: ByteArray): ByteArray {
        val bytes = first + second
        val hashes = java.io.ByteArrayOutputStream()
        val digest = java.security.MessageDigest.getInstance("SHA-1")
        for (start in bytes.indices step 16_384) {
            digest.update(bytes, start, minOf(16_384, bytes.size - start))
            hashes.write(digest.digest())
        }
        return ("d4:infod5:filesld6:lengthi${first.size}e4:pathl5:a.bineed6:lengthi${second.size}e" +
            "4:pathl5:b.bineee4:name3:set12:piece lengthi16384e6:pieces${hashes.size()}:").toByteArray() +
            hashes.toByteArray() + "ee".toByteArray()
    }

    @Test fun runningHybridUsesRenamedMemberWhileSiblingIsMissing() =
        memberDonor(true, live = true, mapped = true)

    @Test fun runningLargeV1CheckpointsEveryPieceBeforeMemberRecovery() =
        memberDonor(false, v1 = true, live = true, large = true)

    @Test fun liveLargeHybridSharesOnlySelectedMember() =
        memberDonor(true, complete = true, live = true, large = true)

    private fun memberDonor(hybrid: Boolean, complete: Boolean = false, v1: Boolean = false, shared: Boolean = false, live: Boolean = false,
                            mapped: Boolean = false, large: Boolean = false) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "member").toFile().canonicalFile
        try {
            val left = File(root, "left").apply { check(mkdir()) }
            val right = File(root, "right").apply { check(mkdir()) }
            val set = File(left, "set").apply { check(mkdir()) }
            val bytes = kotlin.random.Random(344).nextBytes(65_536)
            val unrelated = if (large) kotlin.random.Random(42).nextBytes(513 * 16_384)
                else if (v1 && !shared) kotlin.random.Random(42).nextBytes(16_384) else "unrelated".toByteArray()
            val sibling = File(set, "a.bin").apply { writeBytes(unrelated) }
            val original = File(set, "b.bin").apply { writeBytes(bytes) }
            val source = if (mapped) File(set, "renamed.bin") else original
            val memberPath = "set/" + source.name
            val target = File(right, "copy.bin").apply { writeBytes(bytes) }
            val donor = if (v1) orderedV1(unrelated, bytes) else TorrentBuilder().path(set).pieceSize(16_384)
                .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }
                .generate().entry().bencode()
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(donor).identity
            val receiver = TorrentBuilder().path(target).pieceSize(if (live && !complete) 16_384 else 32_768)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val first = bytes.copyOf().apply { if (!complete && !mapped) fill(0, 32_768, size) }
            val last = bytes.copyOf().apply { fill(0, 0, 32_768) }
            original.writeBytes(first)
            val siblingBytes = if (mapped) ByteArray(unrelated.size) else unrelated
            sibling.writeBytes(siblingBytes)
            target.writeBytes(last)
            val storage = File(root, "private").apply { check(mkdir()) }
            val id = LocalStoppedReconstruction.newId()
            val destination = LocalStoppedReconstruction.destination(storage, id)
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", stateDirectory = File(root, "state"),
                fileRenameRoots = { listOf(root) })
            val key = LocalTorrentEngine(config).use { engine ->
                engine.start()
                fun register(result: LocalAddResult): LocalStoppedSwarmReview.Job {
                    val row = (result as LocalAddResult.AddedStopped).status
                    val read = engine.recheckRegistration(row)
                    assertEquals(LocalCommandOutcome.VERIFIED, read.outcome)
                    val current = requireNotNull(read.status)
                    if (large && current.infoHash == identity.legacyLocator()) {
                        // Past the former 8 MiB limit an unfinished job is still a source; a complete one never is here.
                        assertEquals(complete, LocalStoppedSwarmReview.job(current) == null)
                        return requireNotNull(LocalStoppedSwarmReview.source(engine, identity.v2 ?: current.infoHash))
                    }
                    if (complete && current.verifiedV2Identity == identity) {
                        assertNull(LocalStoppedSwarmReview.job(current))
                        return requireNotNull(LocalStoppedSwarmReview.source(engine, requireNotNull(identity.v2)))
                    }
                    return requireNotNull(LocalStoppedSwarmReview.job(current))
                }
                assertTrue(fence.beginMutation())
                var a = register(if (v1) engine.addStoppedChecked(donor, left) else engine.addStoppedChecked(donor, left, identity))
                val b = register(engine.addStoppedChecked(receiver, right))
                readBackPair(engine, a, b)
                if (live) {
                    val key = a.key.identity.legacyLocator()
                    val locator = b.key.identity.legacyLocator()
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
                    if (mapped) {
                        assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(key).outcome)
                        val selected = requireNotNull(engine.files(key)).single { it.path == "set/b.bin" }
                        val review = requireNotNull(io.github.gamesbyian.chunks.engine.LocalRenameSource.capture(requireNotNull(selected.registration), selected))
                        val renamed = engine.renameFile(review, source.name)
                        assertTrue("$renamed", renamed is io.github.gamesbyian.chunks.engine.LocalFileRelink.Relinked && renamed.verified)
                        original.writeText("unrelated occupant")
                        a = requireNotNull(LocalStoppedSwarmReview.job(requireNotNull(engine.status(key))))
                        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
                    }
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (engine.status(key)?.state != (if (complete) LocalTransferState.SEEDING else LocalTransferState.DOWNLOADING)) {
                        check(System.nanoTime() < deadline)
                        Thread.sleep(40)
                    }
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(requireNotNull(engine.status(locator))).outcome)
                    val started = awaitDownloading(engine, locator)
                    val running = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                        b.key.environment, started)
                    assertTrue(requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence) { true })
                        .none { it.source.key == a.key })
                    if (!complete) {
                        val offer = requireNotNull(LocalSwarmSourceStop.review(engine, running, a.key.storedIdentity()) { true })
                        assertEquals(listOf(memberPath), offer.memberPaths)
                        if (large) assertEquals(517, offer.source.have.size)
                        assertEquals(32_768, offer.possible)
                        assertTrue(fence.beginMutation())
                        assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(
                            engine, running, offer.copy(memberPaths = listOf("set/a.bin"))) { true })
                        assertFalse(requireNotNull(engine.status(key)).stopped)
                        assertEquals(LocalSwarmSourceStop.Result.SAVED, LocalSwarmSourceStop.stop(engine, running, offer) { true })
                        assertFalse(requireNotNull(engine.status(locator)).stopped)
                        assertEquals(LocalSwarmSourceStop.Result.REFUSED, LocalSwarmSourceStop.stop(engine, running, offer) { true })
                        readBackPair(engine, a, b)
                    }
                    val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence,
                        sourceHash = a.key.storedIdentity(), includeUnmatched = true) { true })
                        .single { it.source.member?.path == memberPath }
                    val member = hint.source
                    assertEquals(complete, member.seeding)
                    assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, member, hint) { true })
                    val checked = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence,
                        verify = listOf(member)) { true }).single()
                    assertEquals(32_768, checked.bytes)
                    assertTrue(fence.beginMutation())
                    assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running,
                        member.copy(member = null), checked) { true })
                    assertFalse(requireNotNull(engine.status(locator)).stopped)
                    assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(running, member, checked) { true })
                    assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, member, checked) { true })
                    a = member.copy(member = null)
                    readBackPair(engine, a, b)
                }
                assertEquals(complete, a.complete)
                val options = LocalStoppedSwarmReview.choices(engine, a)
                if (shared) {
                    assertTrue(options.isEmpty())
                    val files = requireNotNull(engine.readVerifiedFileInventory(a.key.infoHash, 2)).files
                    files.forEach { assertNull(StoppedPieceComparison.donor(donor, identity, files, it)) }
                    assertArrayEquals(last, target.readBytes())
                    assertFalse(destination.exists())
                    return
                }
                val selected = options.single { it.member?.path == memberPath }
                assertEquals(!mapped, options.any { it.member?.path == "set/a.bin" })
                if (complete && !live) {
                    assertNull(LocalStoppedSwarmReview.review(engine, b, selected, { true }, fence) {})
                    source.writeBytes(bytes.copyOf().apply { this[lastIndex]++ })
                    assertNull(LocalStoppedSwarmReview.review(engine, selected, b, { true }, fence) {})
                    source.writeBytes(bytes)
                }
                val file = requireNotNull(selected.member)
                assertEquals(memberPath, file.path)
                assertNull(LocalStoppedSwarmReview.review(engine, a, b, { true }, fence) {})
                val wrong = selected.copy(member = file.copy(index = 0))
                assertNull(LocalStoppedSwarmReview.review(engine, wrong, b, { true }, fence) {})
                val review = requireNotNull(LocalStoppedSwarmReview.review(engine, selected, b, { true }, fence) {})
                assertEquals(if (large) 513 else 1, review.a.plan.firstNativePiece)
                assertEquals(listOf(true, true, complete || mapped, complete || mapped), review.a.have)
                assertTrue(review.completeTarget)
                assertTrue(fence.beginMutation())
                val result = LocalStoppedReconstruction.run(engine, review, storage, id, { false }) {}
                assertEquals(result.message, 32_768L, result.recovered)
                if (live && complete) {
                    val hash = a.key.identity.legacyLocator()
                    val running = requireNotNull(engine.status(hash))
                    assertTrue(selected.matches(running))
                    assertFalse(running.stopped)
                    assertEquals(0L, running.payloadDownloadedBytes)
                    assertArrayEquals(siblingBytes, sibling.readBytes())
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(hash).outcome)
                    assertTrue(engine.saveResumeDataFor(hash))
                }
                assertTrue(engine.list().all { it.stopped })
                b.key.identity.legacyLocator()
            }
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val row = requireNotNull(cold.status(key))
                assertTrue(row.stopped)
                assertEquals(destination.path, row.savePath)
                assertEquals(1_000_000, row.progressPpm)
                assertTrue(requireNotNull(if (v1) cold.exactStatus(identity.legacyLocator()) else cold.exactStatus(identity)).stopped)
                assertArrayEquals(bytes, File(destination, target.name).readBytes())
                assertArrayEquals(first, source.readBytes())
                if (mapped) assertEquals("unrelated occupant", original.readText())
                assertArrayEquals(last, target.readBytes())
                assertArrayEquals(siblingBytes, sibling.readBytes())
            }
        } finally { assertTrue(root.deleteRecursively()) }
    }

    @Test fun stoppedV1SeedRepairsPureV2AndColdDestinationSeedsToAnotherPeer() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true, fullSource = true)

    @Test fun completeV1SourceRebuildsAnEntireStoppedHybridWithNoVerifiedPieces() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true, hybridTarget = true,
            fullSource = true, noTargetPieces = true)

    @Test fun reorderedV1DonorRepairsStoppedHybridAndColdDestinationSeeds() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true, hybridTarget = true,
            fullSource = true, reordered = true)

    @Test fun reorderedV1DonorRepairsBothMissingV1PiecesAndColdDestinationSeeds() =
        reconstruct(v2 = false, hybrid = false, fullSource = true, noTargetPieces = true, reordered = true)

    @Test fun runningHybridStopsBeforeReconstructionAndSeedsAfterRestart() =
        reconstruct(v2 = true, hybrid = false, targetV2 = true, hybridTarget = true, active = true)

    @Test fun bothPartialDownloadsStopSeparatelyAndColdHybridServesAllBytes() =
        reconstruct(v2 = true, hybrid = false, targetV2 = true, hybridTarget = true, active = true, startPartial = true)

    @Test fun activeSeedSurvivesRunningHybridHandoffAndColdPeerTransfer() =
        reconstruct(v2 = true, hybrid = false, targetV2 = true, hybridTarget = true, active = true, fullSource = true)

    @Test fun shortV2SourceStopsBeforeColdHybridRecovery() =
        reconstruct(v2 = true, hybrid = false, targetV2 = true, hybridTarget = true,
            active = true, startPartial = true, shortDonor = true)

    @Test fun shortHybridTargetRequiresFullReplacementProof() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true, hybridTarget = true,
            fullSource = true, noTargetPieces = true, shortTarget = true)

    @Test fun absentHybridTargetRefusesNewOccupantAndColdSeeds() =
        reconstruct(v2 = false, hybrid = false, targetV2 = true, hybridTarget = true,
            fullSource = true, noTargetPieces = true, unstarted = true)

    @Test fun emptyV1TargetRefusesGrowthAndColdSeeds() =
        reconstruct(v2 = false, hybrid = false, fullSource = true, noTargetPieces = true, empty = true)

    @Test fun stoppedV2AndV1RecoverAbsentHybridAndServeColdPeer() =
        reconstruct(v2 = true, hybrid = false, targetV2 = true, hybridTarget = true,
            noTargetPieces = true, unstarted = true, group = true)

    @Test fun uploadOnlyActiveMergePreservesDonorAndPersistsCredit() =
        reconstruct(false, false, active = true, activeMerge = true)

    @Test fun uploadOnlyPureV2ImportsTwoPieces() =
        reconstruct(false, false, targetV2 = true, active = true, activeMerge = true)

    @Test fun activeProductionDeath() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("chunksActivePhase")
        org.junit.Assume.assumeTrue(phase == "dispatch" || phase == "recover")
        val nonce = requireNotNull(args.getString("chunksActiveRun"))
        require(nonce.matches(Regex("[0-9a-f-]{36}")))
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = File(parent, "production-$nonce").canonicalFile
        if (phase == "dispatch") {
            check(root.mkdir())
            reconstruct(true, false, targetV2 = true, hybridTarget = true, active = true,
                activeMerge = true, interrupt = true, deathRoot = root)
            fail("Expected termination between pieces")
        } else {
            val (pid, hash) = File(root, "checkpoint").readLines()
            assertNotEquals(android.os.Process.myPid(), pid.toInt())
            val storage = File(root, "private")
            val journal = requireNotNull(File(storage, "active-piece-imports").listFiles()).single()
            val intent = journal.readLines().single()
            val bytes = ByteArray(65536).also { java.util.Random(39).nextBytes(it) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                stateDirectory = File(root, "state"))
            LocalTorrentEngine(config).use { cold ->
                cold.start()
                val deadline = System.nanoTime() + 30_000_000_000L
                while (cold.hasVerifiedPiece(hash, 0) != true) {
                    check(System.nanoTime() < deadline)
                    Thread.sleep(50)
                }
                val row = requireNotNull(cold.status(hash))
                assertTrue(row.uploadOnlyChosen)
                val target = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                    io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, row)
                assertEquals(LocalActiveMerge.Recovery.Partial(16384),
                    LocalActiveMerge.recover(storage, cold, target) { true })
                assertEquals(false, cold.hasVerifiedPiece(hash, 1))
            }
            assertEquals(intent, journal.readLines().single())
            assertArrayEquals(bytes.copyOf().apply { fill(0, 16384, 32768) }, File(root, "b/data.bin").readBytes())
            assertArrayEquals(bytes.copyOf().apply { fill(0, 32768, size) }, File(root, "a/data.bin").readBytes())
            assertEquals("unchanged", File(root, "b/other.bin").readText())
            check(root.deleteRecursively())
        }
    }

    @Test fun uploadOnlyHybridInterruptsBetweenPieces() =
        reconstruct(true, false, targetV2 = true, hybridTarget = true, active = true, activeMerge = true, interrupt = true)

    private fun reconstruct(v2: Boolean, hybrid: Boolean, targetV2: Boolean = false, partial: Boolean = false,
                            sourceLength: Int? = null, hybridTarget: Boolean = hybrid, fullSource: Boolean = false,
                            noTargetPieces: Boolean = false, reordered: Boolean = false, active: Boolean = false,
                            activeMerge: Boolean = false, interrupt: Boolean = false, startPartial: Boolean = false, shortDonor: Boolean = false,
                            shortTarget: Boolean = false, unstarted: Boolean = false, empty: Boolean = false, group: Boolean = false,
                            deathRoot: File? = null) {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = deathRoot ?: Files.createTempDirectory(parent.toPath(), "merge-copy").toFile().canonicalFile
        try {
            val bytes = ByteArray(if (partial) 98_304 else 65_536).also { java.util.Random(39).nextBytes(it) }
            val donor = if (reordered) bytes.copyOfRange(32_768, bytes.size) + bytes.copyOfRange(0, 32_768)
                else sourceLength?.let { length ->
                bytes.copyOf(length).apply { if (length > bytes.size) fill(29, bytes.size, length) }
            } ?: bytes
            val original = File(root, "data.bin").apply { writeBytes(donor) }
            fun torrent(width: Int) = TorrentBuilder().path(original).pieceSize(width)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val left = if (!v2) torrent(16_384) else TorrentBuilder().path(original).pieceSize(16_384)
                .apply { if (!hybrid) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val identity = if (!v2) null else
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(left).identity
            original.writeBytes(bytes)
            val targetWidth = if (activeMerge && targetV2) 16_384 else 32_768
            val right = if (!targetV2) torrent(32_768) else TorrentBuilder().path(original).pieceSize(targetWidth)
                .apply { if (!hybridTarget) flags(TorrentBuilder.V2_ONLY) }.generate().entry().bencode()
            val destinationIdentity = if (!targetV2) null else
                io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(right).identity
            val extraDefinition = if (group) torrent(16_384) else null
            val otherHalf = bytes.copyOf().apply { fill(0, 0, 32_768) }
            val extra = File(root, "extra/data.bin")
            if (group) {
                check(extra.parentFile!!.mkdir())
                extra.writeBytes(otherHalf)
            }
            assertTrue(original.delete())
            val first = donor.copyOf().apply { if (!fullSource) fill(0, 32_768, size) }
                .let { if (shortDonor) it.copyOf(32_845) else it }
            val last = bytes.copyOf().apply {
                fill(0, 0, 32_768)
                if (partial) fill(7, 32_768, 65_536)
                if (noTargetPieces) fill(17)
            }.let { if (unstarted || empty) byteArrayOf() else if (shortTarget) it.copyOf(17_321) else it }
            val expectedBytes = bytes.copyOf().apply { if (partial) fill(0, 32_768, 65_536) }
            val sourcePieces = List(donor.size / 16_384) { fullSource || it < 2 }
            val a = File(root, "a/data.bin").apply { check(parentFile!!.mkdir()); writeBytes(first) }
            val b = File(root, "b/data.bin").apply { check(parentFile!!.mkdir()); if (!unstarted) writeBytes(last) }
            fun checkOriginal() {
                if (unstarted) assertTrue(Files.notExists(b.toPath())) else assertArrayEquals(last, b.readBytes())
            }
            val canary = File(root, "b/other.bin").apply { writeText("unchanged") }
            val storage = File(root, "private").apply { check(mkdir()) }
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                stateDirectory = File(root, "state"))
            val id = LocalStoppedReconstruction.newId()
            val folder = LocalStoppedReconstruction.destination(storage, id)
            fun verifyIndependentDownload(seed: LocalTorrentEngine, hash: String) {
                val receive = File(root, "receive").apply { check(mkdir()) }
                LocalTorrentEngine(config.copy(stateDirectory = if (destinationIdentity == null) null else File(root, "receiver-state"))).use { receiver ->
                    receiver.start()
                    val peer = java.net.InetSocketAddress("127.0.0.1", seed.listenPort())
                    io.github.gamesbyian.chunks.engine.PeerTransferWitness(seed, receiver).use { witness ->
                        val added = if (destinationIdentity == null) receiver.addStopped(right, receive, listOf(peer))
                            else receiver.addStoppedChecked(right, receive, destinationIdentity, listOf(peer))
                        assertTrue(added is LocalAddResult.AddedStopped)
                        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
                        witness.await(hash, bytes.size.toLong())
                    }
                    assertTrue(receiver.flushCompletedForLibraryRead(hash))
                    assertArrayEquals(bytes, File(receive, "data.bin").readBytes())
                }
            }
            val hash = LocalTorrentEngine(config).use { engine ->
                engine.start()
                fun register(file: File, metadata: ByteArray): LocalStoppedSwarmReview.Job {
                    val folderForJob = requireNotNull(file.parentFile)
                    val expected = if (file == extra) null else if (file == a) identity else destinationIdentity
                    val added = if (expected != null) engine.addStoppedChecked(metadata, folderForJob, expected)
                        else engine.addStoppedChecked(metadata, folderForJob)
                    val row = (added as LocalAddResult.AddedStopped).status
                    val rechecked = engine.recheckRegistration(row)
                    assertEquals(LocalCommandOutcome.VERIFIED, rechecked.outcome)
                    if (file == a && fullSource) {
                        assertNull(LocalStoppedSwarmReview.job(requireNotNull(rechecked.status)))
                        return requireNotNull(LocalStoppedSwarmReview.source(engine, expected?.v2 ?: row.infoHash))
                    }
                    return requireNotNull(LocalStoppedSwarmReview.job(requireNotNull(rechecked.status)))
                }
                assertTrue(fence.beginMutation())
                var source = register(a, left)
                val target = register(b, right)
                // Assert the independent native and on-disk preconditions before requesting a review.
                fun verifyStopped(job: LocalStoppedSwarmReview.Job, pieces: List<Boolean>) {
                    val locator = job.key.identity.legacyLocator()
                    val observed = requireNotNull(engine.status(locator))
                    if (job.complete) assertEquals(job, LocalStoppedSwarmReview.source(engine, job.key.identity.v2 ?: locator))
                    else assertEquals(job, LocalStoppedSwarmReview.job(observed))
                    assertEquals(job.key.identity, engine.readVerifiedInfohashes(locator)?.identity)
                    assertTrue(engine.independentStoppedBacking(observed))
                    val file = requireNotNull(engine.readVerifiedFileInventory(locator, 1)).files.single()
                    assertEquals(if (job.complete) 65_536L else if (noTargetPieces && job == target) 0L else 32_768L, file.doneBytes)
                    val definition = requireNotNull(engine.comparisonMetainfo(locator))
                    assertNotNull(StoppedPieceComparison.review(definition, job.key.identity))
                    assertEquals(pieces, pieces.indices.map { engine.hasVerifiedPiece(locator, it) })
                }
                verifyStopped(source, sourcePieces)
                verifyStopped(target, List(bytes.size / targetWidth) { !noTargetPieces && it * targetWidth >= bytes.size - 32_768 })
                assertArrayEquals(first, a.readBytes())
                checkOriginal()
                readBackPair(engine, source, target)
                if (active) {
                    val locator = target.key.identity.legacyLocator()
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.toggleReviewed(requireNotNull(engine.status(locator))).outcome)
                    val started = awaitDownloading(engine, locator)
                    val running = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                        target.key.environment, started)
                    assertEquals(true, running.started)
                    if (activeMerge) {
                        assertEquals(io.github.gamesbyian.chunks.engine.LocalUploadOnlyOutcome.APPLIED,
                            engine.setUploadOnly(locator, true))
                        val match = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence,
                            verify = listOf(source)) { true }).single()
                        val review = requireNotNull(LocalActiveMerge.review(engine, running, match) { true })
                        assertNull(LocalActiveMerge.review(engine, running.copy(localRegistration = "old"), match) { true })
                        assertTrue(fence.beginMutation())
                        assertEquals(LocalCommandOutcome.REFUSED, LocalActiveMerge.execute(storage, engine, review) { false })
                        checkOriginal()
                        if (interrupt) {
                            assertEquals(LocalCommandOutcome.UNCERTAIN, LocalActiveMerge.execute(storage, engine, review) {
                                val waiting = engine.hasVerifiedPiece(locator, 0) == false
                                if (!waiting && deathRoot != null) {
                                    val pid = android.os.Process.myPid()
                                    File(deathRoot, "checkpoint").writeText("$pid\n$locator")
                                    android.os.Process.killProcess(pid)
                                    error("Expected process termination")
                                }
                                waiting
                            })
                            assertEquals(LocalActiveMerge.Recovery.Partial(16384), LocalActiveMerge.recover(storage, engine, running) { true })
                            assertArrayEquals(bytes.copyOf().apply { fill(0, 16384, 32768) }, b.readBytes())
                            return@use locator
                        }
                        val checkpoints = mutableListOf<Int>()
                        assertEquals(LocalCommandOutcome.VERIFIED, LocalActiveMerge.execute(storage, engine, review,
                            beforePiece = { index ->
                                assertFalse(Thread.holdsLock(engine))
                                checkpoints.add(index)
                            }) { true })
                        assertEquals(review.missing.indices.toList(), checkpoints)
                        assertArrayEquals(bytes, b.readBytes())
                        assertArrayEquals(first, a.readBytes())
                        assertFalse(requireNotNull(engine.status(locator)).stopped)
                        assertEquals(LocalCommandOutcome.REFUSED, LocalActiveMerge.execute(storage, engine, review) { true })
                        assertEquals(LocalActiveMerge.Recovery.Verified(32768L), LocalActiveMerge.recover(storage, engine, running) { true })
                        verifyIndependentDownload(engine, locator)
                        assertEquals(0L, requireNotNull(engine.status(locator)).payloadDownloadedBytes)
                        assertArrayEquals(first, a.readBytes())
                        assertEquals("unchanged", canary.readText())
                        return@use locator
                    }
                    if (startPartial) {
                        val leftKey = source.key.identity.legacyLocator()
                        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(leftKey).outcome)
                        val review = requireNotNull(LocalSwarmSourceStop.review(engine, running,
                            source.key.storedIdentity()) { true })
                        assertEquals(32768, review.possible)
                        assertTrue(fence.beginMutation())
                        assertEquals(LocalSwarmSourceStop.Result.REFUSED,
                            LocalSwarmSourceStop.stop(engine, running, review) { false })
                        assertFalse(requireNotNull(engine.status(leftKey)).stopped)
                        assertEquals(LocalSwarmSourceStop.Result.SAVED,
                            LocalSwarmSourceStop.stop(engine, running, review) { true })
                        assertEquals(LocalSwarmSourceStop.Result.REFUSED,
                            LocalSwarmSourceStop.stop(engine, running, review) { true })
                        assertFalse(requireNotNull(engine.status(locator)).stopped)
                        assertArrayEquals(first, a.readBytes())
                        checkOriginal()
                        readBackPair(engine, source, target)
                        verifyStopped(source, sourcePieces)
                    }
                    if (fullSource) {
                        val seedKey = source.key.identity.legacyLocator()
                        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(seedKey).outcome)
                        val end = System.nanoTime() + 30_000_000_000L
                        while (engine.status(seedKey)?.state != LocalTransferState.SEEDING) {
                            check(System.nanoTime() < end)
                            Thread.sleep(40)
                        }
                        val hint = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence,
                            sourceHash = source.key.storedIdentity(), includeUnmatched = true) { true }).single()
                        source = hint.source
                        assertTrue(source.seeding)
                        assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, source, hint) { true })
                    }
                    val checked = requireNotNull(LocalStoppedSwarmReview.metadataSuggestions(engine, running, fence = fence,
                        verify = listOf(source)) { true }).single()
                    assertEquals(32_768, checked.bytes)
                    assertTrue(fence.beginMutation())
                    assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(
                        running.copy(localRegistration = "stale"), source, checked) { true })
                    assertFalse(requireNotNull(engine.status(locator)).stopped)
                    assertEquals(LocalSwarmHandoff.READY, engine.stopForSwarmReview(running, source, checked) { true })
                    assertEquals(LocalSwarmHandoff.REFUSED, engine.stopForSwarmReview(running, source, checked) { true })
                    readBackPair(engine, source, target)
                    if (source.seeding) {
                        val stopped = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                            target.key.environment, requireNotNull(engine.status(locator)))
                        val pair = requireNotNull(LocalStoppedSwarmReview.comparisonPair(engine, stopped,
                            source.key.storedIdentity(), source))
                        assertEquals(source, pair.first.single())
                        assertEquals(target, pair.second)
                    } else verifyStopped(source, sourcePieces)
                    verifyStopped(target, listOf(false, true))
                    assertArrayEquals(first, a.readBytes())
                    checkOriginal()
                }
                var inspected = 0L
                val sources = if (extraDefinition == null) listOf(source) else {
                    val second = register(extra, extraDefinition)
                    verifyStopped(second, listOf(false, false, true, true))
                    assertFalse(requireNotNull(LocalStoppedSwarmReview.review(engine, source, target, { true }, fence) {}).recoverable)
                    listOf(source, second)
                }
                fun compareAll() = LocalStoppedSwarmReview.reviewSources(engine, sources, target, { true }, fence) { inspected = it }
                val sampled = compareAll()
                assertEquals(2L * (first.size + last.size + if (group) otherHalf.size else 0), inspected)
                var review = requireNotNull(sampled)
                assertEquals(unstarted, review.b.absent)
                if (unstarted) {
                    assertTrue(b.createNewFile())
                    assertEquals(0L, LocalStoppedReconstruction.run(engine, review, storage, id, { false }) {}.recovered)
                    assertTrue(b.isFile)
                    assertFalse(folder.exists())
                    assertTrue(b.delete())
                    review = requireNotNull(compareAll())
                }
                if (shortDonor || shortTarget || empty) {
                    val short = if (shortDonor) a else b
                    val length = short.length()
                    short.appendBytes(byteArrayOf(1))
                    assertEquals(0L, LocalStoppedReconstruction.run(engine, review, storage, id, { false }) {}.recovered)
                    assertFalse(folder.exists())
                    assertEquals(target.place, engine.status(target.key.identity.legacyLocator())?.savePath)
                    java.io.RandomAccessFile(short, "rw").use { it.setLength(length) }
                    review = requireNotNull(compareAll())
                }
                if (reordered) {
                    assertEquals(if (noTargetPieces) mapOf(0 to 32_768L, 1 to 0L) else mapOf(0 to 32_768L),
                        review.evidence.shiftedOffsets)
                }
                if (noTargetPieces) {
                    assertEquals(0, review.evidence.present)
                    assertEquals(bytes.size.toLong(), review.evidence.compatible)
                    assertTrue(review.b.have.none { it })
                }
                assertEquals(!partial, review.completeTarget)
                assertTrue(review.recoverable)
                assertEquals(if (partial) 32_768L else 0L, review.remaining)
                if (identity != null) {
                    val full = requireNotNull(identity.v2)
                    if (source.seeding) assertNull(LocalStoppedSwarmReview.source(engine, full))
                    else assertEquals(source, LocalStoppedSwarmReview.source(engine, full))
                    assertNull(LocalStoppedSwarmReview.source(engine, full.take(40)))
                    assertNull(LocalStoppedSwarmReview.source(engine, full.dropLast(1) + if (full.last() == 'f') "e" else "f"))
                }
                val cancelled = LocalStoppedReconstruction.run(engine, review, storage, id, { true }) {}
                assertEquals(0L, cancelled.recovered)
                assertFalse(folder.exists())
                val abandoned = LocalStoppedReconstruction.newId()
                var stop = false
                val staged = LocalStoppedReconstruction.run(engine, review, storage, abandoned, { stop }, { stop = true }) {}
                assertEquals(0L, staged.recovered)
                assertTrue(stop)
                assertEquals(target.place, engine.status(target.key.identity.legacyLocator())?.savePath)
                assertArrayEquals(expectedBytes, File(LocalStoppedReconstruction.destination(storage, abandoned), "data.bin").readBytes())
                assertArrayEquals(first, a.readBytes())
                checkOriginal()
                if (partial) {
                    // Simulate interruption after writing SWITCH and before calling libtorrent.
                    val pending = File(storage, "stopped-merge-receipts/$abandoned.log")
                    pending.appendText("SWITCH\n")
                    val interrupted = pending.readText()
                    var offer: LocalStoppedReconstruction.Interrupted? = null
                    LocalStoppedReconstruction.history(storage, engine, target.key.identity, target.token, target.place) {
                        offer = it
                    }
                    val checkpoint = requireNotNull(offer)
                    assertTrue(checkpoint.originalFolder)
                    assertFalse(LocalStoppedReconstruction.readyForNextMerge(storage, engine,
                        target.key.identity, target.token, target.place) { false })
                    assertTrue(LocalStoppedReconstruction.checkpoint(storage, engine, checkpoint) { false })
                    assertFalse(LocalStoppedReconstruction.checkpoint(storage, engine, checkpoint) { false })
                    assertEquals(interrupted, pending.readText())
                    assertEquals(target.place, engine.status(target.key.identity.legacyLocator())?.savePath)
                    checkOriginal()
                }
                val result = LocalStoppedReconstruction.run(engine, review, storage, id, { false }) {}
                assertEquals(result.message, if (noTargetPieces) 65_536L else 32_768L, result.recovered)
                assertEquals(0L, LocalStoppedReconstruction.run(engine, review, storage, id, { false }) {}.recovered)
                if (source.seeding) {
                    val seedKey = source.key.identity.legacyLocator()
                    val live = requireNotNull(engine.status(seedKey))
                    assertTrue(source.matches(live))
                    assertFalse(live.stopped)
                    assertEquals(0L, live.payloadDownloadedBytes)
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(seedKey).outcome)
                    assertTrue(engine.saveResumeDataFor(seedKey))
                }
                assertTrue(engine.list().all { it.stopped })
                target.key.identity.legacyLocator()
            }
            if (activeMerge) {
                LocalTorrentEngine(config).use { cold ->
                    cold.start()
                    val deadline = System.nanoTime() + 30_000_000_000L
                    while (cold.hasVerifiedPiece(hash, 0) != true) {
                        check(System.nanoTime() < deadline)
                        Thread.sleep(50)
                    }
                    val target = io.github.gamesbyian.chunks.model.UnifiedTransferObservations.fromLocal(
                        io.github.gamesbyian.chunks.model.EnvironmentSnapshots.LOCAL, requireNotNull(cold.status(hash)))
                    fun recovery() = LocalActiveMerge.recover(storage, cold, target) { true }
                    if (interrupt) {
                        assertEquals(LocalActiveMerge.Recovery.Partial(16384), recovery())
                        assertArrayEquals(bytes.copyOf().apply { fill(0, 16384, 32768) }, b.readBytes())
                        assertArrayEquals(first, a.readBytes())
                        assertEquals("unchanged", canary.readText())
                        return
                    }
                    assertEquals(LocalActiveMerge.Recovery.Verified(32768L), recovery())
                    val receipt = requireNotNull(File(storage, "active-piece-imports").listFiles()).single()
                    val intent = receipt.readLines().first() + "\n"
                    receipt.writeText(intent)
                    assertEquals(LocalActiveMerge.Recovery.CompleteUnattributed, recovery())
                    assertEquals(intent, receipt.readText())
                    assertArrayEquals(bytes, b.readBytes())
                    assertArrayEquals(first, a.readBytes())
                }
                return
            }
            assertArrayEquals(expectedBytes, File(folder, "data.bin").readBytes())
            LocalTorrentEngine(config).use { seed ->
                seed.start()
                val row = requireNotNull(seed.status(hash))
                assertTrue(row.stopped)
                assertEquals(folder.path, row.savePath)
                val record = File(storage, "stopped-merge-receipts/$id.log")
                if (identity != null) {
                    if (group) {
                        val receipt = requireNotNull(LocalStoppedMergeReceipt.parse(record.readLines()))
                        assertEquals(listOf(identity, io.github.gamesbyian.chunks.model.TorrentIdentity(
                            org.libtorrent4j.TorrentInfo(requireNotNull(extraDefinition)).infoHash().toHex(), null)), receipt.sources)
                    } else assertTrue(record.readText().startsWith((if (partial) "R2 " else "V1 ") + "${identity.encode()} "))
                    val sourceKey = identity.legacyLocator()
                    assertEquals(identity, seed.readVerifiedInfohashes(sourceKey)?.identity)
                    val coldSource = requireNotNull(seed.exactStatus(identity))
                    assertTrue(coldSource.stopped)
                    assertEquals(LocalCommandOutcome.VERIFIED, seed.recheckRegistration(coldSource).outcome)
                    assertEquals(sourcePieces, sourcePieces.indices.map { seed.hasVerifiedPiece(sourceKey, it) })
                }
                val owner = requireNotNull(seed.readVerifiedInfohashes(hash)).identity
                if (destinationIdentity != null) {
                    assertEquals(destinationIdentity, owner)
                    assertEquals(owner.encode(), record.readText().substringBefore('\n').split(' ')[2])
                    val digest = requireNotNull(owner.v2)
                    val other = owner.copy(v2 = digest.dropLast(1) + if (digest.last() == '0') "1" else "0")
                    assertEquals(hash, other.legacyLocator())
                    assertTrue(runCatching {
                        LocalStoppedReconstruction.history(storage, seed, other, row.nativeReviewToken)
                    }.exceptionOrNull() is IllegalArgumentException)
                }
                val history = LocalStoppedReconstruction.history(storage, seed, owner, row.nativeReviewToken)
                assertEquals(2, history.size)
                assertTrue(history.any { it.contains(if (noTargetPieces) "65536 recovered bytes" else "32768 recovered bytes") })
                val priorStatus = if (partial) "later stopped checkpoint" else "before switching"
                assertTrue(history.any { it.contains(priorStatus) })
                // Simulate death after pointer commit but before the terminal receipt.
                val interrupted = record.readText().removeSuffix("VERIFIED\n")
                val invalid = interrupted.removeSuffix("SWITCH\n") + "VERIFIED\n"
                record.writeText(invalid)
                val damaged = LocalStoppedReconstruction.history(storage, seed, owner, row.nativeReviewToken)
                assertTrue(damaged.none { it.contains("recovered bytes") || it.contains("independently verifies") })
                assertTrue(damaged.any { it.contains(priorStatus) })
                assertTrue(damaged.any { it.contains("history is incomplete") })
                assertEquals(invalid, record.readText())
                if (partial) {
                    val wrongCount = interrupted.replace(" 32768\nSWITCH\n", " 32767\nSWITCH\n")
                    assertTrue(interrupted != wrongCount)
                    record.writeText(wrongCount)
                    val uncertain = LocalStoppedReconstruction.history(storage, seed, owner, row.nativeReviewToken)
                    assertTrue(uncertain.any { it.contains("switch unconfirmed") })
                    assertEquals(wrongCount, record.readText())
                }
                record.writeText(interrupted)
                val recovered = LocalStoppedReconstruction.history(storage, seed, owner, row.nativeReviewToken)
                assertTrue(recovered.any { it.contains("independently verifies") })
                assertEquals(interrupted, record.readText())
                assertEquals(row.nativeReviewToken, seed.status(hash)?.nativeReviewToken)
                assertTrue(seed.status(hash)?.stopped == true)
                if (partial) {
                    assertTrue(history.any { it.contains("32768 bytes") && it.contains("missing") })
                    fun assertMap() {
                        assertEquals(listOf(true, false, true), (0..2).map { seed.hasVerifiedPiece(hash, it) })
                        val current = requireNotNull(seed.status(hash))
                        assertTrue(current.stopped)
                        assertEquals(65_536L, current.doneBytes)
                        assertEquals(0L, current.payloadDownloadedBytes)
                        assertEquals(0L, current.payloadUploadedBytes)
                    }
                    assertMap()
                    assertEquals(LocalCommandOutcome.VERIFIED, seed.recheckRegistration(row).outcome)
                    assertMap()
                    assertArrayEquals(expectedBytes, File(folder, "data.bin").readBytes())
                    return@use
                }
                assertEquals(1_000_000, seed.recheckRegistration(row).status?.progressPpm)
                assertEquals(0L, seed.status(hash)?.payloadDownloadedBytes)
                assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(hash).outcome)
                verifyIndependentDownload(seed, hash)
            }
            assertArrayEquals(first, a.readBytes())
            checkOriginal()
            assertEquals("unchanged", canary.readText())
            if (group) assertArrayEquals(otherHalf, extra.readBytes())
        } finally { assertTrue(root.deleteRecursively()) }
    }

    @Test fun twoIncompleteSwarmsGiveIndependentPieceEvidenceWithoutWrites() {
        val parent = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(parent.toPath(), "stopped-pair").toFile()
        try {
            val bytes = ByteArray(65_536).also { java.util.Random(35).nextBytes(it) }
            val original = File(root, "sample.bin").apply { writeBytes(bytes) }
            fun definition(width: Int) = TorrentBuilder().path(original).pieceSize(width)
                .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val left = definition(16_384)
            val right = definition(32_768)
            assertTrue(original.delete())
            val first = bytes.copyOf().apply { fill(0, 32_768, size) }
            val last = bytes.copyOf().apply { fill(0, 0, 32_768) }
            val a = File(root, "a/sample.bin").apply { check(parentFile!!.mkdir()); writeBytes(first) }
            val b = File(root, "b/sample.bin").apply { check(parentFile!!.mkdir()); writeBytes(last) }
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
                engine.start()
                fun register(file: File, definition: ByteArray): LocalStoppedSwarmReview.Job {
                    val added = engine.addStopped(definition, requireNotNull(file.parentFile)) as LocalAddResult.AddedStopped
                    val hash = added.status.infoHash
                    assertEquals(LocalCommandOutcome.REFUSED,
                        engine.recheckRegistration(added.status.copy(nativeReviewToken = "stale")).outcome)
                    assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added.status).outcome)
                    return requireNotNull(LocalStoppedSwarmReview.job(requireNotNull(engine.status(hash))))
                }
                assertTrue(fence.beginMutation())
                val source = register(a, left)
                val target = register(b, right)
                readBackPair(engine, source, target)
                val before = engine.completeIdentityInventory()
                var read = 0L
                fun compare(job: LocalStoppedSwarmReview.Job) =
                    LocalStoppedSwarmReview.check(engine, job, target, { true }, fence) { read = it }
                assertNull(compare(source.copy(token = "replaced")))
                assertNull(LocalStoppedSwarmReview.check(engine, source, target, { false }, fence) {})
                assertEquals(0L, read)
                assertEquals(StoppedPieceComparison.Evidence(32_768, 32_768, 32_768, listOf(0)), compare(source))
                assertEquals(4L * bytes.size, read)
                assertArrayEquals(first, a.readBytes())
                assertArrayEquals(last, b.readBytes())
                val sibling = File(root, "also-owned.bin")
                try {
                    Files.createLink(sibling.toPath(), a.toPath())
                } catch (_: java.nio.file.AccessDeniedException) {
                    // Android SELinux may forbid creating a hard link. Exercise the
                    // missing-backing refusal instead. Linux exercises both link names.
                    Files.move(a.toPath(), sibling.toPath())
                }
                assertNull(compare(source))
                if (a.exists()) assertTrue(sibling.delete()) else Files.move(sibling.toPath(), a.toPath())
                var allowed = true
                assertNull(LocalStoppedSwarmReview.check(engine, source, target, { allowed }, fence) {
                    if (it >= bytes.size) allowed = false
                })
                assertFalse(allowed)
                assertArrayEquals(first, a.readBytes())
                a.writeBytes(first.reversedArray())
                assertNull(compare(source))
                assertArrayEquals(last, b.readBytes())
                assertEquals(before, engine.completeIdentityInventory())
                assertTrue(engine.list().all { it.stopped })
                a.writeBytes(first)
                assertNotNull(compare(source))
                // No hard link: an additional handle owns the very same name.
                val other = TorrentBuilder().path(a).pieceSize(65_536).flags(TorrentBuilder.V1_ONLY)
                    .generate().entry().bencode()
                assertTrue(engine.addStopped(other, requireNotNull(a.parentFile)) is LocalAddResult.AddedStopped)
                assertNull(compare(source))
                assertArrayEquals(first, a.readBytes())
                assertArrayEquals(last, b.readBytes())
            }
        } finally {
            assertTrue(root.deleteRecursively())
        }
    }
}
