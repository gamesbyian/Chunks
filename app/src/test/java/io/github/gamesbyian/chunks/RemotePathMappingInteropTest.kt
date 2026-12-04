package io.github.gamesbyian.chunks

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientAddRequest
import io.github.gamesbyian.chunks.rpc.ClientAddSource
import io.github.gamesbyian.chunks.rpc.ClientOperationOutcome
import io.github.gamesbyian.chunks.rpc.ClientOperations
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.QBittorrentClient
import io.github.gamesbyian.chunks.rpc.RemoteCredentials
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F03.24 against REAL qBittorrent (tools/interop/start_local_clients.sh). qBittorrent
 * seeds a unique fixture in its own folder. This device reaches the same bytes under a
 * different path, as a container's "/downloads" is a host folder, and reads them through
 * the production Android folder adapter over a documents provider. The client's own
 * reported folder and exported torrent drive the test-read; a same-named decoy folder
 * is refused; the job and its files are unchanged. Prints no endpoint or credential.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RemotePathMappingInteropTest {
    @get:Rule val temp = TemporaryFolder()
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun aRealClientsFolderIsFoundUnderAnotherNameByItsPieces() = runBlocking {
        val url = System.getenv("CHUNKS_INTEROP_QBITTORRENT_URL").orEmpty()
        val remoteDir = System.getenv("CHUNKS_INTEROP_QBITTORRENT_PAYLOAD_DIR").orEmpty()
        assumeTrue("Needs the local qBittorrent daemon", url.isNotBlank() && remoteDir.isNotBlank())
        val client = QBittorrentClient(RemoteCredentials(url,
            System.getenv("CHUNKS_INTEROP_QBITTORRENT_USER").orEmpty(), System.getenv("CHUNKS_INTEROP_QBITTORRENT_PASS").orEmpty()))
        val ops = ClientOperations(client, 60, 500)

        val random = SecureRandom()
        val name = "chunks-paths-" + java.lang.Long.toString(System.nanoTime() and Long.MAX_VALUE, 36)
        val files = linkedMapOf("disc 1/a.bin" to ByteArray(150_000).also(random::nextBytes),
            "b.bin" to ByteArray(70_003).also(random::nextBytes))
        val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request(name,
            files.map { (f, b) -> TorrentMetainfoBuilder.Entry(f.split('/'), b.size.toLong()) { b.inputStream() } },
            pieceLength = 16 * 1024))
        val jobDir = File(remoteDir, "paths-" + fx.infoHashV1.take(8))
        files.forEach { (f, b) -> File(jobDir, "$name/$f").apply { parentFile!!.mkdirs() }.writeBytes(b) }
        try {
            val added = ops.add(ClientAddRequest(ClientAddSource.TorrentFile(fx.torrent), jobDir.absolutePath, startNow = true))
            assertTrue("add: $added", added is ClientOperationOutcome.Verified)
            var seeded = client.torrent(fx.infoHashV1)
            for (i in 0 until 120) {
                if (seeded?.completedBytes == fx.totalBytes && seeded.runState != ClientRunState.CHECKING) break
                delay(500); seeded = client.torrent(fx.infoHashV1)
            }
            val torrent = requireNotNull(seeded)
            assertEquals("qBittorrent verified its own copy", fx.totalBytes, torrent.completedBytes)
            assertEquals("the client's own name for the folder", jobDir.absolutePath, torrent.downloadDirectory?.trimEnd('/'))
            val exported = client.metainfo(fx.infoHashV1)

            // This device's name for the same bytes is a different path.
            val share = File(temp.root, "share-on-device").toPath()
            Files.createSymbolicLink(share, File(remoteDir).toPath())
            val tree = TestTreeProvider.install(share.toFile())
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val check = RemotePathMapper.check(remoteDir, SafMappedTree(context, tree), torrent, exported)
            check as MappingCheck.Verified
            assertEquals(listOf("$name/disc 1/a.bin", "$name/b.bin"), check.files.map { it.path })

            val decoy = temp.newFolder("decoy")
            files.forEach { (f, b) -> File(decoy, "paths-${fx.infoHashV1.take(8)}/$name/$f").apply { parentFile!!.mkdirs() }.writeBytes(ByteArray(b.size)) }
            val decoyCheck = RemotePathMapper.check(remoteDir, FileMappedTree(decoy), torrent, exported) as MappingCheck.Refused
            assertEquals(MappingCheck.Reason.HASH_DIFFERS, decoyCheck.reason)
            val outside = RemotePathMapper.check("$remoteDir-other", SafMappedTree(context, tree), torrent, exported) as MappingCheck.Refused
            assertEquals(MappingCheck.Reason.NOT_UNDER_ROOT, outside.reason)

            val after = requireNotNull(client.torrent(fx.infoHashV1))
            assertEquals(torrent.downloadDirectory, after.downloadDirectory)
            assertEquals(fx.totalBytes, after.completedBytes)
            files.forEach { (f, b) -> assertTrue(f, File(jobDir, "$name/$f").readBytes().contentEquals(b)) }
            println("CHUNKS_REMOTE_PATH_MAPPING: client=qbittorrent pieces_matched=${check.pieces} files=${check.files.size} " +
                "decoy=${decoyCheck.reason} outside_root=${outside.reason} client_unchanged=true")
        } finally {
            runCatching { ops.remove(fx.infoHashV1, deleteData = false) }
            jobDir.deleteRecursively()
        }
    }
}
