package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentInfo

class CreateWebSeedsTest {
    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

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
