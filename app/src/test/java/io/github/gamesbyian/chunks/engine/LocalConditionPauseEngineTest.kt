package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.DeviceTransferConditions
import io.github.gamesbyian.chunks.LocalConditionPauses
import io.github.gamesbyian.chunks.LocalTransferConditions
import io.github.gamesbyian.chunks.canPauseForConditions
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalConditionPauseEngineTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun currentPowerConditionPausesExactNativeJobAndRecoveryKeepsBothFiles() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("condition-pause")
        val seedingBytes = Random(15).nextBytes(64 * 1024)
        val stoppedBytes = Random(16).nextBytes(64 * 1024)
        val seedingFile = root.resolve("active.bin").apply { writeBytes(seedingBytes) }
        val stoppedFile = root.resolve("stopped.bin").apply { writeBytes(stoppedBytes) }
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val active = (engine.addStopped(metainfo(seedingFile), root) as LocalAddResult.AddedStopped).status
            val stopped = (engine.addStopped(metainfo(stoppedFile), root) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(active.infoHash).outcome)
            val deadline = System.nanoTime() + 12_000_000_000L
            while (engine.status(active.infoHash)?.state != LocalTransferState.SEEDING && System.nanoTime() < deadline) {
                Thread.sleep(50)
            }
            assertEquals(LocalTransferState.SEEDING, engine.status(active.infoHash)?.state)
            val policy = LocalTransferConditions(requireCharging = true, minimumBatteryPercent = 25)
            var current = DeviceTransferConditions(wifi = true, unmetered = true, charging = false, batteryPercent = 20)
            val owner = LocalConditionPauses()
            val sends = mutableListOf<String>()
            fun tick() = owner.observe(engine.list(), { policy.unmet(current).isEmpty() }, engine::status) { exact ->
                sends += exact.nativeReviewToken
                val reply = engine.pauseIfMatching(exact) { latest ->
                    latest.canPauseForConditions() && policy.unmet(current).isNotEmpty()
                }
                assertEquals(exact.nativeReviewToken, reply.status?.nativeReviewToken)
                reply.outcome
            }

            assertEquals(LocalConditionPauses.Receipt(1, 0), tick())
            assertEquals(listOf(active.nativeReviewToken), sends)
            assertTrue(engine.status(active.infoHash)?.stopped == true)
            assertTrue(engine.status(stopped.infoHash)?.stopped == true)
            current = current.copy(charging = true, batteryPercent = 60)
            assertEquals(LocalConditionPauses.Receipt(0, 0), tick())
            assertTrue(engine.status(active.infoHash)?.stopped == true)
            assertTrue(engine.status(stopped.infoHash)?.stopped == true)
            assertArrayEquals(seedingBytes, seedingFile.readBytes())
            assertArrayEquals(stoppedBytes, stoppedFile.readBytes())
            println("CHUNKS_LOCAL_TRANSFER_CONDITIONS: exact_pause=1 recovery_starts=0 unchanged_payload_bytes=131072")
        }
    }

    @Test fun staleGenerationAndRecoveredConditionCannotPauseTheReplacement() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("replaced-condition-pause")
        val bytes = Random(35).nextBytes(64 * 1024)
        val file = root.resolve("payload.bin").apply { writeBytes(bytes) }
        val torrent = metainfo(file)
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val original = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status
            assertTrue(engine.removeKeepingData(original.infoHash))
            val deadline = System.nanoTime() + 5_000_000_000L
            var added = engine.addStopped(torrent, root)
            while (added is LocalAddResult.Refused && System.nanoTime() < deadline) {
                Thread.sleep(30)
                added = engine.addStopped(torrent, root)
            }
            val replacement = (added as LocalAddResult.AddedStopped).status
            assertEquals(original.infoHash, replacement.infoHash)
            assertTrue(original.nativeReviewToken != replacement.nativeReviewToken)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(replacement.infoHash).outcome)

            val stale = engine.pauseIfMatching(original) { error("Do not consult policy for a replacement") }
            assertEquals(LocalCommandOutcome.REFUSED, stale.outcome)
            val recovered = engine.pauseIfMatching(replacement) { latest ->
                assertEquals(replacement.nativeReviewToken, latest.nativeReviewToken)
                false
            }
            assertEquals(LocalCommandOutcome.REFUSED, recovered.outcome)
            assertEquals(false, engine.status(replacement.infoHash)?.stopped)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test fun changedConditionsRefuseNativeStartAndKeepTheExactLocalRegistration() {
        DesktopLibtorrent.ensureLoaded()
        val root = temp.newFolder("condition-start")
        val bytes = Random(29).nextBytes(64 * 1024)
        val file = root.resolve("complete.bin").apply { writeBytes(bytes) }
        val reason = "Waiting for the Local activity window."
        var checkCount = 0
        var blocked = false
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0", startHold = {
            if (++checkCount == 2 || blocked) reason else null
        })).use { engine ->
            engine.start()
            val added = (engine.addStopped(metainfo(file), root) as LocalAddResult.AddedStopped).status
            val refused = engine.resume(added.infoHash)
            assertEquals(LocalCommandOutcome.REFUSED, refused.outcome)
            assertEquals(reason, refused.refusalReason)
            assertEquals(added.nativeReviewToken, refused.status?.nativeReviewToken)
            assertTrue(engine.status(added.infoHash)?.stopped == true)
            assertEquals(2, checkCount)
            val hash = "abcdef1234".repeat(4)
            blocked = true
            assertEquals(LocalAddResult.Refused(reason), engine.addMagnet("magnet:?xt=urn:btih:$hash", root))
            assertNull(engine.status(hash))
            assertEquals(LocalCommandOutcome.VERIFIED, engine.pause(added.infoHash).outcome)
            blocked = false
            assertTrue(engine.status(added.infoHash)?.stopped == true)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(added.infoHash).outcome)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    private fun metainfo(file: java.io.File): ByteArray =
        TorrentBuilder().path(file).pieceSize(16 * 1024).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
}
