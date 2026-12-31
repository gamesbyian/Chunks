package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.WebTraffic
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** O094: the production FTPS delivery over real TLS, stopped at each recorded step, cut mid-file and continued. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class FtpsFolderDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val film = ByteArray(900_001) { (it * 13 + it / 251).toByte() }
    private val subtitles = ByteArray(40_000) { (it * 7).toByte() }

    /** The digest is learned while sending, as for a copy from another server. */
    private fun member(path: String, bytes: ByteArray) =
        FolderDelivery.Member(path.split('/'), bytes.size.toLong()) { use -> use(bytes.inputStream(), "") }
    private val members = listOf(member("Fílm ünd.mkv", film), member("Subs/en.srt", subtitles), member("Subs/empty", ByteArray(0)))

    private fun assertDelivered(folder: File) {
        assertArrayEquals(film, File(folder, "Fílm ünd.mkv").readBytes())
        assertArrayEquals(subtitles, File(folder, "Subs/en.srt").readBytes())
        assertEquals(setOf("Fílm ünd.mkv", "Subs", "Subs/en.srt", "Subs/empty"), folder.walk().drop(1).map { it.relativeTo(folder).path }.toSet())
    }

    private fun stoppedAtEveryStep(disk: File, root: String, client: () -> FtpsClient) {
        var step = 1
        while (true) {
            var saved = State()
            var steps = 0
            val name = "stopped-$step"
            val stopped = runCatching {
                FtpsFolderDelivery(client, root, name, { true }) { next ->
                    saved = next
                    if (++steps == step) throw IOException("process ended")
                }.run(members, State()) {}
            }
            if (stopped.isSuccess) break
            assertEquals("process ended", stopped.exceptionOrNull()?.message)
            val finished = FtpsFolderDelivery(client, root, name, { true }) {}.run(members, saved) {}
            assertEquals(members.map { it.key }.toSet(), finished.verified)
            assertDelivered(File(disk, name))
            step++
        }
        assertTrue("$step", step > 10)
    }

    @Test fun everyRecordedStepCanBeTheLastAndTheNextRunFinishes() {
        for (mlst in listOf(false, true)) {
            val root = temp.newFolder("server-$mlst")
            val disk = File(root, "disk").apply { mkdir() }
            LocalFtps(temp.root, root, mlst).use { server ->
                stoppedAtEveryStep(disk, "/disk", server::client)
                assertEquals("only the request for encryption is sent without it", listOf("PLAIN AUTH TLS"),
                    server.commands.filter { it.startsWith("PLAIN") }.distinct())
            }
        }
    }

    @Test fun aReviewRetiredWhileRecordingTheFolderIntentCannotSendTheCreate() {
        val root = temp.newFolder("retired-review")
        val disk = File(root, "disk").apply { mkdir() }
        LocalFtps(temp.root, root).use { server ->
            var current = true
            val writer = FtpsFolderDelivery({ server.client(owner = { current }) }, "/disk", "Film", { current }) {
                if (it.folder == FolderDelivery.Folder.INTENDED) current = false
            }
            assertEquals("Delivery paused", assertThrows(IOException::class.java) {
                writer.run(members, State()) {}
            }.message)
            assertFalse(server.commands.any { it.startsWith("MKD ") })
            assertFalse(File(disk, "Film").exists())
        }
    }

    @Test fun aChangedRouteStopsNewCommandsOnAnAlreadyOpenConnection() {
        WebTraffic.initialize(RuntimeEnvironment.getApplication())
        val traffic = WebTraffic.DELIVERY
        val previous = traffic.raw()
        val root = temp.newFolder("route-server")
        File(root, "disk").mkdir()
        LocalFtps(temp.root, root).use { server ->
            server.client().use { client ->
                client.open()
                val commands = server.commands.toList()
                try {
                    assertTrue(traffic.save(previous, "127.0.0.1:1081\nftps.test=93.184.216.34"))
                    assertEquals("Route changed", assertThrows(IOException::class.java) {
                        client.makeFolder("/disk/unreviewed")
                    }.message)
                    assertEquals(commands, server.commands.toList())
                    assertFalse(File(root, "disk/unreviewed").exists())
                } finally {
                    assertTrue(traffic.save(traffic.raw(), previous))
                }
            }
        }
    }

    @Test fun aCutFileContinuesUnlessItsBytesDiffer() {
        val root = temp.newFolder("server")
        val disk = File(root, "disk").apply { mkdir() }
        LocalFtps(temp.root, root).use { server ->
            for (changed in listOf(false, true)) {
                val name = "cut-$changed"
                var saved = State()
                server.cutAfter = 300_000
                assertThrows(IOException::class.java) { FtpsFolderDelivery({ server.client() }, "/disk", name, { true }) { saved = it }.run(members, State()) {} }
                server.cutAfter = Long.MAX_VALUE
                val part = File(disk, "$name/${requireNotNull(saved.part)}")
                assertTrue("${part.length()}", part.length() in 300_000L until film.size)
                if (changed) java.io.RandomAccessFile(part, "rw").use { it.seek(10); it.write(1) }
                server.commands.clear()
                FtpsFolderDelivery({ server.client() }, "/disk", name, { true }) {}.run(members, saved) {}
                assertDelivered(File(disk, name))
                assertEquals(!changed, server.commands.any { it.startsWith("APPE ") })
            }
        }
    }

    @Test fun anUnfinishedFileThatGrewAfterItsSizeReadIsRestarted() {
        val root = temp.newFolder("grown")
        val disk = File(root, "disk").apply { mkdir() }
        LocalFtps(temp.root, root).use { server ->
            var saved = State()
            server.cutAfter = 300_000
            assertThrows(IOException::class.java) {
                FtpsFolderDelivery(server::client, "/disk", "Film", { true }) { saved = it }.run(members, State()) {}
            }
            server.cutAfter = Long.MAX_VALUE
            val part = File(disk, "Film/" + requireNotNull(saved.part))
            assertTrue(part.length() in 1L until film.size.toLong())
            server.beforeRead = { file -> if (file == part) file.appendBytes(byteArrayOf(0)) }
            server.commands.clear()

            val result = FtpsFolderDelivery(server::client, "/disk", "Film", { true }) {}.run(members, saved) {}

            assertEquals(members.map { it.key }.toSet(), result.verified)
            assertFalse(server.commands.any { it.startsWith("APPE ") })
            assertDelivered(File(disk, "Film"))
        }
    }

    @Test fun filesOfOthersStayAndAnApprovedReplacementIsKeptUntilTheNewOneIsRead() {
        val root = temp.newFolder("server")
        val disk = File(root, "disk").apply { mkdir() }
        LocalFtps(temp.root, root).use { server ->
            File(disk, "Taken").mkdir()
            assertThrows(FolderDelivery.Conflict::class.java) { FtpsFolderDelivery({ server.client() }, "/disk", "Taken", { true }) {}.run(members, State()) {} }
            var saved = FtpsFolderDelivery({ server.client() }, "/disk", "Film", { true }) {}.run(members, State()) {}
            val theirs = File(disk, "Film/Subs/en.srt").apply { writeText("someone else's") }
            val again = saved.copy(verified = emptySet())
            assertThrows(FolderDelivery.Conflict::class.java) {
                FtpsFolderDelivery({ server.client() }, "/disk", "Film", { true }) { saved = it }.run(members, again) {} }
            assertEquals("someone else's", theirs.readText())
            val held = requireNotNull(saved.held["Subs/en.srt"])
            assertEquals(MessageDigest.getInstance("SHA-256").digest("someone else's".toByteArray()).joinToString("") { "%02x".format(it) }, held.sha256)
            FtpsFolderDelivery({ server.client() }, "/disk", "Film", { true }) { saved = it }.run(members, saved.copy(replace = setOf("Subs/en.srt"))) {}
            assertDelivered(File(disk, "Film"))
            // Ending a delivery removes only its own unfinished file.
            File(disk, "Film/.chunks-mine.part").writeText("x")
            FtpsFolderDelivery({ server.client() }, "/disk", "Film", { true }) {}.discard(saved.copy(part = ".chunks-mine.part"))
            assertDelivered(File(disk, "Film"))
        }
    }

    @Test fun aRefusedSignInRetiresTheControlChannelBeforeTheNextOperation() {
        val root = temp.newFolder("refused")
        File(root, "disk").mkdir()
        LocalFtps(temp.root, root).use { server ->
            server.client(password = "wrong-fixture-password").use { client ->
                repeat(2) {
                    assertThrows(WebDavDelivery.SignInRefused::class.java) { client.kind("/disk") }
                }
            }
            assertEquals(2, server.commands.count { it.startsWith("USER ") })
            assertFalse(server.commands.any { it.startsWith("CWD ") || it.startsWith("MLST ") })
        }
    }

    @Test fun theSignInIsNeverSentWithoutATrustedEncryptedConnection() {
        val root = temp.newFolder("server")
        File(root, "disk").mkdir()
        LocalFtps(temp.root, root, offersTls = false).use { server ->
            assertThrows(FolderDelivery.Conflict::class.java) { server.client().use { it.open() } }
            assertEquals(listOf("PLAIN AUTH TLS"), server.commands.toList())
        }
        LocalFtps(temp.root, root).use { server ->
            val untrusted = assertThrows(IOException::class.java, { throw runCatching { server.client(trusted = false).use { it.open() } }
                .exceptionOrNull().let { if (it is FolderDelivery.Conflict) IOException(it.message) else AssertionError(it) } })
            assertTrue(untrusted.message, "does not trust" in untrusted.message.orEmpty())
            assertEquals(listOf("PLAIN AUTH TLS"), server.commands.toList())
            assertThrows(WebDavDelivery.SignInRefused::class.java) { server.client(password = "wrong").use { it.open() } }
        }
    }

    @Test fun onlyAnExactEncryptedFolderAddressIsTaken() {
        for (bad in listOf("ftp://h/a/", "https://h/a/", "ftps://h/a", "ftps://u:p@h/a/", "ftps://h/../a/", "ftps://h/a//b/", "ftps://h/a%0Ab/", "ftps://h/a%2Fb/",
            "ftps:///a/", "ftps://h/a/?x", "ftps://h:0/a/")) assertNull(bad, FtpsPlace.review(bad, "u", "p"))
        assertNull(FtpsPlace.review("ftps://h/a/", "u\r\nDELE x", "p"))
        assertNull(FtpsPlace.review("ftps://h/a/", "u", "p\r\n"))
        assertEquals("/a b", FtpsPlace.review("ftps://h/a%20b/", "u", "p")?.root)
        assertEquals("" to 21, FtpsPlace.review("ftps://h/", "u", "p")?.let { it.root to it.port })
        assertNotNull(io.github.gamesbyian.chunks.LocalFolderDeliveries.DavRoute("ftps://h/a/", "u").place("p") as? FtpsPlace)
        assertFalse(io.github.gamesbyian.chunks.LocalFolderDeliveries.DavRoute("https://h/a/", "u").ftps)
    }

    /** `port;user;password;folder;disk;keystore`, with a bar between servers. */
    @Test fun realServersTakeTheSameDelivery() {
        val servers = System.getenv("CHUNKS_INTEROP_FTPS").orEmpty().split('|').filter { it.isNotBlank() }.map { it.split(';') }
        assumeTrue("Only with disposable FTPS servers", servers.isNotEmpty())
        for ((port, user, password, folder, disk, keys) in servers.map { Six(it) }) {
            val work = File(disk, "run-${System.nanoTime()}").apply { mkdir(); setWritable(true, false) }
            val root = "$folder${work.name}"
            stoppedAtEveryStep(work, root) { LocalFtps.client(port.toInt(), user, password, folder, LocalFtps.store(File(keys))) }
            work.deleteRecursively()
            println("CHUNKS_FTPS: $port delivered, stopped and continued")
        }
    }

    private class Six(private val parts: List<String>) {
        operator fun component1() = parts[0]
        operator fun component2() = parts[1]
        operator fun component3() = parts[2]
        operator fun component4() = parts[3]
        operator fun component5() = parts[4]
        operator fun component6() = parts[5]
    }
}
