package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.rpc.withDirectSocket
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.nio.channels.Channels
import io.github.gamesbyian.chunks.l10n.tr

/**
 * Asks one BitTorrent client, at its own peer port, whether it serves one exact torrent, as any peer would (BEP 3).
 * It requests no data and announces nothing. The client's own piece list is the only proof of a complete seed.
 */
internal object SeedHandshake {
    enum class Answer { WHOLE, PARTIAL, SERVES, OTHER, NONE }

    suspend fun ask(address: InetAddress, port: Int, infoHash: String, pieces: Int, timeoutMillis: Int = 8_000): Answer {
        require(port in 1..65535 && pieces > 0 && infoHash.matches(Regex("[0-9a-f]{40}")))
        val hash = infoHash.hexToByteArray()
        var matched = false
        val answer = try {
            withDirectSocket(address, port, timeoutMillis) { channel ->
                val id = "-CK0001-".toByteArray(Charsets.US_ASCII) + ByteArray(12).also(java.security.SecureRandom()::nextBytes)
                Channels.newOutputStream(channel).write(PROTOCOL + ByteArray(8) + hash + id)
                val input = DataInputStream(BufferedInputStream(Channels.newInputStream(channel)))
                val reply = ByteArray(68).also(input::readFully)
                if (!reply.copyOf(20).contentEquals(PROTOCOL) || !reply.copyOfRange(28, 48).contentEquals(hash))
                    return@withDirectSocket Answer.OTHER
                matched = true
                pieceList(input, pieces)
            }
        } catch (_: IOException) { null }
        return answer ?: if (matched) Answer.SERVES else Answer.NONE
    }

    /** The piece list comes first when a client sends one; a few keep-alives or choices may surround it. */
    private fun pieceList(input: DataInputStream, pieces: Int): Answer {
        repeat(8) {
            val length = input.readInt()
            if (length == 0) return@repeat
            if (length !in 1..MAX_MESSAGE) return Answer.SERVES
            if (input.readUnsignedByte() != BITFIELD) {
                if (input.skipBytes(length - 1) != length - 1) throw EOFException()
                return@repeat
            }
            val width = (pieces - 1) / 8 + 1
            if (length != 1 + width) {
                if (input.skipBytes(length - 1) != length - 1) throw EOFException()
                return Answer.OTHER
            }
            var whole = true
            repeat(width) { index ->
                val required = if (index < width - 1) 0xff else (0xff shl (7 - (pieces - 1) % 8)) and 0xff
                val current = input.readUnsignedByte()
                if (current and required != required) whole = false
            }
            return if (whole) Answer.WHOLE else Answer.PARTIAL
        }
        return Answer.SERVES
    }

    fun describe(answer: Answer, client: String, at: String) = when (answer) {
        Answer.WHOLE -> tr("create.seed_handshake.answered_this_device_at_and_offers_every",
            "{client} answered this device at {at} and offers every piece of this torrent. Peers elsewhere may still be blocked by a " +
            "firewall this device is not behind.",
            client, at)
        Answer.PARTIAL -> tr("create.seed_handshake.answered_at_but_does_not_offer_every",
            "{client} answered at {at}, but does not offer every piece yet.",
            client, at)
        Answer.SERVES -> tr("create.seed_handshake.answered_at_for_this_torrent_but_did",
            "{client} answered at {at} for this torrent, but did not list its pieces.",
            client, at)
        Answer.OTHER -> tr("create.seed_handshake.something_else_answered_at_it_is_not",
            "Something else answered at {at}. It is not serving this torrent.",
            at)
        Answer.NONE -> tr("create.seed_handshake.did_not_answer_at_its_peer_port",
            "{client} did not answer at {at}. Its peer port may be closed, or it may accept only encrypted peers.",
            client, at)
    }

    private val PROTOCOL = byteArrayOf(19) + "BitTorrent protocol".toByteArray(Charsets.US_ASCII)
    private const val BITFIELD = 5
    /** A piece list for eight million pieces. */
    private const val MAX_MESSAGE = 1024 * 1024
}
