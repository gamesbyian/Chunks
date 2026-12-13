package io.github.gamesbyian.chunks.engine

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

class LocalExchangeWireTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun bothAdvertiseTheExtensionButOnlyTheAllowedEngineDialsTheIntroduction() {
        DesktopLibtorrent.ensureLoaded()
        for (block in listOf(false, true)) {
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                transports = LocalPeerTransports(dialUtp = false), blockPeerExchange = block)
            LocalTorrentEngine(config).use { engine ->
                engine.start()
                val root = temp.newFolder()
                val file = File(root, "sample.bin").apply { writeBytes(ByteArray(65536)) }
                val torrent = TorrentBuilder().path(file).pieceSize(16384).flags(TorrentBuilder.V1_ONLY)
                    .generate().entry().bencode()
                val hash = (engine.addStopped(torrent, root) as LocalAddResult.AddedStopped).status.infoHash
                assertEquals(!block, engine.discovery(hash)?.pexAllowed)
                assertEquals(LocalCommandOutcome.VERIFIED, engine.resume(hash).outcome)
                val deadline = System.nanoTime() + 15_000_000_000L
                while (engine.status(hash)?.state != LocalTransferState.SEEDING) {
                    if (System.nanoTime() >= deadline) fail("Not seeding")
                    Thread.sleep(50)
                }
                val id = hash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                Socket("127.0.0.1", engine.listenPort()).use { peer ->
                    peer.soTimeout = 5000
                    val out = DataOutputStream(peer.getOutputStream())
                    val input = DataInputStream(peer.getInputStream())
                    val reserved = ByteArray(8).apply { this[5] = 16 }
                    out.write(byteArrayOf(19) + "BitTorrent protocol".toByteArray() + reserved +
                        id + ByteArray(20) { it.toByte() })
                    assertArrayEquals(id, input.readNBytes(68).copyOfRange(28, 48))
                    verifyExtensions(input)
                    ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { introduced ->
                        introduced.soTimeout = 6000
                        val port = introduced.localPort
                        out.extension(0, "d1:md6:ut_pexi1eee".toByteArray())
                        out.extension(1, "d5:added6:".toByteArray() +
                            byteArrayOf(127, 0, 0, 1, (port shr 8).toByte(), port.toByte()) +
                            "7:added.f1:".toByteArray() + byteArrayOf(0, 101))
                        val connection = try { introduced.accept() } catch (_: SocketTimeoutException) { null }
                        connection?.use {
                            it.soTimeout = 5000
                            assertArrayEquals(id, it.getInputStream().readNBytes(68).copyOfRange(28, 48))
                        }
                        assertEquals(!block, connection != null)
                    }
                }
            }
        }
    }

    private fun verifyExtensions(input: DataInputStream) {
        repeat(12) {
            val size = input.readInt()
            assertTrue(size in 1..4096)
            val packet = input.readNBytes(size)
            if (packet[0].toInt() == 20 && packet[1].toInt() == 0) {
                val message = packet.toString(Charsets.ISO_8859_1)
                assertTrue("11:ut_metadata" in message)
                assertTrue("6:ut_pexi1e" in message)
                return
            }
        }
        fail("Missing extension handshake")
    }

    private fun DataOutputStream.extension(id: Int, value: ByteArray) {
        writeInt(2 + value.size)
        writeByte(20)
        writeByte(id)
        write(value)
        flush()
    }
}
