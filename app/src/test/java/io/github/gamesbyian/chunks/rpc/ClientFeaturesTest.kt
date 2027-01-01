package io.github.gamesbyian.chunks.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What each client offers, by the version it reports. Screens ask only this. */
class ClientFeaturesTest {
    private fun at(path: String) = RemoteCredentials("http://127.0.0.1:9$path", "user", "fixture")
    private val transmission = TransmissionClient(at("/transmission/rpc"))
    private val qbittorrent = QBittorrentClient(at("/"))
    private val deluge = DelugeClient(at("/json"), "a".repeat(32))

    private fun features(client: TorrentClient, version: String?) = buildSet {
        if ((client as? ReviewedAdmissionClient)?.reviewsStarts(version) == true) add("starts")
        if ((client as? ReviewedQueueClient)?.ordersQueue(version) == true) add("queue")
        if ((client as? PieceMapClient)?.reportsPieces(version) == true) add("pieces")
        if ((client as? TransferSettingsClient)?.changesTransferSettings(version) == true) add("settings")
    }

    @Test fun aReviewedVersionOffersWhatItWasReviewedFor() {
        for (version in TransmissionClient.admissionVersions)
            assertEquals(version, setOf("starts", "queue", "pieces", "settings"), features(transmission, version))
        for (version in delugeReviewedVersions)
            assertEquals(version, setOf("starts", "queue", "pieces", "settings"), features(deluge, version))
        for (version in QBittorrentClient.queueOrderVersions)
            assertEquals(version, setOf("starts", "queue", "pieces"), features(qbittorrent, version))
        // Reviewed for starting and for pieces, and not for its queue order.
        assertEquals(setOf("starts", "pieces"), features(qbittorrent, "v5.1.2"))
    }

    @Test fun aVersionNobodyReviewedOffersNothingThatDependsOnIt() {
        for (version in listOf(null, "", "99.0")) {
            assertEquals(setOf("queue"), features(transmission, version))
            assertEquals(emptySet<String>(), features(qbittorrent, version))
            assertEquals(emptySet<String>(), features(deluge, version))
        }
    }

    @Test fun onlyAQueueThatTakesAnExactPlaceIsOfferedOne() {
        assertTrue((transmission as TorrentClient) is NumberedQueueClient)
        assertFalse((qbittorrent as TorrentClient) is NumberedQueueClient)
        assertFalse((deluge as TorrentClient) is NumberedQueueClient)
    }
}
