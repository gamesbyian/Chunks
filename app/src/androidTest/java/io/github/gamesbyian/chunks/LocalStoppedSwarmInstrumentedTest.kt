package io.github.gamesbyian.chunks

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.gamesbyian.chunks.engine.LocalAddResult
import io.github.gamesbyian.chunks.engine.LocalCommandOutcome
import io.github.gamesbyian.chunks.engine.LocalEngineConfig
import io.github.gamesbyian.chunks.engine.LocalTorrentEngine
import io.github.gamesbyian.chunks.engine.StoppedPieceComparison
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.libtorrent4j.TorrentBuilder

@RunWith(AndroidJUnit4::class)
class LocalStoppedSwarmInstrumentedTest {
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
                val source = register(a, left)
                val target = register(b, right)
                val before = engine.completeIdentityInventory()
                var read = 0L
                fun compare(job: LocalStoppedSwarmReview.Job) =
                    LocalStoppedSwarmReview.check(engine, job, target, { true }) { read = it }
                assertNull(compare(source.copy(token = "replaced")))
                assertNull(LocalStoppedSwarmReview.check(engine, source, target, { false }) {})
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
                assertNull(LocalStoppedSwarmReview.check(engine, source, target, { allowed }) {
                    if (it >= bytes.size) allowed = false
                })
                assertFalse(allowed)
                assertArrayEquals(first, a.readBytes())
                a.writeBytes(first.reversedArray())
                assertNull(compare(source))
                assertArrayEquals(last, b.readBytes())
                assertEquals(before, engine.completeIdentityInventory())
                assertTrue(engine.list().all { it.stopped })
            }
        } finally {
            assertTrue(root.deleteRecursively())
        }
    }
}
