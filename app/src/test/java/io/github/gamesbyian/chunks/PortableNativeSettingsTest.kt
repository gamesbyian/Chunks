package io.github.gamesbyian.chunks

import org.junit.Assert.*
import org.junit.Test

class PortableNativeSettingsTest {
    private val aria = PortableNativeSettings.Client.ARIA2
    private val bigly = PortableNativeSettings.Client.BIGLYBT

    @Test fun qbittorrentTransferRatesPreserveExactBytesAndCannotSetDaemonLimits() {
        val client = PortableNativeSettings.Client.QBITTORRENT_TRANSFER
        val values = mapOf("download" to 12345L, "upload" to 0L)
        val snapshot = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, snapshot))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.QBITTORRENT_BANDWIDTH, snapshot))
        assertNull(PortableNativeSettings.parse(client, snapshot.replace("12345", "-1")))
        assertNull(PortableNativeSettings.parse(client, snapshot.replace("12345", "2147483648")))
        assertNull(PortableNativeSettings.parse(client, snapshot + "\nprofile=1"))
        assertTrue(PortableNativeSettings.reviewLabel(client, "upload", 0).contains("Unlimited"))
        assertTrue(PortableNativeSettings.reviewLabel(client, "download", 12345).contains("12345 B/s"))
    }

    @Test fun roundTripsNumericAllowlistAndRejectsOtherClients() {
        val values = mapOf("bt-max-peers" to 100L, "max-overall-upload-limit" to 0L, "retry-wait" to 15L)
        val snapshot = PortableNativeSettings.export(aria, values)
        assertEquals(values, PortableNativeSettings.parse(aria, snapshot.replace("\n", "\r\n")))
        assertNull(PortableNativeSettings.parse(bigly, snapshot))
        assertNull(PortableNativeSettings.parse(aria, snapshot.replace("SETTINGS-V1", "SETTINGS-V2")))
        assertNull(PortableNativeSettings.parse(aria, snapshot + "\nrpc-secret=123"))
        assertNull(PortableNativeSettings.parse(aria, snapshot + "\nretry-wait=15"))
        assertNull(PortableNativeSettings.parse(aria, snapshot.replace("retry-wait=15", "retry-wait=601")))
        assertNull(PortableNativeSettings.parse(aria, snapshot.replace("retry-wait=15", "retry-wait=015")))
        assertNull(PortableNativeSettings.parse(aria, "x".repeat(PortableNativeSettings.MAX_CHARS + 1)))
    }

    @Test fun transferSnapshotCannotBeUsedAsDaemonDefaultsEvenForTheSameNativeKeys() {
        val transfer = PortableNativeSettings.Client.ARIA2_TRANSFER
        val values = mapOf("max-download-limit" to 1024L, "bt-max-peers" to 50L)
        val snapshot = PortableNativeSettings.export(transfer, values)
        assertEquals(values, PortableNativeSettings.parse(transfer, snapshot))
        assertNull(PortableNativeSettings.parse(aria, snapshot))
        assertNull(PortableNativeSettings.parse(transfer, PortableNativeSettings.export(aria, values)))
        assertNull(PortableNativeSettings.parse(transfer, snapshot + "\nmax-overall-download-limit=0"))
    }

    @Test fun compareDistinguishesMissingAndChangedReadingsWithoutSuggestingWrites() {
        val current = mapOf("download-queue-size" to 0L, "start-added-torrents" to 1L, "speed-limit-up" to 20L)
        val saved = mapOf("download-queue-size" to 0L, "start-added-torrents" to 0L, "speed-limit-down" to 42L)
        val snapshot = PortableNativeSettings.export(bigly, saved)
        assertEquals(saved, PortableNativeSettings.parse(bigly, snapshot))
        assertNull(PortableNativeSettings.parse(bigly, snapshot.replace("start-added-torrents=0", "start-added-torrents=2")))
        val comparison = PortableNativeSettings.compare(bigly, current, saved)
        assertTrue(comparison.any { it.contains("Current: 0 reported · Saved: 0 reported · Same") })
        assertTrue(comparison.any { it.contains("Current: On · Saved: Off · Different") })
        assertTrue(comparison.any { it.contains("Current: Not reported · Saved: 42 KiB/s") })
        assertTrue(comparison.any { it.contains("read-only") && it.contains("Current: 20 KiB/s · Saved: Not included") })
    }
}
