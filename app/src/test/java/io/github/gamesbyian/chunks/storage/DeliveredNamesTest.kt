package io.github.gamesbyian.chunks.storage

import io.github.gamesbyian.chunks.storage.FolderDelivery.Held
import io.github.gamesbyian.chunks.storage.FolderDelivery.State
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** O105: reviewed replacement of different files, on a real OpenSSH and a real WebDAV server, stopped at every step. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [35])
class DeliveredNamesTest {
    @get:Rule val temp = TemporaryFolder()
    private val film = ByteArray(300_001) { (it * 13 + it / 251).toByte() }
    private val notes = ByteArray(9_000) { (it * 7).toByte() }
    private val extra = ByteArray(500) { 3 }
    private fun member(path: String, bytes: ByteArray) = FolderDelivery.Member(path.split('/'), bytes.size.toLong()) { use ->
        use(bytes.inputStream(), sha256(bytes))
    }
    private val members = listOf(member("Show/film.mkv", film), member("notes.txt", notes), member("extra.bin", extra))

    @Test fun readbackKeepsExactBytesAndRefusesAStalledInput() {
        val evidence = FolderDelivery.readback(notes.inputStream(), 1_024) {}
        assertEquals(Held(notes.size.toLong(), sha256(notes)), evidence)

        val stalled = object : InputStream() {
            override fun read() = error("Expected a block read")
            override fun read(bytes: ByteArray, offset: Int, length: Int) = 0
        }
        assertThrows(IOException::class.java) { FolderDelivery.readback(stalled, 1_024) {} }
    }

    private class Process(val run: (String, State, (State) -> Unit) -> State, val discard: (String, State) -> Unit)

    private fun check(disk: File, server: Process) {
        fun folder(name: String, film: String, notes: String) = File(disk, name).also {
            File(it, "Show").mkdirs()
            File(it, "Show/film.mkv").writeText(film)
            File(it, "notes.txt").writeText(notes)
            File(it, "bystander").writeText("keep")
        }
        fun review(name: String): State {
            var saved = State(FolderDelivery.Folder.CREATED)
            val stopped = assertThrows(FolderDelivery.Conflict::class.java) { server.run(name, saved) { saved = it } }
            assertTrue(stopped.message, stopped.message!!.startsWith("2 files there are different"))
            return saved
        }
        val listed = mapOf("Show/film.mkv" to Held(8, sha256("old film".toByteArray())),
            "notes.txt" to Held(9, sha256("old notes".toByteArray())))
        // Only the missing file is sent, and both different ones are listed.
        val first = folder("review", "old film", "old notes")
        val reviewed = review("review")
        assertEquals(listed, reviewed.held)
        assertEquals(setOf("extra.bin"), reviewed.verified)
        assertEquals("old film", File(first, "Show/film.mkv").readText())
        assertArrayEquals(extra, File(first, "extra.bin").readBytes())

        // One approved file is replaced. One that changed since the review, or was not approved, stays.
        var saved = reviewed.copy(replace = setOf("Show/film.mkv"))
        assertThrows(FolderDelivery.Conflict::class.java) { server.run("review", saved) { saved = it } }
        assertArrayEquals(film, File(first, "Show/film.mkv").readBytes())
        assertEquals("old notes", File(first, "notes.txt").readText())
        assertEquals(setOf("notes.txt"), saved.held.keys)
        File(first, "notes.txt").writeText("newer")
        saved = saved.copy(replace = setOf("notes.txt"))
        assertThrows(FolderDelivery.Conflict::class.java) { server.run("review", saved) { saved = it } }
        assertEquals("newer", File(first, "notes.txt").readText())
        assertEquals(mapOf("notes.txt" to Held(5, sha256("newer".toByteArray()))), saved.held)
        assertEquals(emptySet<String>(), saved.replace)

        // Ended after every recorded step: the old bytes exist until the new ones have the name, and it finishes.
        var step = 1
        while (true) {
            val name = "stopped-$step"
            val at = folder(name, "old film", "old notes")
            saved = review(name).copy(replace = listed.keys)
            var steps = 0
            val stopped = runCatching {
                server.run(name, saved) { next -> saved = next; if (++steps == step) throw IOException("process ended") }
            }.isFailure
            if (!stopped) break
            fun holds(text: String) = at.walk().any { it.isFile && it.length() < 20 && it.readText() == text }
            assertTrue("$step", File(at, "Show/film.mkv").let { it.exists() && it.readBytes().contentEquals(film) } || holds("old film"))
            assertTrue("$step", File(at, "notes.txt").let { it.exists() && it.readBytes().contentEquals(notes) } || holds("old notes"))
            if (saved.aside != null && step % 2 == 0) {
                // Ending it here instead gives the old file its name back, or says where it is kept.
                val ended = runCatching { server.discard(name, saved) }
                val path = File(at, saved.asideOf!!)
                if (ended.isSuccess) assertTrue(path.exists()) else assertTrue(File(path.parentFile, saved.aside!!).exists())
                if (ended.isSuccess) saved = saved.copy(part = null, partOf = null, appends = false, aside = null, asideOf = null)
            }
            val done = server.run(name, saved) {}
            assertEquals(members.map { it.key }.toSet(), done.verified)
            assertTrue(done.held.isEmpty() && done.replace.isEmpty() && done.aside == null)
            assertArrayEquals(film, File(at, "Show/film.mkv").readBytes())
            assertArrayEquals(notes, File(at, "notes.txt").readBytes())
            assertEquals("nothing else is left there", setOf("Show", "film.mkv", "notes.txt", "extra.bin", "bystander"),
                at.walk().drop(1).map { it.name }.toSet())
            step++
        }
        assertTrue("$step", step > 8)

        // Something changes the old file while the new one is sent: it is kept aside.
        val raced = folder("raced", "old film", "old notes")
        saved = review("raced").copy(replace = setOf("Show/film.mkv"))
        val kept = assertThrows(FolderDelivery.Conflict::class.java) {
            server.run("raced", saved) { next ->
                if (saved.part == null && next.part != null) File(raced, "Show/film.mkv").writeText("just now")
                saved = next
            }
        }
        assertEquals("just now", File(raced, "Show/" + requireNotNull(saved.aside)).readText())
        assertTrue(kept.message, saved.aside!! in kept.message!!)
        println("CHUNKS_DELIVERY_REPLACE: steps=$step replaced=reviewed changed=kept")
    }

    @Test fun overSftp() = LocalOpenSsh(temp.root).use { ssh ->
        val disk = temp.newFolder("disk")
        fun delivery(name: String, save: (State) -> Unit) = SftpFolderDelivery({
            SftpDelivery.connect("127.0.0.1", ssh.port, ssh.user, ssh.pin, { _, _, _ -> null }, ssh.login, { true }, false)
        }, disk.path, name, { true }, save)
        ssh.untilReady { delivery("probe") {}.run(members.takeLast(1), State()) {} }
        check(disk, Process({ name, from, save -> delivery(name, save).run(members, from) {} },
            { name, from -> delivery(name) {}.discard(from) }))
    }

    private val app get() = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun inAnAndroidFolder() {
        val disk = temp.newFolder("card")
        val tree = WritableTreeProvider.install(disk)
        fun delivery(name: String, save: (State) -> Unit) = SafFolderDelivery(app.contentResolver, tree, name, { true }, save)
        assertThrows(FolderDelivery.Conflict::class.java) { delivery("before access") {}.run(members, State()) {} }
        app.contentResolver.takePersistableUriPermission(tree, SafRoute.FLAGS)
        check(disk, Process({ name, from, save -> delivery(name, save).run(members, from) {} },
            { name, from -> delivery(name) {}.discard(from) }))

        // From nothing, ended after every recorded step.
        val odd = listOf(member("a/b/What? 1:2.mkv", film), member("notes.txt", notes))
        var step = 1
        while (true) {
            var saved = State()
            var steps = 0
            val stopped = runCatching {
                delivery("new-$step") { next -> saved = next; if (++steps == step) throw IOException("process ended") }.run(odd, State()) {}
            }.isFailure
            if (!stopped) break
            val done = delivery("new-$step") {}.run(odd, saved) {}
            assertEquals(odd.map { it.key }.toSet(), done.verified)
            assertEquals(setOf("a", "b", "What_ 1_2.mkv", "notes.txt"), File(disk, "new-$step").walk().drop(1).map { it.name }.toSet())
            assertArrayEquals(film, File(disk, "new-$step/a/b/What_ 1_2.mkv").readBytes())
            step++
        }
        assertTrue("$step", step > 8)
        assertThrows(FolderDelivery.Conflict::class.java) { delivery("new-1") {}.run(odd, State()) {} }
        assertThrows(FolderDelivery.Conflict::class.java) {
            delivery("same") {}.run(listOf(member("a?", notes), member("a*", notes)), State()) {}
        }

        // A storage app that hands out an existing file, or cannot rename, is never written to.
        val foreign = File(disk, "faults").apply { mkdir() }.resolve("theirs.txt").apply { writeText("theirs") }
        for (fault in WritableTreeProvider.Fault.entries.drop(1)) {
            WritableTreeProvider.fault = fault
            WritableTreeProvider.opened.clear()
            val stopped = assertThrows(FolderDelivery.Conflict::class.java) {
                delivery("faults") {}.run(listOf(member("notes.txt", notes)), State(FolderDelivery.Folder.CREATED)) {}
            }
            assertTrue(stopped.message, "app behind this folder" in stopped.message!!)
            assertEquals("theirs", foreign.readText())
            if (fault != WritableTreeProvider.Fault.RENAMES_DIFFERENTLY) {
                assertTrue("$fault", WritableTreeProvider.opened.isEmpty())
                assertEquals("$fault", listOf("theirs.txt"), foreign.parentFile!!.list()!!.toList())
            }
        }
    }

    @Test fun aLateDuplicateDocumentNameRefusesTheDeliveryBeforeOpeningThatFile() {
        val disk = temp.newFolder("duplicates")
        val folder = File(disk, "target").apply { mkdir() }
        val existing = File(folder, "notes.txt").apply { writeText("existing") }
        File(folder, "bystander.txt").writeText("unrelated")
        val tree = WritableTreeProvider.install(disk)
        app.contentResolver.takePersistableUriPermission(tree, SafRoute.FLAGS)
        WritableTreeProvider.duplicateListingFor = "root/target/notes.txt"
        val delivery = SafFolderDelivery(app.contentResolver, tree, "target", { true }) {
            error("An ambiguous destination cannot advance the journal")
        }

        val problem = assertThrows(FolderDelivery.Conflict::class.java) {
            delivery.run(listOf(member("notes.txt", notes)), State(FolderDelivery.Folder.CREATED)) {}
        }
        assertEquals("There are several files named notes.txt.", problem.message)
        assertEquals("existing", existing.readText())
        assertTrue(WritableTreeProvider.opened.isEmpty())
    }

    @Test fun anInterruptedFileContinuesInAnAndroidFolderOnlyFromTheBytesChunksWrote() {
        val disk = temp.newFolder("card")
        val tree = WritableTreeProvider.install(disk)
        app.contentResolver.takePersistableUriPermission(tree, SafRoute.FLAGS)
        val big = ByteArray(1_000_000).also { java.util.Random(7).nextBytes(it) }
        var read = 0L
        fun source(content: ByteArray) = FolderDelivery.Member(listOf("sub", "big.bin"), content.size.toLong()) { use ->
            use(object : java.io.ByteArrayInputStream(content) {
                override fun read(target: ByteArray, offset: Int, length: Int) = super.read(target, offset, length).also { if (it > 0) read += it }
            }, "")
        }
        fun interrupted(name: String): State {
            var saved = State()
            var going = true
            assertThrows(IOException::class.java) {
                SafFolderDelivery(app.contentResolver, tree, name, { going }, { saved = it }).run(listOf(source(big)), State()) { going = it < 600_000 }
            }
            read = 0
            WritableTreeProvider.opened.clear()
            // What is saved survives the process.
            return io.github.gamesbyian.chunks.LocalFolderDeliveries.decode(org.json.JSONObject(
                io.github.gamesbyian.chunks.LocalFolderDeliveries.encode(io.github.gamesbyian.chunks.LocalFolderDeliveries.Rule("o", "h", null, "r", name,
                    unmetered = false, charging = false, state = saved)).toString())).state
        }
        fun finish(name: String, from: State): State {
            val done = SafFolderDelivery(app.contentResolver, tree, name, { true }, {}).run(listOf(source(big)), from) {}
            assertArrayEquals(big, File(disk, "$name/sub/big.bin").readBytes())
            assertEquals(listOf("big.bin"), File(disk, "$name/sub").list()!!.toList())
            assertEquals(setOf("sub/big.bin"), done.verified)
            assertEquals(null, done.partHeld)
            return done
        }

        val stopped = interrupted("continued")
        val kept = requireNotNull(stopped.partHeld).size
        assertTrue("$kept", kept in 600_000L until 1_000_000L)
        assertTrue(stopped.progress >= kept && finish("continued", stopped).progress > stopped.progress)
        assertEquals("only the rest is read again", 1_000_000L - kept, read)

        // More was written than recorded, as when the process was ended: the rest is written over.
        val longer = interrupted("longer")
        File(disk, "longer/sub/${longer.part}").appendBytes(ByteArray(5_000) { 1 })
        finish("longer", longer)
        assertEquals(1_000_000L - requireNotNull(longer.partHeld).size, read)

        for ((name, change) in mapOf<String, (File) -> Unit>("changed" to { it.writeBytes(it.readBytes().also { b -> b[9]++ }) },
            "shorter" to { it.writeBytes(ByteArray(10)) }, "gone" to { it.delete() })) {
            val from = interrupted(name)
            change(File(disk, "$name/sub/${from.part}"))
            finish(name, from)
            assertEquals(name, 1_000_000L, read)
        }

        val cloud = interrupted("cloud")
        WritableTreeProvider.writesOnce = true
        assertTrue("it is not offered to continue there again", finish("cloud", cloud).restarts)
        assertEquals(1_000_000L, read)
    }

    @Test fun overWebDav() {
        val root = System.getenv("CHUNKS_WEBDAV_LOCAL_ROOT").orEmpty()
        val password = System.getenv("CHUNKS_WEBDAV_KEY").orEmpty()
        assumeTrue("Only with the disposable WebDAV process", root.isNotEmpty() && password.isNotEmpty())
        val prefix = "replace-${System.nanoTime()}-"
        val disk = File(root, prefix).apply { mkdir() }
        val place = requireNotNull(WebDavPlace.review("https://dav.interop.example/collection/$prefix/", "fixture", password))
        val pin = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
        fun delivery(name: String, save: (State) -> Unit) =
            WebDavFolderDelivery(WebDavDelivery({ listOf(pin) }, WebDavLoopback()), place, name, { true }, save)
        check(disk, Process({ name, from, save -> delivery(name, save).run(members, from) {} },
            { name, from -> delivery(name) {}.discard(from) }))
    }
}
