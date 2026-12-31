package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.MappingCheck
import io.github.gamesbyian.chunks.MappedTree
import io.github.gamesbyian.chunks.RemotePathMapper
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.SSHClient
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The production reader against a real, disposable OpenSSH server on this machine. */
class SftpReadTreeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun placesAreExact() {
        val pin = "SHA256:" + "A".repeat(43)
        val place = requireNotNull(SftpReadPlace.of("sftp://Box.Example:2222/", "me", pin, "/home/me/my files/.done"))
        assertEquals(SftpReadPlace("box.example", 2222, "me", pin, "/home/me/my files/.done"), place)
        assertEquals(22, SftpReadPlace.of("box.example", "me", pin, "/x")?.port)
        for (server in listOf("", "a:b", "a:0", "me@a", "a/b", "http://a", "a:22:22"))
            assertNull(server, SftpReadPlace.of(server, "me", pin, "/x"))
        assertNull(SftpReadPlace.of("a", "me", pin, "/"))
        assertNull(SftpReadPlace.of("a", "me", pin, "/x/../y"))
        assertNull(SftpReadPlace.of("a", "me", "MD5:00", "/x"))
    }

    @Test fun closingDuringRouteSelectionRetiresTheSignInBeforeTheWorkerReturns() {
        val place = requireNotNull(SftpReadPlace.of("127.0.0.1:1", "fixture", "SHA256:" + "A".repeat(43), "/library"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        val tree = SftpReadTree(place, { _, _, current ->
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            assertFalse(current.asBoolean)
            null
        }, { true }, { _, _ -> fail("A retired route must never authenticate") })
        try {
            val read = threads.submit<MappedTree.Node?> { tree.root() }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            threads.submit { tree.close() }.get(3, TimeUnit.SECONDS)
            release.countDown()
            val refused = assertThrows(ExecutionException::class.java) { read.get(5, TimeUnit.SECONDS) }
            assertTrue(refused.cause is IOException)
            assertThrows(IOException::class.java) { tree.root() }
        } finally {
            release.countDown()
            threads.shutdownNow()
            tree.close()
        }
    }

    @Test fun directoryBoundsStopScanningAndRecoveryRejectsATruncatedView() {
        val data = temp.newFolder("catalog")
        repeat(256) { File(data, "file-$it").createNewFile() }
        LocalOpenSsh(temp.root).use { server ->
            val place = requireNotNull(SftpReadPlace.of("127.0.0.1:${server.port}", server.user, server.pin, data.absolutePath))
            fun tree(strict: Boolean) = SftpReadTree(place, { _, _, _ -> null }, { true }, server.login, strict)
            tree(false).use { display ->
                val root = server.untilReady(display::root)
                val bounded = display.children(root, 3) {}
                assertEquals(3, bounded.rows)
                assertEquals(3, bounded.nodes.size)
                assertTrue(bounded.truncated)
                val complete = display.children(root, 256) {}
                assertEquals(256, complete.rows)
                assertFalse(complete.truncated)
            }
            tree(true).use { recovery ->
                val root = requireNotNull(recovery.root())
                assertThrows(IOException::class.java) { recovery.children(root, 3) {} }
                assertEquals(256, recovery.children(root, 256) {}.rows)
            }
        }
    }

    @Test fun realServerFilesAreFoundReadAndSoughtWithEveryPieceChecked() = runBlocking {
        val work = temp.root
        LocalOpenSsh(work).use { server ->
            val payload = ByteArray(3_000_017) { (it * 17 + it / 613).toByte() }
            val data = File(work, "my files/tv").apply { mkdirs() }
            File(work, "elsewhere").apply { mkdir() }.resolve("b.mkv").writeBytes(payload)
            File(data, "Show").mkdir()
            // Seedboxes commonly expose finished files through links.
            Files.createSymbolicLink(File(data, "Show/b.mkv").toPath(), File(work, "elsewhere/b.mkv").toPath())
            Files.createSymbolicLink(File(data, "Show/broken").toPath(), File(work, "nothing").toPath())
            File(data, "Show/a.txt").writeText("first")
            val fx = TorrentMetainfoBuilder.build(TorrentMetainfoBuilder.Request("Show", listOf(
                TorrentMetainfoBuilder.Entry(listOf("a.txt"), 5) { "first".byteInputStream() },
                TorrentMetainfoBuilder.Entry(listOf("b.mkv"), payload.size.toLong()) { payload.inputStream() }), pieceLength = 16384))
            val row = ClientTorrent(fx.infoHashV1, "Show", ClientRunState.SEEDING, fx.totalBytes, fx.totalBytes, 0, 0, "/downloads/tv")
            var live = true
            val clients = ArrayList<SSHClient>()
            fun tree(fingerprint: String) = SftpReadTree(requireNotNull(SftpReadPlace.of("127.0.0.1:${server.port}", server.user,
                fingerprint, "$work/my files")), { _, _, _ -> null }, { live }, { ssh, user ->
                clients += ssh
                server.login.authenticate(ssh, user)
            })
            val tree = tree(server.pin)
            server.untilReady { tree.root() }
            val check = RemotePathMapper.check("/downloads", tree, row, fx.torrent)
            assertTrue("$check ${server.log.readText()}", check is MappingCheck.Verified)
            val file = (check as MappingCheck.Verified).files.single { it.path.endsWith("b.mkv") }
            val reader = requireNotNull(file.checkedBytes)(tree) { live }
            assertArrayEquals(payload.copyOfRange(payload.size - 9, payload.size), reader.read(payload.size - 9L, 4096))
            assertArrayEquals(payload.copyOfRange(0, 131_072), reader.read(0, 131_072))
            assertEquals("one sign-in serves every read", 1, clients.size)
            // A dropped connection is reopened, and a changed file is refused.
            clients.single().close()
            assertArrayEquals(payload.copyOfRange(1_500_000, 1_600_000), reader.read(1_500_000, 100_000))
            assertEquals(2, clients.size)
            File(work, "elsewhere/b.mkv").writeBytes(payload.clone().also { it[2_100_000]++ })
            val again = requireNotNull(file.checkedBytes)(tree) { live }
            assertThrows(IOException::class.java) { again.read(2_100_000, 10) }

            assertThrows(IOException::class.java) { tree("SHA256:" + "A".repeat(43)).root() }
            live = false
            assertThrows(IOException::class.java) { tree.root() }
            live = true
            tree.close()
            assertThrows(IOException::class.java) { tree.root() }
            assertTrue(clients.none { it.isConnected })
        }
    }
}
