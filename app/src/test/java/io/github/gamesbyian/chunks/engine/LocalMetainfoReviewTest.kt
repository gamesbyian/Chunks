package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.EngineLocalDetailsPort
import io.github.gamesbyian.chunks.LocalCrossSeedComparison
import io.github.gamesbyian.chunks.LocalDetailsPort
import io.github.gamesbyian.chunks.SharedTorrentDocument
import io.github.gamesbyian.chunks.model.MetainfoReview
import io.github.gamesbyian.chunks.model.MetainfoShareCopy
import io.github.gamesbyian.chunks.model.metainfoShareCopyLines
import io.github.gamesbyian.chunks.model.metainfoReviewLines
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import java.io.File
import java.io.FilterInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.Entry
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.Vectors

/**
 * F08.13 against real libtorrent: the review of a private transfer's definition, read back from the engine, names
 * its tracker hosts and private flag but never a tracker path, query or passkey. The transfer stays stopped, so no
 * tracker is ever contacted.
 */
class LocalMetainfoReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { it.close() } }

    private val passkey = "a1b2c3d4e5f60718293a4b5c6d7e8f90"

    private fun privateTorrent(): Pair<ByteArray, File> {
        val root = File(temp.newFolder("seed"), "payload").apply { mkdirs() }
        File(root, "a.bin").writeBytes(ByteArray(300 * 1024).also { Random(41).nextBytes(it) })
        File(root, "b.bin").writeBytes(ByteArray(100 * 1024).also { Random(42).nextBytes(it) })
        val bytes = TorrentBuilder().path(root).pieceSize(64 * 1024).flags(TorrentBuilder.V1_ONLY)
            .addTracker("https://tracker.example.org/$passkey/announce", 0)
            .addTracker("udp://backup.example.net:6969/announce?passkey=$passkey", 1)
            .addUrlSeed("https://seed.example.org/$passkey/payload/")
            .comment("Downloaded from https://tracker.example.org/details?id=7&passkey=$passkey")
            .setPrivate(true).generate().entry().bencode()
        return bytes to requireNotNull(root.parentFile)
    }

    private fun publicComparisonDefinition(torrent: ByteArray, rootName: String? = null): ByteArray {
        // Keep the declared order and piece hashes from the real definition.
        // Scanning a copied folder can enumerate its members in a different order.
        val original = Entry.bdecode(torrent)
        val info = requireNotNull(original.dictionary()["info"])
        info.dictionary()["private"] = Entry(0L)
        if (rootName != null) info.dictionary()["name"] = Entry(rootName)
        return Entry.fromMap(mapOf("info" to info)).bencode()
    }

    @Test fun thePrivateDefinitionShowsHostsAndPrivacyButNeverThePasskey() {
        val (torrent, save) = privateTorrent()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(torrent, save) as LocalAddResult.AddedStopped).status.infoHash
        val review = MetainfoReview.of(engine.exportTorrentFile(hash), hash)
        assertTrue(review is MetainfoReview.Reviewed)
        val p = (review as MetainfoReview.Reviewed).preview
        val fresh = requireNotNull(engine.exportTorrentFile(hash))
        val link = requireNotNull(review.sensitiveMagnet(fresh))
        val params = link.substringAfter('?').split('&').groupBy({ it.substringBefore('=') },
            { java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") })
        assertEquals(listOf("urn:btih:$hash"), params["xt"])
        assertEquals(setOf("https://tracker.example.org/$passkey/announce",
            "udp://backup.example.net:6969/announce?passkey=$passkey"), params["tr"]?.toSet())
        assertEquals(listOf("https://seed.example.org/$passkey/payload/"), params["ws"])
        assertFalse(requireNotNull(review.disclosure).contains(passkey))
        val replaced = fresh.toString(Charsets.ISO_8859_1).replace(passkey, "0".repeat(passkey.length))
            .toByteArray(Charsets.ISO_8859_1)
        assertEquals(hash, TorrentMetainfoReader.preview(replaced).infoHashV1)
        assertTrue(review.sensitiveMagnet(replaced) == null)
        assertTrue(p.isPrivate)
        assertEquals(2, p.fileCount)
        assertEquals(400L * 1024, p.sizeBytes)
        val lines = metainfoReviewLines(review)
        val all = lines.joinToString("\n")
        assertFalse("no passkey in any line", all.contains(passkey, ignoreCase = true))
        assertFalse("no tracker path", all.contains("/announce"))
        assertFalse("no scheme or port", all.contains("udp://") || all.contains("https://") || all.contains("6969"))
        assertTrue(lines.contains("Trackers: 2 addresses on 2 hosts: tracker.example.org, backup.example.net."))
        assertTrue(lines.any { it.startsWith("Private: yes.") })
        assertTrue(lines.contains("Info hash (v1): $hash"))
        assertTrue(lines.contains("Piece size 64.0 KiB, 7 pieces."))
        assertEquals("This review shared, saved and changed nothing.", lines.last())
        assertTrue("still stopped: nothing was started or announced", requireNotNull(engine.status(hash)).stopped)
        assertEquals(MetainfoReview.NotAvailable, MetainfoReview.of(engine.exportTorrentFile("00".repeat(20)), "00".repeat(20)))
        println("CHUNKS_METAINFO_REVIEW: private=${p.isPrivate} hosts=${p.trackerHosts.size} passkey_shown=false")
    }

    @Test fun anotherTransfersDefinitionIsNeverShownAsThisOne() {
        val (torrent, _) = privateTorrent()
        assertEquals(MetainfoReview.IdentityMismatch, MetainfoReview.of(torrent, "ff".repeat(20)))
        assertEquals(MetainfoReview.Unsupported, MetainfoReview.of("not bencode".toByteArray(), "ff".repeat(20)))
        assertEquals(listOf("No complete .torrent definition is held for this transfer yet. " +
            "A magnet shows one once its metadata arrives."), metainfoReviewLines(MetainfoReview.of(null, "ff".repeat(20))))
    }

    @Test fun aPublicTrackerlessDefinitionSaysSo() {
        val root = File(temp.newFolder("pub"), "one.bin").apply { writeBytes(ByteArray(20_000).also { Random(5).nextBytes(it) }) }
        val bytes = TorrentBuilder().path(root).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val hash = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(bytes).infoHashV1
        val lines = metainfoReviewLines(MetainfoReview.of(bytes, hash))
        assertTrue(lines.contains("Trackers: none in the definition."))
        assertTrue(lines.any { it.startsWith("Private: no.") })
        assertTrue(lines.contains("1 file, ${io.github.gamesbyian.chunks.model.Units.bytes(20_000)} in total."))
        assertTrue(lines.contains("Piece size 16.0 KiB, 2 pieces."))
    }

    @Test fun pureComparisonSharingPreservesExactLayersAndStripsAllOuterAddresses() {
        val root = temp.newFolder("share")
        val payload = File(root, "show").apply { check(mkdir()) }
        File(payload, "first").writeBytes(ByteArray(40_001).also { Random(71).nextBytes(it) })
        File(payload, "second").writeBytes(ByteArray(98_439).also { Random(73).nextBytes(it) })
        for (pure in listOf(false, true)) for (privateFlag in listOf(false, true)) {
            val bytes = TorrentBuilder().path(payload).pieceSize(32_768)
                .apply { if (pure) flags(TorrentBuilder.V2_ONLY) }
                .addTracker("https://tracker.example.org/SECRET722/announce", 0)
                .addUrlSeed("https://seed.example.org/SECRET722/payload/")
                .comment("SECRET722").setPrivate(privateFlag).generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(bytes).identity
            val result = TorrentMetainfoReader.trackerlessV2Copy(bytes, id)
            assertTrue(bytes.toString(Charsets.ISO_8859_1).contains("SECRET722"))
            assertFalse(result.toString(Charsets.ISO_8859_1).contains("SECRET722"))
            val preview = TorrentMetainfoReader.reviewLocalFile(result)
            assertEquals(id, preview.identity)
            assertEquals(privateFlag, preview.isPrivate)
            assertEquals(0, preview.trackerCount)
            assertEquals(id, LocalResumeIdentity.read(org.libtorrent4j.TorrentInfo.bdecode(result)))
            assertArrayEquals(result, TorrentMetainfoReader.trackerlessV2Copy(result, id))
            val full = requireNotNull(id.v2)
            val wrong = id.copy(v2 = full.dropLast(1) + if (full.last() == 'a') "b" else "a")
            assertTrue(runCatching { TorrentMetainfoReader.trackerlessV2Copy(bytes, wrong) }.isFailure)
            val broken = result.copyOf().apply { this[lastIndex - 2] = this[lastIndex - 2].inc() }
            assertTrue(runCatching { TorrentMetainfoReader.trackerlessV2Copy(broken, id) }.isFailure)
        }
    }

    @Test fun pureComparisonUsesExactIdentitiesAndCheckedCandidateLayers() {
        val root = temp.newFolder("pure-cross")
        val bytes = ByteArray(65_537).also { java.util.Random(17).nextBytes(it) }
        val file = File(root, "title.bin").apply { writeBytes(bytes) }
        val v1 = TorrentBuilder().path(file).pieceSize(16_384).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val hash = TorrentMetainfoReader.preview(v1).infoHashV1
        val port = newStoppedPort(v1, root)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val renamed = temp.newFile("renamed.bin").apply { writeBytes(bytes) }
        val pure = TorrentBuilder().path(renamed).pieceSize(32_768).flags(TorrentBuilder.V2_ONLY).generate().entry().bencode()
        val candidate = SharedTorrentDocument.comparisonStream(pure.inputStream())
        val report = LocalCrossSeedComparison.compareReport(port, hash, source, candidate)
        val ticket = requireNotNull(report.verification)
        assertTrue(ticket.mappingRequired)
        fun compare(data: ByteArray): LocalCrossSeedComparison.Verification {
            val pieces = ticket.accumulator()
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(data).toHexString()
            assertTrue(LocalCrossSeedComparison.consumeV2Member(data.inputStream(), ticket.candidateMembers.single(),
                sha, pieces, requireNotNull(ticket.candidateV2), 0) { false })
            return pieces.finish()
        }
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, compare(bytes))
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, compare(bytes.copyOf().apply { this[lastIndex]++ }))
        val id = candidate.preview.identity
        val locator = id.legacyLocator()
        var binding = id
        val local = object : LocalDetailsPort by port {
            override fun status(infoHash: String) = port.status(hash)?.copy(infoHash = locator, verifiedV2Identity = binding)
            override fun comparisonMetainfo(infoHash: String) = pure.copyOf()
        }
        val reviewed = requireNotNull(LocalCrossSeedComparison.capture(local, locator))
        assertEquals(LocalCrossSeedComparison.Result.SAME_TORRENT,
            LocalCrossSeedComparison.compare(local, locator, reviewed, candidate))
        val digest = requireNotNull(id.v2)
        binding = id.copy(v2 = digest.dropLast(1) + if (digest.last() == '0') "1" else "0")
        assertEquals(LocalCrossSeedComparison.Result.SOURCE_CHANGED,
            LocalCrossSeedComparison.compare(local, locator, reviewed, candidate))
        val changed = requireNotNull(LocalCrossSeedComparison.capture(local, locator))
        assertEquals(LocalCrossSeedComparison.Result.SOURCE_UNAVAILABLE,
            LocalCrossSeedComparison.compare(local, locator, changed, candidate))
        candidate.bytes.fill(0)
        assertEquals(LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE,
            LocalCrossSeedComparison.compare(port, hash, source, candidate))
    }

    @Test fun hybridCandidateChecksVirtualPaddingAndEveryPayloadOrdinal() {
        val original = requireNotNull(javaClass.getResourceAsStream("/bep52/hybrid.torrent")).use { it.readBytes() }
        val data = listOf("abc".toByteArray(), ByteArray(65_537) { (it % 251).toByte() })
        fun check(bytes: ByteArray): LocalCrossSeedComparison.Verification {
            val preview = TorrentMetainfoReader.reviewForAdd(bytes)
            val hybrid = TorrentMetainfoReader.inspectV2(bytes)
            val pieces = LocalCrossSeedComparison.PieceAccumulator(preview.sizeBytes, preview.pieceLength.toInt(),
                TorrentMetainfoReader.reviewedPieceHashes(bytes, preview))
            var ordinal = 0
            for (member in preview.files) {
                if (member.padding) {
                    assertTrue(LocalCrossSeedComparison.consumePadding(member.sizeBytes, pieces,
                        ByteArray(513) { 1 }) { false })
                } else {
                    val payload = data[ordinal]
                    val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
                    assertTrue(LocalCrossSeedComparison.consumeV2Member(payload.inputStream(), member, sha,
                        pieces, hybrid, ordinal++) { false })
                }
            }
            assertEquals(data.size, ordinal)
            return pieces.finish()
        }
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, check(original))
        val marker = "6:pieces80:"
        val start = original.toString(Charsets.ISO_8859_1).indexOf(marker)
        assertTrue(start >= 0)
        val unpadded = original.copyOf()
        java.security.MessageDigest.getInstance("SHA-1").digest(data.first()).copyInto(unpadded, start + marker.length)
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, check(unpadded))
    }

    @Test fun hybridCandidateRequiresAMatchingMerkleRootEvenWithMatchingV1Signatures() {
        val root = temp.newFolder("candidate")
        val data = File(root, "sample.bin")
        for (length in listOf(12_345, 50_001)) {
            val payload = ByteArray(length) { (it % 97).toByte() }
            data.writeBytes(payload)
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
            val hybrid = TorrentBuilder().path(data).pieceSize(32768).generate().entry().bencode()
            val v1 = TorrentBuilder().path(data).pieceSize(32768).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val hash = TorrentMetainfoReader.preview(v1).infoHashV1
            val port = newStoppedPort(v1, root)
            val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
            fun checkCandidate(bytes: ByteArray): LocalCrossSeedComparison.Verification {
                val candidate = SharedTorrentDocument.readStream(bytes.inputStream())
                val report = LocalCrossSeedComparison.compareReport(port, hash, source, candidate)
                val ticket = requireNotNull(report.verification) { report.result.name }
                val pieces = LocalCrossSeedComparison.PieceAccumulator(ticket.length, ticket.pieceLength, ticket.hashes)
                val member = ticket.candidateMembers.single()
                val definition = requireNotNull(ticket.candidateV2)
                assertTrue(LocalCrossSeedComparison.consumeV2Member(payload.inputStream(), member, sha, pieces,
                    definition, 0) { false })
                return pieces.finish()
            }
            assertEquals(LocalCrossSeedComparison.Verification.MATCH, checkCandidate(hybrid))
            if (length < 16_384) {
                // A structurally valid single-piece root can still lie about the actual bytes.
                val marker = "11:pieces root32:"
                val offset = hybrid.toString(Charsets.ISO_8859_1).indexOf(marker)
                assertTrue(offset >= 0)
                val changed = hybrid.copyOf()
                val at = offset + marker.length
                changed[at] = (changed[at].toInt() xor 1).toByte()
                assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, checkCandidate(changed))
            }
            assertTrue(requireNotNull(port.status(hash)).stopped)
        }
    }

    @Test fun aVerifiedHybridSourceCanReviewAV1CandidateOnlyWhileBothDigestsMatch() {
        val root = temp.newFolder("hybrid-comparison")
        val data = File(root, "episode.bin").apply { writeBytes(ByteArray(50_001) { (it % 97).toByte() }) }
        val hybrid = TorrentBuilder().path(data).pieceSize(16384).generate().entry().bencode()
        val v1 = TorrentBuilder().path(data).pieceSize(16384).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val identity = requireNotNull(TorrentMetainfoReader.reviewForAdd(hybrid).hybridIdentity())
        val hash = requireNotNull(identity.v1)
        // Simulate the durable Android binding over a live stopped desktop handle.
        val native = newStoppedPort(hybrid, root)
        var binding: io.github.gamesbyian.chunks.model.TorrentIdentity? = identity
        var unresolved = true
        val port = object : LocalDetailsPort by native {
            override fun status(infoHash: String) = native.status(infoHash)?.copy(verifiedV2Identity = binding,
                identityUnresolved = unresolved)
            override fun comparisonMetainfo(infoHash: String) = hybrid.copyOf()
        }
        assertTrue(LocalCrossSeedComparison.capture(port, hash) == null)
        unresolved = false
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val candidate = SharedTorrentDocument.readStream(v1.inputStream())
        val report = LocalCrossSeedComparison.compareReport(port, hash, source, candidate)
        assertEquals(LocalCrossSeedComparison.Result.MATCHING_LAYOUT, report.result)
        assertTrue(report.verification != null)
        assertEquals(LocalCrossSeedComparison.Result.SAME_TORRENT,
            LocalCrossSeedComparison.compare(port, hash, source, SharedTorrentDocument.readStream(hybrid.inputStream())))
        binding = identity.copy(v2 = "b".repeat(64))
        assertEquals(LocalCrossSeedComparison.Result.SOURCE_CHANGED,
            LocalCrossSeedComparison.compare(port, hash, source, candidate))
        val mismatched = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        assertEquals(LocalCrossSeedComparison.Result.SOURCE_UNAVAILABLE,
            LocalCrossSeedComparison.compare(port, hash, mismatched, candidate))
        binding = null
        assertFalse(source.current(port.status(hash)))
        assertTrue(requireNotNull(native.status(hash)).stopped)
    }

    @Test fun comparesImportedDefinitionsAgainstTheExactStoppedNativeRegistration() = runBlocking<Unit> {
        val (torrent, save) = privateTorrent()
        val payload = File(save, "payload")
        val originalBytes = File(payload, "a.bin").readBytes()
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(torrent, save) as LocalAddResult.AddedStopped).status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))

        fun imported(root: File, pieceLength: Int = 64 * 1024) = TorrentBuilder().path(root).pieceSize(pieceLength)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        fun compare(bytes: ByteArray) = LocalCrossSeedComparison.compare(port, hash, source,
            SharedTorrentDocument.readStream(bytes.inputStream()))

        assertEquals(LocalCrossSeedComparison.Result.SAME_TORRENT, compare(torrent))
        val sameLayout = publicComparisonDefinition(torrent)
        assertEquals(LocalCrossSeedComparison.Result.MATCHING_LAYOUT, compare(sameLayout))
        var reads = 0
        val tooMany = LocalCrossSeedComparison.compareBatch({ port }, hash, source,
            LocalCrossSeedComparison.MAX_BATCH_CANDIDATES + 1) { error("Must not read") }
        assertEquals(LocalCrossSeedComparison.Batch.TooMany, tooMany)
        val batch = LocalCrossSeedComparison.compareBatch({ port }, hash, source, 3) { index ->
            reads++
            when (index) {
                0 -> SharedTorrentDocument.readStream(torrent.inputStream())
                1 -> throw java.io.IOException("Invalid disposable document")
                else -> SharedTorrentDocument.readStream(sameLayout.inputStream())
            }
        } as LocalCrossSeedComparison.Batch.Compared
        assertEquals(3, reads)
        assertEquals(listOf(1, 2, 3), batch.candidates.map { it.ordinal })
        assertEquals(listOf(LocalCrossSeedComparison.Result.SAME_TORRENT,
            LocalCrossSeedComparison.Result.DOCUMENT_UNAVAILABLE, LocalCrossSeedComparison.Result.MATCHING_LAYOUT),
            batch.candidates.map { it.report.result })
        assertEquals(null, batch.candidates[1].name)
        assertEquals(null, batch.candidates[1].report.verification)
        assertTrue(batch.candidates[2].report.verification != null)
        assertEquals(LocalCrossSeedComparison.Batch.Cancelled,
            LocalCrossSeedComparison.compareBatch({ port }, hash, source, 2, cancelled = { true }) { error("Must not read") })
        val renamedDefinition = SharedTorrentDocument.readStream(publicComparisonDefinition(torrent,
            rootName = "different-root").inputStream())
        assertEquals(LocalCrossSeedComparison.Result.MAPPING_NEEDED, compare(renamedDefinition.bytes))
        val report = LocalCrossSeedComparison.compareReport(port, hash, source, renamedDefinition)
        val selectedLayout = requireNotNull(report.selected)
        val importedLayout = requireNotNull(report.imported)
        assertTrue(selectedLayout.privateTorrent)
        assertFalse(importedLayout.privateTorrent)
        // TorrentBuilder may order files differently or include padding. Verify the
        // actual declared order and cumulative offsets rather than filesystem order.
        fun assertLayout(summary: LocalCrossSeedComparison.LayoutSummary,
                         definition: ByteArray, rootName: String) {
            val declared = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(definition)
            assertEquals(declared.fileCount, summary.fileCount)
            assertEquals(declared.sizeBytes, summary.totalBytes)
            assertEquals(declared.pieceLength, summary.pieceLength)
            assertEquals(declared.files.map { it.path }, summary.rows.map { it.path })
            assertEquals(declared.files.map { it.sizeBytes }, summary.rows.map { it.length })
            assertEquals(declared.files.map { it.padding }, summary.rows.map { it.padding })
            var offset = 0L
            for (row in summary.rows) {
                assertEquals(offset, row.offset)
                offset += row.length
            }
            assertEquals(summary.totalBytes, offset)
            assertEquals(mapOf("$rootName/a.bin" to 300L * 1024, "$rootName/b.bin" to 100L * 1024),
                summary.rows.filterNot { it.padding }.associate { it.path to it.length })
        }
        assertLayout(selectedLayout, torrent, "payload")
        assertLayout(importedLayout, renamedDefinition.bytes, "different-root")
        val mapping = requireNotNull(report.verification)
        assertTrue(mapping.mappingRequired)
        assertEquals(selectedLayout.rows.map { it.path }, mapping.members.map { it.path })
        assertEquals(importedLayout.rows.map { it.path }, mapping.candidateMembers.map { it.path })
        assertFalse(mapping.toString().contains("payload"))
        assertFalse(report.toString().contains("payload"))
        assertFalse(selectedLayout.toString().contains("payload"))
        assertFalse(selectedLayout.rows.first().toString().contains("payload"))
        assertEquals(LocalCrossSeedComparison.Result.DIFFERENT_PIECE_LENGTH, compare(imported(payload, 32 * 1024)))
        val changed = Entry.bdecode(sameLayout)
        val pieceHashes = TorrentMetainfoReader.v1PieceLayout(sameLayout).digests.also { it[0] = it[0].inc() }
        requireNotNull(changed.dictionary()["info"]).swig().set("pieces", Vectors.bytes2byte_vector(pieceHashes))
        assertEquals(LocalCrossSeedComparison.Result.DIFFERENT_PAYLOAD, compare(changed.bencode()))
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.status(hash)).stopped)
        assertArrayEquals(originalBytes, File(payload, "a.bin").readBytes())

        engine.close()
        engines.remove(engine)
        val restarted = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val replacement = restarted.addStopped(torrent, save) as LocalAddResult.AddedStopped
        assertEquals(hash, replacement.status.infoHash)
        val staleReport = LocalCrossSeedComparison.compareReport(EngineLocalDetailsPort(restarted), hash, source,
            SharedTorrentDocument.readStream(sameLayout.inputStream()))
        assertEquals(LocalCrossSeedComparison.Result.SOURCE_CHANGED, staleReport.result)
        assertEquals(LocalCrossSeedComparison.Batch.SourceChanged, LocalCrossSeedComparison.compareBatch(
            { EngineLocalDetailsPort(restarted) }, hash, source, 2) { error("Stale source must not read") })
        assertEquals(null, staleReport.selected)
        assertEquals(null, staleReport.imported)
        assertEquals(LocalCrossSeedComparison.Verification.CHANGED,
            LocalCrossSeedComparison.verify(EngineLocalDetailsPort(restarted), hash, mapping))
        assertArrayEquals(originalBytes, File(payload, "a.bin").readBytes())
        println("CHUNKS_LOCAL_CROSS_SEED_DEFINITIONS layouts=true changed_bytes=true old_registration_refused=true")
    }

    @Test fun batchDiscardsCompletedCandidateWhenTheLiveRegistrationChanges() = runBlocking<Unit> {
        val fixture = batchFixture()
        val replacement = newStoppedPort(fixture.torrent, fixture.place)
        val earlier = requireNotNull(fixture.port.status(fixture.hash))
        val later = requireNotNull(replacement.status(fixture.hash))
        assertEquals(earlier.infoHash, later.infoHash)
        assertEquals(earlier.savePath, later.savePath)
        assertFalse(earlier.nativeReviewToken == later.nativeReviewToken)
        var livePort = fixture.port
        val opened = mutableListOf<Int>()
        val result = LocalCrossSeedComparison.compareBatch({ livePort }, fixture.hash, fixture.source, 3) { index ->
            opened += index
            if (index == 1) livePort = replacement
            fixture.candidate()
        }
        // The old port still serves the stopped job and could otherwise let the scan finish.
        assertEquals(earlier.nativeReviewToken, fixture.port.status(fixture.hash)?.nativeReviewToken)
        assertEquals(LocalCrossSeedComparison.Batch.SourceChanged, result)
        assertEquals(listOf(0, 1), opened)
    }

    @Test fun batchDiscardsCompletedCandidateWhenOnlyThePlaceChanges() = runBlocking<Unit> {
        val fixture = batchFixture()
        val newPlace = temp.newFolder("other-place").absolutePath
        var placeChanged = false
        val port = object : LocalDetailsPort by fixture.port {
            override fun status(infoHash: String) = fixture.port.status(infoHash)?.let { status ->
                if (placeChanged) status.copy(savePath = newPlace) else status
            }
        }
        val opened = mutableListOf<Int>()
        val result = LocalCrossSeedComparison.compareBatch({ port }, fixture.hash, fixture.source, 3) { index ->
            opened += index
            if (index == 1) placeChanged = true
            fixture.candidate()
        }
        assertEquals(LocalCrossSeedComparison.Batch.SourceChanged, result)
        assertEquals(listOf(0, 1), opened)
    }

    @Test fun cancellingAfterAReadSkipsItsComparisonAndAnyLaterOpen() = runBlocking<Unit> {
        val fixture = batchFixture()
        var metainfoReads = 0
        val port = object : LocalDetailsPort by fixture.port {
            override fun comparisonMetainfo(infoHash: String): ByteArray? {
                metainfoReads++
                return fixture.port.comparisonMetainfo(infoHash)
            }
        }
        var cancelled = false
        val opened = mutableListOf<Int>()
        val result = LocalCrossSeedComparison.compareBatch({ port }, fixture.hash, fixture.source, 3,
            cancelled = { cancelled }) { index ->
            opened += index
            fixture.candidate().also { if (index == 1) cancelled = true }
        }
        assertEquals(LocalCrossSeedComparison.Batch.Cancelled, result)
        assertEquals(listOf(0, 1), opened)
        assertEquals(1, metainfoReads)
    }

    @Test fun disposingBatchScopeWhileReadIsBlockedClosesItWithoutComparingOrPublishing() = runBlocking {
        val fixture = batchFixture()
        val enteredRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        var closed = false
        var metainfoReads = 0
        val port = object : LocalDetailsPort by fixture.port {
            override fun comparisonMetainfo(infoHash: String): ByteArray? {
                metainfoReads++
                return fixture.port.comparisonMetainfo(infoHash)
            }
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]))
        val opened = mutableListOf<Int>()
        var published: LocalCrossSeedComparison.Batch? = null
        val batchJob = scope.launch {
            published = LocalCrossSeedComparison.compareSelectedBatch({ port }, fixture.hash, fixture.source, 2) { index ->
                opened += index
                SharedTorrentDocument.readStream(object : FilterInputStream(fixture.candidateBytes.inputStream()) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        enteredRead.countDown()
                        assertTrue("The test must release the blocked read", releaseRead.await(10, TimeUnit.SECONDS))
                        return super.read(buffer, offset, length)
                    }

                    override fun close() {
                        super.close()
                        closed = true
                    }
                })
            }
        }
        try {
            assertTrue(withContext(Dispatchers.IO) { enteredRead.await(10, TimeUnit.SECONDS) })
        } finally {
            // rememberCoroutineScope cancels the owner when Details leaves composition.
            scope.cancel()
            releaseRead.countDown()
            batchJob.join()
        }
        assertTrue(batchJob.isCancelled)
        assertTrue(closed)
        assertEquals(listOf(0), opened)
        assertEquals(0, metainfoReads)
        assertEquals(null, published)
    }

    private class BatchFixture(val torrent: ByteArray, val place: File, val port: LocalDetailsPort,
                               val hash: String, val source: LocalCrossSeedComparison.Source,
                               val candidateBytes: ByteArray) {
        fun candidate() = SharedTorrentDocument.readStream(candidateBytes.inputStream())
    }

    private fun batchFixture(): BatchFixture {
        val (torrent, place) = privateTorrent()
        val port = newStoppedPort(torrent, place)
        val hash = requireNotNull(TorrentMetainfoReader.preview(torrent).infoHashV1)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        val candidate = publicComparisonDefinition(torrent)
        val positive = LocalCrossSeedComparison.compareReport(port, hash, source,
            SharedTorrentDocument.readStream(candidate.inputStream()))
        assertEquals(LocalCrossSeedComparison.Result.MATCHING_LAYOUT, positive.result)
        requireNotNull(positive.verification)
        return BatchFixture(torrent, place, port, hash, source, candidate)
    }

    private fun newStoppedPort(torrent: ByteArray, place: File): LocalDetailsPort {
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        engines += engine
        engine.start()
        assertTrue(engine.addStopped(torrent, place) is LocalAddResult.AddedStopped)
        return EngineLocalDetailsPort(engine)
    }

    @Test fun ordinalMappingRefusesSplitJoinChangedPaddingAndReorderedLengths() {
        fun member(path: String, length: Long, padding: Boolean = false) =
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile(path, length, padding)
        val source = listOf(member("old/a", 10), member("old/pad", 6, true), member("old/b", 7))
        val renamed = listOf(member("new/a", 10), member("new/pad", 6, true), member("new/b", 7))
        assertTrue(LocalCrossSeedComparison.ordinalMappingCompatible(source, renamed))
        assertFalse(LocalCrossSeedComparison.ordinalMappingCompatible(source, listOf(member("joined", 23))))
        assertFalse(LocalCrossSeedComparison.ordinalMappingCompatible(source, renamed.reversed()))
        assertFalse(LocalCrossSeedComparison.ordinalMappingCompatible(source, renamed.map { it.copy(padding = false) }))
        assertFalse(LocalCrossSeedComparison.ordinalMappingCompatible(source, listOf(member("a", 9),
            member("pad", 7, true), member("b", 7))))
    }

    @Test fun relativePathMappingRequiresCompleteExactBijectionAndAllowsCandidatePadding() {
        fun member(path: String, length: Long, padding: Boolean = false) =
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile(path, length, padding)
        val source = listOf(member("old/a/episode.bin", 10), member("old/.pad/6", 6, true),
            member("old/b/episode.bin", 7), member("old/empty", 0))
        val candidate = listOf(member("new/b/episode.bin", 7), member("new/.pad/9", 9, true),
            member("new/empty", 0), member("new/a/episode.bin", 10))
        assertEquals(listOf(1, null, 2, 0), LocalCrossSeedComparison.relativePathMapping(source, candidate))
        assertEquals(null, LocalCrossSeedComparison.relativePathMapping(source, candidate.dropLast(1)))
        assertEquals(null, LocalCrossSeedComparison.relativePathMapping(source,
            candidate.toMutableList().apply { this[3] = member("new/b/episode.bin", 7) }))
        assertEquals(null, LocalCrossSeedComparison.relativePathMapping(source,
            candidate.toMutableList().apply { this[3] = member("new/A/episode.bin", 10) }))
        assertEquals(null, LocalCrossSeedComparison.relativePathMapping(source,
            candidate.toMutableList().apply { this[3] = member("new/a/episode.bin", 11) }))
        assertEquals(null, LocalCrossSeedComparison.relativePathMapping(source,
            candidate.toMutableList().apply { this[3] = member("new/episode.bin", 10) }))
    }

    @Test fun differentPieceLengthsUseTheImportedGeometryOnlyForTheSameSingleFileLayout() {
        val save = temp.newFolder("geometry")
        val file = File(save, "same.bin").apply { writeBytes(ByteArray(95_123).also { Random(58).nextBytes(it) }) }
        val bytes = file.readBytes()
        fun definition(path: File, pieceLength: Int) = TorrentBuilder().path(path).pieceSize(pieceLength)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val original = definition(file, 16 * 1024)
        val imported = definition(file, 32 * 1024)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(original, save) as LocalAddResult.AddedStopped).status.infoHash
        val port = EngineLocalDetailsPort(engine)
        val source = requireNotNull(LocalCrossSeedComparison.capture(port, hash))
        fun report(definition: ByteArray) = LocalCrossSeedComparison.compareReport(port, hash, source,
            SharedTorrentDocument.readStream(definition.inputStream()))
        val observed = report(imported)
        assertEquals(LocalCrossSeedComparison.Result.DIFFERENT_PIECE_LENGTH, observed.result)
        val ticket = requireNotNull(observed.verification)
        assertEquals(32 * 1024, ticket.pieceLength)
        assertArrayEquals(io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.v1PieceLayout(imported).digests, ticket.hashes)
        assertTrue(LocalCrossSeedComparison.pieceHashesMatch(bytes, ticket.pieceLength, ticket.hashes))
        assertFalse(LocalCrossSeedComparison.pieceHashesMatch(bytes, 16 * 1024, ticket.hashes))
        val renamed = File(temp.newFolder("different-name"), "other.bin").apply { writeBytes(bytes) }
        assertEquals(null, report(definition(renamed, 32 * 1024)).verification)
        val resized = File(temp.newFolder("different-size"), file.name).apply { writeBytes(bytes.copyOf(bytes.size - 1)) }
        assertEquals(null, report(definition(resized, 32 * 1024)).verification)
        val altered = File(temp.newFolder("different-bytes"), file.name).apply {
            writeBytes(bytes.copyOf().also { it[it.lastIndex] = it[it.lastIndex].inc() })
        }
        assertEquals(null, report(definition(altered, 16 * 1024)).verification)
        val multi = File(temp.newFolder("multi-geometry"), "same.bin").apply { mkdirs() }
        File(multi, "a").writeBytes(bytes.copyOfRange(0, 30_000))
        File(multi, "b").writeBytes(bytes.copyOfRange(30_000, bytes.size))
        // The same bytes split into two files are only a proposal for a full check.
        val split = report(definition(multi, 32 * 1024))
        assertEquals(LocalCrossSeedComparison.Result.RECUT_LAYOUT, split.result)
        val cuts = requireNotNull(split.verification).parts().map { it.single() }
        assertEquals(split.verification!!.candidateMembers.map { it.sizeBytes }, cuts.map { it.length })
        assertEquals(listOf(0L, cuts[0].length), cuts.map { it.offset })
        assertEquals(setOf(30_000L, 65_123L), cuts.map { it.length }.toSet())
        assertEquals(listOf(hash), engine.completeIdentityInventory())
        assertTrue(requireNotNull(engine.status(hash)).stopped)
        assertArrayEquals(bytes, file.readBytes())
    }

    @Test fun independentPieceComparisonChecksEveryPieceIncludingShortFinalPiece() {
        val bytes = ByteArray(95_000).also { Random(55).nextBytes(it) }
        val file = File(temp.newFolder("piece-check"), "single.bin").apply { writeBytes(bytes) }
        val definition = TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(definition)
        val hashes = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.v1PieceLayout(definition).digests
        val length = preview.pieceLength.toInt()
        assertTrue(LocalCrossSeedComparison.pieceHashesMatch(bytes, length, hashes))
        for (index in listOf(0, length, bytes.lastIndex)) {
            val changed = bytes.copyOf().also { it[index] = it[index].inc() }
            assertFalse(LocalCrossSeedComparison.pieceHashesMatch(changed, length, hashes))
        }
        assertFalse(LocalCrossSeedComparison.pieceHashesMatch(bytes.copyOf(bytes.size - 1), length, hashes))
        assertFalse(LocalCrossSeedComparison.pieceHashesMatch(bytes, length, hashes.copyOf(hashes.size - 20)))
        assertFalse(LocalCrossSeedComparison.pieceHashesMatch(bytes, 0, hashes))
    }

    @Test fun streamingPieceCheckBindsLargeShortReadsToPinnedDigestAndRejectsUnstableInput() {
        val bytes = ByteArray(9 * 1024 * 1024 + 123).also { Random(56).nextBytes(it) }
        val file = File(temp.newFolder("stream-piece-check"), "large.bin").apply { writeBytes(bytes) }
        val definition = TorrentBuilder().path(file).pieceSize(256 * 1024).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.preview(definition)
        val hashes = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.v1PieceLayout(definition).digests
        fun sha256(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val pinned = sha256(bytes)
        val length = bytes.size.toLong()
        val pieceLength = preview.pieceLength.toInt()
        val shortReads = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                super.read(b, off, minOf(len, 4093))
        }
        assertEquals(LocalCrossSeedComparison.Verification.MATCH,
            LocalCrossSeedComparison.verifyPieceStream(shortReads, length, pieceLength, hashes, pinned))
        val changed = bytes.copyOf().also { it[it.lastIndex] = it[it.lastIndex].inc() }
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH,
            LocalCrossSeedComparison.verifyPieceStream(changed.inputStream(), length, pieceLength, hashes, sha256(changed)))
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream(changed.inputStream(), length, pieceLength, hashes, pinned))
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream(bytes.inputStream(), length, pieceLength, hashes, "00".repeat(32)))
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream(bytes.copyOf(bytes.size - 1).inputStream(), length, pieceLength, hashes, pinned))
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream((bytes + byteArrayOf(0)).inputStream(), length, pieceLength, hashes, pinned))
        val stalled = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream(stalled, length, pieceLength, hashes, pinned))
        var checks = 0
        assertEquals(LocalCrossSeedComparison.Verification.CANCELLED,
            LocalCrossSeedComparison.verifyPieceStream(bytes.inputStream(), length, pieceLength, hashes, pinned) { ++checks > 4 })
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE,
            LocalCrossSeedComparison.verifyPieceStream(bytes.inputStream(), Long.MAX_VALUE, pieceLength, hashes, pinned))
    }

    @Test fun pieceAccumulatorCarriesAnUnalignedPieceAcrossMembersIncludingAnEmptyFile() {
        val first = ByteArray(9_001).also { Random(61).nextBytes(it) }
        val second = ByteArray(20_123).also { Random(62).nextBytes(it) }
        val bytes = first + second
        val pieceLength = 16 * 1024
        val hashes = bytes.asList().chunked(pieceLength).flatMap { chunk ->
            java.security.MessageDigest.getInstance("SHA-1").digest(chunk.toByteArray()).asList()
        }.toByteArray()
        fun sha256(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        fun check(members: List<ByteArray>): LocalCrossSeedComparison.Verification {
            val pieces = LocalCrossSeedComparison.PieceAccumulator(bytes.size.toLong(), pieceLength, hashes)
            for (member in members) assertTrue(LocalCrossSeedComparison.consumeMember(member.inputStream(),
                member.size.toLong(), sha256(member), pieces, ByteArray(4093)) { false })
            return pieces.finish()
        }
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, check(listOf(first, byteArrayOf(), second)))
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, check(listOf(second, byteArrayOf(), first)))
        val corrupted = second.copyOf().also { it[0] = it[0].inc() }
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, check(listOf(first, byteArrayOf(), corrupted)))
        val incomplete = LocalCrossSeedComparison.PieceAccumulator(bytes.size.toLong(), pieceLength, hashes)
        assertTrue(LocalCrossSeedComparison.consumeMember(first.inputStream(), first.size.toLong(),
            sha256(first), incomplete, ByteArray(4093)) { false })
        assertEquals(LocalCrossSeedComparison.Verification.UNAVAILABLE, incomplete.finish())
        val changed = LocalCrossSeedComparison.PieceAccumulator(bytes.size.toLong(), pieceLength, hashes)
        assertFalse(LocalCrossSeedComparison.consumeMember(corrupted.inputStream(), corrupted.size.toLong(),
            sha256(second), changed, ByteArray(4093)) { false })
    }

    @Test fun declaredPaddingIsZeroFilledAcrossPieceBoundariesAndNeverReusesBufferContents() {
        val first = ByteArray(9_001).also { Random(63).nextBytes(it) }
        val second = ByteArray(20_123).also { Random(64).nextBytes(it) }
        val padding = ByteArray(7_383)
        val bytes = first + padding + second
        val pieceLength = 16 * 1024
        fun hashes(data: ByteArray) = data.asList().chunked(pieceLength).flatMap { chunk ->
            java.security.MessageDigest.getInstance("SHA-1").digest(chunk.toByteArray()).asList()
        }.toByteArray()
        fun sha256(data: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(data).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        fun check(expected: ByteArray): LocalCrossSeedComparison.Verification {
            val pieces = LocalCrossSeedComparison.PieceAccumulator(bytes.size.toLong(), pieceLength, expected)
            val buffer = ByteArray(4093)
            assertTrue(LocalCrossSeedComparison.consumeMember(first.inputStream(), first.size.toLong(),
                sha256(first), pieces, buffer) { false })
            assertTrue(LocalCrossSeedComparison.consumePadding(padding.size.toLong(), pieces, buffer) { false })
            assertTrue(LocalCrossSeedComparison.consumeMember(second.inputStream(), second.size.toLong(),
                sha256(second), pieces, buffer) { false })
            return pieces.finish()
        }
        assertEquals(LocalCrossSeedComparison.Verification.MATCH, check(hashes(bytes)))
        val wrong = bytes.copyOf().also { it[first.size + 1] = 1 }
        assertEquals(LocalCrossSeedComparison.Verification.MISMATCH, check(hashes(wrong)))
        val pieces = LocalCrossSeedComparison.PieceAccumulator(bytes.size.toLong(), pieceLength, hashes(bytes))
        assertFalse(LocalCrossSeedComparison.consumePadding(7_383L, pieces, ByteArray(4093)) { true })
        assertFalse(LocalCrossSeedComparison.consumePadding(-1L, pieces, ByteArray(4093)) { false })
    }

    @Test fun definitionLayoutPreviewIsBoundedAndIncludesPaddingAndZeroLengthOffsets() {
        val files = (0 until 12).map { index ->
            io.github.gamesbyian.chunks.rpc.TorrentMetainfoFile("root/file-$index",
                if (index == 1) 0L else 17L, padding = index == 2)
        }
        val preview = io.github.gamesbyian.chunks.rpc.TorrentMetainfoPreview("root", "00".repeat(20),
            files.size, files.sumOf { it.sizeBytes }, 16_384L, files = files)
        val summary = LocalCrossSeedComparison.layoutSummary(preview)
        assertEquals(12, summary.fileCount)
        assertEquals(8, summary.rows.size)
        assertEquals(listOf(0L, 17L, 17L, 34L), summary.rows.take(4).map { it.offset })
        assertTrue(summary.rows[2].padding)
        assertFalse(summary.rows[1].padding)
        assertEquals(0L, summary.rows[1].length)
    }

    @Test fun theShareCopyKeepsTheInfoHashAndLeavesOutEveryTrackerAndPasskey() {
        val (torrent, save) = privateTorrent()
        assertTrue("the fixture really carries the passkey", String(torrent, Charsets.ISO_8859_1).contains(passkey))
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).also { it.start(); engines += it }
        val hash = (engine.addStopped(torrent, save) as LocalAddResult.AddedStopped).status.infoHash
        for ((label, source) in listOf("original file" to torrent, "engine read-back" to engine.exportTorrentFile(hash))) {
            val copy = MetainfoShareCopy.of(source, hash)
            assertTrue("$label: $copy", copy is MetainfoShareCopy.Ready)
            val ready = copy as MetainfoShareCopy.Ready
            val raw = String(ready.bytes, Charsets.ISO_8859_1)
            assertFalse("$label: no passkey anywhere in the copy", raw.contains(passkey, ignoreCase = true))
            assertFalse("$label: no tracker, web seed or comment", raw.contains("example.org") || raw.contains("example.net") ||
                raw.contains("8:announce") || raw.contains("13:announce-list") || raw.contains("8:url-list") || raw.contains("7:comment"))
            assertEquals(hash, ready.preview.infoHashV1)
            assertTrue(ready.preview.isPrivate)
            assertEquals(0, ready.preview.trackerCount)
            // Real libtorrent reads the copy as the same transfer.
            assertEquals(hash, org.libtorrent4j.TorrentInfo(ready.bytes).infoHash().toHex())
            val lines = metainfoShareCopyLines(ready)
            assertTrue(lines.any { it.startsWith("This is a private transfer.") })
            assertFalse(lines.joinToString().contains(passkey))
            assertEquals("chunks-$hash-no-trackers.torrent", MetainfoShareCopy.filename(ready.preview))
        }
        val fromFile = MetainfoShareCopy.of(torrent, hash) as MetainfoShareCopy.Ready
        assertTrue("each dropped entry is named", fromFile.droppedKeys.containsAll(listOf("announce", "announce-list", "comment", "url-list")))
        // The copy is a NEW document; the engine's own definition is unchanged.
        assertTrue(String(requireNotNull(engine.exportTorrentFile(hash)), Charsets.ISO_8859_1).contains(passkey))
        assertTrue("still stopped: nothing was started or announced", requireNotNull(engine.status(hash)).stopped)
        assertEquals(MetainfoShareCopy.IdentityMismatch, MetainfoShareCopy.of(torrent, "ff".repeat(20)))
        assertEquals(MetainfoShareCopy.NotAvailable, MetainfoShareCopy.of(null, hash))
        println("CHUNKS_METAINFO_SHARE: same_hash=true passkey_in_copy=false dropped=${fromFile.droppedKeys.size}")
    }
}
