package io.github.gamesbyian.chunks.engine

/**
 * Whether [seed] delivered all [bytes] of payload to [receiver], which has no other source for them.
 *
 * The receiver's own counter is the proof. The seed's may stay short for good: a finished libtorrent receiver closes
 * the connection at once (`torrent_finished`), and the seed then never counts a last send whose completion it had not
 * handled yet. Seen on hosted emulators as 60,642 to 64,792 of 65,536 bytes sent, with every byte received.
 */
internal fun peerDelivered(receiver: LocalTransferStatus?, seed: LocalTransferStatus?, bytes: Long, sentBefore: Long = 0): Boolean =
    receiver != null && seed != null && receiver.payloadDownloadedBytes >= bytes && seed.payloadUploadedBytes > sentBefore
