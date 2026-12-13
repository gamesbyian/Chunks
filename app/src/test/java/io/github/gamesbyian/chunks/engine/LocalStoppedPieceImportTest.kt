package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.model.TorrentIdentity
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.*
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.torrent_flags_t

/**
 * Pinned JNI capability witness only. Both jobs are unmanaged, stopped and exclusively
 * owned by the fixture. No user job is eligible for injection on this evidence alone.
 */
class LocalStoppedPieceImportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun await(label: String, test: () -> Boolean) {
        val deadline = System.nanoTime() + 30_000_000_000
        while (!test()) {
            check(System.nanoTime() < deadline) { label }
            Thread.sleep(40)
        }
    }

    @Test fun pureV2AndHybridComparisonsRequireActualMerkleEvidenceAcrossPieceWidths() {
        DesktopLibtorrent.ensureLoaded()
        val payload = ByteArray(65_537).also { java.util.Random(44).nextBytes(it) }
        val original = temp.newFile("episode.bin").apply { writeBytes(payload) }
        fun plan(width: Int, pure: Boolean): StoppedPieceComparison {
            val definition = TorrentBuilder().path(original).pieceSize(width).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val identity = LocalResumeIdentity.read(TorrentInfo.bdecode(definition))
            return requireNotNull(StoppedPieceComparison.review(definition, identity))
        }
        val first = payload.copyOf().apply { fill(0, 32_768, size) }
        val last = payload.copyOf().apply { fill(0, 0, 32_768) }
        for (source in listOf(plan(16_384, true), plan(16_384, false))) {
            val target = plan(32_768, true)
            fun compare() = target.compare(source, first, listOf(true, true, false, false, false),
                last, listOf(false, true, true)) { false }
            assertEquals(StoppedPieceComparison.Evidence(32_769, 32_768, 32_768, listOf(0)), compare())
            last[last.lastIndex] = (last.last().toInt() xor 1).toByte()
            assertNull(compare())
            last[last.lastIndex] = payload.last()
        }
    }

    @Test fun pausedComplementaryV1PiecesSurviveSessionCloseRecheckAndRealSeeding() {
        DesktopLibtorrent.ensureLoaded()
        val payload = ByteArray(65_536).also { java.util.Random(14).nextBytes(it) }
        val original = temp.newFile("episode.bin").apply { writeBytes(payload) }
        fun definition(piece: Int) = TorrentBuilder().path(original).pieceSize(piece)
            .flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        val sourceDefinition = definition(16_384)
        val left = TorrentInfo.bdecode(sourceDefinition)
        val metainfo = definition(32_768)
        val right = TorrentInfo.bdecode(metainfo)
        assertNotEquals(left.infoHash().toHex(), right.infoHash().toHex())
        assertTrue(original.delete())
        val first = payload.copyOf().apply { fill(0, 32_768, size) }
        val last = payload.copyOf().apply { fill(0, 0, 32_768) }
        val source = File(temp.newFolder("left"), original.name).apply { writeBytes(first) }
        val target = File(temp.newFolder("right"), original.name).apply { writeBytes(last) }
        val canary = File(target.parentFile, "spare").apply { writeText("bystander") }
        val session = SessionManager(false)
        val settings = SettingsPack().listenInterfaces("127.0.0.1:0")
        settings.setEnableDht(false)
        settings.setEnableLsd(false)
        session.start(SessionParams(settings))
        fun paused(h: TorrentHandle) = h.status(TorrentHandle.QUERY_NAME).flags().and_(TorrentFlags.PAUSED).non_zero()
        fun add(info: TorrentInfo, file: File): TorrentHandle {
            val params = AddTorrentParams().apply {
                setTorrentInfo(info)
                setSavePath(file.parent)
                setFlags(torrent_flags_t().or_(TorrentFlags.PAUSED).or_(TorrentFlags.DUPLICATE_IS_ERROR))
            }
            val ec = error_code()
            val raw = session.swig().add_torrent(params.swig(), ec)
            assertEquals(0, ec.value())
            return TorrentHandle(raw).also {
                it.forceRecheck()
                it.setFlags(TorrentFlags.STOP_WHEN_READY)
                it.resume()
                await("initial recheck") { paused(it) && it.status(TorrentHandle.QUERY_NAME).progressPpm() == 500_000 }
            }
        }
        try {
            val a = add(left, source)
            val b = add(right, target)
            assertEquals(listOf(true, true, false, false), (0..3).map(a::havePiece))
            assertEquals(listOf(false, true), (0..1).map(b::havePiece))
            val sourcePlan = requireNotNull(StoppedPieceComparison.review(sourceDefinition,
                TorrentIdentity(left.infoHash().toHex(), null)))
            val targetPlan = requireNotNull(StoppedPieceComparison.review(metainfo,
                TorrentIdentity(right.infoHash().toHex(), null)))
            val sourceHave = (0..3).map(a::havePiece)
            val targetHave = (0..1).map(b::havePiece)
            val proof = targetPlan.compare(sourcePlan, source.readBytes(), sourceHave,
                target.readBytes(), targetHave) { false }
            assertEquals(StoppedPieceComparison.Evidence(32_768, 32_768, 32_768, listOf(0)), proof)
            assertNull(targetPlan.compare(sourcePlan, first.reversedArray(), sourceHave, last, targetHave) { false })
            assertNull(targetPlan.compare(sourcePlan, first, sourceHave, payload, targetHave) { false })
            assertNull(targetPlan.compare(sourcePlan, first, sourceHave, last, targetHave) { true })
            val partial = first.copyOf().apply { fill(0, 16_384, 32_768) }
            val incomplete = targetPlan.compare(sourcePlan, partial, listOf(true, false, false, false),
                last, targetHave) { false }
            assertEquals(0, requireNotNull(incomplete).compatible)
            val staged = source.inputStream().use { it.readNBytes(32_768) }
            fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) }
            for (piece in 0..1) {
                assertEquals(left.hashForPiece(piece).toHex(),
                    hash(staged.copyOfRange(piece * 16_384, (piece + 1) * 16_384)))
            }
            assertEquals(right.hashForPiece(0).toHex(), hash(staged))
            assertNotEquals(right.hashForPiece(0).toHex(), hash(staged.reversedArray()))
            assertTrue(paused(a) && paused(b))
            assertArrayEquals(last, target.readBytes())
            assertEquals(0L, b.status(TorrentHandle.QUERY_NAME).totalPayloadDownload())
            b.addPiece(0, staged)
            await("stopped native piece import") {
                assertTrue(paused(b))
                b.havePiece(0)
            }
            b.flushCache()
            await("independent target bytes") { target.readBytes().contentEquals(payload) }
            // The no-argument status() may still return the pre-injection sample.
            await("independent completion") { b.status(TorrentHandle.QUERY_NAME).progressPpm() == 1_000_000 }
            assertTrue(paused(a) && paused(b))
        } finally { session.stop() }
        assertArrayEquals(first, source.readBytes())
        assertArrayEquals(payload, target.readBytes())
        assertEquals("bystander", canary.readText())
        // Fresh handles must rediscover every piece without trusting the injection session.
        val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true)
        val receive = temp.newFolder("receiver")
        LocalTorrentEngine(config).use { seeder ->
            seeder.start()
            val added = seeder.addStopped(metainfo, target.parentFile) as LocalAddResult.AddedStopped
            val hash = added.status.infoHash
            val rechecked = seeder.recheckStopped(hash)
            assertEquals(LocalCommandOutcome.VERIFIED, rechecked.outcome)
            assertEquals(1_000_000, rechecked.status?.progressPpm)
            assertEquals(0L, rechecked.status?.payloadDownloadedBytes)
            assertEquals(LocalCommandOutcome.VERIFIED, seeder.resume(hash).outcome)
            await("seeder ready") { seeder.status(hash)?.state == LocalTransferState.SEEDING }
            LocalTorrentEngine(config).use { receiver ->
                receiver.start()
                val peer = InetSocketAddress("127.0.0.1", seeder.listenPort())
                assertTrue(receiver.addStopped(metainfo, receive, listOf(peer)) is LocalAddResult.AddedStopped)
                assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
                await("real peer payload") {
                    receiver.status(hash)?.progressPpm == 1_000_000 &&
                        (receiver.status(hash)?.payloadDownloadedBytes ?: 0) >= payload.size &&
                        (seeder.status(hash)?.payloadUploadedBytes ?: 0) >= payload.size
                }
                assertTrue(receiver.flushCompletedForLibraryRead(hash))
                assertArrayEquals(payload, File(receive, original.name).readBytes())
            }
        }
        assertArrayEquals(first, source.readBytes())
        assertEquals("bystander", canary.readText())
    }
}
