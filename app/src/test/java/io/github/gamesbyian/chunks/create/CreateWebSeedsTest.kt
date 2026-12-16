package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentInfo

class CreateWebSeedsTest {
    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    @Test fun trackerlessBootstrapSurvivesNativeExportWithoutChangingIdentityOrMagnet() {
        DesktopLibtorrent.ensureLoaded()
        // Parsing only. No native session, sockets, resolution or contact.
        val files = listOf(Entry(listOf("sample.bin"), 17001L) { ByteArray(17001) { 3 }.inputStream() })
        val nodes = listOf("93.184.216.34:6881", "93.184.216.34:65535")
        for ((hybrid, pure) in listOf(false to false, true to false, false to true)) {
            val request = Request("sample.bin", files, hybrid = hybrid)
            val plain = TorrentMetainfoBuilder.buildForShare(request, pure)
            val result = TorrentMetainfoBuilder.buildForShare(Request("sample.bin", files, hybrid = hybrid, bootstrapNodes = nodes), pure)
            assertEquals(plain.magnet, result.magnet)
            assertFalse(requireNotNull(result.magnet).contains("93.184"))
            if (!pure) assertEquals((plain as TorrentMetainfoBuilder.Result).infoHashV1,
                (result as TorrentMetainfoBuilder.Result).infoHashV1)
            if (pure || hybrid) assertEquals(plain.infoHashV2, result.infoHashV2)
            fun checkNodes(bytes: ByteArray): ByteArray {
                val source = temp.newFile().apply { writeBytes(bytes) }
                val params = org.libtorrent4j.swig.libtorrent.load_torrent_file(source.absolutePath)
                try {
                    val observed = params.dht_nodes
                    assertEquals(nodes, (0 until observed.size).map {
                        val pair = observed.get(it)
                        "${pair.first}:${pair.second}"
                    })
                    // The default exporter deliberately drops DHT nodes. Confirm
                    // that opt-in export of the original params keeps them.
                    val ordinary = org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(params)
                    try {
                        val plainBytes = org.libtorrent4j.Vectors.byte_vector2bytes(ordinary)
                        assertFalse(org.libtorrent4j.Entry.bdecode(plainBytes).dictionary().containsKey("nodes"))
                    } finally { ordinary.delete() }
                    val raw = org.libtorrent4j.swig.libtorrent.write_torrent_file(
                        params, org.libtorrent4j.swig.libtorrent.getInclude_dht_nodes())
                    return try { org.libtorrent4j.Entry(raw).bencode() } finally { raw.delete() }
                } finally { params.delete() }
            }
            val exportedBytes = checkNodes(result.torrent)
            checkNodes(exportedBytes)
        }
    }

    @Test fun bootstrapRefusesSensitiveAndAmbiguousAddressesBeforeReadingPayload() {
        val file = Entry(listOf("x"), 1L) { error("must not hash the payload") }
        val valid = "93.184.216.34:6881"
        fun invalidRequest(bootstrapNodes: List<String> = listOf(valid), private: Boolean = false,
            trackerTiers: List<List<String>> = emptyList()) = Request("x", listOf(file),
                private = private, trackerTiers = trackerTiers, bootstrapNodes = bootstrapNodes)
        val invalid = listOf("127.0.0.1:6881", "10.0.0.1:6881", "172.31.0.1:6881", "100.64.0.1:6881",
            "192.168.1.1:6881", "169.254.1.1:6881", "198.18.0.1:6881", "224.0.0.1:6881", "0.0.0.0:5555",
            "93.184.216.34:65536", "93.184.216.34:80", "93.184.216.34:06881", "093.184.216.34:6881",
            "host.example:6881", "user@93.184.216.34:6881", "93.184.216.34:6881/x", "93.184.216.34:6881#token")
        val bad = invalid.map { invalidRequest(bootstrapNodes = listOf(it)) } + listOf(
            invalidRequest(private = true), invalidRequest(trackerTiers = listOf(listOf("https://tracker.example/a"))),
            invalidRequest(bootstrapNodes = listOf(valid, valid)),
            invalidRequest(bootstrapNodes = (1..9).map { "93.184.216.34:${6800 + it}" }))
        bad.forEach { item ->
            assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoBuilder.build(item) }
        }
    }

    @Test fun nativeReaderKeepsBep19ButDropsBep17EvenAlongsideIt() {
        DesktopLibtorrent.ensureLoaded()
        val direct = "https://mirror.example/file.bin"
        val legacy = "https://legacy.example/seed"
        for (includeDirect in listOf(false, true)) {
            val mirrors = if (includeDirect) "8:url-listl${direct.length}:${direct}e" else ""
            val bytes = ("d9:httpseedsl${legacy.length}:${legacy}e" +
                "4:infod6:lengthi4e4:name1:x12:piece lengthi16384e6:pieces20:12345678901234567890e" +
                mirrors + "e").encodeToByteArray()
            val input = org.libtorrent4j.Entry.bdecode(bytes).dictionary()
            assertEquals(legacy, input.getValue("httpseeds").list().single().string())
            val file = temp.newFile().apply { writeBytes(bytes) }
            val params = org.libtorrent4j.swig.libtorrent.load_torrent_file(file.absolutePath)
            try {
                val urls = params.url_seeds
                val expected = if (includeDirect) listOf(direct) else emptyList()
                assertEquals(expected, (0 until urls.size).map { urls.get(it) })
                val raw = org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(params)
                try {
                    val exported = org.libtorrent4j.Vectors.byte_vector2bytes(raw)
                    val fields = org.libtorrent4j.Entry.bdecode(exported).dictionary()
                    assertFalse(fields.containsKey("httpseeds"))
                    assertEquals(expected, fields["url-list"]?.list().orEmpty().map { it.string() })
                    assertEquals(TorrentInfo.bdecode(bytes).infoHashes().v1.toHex(),
                        TorrentInfo.bdecode(exported).infoHashes().v1.toHex())
                } finally { raw.delete() }
            } finally { params.delete() }
        }
    }

    @Test fun nativeReaderConfirmsBothIdentitiesAndExactPublicMirrors() {
        DesktopLibtorrent.ensureLoaded()
        val files = listOf(Entry(listOf("sample.bin"), 17001L) { ByteArray(17001) { 3 }.inputStream() })
        val mirrors = listOf("https://one.example/file.bin", "https://two.example/public/")
        for ((hybrid, v2Only) in listOf(false to false, true to false, false to true)) {
            fun build(urls: List<String>) = TorrentMetainfoBuilder.buildForShare(
                Request("sample.bin", files, hybrid = hybrid, webSeeds = urls), v2Only)
            val original = build(emptyList())
            val shared = build(mirrors)
            assertEquals(original.magnet, shared.magnet)
            assertFalse(requireNotNull(shared.magnet).contains("example"))
            val parsed = org.libtorrent4j.Entry.bdecode(shared.torrent)
            assertEquals(mirrors, parsed.dictionary().getValue("url-list").list().map { it.string() })
            val hashes = TorrentInfo.bdecode(shared.torrent).infoHashes()
            assertEquals(!v2Only, hashes.hasV1())
            assertEquals(hybrid || v2Only, hashes.hasV2())
            if (original is TorrentMetainfoBuilder.Result)
                assertEquals(original.infoHashV1, hashes.v1.toHex().lowercase())
            if (hashes.hasV2()) assertEquals(original.infoHashV2, hashes.swig().getV2().to_hex())
        }
    }

    @Test fun bep38LinksArePartOfTheIdentityAndSurviveNativeExport() {
        DesktopLibtorrent.ensureLoaded()
        val files = listOf(Entry(listOf("x"), 17001L) { ByteArray(17001) { 6 }.inputStream() })
        val related = listOf("0a".repeat(20), "ff".repeat(20))
        val collections = listOf("Example series", "Café")
        for ((hybrid, pure) in listOf(false to false, true to false, false to true)) {
            val plain = TorrentMetainfoBuilder.buildForShare(Request("x", files, hybrid = hybrid), pure)
            val result = TorrentMetainfoBuilder.buildForShare(Request("x", files, hybrid = hybrid,
                similarV1 = related, collectionNames = collections), pure)
            if (!pure) assertNotEquals((plain as TorrentMetainfoBuilder.Result).infoHashV1,
                (result as TorrentMetainfoBuilder.Result).infoHashV1)
            if (pure || hybrid) assertNotEquals(plain.infoHashV2, result.infoHashV2)
            val native = TorrentInfo.bdecode(result.torrent)
            val id = io.github.gamesbyian.chunks.model.TorrentIdentity(
                (result as? TorrentMetainfoBuilder.Result)?.infoHashV1, result.infoHashV2)
            val reader = io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
            val hints = requireNotNull(reader.publicLinks(result.torrent, id))
            assertEquals(related.toSet(), hints.similar)
            assertEquals(2, hints.collections.size)
            assertTrue(hints.collections.all { it.length == 64 && it !in collections })
            assertNull(reader.publicLinks(plain.torrent, id))
            // Loading only TorrentInfo into empty params drops v2 piece layers.
            // Require native serialization of the complete generated definition.
            val source = temp.newFile().apply { writeBytes(result.torrent) }
            val params = org.libtorrent4j.swig.libtorrent.load_torrent_file(source.absolutePath)
            val raw = try { org.libtorrent4j.swig.libtorrent.write_torrent_file_buf_ex(params) }
                finally { params.delete() }
            val exported = try { TorrentInfo.bdecode(org.libtorrent4j.Vectors.byte_vector2bytes(raw)) }
                finally { raw.delete() }
            for (parsed in listOf(native, exported)) {
                assertEquals(related, parsed.similarTorrents().map { it.toHex().lowercase() })
                assertEquals(collections, parsed.collections())
                if (result is TorrentMetainfoBuilder.Result)
                    assertEquals(result.infoHashV1, parsed.infoHashes().v1.toHex().lowercase())
                if (result.infoHashV2 != null)
                    assertEquals(result.infoHashV2, parsed.infoHashes().swig().getV2().to_hex())
            }
        }
    }

    @Test fun privateMalformedOrTruncatedRelatedMetadataNeverOpensFiles() {
        val files = listOf(Entry(listOf("x"), 1L) { error("Opened before validation") })
        val hash = "1a".repeat(20)
        for (request in listOf(
            Request("x", files, private = true, similarV1 = listOf(hash)),
            Request("x", files, private = true, collectionNames = listOf("private")),
            Request("x", files, similarV1 = listOf(hash, hash.uppercase())),
            Request("x", files, similarV1 = listOf(hash.take(39))),
            Request("x", files, similarV1 = listOf("ab".repeat(32))),
            Request("x", files, collectionNames = listOf("α".repeat(65))),
            Request("x", files, collectionNames = listOf("prefix\u202eabc"))
        )) assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoBuilder.build(request) }
    }

    @Test fun refusesPrivateDuplicateAmbiguousAndCredentialBearingAddressesBeforeOpeningFiles() {
        val files = listOf(Entry(listOf("x"), 1L) { error("Opened before validation") })
        fun reject(urls: List<String>, privateTorrent: Boolean = false) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                TorrentMetainfoBuilder.build(Request("folder", files, private = privateTorrent, webSeeds = urls))
            }
            assertFalse(failure.message.orEmpty().contains("secret"))
        }
        val base = "https://mirror.example/"
        reject(listOf(base), true)
        reject(listOf(base, base))
        reject((1..21).map { "https://host$it.example/" })
        for (bad in listOf("http://plain.example/", "https://127.0.0.1/", "https://host.local/",
            "https://secret@host.example/", "https://host.example:8443/", base + "?secret",
            base + "#secret", base + "file", base + "../secret/", base + "%2e%2e/secret/", base + "a b/")) reject(listOf(bad))
    }
}
