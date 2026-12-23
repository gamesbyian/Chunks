package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalStallRecovery
import io.github.gamesbyian.chunks.localTransferKey
import java.net.Socket
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

internal object StalledPeerFixture {
    fun exercise(temp: TemporaryFolder) {
        val file = temp.newFile("idle.bin").apply { writeBytes(ByteArray(65536) { 31 }) }
        val meta = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
        LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0")).use { engine ->
            engine.start()
            val added = (engine.addStopped(meta, temp.newFolder()) as LocalAddResult.AddedStopped).status
            val key = added.infoHash
            val owner = LocalFolderOwner(requireNotNull(localTransferKey(added)).identity, added.nativeReviewToken, added.savePath)
            assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
            fun await(test: () -> Boolean) {
                val end = System.nanoTime() + 10_000_000_000L
                while (!test()) { check(System.nanoTime() < end); Thread.sleep(50) }
            }
            await { engine.listenPort() > 0 && engine.status(key)?.state == LocalTransferState.DOWNLOADING }
            Socket("127.0.0.1", engine.listenPort()).use { peer ->
                peer.soTimeout = 8000
                val hash = key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                val out = peer.getOutputStream()
                out.write(byteArrayOf(19) + "BitTorrent protocol".toByteArray() + ByteArray(8) +
                    hash + ByteArray(20) { (it + 47).toByte() })
                val reply = ByteArray(68)
                java.io.DataInputStream(peer.getInputStream()).readFully(reply)
                assertArrayEquals(hash, reply.copyOfRange(28, 48))
                out.write(byteArrayOf(0, 0, 0, 2, 5, 64, 0, 0, 0, 1, 1))
                await { engine.requestingPayload(owner) }
                val row = requireNotNull(engine.status(key))
                val policy = LocalStallRecovery()
                var now = 0L
                fun tick(sample: LocalTransferStatus = row, permit: Boolean = true) {
                    now += 10_000
                    policy.poll(engine, listOf(sample), now) { permit }
                }
                tick()
                assertTrue(policy.watches.value.isEmpty())
                policy.arm(owner, now)
                for (waiting in listOf(row.copy(peers = 0), row.copy(waitingForSlot = true),
                    row.copy(error = "disk"), row.copy(uploadOnly = true), row.copy(stopped = true),
                    row.copy(state = LocalTransferState.CHECKING), row.copy(metadataKnown = false))) {
                    tick()
                    tick(waiting)
                    assertNull(policy.watches.value.getValue(owner).sample)
                }
                repeat(30) { tick() }
                tick(row.copy(payloadDownloadedBytes = 1))
                tick(permit = false)
                repeat(30) { tick() }
                assertFalse(requireNotNull(engine.status(key)).stopped)
                policy.cancel(owner)
                tick()
                assertTrue(policy.watches.value.isEmpty())
                policy.arm(owner, now, io.github.gamesbyian.chunks.StallAction.THROTTLE)
                repeat(31) { tick(requireNotNull(engine.status(key))) }
                assertEquals(LocalCommandOutcome.VERIFIED, policy.watches.value.getValue(owner).outcome)
                assertEquals(LocalStallRecovery.THROTTLE_BYTES, engine.transferCap(owner)?.bytes)
                assertFalse(requireNotNull(engine.status(key)).stopped)
                now += 10 * 60_000
                policy.arm(owner, now, io.github.gamesbyian.chunks.StallAction.REANNOUNCE)
                repeat(31) { tick(requireNotNull(engine.status(key))) }
                assertEquals("no trackers to ask", LocalCommandOutcome.REFUSED, policy.watches.value.getValue(owner).outcome)
                now += 10 * 60_000
                policy.arm(owner, now)
                repeat(31) { tick() }
                assertEquals(LocalCommandOutcome.VERIFIED, policy.watches.value.getValue(owner).outcome)
                assertTrue(requireNotNull(engine.status(key)).stopped)
                policy.arm(owner, now)
                assertEquals(LocalCommandOutcome.VERIFIED, policy.watches.value.getValue(owner).outcome)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(key).outcome)
                repeat(65) { tick() }
                assertFalse(requireNotNull(engine.status(key)).stopped)
                policy.arm(owner, now)
                tick(row.copy(nativeReviewToken = "replacement"))
                assertTrue(policy.watches.value.isEmpty())
            }
        }
    }
}
