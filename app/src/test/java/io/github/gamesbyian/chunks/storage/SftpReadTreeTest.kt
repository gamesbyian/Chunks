package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.MappingCheck
import io.github.gamesbyian.chunks.RemotePathMapper
import io.github.gamesbyian.chunks.create.TorrentMetainfoBuilder
import io.github.gamesbyian.chunks.rpc.ClientRunState
import io.github.gamesbyian.chunks.rpc.ClientTorrent
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.SSHClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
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

    @Test fun realServerFilesAreFoundReadAndSoughtWithEveryPieceChecked() = runBlocking {
        val server = File("/usr/sbin/sshd")
        assumeTrue("Needs OpenSSH server", server.canExecute() && File("/usr/bin/ssh-keygen").canExecute())
        val work = temp.root
        fun keygen(name: String) = assertEquals(0, ProcessBuilder("/usr/bin/ssh-keygen", "-q", "-N", "", "-t", "ed25519",
            "-f", File(work, name).path).redirectErrorStream(true).start().waitFor())
        keygen("host"); keygen("user")
        File(work, "authorized").writeText(File(work, "user.pub").readText())
        val port = ServerSocket(0).use { it.localPort }
        File(work, "config").writeText("ListenAddress 127.0.0.1\nPort $port\nHostKey $work/host\nPidFile none\n" +
            "AuthorizedKeysFile $work/authorized\nStrictModes no\nUsePAM no\nPasswordAuthentication no\nSubsystem sftp internal-sftp\n")
        File("/run/sshd").let { if (!it.exists()) it.mkdirs() }
        val log = File(work, "log")
        val process = ProcessBuilder(server.path, "-D", "-e", "-f", "$work/config").redirectErrorStream(true).redirectOutput(log).start()
        try {
            val printed = ProcessBuilder("/usr/bin/ssh-keygen", "-lf", "$work/host.pub").start()
            val pin = printed.inputStream.bufferedReader().readText().split(' ')[1]
            val name = System.getProperty("user.name")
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
            fun tree(fingerprint: String) = SftpReadTree(requireNotNull(SftpReadPlace.of("127.0.0.1:$port", name,
                fingerprint, "$work/my files")), { _, _, _ -> null }, { live }, { ssh, user ->
                clients += ssh
                ssh.authPublickey(user, "$work/user")
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            val tree = tree(pin)
            while (runCatching { tree.root() }.getOrNull() == null) {
                check(System.nanoTime() < deadline) { log.readText() }
                Thread.sleep(50)
            }
            val check = RemotePathMapper.check("/downloads", tree, row, fx.torrent)
            assertTrue("$check ${log.readText()}", check is MappingCheck.Verified)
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
        } finally { process.destroy(); process.waitFor(5, TimeUnit.SECONDS) }
    }
}
