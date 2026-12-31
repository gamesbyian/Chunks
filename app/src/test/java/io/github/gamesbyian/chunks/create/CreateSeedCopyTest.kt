package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.LocalTransferState
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Copy → verify → seed with the real engine, and an independent peer downloads it byte-exact. */
class CreateSeedCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private fun engine() = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true)).also { it.start(); engines += it }

    private val payload = mapOf("one.bin" to 70_001, "sub/two.bin" to 33_000).mapValues { (_, n) -> ByteArray(n).also(Random(9)::nextBytes) }
    private fun request(changed: Boolean = false, alignFiles: Boolean = false) = TorrentMetainfoBuilder.Request("Shared set", payload.map { (path, bytes) ->
        val data = if (changed && path == "one.bin") bytes.copyOf().also { it[0] = (it[0] + 1).toByte() } else bytes
        TorrentMetainfoBuilder.Entry(path.split('/'), data.size.toLong()) { ByteArrayInputStream(data) }
    }, alignFiles = alignFiles)

    @Test fun seedReviewRejectsFallbackAndChangedStorageEvenWithTheSameTitle() {
        val root = temp.newFolder()
        val place = io.github.gamesbyian.chunks.LocalDownloadPlace(
            io.github.gamesbyian.chunks.LocalPlaceKind.APP_STORAGE, root, "Device", "")
        val review = SeedReview("Review", null, place)
        assertTrue(review.confirms(place.copy()))
        assertFalse(review.confirms(null))
        assertFalse(review.confirms(place.copy(root = temp.newFolder())))
        assertFalse(review.confirms(place.copy(kind = io.github.gamesbyian.chunks.LocalPlaceKind.PUBLIC_DOWNLOADS)))
        assertFalse(SeedReview("Unavailable", null).confirms(place))
    }

    @Test fun seedsAVerifiedCopyThatAnotherPeerDownloadsExactly() = verifySeededCopy(alignFiles = false)

    @Test fun alignedTorrentTransfersExactBytesWithoutCreatingPaddingFiles() = verifySeededCopy(alignFiles = true)

    private fun verifySeededCopy(alignFiles: Boolean) {
        val req = request(alignFiles = alignFiles)
        val created = TorrentMetainfoBuilder.build(req)
        if (alignFiles) assertEquals(11_919L, created.paddingBytes)
        val root = temp.newFolder("place")
        val seeder = engine()
        val outcome = CreateSeedCopy.copyVerifyAndSeed(req, created, root, seeder)
        assertTrue("$outcome", outcome is CreateSeedCopy.Outcome.Seeding)
        assertArrayEquals(payload.getValue("sub/two.bin"), File(root, "Shared set/sub/two.bin").readBytes())
        assertTrue(File(root, "Shared set").walk().none { it.name.endsWith(".chunks-part") })

        val seed = outcome as CreateSeedCopy.Outcome.Seeding
        assertEquals("Last check · Seeding", requireNotNull(createdSeedReading(seeder, seed)).summary.lineSequence().first())
        assertNull(createdSeedReading(seeder, seed.copy(registration = seed.registration.copy(nativeReviewToken = "old"))))
        val baseline = requireNotNull(createdSeedReading(seeder, seed))
        val leecher = engine()
        val target = temp.newFolder("peer")
        val hash = (leecher.addStopped(created.torrent, target,
            listOf(InetSocketAddress("127.0.0.1", seeder.listenPort()))) as LocalAddResult.AddedStopped).status.infoHash
        leecher.resume(hash)
        val deadline = System.currentTimeMillis() + 60_000
        while (leecher.status(hash)?.state != LocalTransferState.SEEDING) {
            assertTrue("peer did not finish", System.currentTimeMillis() < deadline); Thread.sleep(100)
        }
        // A native SEEDING state can precede asynchronous disk-cache flush.
        // The independent peer's payload is accepted only after this exact
        // handle has acknowledged CACHE_FLUSHED, then byte-for-byte readback.
        assertTrue("Native leecher never confirmed a completed cache flush",
            leecher.flushCompletedForLibraryRead(hash, timeoutMs = 20_000L))
        assertFalse("The seeding copy must not materialize virtual padding", File(root, "Shared set/.pad").exists())
        assertFalse("The downloaded copy must not materialize virtual padding", File(target, "Shared set/.pad").exists())
        assertEquals(payload.size, leecher.files(hash)?.size)
        // The peer's CACHE_FLUSHED does not synchronize the seeder's all-time stats tick.
        val until = System.nanoTime() + 15_000_000_000L
        var final = requireNotNull(createdSeedReading(seeder, seed))
        while (final.uploaded == baseline.uploaded && System.nanoTime() < until) {
            Thread.sleep(100)
            final = requireNotNull(createdSeedReading(seeder, seed))
        }
        assertTrue(final.since(baseline), final.uploaded > baseline.uploaded)
        assertTrue(final.since(baseline).contains("${final.uploaded - baseline.uploaded} bytes"))
        assertTrue(baseline.since(final).contains("changed"))
        val report = final.summary
        assertTrue(report, report.contains("cannot confirm public reachability"))
        seeder.pause(hash)
        assertTrue(requireNotNull(createdSeedReading(seeder, seed)).summary.startsWith("Last check · Stopped"))
        for ((path, bytes) in payload) {
            val downloaded = File(target, "Shared set/$path")
            assertTrue("Native peer reported completion but file is missing: " +
                downloaded.absolutePath, downloaded.isFile)
            assertArrayEquals("Native peer bytes mismatch at " + downloaded.absolutePath,
                bytes, downloaded.readBytes())
        }
    }

    /**
     * E1/O176: a created hybrid never takes the unchecked v1 registration. Without the Android
     * verified resume database (plain JVM) it is refused before any native registration and the
     * copy is kept; the positive Android path is CreateSeedCopyOwnershipInstrumentedTest.
     */
    @Test fun aCreatedHybridIsRefusedWithoutVerifiedRegistrationAndNothingIsRegistered() {
        val req = TorrentMetainfoBuilder.Request("Shared set", request().entries, hybrid = true)
        val created = TorrentMetainfoBuilder.build(req)
        assertNotNull(created.infoHashV2)
        val root = temp.newFolder("hybrid-place")
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            stateDirectory = temp.newFolder("hybrid-state"))).also { it.start(); engines += it }
        val outcome = CreateSeedCopy.copyVerifyAndSeed(req, created, root, seeder)
        assertTrue("$outcome", outcome is CreateSeedCopy.Outcome.Refused)
        assertTrue(seeder.list().isEmpty())
        for ((path, bytes) in payload) assertArrayEquals(path, bytes, File(root, "Shared set/$path").readBytes())
    }

    @Test fun pureV2RequiresDurableFullIdentityAndCannotSeedAnAlteredSourceOrDefinition() {
        val req = request()
        val created = TorrentMetainfoBuilder.buildForShare(req, true)
        val seeder = engine()
        val place = temp.newFolder("v2-unbound")
        val unbound = CreateSeedCopy.copyVerifyAndSeed(req, created, place, seeder)
        assertTrue(unbound is CreateSeedCopy.Outcome.Refused)
        assertTrue((unbound as CreateSeedCopy.Outcome.Refused).reason.contains("Verified resume storage"))
        for ((path, bytes) in payload) assertArrayEquals(path, bytes, File(place, "Shared set/$path").readBytes())
        val changed = CreateSeedCopy.copyVerifyAndSeed(request(changed = true), created,
            temp.newFolder("changed-payload"), seeder)
        assertTrue((changed as CreateSeedCopy.Outcome.Refused).reason.contains("does not match"))
        created.torrent[0] = 0
        val stale = CreateSeedCopy.copyVerifyAndSeed(req, created, temp.newFolder("changed-definition"), seeder)
        assertTrue((stale as CreateSeedCopy.Outcome.Refused).reason.contains("does not match"))
        assertTrue(seeder.list().isEmpty())
    }

    @Test fun lostEngineAfterCopyDoesNotOfferAnotherSeedOrClaimStopped() {
        val req = request()
        val created = TorrentMetainfoBuilder.build(req)
        val root = temp.newFolder("unconfirmed")
        val offline = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            val result = CreateSeedCopy.copyVerifyAndSeed(req, created, root, offline)
            assertEquals(CreateSeedCopy.Outcome.Unconfirmed(File(root, req.name)), result)
            payload.forEach { (path, bytes) -> assertArrayEquals(bytes, File(root, "${req.name}/$path").readBytes()) }
        } finally { offline.close() }
    }

    @Test fun aStaleCreateCannotStartStopOrChangeSuperSeedingOnAnotherRegistration() {
        val req = request()
        val created = TorrentMetainfoBuilder.build(req)
        val seeder = engine()
        val outcome = CreateSeedCopy.copyVerifyAndSeed(req, created, temp.newFolder("replacement"), seeder)
            as CreateSeedCopy.Outcome.Seeding
        val hash = outcome.infoHash
        val current = requireNotNull(seeder.status(hash))
        val stale = current.copy(nativeReviewToken = "prior-registration")
        assertEquals(io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.UNCONFIRMED,
            seeder.setSuperSeeding(hash, true, reviewed = stale))
        assertEquals(false, seeder.superSeeding(hash))
        val refused = io.github.gamesbyian.chunks.engine.LocalCommandOutcome.REFUSED
        assertEquals(refused, seeder.setRegisteredStarted(stale, false).outcome)
        assertFalse(requireNotNull(seeder.status(hash)).stopped)
        assertEquals(io.github.gamesbyian.chunks.engine.LocalCommandOutcome.VERIFIED,
            seeder.setRegisteredStarted(current, false).outcome)
        assertEquals(refused, seeder.setRegisteredStarted(stale, true).outcome)
        assertTrue(requireNotNull(seeder.status(hash)).stopped)
    }

    /** O215 optional initial seeding: applied only after the copy verified, read back from the engine. */
    @Test fun anOptionalInitialSuperSeedIsAppliedToTheVerifiedCopy() {
        val req = request()
        val created = TorrentMetainfoBuilder.build(req)
        val seeder = engine()
        val outcome = CreateSeedCopy.copyVerifyAndSeed(req, created, temp.newFolder("super"), seeder, superSeed = true)
        assertTrue("$outcome", outcome is CreateSeedCopy.Outcome.Seeding)
        outcome as CreateSeedCopy.Outcome.Seeding
        assertEquals(io.github.gamesbyian.chunks.engine.LocalSuperSeedingOutcome.APPLIED, outcome.superSeeding)
        assertEquals(true, seeder.superSeeding(outcome.infoHash))
        val ordinary = CreateSeedCopy.copyVerifyAndSeed(req, created, temp.newFolder("plain"), engine())
            as CreateSeedCopy.Outcome.Seeding
        assertNull("not asked for, not applied", ordinary.superSeeding)
    }

    @Test fun neverOverwritesAndRefusesFilesThatChangedAfterCreation() {
        val root = temp.newFolder("place2")
        File(root, "Shared set").mkdirs()
        val created = TorrentMetainfoBuilder.build(request())
        val existing = CreateSeedCopy.copyVerifyAndSeed(request(), created, root, engine())
        assertTrue((existing as CreateSeedCopy.Outcome.Refused).reason.contains("already"))

        val fresh = temp.newFolder("place3")
        val changed = CreateSeedCopy.copyVerifyAndSeed(request(changed = true), created, fresh, engine())
        assertTrue((changed as CreateSeedCopy.Outcome.Refused).reason.contains("changed"))
    }

    /** Invariant control `seed-copy-unsafe-segment`: no path segment can escape or confuse the destination. */
    @Test fun unsafeNamesAndPathSegmentsAreRefusedBeforeAnythingIsWritten() {
        val created = TorrentMetainfoBuilder.build(request())
        val root = temp.newFolder("unsafe")
        fun unsafe(name: String, vararg path: String) = TorrentMetainfoBuilder.Request(name, listOf(
            TorrentMetainfoBuilder.Entry(path.toList(), 3L) { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }))
        val cases = listOf(
            unsafe("a/b", "a/b"),                 // separator inside the torrent name
            unsafe("ok", "dir\\file.bin"),         // backslash inside a segment
            unsafe("ok", "bad\u0001name.bin"),      // control character
            unsafe("ok", "bad\u007fname.bin"))      // DEL
        for (req in cases) {
            val outcome = CreateSeedCopy.copyVerifyAndSeed(req, created, root, engine())
            assertTrue("unsafe request must be refused: $outcome", outcome is CreateSeedCopy.Outcome.Refused)
            assertTrue("nothing was written", root.list().isNullOrEmpty())
        }
    }

    @Test fun replacedEarlierFileCannotBeReadViaSymlinkDuringHashRebuild() {
        val req = request()
        val created = TorrentMetainfoBuilder.build(req)
        val root = temp.newFolder("replace-earlier-output")
        val foreign = File(temp.newFolder("foreign-source"), "private.bin")
        // Identical bytes deliberately defeat an ordinary hash-mismatch
        // refusal. The result must be rejected because the source file was
        // replaced, even though the rebuilt torrent would have the same hash.
        val untouched = payload.getValue("one.bin").copyOf()
        foreign.writeBytes(untouched)
        val copied = File(root, "Shared set/one.bin").toPath()
        val displaced = File(root, "Shared set/owned-moved-aside.bin").toPath()
        var swapped = false
        val result = CreateSeedCopy.copyVerifyAndSeed(req, created, root, engine(),
            onProgress = { completed ->
                if (!swapped && completed > payload.getValue("one.bin").size) {
                    assertTrue("First output must already exist before the second file",
                        Files.isRegularFile(copied))
                    Files.move(copied, displaced)
                    Files.createSymbolicLink(copied, foreign.toPath())
                    swapped = true
                }
            })
        assertTrue("Fixture must exercise the replacement", swapped)
        assertTrue("$result", result is CreateSeedCopy.Outcome.Refused)
        assertTrue((result as CreateSeedCopy.Outcome.Refused).reason.contains("changed"))
        assertTrue(Files.isSymbolicLink(copied))
        assertTrue("Foreign file contents must remain intact",
            untouched.contentEquals(foreign.readBytes()))
        assertTrue(Files.isRegularFile(displaced))
    }

    @Test fun cancellingKeepsThePartialCopyForManualReview() {
        val root = temp.newFolder("place4")
        File(root, "keep.txt").writeText("mine")
        val out = CreateSeedCopy.copyVerifyAndSeed(request(), TorrentMetainfoBuilder.build(request()), root, engine(),
            isCancelled = { true })
        assertTrue((out as CreateSeedCopy.Outcome.Refused).reason.startsWith("Cancelled"))
        assertTrue(File(root, "Shared set").isDirectory)
        assertTrue(out.reason.contains("manual review"))
        assertEquals("mine", File(root, "keep.txt").readText())
    }
}
