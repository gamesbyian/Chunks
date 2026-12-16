package io.github.gamesbyian.chunks.engine

import io.github.gamesbyian.chunks.LocalWebDavDelivery
import io.github.gamesbyian.chunks.LocalPinnedPayloadRead
import io.github.gamesbyian.chunks.storage.sha256
import io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import java.io.IOException
import java.io.File
import java.util.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** Use the actual verified resume database required for pure v2 registration. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35], shadows = [ResumeHostOsShadow::class])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class LocalWebDavSourceTest {
    @get:Rule val temp = TemporaryFolder()
    private val engines = ArrayList<LocalTorrentEngine>()

    @Before fun native() = DesktopLibtorrent.ensureLoaded()
    @After fun stop() { engines.forEach { runCatching { it.close() } } }

    private fun engine(state: File? = null) = LocalTorrentEngine(LocalEngineConfig(listenInterfaces = "127.0.0.1:0",
        allowMultipleConnectionsPerIp = true, stateDirectory = state)).also { it.start(); engines += it }

    @Test fun completedFolderMembersHaveIndependentProofAndReceiptScopes() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val folder = File(dir, "album").apply { mkdir() }
            val first = File(folder, "first.bin").apply {
                writeBytes(ByteArray(65537).also { Random(if (pure) 42L else 43L).nextBytes(it) })
            }
            val second = File(folder, "second.bin").apply {
                writeBytes(ByteArray(65537).also { Random(50L).nextBytes(it) })
            }
            val torrent = TorrentBuilder().path(folder).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val row = requireNotNull(engine.exactStatus(id))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row))
            val options = LocalWebDavDelivery.reviewSources(engine, row)
            assertEquals(setOf("album/first.bin", "album/second.bin"), options.map { it.memberPath }.toSet())
            assertEquals(2, options.map { it.scope }.distinct().size)
            val selected = options.single { it.name == first.name }
            assertEquals(sha256((id.encode() + "\u0000album/first.bin").encodeToByteArray()), selected.scope)
            fun capture(bytes: ByteArray) = LocalPinnedPayloadRead.Result(sha256(bytes), bytes)
            assertTrue(LocalWebDavDelivery.verifyCapture(selected, capture(first.readBytes())) { true })
            assertThrows(IOException::class.java) {
                LocalWebDavDelivery.verifyCapture(selected, capture(second.readBytes())) { true }
            }
            assertTrue(LocalWebDavDelivery.reviewSources(engine, row.copy(nativeReviewToken = "expired")).isEmpty())
            assertTrue(LocalWebDavDelivery.reviewSources(engine, row.copy(savePath = folder.absolutePath)).isEmpty())
        }
    }

    @Test fun verifiesSingleFileAgainstTheExactNativeOwnerAndBothHybridHashes() {
        val engine = engine(temp.newFolder("state"))
        for (pure in listOf(true, false)) {
            val dir = temp.newFolder("source-$pure")
            val file = File(dir, "fixture.bin").apply {
                writeBytes(ByteArray(65537).also { Random(if (pure) 55L else 56L).nextBytes(it) })
            }
            val torrent = TorrentBuilder().path(file).pieceSize(16384).apply {
                if (pure) flags(TorrentBuilder.V2_ONLY)
            }.generate().entry().bencode()
            val id = TorrentMetainfoReader.inspectV2(torrent).identity
            val added = (engine.addStoppedChecked(torrent, dir, id) as LocalAddResult.AddedStopped).status
            assertEquals(LocalCommandOutcome.VERIFIED, engine.recheckRegistration(added).outcome)
            val row = requireNotNull(engine.exactStatus(id))
            val source = requireNotNull(LocalWebDavDelivery.reviewSource(engine, row))
            val bytes = file.readBytes()
            fun capture(content: ByteArray) = LocalPinnedPayloadRead.Result(sha256(content), content)
            assertTrue(LocalWebDavDelivery.verifyCapture(source, capture(bytes)) { true })
            assertFalse(LocalWebDavDelivery.verifyCapture(source, capture(bytes)) { false })
            val other = bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            assertThrows(IOException::class.java) {
                LocalWebDavDelivery.verifyCapture(source, capture(other)) { true }
            }
            val hash = requireNotNull(id.v2)
            val collision = id.copy(v2 = hash.dropLast(1) + if (hash.last() == '0') '1' else '0')
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(verifiedV2Identity = collision)))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(nativeReviewToken = "old")))
            assertNull(LocalWebDavDelivery.reviewSource(engine, row.copy(savePath = dir.parentFile.absolutePath)))
            assertEquals(sha256((id.encode() + "\u0000fixture.bin").encodeToByteArray()), source.scope)
            assertArrayEquals(bytes, file.readBytes())
        }
    }
}
