package io.github.gamesbyian.chunks.engine

import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.libtorrent4j.AlertListener
import org.libtorrent4j.SessionManager
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.alerts.Alert
import org.libtorrent4j.alerts.AlertType
import org.libtorrent4j.alerts.PeerDisconnectedAlert

/**
 * Says why a loopback transfer between two engines did not finish in time. Everything it logs is a count, a state name
 * or a native error number, in the one form that CI lets out of the emulator.
 */
internal class PeerTransferWitness(private val seed: LocalTorrentEngine, private val receiver: LocalTorrentEngine) : AutoCloseable {
    private class Side(engine: LocalTorrentEngine) : AlertListener {
        val session = LocalTorrentEngine::class.java.getDeclaredField("session").apply { isAccessible = true }
            .get(engine) as SessionManager
        @Volatile var connects = 0
        val drops = CopyOnWriteArrayList<String>()
        override fun types() = intArrayOf(AlertType.PEER_CONNECT.swig(), AlertType.PEER_DISCONNECTED.swig())
        override fun alert(alert: Alert<*>) {
            if (alert is PeerDisconnectedAlert) drops += "${alert.error().value}/${alert.swig().getOp().swigValue()}/${alert.socketType()}"
            else connects++
        }
        fun summary() = "connects=$connects drops=${drops.size} last=${drops.lastOrNull() ?: "none"}"
    }

    private val port = seed.listenPort()
    private val give = Side(seed).also { it.session.addListener(it) }
    private val take = Side(receiver).also { it.session.addListener(it) }

    /** Waits for the whole payload on both sides, and reports a wait longer than [limitMs] before it fails. */
    fun await(hash: String, bytes: Long, limitMs: Long = 30_000) {
        val began = System.nanoTime()
        fun elapsed() = (System.nanoTime() - began) / 1_000_000
        fun finished() = receiver.status(hash).let {
            it?.progressPpm == 1_000_000 && peerDelivered(it, seed.status(hash), bytes) }
        while (!finished()) {
            if (elapsed() >= limitMs) {
                report(hash, "limit", elapsed())
                while (!finished() && elapsed() < limitMs + 60_000) Thread.sleep(200)
                report(hash, if (finished()) "late" else "never", elapsed())
                error("No independent peer transfer within $limitMs ms")
            }
            Thread.sleep(80)
        }
    }

    private fun report(hash: String, stage: String, ms: Long) {
        val got = receiver.status(hash)
        val gave = seed.status(hash)
        android.util.Log.i("ChunksStorageWitness", "CHUNKS_SAFE_DIAG peer-transfer stage=$stage ms=$ms samePort=${port == seed.listenPort()} " +
            "receiver=${got?.state} ppm=${got?.progressPpm} received=${got?.payloadDownloadedBytes} ${take.summary()} " +
            "seed=${gave?.state} stopped=${gave?.stopped} sent=${gave?.payloadUploadedBytes} ${give.summary()}")
    }

    override fun close() {
        give.session.removeListener(give)
        take.session.removeListener(take)
    }

    companion object {
        /** One v1 file: added, closed, reopened, checked and started, then fetched by a second engine. */
        fun round(root: File, limitMs: Long) {
            val bytes = ByteArray(65_536).also { java.util.Random(39).nextBytes(it) }
            val folder = File(root, "give").apply { check(mkdirs()) }
            val file = File(folder, "data.bin").apply { writeBytes(bytes) }
            val definition = TorrentBuilder().path(file).pieceSize(32_768).flags(TorrentBuilder.V1_ONLY).generate().entry().bencode()
            val config = LocalEngineConfig(listenInterfaces = "127.0.0.1:0", allowMultipleConnectionsPerIp = true,
                stateDirectory = File(root, "state"))
            val hash = LocalTorrentEngine(config).use { engine ->
                engine.start()
                val row = (engine.addStoppedChecked(definition, folder) as LocalAddResult.AddedStopped).status
                assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(row).outcome)
                row.infoHash
            }
            LocalTorrentEngine(config).use { seed ->
                seed.start()
                assertEquals(1_000_000, seed.recheckRegistration(requireNotNull(seed.status(hash))).status?.progressPpm)
                assertEquals(LocalCommandOutcome.VERIFIED, seed.resume(hash).outcome)
                LocalTorrentEngine(config.copy(stateDirectory = null)).use { receiver ->
                    receiver.start()
                    PeerTransferWitness(seed, receiver).use { witness ->
                        receiver.addStopped(definition, File(root, "take").apply { check(mkdir()) },
                            listOf(InetSocketAddress("127.0.0.1", seed.listenPort())))
                        assertEquals(LocalCommandOutcome.VERIFIED, receiver.resume(hash).outcome)
                        witness.await(hash, bytes.size.toLong(), limitMs)
                    }
                }
            }
        }
    }
}
