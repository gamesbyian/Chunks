package io.github.gamesbyian.chunks.create

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Asks one BitTorrent client, at its own peer port, whether it serves one exact torrent, as any peer would (BEP 3).
 * It requests no data and announces nothing. The client's own piece list is the only proof of a complete seed.
 */
internal object SeedHandshake {
    enum class Answer { WHOLE, PARTIAL, SERVES, OTHER, NONE }

    fun ask(address: InetAddress, port: Int, infoHash: String, pieces: Int, timeoutMillis: Int = 8_000): Answer {
        require(port in 1..65535 && pieces > 0 && infoHash.matches(Regex("[0-9a-f]{40}")))
        val hash = ByteArray(20) { infoHash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return try {
            Socket(java.net.Proxy.NO_PROXY).use { socket ->
                socket.connect(InetSocketAddress(address, port), timeoutMillis)
                socket.soTimeout = timeoutMillis
                val id = "-CK0001-".toByteArray(Charsets.US_ASCII) + ByteArray(12).also(java.security.SecureRandom()::nextBytes)
                socket.getOutputStream().apply { write(PROTOCOL + ByteArray(8) + hash + id); flush() }
                val input = DataInputStream(socket.getInputStream())
                val reply = ByteArray(68).also(input::readFully)
                if (!reply.copyOf(20).contentEquals(PROTOCOL) || !reply.copyOfRange(28, 48).contentEquals(hash)) return Answer.OTHER
                try { pieceList(input, pieces) } catch (_: IOException) { Answer.SERVES }
            }
        } catch (_: IOException) { Answer.NONE }
    }

    /** The piece list comes first when a client sends one; a few keep-alives or choices may surround it. */
    private fun pieceList(input: DataInputStream, pieces: Int): Answer {
        repeat(8) {
            val length = input.readInt()
            if (length == 0) return@repeat
            if (length !in 1..MAX_MESSAGE) return Answer.SERVES
            val body = ByteArray(length).also(input::readFully)
            if (body[0].toInt() == BITFIELD) {
                if (length != 1 + (pieces + 7) / 8) return Answer.OTHER
                val whole = (0 until pieces).all { body[1 + it / 8].toInt() and (0x80 shr it % 8) != 0 }
                return if (whole) Answer.WHOLE else Answer.PARTIAL
            }
        }
        return Answer.SERVES
    }

    fun describe(answer: Answer, client: String, at: String) = when (answer) {
        Answer.WHOLE -> "$client answered this device at $at and offers every piece of this torrent. Peers elsewhere may still " +
            "be blocked by a firewall this device is not behind."
        Answer.PARTIAL -> "$client answered at $at, but does not offer every piece yet."
        Answer.SERVES -> "$client answered at $at for this torrent, but did not list its pieces."
        Answer.OTHER -> "Something else answered at $at. It is not serving this torrent."
        Answer.NONE -> "$client did not answer at $at. Its peer port may be closed, or it may accept only encrypted peers."
    }

    private val PROTOCOL = byteArrayOf(19) + "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
    private const val BITFIELD = 5
    /** A piece list for eight million pieces. */
    private const val MAX_MESSAGE = 1024 * 1024
}
