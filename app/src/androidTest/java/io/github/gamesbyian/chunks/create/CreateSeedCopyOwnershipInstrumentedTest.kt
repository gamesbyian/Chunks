package io.github.gamesbyian.chunks.create

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Disposable actual Android JNI acceptance of CREATE_NEW copy and seeding. */
@RunWith(AndroidJUnit4::class)
class CreateSeedCopyOwnershipInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun singleFileCopyIsExclusivelyWrittenAndSeededOnAndroid() {
        val root = File(context.cacheDir, "seed-copy-" + System.nanoTime())
        assertTrue(root.mkdirs())
        val payload = ByteArray(24_181) { (it % 251).toByte() }
        val existing = File(root, "episode.bin.chunks-part")
        val unrelated = byteArrayOf(10, 20, 30, 40)
        existing.writeBytes(unrelated)
        val source = TorrentMetainfoBuilder.Request("episode.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("episode.bin"), payload.size.toLong()) {
                ByteArrayInputStream(payload)
            }
        ))
        val expected = TorrentMetainfoBuilder.build(source)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        try {
            engine.start()
            val outcome = CreateSeedCopy.copyVerifyAndSeed(source, expected, root, engine)
            assertTrue("Actual Android JNI copy must seed: $outcome",
                outcome is CreateSeedCopy.Outcome.Seeding)
            assertArrayEquals(payload, File(root, "episode.bin").readBytes())
            assertArrayEquals(unrelated, existing.readBytes())
            assertFalse(Files.isSymbolicLink(File(root, "episode.bin").toPath()))
        } finally {
            engine.close()
            root.deleteRecursively() // own disposable test root only
        }
    }

    /**
     * E1/O176 on Android: a created hybrid is copied, registered through the verified BEP 52
     * path (both full digests persisted) and fully verified; a separate engine then downloads
     * it from that seed and its bytes are compared exactly.
     */
    @Test fun aCreatedHybridSeedsThroughVerifiedRegistrationAndAPeerGetsExactBytes() = verifiedSeed(false)

    @Test fun pureV2CopySeedsByFullIdentityAndAnIndependentPeerReceivesBothFiles() = verifiedSeed(true)

    private fun verifiedSeed(pureV2: Boolean) {
        val root = File(context.cacheDir, "seed-copy-hybrid-" + System.nanoTime())
        assertTrue(root.mkdirs())
        val files = linkedMapOf("b.bin" to ByteArray(40_001) { (it % 241).toByte() },
            "a/c.bin" to ByteArray(5_000) { (it % 239).toByte() })
        val source = TorrentMetainfoBuilder.Request("Hybrid set", files.map { (path, bytes) ->
            TorrentMetainfoBuilder.Entry(path.split('/'), bytes.size.toLong()) { ByteArrayInputStream(bytes) }
        }, pieceLength = 16 * 1024, hybrid = !pureV2)
        val expected = TorrentMetainfoBuilder.buildForShare(source, pureV2)
        val place = File(root, "place").apply { assertTrue(mkdirs()) }
        val seeder = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true, stateDirectory = File(root, "seed-state")))
        val leecher = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
            allowMultipleConnectionsPerIp = true))
        try {
            seeder.start(); leecher.start()
            val outcome = CreateSeedCopy.copyVerifyAndSeed(source, expected, place, seeder)
            assertTrue("Actual Android BEP 52 copy must seed: $outcome", outcome is CreateSeedCopy.Outcome.Seeding)
            outcome as CreateSeedCopy.Outcome.Seeding
            val identity = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader.inspectV2(expected.torrent).identity
            assertEquals(identity, outcome.identity)
            assertEquals(identity, seeder.readVerifiedInfohashes(identity.legacyLocator())?.identity)
            assertEquals(identity, seeder.exactStatus(identity)?.verifiedV2Identity)
            if (pureV2) {
                assertEquals(expected.infoHashV2, outcome.infoHash)
                assertEquals(64, outcome.infoHash.length)
                assertEquals(null, identity.v1)
            } else assertArrayEquals(expected.torrent, seeder.comparisonMetainfo(outcome.infoHash))
            val target = File(root, "peer").apply { assertTrue(mkdirs()) }
            val hash = (leecher.addStopped(expected.torrent, target,
                listOf(java.net.InetSocketAddress("127.0.0.1", seeder.listenPort())))
                as io.github.gamesbyian.chunks.engine.LocalAddResult.AddedStopped).status.infoHash
            leecher.resume(hash)
            val deadline = System.currentTimeMillis() + 90_000
            while (leecher.status(hash)?.progressPpm != 1_000_000) {
                assertTrue("peer did not finish", System.currentTimeMillis() < deadline); Thread.sleep(100)
            }
            assertTrue(leecher.flushCompletedForLibraryRead(hash, timeoutMs = 30_000L))
            for ((path, bytes) in files) assertArrayEquals(path, bytes, File(target, "Hybrid set/$path").readBytes())
        } finally {
            leecher.close(); seeder.close()
            root.deleteRecursively() // own disposable test root only
        }
    }

    @Test fun cancellationKeepsPartialCopyForReviewWithoutTouchingOtherFiles() {
        val root = File(context.cacheDir, "seed-copy-cancel-" + System.nanoTime())
        assertTrue(root.mkdirs())
        val keep = File(root, "foreign.bin")
        val unrelated = byteArrayOf(9, 3, 7)
        keep.writeBytes(unrelated)
        val payload = ByteArray(160_000) { (it % 251).toByte() }
        val source = TorrentMetainfoBuilder.Request("partial.bin", listOf(
            TorrentMetainfoBuilder.Entry(listOf("partial.bin"), payload.size.toLong()) {
                ByteArrayInputStream(payload)
            }))
        val expected = TorrentMetainfoBuilder.build(source)
        val engine = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0"))
        var cancelled = false
        try {
            engine.start()
            val result = CreateSeedCopy.copyVerifyAndSeed(source, expected, root, engine,
                onProgress = { cancelled = true }, isCancelled = { cancelled })
            assertTrue(result is CreateSeedCopy.Outcome.Refused)
            assertTrue((result as CreateSeedCopy.Outcome.Refused).reason.contains("manual review"))
            val partial = File(root, "partial.bin")
            assertTrue(partial.isFile)
            assertTrue(partial.length() in 1 until payload.size.toLong())
            assertArrayEquals(payload.copyOf(partial.length().toInt()), partial.readBytes())
            assertArrayEquals(unrelated, keep.readBytes())
            assertTrue("A cancelled copy must never register a seed", engine.list().isEmpty())
        } finally {
            engine.close()
            root.deleteRecursively() // Only this test's disposable fixture.
        }
    }

}
