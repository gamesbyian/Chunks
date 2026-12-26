package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.Random
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

/**
 * Universal Add's recovery plan: read-only offer, explicit adoption of exactly the reviewed
 * set, refusal on any change, undo after a refused Add, and real libtorrent verification of
 * the adopted bytes. JVM + loopback libtorrent tier only.
 */
class ForeignPartialAddPlanTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private val pieceSize = 64 * 1024
    private val data = ByteArray(700_000).also { Random(11).nextBytes(it) }

    private fun torrent(): ByteArray {
        val root = File(temp.newFolder("source"), "Show").apply { mkdirs() }
        File(root, "a.mkv").writeBytes(data)
        File(root, "b.mkv").writeBytes(data.copyOf(200_000))
        return TorrentBuilder().path(root).pieceSize(pieceSize).generate().entry().bencode()
    }

    private fun destWith(vararg files: Pair<String, ByteArray>): File {
        val dest = temp.newFolder()
        File(dest, "Show").mkdirs()
        files.forEach { (name, bytes) -> File(dest, "Show/$name").writeBytes(bytes) }
        return dest
    }

    @Test fun pureV2SuffixReuseRequiresTheFullReviewedDefinitionEvenForIdenticalPaths() {
        val source = File(temp.newFolder("original"), "video.bin").apply { writeBytes(data) }
        fun definition() = TorrentBuilder().path(source).pieceSize(pieceSize).flags(TorrentBuilder.V2_ONLY)
            .generate().entry().bencode()
        val original = definition()
        val dest = temp.newFolder("incoming")
        val partial = File(dest, "video.bin.part").apply { writeBytes(data.copyOf(pieceSize)) }
        val offer = requireNotNull(ForeignPartialAddPlan.offer(original, dest))
        assertNull(requireNotNull(offer.definition).v1)
        source.writeBytes(ByteArray(data.size))
        assertTrue(ForeignPartialAddPlan.adoptReviewed(definition(), dest, offer) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(partial.exists())
        val local = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            fileRenameRoots = { listOf(dest) })).also { it.start(); engines += it }
        val result = local.adoptPartialsBeforeAdd(original, dest, offer)
        assertTrue(result is ForeignPartialAddPlan.Adoption.Renamed)
        assertArrayEquals(data.copyOf(pieceSize), File(dest, "video.bin").readBytes())
        assertTrue(ForeignPartialAddPlan.undo(dest, result))
        assertArrayEquals(data.copyOf(pieceSize), partial.readBytes())
    }

    @Test fun offerIsReadOnlyAndSeparatesReusableAmbiguousAndAuxiliaryState() {
        val t = torrent()
        val dest = destWith("a.mkv.!qB" to data.copyOf(100_000), "b.mkv.part" to ByteArray(10),
            "b.mkv.!ut" to ByteArray(10), "a.mkv.aria2" to ByteArray(5))
        val before = dest.walk().map { it.relativeTo(dest).path }.sorted().toList()
        val offer = requireNotNull(ForeignPartialAddPlan.offer(t, dest))
        assertEquals(listOf("Show/a.mkv"), offer.reusable.map { it.declaredPath })
        assertEquals(1, offer.ambiguousFiles)
        assertEquals(1, offer.untouchedAuxiliary)
        assertEquals(100_000L, offer.reusableBytes)
        assertEquals(before, dest.walk().map { it.relativeTo(dest).path }.sorted().toList())
    }

    @Test fun aPartsFileOfThisTorrentIsNamedAndNeverTouched() {
        val bytes = torrent()
        val hash = requireNotNull(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.reviewLocalFile(bytes).identity.v1)
        val dest = destWith()
        File(dest, ".${"0".repeat(40)}.parts").writeBytes(ByteArray(9))
        assertNull("another torrent's file says nothing here", ForeignPartialAddPlan.offer(bytes, dest))
        val parts = File(dest, ".$hash.parts").apply { writeBytes(data.copyOf(1_000)) }
        val offer = requireNotNull(ForeignPartialAddPlan.offer(bytes, dest))
        assertTrue(offer.partFile && offer.hasAnything && offer.reusable.isEmpty())
        assertEquals(ForeignPartialAddPlan.Adoption.NotRequested, ForeignPartialAddPlan.adoptReviewed(bytes, dest, offer))
        assertArrayEquals(data.copyOf(1_000), parts.readBytes())
    }

    @Test fun nothingRecognisableMeansNoOfferAndNoRequestMeansNoRename() {
        val t = torrent()
        val dest = destWith("unrelated.txt" to ByteArray(3))
        assertNull(ForeignPartialAddPlan.offer(t, dest))
        assertNull(ForeignPartialAddPlan.offer(t, File(dest, "missing")))
        assertEquals(ForeignPartialAddPlan.Adoption.NotRequested, ForeignPartialAddPlan.adoptReviewed(t, dest, null))
    }

    @Test fun adoptionRefusesAChangedFolderOrCandidateAndTouchesNothing() {
        val t = torrent()
        val dest = destWith("a.mkv.!qB" to data.copyOf(100_000))
        val offer = requireNotNull(ForeignPartialAddPlan.offer(t, dest))
        val other = destWith("a.mkv.!qB" to data.copyOf(100_000))
        assertTrue(ForeignPartialAddPlan.adoptReviewed(t, other, offer) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(File(other, "Show/a.mkv.!qB").isFile)
        // The other client kept writing after review: a new review is required.
        File(dest, "Show/a.mkv.!qB").appendBytes(ByteArray(10))
        assertTrue(ForeignPartialAddPlan.adoptReviewed(t, dest, offer) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(File(dest, "Show/a.mkv.!qB").isFile)
        assertFalse(File(dest, "Show/a.mkv").exists())
    }

    @Test fun undoRestoresOriginalNamesAfterARefusedAdd() {
        val t = torrent()
        val dest = destWith("a.mkv.!qB" to data.copyOf(100_000))
        val offer = requireNotNull(ForeignPartialAddPlan.offer(t, dest))
        val adoption = ForeignPartialAddPlan.adoptReviewed(t, dest, offer)
        assertTrue(adoption is ForeignPartialAddPlan.Adoption.Renamed)
        assertTrue(File(dest, "Show/a.mkv").isFile)
        assertTrue(ForeignPartialAddPlan.undo(dest, adoption))
        assertTrue(File(dest, "Show/a.mkv.!qB").isFile)
        assertFalse(File(dest, "Show/a.mkv").exists())
    }

    @Test fun customMarkerRefusesControlsAndAnInterveningConventionalCopy() {
        val t = torrent()
        val dest = destWith("a.mkv.az!" to data)
        assertNull(ForeignPartialAddPlan.offer(t, dest))
        for (bad in listOf(".aria2", ".parts", ".piece_part.bc!", ".fastresume", ".bin", ".!qB", ".!/other", "..", "")) {
            assertNull(ForeignPartialAddPlan.offer(t, dest, bad))
            assertFalse(ForeignPartialLayoutScanner.validSuffix(bad))
        }
        val offer = requireNotNull(ForeignPartialAddPlan.offer(t, dest, ".az!"))
        assertEquals("Show/a.mkv.az!", offer.reusable.single().relativeCandidatePath)
        assertTrue(ForeignPartialAddPlan.adoptReviewed(t, dest, offer.copy(suffix = ".!test")) is ForeignPartialAddPlan.Adoption.Refused)
        val other = File(dest, "Show/a.mkv.part").apply { writeBytes(data) }
        assertTrue(ForeignPartialAddPlan.adoptReviewed(t, dest, offer) is ForeignPartialAddPlan.Adoption.Refused)
        assertArrayEquals(data, other.readBytes())
        assertArrayEquals(data, File(dest, "Show/a.mkv.az!").readBytes())
        assertFalse(File(dest, "Show/a.mkv").exists())
    }

    @Test fun configuredMarkerChecksCorruptPiecesOnAdd() = checkCorrupt(".az!")

    @Test fun adoptedPartialIsVerifiedByTheCheckedAddWithCorruptPiecesRejected() = checkCorrupt(null)

    private fun checkCorrupt(suffix: String?) {
        val t = torrent()
        val partial = data.copyOf(4 * pieceSize).also { it[pieceSize + 3] = (it[pieceSize + 3] + 1).toByte() }
        val dest = destWith(("a.mkv" + (suffix ?: ".!qB")) to partial)
        val offer = requireNotNull(ForeignPartialAddPlan.offer(t, dest, suffix))
        assertTrue(ForeignPartialAddPlan.adoptReviewed(t, dest, offer) is ForeignPartialAddPlan.Adoption.Renamed)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
            .also { it.start(); engines += it }
        val added = engine.addStoppedChecked(t, dest) as LocalAddResult.AddedStopped
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.status.infoHash).outcome)
        // Pieces 0, 2 and 3 verify; corrupted piece 1 does not. No peer is attached, so the
        // verified count comes only from the adopted bytes.
        val end = System.currentTimeMillis() + 60_000
        var verified = -1L
        while (System.currentTimeMillis() < end) {
            val s = engine.status(added.status.infoHash)
            if (s != null && s.state != LocalTransferState.CHECKING && s.doneBytes > 0) {
                verified = s.doneBytes; break
            }
            Thread.sleep(100)
        }
        assertEquals(3L * pieceSize, verified)
    }
}

/** Start-time recovery for an already registered stopped job. */
class ForeignPartialStartRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()
    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }
    private val pieceSize = 64 * 1024
    private val data = ByteArray(640 * 1024).also { Random(5).nextBytes(it) }

    private fun setup(): Triple<LocalTorrentEngine, String, File> {
        val root = File(temp.newFolder("src"), "Film").apply { mkdirs() }
        File(root, "film.mkv").writeBytes(data)
        val t = TorrentBuilder().path(root).pieceSize(pieceSize).generate().entry().bencode()
        val dest = temp.newFolder("dest")
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", fileRenameRoots = { listOf(dest) })).also { it.start(); engines += it }
        val hash = (engine.addStoppedChecked(t, dest) as LocalAddResult.AddedStopped).status.infoHash
        return Triple(engine, hash, dest)
    }

    @Test fun staleOwnerAndCompetingJobCannotRenameAPartial() {
        val (engine, hash, dest) = setup()
        val folder = File(dest, "Film").apply { mkdirs() }
        val partial = File(folder, "film.mkv.part").apply { writeBytes(data.copyOf(pieceSize)) }
        val review = requireNotNull(engine.foreignPartialOffer(hash))
        val stale = review.copy(registration = requireNotNull(review.registration).copy(token = "expired"))
        assertTrue(engine.adoptForeignPartialsForStart(hash, stale) is ForeignPartialAddPlan.Adoption.Refused)
        val other = TorrentBuilder().path(partial).pieceSize(pieceSize).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        assertTrue(engine.addStopped(other, folder) is LocalAddResult.AddedStopped)
        assertTrue(engine.adoptForeignPartialsForStart(hash, review) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(engine.adoptPartialsBeforeAdd(other, dest, review.copy(registration = null)) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(partial.readBytes().contentEquals(data.copyOf(pieceSize)))
        assertFalse(File(folder, "film.mkv").exists())
    }

    @Test fun stoppedJobAdoptsReviewedPartialStaysStoppedAndVerifiesOnStart() = stoppedRecovery(null)

    @Test fun stoppedJobAdoptsOneExplicitCustomMarkerOnlyAfterReview() = stoppedRecovery(".custom.incomplete")

    private fun stoppedRecovery(suffix: String?) {
        val (engine, hash, dest) = setup()
        assertNull("Nothing to offer before another client's file exists", engine.foreignPartialOffer(hash))
        File(dest, "Film").mkdirs()
        File(dest, "Film/film.mkv" + (suffix ?: ".part")).writeBytes(data.copyOf(5 * pieceSize))
        val offer = requireNotNull(engine.foreignPartialOffer(hash, suffix))
        assertEquals(listOf("Film/film.mkv"), offer.reusable.map { it.declaredPath })
        assertTrue(File(dest, "Film/film.mkv" + (suffix ?: ".part")).isFile) // the offer is read-only
        val adoption = engine.adoptForeignPartialsForStart(hash, offer)
        assertTrue(adoption.toString(), adoption is ForeignPartialAddPlan.Adoption.Renamed)
        assertTrue(File(dest, "Film/film.mkv").isFile)
        Thread.sleep(500)
        val queued = requireNotNull(engine.status(hash))
        assertTrue("Adoption never starts the transfer", queued.stopped)
        assertEquals("No piece is claimed before the check runs", 0L, queued.doneBytes)
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        val end = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < end && engine.status(hash)?.doneBytes != 5L * pieceSize) Thread.sleep(100)
        assertEquals(5L * pieceSize, engine.status(hash)?.doneBytes)
        assertEquals(0L, engine.status(hash)?.payloadDownloadedBytes)
    }

    @Test fun runningJobIsNeverOfferedOrRenamed() {
        val (engine, hash, dest) = setup()
        File(dest, "Film").mkdirs()
        File(dest, "Film/film.mkv.!qB").writeBytes(data.copyOf(pieceSize))
        val offer = requireNotNull(engine.foreignPartialOffer(hash))
        assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
        assertNull(engine.foreignPartialOffer(hash))
        assertTrue(engine.adoptForeignPartialsForStart(hash, offer) is ForeignPartialAddPlan.Adoption.Refused)
        assertTrue(File(dest, "Film/film.mkv.!qB").isFile)
    }
}
