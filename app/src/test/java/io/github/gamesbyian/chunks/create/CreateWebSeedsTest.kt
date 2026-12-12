package io.github.gamesbyian.chunks.create

import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Entry
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder.Request
import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import org.junit.Assert.*
import org.junit.Test
import org.libtorrent4j.TorrentInfo

class CreateWebSeedsTest {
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
