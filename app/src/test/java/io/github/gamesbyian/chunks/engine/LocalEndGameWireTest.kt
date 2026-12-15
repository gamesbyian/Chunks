package io.github.gamesbyian.chunks.engine

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalEndGameWireTest {
    @get:Rule val temp = TemporaryFolder()

    private fun offerFirst(socket: Socket, hash: ByteArray, peer: Int): DataInputStream {
        socket.soTimeout = 5000
        val out = DataOutputStream(socket.getOutputStream())
        val input = DataInputStream(socket.getInputStream())
        out.write(byteArrayOf(19) + "BitTorrent protocol".toByteArray() + ByteArray(8) +
            hash + ByteArray(20) { (peer + it).toByte() })
        assertArrayEquals(hash, input.readNBytes(68).copyOfRange(28, 48))
        out.writeInt(2)
        out.writeByte(5)
        out.writeByte(0x80)
        out.writeInt(1)
        out.writeByte(1)
        out.flush()
        return input
    }

    private fun request(input: DataInputStream): Int {
        while (true) {
            val size = input.readInt()
            if (size == 0) continue
            require(size in 1..65536)
            val type = input.readUnsignedByte()
            if (type != 6) {
                input.readFully(ByteArray(size - 1))
                continue
            }
            assertEquals(13, size)
            val index = input.readInt()
            assertEquals(0, input.readInt())
            assertEquals(16384, input.readInt())
            return index
        }
    }

    @Test fun strictModeWaitsForNewWorkInsteadOfDuplicatingABusyBlock() {
        DesktopLibtorrent.ensureLoaded()
        val file = temp.newFile("source").apply { writeBytes(kotlin.random.Random(7).nextBytes(65536)) }
        val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
            .generate().entry().bencode()
        for (strict in listOf(true, false)) {
            LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
                allowMultipleConnectionsPerIp = true,
                peerTuning = LocalPeerTuning(strictEndGame = strict))).use { engine ->
                engine.start()
                val row = (engine.addStopped(torrent, temp.newFolder()) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(row.infoHash).outcome)
                val deadline = System.nanoTime() + 15_000_000_000L
                while (engine.status(row.infoHash)?.state != LocalTransferState.DOWNLOADING) {
                    if (System.nanoTime() > deadline) fail("Download never became ready")
                    Thread.sleep(40)
                }
                val id = row.infoHash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                Socket("127.0.0.1", engine.listenPort()).use { first ->
                    assertEquals(0, request(offerFirst(first, id, 3)))
                    Socket("127.0.0.1", engine.listenPort()).use { second ->
                        val input = offerFirst(second, id, 67)
                        if (strict) {
                            second.soTimeout = 1500
                            try { fail("Unexpected duplicate request for piece ${request(input)}") }
                            catch (_: SocketTimeoutException) { /* Prove this peer is usable below. */ }
                            second.soTimeout = 5000
                            DataOutputStream(second.getOutputStream()).apply {
                                writeInt(5)
                                writeByte(4)
                                writeInt(1)
                                flush()
                            }
                            assertEquals(1, request(input))
                        } else assertEquals(0, request(input))
                    }
                }
            }
        }
    }
}
