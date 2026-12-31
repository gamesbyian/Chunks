package io.github.gamesbyian.chunks

import io.github.gamesbyian.chunks.rpc.NativeSeedingLimits
import io.github.gamesbyian.chunks.rpc.SeedLimitAction
import io.github.gamesbyian.chunks.rpc.SeedingLimitTarget
import java.math.BigDecimal
import org.junit.Assert.*
import org.junit.Test

class PortableNativeSettingsTest {
    @Test fun everyDefaultIsAValueItsOwnSectionAcceptsAndOnlyRealDifferencesShow() {
        val sections = PortableNativeSettings.Client.entries.filter { ClientSettingDefaults.values(it) != null }
        for (kind in listOf("rTorrent", "Transmission", "qBittorrent", "Deluge")) {
            assertTrue(requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.BANDWIDTH)) in sections)
            assertTrue(requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.ADVANCED)) in sections)
        }
        for (section in sections) {
            val defaults = requireNotNull(ClientSettingDefaults.values(section))
            assertEquals(defaults, PortableNativeSettings.parse(section, PortableNativeSettings.export(section, defaults)))
            assertEquals(emptyList<String>(), PortableNativeSettings.compareDefaults(section, defaults, defaults))
        }
        val queue = PortableNativeSettings.Client.DELUGE_QUEUE
        assertEquals(1,
            PortableNativeSettings.compareDefaults(queue, mapOf("downloads" to 7L, "seeds" to 5L),
                requireNotNull(ClientSettingDefaults.values(queue))).size)
        // One transfer follows its client, so it has no default of its own here.
        assertNull(ClientSettingDefaults.values(PortableNativeSettings.Client.ARIA2_TRANSFER))
    }

    @Test fun rtorrentJobLimitsAreSeparateFromDaemonDefaults() {
        val client = PortableNativeSettings.Client.RTORRENT_TRANSFER
        val values = mapOf("d.peers_min" to 0L, "d.uploads_max" to 17L, "d.downloads_min" to 4L)
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.RTORRENT_NETWORK, text))
        assertNull(PortableNativeSettings.parse(client, text.replace("17", "0")))
        assertNull(PortableNativeSettings.parse(client, text.replace("d.peers_min", "d.peers_min.set")))
    }

    @Test fun groupedReportsRejectMixedClientsDuplicateSectionsAndNonSettings() {
        for (kind in listOf("rTorrent", "Transmission", "qBittorrent", "Deluge")) {
            val fields = mapOf(requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.BANDWIDTH)) to mapOf("download-policy" to 4096L),
                requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.NETWORK)) to mapOf("peers_per_torrent" to 40L))
            val text = NativeSettingsGroup.encode(kind, fields)
            assertEquals(fields, NativeSettingsGroup.read(kind, text.byteInputStream()))
            assertNull(NativeSettingsGroup.read(kind, (text + " ".repeat(4096)).byteInputStream()))
            assertNull(NativeSettingsGroup.read(kind, (text.toByteArray() + 0xff.toByte()).inputStream()))
            assertNull(NativeSettingsGroup.read(kind, (text + "\npassword=1").byteInputStream()))
            assertEquals(fields, NativeSettingsGroup.decode(kind, text.replace("\n", "\r\n")))
            assertNull(NativeSettingsGroup.decode(if (kind == "Deluge") "qBittorrent" else "Deluge", text))
            assertNull(NativeSettingsGroup.decode(kind, text + "\n\n" + text.substringAfter("\n")))
            val reordered = text.substringBefore('\n') + "\n" + text.substringAfter('\n').split("\n\n").reversed().joinToString("\n\n")
            assertNull(NativeSettingsGroup.decode(kind, reordered))
            assertNull(NativeSettingsGroup.decode(kind, text.replace("4096", "04096")))
            assertNull(NativeSettingsGroup.decode(kind, text + "\npassword=1"))
            assertNull(NativeSettingsGroup.decode(kind, text + " ".repeat(4096)))
            assertTrue(NativeSettingsGroup.sections(kind).none { it.wire.endsWith("-transfer") })
        }
    }

    private val aria = PortableNativeSettings.Client.ARIA2
    private val bigly = PortableNativeSettings.Client.BIGLYBT

    @Test fun downloadReportsExcludePathsAndUnavailableOrForeignSwitches() {
        val settings = io.github.gamesbyian.chunks.rpc.NativeDownloads("/private/first",
            io.github.gamesbyian.chunks.rpc.NativeDownloads.Directory(true, "/private/second"), true, false, true, false)
        val families = mapOf(
            "Transmission" to setOf("add_paused", "partial_suffix"),
            "qBittorrent" to setOf("add_paused", "partial_suffix", "preallocate", "queue_new_first"),
            "Deluge" to setOf("add_paused", "preallocate", "queue_new_first"))
        for ((kind, fields) in families) {
            val family = requireNotNull(NativeSettingsGroup.section(kind, NativeSettingsGroup.Category.DOWNLOADS))
            val values = PortableDownloadSettings.capture(family, settings)
            assertEquals(fields, values.keys)
            val saved = PortableNativeSettings.export(family, values)
            assertFalse(saved.contains("/private"))
            assertEquals(values, PortableNativeSettings.parse(family, saved))
            assertNull(PortableNativeSettings.parse(family, saved.replace("add_paused=1", "add_paused=2")))
            for (other in families.keys - kind)
                assertNull(PortableNativeSettings.parse(requireNotNull(NativeSettingsGroup.section(other, NativeSettingsGroup.Category.DOWNLOADS)), saved))
            assertNull(PortableDownloadSettings.review(family, settings, "add_paused", 1))
            assertNull(PortableDownloadSettings.review(family, settings.copy(queueNewFirst = null), "queue_new_first", 1))
            assertEquals(io.github.gamesbyian.chunks.rpc.DownloadsField.ADD_PAUSED,
                PortableDownloadSettings.review(family, settings, "add_paused", 0))
        }
    }

    @Test fun rtorrentPreservesByteLimitsAndReadsWholeKiBLegacyReports() {
        val client = PortableNativeSettings.Client.RTORRENT_DISK
        val header = "CHUNKS-NATIVE-SETTINGS-V1 rtorrent-disk\n"
        val values = mapOf("piece_memory_bytes" to 3_435_973_836L, "file_pool" to 256L)
        val text = PortableNativeSettings.export(client, values)
        assertEquals(values, PortableNativeSettings.parse(client, text))
        assertEquals(mapOf("piece_memory_bytes" to 134_218_752L, "file_pool" to 256L),
            PortableNativeSettings.parse(client, header + "file_pool=256\nmemory_limit=131073"))
        assertNull(PortableNativeSettings.parse(client, header + "memory_limit=131073\nfile_pool=256"))
        assertTrue(PortableNativeSettings.compare(client, values, values).any { "3435973836 bytes" in it })
        for (invalid in listOf("memory_limit=9223372036854775807", "memory_limit=1024\npiece_memory_bytes=1048576",
            "piece_memory_bytes=1048575", "piece_memory_bytes=68719476737", "piece_memory_bytes=0"))
            assertNull(PortableNativeSettings.parse(client, header + invalid))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.QBITTORRENT_DISK,
            text.replace("rtorrent-disk", "qbittorrent-disk")))
    }

    @Test fun dormantValuesNeedExplicitOffAndCannotOverrideRemovalOrReenable() {
        val tr = PortableNativeSettings.Client.TRANSMISSION_SEEDING
        val live = NativeSeedingLimits(NativeSeedingLimits.Ratio(false, BigDecimal("2")), null,
            NativeSeedingLimits.Minutes(false, 30), SeedLimitAction.STOP, storesDisabledLimits = true)
        val saved = PortableSeedingLimits.capture(live)
        assertEquals(mapOf("ratio-hundredths" to -1L, "stored-ratio-hundredths" to 200L,
            "idle-minutes" to -1L, "stored-idle-minutes" to 30L), saved)
        val text = PortableNativeSettings.export(tr, saved)
        assertEquals(saved, PortableNativeSettings.parse(tr, text))
        assertNull(PortableNativeSettings.parse(tr, text.replace("idle-minutes=-1", "idle-minutes=1")))
        assertNull(PortableNativeSettings.parse(tr, text.replace("ratio-hundredths=-1", "ratio-hundredths=100")))
        assertNull(PortableSeedingLimits.review(live.copy(action = SeedLimitAction.REMOVE_JOB),
            "stored-ratio-hundredths", 125))
        assertNull(PortableSeedingLimits.review(live.copy(storesDisabledLimits = false), "stored-idle-minutes", 40))
        assertEquals(SeedingLimitTarget.Minutes(40, keepOff = true),
            PortableSeedingLimits.review(live, "stored-idle-minutes", 40)?.second)
    }

    @Test fun seedingThresholdsNeverCarryRemovalActionsOrRoundedRatios() {
        val limits = NativeSeedingLimits(NativeSeedingLimits.Ratio(true, BigDecimal("1.750")),
            NativeSeedingLimits.Minutes(false, 999), NativeSeedingLimits.Minutes(true, 25), SeedLimitAction.STOP)
        val saved = PortableSeedingLimits.capture(limits)
        assertEquals(mapOf("ratio-hundredths" to 175L, "seeding-minutes" to -1L, "idle-minutes" to 25L), saved)
        val client = PortableNativeSettings.Client.QBITTORRENT_SEEDING
        val text = PortableNativeSettings.export(client, saved)
        assertEquals(saved, PortableNativeSettings.parse(client, text))
        assertNull(PortableNativeSettings.parse(client, text.replace("175", "0")))
        assertNull(PortableNativeSettings.parse(client, text + "\naction=3"))
        assertNull(PortableNativeSettings.parse(PortableNativeSettings.Client.TRANSMISSION_SEEDING, text))
        assertFalse("ratio-hundredths" in PortableSeedingLimits.capture(limits.copy(
            ratio = NativeSeedingLimits.Ratio(true, BigDecimal("1.751")))))
        for (action in SeedLimitAction.entries.filter { it.removes }) {
            val unsafe = limits.copy(action = action)
            assertNull(PortableSeedingLimits.review(unsafe, "ratio-hundredths", 125))
            assertNull(PortableSeedingLimits.review(unsafe, "seeding-minutes", 60))
            assertEquals(SeedingLimitTarget.Off, PortableSeedingLimits.review(unsafe, "idle-minutes", -1)?.second)
        }
        assertEquals(SeedingLimitTarget.Minutes(60), PortableSeedingLimits.review(limits, "seeding-minutes", 60)?.second)
    }

    @Test fun stoppedTransferCountsUseNativeUnitsAndClientSpecificUnlimited() {
        val tr = PortableNativeSettings.Client.TRANSMISSION_TRANSFER
        val deluge = PortableNativeSettings.Client.DELUGE_TRANSFER
        val values = mapOf("peers" to 17L, "upload-slots" to -1L, "download" to 24576L)
        val report = PortableNativeSettings.export(deluge, values)
        assertEquals(values, PortableNativeSettings.parse(deluge, report))
        assertNull(PortableNativeSettings.parse(tr, report))
        val text = PortableNativeSettings.export(tr, mapOf("peers" to 17L))
        assertEquals(17L, PortableNativeSettings.parse(tr, text)?.get("peers"))
        for (invalid in listOf("-1", "0", "65536")) assertNull(PortableNativeSettings.parse(tr, text.replace("=17", "=$invalid")))
        assertNull(PortableNativeSettings.parse(tr, text.replace("peers", "upload-slots")))
    }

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
        assertNull(PortableNativeSettings.parse(aria, snapshot.substringBefore('\n') +
            "\nretry-wait=15\nbt-max-peers=100"))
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
        assertTrue(comparison.any { !it.contains("read-only") && it.contains("Current: 20 KiB/s · Saved: Not included") })
    }
}
