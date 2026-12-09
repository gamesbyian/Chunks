package io.github.gamesbyian.chunks.rpc

import io.github.gamesbyian.chunks.engine.DesktopLibtorrent
import io.github.gamesbyian.chunks.engine.LocalResumeIdentity
import io.github.gamesbyian.chunks.model.TorrentIdentity
import io.github.gamesbyian.chunks.model.TorrentMagnetTopics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.AddTorrentParams
import org.libtorrent4j.TorrentInfo
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.libtorrent
import java.security.MessageDigest

class TorrentV2DefinitionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun officialCreatorV2MatchesFullNativeDigestAndFileGeometry() {
        val bytes = fixture("v2")
        val definition = TorrentMetainfoReader.inspectV2(bytes)
        assertEquals(TorrentIdentity(null, V2), definition.identity)
        assertEquals(listOf("a.bin", "b.bin"), definition.files.map { it.path })
        assertEquals(listOf(3L, 65537L), definition.files.map { it.length })
        assertEquals(listOf(0L, 32768L), definition.files.map { it.offset })
        assertEquals(32768L, definition.pieceLength)

        DesktopLibtorrent.ensureLoaded()
        val native = TorrentInfo(bytes)
        assertTrue(native.hasV2())
        assertFalse(native.hasV1())
        assertEquals(V2, native.infoHashes().swig().getV2().to_hex())
        assertEquals(V2.take(40), native.infoHashes().best.toHex())
        assertEquals(definition.identity, LocalResumeIdentity.verifyV2Definition(bytes, native)?.identity)
        assertNull(LocalResumeIdentity.verifyV2Definition(fixture("hybrid"), native))
        assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoReader.preview(bytes) }
    }

    @Test fun officialCreatorHybridHasBothDigestsAndNativeMatchingPayloadOffsets() {
        val bytes = fixture("hybrid")
        val definition = TorrentMetainfoReader.inspectV2(bytes)
        assertEquals(TorrentIdentity(HYBRID_V1, HYBRID_V2), definition.identity)
        DesktopLibtorrent.ensureLoaded()
        val native = TorrentInfo(bytes)
        assertTrue(native.hasV1() && native.hasV2())
        assertEquals(HYBRID_V1, native.infoHashes().v1.toHex())
        assertEquals(HYBRID_V2, native.infoHashes().swig().getV2().to_hex())
        val files = native.files()
        val payload = (0 until files.numFiles()).filterNot(files::padFileAt)
        assertEquals(definition.files.map { it.offset }, payload.map(files::fileOffset))
        assertEquals(definition.files.map { it.length }, payload.map(files::fileSize))
        assertEquals(definition.identity, LocalResumeIdentity.verifyV2Definition(bytes, native)?.identity)
        assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoReader.preview(bytes) }
    }

    @Test fun refusesCorruptWrongCountMissingAndUnsortedPieceLayers() {
        val bytes = fixture("v2")
        val lastLayerByte = bytes.lastIndex - 2
        val corrupt = bytes.copyOf().apply { this[lastLayerByte] = (this[lastLayerByte].toInt() xor 1).toByte() }
        assertThrows(IllegalArgumentException::class.java) { TorrentMetainfoReader.inspectV2(corrupt) }
        val missing = bytes.toString(Charsets.ISO_8859_1).substringBefore("12:piece layers") + "e"
        assertThrows(IllegalStateException::class.java) {
            TorrentMetainfoReader.inspectV2(missing.toByteArray(Charsets.ISO_8859_1))
        }
        for ((old, replacement) in listOf(
            "96:" to "95:",
            "12:meta versioni2e4:name7:fixture" to "4:name7:fixture12:meta versioni2e",
            "12:meta versioni2e" to "12:meta versioni2e12:meta versioni2e",
            "5:a.bin" to "2:.."
        )) {
            assertThrows(RuntimeException::class.java) { TorrentMetainfoReader.inspectV2(replace(bytes, old, replacement)) }
        }
    }

    @Test fun destinationPieceProofUsesExactFileRangesIncludingTheShortPaddedTail() {
        val payloads = listOf("abc".toByteArray(), ByteArray(65537) { (it % 251).toByte() })
        for (format in listOf("v2", "hybrid")) {
            val definition = TorrentMetainfoReader.inspectV2(fixture(format))
            assertNull(definition.piece(-1, 0))
            assertNull(definition.piece(2, 0))
            assertNull(definition.piece(1, -1))
            assertNull(definition.piece(1, Long.MAX_VALUE))
            assertNull(definition.piece(0, 1))
            assertNull(definition.piece(1, 3))
            for ((fileIndex, lengths) in listOf(listOf(3), listOf(32768, 32768, 1)).withIndex()) {
                for ((ordinal, length) in lengths.withIndex()) {
                    val piece = requireNotNull(definition.piece(fileIndex, ordinal.toLong()))
                    val offset = ordinal * 32768
                    assertEquals(offset.toLong(), piece.offsetInFile)
                    assertEquals(length, piece.length)
                    val bytes = payloads[fileIndex].copyOfRange(offset, offset + length)
                    assertTrue(piece.matches(bytes))
                    assertFalse(piece.matches(bytes.copyOf(bytes.size - 1)))
                    assertFalse(piece.matches(bytes.copyOf(bytes.size + 1)))
                    bytes[0] = (bytes[0].toInt() xor 1).toByte()
                    assertFalse(piece.matches(bytes))
                }
            }
        }
    }

    @Test fun refusesChangedHybridPaddingAndPathEvenWhenV1PieceCountIsPlausible() {
        val bytes = fixture("hybrid")
        for ((old, replacement) in listOf(
            "4:pathl5:b.bin" to "4:pathl5:c.bin",
            "6:lengthi32765e" to "6:lengthi32764e"
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                TorrentMetainfoReader.inspectV2(replace(bytes, old, replacement))
            }
        }
    }

    @Test fun hybridDestinationPieceRequiresBothHashesAndTheDeclaredV1Padding() {
        val source = fixture("hybrid")
        val digestField = "6:pieces80:"
        val digestStart = source.toString(Charsets.ISO_8859_1).indexOf(digestField) + digestField.length
        assertTrue(digestStart >= digestField.length)
        val payload = "abc".toByteArray()
        val sha1 = MessageDigest.getInstance("SHA-1")
        val padded = sha1.digest(payload.copyOf(32768))
        assertTrue(padded.contentEquals(source.copyOfRange(digestStart, digestStart + 20)))

        val original = TorrentMetainfoReader.inspectV2(source)
        val conflicting = source.copyOf().apply { sha1.digest(payload).copyInto(this, digestStart) }
        val definition = TorrentMetainfoReader.inspectV2(conflicting)
        assertEquals(original.files, definition.files)
        assertTrue(requireNotNull(original.piece(0, 0)).matches(payload))
        assertFalse(requireNotNull(definition.piece(0, 0)).matches(payload))
        // A disagreement in the earlier short range does not change the
        // following file's v1 piece indices or its independent v2 layer.
        assertTrue(requireNotNull(definition.piece(1, 1)).matches(
            ByteArray(32768) { ((32768 + it) % 251).toByte() }))
    }

    @Test fun exactMagnetTopicsRequireTheMatchingDefinitionAndVersionedStorageNeverTruncates() {
        val hybrid = TorrentMetainfoReader.inspectV2(fixture("hybrid")).identity
        val magnet = "magnet:?xt=urn%3Abtih%3A$HYBRID_V1&xt=urn:btmh:1220$HYBRID_V2"
        assertTrue(TorrentMagnetTopics.parse(magnet).matches(hybrid))
        assertFalse(TorrentMagnetTopics.parse(magnet).matches(TorrentIdentity(HYBRID_V1, V2)))
        assertFalse(TorrentMagnetTopics.parse("magnet:?xt=urn:btih:${V2.take(40)}").matches(TorrentIdentity(null, V2)))
        assertThrows(IllegalArgumentException::class.java) {
            TorrentMagnetTopics.parse("$magnet&xt=urn:btmh:1220$V2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TorrentMagnetTopics.parse("magnet:?xt=urn:btmh:1220${V2.take(40)}")
        }
        val sameLocator = TorrentIdentity(null, V2.dropLast(1) + "4")
        for (identity in listOf(hybrid, TorrentIdentity(HYBRID_V1, null), TorrentIdentity(null, V2), sameLocator)) {
            assertEquals(identity, TorrentIdentity.decode(identity.encode()))
        }
        assertFalse(sameLocator.encode() == TorrentIdentity(null, V2).encode())
        assertNull(TorrentIdentity.decode(HYBRID_V1))
        assertNull(TorrentIdentity.decode(hybrid.encode().replaceFirst("1:", "2:")))
    }

    @Test fun nativeResumeReadbackRetainsFullDigestsSeparatelyFromTheLegacyLocator() {
        DesktopLibtorrent.ensureLoaded()
        for (format in listOf("v2", "hybrid")) {
            val bytes = fixture(format)
            val expected = TorrentMetainfoReader.inspectV2(bytes).identity
            val metadata = temp.newFile("$format.torrent").apply { writeBytes(bytes) }
            val loadError = error_code()
            val params = AddTorrentParams(libtorrent.load_torrent_file(metadata.absolutePath, loadError,
                org.libtorrent4j.swig.load_torrent_limits()))
            assertEquals(0, loadError.value())
            val originalNative = requireNotNull(params.torrentInfo)
            val exported = requireNotNull(LocalResumeIdentity.exportNativeMetainfo(params))
            assertEquals(expected, LocalResumeIdentity.verifyV2Definition(exported, originalNative)?.identity)
            val saved = AddTorrentParams.writeResumeDataBuf(params)
            val error = error_code()
            val restored = libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(saved), error)
            assertEquals(0, error.value())
            val restoredParams = AddTorrentParams(restored)
            val info = requireNotNull(restoredParams.torrentInfo)
            val native = info.infoHashes()
            assertEquals(expected.v1, if (native.hasV1()) native.v1.toHex() else null)
            assertEquals(expected.v2, native.swig().getV2().to_hex())
            assertEquals(40, native.best.toHex().length)
            assertEquals(expected, LocalResumeIdentity.read(info))
            // The retained original definition still proves the exact readback and
            // each file's native path, offset and root when re-export is incomplete.
            assertEquals(expected, LocalResumeIdentity.verifyV2Definition(bytes, info)?.identity)
            val corruptLayer = bytes.copyOf().apply { this[lastIndex - 2] = (this[lastIndex - 2].toInt() xor 1).toByte() }
            assertNull(LocalResumeIdentity.verifyV2Definition(corruptLayer, info))
            // The pinned writer retains the hashes but cannot re-export a valid
            // layer for these newly loaded, unverified resume records.
            val restoredMetainfo = LocalResumeIdentity.exportNativeMetainfo(restoredParams)
            assertNull(restoredMetainfo?.let { LocalResumeIdentity.verifyV2Definition(it, info) })
        }
    }

    @Test fun validatesNativeSingleFileWithAnAdvisoryNameAndAnEmptyTrailingFile() {
        DesktopLibtorrent.ensureLoaded()
        val root = requireNotNull(TorrentMetainfoReader.inspectV2(fixture("v2")).files.first().piecesRoot)
        val leaf = "d0:d6:lengthi3e11:pieces root32:" + root.hexToByteArray().toString(Charsets.ISO_8859_1) + "ee"
        val entries = listOf("5:a.bin$leaf", "5:a.bin${leaf}5:c.bind0:d6:lengthi0eee")
        for ((index, tree) in entries.withIndex()) {
            val bytes = ("d4:infod9:file treed${tree}e12:meta versioni2e4:name8:advisory" +
                "12:piece lengthi32768ee12:piece layersdee").toByteArray(Charsets.ISO_8859_1)
            val info = TorrentInfo(bytes)
            val definition = requireNotNull(LocalResumeIdentity.verifyV2Definition(bytes, info))
            assertEquals(if (index == 0) "a.bin" else "advisory/a.bin", info.files().filePath(0))
            if (index == 1) {
                assertEquals(0L, definition.files.last().length)
                assertNull(definition.piece(1, 0))
            }
        }
    }

    @Test fun nativeV1ResumeCanProveItsExactLegacyBindingFromTheRetainedDefinition() {
        DesktopLibtorrent.ensureLoaded()
        val bytes = ("d4:infod6:lengthi3e4:name5:a.bin12:piece lengthi16384e6:pieces20:" +
            "01234567890123456789" + "ee").toByteArray()
        val expected = TorrentIdentity(TorrentMetainfoReader.preview(bytes).infoHashV1, null)
        val params = AddTorrentParams().apply { setTorrentInfo(TorrentInfo(bytes)) }
        val error = error_code()
        val saved = AddTorrentParams.writeResumeDataBuf(params)
        val restored = AddTorrentParams(libtorrent.read_resume_data_ex(Vectors.bytes2byte_vector(saved), error))
        assertEquals(0, error.value())
        assertEquals(expected, LocalResumeIdentity.read(requireNotNull(restored.torrentInfo)))
        val exported = requireNotNull(LocalResumeIdentity.exportNativeMetainfo(restored))
        assertEquals(expected, LocalResumeIdentity.verifyLegacyV1Definition(exported, expected))
    }

    // BEP 52 reference creator, piece size 32768, empty tracker. a.bin = "abc",
    // b.bin = 65537 bytes with byte i equal to i % 251. Hashes are the creator's output.
    private fun fixture(format: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/bep52/$format.torrent")).use { it.readBytes() }

    private fun replace(bytes: ByteArray, old: String, replacement: String): ByteArray {
        val text = bytes.toString(Charsets.ISO_8859_1)
        assertTrue(text.contains(old))
        return text.replaceFirst(old, replacement).toByteArray(Charsets.ISO_8859_1)
    }

    private companion object {
        const val V2 = "f70d723b1225a9464475f4bd6eda3b8f3f8351e860161c0af4bb9a07b5ea5803"
        const val HYBRID_V1 = "b70fcdad793557516af6ac2a212113772ef6d95e"
        const val HYBRID_V2 = "833747dc06519439e142a286baeade438898b2a13abce011308593a4c5a46a51"
    }
}
