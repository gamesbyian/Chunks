package io.github.gamesbyian.chunks.rpc

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class TorrentMetainfoReaderTest {
    private val singleInfo =
        "d6:lengthi5e4:name8:test.txt12:piece lengthi16384e6:pieces20:" +
        "01234567890123456789" + "e"
    private fun torrent(info: String): ByteArray =
        ("d8:announce14:http://ignored4:info" + info + "e").toByteArray(Charsets.UTF_8)

    @Test fun readSingleFileExactOnDiskInfoHash() {
        val result = TorrentMetainfoReader.preview(torrent(singleInfo))
        val digest = MessageDigest.getInstance("SHA-1")
            .digest(singleInfo.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        assertEquals(digest, result.infoHashV1)
        assertEquals("test.txt", result.name)
        assertEquals(5L, result.sizeBytes)
        assertEquals(1, result.fileCount)
        assertEquals(16384L, result.pieceLength)
    }

    @Test fun oneV1ObservationKeepsPreviewAndShareAdmissionDistinct() {
        val original = torrent(singleInfo)
        val preview = TorrentMetainfoReader.preview(original)
        val (observed, addresses) = TorrentMetainfoReader.previewWithShareAddresses(original)
        assertEquals(preview, observed)
        assertEquals(listOf("http://ignored"), addresses?.trackers)
        val ambiguous = ("d9:httpseedsl14:http://ignorede4:info" + singleInfo + "e").toByteArray()
        val (stillValid, refusedAddresses) = TorrentMetainfoReader.previewWithShareAddresses(ambiguous)
        assertEquals(preview.infoHashV1, stillValid.infoHashV1)
        assertNull(refusedAddresses)
    }

    /** 20,000 files in folders, and a 4 TB payload in 8 MiB pieces, are both ordinary large packs. */
    @Test fun readsLargePacks() {
        val files = 20_000
        val rows = (1..files).joinToString("") { "d6:lengthi1e4:pathl2:d${it % 10}6:f${"%05d".format(it)}ee" }
        val many = "d5:filesl" + rows + "e4:name4:root12:piece lengthi16384e6:pieces40:" + "x".repeat(40) + "e"
        val pack = TorrentMetainfoReader.preview(torrent(many))
        assertEquals(files, pack.fileCount)
        assertEquals(files, pack.files.distinctBy { it.path }.size)
        val pieces = 480_000
        val hashes = "y".repeat(pieces * 20)
        val large = "d6:lengthi${pieces * 8_388_608L}e4:name8:test.bin12:piece lengthi8388608e6:pieces${hashes.length}:" + hashes + "e"
        val document = torrent(large)
        assertTrue(document.size > 9_000_000)
        assertEquals(pieces * 8_388_608L, TorrentMetainfoReader.preview(document).sizeBytes)
        assertEquals(hashes.length, TorrentMetainfoReader.v1PieceLayout(document).digests.size)
    }

    @Test fun readsMultiFileWithFileCountsAndSizes() {
        val info = "d5:filesld6:lengthi3e4:pathl5:a.txt" + "ee" +
            "d6:lengthi4e4:pathl5:b.ogg" + "eee" +
            "4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789e"
        val result = TorrentMetainfoReader.preview(torrent(info))
        assertEquals(7L, result.sizeBytes)
        assertEquals(2, result.fileCount)
        assertEquals("root", result.name)
    }

    @Test fun rejectsTraversalMalformedAndOversizeMetadata() {
        val badNameInfo = singleInfo.replace("8:test.txt", "2:..")
        val badIntInfo = singleInfo.replace("i5e", "i05e")
        val v2Info = singleInfo.replace("4:name", "12:meta versioni2e4:name")
        val noPieces = singleInfo.replace("6:pieces20:01234567890123456789", "")
        for (candidate in listOf(badNameInfo, badIntInfo, v2Info, noPieces)) {
            try {
                TorrentMetainfoReader.preview(torrent(candidate))
                fail("Must reject invalid torrent metadata")
            } catch (_: Exception) { }
        }
        try {
            TorrentMetainfoReader.preview(ByteArray(TorrentMetainfoReader.MAX_BYTES + 1))
            fail("Must limit metadata length")
        } catch (_: IllegalArgumentException) { }
        try {
            TorrentMetainfoReader.preview("not-bencode".toByteArray())
            fail("Must reject non-torrent files")
        } catch (_: Exception) { }
    }

    @Test fun rejectsDuplicateBencodeKeysAndExtraData() {
        val duplicated = singleInfo.replace("4:name8:test.txt",
            "4:name8:test.txt4:name8:test.txt")
        for (bytes in listOf(torrent(duplicated), torrent(singleInfo) + "trailer".toByteArray())) {
            try {
                TorrentMetainfoReader.preview(bytes)
                fail("Must reject duplicate or trailing data")
            } catch (_: Exception) { }
        }
    }

    @Test fun pieceCountMustMatchExactV1PayloadEvenForHugeAndMultifileInputs() {
        val twoHashes = "01234567890123456789abcdefghijklmnopqrst"
        val twoPieceInfo = singleInfo
            .replace("6:lengthi5e", "6:lengthi16385e")
            .replace("6:pieces20:01234567890123456789", "6:pieces40:" + twoHashes)
        // One full piece plus a final partial piece is legitimate.
        assertEquals(16385L, TorrentMetainfoReader.preview(torrent(twoPieceInfo)).sizeBytes)
        val invalid = listOf(
            singleInfo.replace("6:lengthi5e", "6:lengthi16385e"),
            singleInfo.replace("6:pieces20:01234567890123456789",
                "6:pieces40:" + twoHashes),
            singleInfo.replace("6:lengthi5e", "6:lengthi0e"),
            singleInfo.replace("6:lengthi5e", "6:lengthi9223372036854775807e")
                .replace("12:piece lengthi16384e", "12:piece lengthi1e"),
            "d5:filesld6:lengthi16385e4:pathl5:a.txtee" +
                "d6:lengthi4e4:pathl5:b.oggeee" +
                "4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789e"
        )
        invalid.forEach { info ->
            try {
                TorrentMetainfoReader.preview(torrent(info))
                fail("Contradictory piece hashes must be rejected before remote Add")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("piece"))
            }
        }
    }

    private fun multiWithPaths(vararg members: Pair<List<String>, Long>): String {
        val encoded = members.joinToString("") { (path, size) ->
            "d6:lengthi" + size + "e4:pathl" +
                path.joinToString("") { part -> part.toByteArray(Charsets.UTF_8).size.toString() + ":" + part } +
                "ee"
        }
        return "d5:filesl" + encoded +
            "e4:name4:root12:piece lengthi16384e6:pieces20:01234567890123456789e"
    }

    @Test fun refusesDuplicateOrFileAsDirectoryPathsBeforeRemoteAdd() {
        val same = multiWithPaths(
            listOf("episode.mkv") to 3L,
            listOf("episode.mkv") to 4L)
        val parentFirst = multiWithPaths(
            listOf("Season") to 3L,
            listOf("Season", "Episode.mkv") to 4L)
        val nestedFirst = multiWithPaths(
            listOf("Season", "Episode.mkv") to 3L,
            listOf("Season") to 4L)
        for (candidate in listOf(same, parentFirst, nestedFirst)) {
            try {
                TorrentMetainfoReader.preview(torrent(candidate))
                fail("Non-unique torrent backing path must be refused")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("path"))
            }
        }
        // Sharing a parent DIRECTORY is ordinary and must remain supported.
        val siblings = multiWithPaths(
            listOf("Season", "Episode01.mkv") to 3L,
            listOf("Season", "Episode02.mkv") to 4L,
            listOf("Other", "Episode01.mkv") to 2L)
        val valid = TorrentMetainfoReader.preview(torrent(siblings))
        assertEquals(9L, valid.sizeBytes)
        assertEquals(3, valid.fileCount)
    }

    @Test fun countsDistinctPlausibleTrackersAndFlagsTrackerless() {
        assertEquals(1, TorrentMetainfoReader.preview(torrent(singleInfo)).trackerCount)
        val none = ("d4:info" + singleInfo + "e").toByteArray(Charsets.UTF_8)
        assertEquals(0, TorrentMetainfoReader.preview(none).trackerCount)
        fun b(text: String) = "${text.length}:$text"
        val list = ("d" + b("announce") + b("udp://t.example:6969") + b("announce-list") +
            "ll" + b("udp://t.example:6969") + "el" + b("https://t2.example/announce") + b("not a url") + "ee" +
            b("info") + singleInfo + "e").toByteArray(Charsets.UTF_8)
        assertEquals(2, TorrentMetainfoReader.preview(list).trackerCount)
    }

    @Test fun countsMagnetTrackerParameters() {
        val hash = "a".repeat(40)
        assertEquals(0, TorrentMetainfoReader.magnetTrackerCount("magnet:?xt=urn:btih:$hash&dn=x"))
        assertEquals(2, TorrentMetainfoReader.magnetTrackerCount(
            "magnet:?xt=urn:btih:$hash&tr=udp%3A%2F%2Fa%3A1&TR=https%3A%2F%2Fb%2Fannounce&tr=udp%3A%2F%2Fa%3A1&tr="))
    }

    @Test fun malformedAndNonsensicalMagnetTrackersNeverCrashOrHideWarning() {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        for (parameter in listOf(
            "tr=%", "tr=%G0", "tr=%FF", "tr=not-a-tracker",
            "tr=https%3A%2F%2F", "tr=udp%3A%2F%2Ftracker.example",
            "tr=ftp%3A%2F%2Ftracker.example%2Ffile",
            "tr=http%3A%2F%2Fuser%3Apass%40tracker.example%2Fannounce"
        )) {
            assertEquals("Bad parameter: " + parameter, 0,
                TorrentMetainfoReader.magnetTrackerCount(magnet + "&" + parameter))
        }
        assertEquals(0, TorrentMetainfoReader.magnetTrackerCount(magnet + "x".repeat(8192)))
        assertEquals(0, TorrentMetainfoReader.magnetTrackerCount("garbage?tr=https%3A%2F%2Ftracker.example"))
    }

    @Test fun magnetTrackerAdviceDeduplicatesOnlyUsableHttpHttpsUdpEndpoints() {
        val magnet = "magnet:?xt=urn:btih:" + "a".repeat(40)
        val params = "&tr=udp%3A%2F%2Ftracker.example%3A6969" +
            "&TR=UDP%3A%2F%2FTRACKER.EXAMPLE%3A6969" +
            "&tr=https%3A%2F%2Ftracker.example%2Fannounce" +
            "&tr=%ZZ&tr=http%3A%2F%2F"
        assertEquals(2, TorrentMetainfoReader.magnetTrackerCount(magnet + params))
    }

    @Test fun malformedTorrentAnnounceDoesNotCountAsWorkingTracker() {
        val malformed = listOf(
            "not a tracker",
            "https:///",
            "udp://tracker.example",
            "http://name:password@tracker.example/announce",
            "ftp://tracker.example/announce"
        )
        malformed.forEach { tracker ->
            val length = tracker.toByteArray(Charsets.UTF_8).size
            val bytes = ("d8:announce" + length + ":" + tracker +
                "4:info" + singleInfo + "e").toByteArray(Charsets.UTF_8)
            assertEquals("Bad tracker: " + tracker, 0,
                TorrentMetainfoReader.preview(bytes).trackerCount)
        }
    }
    /** Data-integrity: new remote Add drops foreign resume, retaining byte-exact info and trackers. */
    @Test fun newRemoteAddKeepsOriginalInfoAndTrackersButNotForeignSessionState() {
        val original = ("d8:announce14:http://ignored4:info" + singleInfo +
            "17:libtorrent_resumed5:filesld8:priorityi0eeee" +
            "8:rtorrentd5:statei0eee").toByteArray()
        val before = original.copyOf()
        val prepared = TorrentMetainfoReader.forNewRemoteAdd(original)
        assertArrayEquals(torrent(singleInfo), prepared)
        assertEquals(TorrentMetainfoReader.preview(original).infoHashV1,
            TorrentMetainfoReader.preview(prepared).infoHashV1)
        assertArrayEquals("Source document remains unchanged", before, original)
        assertArrayEquals("Ordinary metainfo is not reencoded", torrent(singleInfo),
            TorrentMetainfoReader.forNewRemoteAdd(torrent(singleInfo)))
    }

}
