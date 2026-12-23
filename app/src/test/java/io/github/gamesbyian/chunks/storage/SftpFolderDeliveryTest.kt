package io.github.gamesbyian.chunks.storage

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The production delivery against a real OpenSSH server, stopped at each recorded step and continued. */
class SftpFolderDeliveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val film = ByteArray(900_001) { (it * 13 + it / 251).toByte() }
    private val subtitles = ByteArray(40_000) { (it * 7).toByte() }
    private var reads = 0

    private fun member(path: String, bytes: ByteArray) = SftpFolderDelivery.Member(path.split('/'), bytes.size.toLong()) { use ->
        reads++
        use(bytes.inputStream(), MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
    }
    private val members = listOf(member("film.mkv", film), member("Subs/en.srt", subtitles), member("Subs/empty", ByteArray(0)))

    private fun LocalOpenSsh.delivery(root: File, name: String = "Film", current: () -> Boolean = { true },
                                      save: (SftpFolderDelivery.State) -> Unit = {}) =
        SftpFolderDelivery({ SftpDelivery.connect("127.0.0.1", port, user, pin, { _, _, _ -> null }, login, { true }, false) },
            root.path, name, current, save)

    private fun assertDelivered(folder: File) {
        assertArrayEquals(film, File(folder, "film.mkv").readBytes())
        assertArrayEquals(subtitles, File(folder, "Subs/en.srt").readBytes())
        assertEquals(setOf("film.mkv", "Subs", "Subs/en.srt", "Subs/empty"),
            folder.walk().drop(1).map { it.relativeTo(folder).path }.toSet())
    }

    @Test fun interruptedAtEveryRecordedStepItContinuesToTheSameFilesWithoutReplacingAny() = LocalOpenSsh(temp.root).use { server ->
        val disk = temp.newFolder("disk")
        val kept = File(disk, "other.txt").apply { writeText("someone else's") }
        val start = SftpFolderDelivery.State()
        val done = server.untilReady { server.delivery(disk, "whole").run(members, start) {} }
        assertDelivered(File(disk, "whole"))
        assertEquals(members.map { it.key }.toSet(), done.verified)

        // The process ends right after each saved step; the next run starts from exactly that state.
        var step = 1
        while (true) {
            var saved = start
            var steps = 0
            val name = "stopped-$step"
            val stopped = runCatching {
                server.delivery(disk, name) { next ->
                    saved = next
                    if (++steps == step) throw IOException("process ended")
                }.run(members, start) {}
            }.isFailure
            if (!stopped) break
            // Before the folder was confirmed there is no proof of who created it.
            if (saved.folder == SftpFolderDelivery.Folder.INTENDED) assertFalse(File(disk, name).exists())
            val finished = server.delivery(disk, name).run(members, saved) {}
            assertEquals(members.map { it.key }.toSet(), finished.verified)
            assertDelivered(File(disk, name))
            step++
        }
        assertTrue("$step", step > 10)
        assertEquals("someone else's", kept.readText())

        reads = 0
        server.delivery(disk, "whole").run(members, done) {}
        assertEquals("verified files are not sent again", 0, reads)
    }

    @Test fun existingFoldersChangedCopiesAndPausesAreNeverOverwritten() = LocalOpenSsh(temp.root).use { server ->
        val disk = temp.newFolder("disk")
        val taken = File(disk, "Film").apply { mkdir() }.resolve("film.mkv").apply { writeText("mine") }
        server.untilReady { server.delivery(disk, "probe").run(members.takeLast(1), SftpFolderDelivery.State()) {} }
        assertThrows(SftpFolderDelivery.Conflict::class.java) { server.delivery(disk).run(members, SftpFolderDelivery.State()) {} }
        assertEquals("mine", taken.readText())

        // Paused inside the first file: only the private partial exists, and continuing removes it.
        var allowed = true
        var saved = SftpFolderDelivery.State()
        assertThrows(IOException::class.java) {
            server.delivery(disk, "paused", { allowed }) { saved = it }.run(members, saved) { if (it > 300_000) allowed = false }
        }
        val folder = File(disk, "paused")
        assertEquals(listOf(saved.part), folder.list()?.toList())
        // A file that appeared under a reviewed name is somebody else's.
        File(folder, "film.mkv").writeText("appeared")
        assertThrows(SftpFolderDelivery.Conflict::class.java) { server.delivery(disk, "paused") { saved = it }.run(members, saved) {} }
        assertEquals("appeared", File(folder, "film.mkv").readText())
        File(folder, "film.mkv").delete()
        server.delivery(disk, "paused").run(members, saved) {}
        assertDelivered(folder)

        // Changed on the server between the upload and the readback.
        val conflict = assertThrows(SftpFolderDelivery.Conflict::class.java) {
            var state = SftpFolderDelivery.State()
            server.delivery(disk, "changed") { next ->
                if (state.part != null && next.part == null) File(disk, "changed/film.mkv").writeBytes(film.copyOf().also { it[5]++ })
                state = next
            }.run(members, state) {}
        }
        assertTrue(conflict.message.orEmpty().contains("different"))
    }
}
